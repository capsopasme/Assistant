package io.github.capsopasme.assistant.system

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.charge.ChargeHints
import io.github.capsopasme.assistant.charge.IconSetup
import io.github.capsopasme.assistant.privacy.PrivacyGuard
import io.github.capsopasme.assistant.privacy.PrivacyWatch
import io.github.capsopasme.assistant.record.RecCtl
import io.github.capsopasme.assistant.settings.SettingsActivity
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.voice.VoiceInput
import io.github.capsopasme.assistant.weather.WeatherScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the assistant's process out of the freezer.
 *
 * HyperOS (and Android's cached-app freezer) freeze background processes. The power key reaches
 * the assistant through a one-way binder call; to a frozen process that call is only queued, so
 * the press does nothing and the panel pops up later, when the app is next opened. A foreground
 * service is the documented way to stay unfrozen. It does no work at all: no wake lock, no timer,
 * no CPU while idle. Its notification is not shown (no notification permission, or the channel
 * switched off, see [hideNotification]); it only appears in the system's list of active apps.
 *
 * It also watches the two settings the power key depends on (voice_interaction_service and
 * long_press_power_key). The system can clear the first one by itself, which unbinds the
 * assistant service, so nothing else in the app would notice. A content observer costs nothing
 * while idle: it only fires when the setting is written.
 */
class KeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recheck = Runnable {
        if (!Prefs.get(this).keepAssistant) return@Runnable
        scope.launch {
            runCatching { AssistantSetup.ensure(applicationContext, "设置被改动") }
                .onFailure { Log.w(TAG, "ensure failed", it) }
        }
    }
    private val settingsObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            // the system often writes several settings in a row: check once it has settled
            handler.removeCallbacks(recheck)
            handler.postDelayed(recheck, 3_000)
        }
    }

    /**
     * Screen / power events for ChgCtl's "bypass while the screen is on" rule, and SystemUI
     * updates (the bypass icon's resource id changes with them). Registered here, at runtime:
     * these broadcasts can't reach a manifest receiver, and a registered receiver costs nothing
     * while idle.
     */
    private val chargeEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    ChargeHints.onScreen(context)
                    WeatherScheduler.onScreenOn(context)
                }
                Intent.ACTION_SCREEN_OFF -> ChargeHints.onScreen(context)
                Intent.ACTION_POWER_CONNECTED -> ChargeHints.onPower(context)
                Intent.ACTION_PACKAGE_REPLACED -> if (intent.data?.schemeSpecificPart == "com.android.systemui") {
                    scope.launch {
                        delay(10_000) // let SystemUI come back up
                        IconSetup.refreshIfSetUp(applicationContext, "系统界面更新")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        runCatching {
            val flags = ContextCompat.RECEIVER_NOT_EXPORTED // system broadcasts still arrive
            ContextCompat.registerReceiver(this, chargeEvents, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }, flags)
            ContextCompat.registerReceiver(
                this, chargeEvents,
                IntentFilter(Intent.ACTION_PACKAGE_REPLACED).apply { addDataScheme("package") }, flags,
            )
        }.onFailure { Log.w(TAG, "could not watch screen/power: ${it.message}") }
        // learn ChgCtl's state (auto rule, plug state) so screen hints go out only when needed
        ChargeHints.requestState()
        // recctl's state once, so the record tile and the settings summary are ready
        RecCtl.requestState()
        // keep Audio Input's recognizer (and its loaded model) bound while we are alive
        VoiceInput.setResident(this, Prefs.get(this).voiceResident)
        // privacy shields: their watches live in this process; after a restart of the process
        // (or a boot) check that what should be in force still is
        PrivacyWatch.sync(this)
        if (PrivacyGuard.anyWanted(this)) {
            scope.launch {
                delay(3_000)
                runCatching { PrivacyGuard.reconcile(applicationContext, "进程启动") }
                    .onFailure { Log.w(TAG, "privacy reconcile failed", it) }
            }
        }
        // the weather job and alarm, should the system have dropped them (force stop, app update)
        scope.launch { runCatching { WeatherScheduler.sync(applicationContext) }.onFailure { Log.w(TAG, "weather schedule failed", it) } }
        // three-finger swipe up: HyperOS' own action for it is switched off while ours is on
        scope.launch { runCatching { GestureSetup.sync(applicationContext) }.onFailure { Log.w(TAG, "gesture setup failed", it) } }
        runCatching {
            contentResolver.registerContentObserver(Settings.Secure.getUriFor("voice_interaction_service"), false, settingsObserver)
            contentResolver.registerContentObserver(Settings.Secure.getUriFor("assistant"), false, settingsObserver)
            contentResolver.registerContentObserver(Settings.System.getUriFor("long_press_power_key"), false, settingsObserver)
        }.onFailure { Log.w(TAG, "could not watch the assistant settings: ${it.message}") }
    }

    override fun onDestroy() {
        instance = null
        runCatching { unregisterReceiver(chargeEvents) }
        runCatching { contentResolver.unregisterContentObserver(settingsObserver) }
        handler.removeCallbacks(recheck)
        scope.cancel()
        VoiceInput.setResident(this, false)
        super.onDestroy()
    }

    /** While dictating, the foreground service also covers the microphone. */
    private fun updateTypes(microphone: Boolean) {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
            (if (microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try {
            startForeground(NOTIFICATION_ID, notification(), types)
        } catch (e: Exception) {
            // not allowed right now (e.g. no visible window): recording still works while the
            // assistant window is showing
            Log.w(TAG, "foreground type change refused: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first in every case: a service started with startForegroundService()
        // that stops without it crashes the app
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Prefs.get(this).keepAlive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "保持可唤起", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "让长按电源键随时都能唤起助手"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("助手")
            .setContentText("长按电源键随时可唤起")
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
            .build()
    }

    companion object {
        private const val TAG = "KeepAliveService"
        const val CHANNEL = "keep_alive"
        private const val NOTIFICATION_ID = 1

        @Volatile private var instance: KeepAliveService? = null

        /** Adds / removes the microphone type while the assistant is listening. Main thread. */
        fun setMicrophone(on: Boolean) {
            instance?.updateTypes(on)
        }

        private const val TOOL = "io.github.capsopasme.assistant.root.NotifyTool"

        fun notificationHidden(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL)
                ?.let { it.importance == NotificationManager.IMPORTANCE_NONE } ?: true

        /**
         * This service's notification stays out of sight only while the app has no notification
         * permission. Once the weather gets it, the channel is switched off the way the user could
         * do it in the system settings (an app can't for its own foreground service: the system
         * raises the channel again). Without root it is left to the user, see the weather settings.
         */
        fun hideNotification(context: Context) {
            val app = context.applicationContext
            if (!Prefs.get(app).keepAlive) return
            AppScope.launch(Dispatchers.IO) {
                // now allowed to be shown: post it once, so the channel is in its final state
                sync(app)
                // the first attempt can be undone by the system's one-time raise; it then stays
                repeat(2) {
                    delay(1_000)
                    if (notificationHidden(app) || !RootShell.available()) return@launch
                    val r = RootShell.run(
                        "CLASSPATH=${RootShell.q(app.applicationInfo.sourceDir)} /system/bin/app_process /system/bin $TOOL " +
                            "mute ${app.packageName} ${app.applicationInfo.uid} $CHANNEL", 15_000,
                    )
                    if (!r.ok) Log.w(TAG, "keep-alive notification not hidden: ${r.out.take(200)}")
                    sync(app)
                }
            }
        }

        /** Starts or stops the service to match the setting. Safe to call from anywhere. */
        fun sync(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, KeepAliveService::class.java)
            if (Prefs.get(app).keepAlive) {
                // may be refused when called from the background without an exemption; the
                // assistant window, the settings screen and boot all qualify
                runCatching { app.startForegroundService(intent) }
                    .onFailure { Log.w(TAG, "could not start: ${it.message}") }
            } else {
                app.stopService(intent)
            }
        }
    }
}
