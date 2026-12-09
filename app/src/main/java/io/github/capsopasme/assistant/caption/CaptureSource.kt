package io.github.capsopasme.assistant.caption

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.capsopasme.assistant.system.RootShell
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Runs the root audio capture ([io.github.capsopasme.assistant.root.CaptureTool]) in a `su`
 * process of its own and hands its 16 kHz mono PCM to [onAudio] on the main thread, in 100 ms
 * chunks. [stop] closes its stdin, which ends it (it also ends by itself if this process dies:
 * the pipe closes). Root's process can't be killed from here, so that EOF is the way to end it.
 *
 * One instance per run; callbacks only while it is the running one.
 */
class CaptureSource(
    private val context: Context,
    private val source: String,
    private val onStarted: () -> Unit,
    private val onAudio: (ShortArray) -> Unit,
    /** [afterStart]: it was running (and then broke) rather than failing to start */
    private val onFailed: (message: String, afterStart: Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var process: Process? = null
    @Volatile private var stopped = false

    fun start() {
        val apk = context.applicationInfo.sourceDir
        val cmd = "CLASSPATH=${RootShell.q(apk)} exec /system/bin/app_process /system/bin $TOOL ${RootShell.q(source)} 2>/dev/null"
        Thread({ run(cmd) }, "caption-capture").apply { isDaemon = true; start() }
    }

    private fun run(cmd: String) {
        val p = try {
            ProcessBuilder("su", "-c", cmd).start()
        } catch (e: Exception) {
            fail("没有 root：在 KernelSU 管理器里给「助手」开启超级用户")
            return
        }
        process = p
        if (stopped) {
            close(p)
            return
        }
        // no answer at all within a few seconds: a hung start-up. The process is root's, so killing
        // it may not work: EOF on its stdin makes the tool end itself (it watches stdin from the
        // start), which also ends the read below.
        val watchdog = Thread {
            try {
                Thread.sleep(HANDSHAKE_TIMEOUT_MS)
                if (!started) {
                    runCatching { p.outputStream.close() }
                    p.destroyForcibly()
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        val input = p.inputStream
        try {
            val hello = readLine(input)
            watchdog.interrupt()
            when {
                hello == null -> {
                    fail("抓取声音的进程没有启动（root 被拒绝？）")
                    return
                }
                hello.startsWith("ERR ") -> {
                    fail(hello.removePrefix("ERR ").trim())
                    return
                }
                !hello.startsWith("OK ") -> {
                    fail("抓取声音的进程回答异常：${hello.take(80)}")
                    return
                }
            }
            started = true
            Log.i(TAG, "capture: $hello")
            main.post { if (!stopped) onStarted() }
            pump(input)
            if (!stopped) fail("抓取声音的进程退出了")
        } catch (e: IOException) {
            if (!stopped) fail("抓取声音中断：${e.message ?: "读取失败"}")
        } finally {
            watchdog.interrupt()
            close(p)
        }
    }

    @Volatile private var started = false

    private fun pump(input: InputStream) {
        val bytes = ByteArray(CHUNK * 2)
        while (!stopped) {
            var filled = 0
            while (filled < bytes.size) {
                val n = input.read(bytes, filled, bytes.size - filled)
                if (n < 0) return
                filled += n
            }
            val pcm = ShortArray(CHUNK)
            for (i in 0 until CHUNK) {
                pcm[i] = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
            }
            main.post { if (!stopped) onAudio(pcm) }
        }
    }

    /** a text line, read byte by byte so that nothing of the PCM after it is consumed */
    private fun readLine(input: InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            buf.write(b)
            if (buf.size() > 512) return buf.toString("UTF-8")
        }
    }

    private fun fail(message: String) {
        Log.w(TAG, "capture failed: $message")
        val after = started
        main.post { if (!stopped) onFailed(message, after) }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        process?.let { p -> Thread({ close(p) }, "caption-capture-stop").apply { isDaemon = true; start() } }
    }

    private fun close(p: Process) {
        runCatching { p.outputStream.close() } // EOF on its stdin: it unregisters and exits
        try {
            if (!p.waitFor(1_500, TimeUnit.MILLISECONDS)) p.destroyForcibly()
        } catch (_: InterruptedException) {
            p.destroyForcibly()
        }
        runCatching { p.inputStream.close() }
    }

    companion object {
        private const val TAG = "CaptureSource"
        const val TOOL = "io.github.capsopasme.assistant.root.CaptureTool"
        private const val CHUNK = 1600 // 100 ms at 16 kHz
        private const val HANDSHAKE_TIMEOUT_MS = 8_000L

        /**
         * Checks that the playback capture really hears something: records [seconds] while the
         * user plays something. Returns the tool's PROBE line or its error.
         */
        suspend fun probe(context: Context, source: String, seconds: Int): String {
            val apk = context.applicationInfo.sourceDir
            val r = RootShell.runSeparate(
                "CLASSPATH=${RootShell.q(apk)} /system/bin/app_process /system/bin $TOOL ${RootShell.q(source)} --probe $seconds 2>/dev/null",
                (seconds + 10) * 1000L,
            )
            return r.out.lines().lastOrNull { it.startsWith("PROBE") || it.startsWith("ERR") }
                ?: r.out.ifBlank { "没有输出（root 被拒绝？）" }
        }
    }
}
