package io.github.capsopasme.assistant.weather

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import android.util.Log
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.util.SecretStore
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalTime

/** What the service offers; [maxAgeMs]: older than this is fetched again when someone looks at it. */
enum class Product(val file: String, val maxAgeMs: Long) {
    NOW("now", 10 * 60_000L),
    HOURLY("hourly", 60 * 60_000L),
    DAILY("daily", 3 * 3600_000L),
    RAIN("rain", 5 * 60_000L),
    ALERTS("alerts", 10 * 60_000L),
}

data class Stored(val at: Long, val place: Coord, val body: JSONObject)

/** The weather settings; the keys are shared with res/xml/weather_preferences.xml. */
class WeatherPrefs(context: Context) {
    val sp: SharedPreferences = Prefs.get(context).sp

    val host: String get() = sp.getString(HOST, "").orEmpty()
    fun account() = QWeatherAccount(
        host = host,
        credentialId = sp.getString(CREDENTIAL, "").orEmpty().trim(),
        projectId = sp.getString(PROJECT, "").orEmpty().trim(),
        developerId = sp.getString(DEVELOPER, "").orEmpty().trim(),
        key = SigningKey.decode(SecretStore.decrypt(sp.getString(KEY, null))),
    )

    /** without touching the keystore: is there anything to work with at all? */
    val configured: Boolean
        get() = listOf(HOST, CREDENTIAL, PROJECT, DEVELOPER, KEY).all { !sp.getString(it, null).isNullOrBlank() }

    fun setKey(key: SigningKey?) = sp.edit().apply {
        if (key == null) remove(KEY) else putString(KEY, SecretStore.encrypt(key.encoded()))
    }.apply()

    /** automatic refresh, 0 = only when someone looks */
    val intervalMs: Long get() = (sp.getString(INTERVAL, null)?.toLongOrNull() ?: 60L).coerceIn(0, 24 * 60) * 60_000L
    val daily get() = sp.getBoolean(DAILY, false)
    val dailyAt: LocalTime get() = parseTime(sp.getString(DAILY_AT, null)) ?: LocalTime.of(7, 30)
    val rain get() = sp.getBoolean(RAIN, false)
    val rainQuiet get() = sp.getBoolean(RAIN_QUIET, true)
    val alerts get() = sp.getBoolean(ALERTS, false)
    val anyNotification get() = daily || rain || alerts
    val follow get() = sp.getBoolean(FOLLOW, false)
    var place: Place?
        get() = Place.fromJson(sp.getString(PLACE, null))
        set(v) = sp.edit().putString(PLACE, v?.toJson()).apply()

    companion object {
        const val HOST = "weather_host"
        const val PROJECT = "weather_project"
        const val CREDENTIAL = "weather_credential"
        const val DEVELOPER = "weather_developer"
        const val KEY = "weather_key"
        const val INTERVAL = "weather_interval"
        const val DAILY = "weather_daily"
        const val DAILY_AT = "weather_daily_at"
        const val RAIN = "weather_rain"
        const val RAIN_QUIET = "weather_rain_quiet"
        const val ALERTS = "weather_alerts"
        const val FOLLOW = "weather_follow"
        const val PLACE = "weather_place"

        fun parseTime(s: String?): LocalTime? = runCatching { LocalTime.parse(s!!) }.getOrNull()
    }
}

/**
 * The last answers (one small file per product) and what the notifications have already said.
 * Files are written atomically: a process killed mid-write leaves the previous answer.
 */
class WeatherStore private constructor(private val app: Context) {
    private val dir = File(app.noBackupFilesDir, "weather")
    private val sp = app.getSharedPreferences("weather_state", Context.MODE_PRIVATE)

    fun read(p: Product): Stored? = runCatching {
        val f = File(dir, p.file)
        if (!f.exists()) return null
        val o = JSONObject(String(AtomicFile(f).readFully(), Charsets.UTF_8))
        Stored(o.getLong("at"), Coord(o.getDouble("lat"), o.getDouble("lon")), o.getJSONObject("body"))
    }.onFailure { Log.w(TAG, "cannot read ${p.file}: ${it.message}") }.getOrNull()

    /** [read], if it is about [place] */
    fun read(p: Product, place: Coord): Stored? = read(p)?.takeIf { it.place == place }

    fun write(p: Product, place: Coord, body: JSONObject, at: Long) {
        dir.mkdirs()
        val f = AtomicFile(File(dir, p.file))
        val o = JSONObject().put("at", at).put("lat", place.lat).put("lon", place.lon).put("body", body)
        val s = f.startWrite()
        try {
            s.write(o.toString().toByteArray(Charsets.UTF_8))
            f.finishWrite(s)
        } catch (e: Exception) {
            f.failWrite(s)
            throw e
        }
    }

    /** the place followed last ("跟随当前位置") */
    var followed: Place?
        get() = Place.fromJson(sp.getString("followed", null))
        set(v) = sp.edit().putString("followed", v?.toJson()).apply()

    /** last automatic refresh that went through / failures in a row / not before / given up because */
    var lastTick: Long by long("last_tick")
    var failures: Int
        get() = sp.getInt("failures", 0)
        set(v) = sp.edit().putInt("failures", v).apply()
    var pausedUntil: Long by long("paused_until")
    var lastError: String?
        get() = sp.getString("last_error", null)
        set(v) = sp.edit().putString("last_error", v).apply()
    /** the account was refused repeatedly: automatic refresh is off until something changes */
    var halted: Boolean
        get() = sp.getBoolean("halted", false)
        set(v) = sp.edit().putBoolean("halted", v).apply()

    /** the forecast day of the last daily notification */
    var dailyShown: LocalDate?
        get() = runCatching { LocalDate.parse(sp.getString("daily_shown", null)!!) }.getOrNull()
        set(v) = sp.edit().putString("daily_shown", v?.toString()).apply()
    /** see [RainRule.decide] */
    var rainCovered: Long by long("rain_covered")
    /** "lat/lon|until": no minute forecast there (outside mainland China) */
    fun rainUnsupported(at: Coord, now: Long): Boolean = sp.getString("rain_unsupported", null)?.let {
        it.substringBefore('|') == at.path && now < (it.substringAfter('|').toLongOrNull() ?: 0)
    } == true
    fun setRainUnsupported(at: Coord, until: Long) = sp.edit().putString("rain_unsupported", "${at.path}|$until").apply()

    var posted: List<PostedAlert>
        get() = AlertRule.load(sp.getString("alerts", null))
        set(v) = sp.edit().putString("alerts", AlertRule.save(v)).apply()

    private fun long(key: String) = object : kotlin.properties.ReadWriteProperty<Any?, Long> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getLong(key, 0L)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Long) = sp.edit().putLong(key, value).apply()
    }

    companion object {
        private const val TAG = "WeatherStore"
        @Volatile private var instance: WeatherStore? = null
        fun get(context: Context): WeatherStore = instance ?: synchronized(this) {
            instance ?: WeatherStore(context.applicationContext).also { instance = it }
        }
    }
}
