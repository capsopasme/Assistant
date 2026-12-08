package io.github.capsopasme.assistant.caption

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Quick-settings tile for the live bilingual captions. Passive: bound only while the panel is
 * open, drawn from [CaptionController.status]. Long press opens the caption settings.
 */
class CaptionTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope = it }
        sc.launch { CaptionController.status.collect { render() } }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext
        if (!CaptionController.on && !Settings.canDrawOverlays(this)) {
            // a tile may only open an activity this way (and it closes the panel)
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            Toast.makeText(app, "请允许助手「显示在其他应用的上层」，字幕要用", Toast.LENGTH_LONG).show()
            runCatching {
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
                } else {
                    @Suppress("DEPRECATION") startActivityAndCollapse(intent)
                }
            }
            return
        }
        // AppScope: the start must finish even if the panel closes and this service is unbound
        AppScope.launch {
            val r = CaptionController.toggle(app)
            if (!r.ok) Toast.makeText(app, r.message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_caption)
        tile.label = getString(R.string.tile_caption)
        tile.state = if (CaptionController.on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val sub = CaptionController.describe(this)
        tile.subtitle = sub
        tile.stateDescription = sub
        tile.updateTile()
    }
}
