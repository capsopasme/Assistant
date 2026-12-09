package io.github.capsopasme.assistant.translate

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Offline translation (Hy-MT3 1.8B in the ":translate" process, [TranslateService]): the app-side
 * facade, used by the keyboard bridge and the captions.
 *
 * One request runs at a time. Keyboard requests come first: one arriving while a caption sentence
 * is being translated cancels it (the caption just skips that sentence). Captions keep at most
 * [CAPTION_QUEUE] sentences waiting and drop the oldest: a caption that comes late is useless.
 *
 * Robustness: every native call has a deadline inside the engine (abort callback) and a watchdog
 * here (deadline + grace): a call that still hangs gets the process killed and restarted on the
 * next request. Repeated native crashes of the process switch translation off until the user
 * turns it on again (settings). The model stays loaded while captions run, and for
 * [Prefs.mtKeepMs] after the last keyboard request; then the process exits.
 *
 * The connection (bind, load, release, unbind) changes under [connMutex] only, one change at a
 * time: coroutines on the single worker still interleave at every suspension, and a preload
 * binding while a request binds too would otherwise unbind each other. Translation calls run
 * outside it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object TranslateEngine {
    private const val TAG = "TranslateEngine"
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val LOAD_TIMEOUT_MS = 40_000L
    private const val GRACE_MS = 2_000L
    private const val CAPTION_QUEUE = 2
    private const val N_CTX = 1024
    private const val CRASH_WINDOW_MS = 10 * 60_000L
    private const val CRASH_LIMIT = 3
    const val KEYBOARD_TIMEOUT_MS = 15_000
    const val CAPTION_TIMEOUT_MS = 8_000

    enum class Priority { KEYBOARD, CAPTION }

    class Result(
        val status: String, val text: String, val error: String,
        val promptTokens: Int = 0, val reused: Int = 0, val genTokens: Int = 0,
        val promptMs: Long = 0, val genMs: Long = 0, val loadMs: Long = 0,
    ) {
        val ok get() = status == "ok"
        val tokPerSec get() = if (genMs > 0) genTokens * 1000.0 / genMs else 0.0
    }

    class NoModel : Exception("还没有翻译模型：在「本地翻译」里下载或导入")
    class Disabled : Exception("翻译进程多次崩溃，已暂停：在「本地翻译」里重新启用")

    private class Request(
        val text: String, val target: String, val source: String, val context: String,
        val priority: Priority, val timeoutMs: Int, val onPartial: ((String) -> Unit)?, val threads: Int,
    ) {
        /** order in the queue, and the id the process knows the request by (cancel) */
        val seq = nextSeq.incrementAndGet()
        val done = CompletableDeferred<Result>()
        /** cancelled while it was loading the model or on its way to the process */
        @Volatile var cancelled = false
    }

    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val lock = Any()
    private val queue = ArrayList<Request>()  // guarded by lock
    private var running: Request? = null      // guarded by lock
    private val nextSeq = AtomicLong()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null

    /** blocking binder calls run here, outside the worker, so a hung call can be abandoned */
    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** serializes every change of the connection: [ensureLoaded], [releaseNow] */
    private val connMutex = Mutex()
    @Volatile private var service: ITranslateService? = null
    @Volatile private var connection: ServiceConnection? = null
    @Volatile private var loadedKey: String? = null
    @Volatile private var servicePid = 0
    @Volatile private var killing = false
    private var releaseJob: Job? = null  // worker only
    private val holds = AtomicInteger()
    private var app: Context? = null
    private val deathLock = Any()
    private var lastCountedPid = 0  // guarded by deathLock: one crash counted once

    /** the last finished request, load time, process deaths: for the settings and diagnostics */
    @Volatile var last: Result? = null
        private set
    @Volatile var lastLoadMs = 0L
        private set
    @Volatile var lastExit: String? = null
        private set
    @Volatile var loaded = false
        private set

    fun available(ctx: Context): Boolean = MtModels.usable(ctx) != null && !disabled(ctx)

    fun disabled(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        return crashTimes(ctx).count { now - it < CRASH_WINDOW_MS } >= CRASH_LIMIT
    }

    fun resetCrashes(ctx: Context) {
        Prefs.get(ctx).mtCrashes = ""
    }

    private fun crashTimes(ctx: Context) = Prefs.get(ctx).mtCrashes.split(',').mapNotNull { it.toLongOrNull() }

    /**
     * Translates [text] into [target]; [source] is the source language if known ("" otherwise),
     * [context] the previous sentences (captions). Results that are not "ok": "cancelled" (also when
     * a keyboard request took over), "dropped" (a newer caption replaced it), "timeout", "error",
     * "too_long". Throws [NoModel] / [Disabled].
     */
    suspend fun translate(
        context: Context, text: String, target: String, source: String = "", background: String = "",
        priority: Priority = Priority.KEYBOARD, onPartial: ((String) -> Unit)? = null, threads: Int = 0,
    ): Result {
        val ctx = context.applicationContext
        if (MtModels.usable(ctx) == null) throw NoModel()
        if (disabled(ctx)) throw Disabled()
        start(ctx)
        val timeout = if (priority == Priority.KEYBOARD) KEYBOARD_TIMEOUT_MS else CAPTION_TIMEOUT_MS
        val req = Request(text, target, source, background, priority, timeout, onPartial, threads)
        synchronized(lock) {
            if (priority == Priority.CAPTION) {
                // newest captions win: drop the oldest waiting ones
                val waiting = queue.filter { it.priority == Priority.CAPTION }
                if (waiting.size >= CAPTION_QUEUE) {
                    waiting.take(waiting.size - CAPTION_QUEUE + 1).forEach {
                        queue.remove(it)
                        it.done.complete(Result("dropped", "", ""))
                    }
                }
            }
            queue += req
            // a keyboard request does not wait behind a caption sentence
            val r = running
            if (priority == Priority.KEYBOARD && r != null && r.priority == Priority.CAPTION) cancelRunning()
        }
        wake.trySend(Unit)
        return try {
            req.done.await()
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (!queue.remove(req) && running === req) cancelRunning()
            }
            throw e
        }
    }

    /** cancels every caption request, waiting or running */
    fun cancelCaptions() {
        synchronized(lock) {
            queue.filter { it.priority == Priority.CAPTION }.forEach {
                queue.remove(it)
                it.done.complete(Result("cancelled", "", ""))
            }
            if (running?.priority == Priority.CAPTION) cancelRunning()
        }
    }

    /** under lock. A oneway call: never waits for the process, whatever state it is in. */
    private fun cancelRunning() {
        val r = running ?: return
        r.cancelled = true
        val s = service ?: return
        runCatching { s.cancel(r.seq) }
    }

    /** keeps the model loaded (captions on); [release] lets it go again */
    fun hold(context: Context) {
        val ctx = context.applicationContext
        holds.incrementAndGet()
        start(ctx)
        scope.launch { releaseJob?.cancel() }
    }

    fun release(context: Context) {
        if (holds.updateAndGet { (it - 1).coerceAtLeast(0) } == 0) scheduleRelease(context.applicationContext, 15_000L)
    }

    /** starts the process and maps the model in the background (keyboard: the 中→英 button was turned on) */
    fun preload(context: Context) {
        val ctx = context.applicationContext
        if (!available(ctx)) return
        start(ctx)
        scope.launch {
            releaseJob?.cancel()
            runCatching { ensureLoaded(ctx, 0) }.onFailure { Log.w(TAG, "preload failed: ${it.message}") }
            if (holds.get() == 0) scheduleRelease(ctx, Prefs.get(ctx).mtKeepMs)
        }
    }

    /** unloads now (settings: model changed or deleted) */
    fun unload(context: Context) {
        val ctx = context.applicationContext
        scope.launch {
            releaseJob?.cancel()
            releaseNow(ctx, force = true)
        }
    }

    @Synchronized
    private fun start(ctx: Context) {
        if (app == null) {
            app = ctx
            ctx.registerComponentCallbacks(object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    // The app went into the background (cached) list: let the model go now unless
                    // captions need it. Not on TRIM_MEMORY_UI_HIDDEN (20): that only means the
                    // assistant's own screen was closed, and since Android 14 these two are the
                    // only levels delivered (a ">= RUNNING_CRITICAL (15)" test fired on every close).
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && holds.get() == 0) scheduleRelease(ctx, 0)
                }

                override fun onConfigurationChanged(newConfig: Configuration) = Unit
                @Deprecated("Deprecated in Java")
                override fun onLowMemory() = Unit
            })
        }
        if (loopJob?.isActive != true) loopJob = scope.launch { loop(ctx) }
    }

    private suspend fun loop(ctx: Context) {
        while (true) {
            val req = synchronized(lock) {
                // keyboard first, then oldest first
                queue.minWithOrNull(compareBy<Request>({ it.priority.ordinal }, { it.seq }))?.also {
                    queue.remove(it)
                    running = it
                }
            }
            if (req == null) {
                wake.receive()
                continue
            }
            releaseJob?.cancel()
            val res = try {
                run(ctx, req)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "translate failed: ${e.message}")
                Result("error", "", e.message ?: e.javaClass.simpleName)
            } finally {
                synchronized(lock) { running = null }
            }
            if (res.status != "dropped" && res.status != "cancelled") last = res
            req.done.complete(res)
            if (holds.get() == 0) synchronized(lock) { if (queue.isEmpty()) scheduleRelease(ctx, Prefs.get(ctx).mtKeepMs) }
        }
    }

    private suspend fun run(ctx: Context, req: Request): Result {
        if (req.done.isCompleted || req.cancelled) return Result("cancelled", "", "")
        val t0 = SystemClock.elapsedRealtime()
        // a cancel does not stop the load: the request that took over needs the same model
        val s = ensureLoaded(ctx, req.threads)
        val loadMs = SystemClock.elapsedRealtime() - t0
        if (req.cancelled) return Result("cancelled", "", "", loadMs = loadMs)
        val partial = req.onPartial?.let { cb ->
            object : ITranslatePartial.Stub() {
                override fun onPartial(text: String) = cb(text)
            }
        }
        val greedy = Prefs.get(ctx).mtGreedy
        val json = guarded(req.timeoutMs + GRACE_MS) {
            s.translate(req.seq, req.text, req.target, req.source, req.context, greedy, req.timeoutMs, partial)
        } ?: return Result("timeout", "", "翻译卡住，已重启翻译进程")
        val j = JSONObject(json.value)
        return Result(
            j.optString("status"), j.optString("text"), j.optString("error"),
            j.optInt("prompt"), j.optInt("reused"), j.optInt("gen"), j.optLong("promptMs"), j.optLong("genMs"), loadMs,
        )
    }

    private class Box<T>(val value: T)

    /**
     * A blocking call into the process with a watchdog: null if it did not return in time, and then
     * the process has been killed (which also ends the abandoned call with a dead-object error).
     */
    private suspend fun <T> guarded(timeoutMs: Long, block: () -> T): Box<T>? {
        val d = calls.async { Box(remote(block)) }
        val r = withTimeoutOrNull(timeoutMs) { d.await() }
        if (r == null) {
            Log.e(TAG, "native call hangs after $timeoutMs ms: killing the translation process")
            killProcess()
            d.cancel()
        }
        return r
    }

    private inline fun <T> remote(block: () -> T): T = try {
        block()
    } catch (e: RemoteException) {
        throw IllegalStateException("翻译进程意外退出，请重试", e)
    }

    /**
     * Kills the process the hanging call went to. Runs inside or outside [connMutex] (a load or a
     * translation hangs), so it only touches the connection it found: a newer one stays.
     */
    private suspend fun killProcess() {
        val pid = servicePid
        val conn = connection
        killing = true
        if (pid > 0 && pid != Process.myPid()) Process.killProcess(pid)
        lastExit = stamp(System.currentTimeMillis()) + " 原生调用卡住，已由看门狗结束"
        // unbind too: a binding with BIND_AUTO_CREATE would have the system start an empty process
        // again at once; the next request binds anew
        app?.let { ctx -> withContext(NonCancellable + Dispatchers.Main) { unbind(ctx, conn) } }
    }

    // --- process ---------------------------------------------------------------------------------

    private suspend fun ensureLoaded(ctx: Context, threadsOverride: Int): ITranslateService = connMutex.withLock {
        val f = MtModels.usable(ctx) ?: throw NoModel()
        val s = bind(ctx)
        val threads = if (threadsOverride > 0) threadsOverride else Prefs.get(ctx).mtThreads
        val key = "${f.path}/${f.lastModified()}/$threads"
        if (loadedKey == key) return@withLock s
        val t0 = SystemClock.elapsedRealtime()
        val err = guarded(LOAD_TIMEOUT_MS) { s.load(f.path, threads, N_CTX) }
            ?: throw IllegalStateException("模型加载超时，已重启翻译进程")
        err.value?.let { throw IllegalStateException(it) }
        lastLoadMs = SystemClock.elapsedRealtime() - t0
        loadedKey = key
        loaded = true
        Log.i(TAG, "model ready in $lastLoadMs ms")
        s
    }

    /** under [connMutex] */
    private suspend fun bind(ctx: Context): ITranslateService {
        service?.let { if (it.asBinder().isBinderAlive) return it }
        withContext(NonCancellable + Dispatchers.Main) { unbind(ctx, connection) }
        try {
            return withTimeout(BIND_TIMEOUT_MS) { bindWait(ctx) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            withContext(NonCancellable + Dispatchers.Main) { unbind(ctx, connection) }
            throw IllegalStateException("翻译进程启动超时")
        } catch (e: CancellationException) {
            // given up while binding: the half-made binding goes too
            withContext(NonCancellable + Dispatchers.Main) { unbind(ctx, connection) }
            throw e
        }
    }

    private suspend fun bindWait(ctx: Context): ITranslateService = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val conn = object : ServiceConnection {
                private var current: IBinder? = null
                private var pid = 0

                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    // a binding given up meanwhile (it was unbound, a newer one replaced it)
                    if (connection !== this) return
                    val s = ITranslateService.Stub.asInterface(binder)
                    val p = runCatching { s.pid() }.getOrDefault(0)
                    current = binder
                    pid = p
                    service = s
                    killing = false
                    servicePid = p
                    runCatching { binder?.linkToDeath({ onDied(ctx, binder, p) }, 0) }
                    if (cont.isActive) cont.resume(s)
                }

                override fun onServiceDisconnected(name: ComponentName?) = onDied(ctx, current, pid)
            }
            connection = conn
            val ok = runCatching {
                ctx.bindService(
                    Intent(ctx, TranslateService::class.java), conn,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                )
            }.getOrDefault(false)
            if (!ok) {
                // a failed bind must still be unbound, and must not stay the current connection
                unbind(ctx, conn)
                if (cont.isActive) cont.resumeWith(kotlin.Result.failure(IllegalStateException("无法启动翻译进程")))
            }
        }
    }

    /**
     * The process behind [dead] is gone (death notice on a binder thread, or onServiceDisconnected
     * on the main thread: both come for one death, whichever is first handles it). A death of an
     * older process, after an unbind or a restart, is not the current service's and changes nothing.
     */
    private fun onDied(ctx: Context, dead: IBinder?, pid: Int) {
        synchronized(deathLock) {
            val s = service ?: return
            if (dead == null || s.asBinder() !== dead) return
            service = null
            loadedKey = null
            loaded = false
        }
        val intentional = killing
        killing = false
        calls.launch { recordExit(ctx, pid, intentional) }
    }

    /** reads why process [pid] ended (its own record, not the newest of any process) and counts crashes */
    private suspend fun recordExit(ctx: Context, pid: Int, intentional: Boolean) {
        var info: ApplicationExitInfo? = null
        // the system writes the record a moment after the death notice arrives
        for (i in 0 until 6) {
            info = exitInfo(ctx, pid)
            if (info != null) break
            delay(250L * (i + 1))
        }
        if (!intentional) lastExit = info?.let { describeExit(it) } ?: (stamp(System.currentTimeMillis()) + " 退出（系统没有记录原因）")
        Log.w(TAG, "translation process $pid gone: $lastExit")
        if (intentional || info == null || !isCrash(info)) return
        synchronized(deathLock) {
            if (pid == lastCountedPid) return
            lastCountedPid = pid
            val now = System.currentTimeMillis()
            val list = (crashTimes(ctx).filter { now - it < CRASH_WINDOW_MS } + now).takeLast(CRASH_LIMIT)
            Prefs.get(ctx).mtCrashes = list.joinToString(",")
        }
    }

    private fun exitInfo(ctx: Context, pid: Int): ApplicationExitInfo? = if (pid <= 0) null else runCatching {
        ctx.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(ctx.packageName, pid, 1)
            .firstOrNull { it.pid == pid && it.processName.endsWith(":translate") }
    }.getOrNull()

    private fun isCrash(i: ApplicationExitInfo) = when (i.reason) {
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR -> true
        else -> false
    }

    private fun describeExit(i: ApplicationExitInfo): String {
        val r = when (i.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
            ApplicationExitInfo.REASON_CRASH -> "崩溃"
            ApplicationExitInfo.REASON_ANR -> "无响应"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被回收"
            ApplicationExitInfo.REASON_SIGNALED -> "被信号结束（${i.status}）"
            ApplicationExitInfo.REASON_EXIT_SELF -> "正常退出"
            else -> "原因 ${i.reason}"
        }
        return "${stamp(i.timestamp)} $r" + (i.description?.let { "：$it" } ?: "")
    }

    private fun stamp(t: Long) = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(t))

    /** main thread. Unbinds [conn] if it is still the current connection (null: nothing to do). */
    private fun unbind(ctx: Context, conn: ServiceConnection?) {
        if (conn == null) return
        runCatching { ctx.unbindService(conn) }
        if (connection !== conn) return
        connection = null
        service = null
        loadedKey = null
        loaded = false
    }

    private fun scheduleRelease(ctx: Context, afterMs: Long) {
        scope.launch {
            releaseJob?.cancel()
            releaseJob = scope.launch {
                delay(afterMs)
                releaseNow(ctx, force = false)
            }
        }
    }

    /**
     * Frees the model and lets the process go. The state says "not loaded" before release() is
     * sent, so a request coming in meanwhile loads again instead of using a released engine; and
     * nothing in between can be cancelled halfway. [force]: even while requests run (unload).
     */
    private suspend fun releaseNow(ctx: Context, force: Boolean) = connMutex.withLock {
        if (!force && (holds.get() > 0 || synchronized(lock) { queue.isNotEmpty() || running != null })) return@withLock
        val s = service
        val conn = connection ?: return@withLock
        withContext(NonCancellable) {
            loadedKey = null
            loaded = false
            runCatching { s?.release() }
            withContext(Dispatchers.Main) { unbind(ctx, conn) }
        }
        Log.i(TAG, "model released, translation process unbound")
    }

    /**
     * Speed with 2, 3 and 4 threads on the same sentences (zh→en and en→zh), after a warm-up per
     * setting; the model is reloaded for each. JSON {"model", "rows": [{"threads", "tokPerSec",
     * "ms", "tokens", "promptMs", "promptTokens", "engine"}], "best"}; "engine" says which cores
     * were used. Saved for the model it was measured on.
     */
    suspend fun benchmark(context: Context, onProgress: (String) -> Unit): JSONObject {
        val ctx = context.applicationContext
        val model = MtModels.usable(ctx)?.name ?: throw NoModel()
        val rows = org.json.JSONArray()
        var best = 0
        var bestTps = 0.0
        for (n in listOf(2, 3, 4)) {
            onProgress("$n 线程：加载…")
            val warm = translate(ctx, "你好。", "en", "zh", threads = n)
            if (!warm.ok) throw IllegalStateException(warm.error.ifEmpty { warm.status })
            var tokens = 0
            var ms = 0L
            var promptTokens = 0
            var promptMs = 0L
            for ((i, s) in BENCH.withIndex()) {
                onProgress("$n 线程：第 ${i + 1}/${BENCH.size} 句")
                val r = translate(ctx, s.first, s.second, s.third, threads = n)
                if (!r.ok) throw IllegalStateException(r.error.ifEmpty { r.status })
                tokens += r.genTokens
                ms += r.genMs
                promptTokens += r.promptTokens - r.reused
                promptMs += r.promptMs
            }
            val tps = if (ms > 0) tokens * 1000.0 / ms else 0.0
            rows.put(
                JSONObject().put("threads", n).put("tokPerSec", tps).put("ms", ms).put("tokens", tokens)
                    .put("promptMs", promptMs).put("promptTokens", promptTokens).put("engine", describe()),
            )
            if (tps > bestTps * 1.05) { bestTps = tps; best = n }
        }
        val r = JSONObject().put("model", model).put("rows", rows).put("best", best)
        Prefs.get(ctx).mtBench = r.toString()
        return r
    }

    private val BENCH = listOf(
        Triple("这款手机的续航表现非常出色，重度使用一天也没问题。", "en", "zh"),
        Triple("明天下午三点在会议室开会，请大家提前准备好上周的数据。", "en", "zh"),
        Triple("The weather is getting colder, so remember to bring a jacket when you go out tonight.", "zh", "en"),
    )

    /** model and engine as loaded now (diagnostics) */
    suspend fun describe(): String = withContext(worker) { service?.let { runCatching { it.describe() }.getOrNull() } ?: "" }
}
