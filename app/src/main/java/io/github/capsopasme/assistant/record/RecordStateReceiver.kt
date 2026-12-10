package io.github.capsopasme.assistant.record

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Receives the recctl daemon's state pushes:
 *   cmd activity broadcast -n io.github.capsopasme.assistant/.record.RecordStateReceiver
 *       -a io.github.capsopasme.assistant.action.RECCTL_STATE --es status "key=value lines"
 * Sent only when the state, sub-state, reason or warning changes, plus a last one (daemon=0) when
 * the daemon exits. Guarded by a signature permission, so other apps cannot fake a state (root
 * passes every permission check). Only updates the in-memory state and asks the tiles to redraw
 * (the recording tile, and the microphone privacy tile through [PrivacyGuard.changes]).
 */
class RecordStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val text = intent.getStringExtra("status") ?: return
        if (!RecordState.Snapshot.looksLikeStatus(text)) return
        val s = RecordState.Snapshot.parse(text)
        RecordState.update(s)
        // the microphone cut-off is the module's too: the privacy tile follows it
        io.github.capsopasme.assistant.privacy.PrivacyGuard.onRecctlState(context, s)
        runCatching {
            TileService.requestListeningState(context, ComponentName(context, RecordTileService::class.java))
        }.onFailure { Log.w("RecordState", "tile refresh: ${it.message}") }
    }

    companion object {
        const val ACTION = "io.github.capsopasme.assistant.action.RECCTL_STATE"
    }
}
