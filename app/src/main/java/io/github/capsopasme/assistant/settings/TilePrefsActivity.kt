package io.github.capsopasme.assistant.settings

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import io.github.capsopasme.assistant.caption.CaptionSettingsActivity
import io.github.capsopasme.assistant.caption.CaptionTileService
import io.github.capsopasme.assistant.charge.BypassTileService
import io.github.capsopasme.assistant.charge.ChargeSettingsActivity
import io.github.capsopasme.assistant.record.RecordSettingsActivity
import io.github.capsopasme.assistant.record.RecordTileService

/**
 * Long-pressing one of the app's quick-settings tiles: the system looks for the single activity
 * that handles QS_TILE_PREFERENCES in the package, so this one routes by the tile that was pressed
 * (the bypass tile → charge settings, the record tile → recording settings, the caption tile →
 * caption settings, the privacy tiles →
 * the settings screen). Never seen.
 */
class TilePrefsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tile: ComponentName? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_COMPONENT_NAME)
        }
        val target = when (tile?.className) {
            BypassTileService::class.java.name -> ChargeSettingsActivity::class.java
            RecordTileService::class.java.name -> RecordSettingsActivity::class.java
            CaptionTileService::class.java.name -> CaptionSettingsActivity::class.java
            else -> SettingsActivity::class.java
        }
        runCatching { startActivity(Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        finish()
    }
}
