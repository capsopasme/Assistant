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
        return RootShell.run("$CLI set $key ${RootShell.q(value)}", 10_000)
    }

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

    /**
     * The microphone cut-off was just switched: let the daemon look at its guards now instead of
     * at its next tick (pauses a recording at once, resumes it as soon as the cut-off is lifted).
     * Never starts the daemon; nothing at all when the module isn't installed.
     */
    fun recheckSoon() {
        if (RootShell.lastAvailable == false) return
        AppScope.launch(Dispatchers.IO) {
            runCatching {
                RootShell.run("[ -x $CLI ] && [ -S /dev/recctl/sock ] && $CLI recheck >/dev/null 2>&1; true", 8_000)
            }
        }
    }

    /** At process start (keep-alive service): learn the state once, so the tile is ready. */
    fun requestState() {
        if (RootShell.lastAvailable == false) return
        AppScope.launch(Dispatchers.IO) { runCatching { status() } }
    }
}
