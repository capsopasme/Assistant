package io.github.capsopasme.assistant.translate

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * Translation in its own process (":translate"): llama.cpp can only ever take this process down,
 * never the assistant; the model is memory-mapped (its pages are the file's page cache, reclaimable
 * at any time, never anonymous memory), and when it is released the process exits, so the context,
 * KV cache and compute buffers go back to the system at once.
 *
 * One native call at a time; [ITranslateService.cancel] works while one runs (load included).
 * Nothing is written to storage here.
 */
class TranslateService : Service() {
    private val handleLock = ReentrantReadWriteLock()  // translate: read; load / release: write
    private val callLock = ReentrantLock()
    private val life = Any()  // native create / destroy vs. cancel from another binder thread
    @Volatile private var handle = 0L
    @Volatile private var loading = 0L
    private var loadedKey: String? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var bound = false
    private val exit = Runnable { if (!bound) Process.killProcess(Process.myPid()) }

    private val binder = object : ITranslateService.Stub() {
        override fun load(path: String, threads: Int, nCtx: Int): String? = handleLock.write { loadLocked(path, threads, nCtx) }

        override fun translate(
            text: String, target: String, source: String?, context: String?, greedy: Boolean, timeoutMs: Int,
            partial: ITranslatePartial?,
        ): String = handleLock.read {
            val h = handle
            if (h == 0L) return@read result(MtNative.STATUS_ERROR, "", "模型未加载", null)
            callLock.withLock {
                val stats = LongArray(8)
                val listener = partial?.let { p ->
                    MtNative.PartialListener { s -> runCatching { p.onPartial(s) } }
                }
                val out = MtNative.translate(
                    h, text, target, source.orEmpty(), context.orEmpty(), greedy, timeoutMs, listener, 150, stats,
                )
                result(stats[0].toInt(), out.orEmpty(), if (out == null) MtNative.lastError() ?: "翻译失败" else "", stats)
            }
        }

        override fun cancel() {
            synchronized(life) {
                loading.takeIf { it != 0L }?.let { MtNative.cancel(it) }
                handle.takeIf { it != 0L }?.let { MtNative.cancel(it) }
            }
        }

        override fun release() {
            cancel()
            handleLock.write { releaseLocked() }
        }

        override fun describe(): String = handleLock.read { handle.takeIf { it != 0L }?.let { MtNative.describe(it) } ?: "" }

        override fun pid(): Int = Process.myPid()
    }

    private fun result(status: Int, text: String, error: String, s: LongArray?): String = JSONObject()
        .put("status", MtNative.statusName(status)).put("text", text).put("error", error)
        .apply {
            if (s != null) {
                put("prompt", s[1]).put("reused", s[2]).put("gen", s[3]).put("promptMs", s[4]).put("genMs", s[5])
                    .put("eos", s[6] != 0L).put("loop", s[7] != 0L)
            }
        }.toString()

    private fun loadLocked(path: String, threads: Int, nCtx: Int): String? {
        val f = File(path)
        if (!f.isFile) return "模型文件不存在"
        val key = "$path/${f.length()}/${f.lastModified()}/$threads/$nCtx"
        if (handle != 0L && key == loadedKey) return null
        releaseLocked()
        val t0 = SystemClock.elapsedRealtime()
        val h = synchronized(life) { MtNative.create(threads, null, nCtx, true).also { loading = it } }
        val err = runCatching { MtNative.load(h, path) }.getOrElse { it.message ?: it.javaClass.simpleName }
        synchronized(life) {
            loading = 0L
            if (err != null) {
                MtNative.destroy(h)
                return err
            }
            handle = h
        }
        loadedKey = key
        Log.i(TAG, "model loaded in ${SystemClock.elapsedRealtime() - t0} ms: ${MtNative.describe(h)}")
        return null
    }

    private fun releaseLocked() {
        val h = handle
        loadedKey = null
        if (h != 0L) {
            synchronized(life) {
                handle = 0L
                MtNative.destroy(h)
            }
            Log.i(TAG, "model released")
        }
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
        binder.cancel()
        handleLock.write { releaseLocked() }
        // nobody needs this process any more: give everything back (a new bind restarts it)
        main.postDelayed(exit, 1_000)
        return true
    }

    override fun onDestroy() {
        binder.cancel()
        handleLock.write { releaseLocked() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TranslateService"
    }
}
