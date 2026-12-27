package io.github.capsopasme.assistant.weather

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import io.github.capsopasme.assistant.privacy.PrivacyGuard
import io.github.capsopasme.assistant.privacy.Shield
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Which place the weather is for: the chosen one, or where the phone is. Following costs almost
 * nothing: it takes the position the system already has, and asks for a new one (cell / WLAN only,
 * never GPS) just when that is hours old. With location switched off or deep-disabled, the last
 * known place simply stays.
 */
object WeatherPlaces {
    private const val TAG = "WeatherPlaces"
    /** moving less than this keeps the place, its name and the stored forecasts */
    private const val MOVED_KM = 3.0
    private const val FRESH_MS = 2 * 3600_000L
    private const val FIX_TIMEOUT_MS = 8_000L

    fun hasLocation(ctx: Context) = granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)
    fun hasBackgroundLocation(ctx: Context) = granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    private fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** The place in use right now, without looking for a new one. */
    fun known(ctx: Context): Place? {
        val prefs = WeatherPrefs(ctx)
        return if (prefs.follow) WeatherStore.get(ctx).followed ?: prefs.place else prefs.place
    }

    /** The place to ask about; may read the position and look its name up with [client]. */
    suspend fun current(ctx: Context, client: QWeatherClient): Place? {
        val known = known(ctx)
        if (!WeatherPrefs(ctx).follow) return known
        val here = position(ctx) ?: return known
        if (known != null && known.at.distanceKm(here) < MOVED_KM) {
            if (WeatherStore.get(ctx).followed == null) WeatherStore.get(ctx).followed = known
            return known
        }
        val at = Coord((here.lat * 100).roundToInt() / 100.0, (here.lon * 100).roundToInt() / 100.0)
        val named = try {
            WeatherParse.places(client.lookup(at.lonLat, 1)).firstOrNull()?.copy(at = at)
        } catch (e: WeatherException) {
            // no name, no reason to show the weather of the place left behind
            if (e.kind == WeatherError.NO_DATA) null else throw e
        } ?: Place("当前位置", at)
        WeatherStore.get(ctx).followed = named
        return named
    }

    private suspend fun position(ctx: Context): Coord? {
        // the user cut location off: don't even ask
        if (PrivacyGuard.wanted(ctx, Shield.LOCATION) || !hasLocation(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        if (!lm.isLocationEnabled) return null
        return try {
            val last = lm.allProviders.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.elapsedRealtimeNanos }
            val best = if (last != null && SystemClock.elapsedRealtimeNanos() - last.elapsedRealtimeNanos < FRESH_MS * 1_000_000) last else fix(lm) ?: last
            best?.let { Coord(it.latitude, it.longitude) }
        } catch (e: SecurityException) {
            Log.w(TAG, "location refused: ${e.message}")
            null
        }
    }

    @SuppressLint("MissingPermission") // checked in position(), which also catches a refusal
    private suspend fun fix(lm: LocationManager): Location? {
        val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER)
            .firstOrNull { it in lm.allProviders && lm.isProviderEnabled(it) } ?: return null
        val request = LocationRequest.Builder(0L).setQuality(LocationRequest.QUALITY_LOW_POWER).setDurationMillis(FIX_TIMEOUT_MS).build()
        return withTimeoutOrNull(FIX_TIMEOUT_MS + 1_000) {
            suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                lm.getCurrentLocation(provider, request, cancel, { it.run() }) { if (cont.isActive) cont.resume(it) }
            }
        }
    }
}
