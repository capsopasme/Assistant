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
        override fun load(detThreads: Int, detBig: Boolean, recThreads: Int, recBig: Boolean, fp16: Boolean): String? =
            handleLock.write { loadLocked(OcrCfg(detThreads, detBig, recThreads, recBig, fp16)) }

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

        override fun selfTest(detThreads: Int, detBig: Boolean, recThreads: Int, recBig: Boolean): String {
            cancel()
            return handleLock.write { selfTestLocked(OcrCfg(detThreads, detBig, recThreads, recBig, false)) }
        }

        override fun benchmark(): String {
            cancel()
            return handleLock.write { benchmarkLocked() }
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

    private fun create(c: OcrCfg): Pair<Long, String?> {
        val h = OcrNative.create(mapAsset("det.mnn"), mapAsset("rec.mnn"), dict, c.detThreads, c.detBig, c.recThreads, c.recBig, c.fp16)
        return h to (if (h == 0L) OcrNative.lastError() ?: "模型加载失败" else null)
    }

    private fun loadLocked(c: OcrCfg): String? {
        if (!modelsPresent()) return MISSING
        val key = c.key
        if (handle != 0L && key == loadedKey) return null
        releaseLocked()
        val t0 = SystemClock.elapsedRealtime()
        val (h, err) = runCatching { create(c) }.getOrElse { 0L to (it.message ?: it.javaClass.simpleName) }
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

    /** a rendered page as the native core takes it */
    private class Page(val buf: ByteBuffer, val w: Int, val h: Int, val stride: Int)

    private fun page(bmp: Bitmap): Page {
        val p = Page(ByteBuffer.allocateDirect(bmp.rowBytes * bmp.height), bmp.width, bmp.height, bmp.rowBytes)
        bmp.copyPixelsToBuffer(p.buf)
        bmp.recycle()
        return p
    }

    private fun detect(h: Long, p: Page, maxSide: Int) = OcrNative.detect(h, p.buf, p.w, p.h, p.stride, maxSide)
    private fun recognize(h: Long, p: Page, quads: FloatArray) = OcrNative.recognize(h, p.buf, p.w, p.h, p.stride, quads, 0f)
    private fun quadsOf(boxes: FloatArray) = FloatArray(boxes.size / 12 * 8) { i -> boxes[(i / 8) * 12 + 4 + i % 8] }

    private inline fun <T> withEngine(c: OcrCfg, block: (Long) -> T): T? {
        val (h, _) = runCatching { create(c) }.getOrElse { return null }
        if (h == 0L) return null
        try {
            return block(h)
        } finally {
            OcrNative.destroy(h)
        }
    }

    /**
     * Text drawn with the system font (what the screens show), read with fp32 and with fp16
     * arithmetic: fp16 is only used when both read exactly the same. Recognition is compared on the
     * very same boxes (those fp32 found), detection by matching boxes (overlap), so a box that
     * comes out a little larger or split differently can't shift the comparison of all lines after
     * it. Both readings are scored against the drawn text (edit distance): fp16 passes when it
     * finds the same boxes and makes no more mistakes than fp32. Timings: the second (warm) run.
     */
    private fun selfTestLocked(c: OcrCfg): String {
        if (!modelsPresent()) return JSONObject().put("ok", false).put("error", MISSING).toString()
        releaseLocked()
        val pg = page(testImage(TEST_W, TEST_H, TEST_LINES, fill = false))
        fun fail(what: String) = JSONObject().put("ok", false).put("error", what).toString()
        var quads32 = FloatArray(0)
        var boxes32 = FloatArray(0)
        var texts32 = emptyList<String>()
        val ms32 = withEngine(c.copy(fp16 = false)) { h ->
            var ms = 0L
            repeat(2) {
                val t0 = SystemClock.elapsedRealtime()
                boxes32 = detect(h, pg, 0) ?: return fail("fp32 运行失败")
                quads32 = quadsOf(boxes32)
                texts32 = recognize(h, pg, quads32)?.toList() ?: return fail("fp32 运行失败")
                ms = SystemClock.elapsedRealtime() - t0
            }
            ms
        } ?: return fail("fp32 运行失败")
        var boxes16 = FloatArray(0)
        var texts16 = emptyList<String>()
        val ms16 = withEngine(c.copy(fp16 = true)) { h ->
            var ms = 0L
            repeat(2) {
                val t0 = SystemClock.elapsedRealtime()
                boxes16 = detect(h, pg, 0) ?: return fail("fp16 运行失败")
                texts16 = recognize(h, pg, quads32)?.toList() ?: return fail("fp16 运行失败")
                ms = SystemClock.elapsedRealtime() - t0
            }
            ms
        } ?: return fail("fp16 运行失败")
        val n = texts32.size
        val same = (0 until minOf(n, texts16.size)).count { texts32[it] == texts16[it] }
        val matched = matchBoxes(boxes32, boxes16)
        val detTotal = maxOf(boxes32.size, boxes16.size) / 12
        // against what was drawn: per drawn line, the boxes on it joined left to right
        val read32 = perLine(boxes32, texts32)
        val read16 = perLine(boxes32, texts16)
        var err32 = 0
        var err16 = 0
        val diffs = org.json.JSONArray()
        for ((k, l) in TEST_LINES.withIndex()) {
            val e32 = editDistance(norm(read32[k]), norm(l.first))
            val e16 = editDistance(norm(read16[k]), norm(l.first))
            err32 += e32
            err16 += e16
            if (read32[k] != read16[k]) {
                diffs.put(JSONObject().put("truth", l.first).put("fp32", read32[k]).put("fp16", read16[k]).put("err32", e32).put("err16", e16))
            }
        }
        // fp16 is fine when it reads what was drawn at least as well as fp32 does, and finds the
        // same boxes (two runs differing in a character both of them get wrong don't count)
        val ok = n > 0 && matched == detTotal && err16 <= err32
        return JSONObject().put("ok", ok).put("same", same).put("total", n)
            .put("detMatched", matched).put("detTotal", detTotal)
            .put("err32", err32).put("err16", err16).put("chars", TEST_LINES.sumOf { norm(it.first).length })
            .put("diffs", diffs)
            .put("fp32Ms", ms32).put("fp16Ms", ms16).toString()
    }

    /** the texts of [boxes] grouped by the self-test line they sit on (nearest centre), left to right */
    private fun perLine(boxes: FloatArray, texts: List<String>): List<String> {
        val centers = testLineCenters()
        val parts = List(centers.size) { ArrayList<Pair<Float, String>>() }
        for (i in 0 until minOf(boxes.size / 12, texts.size)) {
            val cy = (boxes[i * 12 + 1] + boxes[i * 12 + 3]) / 2
            val k = centers.indices.minByOrNull { kotlin.math.abs(centers[it] - cy) } ?: continue
            parts[k] += boxes[i * 12] to texts[i]
        }
        return parts.map { p -> p.sortedBy { it.first }.joinToString(" ") { it.second } }
    }

    /** vertical centres of the self-test lines, as [testImage] draws them */
    private fun testLineCenters(): List<Float> {
        var y = 80f
        return TEST_LINES.map { l -> (y - l.second * 0.35f).also { y += l.second * 2.1f } }
    }

    /** compatibility form (full-width letters and digits as ASCII), no spaces */
    private fun norm(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).filterNot { it.isWhitespace() }

    private fun editDistance(a: String, b: String): Int {
        val x = a.codePoints().toArray()
        val y = b.codePoints().toArray()
        var prev = IntArray(y.size + 1) { it }
        var cur = IntArray(y.size + 1)
        for (i in 1..x.size) {
            cur[0] = i
            for (j in 1..y.size) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            val t = prev; prev = cur; cur = t
        }
        return prev[y.size]
    }

    /** how many boxes of [a] have a box in [b] overlapping it by IoU >= 0.6 (each used once) */
    private fun matchBoxes(a: FloatArray, b: FloatArray): Int {
        val used = BooleanArray(b.size / 12)
        var n = 0
        for (i in 0 until a.size / 12) {
            var best = -1
            var bestIou = 0.6f
            for (j in used.indices) {
                if (used[j]) continue
                val iou = iou(a, i * 12, b, j * 12)
                if (iou >= bestIou) { bestIou = iou; best = j }
            }
            if (best >= 0) { used[best] = true; n++ }
        }
        return n
    }

    private fun iou(a: FloatArray, i: Int, b: FloatArray, j: Int): Float {
        val l = maxOf(a[i], b[j]); val t = maxOf(a[i + 1], b[j + 1])
        val r = minOf(a[i + 2], b[j + 2]); val bt = minOf(a[i + 3], b[j + 3])
        val inter = maxOf(0f, r - l) * maxOf(0f, bt - t)
        val ua = (a[i + 2] - a[i]) * (a[i + 3] - a[i + 1]) + (b[j + 2] - b[j]) * (b[j + 3] - b[j + 1]) - inter
        return if (ua <= 0f) 0f else inter / ua
    }

    /**
     * Speed of the thread / core / precision settings, on a rendered full screen (1080x2400, the
     * system font, a mix of sizes, some dark bands; nothing of the user's). Per setting: detection
     * at long side 1280 (median of 3 after a warm-up run) and recognition per line (the same boxes
     * for every setting; median of 2 passes after a warm-up pass, batched like in use). fp16 rows
     * also tell how many lines read differently from fp32. Settings alternate fp32 / fp16 so a
     * phone that warms up during the test doesn't favour one of them.
     */
    private fun benchmarkLocked(): String {
        if (!modelsPresent()) return JSONObject().put("error", MISSING).toString()
        releaseLocked()
        val pg = page(testImage(BENCH_W, BENCH_H, BENCH_LINES, fill = true))
        val t00 = SystemClock.elapsedRealtime()
        var quads: FloatArray? = null
        val rows = org.json.JSONArray()
        val texts32 = HashMap<String, List<String>>()
        for ((threads, big) in BENCH_THREADS) for (fp16 in listOf(false, true)) {
            val c = OcrCfg(threads, big, threads, big, fp16)
            val row = withEngine(c) { h ->
                detect(h, pg, BENCH_DET_SIDE) ?: return@withEngine null
                val det = LongArray(3)
                var boxes = FloatArray(0)
                for (k in det.indices) {
                    val t0 = SystemClock.elapsedRealtime()
                    boxes = detect(h, pg, BENCH_DET_SIDE) ?: return@withEngine null
                    det[k] = SystemClock.elapsedRealtime() - t0
                }
                if (quads == null) {
                    // the reading lines for every setting: from the first fp32 detection
                    val all = quadsOf(boxes)
                    quads = all.copyOf(minOf(all.size, BENCH_LINES_MAX * 8))
                }
                val q = quads!!
                val lines = q.size / 8
                var texts = recognize(h, pg, q)?.toList() ?: return@withEngine null
                val rec = LongArray(2)
                for (k in rec.indices) {
                    val t0 = SystemClock.elapsedRealtime()
                    texts = recognize(h, pg, q)?.toList() ?: return@withEngine null
                    rec[k] = SystemClock.elapsedRealtime() - t0
                }
                det.sort()
                rec.sort()
                val r = JSONObject().put("detThreads", threads).put("detBig", big).put("recThreads", threads).put("recBig", big)
                    .put("fp16", fp16).put("detMs", det[1]).put("boxes", boxes.size / 12).put("lines", lines)
                    .put("recMsPerLine", (rec[0] + rec[1]) / 2.0 / maxOf(1, lines))
                val key = "$threads/$big"
                if (!fp16) texts32[key] = texts
                else texts32[key]?.let { ref -> r.put("diffLines", ref.indices.count { it >= texts.size || texts[it] != ref[it] }) }
                r
            }
            rows.put(row ?: JSONObject().put("detThreads", threads).put("detBig", big).put("fp16", fp16).put("error", "运行失败"))
        }
        return JSONObject().put("rows", rows).put("detSide", BENCH_DET_SIDE).put("totalMs", SystemClock.elapsedRealtime() - t00).toString()
    }

    /** [lines] drawn once from the top, or repeated until the page is full ([fill]) */
    private fun testImage(w: Int, h: Int, lines: List<Pair<String, Float>>, fill: Boolean): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT; color = Color.rgb(29, 33, 41) }
        val bg = Paint().apply { color = Color.rgb(30, 30, 30) }
        var y = 80f
        var i = 0
        while (y < h - 40f) {
            val l = lines[i % lines.size]
            p.textSize = l.second
            if (i % 4 == 3) {
                // a dark band with light text, like dark mode
                c.drawRect(0f, y - l.second * 1.1f, w.toFloat(), y + l.second * 0.45f, bg)
                p.color = Color.rgb(229, 229, 229)
            } else p.color = Color.rgb(29, 33, 41)
            c.drawText(l.first, 60f, y, p)
            y += l.second * 2.1f
            i++
            if (!fill && i == lines.size) break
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
        private val TEST_LINES = listOf(
            "验证码 492810，5 分钟内有效" to 40f, "手机 13812345678 / 010-88886666" to 38f, "身份证 11010519900307232X" to 34f,
            "上海市浦东新区博云路2号3层" to 42f, "订单号 4829 1039 4820 1192" to 30f, "The quick brown fox, 2026-12-02 12:15" to 36f,
            "密码 P@ssw0rd!99 ¥1,250.00" to 44f, "欧阳娜娜 王小明 林更新 苏晴" to 48f, "zhangsan.dev_2026@example.com" to 32f,
            "京A88888 粤B·D12345 192.168.1.105" to 38f, "超小字号 紧急联系人 电话" to 27f, "大字号 13700009999" to 56f,
        )
        private const val BENCH_W = 1080
        private const val BENCH_H = 2400
        private const val BENCH_DET_SIDE = 1280
        private const val BENCH_LINES_MAX = 24
        /** short labels like an app's screens, and longer sentences */
        private val BENCH_LINES = listOf(
            "设置" to 44f, "今天下午三点开会，记得带上周的数据" to 38f, "13812345678" to 34f, "返回" to 40f,
            "这款手机的续航表现非常出色，重度使用一天没问题" to 36f, "已读" to 30f, "¥1,250.00" to 44f, "The quick brown fox" to 36f,
            "好的，我明天下午到" to 42f, "关注" to 32f, "上海市浦东新区博云路2号3层" to 38f, "12:15" to 28f,
        )
        /** (threads, big cores): the system's placement as before, then kept off the little cores */
        private val BENCH_THREADS = listOf(4 to false, 4 to true, 3 to true, 2 to true, 1 to true)
    }
}
