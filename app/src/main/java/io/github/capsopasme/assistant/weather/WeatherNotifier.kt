package io.github.capsopasme.assistant.weather

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.capsopasme.assistant.R
import java.time.LocalDate
import java.time.LocalDateTime

/** Puts the decisions of WeatherRules on screen. Called with the scheduler's lock held. */
object WeatherNotifier {
    private const val CH_DAILY = "weather_daily"
    private const val CH_RAIN = "weather_rain"
    /** two channels, so each can be given its own sound or be silenced in the system settings */
    private const val CH_SEVERE = "weather_alert_severe"
    private const val CH_ALERT = "weather_alert"
    private const val CH_STATUS = "weather_status"
    private const val GROUP_ALERTS = "weather_alerts"
    private const val ID_DAILY = 20
    private const val ID_RAIN = 21
    private const val ID_STATUS = 22
    /** with the warning's id as tag */
    private const val ID_ALERT = 23
    private const val HOUR = 3600_000L
    private const val MAX_ALERTS = 6

    fun allowed(ctx: Context): Boolean =
        (android.os.Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            nm(ctx).areNotificationsEnabled()

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    private fun channel(ctx: Context, id: String) {
        val nm = nm(ctx)
        if (nm.getNotificationChannel(id) != null) return
        val (name, importance) = when (id) {
            CH_DAILY -> "每日天气预报" to NotificationManager.IMPORTANCE_DEFAULT
            CH_RAIN -> "降水提醒" to NotificationManager.IMPORTANCE_HIGH
            CH_SEVERE -> "气象预警（橙色、红色）" to NotificationManager.IMPORTANCE_HIGH
            CH_ALERT -> "气象预警（蓝色、黄色）" to NotificationManager.IMPORTANCE_DEFAULT
            else -> "天气更新状态" to NotificationManager.IMPORTANCE_LOW
        }
        nm.createNotificationChannel(NotificationChannel(id, name, importance))
    }

    private fun builder(ctx: Context, channel: String, title: String, text: String): Notification.Builder {
        channel(ctx, channel)
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, WeatherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(ctx, channel).setSmallIcon(R.drawable.ic_weather).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).setShowWhen(true)
    }

    /**
     * The daily forecast, if it is due and wasn't shown yet.
     * @param mayFetch get a new forecast when the stored one is old
     * @param settle there won't be a newer one soon: an older forecast (up to a day and a half) will do
     * @return nothing more to do (shown now or before, or not due); false = try again later
     */
    suspend fun daily(ctx: Context, mayFetch: Boolean, settle: Boolean = false): Boolean {
        val prefs = WeatherPrefs(ctx)
        val store = WeatherStore.get(ctx)
        if (!prefs.daily) return true
        val time = LocalDateTime.now()
        val due = DailyRule.due(time, prefs.dailyAt, store.dailyShown) ?: return true
        val target = due.day
        if (!allowed(ctx)) return true
        var place = WeatherPlaces.known(ctx)
        if (mayFetch) try {
            place = WeatherRepo.refresh(ctx, listOf(Product.DAILY)) { 6 * HOUR }
        } catch (e: WeatherException) {
            // an older forecast is still better than none
        }
        if (place == null) return false
        val s = WeatherRepo.snapshot(ctx, place)
        val age = System.currentTimeMillis() - s.daysAt
        val day = s.days.firstOrNull { it.date == target } ?: return false
        // waited half an hour for a newer one: enough
        val anyWillDo = mayFetch || settle || time > due.since.plusMinutes(30)
        if (age > (if (anyWillDo) 36 else 6) * HOUR) return false
        val (title, body) = WeatherText.daily(place.name, day, s.days.firstOrNull { it.date == target.minusDays(1) }, LocalDate.now())
        nm(ctx).notify(ID_DAILY, builder(ctx, CH_DAILY, title, body).setTimeoutAfter(16 * HOUR).build())
        store.dailyShown = target
        return true
    }

    fun rain(ctx: Context, s: Snapshot, intervalMs: Long) {
        val slots = s.rain ?: return
        val t = System.currentTimeMillis()
        val store = WeatherStore.get(ctx)
        val e = RainRule.next(slots, t)
        val (say, until) = RainRule.decide(e, t, store.rainCovered, intervalMs)
        if (say && e != null && allowed(ctx)) {
            nm(ctx).notify(
                ID_RAIN,
                builder(ctx, CH_RAIN, "${if (e.snow) "🌨️" else "🌧️"} ${WeatherText.rainTitle(e, t)}", "${s.place.name} · ${WeatherText.rainBody(e, t)}")
                    // outdated once the rain is over; the system removes it by itself
                    .setTimeoutAfter((until - t).coerceIn(10 * 60_000L, 3 * HOUR)).build(),
            )
        }
        store.rainCovered = until
    }

    fun alerts(ctx: Context, place: Place, quiet: Boolean) {
        val t = System.currentTimeMillis()
        val store = WeatherStore.get(ctx)
        val stored = store.read(Product.ALERTS, place.at) ?: return
        // not fetched just now (not available for this place): what is on screen stays until it expires
        if (t - stored.at > 10 * 60_000L) return
        val plan = AlertRule.plan(WeatherParse.alerts(stored.body), store.posted, t)
        val nm = nm(ctx)
        for (tag in plan.cancel) nm.cancel(tag, ID_ALERT)
        // without the permission nothing is recorded as shown, so it appears once it is granted
        if (!allowed(ctx)) return
        for (p in plan.post.take(MAX_ALERTS)) {
            val a = p.alert
            val severe = a.rank >= 3
            val body = WeatherText.alertBody(a).ifEmpty { a.sender }
            val b = builder(ctx, if (severe) CH_SEVERE else CH_ALERT, "⚠ ${WeatherText.alertTitle(a)}", body)
                .setCategory(Notification.CATEGORY_ALARM.takeIf { severe } ?: Notification.CATEGORY_STATUS)
                .setGroup(GROUP_ALERTS).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setSubText(place.name).setAutoCancel(false).setOnlyAlertOnce(!p.loud)
                .setWhen(a.issued.takeIf { it > 0 } ?: t)
            a.expires?.let { b.setTimeoutAfter((it - t).coerceAtLeast(60_000)) }
            // a minor warning, or an update that says nothing worse, must not wake anyone at night
            if (!p.loud || (quiet && !severe)) silent(b)
            nm.notify(p.tag, ID_ALERT, b.build())
        }
        store.posted = plan.state
    }

    /** No sound, vibration or heads-up for this one notification, whatever its channel does. */
    private fun silent(b: Notification.Builder) {
        // what NotificationCompat.setSilent does: a group whose summary (which doesn't exist) would alert
        b.setGroup("silent").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
    }

    /** Warnings that silently stop coming are worse than none: say once that the refresh gave up. */
    fun stopped(ctx: Context, why: String) {
        val prefs = WeatherPrefs(ctx)
        if (!prefs.anyNotification || !allowed(ctx)) return
        nm(ctx).notify(
            ID_STATUS,
            builder(ctx, CH_STATUS, "天气已停止自动更新", "$why\n改正后在 设置 → 天气 里点「测试连接」即可恢复。").build(),
        )
    }

    /** Another place, or a notification type switched off: what is on screen no longer applies. */
    fun clear(ctx: Context, daily: Boolean = false, rain: Boolean = false, alerts: Boolean = false) {
        val nm = nm(ctx)
        val store = WeatherStore.get(ctx)
        if (daily) nm.cancel(ID_DAILY)
        if (rain) { nm.cancel(ID_RAIN); store.rainCovered = 0 }
        if (alerts) {
            for (p in store.posted) nm.cancel(p.tag, ID_ALERT)
            store.posted = emptyList()
        }
        nm.cancel(ID_STATUS)
    }
}
