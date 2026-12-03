package io.github.capsopasme.assistant.privacy

import android.graphics.drawable.Icon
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
 * Quick-settings tiles for the privacy shields. Passive: bound only while the panel is open,
 * drawn from [PrivacyGuard] (no root needed to draw them). A tap sends an explicit target state
 * ("断开" / "恢复", never "toggle"), shows it at once and the tile follows the real outcome.
 * Turning a shield off — giving the microphone, cameras or location back — needs the phone
 * unlocked, like the system's own privacy tiles; turning one on works from the lock screen.
 */
abstract class ShieldTileService(private val shield: Shield, private val iconRes: Int) : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope = it }
        sc.launch { PrivacyGuard.changes.collect { render() } }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val block = PrivacyGuard.tapBlocks(this, shield)
        if (!block && isLocked) {
            unlockAndRun { act(false) }
            return
        }
        act(block)
    }

    private fun act(block: Boolean) {
        val app = applicationContext
        // AppScope: the command must finish even if the panel closes and this service is unbound
        AppScope.launch {
            val r = PrivacyGuard.set(app, shield, block)
            if (!r.ok) Toast.makeText(app, r.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val v = PrivacyGuard.tileView(this, shield)
        tile.icon = Icon.createWithResource(this, iconRes)
        tile.label = shield.tileLabel
        tile.state = if (v.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = v.subtitle
        tile.stateDescription = v.subtitle
        tile.updateTile()
    }
}

class MicTileService : ShieldTileService(Shield.MIC, R.drawable.ic_tile_mic_off)
class CameraTileService : ShieldTileService(Shield.CAMERA, R.drawable.ic_tile_camera_off)
class LocationTileService : ShieldTileService(Shield.LOCATION, R.drawable.ic_tile_location_off)
