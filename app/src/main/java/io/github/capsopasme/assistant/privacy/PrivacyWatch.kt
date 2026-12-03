package io.github.capsopasme.assistant.privacy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioManager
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
 * - microphone: the microphone mute broadcast — the system lifting the privacy toggle (an
 *   emergency call does that on purpose) is reported on the tile, never fought;
 * - cameras: the camera availability callback — cameras appearing mean the HAL is back;
 * - location: the location mode broadcast and the three scan settings.
 *
 * Main thread only.
 */
object PrivacyWatch {
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var micOn = false
    private var camCb: CameraManager.AvailabilityCallback? = null
    private var locOn = false
    private var camJob: Job? = null
    private var locJob: Job? = null
    private var micJob: Job? = null

    private val micReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val ctx = context.applicationContext
            micJob?.cancel()
            micJob = AppScope.launch {
                delay(300)
                if (!PrivacyGuard.wanted(ctx, Shield.MIC) || PrivacyGuard.micMuted(ctx)) {
                    PrivacyGuard.bump()
                    return@launch
                }
                // unmuted while the shield is on: the toggle lifted by the system (emergency call,
                // the settings app), or only the audio side reset (a call ending)
                val toggle = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    PrivacyParse.sensorToggle(RootShell.run("dumpsys sensor_privacy", 6_000).out, "MICROPHONE")
                }
                if (toggle == false) {
                    PrivacyGuard.setNote(ctx, Shield.MIC, PrivacyGuard.MIC_LIFTED)
                    PrivacyLog.add(ctx, "麦克风：隐私开关被系统解除（紧急呼叫或系统设置），不强行改回")
                    toast(ctx, "麦克风断流已被系统解除（例如紧急呼叫）。需要时在控制中心重新点一下")
                } else {
                    PrivacyGuard.setNote(ctx, Shield.MIC, "已断开（通话未静音）")
                    PrivacyLog.add(ctx, "麦克风：隐私开关仍开着（$toggle），但系统麦克风静音被重置")
                }
            }
        }
    }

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
        val wantMic = PrivacyGuard.wanted(ctx, Shield.MIC)
        if (wantMic != micOn) {
            if (wantMic) {
                runCatching {
                    ContextCompat.registerReceiver(
                        ctx, micReceiver, IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                }
            } else runCatching { ctx.unregisterReceiver(micReceiver) }
            micOn = wantMic
        }

        val wantCam = PrivacyGuard.wanted(ctx, Shield.CAMERA)
        val cm = ctx.getSystemService(CameraManager::class.java)
        if (wantCam && camCb == null && cm != null) {
            val cb = object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(cameraId: String) {
                    // a burst of these when the HAL comes back: act once, after it settles
                    camJob?.cancel()
                    camJob = AppScope.launch {
                        delay(800)
                        PrivacyGuard.onCamerasAvailable(ctx)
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
