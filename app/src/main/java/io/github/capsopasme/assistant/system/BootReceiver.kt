package io.github.capsopasme.assistant.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.capsopasme.assistant.charge.IconSetup
import io.github.capsopasme.assistant.privacy.PrivacyGuard
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.weather.WeatherScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * HyperOS hands the assistant back to 小爱 on boot; re-apply our setup shortly after.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        // boot is one of the moments a foreground service may be started from the background
        KeepAliveService.sync(app)
        // alarms don't survive a reboot (and the keep-alive service may be switched off)
        AppScope.launch(Dispatchers.IO) { runCatching { WeatherScheduler.sync(app) } }
        if (action == Intent.ACTION_BOOT_COMPLETED) {
            // keep ChgCtl's icon.conf current (the process stays: the keep-alive service holds it)
            AppScope.launch(Dispatchers.IO) {
                delay(40_000)
                IconSetup.refreshIfSetUp(app, "开机")
            }
        }
        // right settings are not enough: see that the system really connected the assistant service
        if (Prefs.get(app).keepAssistant) AppScope.launch(Dispatchers.IO) {
            delay(if (action == Intent.ACTION_BOOT_COMPLETED) 40_000 else 12_000)
            if (!AssistantSetup.awaitBound(5_000)) AssistantSetup.rebind(app, if (action == Intent.ACTION_BOOT_COMPLETED) "开机" else "应用更新")
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(25_000) {
                    // HyperOS' own assistant initialisation runs right after boot; go after it
                    if (action == Intent.ACTION_BOOT_COMPLETED) delay(8_000)
                    if (Prefs.get(app).keepAssistant) AssistantSetup.ensure(app, if (action == Intent.ACTION_BOOT_COMPLETED) "开机" else "应用更新")
                }
                // privacy shields: the camera HAL starts with the phone (the boot script normally
                // stopped it again already); an app update rewrites the boot script
                withTimeoutOrNull(20_000) {
                    PrivacyGuard.reconcile(app, if (action == Intent.ACTION_BOOT_COMPLETED) "开机" else "应用更新")
                }
            } catch (e: Exception) {
                Log.w("BootReceiver", "re-apply failed", e)
            } finally {
                pending.finish()
            }
        }
    }
}
