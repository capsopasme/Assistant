package io.github.capsopasme.assistant.privacy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the shields in force while they are on, without polling: system callbacks only, each
 * registered only while its shield is on, in the app's process (which the keep-alive service holds
 * out of the freezer; HyperOS also lists the assistant as never-restricted).
 *
 * - microphone: nothing here — the recctl module keeps the cut-off in force and pushes its state;
 * - cameras: the camera availability callback — cameras appearing mean the HAL is back;
 * - location: the location mode broadcast and the three scan settings.
 *
 * Main thread only.
 */
object PrivacyWatch {
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var camCb: CameraManager.AvailabilityCallback? = null
    private var locOn = false
    private var camJob: Job? = null
    private var locJob: Job? = null

    private val locReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = locationChanged(context.applicationContext)
    }

    private val scanObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            app?.let { locationChanged(it) }
        }
    }

    private fun locationChanged(ctx: Context) {
        locJob?.cancel()
        locJob = AppScope.launch {
            delay(500) // several settings change together: look once they have settled
            PrivacyGuard.onLocationChanged(ctx)
            PrivacyGuard.bump()
        }
    }

    /** Registers / unregisters the callbacks to match the shields that are on. */
    fun sync(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        val wantCam = PrivacyGuard.wanted(ctx, Shield.CAMERA)
        val cm = ctx.getSystemService(CameraManager::class.java)
        if (wantCam && camCb == null && cm != null) {
            val cb = object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(cameraId: String) {
                    // a burst of these when the HAL comes back: act once, after it settles
                    camJob?.cancel()
                    camJob = AppScope.launch {
                        delay(800)
                        // its own job: a later callback must not cancel a cut half way (it waits
                        // its turn and then finds nothing left to do)
                        AppScope.launch { PrivacyGuard.onCamerasAvailable(ctx) }
                    }
                }
            }
            runCatching { cm.registerAvailabilityCallback(cb, main) }
            camCb = cb
        } else if (!wantCam && camCb != null) {
            camCb?.let { cb -> runCatching { cm?.unregisterAvailabilityCallback(cb) } }
            camCb = null
            camJob?.cancel()
        }

        val wantLoc = PrivacyGuard.wanted(ctx, Shield.LOCATION)
        if (wantLoc != locOn) {
            if (wantLoc) {
                runCatching {
                    ContextCompat.registerReceiver(
                        ctx, locReceiver, IntentFilter(LocationManager.MODE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                    for (k in listOf("wifi_scan_always_enabled", "ble_scan_always_enabled", "assisted_gps_enabled")) {
                        ctx.contentResolver.registerContentObserver(Settings.Global.getUriFor(k), false, scanObserver)
                    }
                }
            } else {
                runCatching { ctx.unregisterReceiver(locReceiver) }
                runCatching { ctx.contentResolver.unregisterContentObserver(scanObserver) }
                locJob?.cancel()
            }
            locOn = wantLoc
        }
    }

    fun toast(ctx: Context, text: String) {
        main.post { runCatching { Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_LONG).show() } }
    }
}
