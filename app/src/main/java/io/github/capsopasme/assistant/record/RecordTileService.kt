package io.github.capsopasme.assistant.record

import android.graphics.drawable.Icon
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Quick-settings tile for the recctl recorder.
 *
 * Passive tile (bound only while the panel is open), drawn from [RecordState], which the daemon
 * keeps current with its pushes. Only when nothing is known (or it is old) does it read the state
 * through root. The recording time is counted on locally from the last state and redrawn once a
 * minute while the panel is open; nothing runs while it is closed.
 *
 * A tap sends an explicit "start" or "stop" (never "toggle": repeated taps can't cancel each other
 * out). Active (recording, paused, starting) → stop; idle → start. Pause, resume and bookmarks are
 * on the settings page (long press).
 */
class RecordTileService : TileService() {
    private var scope: CoroutineScope? = null
    private var ticker: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope = it }
        sc.launch { RecordState.flow.collect { render(it); retick(it) } }
        if (RecordState.current == null || RecordState.age > STALE_MS) {
            sc.launch { read(); render(RecordState.current, read = true) }
        }
    }

    override fun onStopListening() {
        ticker = null
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val s = RecordState.current
        if (s == null || s.proto < RecCtl.PROTO) {
            // unknown or unavailable: read again; a tap never acts on a guess
            AppScope.launch { read(); render(RecordState.current, read = true) }
            return
        }
        val start = !s.active
        val app = applicationContext
        val t0 = SystemClock.elapsedRealtime()
        RecordState.assume(if (start) "starting" else "idle")
        // AppScope: the command must go out even if the panel closes and this service is unbound
        AppScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { if (start) RecCtl.start() else RecCtl.stop() }.getOrNull()
            }
            if (r == null || !r.ok) {
                val msg = r?.let { RecCtl.message(it) } ?: "没有 root"
                Toast.makeText(app, "${if (start) "开始录音" else "停止录音"}：$msg", Toast.LENGTH_LONG).show()
                read()
                return@launch
            }
            // the daemon pushes the new state; read it if no push came (NOTIFY=0, lost broadcast)
            delay(2_500)
            val now = RecordState.current
            if (RecordState.updatedAt < t0 || now == null || now.active != start || now.state == "starting") read()
        }
    }

    private suspend fun read() {
        withContext(Dispatchers.IO) { runCatching { RecCtl.status() } }
    }

    /** Recording: redraw when the shown minute changes. Otherwise nothing to count. */
    private fun retick(s: RecordState.Snapshot?) {
        ticker?.cancel()
        ticker = null
        if (s == null || !s.recording || s.sub.isNotEmpty()) return
        ticker = scope?.launch {
            while (isActive) {
                val e = RecordState.current?.elapsedNow() ?: break
                delay((60 - e % 60) * 1000 + 50)
                render(RecordState.current)
            }
        }
    }

    private fun render(s: RecordState.Snapshot?, read: Boolean = false) {
        val tile = qsTile ?: return
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_record)
        tile.label = getString(R.string.tile_record)
        val sub: String
        when {
            s == null -> {
                tile.state = Tile.STATE_UNAVAILABLE
                sub = RecordState.problem ?: if (read) "未安装录音模块或没有 root" else "读取中…"
            }
            s.proto < RecCtl.PROTO -> { tile.state = Tile.STATE_UNAVAILABLE; sub = "录音模块版本不兼容" }
            s.state == "starting" -> { tile.state = Tile.STATE_ACTIVE; sub = "正在开始…" }
            s.recording -> {
                tile.state = Tile.STATE_ACTIVE
                sub = when (s.sub) {
                    "silenced" -> "输入被静音"
                    "reconnecting" -> "重连麦克风…"
                    else -> "录音中 ${RecordState.shortDuration(s.elapsedNow())}"
                }
            }
            s.paused -> { tile.state = Tile.STATE_ACTIVE; sub = "已暂停·${RecordState.reasonText(s.reason)}" }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                sub = if (s.reason.isEmpty() || s.reason == "user" || s.reason == "quit") "关"
                else "已停止·${RecordState.reasonText(s.reason)}"
            }
        }
        tile.subtitle = sub
        tile.stateDescription = sub
        tile.updateTile()
    }

    companion object {
        private const val STALE_MS = 5 * 60_000L
    }
}
