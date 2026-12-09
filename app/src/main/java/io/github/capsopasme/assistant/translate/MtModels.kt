package io.github.capsopasme.assistant.translate

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext

/**
 * The Hy-MT3 1.8B GGUF files: where they live (app-private, no backup), download (resumable, from
 * ModelScope first, Hugging Face second), import from a file the user picked, verification.
 *
 * Writes only happen here, while downloading or importing: into "<name>.part", flushed and synced,
 * checked against the published size and SHA-256, then renamed into place (a crash can never leave
 * a half file under the real name). A small "<name>.ok" marker remembers the verified size and
 * time, so the hash is not recomputed at every start; each load only checks size and GGUF magic.
 */
object MtModels {
    private const val TAG = "MtModels"
    private const val SPARE_BYTES = 1L shl 30  // keep 1 GB free beyond the model

    enum class Variant(val id: String, val label: String, val file: String, val size: Long, val sha256: String) {
        Q8("q8_0", "Q8_0 · 1.9 GB（推荐，质量最好）", "Hy-MT3-1.8B-Q8_0.gguf", 1_908_528_448L,
            "03e246991a57d31fe01ac203331e032eabd327ffd0098e570411b811f6119af8"),
        Q4("q4_k_m", "Q4_K_M · 1.3 GB（更快更省电，质量略低）", "Hy-MT3-1.8B-Q4_K_M.gguf", 1_348_432_160L,
            "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942");

        companion object {
            fun of(id: String?) = entries.firstOrNull { it.id == id } ?: Q8
        }
    }

    /** download sources, tried in order (the same files: a .part from one resumes from the other) */
    private val SOURCES = listOf(
        "魔搭 ModelScope" to "https://modelscope.cn/models/Tencent-Hunyuan/Hy-MT3-1.8B-GGUF/resolve/master/",
        "Hugging Face" to "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/main/",
    )

    sealed class State {
        data object Idle : State()
        data class Downloading(val v: Variant, val done: Long, val total: Long, val bytesPerSec: Long, val source: String) : State()
        data class Verifying(val v: Variant, val done: Long, val total: Long) : State()
        data class Importing(val done: Long, val total: Long) : State()
        data class Failed(val message: String) : State()
        data class Done(val v: Variant) : State()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private var job: Job? = null
    val busy get() = job?.isActive == true

    fun dir(ctx: Context) = File(ctx.applicationContext.noBackupFilesDir, "mt").apply { mkdirs() }
    fun file(ctx: Context, v: Variant) = File(dir(ctx), v.file)
    private fun part(ctx: Context, v: Variant) = File(dir(ctx), v.file + ".part")
    private fun marker(ctx: Context, v: Variant) = File(dir(ctx), v.file + ".ok")

    /** the variant chosen in the settings */
    fun selected(ctx: Context) = Variant.of(Prefs.get(ctx).mtModel)

    /** verified and still the same file (size and modification time as when it was verified) */
    fun installed(ctx: Context, v: Variant): Boolean {
        val f = file(ctx, v)
        if (!f.isFile || f.length() != v.size) return false
        val m = runCatching { marker(ctx, v).readText().trim() }.getOrNull() ?: return false
        return m == "${v.sha256} ${f.length()} ${f.lastModified()}"
    }

    /** the file to load for the selected variant, after a cheap check (size, GGUF magic); null if none */
    fun usable(ctx: Context): File? {
        val v = selected(ctx)
        val f = file(ctx, v)
        if (!installed(ctx, v)) return null
        // asked for every caption sentence: read the header again only when the file changed
        val key = "${f.path}/${f.length()}/${f.lastModified()}"
        if (key == checked) return f
        val magic = runCatching { FileInputStream(f).use { s -> ByteArray(4).also { s.read(it) } } }.getOrNull()
        if (magic == null || String(magic, Charsets.US_ASCII) != "GGUF") {
            Log.w(TAG, "${f.name}: not a GGUF file any more")
            return null
        }
        checked = key
        return f
    }

    /** path/size/mtime of the last model file whose GGUF header was read */
    @Volatile private var checked: String? = null

    /** bytes of a resumable partial download, 0 if none */
    fun partialBytes(ctx: Context, v: Variant) = part(ctx, v).takeIf { it.isFile }?.length() ?: 0L

    fun delete(ctx: Context, v: Variant) {
        if (busy) return
        listOf(file(ctx, v), part(ctx, v), marker(ctx, v)).forEach { it.delete() }
        _state.value = State.Idle
    }

    fun cancel() {
        job?.cancel()
        // a read blocked on the network only notices the cancel when it times out (30 s): close it
        conn?.let { c -> scope.launch { runCatching { c.disconnect() } } }
    }

    /** the download connection in use, for [cancel] */
    @Volatile private var conn: HttpURLConnection? = null

    private fun freeBytes(dir: File) = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    // --- download ------------------------------------------------------------------------------

    fun download(context: Context, v: Variant) {
        if (busy) return
        val ctx = context.applicationContext
        job = scope.launch {
            val wl = ctx.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "assistant:mt-download")
            wl.acquire(60 * 60 * 1000L)
            try {
                downloadLocked(ctx, v)
                _state.value = State.Done(v)
            } catch (e: CancellationException) {
                _state.value = State.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "download failed", e)
                _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                if (wl.isHeld) wl.release()
            }
        }
    }

    private suspend fun downloadLocked(ctx: Context, v: Variant) {
        if (installed(ctx, v)) return
        val p = part(ctx, v)
        if (p.length() > v.size) p.delete()
        val need = v.size - p.length() + SPARE_BYTES
        val free = freeBytes(dir(ctx))
        if (free < need) throw IOException("存储空间不足：需要 ${gb(need)}，可用 ${gb(free)}")

        var lastError: Exception? = null
        for ((name, base) in SOURCES) {
            try {
                fetch(base + v.file, p, v, name)
                lastError = null
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // cancel() closes the connection: the read then fails with an I/O error, not a
                // cancellation; that is no reason to try the next source
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "$name failed: ${e.message}")
                lastError = IOException("$name：${e.message ?: e.javaClass.simpleName}", e)
            }
        }
        lastError?.let { throw it }
        finish(ctx, v, p)
    }

    /** downloads into [p], resuming from its length */
    private suspend fun fetch(url: String, p: File, v: Variant, source: String) {
        var have = p.length()
        if (have >= v.size) return
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Assistant/1 (Android)")
            if (have > 0) setRequestProperty("Range", "bytes=$have-")
        }
        this.conn = conn
        try {
            val code = conn.responseCode
            when {
                code == 206 -> checkRange(conn.getHeaderField("Content-Range"), have, v.size)
                code == 200 -> have = 0  // the server ignored the range: from the start
                code == 416 && have > 0 -> return  // nothing left to fetch (verified next)
                else -> throw IOException("HTTP $code")
            }
            val len = conn.contentLengthLong
            if (len > 0 && have + len != v.size) throw IOException("文件大小不符（${have + len}）")
            conn.inputStream.use { input ->
                FileOutputStream(p, have > 0).use { out ->
                    if (have == 0L) out.channel.truncate(0)
                    copy(input, out, have, v.size) { done, bps -> _state.value = State.Downloading(v, done, v.size, bps, source) }
                    out.flush()
                    out.fd.sync()
                }
            }
        } finally {
            this.conn = null
            conn.disconnect()
        }
        if (p.length() != v.size) throw IOException("下载中断（${gb(p.length())} / ${gb(v.size)}），可继续")
    }

    /**
     * A resumed download must continue exactly where the .part ends, of the same file: otherwise
     * appending would write up to 1.9 GB that only fails the hash at the end.
     */
    internal fun checkRange(header: String?, have: Long, size: Long) {
        val m = header?.let { Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(it.trim()) }
            ?: throw IOException("服务器没有说明续传位置")
        val start = m.groupValues[1].toLong()
        val total = m.groupValues[3].toLongOrNull()
        if (start != have || (total != null && total != size)) throw IOException("服务器续传位置不符（$header）")
    }

    private suspend fun copy(input: InputStream, out: FileOutputStream, start: Long, total: Long, progress: (Long, Long) -> Unit) {
        val buf = ByteArray(256 * 1024)
        var done = start
        var t0 = SystemClock.elapsedRealtime()
        var mark = done
        var bps = 0L
        progress(done, 0)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            if (done + n > total) throw IOException("文件比预期大")
            out.write(buf, 0, n)
            done += n
            val now = SystemClock.elapsedRealtime()
            if (now - t0 >= 500) {
                bps = (done - mark) * 1000 / (now - t0)
                t0 = now
                mark = done
                progress(done, bps)
            }
        }
        progress(done, bps)
    }

    /** verifies a complete [p] and moves it into place */
    private suspend fun finish(ctx: Context, v: Variant, p: File) {
        val sha = hash(p) { done -> _state.value = State.Verifying(v, done, v.size) }
        if (sha != v.sha256) {
            p.delete()
            throw IOException("校验失败（SHA-256 不符），已删除，请重新下载")
        }
        install(ctx, v, p)
    }

    private fun install(ctx: Context, v: Variant, p: File) {
        val f = file(ctx, v)
        if (!p.renameTo(f)) throw IOException("无法保存模型文件")
        val m = marker(ctx, v)
        val tmp = File(m.path + ".tmp")
        FileOutputStream(tmp).use { o ->
            o.write("${v.sha256} ${f.length()} ${f.lastModified()}\n".toByteArray())
            o.fd.sync()
        }
        if (!tmp.renameTo(m)) throw IOException("无法保存校验记录")
        Log.i(TAG, "${v.file} installed")
    }

    private suspend fun hash(f: File, progress: (Long) -> Unit): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        var done = 0L
        var last = 0L
        FileInputStream(f).use { s ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                done += n
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 300) {
                    last = now
                    progress(done)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // --- import ----------------------------------------------------------------------------------

    /**
     * Copies a GGUF the user picked (e.g. downloaded on a computer) into app storage, if it is one of
     * the known files (size and SHA-256); the variant is recognized from its size.
     */
    fun import(context: Context, uri: Uri) {
        if (busy) return
        val ctx = context.applicationContext
        job = scope.launch {
            var tmp: File? = null
            try {
                val cr = ctx.contentResolver
                val size = cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                val v = Variant.entries.firstOrNull { it.size == size }
                    ?: throw IOException(if (size > 0) "不是 Hy-MT3-1.8B 的 Q8_0 / Q4_K_M 文件（大小 ${gb(size)}）" else "无法读取文件")
                if (installed(ctx, v)) {
                    Prefs.get(ctx).mtModel = v.id  // the same file is here already: use it
                    _state.value = State.Done(v)
                    return@launch
                }
                val free = freeBytes(dir(ctx))
                if (free < v.size + SPARE_BYTES) throw IOException("存储空间不足：需要 ${gb(v.size + SPARE_BYTES)}，可用 ${gb(free)}")
                val p = File(dir(ctx), v.file + ".import")
                tmp = p
                val md = MessageDigest.getInstance("SHA-256")
                (cr.openInputStream(uri) ?: throw IOException("无法读取文件")).use { input ->
                    FileOutputStream(p).use { out ->
                        val buf = ByteArray(1 shl 20)
                        var done = 0L
                        var last = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            done += n
                            val now = SystemClock.elapsedRealtime()
                            if (now - last >= 300) {
                                last = now
                                _state.value = State.Importing(done, v.size)
                            }
                        }
                        out.flush()
                        out.fd.sync()
                    }
                }
                val sha = md.digest().joinToString("") { "%02x".format(it) }
                if (p.length() != v.size || sha != v.sha256) throw IOException("校验失败（SHA-256 不符），文件可能不完整或被修改")
                install(ctx, v, p)
                tmp = null
                Prefs.get(ctx).mtModel = v.id
                _state.value = State.Done(v)
            } catch (e: CancellationException) {
                _state.value = State.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "import failed", e)
                _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                tmp?.delete()
            }
        }
    }

    /** leftovers of interrupted imports (downloads' .part files are kept: they resume) */
    fun cleanup(ctx: Context) {
        if (busy) return
        dir(ctx).listFiles()?.filter { it.name.endsWith(".import") || it.name.endsWith(".ok.tmp") }?.forEach { it.delete() }
    }

    fun gb(bytes: Long) = if (bytes >= 1L shl 30) "%.2f GB".format(bytes / (1L shl 30).toDouble()) else "%.0f MB".format(bytes / (1L shl 20).toDouble())
}
