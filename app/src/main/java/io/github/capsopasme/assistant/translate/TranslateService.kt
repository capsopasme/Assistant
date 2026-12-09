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
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Translation in its own process (":translate"): llama.cpp can only ever take this process down,
 * never the assistant; the model is memory-mapped (its pages are the file's page cache, reclaimable
 * at any time, never anonymous memory), and when it is released the process exits, so the context,
 * KV cache and compute buffers go back to the system at once.
 *
 * Every native call (create, load, translate, describe, destroy) runs on one worker thread at the
 * default priority: the engine's compute threads take that thread's nice value when they are
 * created, ggml pins that thread to the chosen cores, and the spinning barrier between the compute
 * threads needs them all at the same priority. Binder threads only wait for their task, and
 * [ITranslateService.cancel] / [ITranslateService.release] never wait at all. The main thread
 * never blocks either (unbinding only signals the worker). Nothing is written to storage here.
 *
 * The worker and the engine belong to the process, not to the service instance: a bound-only
 * service gets a new instance for a bind that comes after the last unbind, possibly while the old
 * instance's release is still running; with one worker per process the new load simply waits
 * for it, instead of two engines (and two sets of compute threads) existing at once.
 */
class TranslateService : Service() {
    private val binder = object : ITranslateService.Stub() {
        override fun load(path: String, threads: Int, nCtx: Int): String? =
            onWorker("翻译进程正在退出") { loadOnWorker(path, threads, nCtx) }

        override fun translate(
            id: Long, text: String, target: String, source: String?, context: String?, greedy: Boolean,
            timeoutMs: Int, partial: ITranslatePartial?,
        ): String {
            if (id != 0L && cancelledId == id) return result(MtNative.STATUS_CANCELLED, "", "cancelled", null)
            return onWorker(result(MtNative.STATUS_ERROR, "", "翻译进程正在退出", null)) {
                val h = handle
                when {
                    id != 0L && cancelledId == id -> result(MtNative.STATUS_CANCELLED, "", "cancelled", null)
                    h == 0L -> result(MtNative.STATUS_ERROR, "", "模型未加载", null)
                    else -> {
                        val stats = LongArray(8)
                        val listener = partial?.let { p ->
                            MtNative.PartialListener { s -> runCatching { p.onPartial(s) } }
                        }
                        val out = MtNative.translate(
                            h, id, text, target, source.orEmpty(), context.orEmpty(), greedy, timeoutMs, listener, 150, stats,
                        )
                        result(stats[0].toInt(), out.orEmpty(), if (out == null) MtNative.lastError() ?: "翻译失败" else "", stats)
                    }
                }
            }
        }

        override fun cancel(id: Long) {
            cancelledId = id
            synchronized(life) { live.takeIf { it != 0L }?.let { MtNative.cancel(it, id) } }
        }

        override fun release() = releaseSoon()

        override fun describe(): String = onWorker("") { handle.takeIf { it != 0L }?.let { MtNative.describe(it) } ?: "" }

        override fun pid(): Int = Process.myPid()
    }

    /** runs [block] on the worker and waits for it; [closed] when the worker has been shut down */
    private fun <T> onWorker(closed: T, block: () -> T): T = try {
        worker.submit(Callable(block)).get()
    } catch (e: RejectedExecutionException) {
        closed
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private fun result(status: Int, text: String, error: String, s: LongArray?): String = JSONObject()
        .put("status", MtNative.statusName(status)).put("text", text).put("error", error)
        .apply {
            if (s != null) {
                put("prompt", s[1]).put("reused", s[2]).put("gen", s[3]).put("promptMs", s[4]).put("genMs", s[5])
                    .put("eos", s[6] != 0L).put("loop", s[7] != 0L)
            }
        }.toString()

    private fun loadOnWorker(path: String, threads: Int, nCtx: Int): String? {
        val f = File(path)
        if (!f.isFile) return "模型文件不存在"
        val key = "$path/${f.length()}/${f.lastModified()}/$threads/$nCtx"
        if (handle != 0L && key == loadedKey) return null
        releaseOnWorker()
        val t0 = SystemClock.elapsedRealtime()
        val h = MtNative.create(threads, null, nCtx, true)
        synchronized(life) { live = h }
        val err = runCatching { MtNative.load(h, path) }.getOrElse { it.message ?: it.javaClass.simpleName }
        if (err != null) {
            synchronized(life) { if (live == h) live = 0L }
            MtNative.destroy(h)
            return err
        }
        handle = h
        loadedKey = key
        Log.i(TAG, "model loaded in ${SystemClock.elapsedRealtime() - t0} ms: ${MtNative.describe(h)}")
        return null
    }

    private fun releaseOnWorker() {
        val h = handle
        handle = 0L
        loadedKey = null
        if (h != 0L) {
            synchronized(life) { if (live == h) live = 0L }
            MtNative.destroy(h)
            Log.i(TAG, "model released")
        }
    }

    /** stops the load or request in progress at once, then frees the model on the worker */
    private fun releaseSoon() {
        synchronized(life) { live.takeIf { it != 0L }?.let { MtNative.abort(it) } }
        try {
            worker.execute { releaseOnWorker() }
        } catch (_: RejectedExecutionException) {
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        bound.incrementAndGet()
        main.removeCallbacks(exit)
        return binder
    }

    override fun onRebind(intent: Intent?) {
        bound.incrementAndGet()
        main.removeCallbacks(exit)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        releaseSoon()
        // nobody needs this process any more: give everything back (a new bind starts it again)
        if (bound.decrementAndGet() <= 0) {
            bound.set(0)
            main.removeCallbacks(exit)
            main.postDelayed(exit, 1_000)
        }
        return true
    }

    override fun onDestroy() {
        releaseSoon()  // the worker stays: it is the process's, and the process exits soon
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TranslateService"

        private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread({
                // a new thread inherits its creator's priority: a binder thread's, which is the caller's
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                r.run()
            }, "mt-worker")
        }

        // worker thread only
        private var handle = 0L
        private var loadedKey: String? = null

        // the engine being loaded or loaded, for cancel / abort from other threads; cleared (under
        // life) before the engine is destroyed, so nobody touches a destroyed engine
        private val life = Any()
        private var live = 0L  // guarded by life
        @Volatile private var cancelledId = 0L

        // Per process, not per instance: a bound-only service gets a new instance for every bind
        // after the last unbind, and the old instance's exit must not kill the new one's process.
        private val bound = AtomicInteger()
        private val main = Handler(Looper.getMainLooper())
        private val exit = Runnable { if (bound.get() == 0) Process.killProcess(Process.myPid()) }
    }
}
