package io.github.capsopasme.assistant.ocr

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import android.util.Log
import androidx.core.os.BundleCompat
import org.json.JSONObject
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * OCR in its own process (":ocr"): the native core can only ever take this process down, never the
 * assistant with its keep-alive service and privacy watchers; and when the models are released the
 * process exits, so all native memory goes back to the system at once.
 *
 * Images come as shared memory (mapped read-only for the length of one call, never written to
 * storage). One native call at a time; [IOcrService.cancel] works while one runs.
 */
class OcrService : Service() {
    private val handleLock = ReentrantReadWriteLock()  // calls and cancel: read; load / release: write
    private val callLock = ReentrantLock()
    @Volatile private var handle = 0L
    private var loadedKey: String? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var bound = false
    private val exit = Runnable { if (!bound) Process.killProcess(Process.myPid()) }

    private val binder = object : IOcrService.Stub() {
        override fun load(threads: Int, fp16: Boolean, bigCores: Boolean): String? =
            handleLock.write { loadLocked(threads, fp16, bigCores) }

        override fun detect(image: Bundle, maxSide: Int): FloatArray? = call(image) { buf, w, h, stride ->
            OcrNative.detect(handle, buf, w, h, stride, maxSide)
        }

        override fun recognize(image: Bundle, quads: FloatArray, minConf: Float): Array<String>? = call(image) { buf, w, h, stride ->
            OcrNative.recognize(handle, buf, w, h, stride, quads, minConf)
        }

        override fun planMasks(image: Bundle, configJson: String, withText: Boolean): String? = call(image) { buf, w, h, stride ->
            OcrNative.planMasks(handle, buf, w, h, stride, configJson, withText)
        }

        override fun cancel() {
            handleLock.read { handle.takeIf { it != 0L }?.let { OcrNative.cancel(it) } }
        }

        override fun release() {
            cancel()
            handleLock.write { releaseLocked() }
        }

        override fun stats(): String = handleLock.read { handle.takeIf { it != 0L }?.let { OcrNative.stats(it) } ?: "{}" }

        override fun selfTest(threads: Int): String {
            cancel()
            return handleLock.write { selfTestLocked(threads) }
        }
    }

    private fun <T> call(image: Bundle, block: (ByteBuffer, Int, Int, Int) -> T?): T? = handleLock.read {
        if (handle == 0L) return@read null
        callLock.withLock {
            image.classLoader = SharedMemory::class.java.classLoader
            val shm = BundleCompat.getParcelable(image, KEY_SHM, SharedMemory::class.java) ?: return@withLock null
            try {
                val w = image.getInt(KEY_W)
                val h = image.getInt(KEY_H)
                val stride = image.getInt(KEY_STRIDE)
                if (w <= 0 || h <= 0 || stride < w * 4 || shm.size < stride.toLong() * h) return@withLock null
                val buf = shm.mapReadOnly()
                try {
                    block(buf, w, h, stride)
                } finally {
                    SharedMemory.unmap(buf)
                }
            } finally {
                shm.close()
            }
        }
    }

    private fun modelsPresent(): Boolean {
        val names = runCatching { assets.list("ocr")?.toSet() }.getOrNull().orEmpty()
        return names.containsAll(listOf("det.mnn", "rec.mnn", "keys.txt"))
    }

    /** the model straight from the (uncompressed) APK entry: no copy in app storage */
    private fun mapAsset(name: String): ByteBuffer = assets.openFd("ocr/$name").use { fd ->
        FileInputStream(fd.fileDescriptor).channel.use { ch -> ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength) }
    }

    private val dict: String by lazy { assets.open("ocr/keys.txt").bufferedReader().use { it.readText() } }

    private fun create(threads: Int, fp16: Boolean, bigCores: Boolean): Pair<Long, String?> {
        val h = OcrNative.create(mapAsset("det.mnn"), mapAsset("rec.mnn"), dict, threads, fp16, bigCores)
        return h to (if (h == 0L) OcrNative.lastError() ?: "模型加载失败" else null)
    }

    private fun loadLocked(threads: Int, fp16: Boolean, bigCores: Boolean): String? {
        if (!modelsPresent()) return MISSING
        val key = "$threads/$fp16/$bigCores"
        if (handle != 0L && key == loadedKey) return null
        releaseLocked()
        val t0 = SystemClock.elapsedRealtime()
        val (h, err) = runCatching { create(threads, fp16, bigCores) }.getOrElse { 0L to (it.message ?: it.javaClass.simpleName) }
        if (h == 0L) return err
        handle = h
        loadedKey = key
        Log.i(TAG, "models loaded in ${SystemClock.elapsedRealtime() - t0} ms ($key)")
        return null
    }

    private fun releaseLocked() {
        val h = handle
        handle = 0L
        loadedKey = null
        if (h != 0L) {
            OcrNative.destroy(h)
            Log.i(TAG, "models released")
        }
    }

    /**
     * Text drawn with the system font (what the screens show), read with fp32 and with fp16
     * arithmetic: fp16 is only used when both read exactly the same.
     */
    private fun selfTestLocked(threads: Int): String {
        if (!modelsPresent()) return JSONObject().put("ok", false).put("error", MISSING).toString()
        releaseLocked()
        val bmp = testImage()
        val stride = bmp.rowBytes
        val buf = ByteBuffer.allocateDirect(stride * bmp.height)
        bmp.copyPixelsToBuffer(buf)
        bmp.recycle()
        fun read(fp16: Boolean): Pair<List<String>, Long>? {
            val (h, _) = runCatching { create(threads, fp16, false) }.getOrElse { return null }
            if (h == 0L) return null
            try {
                val t0 = SystemClock.elapsedRealtime()
                val boxes = OcrNative.detect(h, buf, TEST_W, TEST_H, stride, 0) ?: return null
                val n = boxes.size / 12
                val quads = FloatArray(n * 8) { i -> boxes[(i / 8) * 12 + 4 + i % 8] }
                val texts = OcrNative.recognize(h, buf, TEST_W, TEST_H, stride, quads, 0f) ?: return null
                val ms = SystemClock.elapsedRealtime() - t0
                // in position order, with the box rounded to 8 px so tiny shifts don't count
                val keyed = (0 until n).map { i ->
                    "${(boxes[i * 12 + 1] / 8).toInt()}:${(boxes[i * 12] / 8).toInt()}:${texts[i]}"
                }.sorted()
                return keyed to ms
            } finally {
                OcrNative.destroy(h)
            }
        }
        val a = read(false) ?: return JSONObject().put("ok", false).put("error", "fp32 运行失败").toString()
        val b = read(true) ?: return JSONObject().put("ok", false).put("error", "fp16 运行失败").toString()
        val same = a.first.zip(b.first).count { (x, y) -> x.substringAfter(':').substringAfter(':') == y.substringAfter(':').substringAfter(':') }
        val ok = a.first.size == b.first.size && same == a.first.size && a.first.isNotEmpty()
        return JSONObject().put("ok", ok).put("same", same).put("total", maxOf(a.first.size, b.first.size))
            .put("fp32Ms", a.second).put("fp16Ms", b.second).toString()
    }

    private fun testImage(): Bitmap {
        val bmp = Bitmap.createBitmap(TEST_W, TEST_H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT; color = Color.rgb(29, 33, 41) }
        val lines = listOf(
            "验证码 492810，5 分钟内有效" to 40f, "手机 13812345678 / 010-88886666" to 38f, "身份证 11010519900307232X" to 34f,
            "上海市浦东新区博云路2号3层" to 42f, "订单号 4829 1039 4820 1192" to 30f, "The quick brown fox, 2026-12-02 12:15" to 36f,
            "密码 P@ssw0rd!99 ¥1,250.00" to 44f, "欧阳娜娜 王小明 林更新 苏晴" to 48f, "zhangsan.dev_2026@example.com" to 32f,
            "京A88888 粤B·D12345 192.168.1.105" to 38f, "超小字号 紧急联系人 电话" to 27f, "大字号 13700009999" to 56f,
        )
        var y = 80f
        for ((i, l) in lines.withIndex()) {
            p.textSize = l.second
            if (i % 4 == 3) {
                // a dark band with light text, like dark mode
                val bg = Paint().apply { color = Color.rgb(30, 30, 30) }
                c.drawRect(0f, y - l.second * 1.1f, TEST_W.toFloat(), y + l.second * 0.45f, bg)
                p.color = Color.rgb(229, 229, 229)
            } else p.color = Color.rgb(29, 33, 41)
            c.drawText(l.first, 60f, y, p)
            y += l.second * 2.1f
        }
        return bmp
    }

    override fun onBind(intent: Intent?): IBinder {
        bound = true
        main.removeCallbacks(exit)
        return binder
    }

    override fun onRebind(intent: Intent?) {
        bound = true
        main.removeCallbacks(exit)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        bound = false
        handleLock.write { releaseLocked() }
        // nobody needs this process any more: give everything back (a new bind restarts it)
        main.postDelayed(exit, 1_000)
        return true
    }

    override fun onDestroy() {
        handleLock.write { releaseLocked() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OcrService"
        const val KEY_SHM = "shm"
        const val KEY_W = "w"
        const val KEY_H = "h"
        const val KEY_STRIDE = "stride"
        const val MISSING = "MISSING_MODELS"
        private const val TEST_W = 1080
        private const val TEST_H = 1400
    }
}
