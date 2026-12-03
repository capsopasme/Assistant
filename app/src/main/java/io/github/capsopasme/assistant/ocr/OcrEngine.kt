package io.github.capsopasme.assistant.ocr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.os.SharedMemory
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import io.github.capsopasme.assistant.BuildConfig
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.min

/**
 * PP-OCRv6 small on MNN, run in the ":ocr" process ([OcrService]); this is the app-side facade.
 *
 * Tuned for "finish fast, then idle": the OCR process is started when a screenshot is about to be
 * taken (its start and the model load overlap the capture), stays while used and for the configured
 * time after (default 3 minutes), then the models are released and the process exits. Images go
 * over as shared memory, a single copy, never through storage. Cancelling a coroutine cancels the
 * native call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object OcrEngine {
    private const val TAG = "OcrEngine"
    private const val REC_CHUNK = 16
    private const val MIN_CONF = 0.5f
    private const val BIND_TIMEOUT_MS = 8_000L

    class MissingModels : Exception("OCR 模型没有打包进这个版本")
    class Failed(message: String) : Exception(message)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val mutex = Mutex()
    private var service: IOcrService? = null
    private var connection: ServiceConnection? = null
    private var loadedKey: String? = null
    private var releaseJob: Job? = null

    /** the last image sent: reused while the same bitmap is being read */
    private var image: Pair<Bitmap, Bundle>? = null
    private var shm: SharedMemory? = null
    /** detection result of the image above: box -> its quad (8 floats) */
    private var quads: Map<Box, FloatArray> = emptyMap()

    /** whether the models are loaded right now (the next OCR starts warm) */
    @Volatile var loaded = false
        private set

    /** starts the OCR process and loads the models in the background (e.g. while capturing) */
    fun preload(context: Context) {
        val app = context.applicationContext
        releaseJob?.cancel()
        scope.launch { runCatching { mutex.withLock { ensureLoaded(app) } }.onFailure { Log.w(TAG, "preload failed", it) } }
    }

    // --- service connection ---------------------------------------------------------------------

    private suspend fun bind(ctx: Context): IOcrService {
        service?.let { if (it.asBinder().isBinderAlive) return it }
        unbindLocked(ctx)
        return try {
            bindWait(ctx)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            unbindLocked(ctx)
            throw Failed("文字识别进程启动超时")
        }
    }

    private suspend fun bindWait(ctx: Context): IOcrService {
        return withTimeout(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val s = IOcrService.Stub.asInterface(binder)
                        service = s
                        runCatching { binder?.linkToDeath({ onDied() }, 0) }
                        if (cont.isActive) cont.resume(s)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) = onDied()
                }
                connection = conn
                val ok = ctx.bindService(
                    Intent(ctx, OcrService::class.java), conn,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                )
                if (!ok && cont.isActive) cont.resumeWith(Result.failure(Failed("无法启动文字识别进程")))
            }
        }
    }

    private fun onDied() {
        Log.w(TAG, "OCR process gone")
        service = null
        loadedKey = null
        loaded = false
    }

    private fun unbindLocked(ctx: Context) {
        connection?.let { runCatching { ctx.unbindService(it) } }
        connection = null
        service = null
        loadedKey = null
        loaded = false
    }

    private fun engineSettings(ctx: Context): OcrCfg {
        val p = Prefs.get(ctx)
        val fp16 = when (p.ocrPrecision) {
            Prefs.OCR_FP16 -> true
            Prefs.OCR_FP32 -> false
            else -> p.ocrFp16Verified == BuildConfig.VERSION_CODE
        }
        return OcrCfg(p.ocrDetThreads, p.ocrDetBig, p.ocrRecThreads, p.ocrRecBig, fp16)
    }

    /** the settings the models run with (next load) */
    fun currentCfg(context: Context) = engineSettings(context.applicationContext)

    private suspend fun ensureLoaded(ctx: Context): IOcrService {
        val s = bind(ctx)
        val c = engineSettings(ctx)
        if (loadedKey == c.key) return s
        val t0 = SystemClock.elapsedRealtime()
        val err = remote { s.load(c.detThreads, c.detBig, c.recThreads, c.recBig, c.fp16) }
        if (err == OcrService.MISSING) throw MissingModels()
        if (err != null) throw Failed(err)
        loadedKey = c.key
        loaded = true
        OcrStats.loadMs = SystemClock.elapsedRealtime() - t0
        OcrStats.coldLoads++
        OcrStats.fp16 = c.fp16
        return s
    }

    private inline fun <T> remote(block: () -> T): T = try {
        block()
    } catch (e: RemoteException) {
        onDied()
        throw Failed("文字识别进程意外退出，请重试")
    }

    /**
     * A blocking call into the OCR process, cancellable: cancelling the coroutine asks the service
     * to stop the native call, which then returns at once.
     */
    private suspend fun <T> call(s: IOcrService, block: (IOcrService) -> T): T = coroutineScope {
        val d = async(Dispatchers.IO) { remote { block(s) } }
        try {
            d.await()
        } catch (e: CancellationException) {
            runCatching { s.cancel() }
            throw e
        }
    }

    // --- images ---------------------------------------------------------------------------------

    private fun imageOf(shot: Bitmap): Bundle {
        image?.let { (b, bundle) -> if (b === shot && !b.isRecycled) return bundle }
        dropImage()
        val stride = shot.rowBytes
        val size = stride * shot.height
        val mem = SharedMemory.create("ocr-shot", size)
        val buf = mem.mapReadWrite()
        try {
            shot.copyPixelsToBuffer(buf)
        } finally {
            SharedMemory.unmap(buf)
        }
        mem.setProtect(OsConstants.PROT_READ)
        val bundle = Bundle().apply {
            putParcelable(OcrService.KEY_SHM, mem)
            putInt(OcrService.KEY_W, shot.width)
            putInt(OcrService.KEY_H, shot.height)
            putInt(OcrService.KEY_STRIDE, stride)
        }
        shm = mem
        image = shot to bundle
        return bundle
    }

    private fun dropImage() {
        shm?.close()
        shm = null
        image = null
        quads = emptyMap()
    }

    private fun detMaxSide(ctx: Context) = if (Prefs.get(ctx).ocrFastDetect) 1280 else 0

    // --- API ------------------------------------------------------------------------------------

    /** text boxes on [shot], in its pixels */
    suspend fun detect(context: Context, shot: Bitmap): List<Box> = mutex.withLock {
        releaseJob?.cancel()
        val ctx = context.applicationContext
        val s = ensureLoaded(ctx)
        val t0 = SystemClock.elapsedRealtime()
        val img = imageOf(shot)
        val arr = call(s) { it.detect(img, detMaxSide(ctx)) } ?: throw Failed("文字检测失败")
        val boxes = ArrayList<Box>(arr.size / 12)
        val map = HashMap<Box, FloatArray>()
        for (i in 0 until arr.size / 12) {
            var b = Box(arr[i * 12].toInt(), arr[i * 12 + 1].toInt(), arr[i * 12 + 2].toInt(), arr[i * 12 + 3].toInt())
            while (map.containsKey(b)) b = b.copy(r = b.r + 1) // two equal boxes: keep both
            map[b] = arr.copyOfRange(i * 12 + 4, i * 12 + 12)
            boxes += b
        }
        quads = map
        OcrStats.detectMs = SystemClock.elapsedRealtime() - t0
        OcrStats.boxes = boxes.size
        boxes
    }

    /**
     * Recognizes [boxes] (from [detect] on the same [shot]) in the given order, a chunk at a time:
     * [onChunk] receives the index of the chunk's first box and its texts ("" when nothing reliable
     * was read), so the overlay can fill in top to bottom.
     */
    suspend fun recognize(
        context: Context, shot: Bitmap, boxes: List<Box>,
        chunk: Int = REC_CHUNK,
        onChunk: suspend (start: Int, texts: List<String>) -> Unit,
    ) {
        val t0 = SystemClock.elapsedRealtime()
        var start = 0
        var first = true
        while (start < boxes.size) {
            val end = min(boxes.size, start + chunk.coerceAtLeast(1))
            val texts = mutex.withLock {
                releaseJob?.cancel()
                val ctx = context.applicationContext
                val s = ensureLoaded(ctx)
                val img = imageOf(shot)
                val q = FloatArray((end - start) * 8)
                for (k in start until end) {
                    val quad = quads[boxes[k]] ?: boxQuad(boxes[k])
                    quad.copyInto(q, (k - start) * 8)
                }
                call(s) { it.recognize(img, q, MIN_CONF) }?.toList() ?: throw Failed("文字识别失败")
            }
            if (first) { OcrStats.firstChunkMs = SystemClock.elapsedRealtime() - t0; first = false }
            onChunk(start, texts)
            start = end
        }
        OcrStats.recognizeMs = SystemClock.elapsedRealtime() - t0
    }

    private fun boxQuad(b: Box) = floatArrayOf(
        b.l.toFloat(), b.t.toFloat(), b.r.toFloat(), b.t.toFloat(), b.r.toFloat(), b.b.toFloat(), b.l.toFloat(), b.b.toFloat(),
    )

    /**
     * All the text on [shot] in reading order, one paragraph per line (for the model). Null when
     * nothing was found.
     */
    suspend fun readText(context: Context, shot: Bitmap): String? {
        val found = detect(context, shot)
        if (found.isEmpty()) return null
        val blocks = Layout.blocks(found)
        val order = blocks.flatMap { it.parts }
        val texts = MutableList<String?>(found.size) { null }
        // nothing is shown along the way: one call (lines of equal width batch together across
        // the whole screen, fewer re-plans of the network, one IPC)
        recognize(context, shot, order.map { found[it] }, chunk = order.size) { start, res ->
            res.forEachIndexed { k, s -> texts[order[start + k]] = s }
        }
        return blocks.map { Layout.text(it, texts) }.filter { it.isNotBlank() }.joinToString("\n").ifBlank { null }
    }

    /** One block of a masked screenshot: where, why, in which colours (in [shot]'s colour space). */
    class PlannedMask(val box: Box, val kind: Int, val fill: Int, val fill2: Int?, val radius: Int)

    class MaskResult(val masks: List<PlannedMask>, val json: JSONObject)

    /**
     * What to mask on [shot] (native: codes, text, checks, a re-read of the masked lines). [config]
     * carries the user's words and options; [withText] keeps the recognized lines in the result
     * (only for the self-check report).
     */
    suspend fun planMasks(context: Context, shot: Bitmap, config: JSONObject, withText: Boolean): MaskResult = mutex.withLock {
        releaseJob?.cancel()
        val ctx = context.applicationContext
        val s = ensureLoaded(ctx)
        val img = imageOf(shot)
        config.put("maxSide", detMaxSide(ctx))
        val out = call(s) { it.planMasks(img, config.toString(), withText) } ?: throw Failed("打码分析失败")
        dropImage()
        val j = JSONObject(out)
        val arr = j.getJSONArray("masks")
        val list = ArrayList<PlannedMask>(arr.length())
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            val b = m.getJSONArray("box")
            list += PlannedMask(
                Box(b.getInt(0), b.getInt(1), b.getInt(2), b.getInt(3)), m.getInt("kind"),
                parseColor(m.getString("fill")), m.optString("fill2").takeIf { it.isNotEmpty() }?.let(::parseColor), m.optInt("radius"),
            )
        }
        val st = j.optJSONObject("maskStats")
        if (st != null) {
            OcrStats.maskMs = st.optLong("totalMs", -1)
            OcrStats.maskVerifyMs = st.optLong("verifyMs", -1)
        }
        MaskResult(list, j)
    }

    private fun parseColor(hex: String): Int = (0xFF000000 or hex.removePrefix("#").toLong(16)).toInt()

    /**
     * Checks whether fp16 arithmetic reads exactly what fp32 reads on this phone (text drawn with
     * its own system font). With the precision setting on "auto", fp16 is used only after this passed
     * for the installed version.
     */
    suspend fun selfTest(context: Context): JSONObject = mutex.withLock {
        val ctx = context.applicationContext
        val s = bind(ctx)
        loadedKey = null
        loaded = false
        val c = engineSettings(ctx)
        val r = JSONObject(call(s) { it.selfTest(c.detThreads, c.detBig, c.recThreads, c.recBig) })
        val p = Prefs.get(ctx)
        p.ocrFp16Verified = if (r.optBoolean("ok")) BuildConfig.VERSION_CODE else -BuildConfig.VERSION_CODE
        p.ocrSelfTest = r.toString()
        r
    }

    /**
     * Times the thread / core / precision settings on a rendered screen in the OCR process (about
     * half a minute); see [OcrBench] for reading the result.
     */
    suspend fun benchmark(context: Context): JSONObject = mutex.withLock {
        val ctx = context.applicationContext
        releaseJob?.cancel()
        val s = bind(ctx)
        loadedKey = null
        loaded = false
        val r = JSONObject(call(s) { it.benchmark() })
        if (r.optString("error") == OcrService.MISSING) throw MissingModels()
        r
    }

    /** the self-test for this version hasn't run yet (precision on "auto") */
    fun selfTestDue(context: Context): Boolean {
        val p = Prefs.get(context)
        return p.ocrPrecision == Prefs.OCR_AUTO && kotlin.math.abs(p.ocrFp16Verified) != BuildConfig.VERSION_CODE
    }

    /** closes the models after the configured time without use (the OCR process then exits) */
    fun scheduleRelease(context: Context) {
        val ctx = context.applicationContext
        val keep = Prefs.get(ctx).ocrKeepMs
        releaseJob?.cancel()
        releaseJob = scope.launch {
            mutex.withLock { dropImage() }
            // a self-test still due runs now, while the process is up (once per version)
            if (selfTestDue(ctx) && service != null) {
                delay(1_500)
                runCatching { selfTest(ctx) }.onFailure { Log.w(TAG, "self-test failed", it) }
            }
            delay(keep)
            mutex.withLock {
                runCatching { service?.release() }
                withContext(Dispatchers.Main) { unbindLocked(ctx) }
                Log.i(TAG, "models released, OCR process unbound")
            }
        }
    }

    /** native timings of the last run (diagnostics) */
    suspend fun nativeStats(context: Context): String = mutex.withLock {
        service?.let { s -> runCatching { s.stats() }.getOrNull() } ?: "{}"
    }
}

/** Timings of the last OCR, for the diagnostics page. */
object OcrStats {
    @Volatile var at = 0L
    @Volatile var captureMs = -1L
    @Volatile var loadMs = -1L
    @Volatile var detectMs = -1L
    @Volatile var firstChunkMs = -1L
    @Volatile var recognizeMs = -1L
    @Volatile var maskMs = -1L
    @Volatile var maskVerifyMs = -1L
    @Volatile var boxes = 0
    @Volatile var warm = false
    @Volatile var coldLoads = 0
    @Volatile var fp16 = false

    fun summary(): String {
        if (at == 0L) return "还没有用过"
        val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))
        fun ms(v: Long) = if (v < 0) "-" else "${v}ms"
        return "$time 截屏 ${ms(captureMs)} · 模型${if (warm) "已在内存" else "加载 ${ms(loadMs)}"}（${if (fp16) "fp16" else "fp32"}） · " +
            "检测 ${ms(detectMs)}（$boxes 处） · 首批文字 ${ms(firstChunkMs)} · 识别完 ${ms(recognizeMs)}" +
            (if (maskMs >= 0) " · 最近一次打码 ${ms(maskMs)}（其中回读 ${ms(maskVerifyMs)}）" else "")
    }
}
