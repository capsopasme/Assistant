package io.github.capsopasme.assistant.record

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The last known state of the recctl daemon, as pushed by its broadcast (only when state, sub-state,
 * reason or warning change: never per second or per speech segment) or read through the CLI.
 * Kept in memory only: the daemon is the source of truth, a stale value is corrected by the next
 * push or read.
 */
object RecordState {

    data class Snapshot(
        val proto: Int,
        /** the daemon process runs (when it doesn't, `start` launches it) */
        val daemon: Boolean,
        /** idle | starting | recording | paused */
        val state: String,
        /** "" | silenced (input muted by the system) | reconnecting (stream lost, reopening) */
        val sub: String,
        /** why it last stopped or paused: user thermal privacy battery storage … */
        val reason: String,
        val warn: String,
        val speaking: Boolean,
        /** wall-clock start (ms since the epoch), 0 = not recording */
        val startedMs: Long,
        /** seconds since the start, at the moment of the read (boot clock: survives clock changes) */
        val elapsedS: Long,
        val speechS: Long,
        val segments: Long,
        val files: Long,
        val bytes: Long,
        val marks: Long,
        /** the .opus file being written (absolute path, /data/media/0/…) */
        val file: String,
        val outDir: String,
        val vad: String,
        val preset: String,
        val xruns: Long,
        /** the microphone cut-off is on (recording pauses while it is) */
        val micBlocked: Boolean,
        /** version of the microphone cut-off protocol; 0 = a module too old to do the cut-off */
        val micProto: Int,
        /** the user switched the microphone cut-off on */
        val micShield: Boolean,
        /** off | starting | closed (cut off) | open (let through for a call / dictation) | fail */
        val mic: String,
        /** why it is open: call | voip:<package> | ime:<package> */
        val micWhy: String,
        val micWarn: String,
        /** recordings kept silent since the cut-off went on */
        val micBlockedN: Long,
        /**
         * the installed module's version (`cli=`, added by the CLI to `status --kv`); differs from
         * [version] while a daemon from before a module update still runs. Empty in pushes.
         */
        val cliVersion: String,
        val autostart: Boolean,
        val version: String,
        /** SystemClock.elapsedRealtime() of the read: elapsed time goes on from here */
        val readAt: Long,
    ) {
        val active get() = state != "idle"
        val recording get() = state == "recording"
        val paused get() = state == "paused"

        /** Seconds recorded so far, counted on locally from the last read (no polling needed). */
        fun elapsedNow(now: Long = SystemClock.elapsedRealtime()): Long =
            if (!active || readAt <= 0L) elapsedS else elapsedS + ((now - readAt).coerceAtLeast(0) / 1000)

        companion object {
            /** `recctl status --kv` and the daemon's broadcast: key=value lines. */
            fun parse(text: String, readAt: Long = SystemClock.elapsedRealtime()): Snapshot {
                val m = HashMap<String, String>()
                for (line in text.lineSequence()) {
                    val i = line.indexOf('=')
                    if (i > 0) m[line.substring(0, i).trim()] = line.substring(i + 1).trim()
                }
                fun b(k: String) = m[k] == "1"
                fun n(k: String) = m[k]?.toLongOrNull() ?: 0L
                val daemon = b("daemon")
                return Snapshot(
                    proto = m["v"]?.toIntOrNull() ?: 0,
                    daemon = daemon,
                    state = if (daemon) m["state"].orEmpty().ifEmpty { "idle" } else "idle",
                    sub = m["sub"].orEmpty(),
                    reason = m["reason"].orEmpty(),
                    warn = m["warn"].orEmpty(),
                    speaking = b("speaking"),
                    startedMs = n("started_ms"),
                    elapsedS = n("elapsed_s"),
                    speechS = n("speech_s"),
                    segments = n("segments"),
                    files = n("files"),
                    bytes = n("bytes"),
                    marks = n("marks"),
                    file = m["file"].orEmpty(),
                    outDir = m["out_dir"].orEmpty(),
                    vad = m["vad"].orEmpty(),
                    preset = m["preset"].orEmpty(),
                    xruns = n("xruns"),
                    micBlocked = b("mic_blocked"),
                    micProto = m["mic_proto"]?.toIntOrNull() ?: 0,
                    micShield = b("mic_shield"),
                    mic = m["mic"].orEmpty().ifEmpty { "off" },
                    micWhy = m["mic_why"].orEmpty(),
                    micWarn = m["mic_warn"].orEmpty(),
                    micBlockedN = n("mic_blocked_n"),
                    cliVersion = m["cli"].orEmpty(),
                    autostart = b("autostart"),
                    version = m["version"].orEmpty(),
                    readAt = readAt,
                )
            }

            /** Is this text a status block at all (and not an error message)? */
            fun looksLikeStatus(text: String) = text.lineSequence().any { it.startsWith("v=") }
        }
    }

    private val state = MutableStateFlow<Snapshot?>(null)
    val flow: StateFlow<Snapshot?> = state.asStateFlow()
    val current: Snapshot? get() = state.value

    /** Why there is no state (module missing, disabled, no root…), shown by the tile; null = unknown. */
    @Volatile var problem: String? = null
        private set

    @Volatile var updatedAt = 0L
        private set

    /** Milliseconds since the last update (Long.MAX_VALUE if never). */
    val age: Long get() = if (updatedAt == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - updatedAt

    fun update(s: Snapshot) {
        updatedAt = SystemClock.elapsedRealtime()
        problem = null
        state.value = s
    }

    /** The module can't be used: no state to show, only why. */
    fun unavailable(why: String) {
        updatedAt = SystemClock.elapsedRealtime()
        problem = why
        state.value = null
    }

    /**
     * Optimistic change while a command is on its way ("starting" after a tap on start, "idle"
     * after stop); the daemon's push or the read that follows confirms or corrects it.
     */
    fun assume(target: String) {
        val s = state.value ?: return
        val now = SystemClock.elapsedRealtime()
        state.value = if (target == "idle") {
            s.copy(state = "idle", sub = "", reason = "user", speaking = false, readAt = now)
        } else {
            s.copy(state = target, sub = "", reason = "", warn = "", elapsedS = 0, readAt = now)
        }
    }

    /**
     * The microphone cut-off for people (tile subtitle), from what the module reports. null when it
     * does not apply (cut-off off, or nothing known yet).
     */
    fun micText(s: Snapshot): String? = when {
        !s.daemon -> "⚠ 录音模块未运行"
        // the module is new enough but its old daemon still runs (updated without a full reboot):
        // turning the cut-off on switches the daemon over
        s.micProto == 0 && oldDaemon(s) -> "⚠ 守护进程还是旧版（点一下切换）"
        s.micProto == 0 -> "⚠ 录音模块版本过旧"
        !s.micShield -> null
        s.mic == "closed" -> "已断开"
        s.mic == "starting" -> "正在断开…"
        s.mic == "fail" -> "⚠ 未生效（点一下重试）"
        s.mic == "open" -> micWhyText(s.micWhy) + "放行"
        else -> null
    }

    /** a daemon older than the installed module answers (see [Snapshot.cliVersion]) */
    fun oldDaemon(s: Snapshot): Boolean = s.cliVersion.isNotEmpty() && s.version.isNotEmpty() && s.cliVersion != s.version

    fun micWhyText(why: String): String {
        val pkg = why.substringAfter(':').substringBefore('@')
        return when {
            why == "call" -> "通话"
            why.startsWith("voip:") -> when (pkg) {
                "com.tencent.mm" -> "微信通话"
                "com.tencent.mobileqq", "com.tencent.tim" -> "QQ 通话"
                else -> "网络通话"
            }
            // this app's own dictation (see voice/MicCutoff)
            why.startsWith("ime:io.github.capsopasme.assistant") -> "助手听写"
            why.startsWith("ime:") -> "输入法"
            else -> ""
        }
    }

    /** Why it stopped or paused, for people. */
    fun reasonText(reason: String): String = when (reason) {
        "", "user" -> "手动"
        "thermal" -> "温度过高"
        "privacy" -> "麦克风断流"
        "battery" -> "电量过低"
        "storage" -> "存储空间不足"
        "storage_error" -> "写入失败"
        "max_hours" -> "达到最长时长"
        "disabled" -> "模块已停用"
        "open_error" -> "无法打开麦克风"
        "error" -> "出错"
        "quit" -> "守护进程退出"
        else -> reason
    }

    /** 75 → "1分钟", 3_900 → "1小时05分" (whole minutes: the tile is redrawn once a minute). */
    fun shortDuration(seconds: Long): String {
        val m = seconds.coerceAtLeast(0) / 60
        return if (m < 60) "${m}分钟" else "${m / 60}小时%02d分".format(m % 60)
    }

    /** 3_905 → "1:05:05", 65 → "1:05". */
    fun clock(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    fun size(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / 1073741824.0)
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "${bytes / 1024} KB"
    }

    /** The daemon's paths are under /data/media/0, which people know as /sdcard. */
    fun userPath(path: String): String = path.replaceFirst(Regex("^/data/media/0(?=/|$)"), "/sdcard")
}
