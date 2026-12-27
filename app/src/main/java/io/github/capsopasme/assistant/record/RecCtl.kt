package io.github.capsopasme.assistant.record

import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The recctl KernelSU module (low-power voice recorder), driven through its CLI as root.
 *
 * The daemon owns the recording; this app only sends explicit commands (start / stop / pause /
 * resume, never toggle) and shows the state it pushes. Every command is one short root call in
 * [RootShell]'s shared shell, except the long ones (self-test, restart) which get a `su` of their own.
 */
object RecCtl {
    const val MODDIR = "/data/adb/modules/recctl"
    const val CLI = "$MODDIR/bin/recctl"
    /** the status format this app understands (`v=` in `status --kv`) */
    const val PROTO = 1

    private const val MISSING = "__RECCTL_MISSING__"
    private const val DISABLED = "__RECCTL_DISABLED__"

    /**
     * Reads the state and publishes it to [RecordState]. null = nothing usable: module missing,
     * disabled, no root or the read failed ([RecordState.problem] says which).
     */
    suspend fun status(): RecordState.Snapshot? {
        val r = RootShell.run(
            "if [ ! -x $CLI ] || [ -f $MODDIR/remove ]; then echo $MISSING; " +
                "elif [ -f $MODDIR/disable ]; then echo $DISABLED; " +
                "else $CLI status --kv; fi",
            8_000,
        )
        // exit code 3 = the daemon is not running; the block (daemon=0) is still valid
        val why = when {
            r.out.contains(MISSING) -> "未安装录音模块"
            r.out.contains(DISABLED) -> "录音模块已停用"
            RecordState.Snapshot.looksLikeStatus(r.out) -> null
            RootShell.lastAvailable == false -> "没有 root"
            else -> "读取失败"
        }
        if (why != null) {
            RecordState.unavailable(why)
            return null
        }
        val s = RecordState.Snapshot.parse(r.out)
        RecordState.update(s)
        return s
    }

    /** What [mic] did: [ok] = the module reports the state that was asked for. */
    data class MicReply(val ok: Boolean, val state: RecordState.Snapshot?, val message: String)

    /**
     * Switches the microphone cut-off. The module mutes the microphone in the audio HAL and keeps
     * it muted (calls, WeChat / QQ calls, the voice input method and this app's dictation are let
     * through by the module itself); `on` returns once the HAL reports muted, which can take a few seconds the first
     * time (the module starts its framework helper).
     */
    suspend fun mic(on: Boolean): MicReply {
        val r = RootShell.run(
            "if [ ! -x $CLI ] || [ -f $MODDIR/remove ]; then echo $MISSING; " +
                "elif [ -f $MODDIR/disable ]; then echo $DISABLED; " +
                "else $CLI mic ${if (on) "on" else "off"} --kv 2>&1; fi",
            30_000,
        )
        if (r.out.contains(MISSING)) return MicReply(false, null, "需要录音模块 RecCtl v1.1 以上：麦克风断流由它在系统音频层完成")
        if (r.out.contains(DISABLED)) return MicReply(false, null, "录音模块已停用，请在 KernelSU 管理器里启用")
        if (!RecordState.Snapshot.looksLikeStatus(r.out)) {
            // a module older than v1.1 has no `mic` command: its usage text comes back
            val old = r.out.contains("未知命令") || r.out.contains("unknown")
            return MicReply(false, null, if (old) "录音模块版本过旧，请更新到 v1.1 以上" else message(r))
        }
        val s = RecordState.Snapshot.parse(r.out)
        RecordState.update(s)
        if (s.micProto == 0) return MicReply(false, s, "录音模块版本过旧，请更新到 v1.1 以上")
        val ok = r.ok && s.micShield == on && (if (on) s.mic == "closed" || s.mic == "open" else s.mic == "off")
        val why = r.out.lines().lastOrNull { it.startsWith("失败：") }?.removePrefix("失败：")?.trim()
        return MicReply(ok, s, if (ok) "" else why ?: s.micWarn.ifEmpty { "麦克风断流状态：${s.mic}" })
    }

    /** Starts recording (launches the daemon if needed). Takes a moment: AAudio opens the stream. */
    suspend fun start(): RootShell.Result = RootShell.run("$CLI start", 30_000)

    /** Stops and finishes the file (flush, final page, rename): up to a few seconds. */
    suspend fun stop(): RootShell.Result = RootShell.run("$CLI stop", 35_000)

    suspend fun pause(): RootShell.Result = RootShell.run("$CLI pause", 15_000)

    suspend fun resume(): RootShell.Result = RootShell.run("$CLI resume", 15_000)

    /** A bookmark at the current position, with an optional note (written to the .jsonl). */
    suspend fun mark(note: String): RootShell.Result {
        val n = note.replace('\n', ' ').trim().take(200)
        return RootShell.run(if (n.isEmpty()) "$CLI mark" else "$CLI mark ${RootShell.q(n)}", 8_000)
    }

    /** All settings, KEY → value (from the daemon when it runs, else from the file). */
    suspend fun config(): Map<String, String>? {
        val r = RootShell.run("$CLI config", 8_000)
        if (!r.ok) return null
        val m = LinkedHashMap<String, String>()
        for (line in r.out.lineSequence()) {
            val i = line.indexOf('=')
            if (i > 0 && line.substring(0, i).all { it.isUpperCase() || it == '_' || it.isDigit() }) {
                m[line.substring(0, i)] = line.substring(i + 1).trim()
            }
        }
        return m.takeIf { it.isNotEmpty() }
    }

    /** One line per key: what it does and its range (`recctl config help`). */
    suspend fun configHelp(): String = RootShell.run("$CLI config help", 8_000).out

    /**
     * Changes one setting; the module validates it. The reply says when it applies
     * ("（下次开始录音时生效）" for most keys while recording).
     */
    suspend fun set(key: String, value: String): RootShell.Result {
        require(key.isNotEmpty() && key.all { it.isUpperCase() || it == '_' || it.isDigit() }) { "bad key $key" }
        if (key == "MIC_IME_APPS") forgetDictation()
        return RootShell.run("$CLI set $key ${RootShell.q(value)}", 10_000)
    }

    /**
     * The module lets this app's dictation through while the microphone is cut off. Only a yes is
     * remembered (for this process): a no ends with the module's update, which nothing here sees.
     */
    @Volatile var dictationKnownAllowed = false
        private set

    fun forgetDictation() { dictationKnownAllowed = false }

    /** null = the module can't say (no root, not installed, too old for a cut-off) */
    suspend fun dictationAllowed(pkg: String): Boolean? {
        val r = RootShell.run("$CLI get MIC_IME_APPS", 5_000)
        if (!r.ok) return null
        return listed(r.out, pkg).also { dictationKnownAllowed = it }
    }

    internal fun listed(value: String, pkg: String): Boolean =
        value.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty().split(',').any { it.trim() == pkg }

    suspend fun log(lines: Int): String = RootShell.run("$CLI log $lines", 8_000).out

    /** The newest recordings: duration, size, path. */
    suspend fun list(n: Int): String = RootShell.run("$CLI list $n", 10_000).out

    /** Opens the microphone like a recording would, for [seconds], and reports what it got. */
    suspend fun probe(seconds: Int): RootShell.Result =
        RootShell.runSeparate("$CLI probe $seconds", (seconds + 30) * 1000L)

    /** Restarts the daemon (ends a recording in progress). */
    suspend fun restart(): RootShell.Result = RootShell.runSeparate("$CLI restart", 60_000)

    /** The first line of a failure, without the CLI's "失败：" prefix. */
    fun message(r: RootShell.Result): String =
        r.out.lines().lastOrNull { it.isNotBlank() }?.trim()?.removePrefix("失败：")?.ifBlank { null }
            ?: if (r.code == -1) "没有 root 或超时" else "失败（${r.code}）"

    /** At process start (keep-alive service): learn the state once, so the tile is ready. */
    fun requestState() {
        if (RootShell.lastAvailable == false) return
        AppScope.launch(Dispatchers.IO) { runCatching { status() } }
    }
}
