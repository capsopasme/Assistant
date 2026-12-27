package io.github.capsopasme.assistant.weather

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * When the weather is refreshed without anyone asking. Nothing polls and nothing holds a wake lock:
 *
 * - a periodic job with a wide window, network required and battery not low (the system's own low
 *   battery state). The system runs it together with other work, when the phone is awake anyway;
 * - screen on: if the last refresh is older than the interval, it is done now (the phone is in use,
 *   the radio about to be); HyperOS may put jobs off for a long time, this catches up;
 * - one inexact alarm a day for the daily forecast notification, which normally needs no network
 *   because the stored forecast is recent enough.
 *
 * With refresh set to manual and no daily notification, nothing at all is scheduled.
 */
object WeatherScheduler {
    private const val TAG = "WeatherScheduler"
    private const val JOB_PERIODIC = 7101
    private const val JOB_DAILY = 7102
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE

    /** screen-on check without touching the disk: nothing to do before this (wall clock) */
    @Volatile private var nextCheck = 0L
    private val lock = Mutex()

    /** Makes the schedule match the settings. Cheap and safe to call any time (boot, process start, settings). */
    fun sync(context: Context) {
        val ctx = context.applicationContext
        val prefs = WeatherPrefs(ctx)
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        nextCheck = 0
        val interval = prefs.intervalMs
        if (interval > 0 && prefs.configured && !WeatherStore.get(ctx).halted) {
            // scheduling again would start the period over: only when it changed
            if (js.getPendingJob(JOB_PERIODIC)?.intervalMillis != interval) {
                val job = JobInfo.Builder(JOB_PERIODIC, ComponentName(ctx, WeatherJobService::class.java))
                    .setPeriodic(interval, interval / 2)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build()
                if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "periodic job refused")
            }
        } else js.cancel(JOB_PERIODIC)

        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, WeatherReceiver::class.java).setAction(WeatherReceiver.ACTION_DAILY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (prefs.daily && prefs.configured) {
            val at = DailyRule.next(LocalDateTime.now(), prefs.dailyAt).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            // a ten-minute window lets the system join it with another wake-up; no exact-alarm permission
            am.setWindow(AlarmManager.RTC_WAKEUP, at, 10 * MINUTE, pi)
        } else am.cancel(pi)
    }

    /** the system's own idea of a low battery (what "battery not low" jobs go by); false while charging */
    fun batteryLow(ctx: Context): Boolean {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        return i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0 && i.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
    }

    /** From the keep-alive service. Usually one comparison. */
    fun onScreenOn(context: Context) {
        val t = System.currentTimeMillis()
        if (t < nextCheck && nextCheck - t < 25 * HOUR) return
        kick(context)
    }

    /** Refreshes now if it is time (after [reset]: it is). */
    fun kick(context: Context) {
        val ctx = context.applicationContext
        AppScope.launch(Dispatchers.IO) {
            withTimeoutOrNull(MINUTE) { runCatching { tick(ctx, "亮屏", full = true) } }
        }
    }

    /** The daily alarm went off. */
    suspend fun onDailyAlarm(ctx: Context) {
        sync(ctx) // tomorrow's
        // at a low battery nothing is fetched: last night's forecast has to do
        val low = batteryLow(ctx)
        if (lock.withLock { WeatherNotifier.daily(ctx, mayFetch = false, settle = low) } || low) return
        // no recent forecast stored: fetch one in a job, which has a wake lock and waits for a network
        ctx.getSystemService(JobScheduler::class.java)?.schedule(
            JobInfo.Builder(JOB_DAILY, ComponentName(ctx, WeatherJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
        )
    }

    suspend fun onJob(ctx: Context, jobId: Int) {
        if (jobId == JOB_DAILY) lock.withLock { WeatherNotifier.daily(ctx, mayFetch = true) }
        // a screen-on refresh may have come just before this one
        else tick(ctx, "定时", full = false)
    }

    /**
     * One automatic refresh, if it is time for it: only what the settings need, then the
     * notifications. [full]: the interval must be over; else half of it is enough (the job's own
     * window may open early).
     */
    private suspend fun tick(ctx: Context, why: String, full: Boolean) = lock.withLock {
        val prefs = WeatherPrefs(ctx)
        val store = WeatherStore.get(ctx)
        val t = System.currentTimeMillis()
        val interval = prefs.intervalMs
        val automatic = interval > 0 && prefs.configured && !store.halted
        if (!automatic) {
            // the alarm may have been missed (phone off, no network): it is still due for a few hours
            if (prefs.daily && prefs.configured) WeatherNotifier.daily(ctx, mayFetch = !batteryLow(ctx) && WeatherRepo.online(ctx) && t >= store.pausedUntil)
            nextCheck = t + (if (prefs.daily) 30 * MINUTE else 24 * HOUR)
            return@withLock
        }
        val since = (t - store.lastTick).let { if (it < 0) Long.MAX_VALUE else it }
        val need = if (full) interval else interval / 2
        val waitUntil = maxOf(if (since >= need) 0L else store.lastTick + interval, store.pausedUntil.takeIf { it - t < 25 * HOUR } ?: 0L)
        if (t < waitUntil) {
            nextCheck = waitUntil
            return@withLock
        }
        // checked here for the screen-on way; the job has these as constraints
        if (batteryLow(ctx) || !WeatherRepo.online(ctx)) {
            nextCheck = t + 10 * MINUTE
            if (prefs.daily) WeatherNotifier.daily(ctx, mayFetch = false)
            return@withLock
        }
        val quiet = QuietHours.at(LocalTime.now())
        val rain = prefs.rain && !(quiet && prefs.rainQuiet)
        val want = buildList {
            // at night only warnings matter; the rest is fetched in the morning, or when someone looks
            if (!quiet || rain) { add(Product.NOW); add(Product.DAILY) }
            if (rain) add(Product.RAIN)
            if (prefs.alerts) add(Product.ALERTS)
        }
        if (want.isEmpty()) {
            nextCheck = t + 30 * MINUTE
            if (prefs.daily) WeatherNotifier.daily(ctx, mayFetch = false)
            return@withLock
        }
        try {
            val place = WeatherRepo.refresh(ctx, want) { if (it == Product.DAILY) it.maxAgeMs else 2 * MINUTE }
            store.lastTick = System.currentTimeMillis()
            store.failures = 0
            store.pausedUntil = 0
            store.lastError = null
            nextCheck = store.lastTick + interval
            val s = WeatherRepo.snapshot(ctx, place)
            if (rain) WeatherNotifier.rain(ctx, s, interval)
            if (prefs.alerts) WeatherNotifier.alerts(ctx, place, quiet)
            if (prefs.daily) WeatherNotifier.daily(ctx, mayFetch = false)
        } catch (e: WeatherException) {
            failed(ctx, store, e, System.currentTimeMillis())
            Log.i(TAG, "$why: ${e.message}")
        }
    }

    /** Never hammer a service that says no: QWeather suspends accounts that keep sending failing requests. */
    private fun failed(ctx: Context, store: WeatherStore, e: WeatherException, t: Long) {
        val n = (store.failures + 1).coerceAtMost(20)
        store.failures = n
        store.lastError = e.message
        val wait = when (e.kind) {
            WeatherError.NETWORK, WeatherError.SERVER, WeatherError.NO_DATA -> (10 * MINUTE shl (n - 1).coerceAtMost(4)).coerceAtMost(3 * HOUR)
            WeatherError.RATE, WeatherError.ACCOUNT, WeatherError.CONFIG -> (HOUR shl (n - 1).coerceAtMost(3))
            WeatherError.QUOTA -> 12 * HOUR
        }
        store.pausedUntil = t + wait
        nextCheck = store.pausedUntil
        // refused three times in a row, hours apart: stop until the settings change or a test succeeds
        if (e.kind == WeatherError.CONFIG || (e.kind == WeatherError.ACCOUNT && n >= 3)) {
            store.halted = true
            sync(ctx)
            WeatherNotifier.stopped(ctx, e.message.orEmpty())
        }
    }

    /** The account, the place or the interval changed: forget earlier failures and start over. */
    fun reset(ctx: Context) {
        val store = WeatherStore.get(ctx)
        store.halted = false
        store.failures = 0
        store.pausedUntil = 0
        store.lastTick = 0
        store.lastError = null
        sync(ctx)
    }
}

class WeatherJobService : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val ctx = applicationContext
        work = AppScope.launch(Dispatchers.IO) {
            try {
                withTimeoutOrNull(90_000) { WeatherScheduler.onJob(ctx, params.jobId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WeatherJob", "failed", e)
            }
            // never "needs rescheduling": the period, or the next screen-on, is the retry
            jobFinished(params, false)
        }
        return true
    }

    /** the network went away or the battery ran low: stop, the next period tries again */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return false
    }
}

/** The daily alarm, and a changed time zone (the alarm is a moment, "7:30" is a local time). */
class WeatherReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        when (intent.action) {
            Intent.ACTION_TIMEZONE_CHANGED -> WeatherScheduler.sync(ctx)
            ACTION_DAILY -> {
                val pending = goAsync()
                AppScope.launch(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(8_000) { runCatching { WeatherScheduler.onDailyAlarm(ctx) } }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_DAILY = "io.github.capsopasme.assistant.action.WEATHER_DAILY"
    }
}
