package io.github.capsopasme.assistant.weather

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.math.roundToInt

/** The service's answers as the app uses them. Pure: parsed from stored JSON whenever they are needed. */

data class Now(
    val text: String, val code: Int, val temp: Int, val feels: Int?, val humidity: Int?,
    val wind: String, val precipMm: Double, val visibilityKm: Double?, val uv: Int?,
)

data class Hour(val time: OffsetDateTime, val text: String, val code: Int, val temp: Int, val pop: Int?)

data class Half(val text: String, val code: Int, val pop: Int?, val precipMm: Double, val precipType: String, val wind: String, val windScale: Int?)

/** [date]: the calendar day at the place itself (its own time zone, not the phone's) */
data class Day(val date: LocalDate, val min: Int, val max: Int, val day: Half, val night: Half, val sunrise: OffsetDateTime?, val sunset: OffsetDateTime?, val uv: Int?)

/** 5-minute steps: [mm] fallen within the step */
data class RainSlot(val at: Long, val mm: Double, val snow: Boolean)

data class Alert(
    val id: String, val sender: String, val issued: Long, val expires: Long?,
    /** alert | update | cancel */
    val type: String, val supersedes: List<String>,
    val event: String, val eventCode: String, val color: String, val severity: String,
    val headline: String, val text: String, val instruction: String,
) {
    /** how serious: 1 blue / minor … 4 red / extreme */
    val rank: Int
        get() = when (color) {
            "blue" -> 1
            "yellow", "amber" -> 2
            "orange" -> 3
            "red", "purple", "black" -> 4
            else -> when (severity) { "moderate" -> 2; "severe" -> 3; "extreme" -> 4; else -> 1 }
        }
}

object WeatherParse {

    // org.json returns the string "null" for a JSON null from optString
    private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k).trim()
    private fun JSONObject.num(k: String): Double? = if (isNull(k)) null else optDouble(k).takeUnless { it.isNaN() }
    private fun JSONObject.value(k: String): Double? = optJSONObject(k)?.num("value")
    private fun JSONObject.percent(k: String): Int? = num(k)?.let { (it * 100).roundToInt().coerceIn(0, 100) }
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    /** "2024-05-31T03:15Z", "2026-12-27T08:00+08:00" (no seconds) and full ISO times */
    fun time(s: String): OffsetDateTime? = if (s.isEmpty()) null else runCatching { OffsetDateTime.parse(s) }.getOrNull()
    private fun JSONObject.date(k: String): OffsetDateTime? = time(str(k))
    private fun JSONObject.millis(k: String): Long? = date(k)?.toInstant()?.toEpochMilli()

    private val COMPASS = mapOf(
        "n" to "北风", "nne" to "东北风", "ne" to "东北风", "ene" to "东北风", "e" to "东风", "ese" to "东南风", "se" to "东南风",
        "sse" to "东南风", "s" to "南风", "ssw" to "西南风", "sw" to "西南风", "wsw" to "西南风", "w" to "西风", "wnw" to "西北风",
        "nw" to "西北风", "nnw" to "西北风",
    )

    private fun wind(o: JSONObject): Pair<String, Int?> {
        val w = o.optJSONObject("wind") ?: return "" to null
        val scale = w.num("scale")?.toInt()
        val dir = COMPASS[w.optJSONObject("direction")?.str("compass")] ?: "风力"
        return (if (scale == null) "" else if (scale == 0) "无风" else "$dir $scale 级") to scale
    }

    fun now(o: JSONObject): Now? {
        val c = o.optJSONObject("condition") ?: return null
        val p = o.optJSONObject("precipitation")
        return Now(
            text = c.str("text"), code = c.str("code").toIntOrNull() ?: 999,
            temp = o.value("temperature")?.roundToInt() ?: return null,
            feels = o.value("feelsLike")?.roundToInt(), humidity = o.percent("humidity"), wind = wind(o).first,
            precipMm = p?.value("intensity") ?: p?.value("amount") ?: 0.0,
            visibilityKm = o.value("visibility")?.let { it / 1000 }, uv = o.num("uvIndex")?.roundToInt(),
        )
    }

    fun hours(o: JSONObject): List<Hour> = o.optJSONArray("hours").objects().mapNotNull { h ->
        val c = h.optJSONObject("condition") ?: return@mapNotNull null
        Hour(
            h.date("forecastTime") ?: return@mapNotNull null, c.str("text"), c.str("code").toIntOrNull() ?: 999,
            h.value("temperature")?.roundToInt() ?: return@mapNotNull null, h.optJSONObject("precipitation")?.percent("probability"),
        )
    }

    private fun half(o: JSONObject?): Half {
        val c = o?.optJSONObject("condition")
        val p = o?.optJSONObject("precipitation")
        val w = o?.let { wind(it) }
        return Half(
            c?.str("text").orEmpty(), c?.str("code")?.toIntOrNull() ?: 999, p?.percent("probability"),
            p?.value("amount") ?: 0.0, p?.str("type").orEmpty(), w?.first.orEmpty(), w?.second,
        )
    }

    fun days(o: JSONObject): List<Day> = o.optJSONArray("days").objects().mapNotNull { d ->
        val start = d.date("forecastStartTime") ?: return@mapNotNull null
        val astro = d.optJSONObject("astro")
        Day(
            start.toLocalDate(),
            d.value("temperatureMin")?.roundToInt() ?: return@mapNotNull null,
            d.value("temperatureMax")?.roundToInt() ?: return@mapNotNull null,
            half(d.optJSONObject("daytime")), half(d.optJSONObject("nighttime")),
            astro?.date("sunrise"), astro?.date("sunset"), d.num("uvIndexMax")?.roundToInt(),
        )
    }

    fun rain(o: JSONObject): List<RainSlot> = o.optJSONArray("minutely").objects().mapNotNull { m ->
        RainSlot(m.millis("fxTime") ?: return@mapNotNull null, m.str("precip").toDoubleOrNull() ?: 0.0, m.str("type") == "snow")
    }.sortedBy { it.at }

    fun alerts(o: JSONObject): List<Alert> = o.optJSONArray("alerts").objects().mapNotNull { a ->
        val id = a.str("id").ifEmpty { return@mapNotNull null }
        val mt = a.optJSONObject("messageType")
        val sup = mt?.optJSONArray("supersedes")
        Alert(
            id = id, sender = a.str("senderName"), issued = a.millis("issuedTime") ?: 0L, expires = a.millis("expireTime"),
            type = mt?.str("code")?.ifEmpty { null } ?: "alert",
            supersedes = if (sup == null) emptyList() else (0 until sup.length()).map { sup.optString(it) }.filter { it.isNotEmpty() },
            event = a.optJSONObject("eventType")?.str("name").orEmpty(), eventCode = a.optJSONObject("eventType")?.str("code").orEmpty(),
            color = a.optJSONObject("color")?.str("code").orEmpty(), severity = a.str("severity"),
            headline = a.str("headline"), text = a.str("description"), instruction = a.str("instruction"),
        )
    }

    fun places(o: JSONObject): List<Place> = o.optJSONArray("location").objects().mapNotNull { l ->
        val lat = l.str("lat").toDoubleOrNull() ?: return@mapNotNull null
        val lon = l.str("lon").toDoubleOrNull() ?: return@mapNotNull null
        val name = l.str("name")
        val area = listOf(l.str("adm1"), l.str("adm2")).filter { it.isNotEmpty() && it != name }.distinct()
        Place(name, Coord(lat, lon), area.joinToString(" "), l.str("country"))
    }
}

/** [area]: province and city, to tell places of the same name apart */
data class Place(val name: String, val at: Coord, val area: String = "", val country: String = "") {
    fun label() = if (area.isEmpty()) name else "$name（$area）"

    fun toJson(): String = JSONObject().put("name", name).put("lat", at.lat).put("lon", at.lon).put("area", area).put("country", country).toString()

    companion object {
        fun fromJson(s: String?): Place? = runCatching {
            val o = JSONObject(s!!)
            Place(o.getString("name"), Coord(o.getDouble("lat"), o.getDouble("lon")), o.optString("area"), o.optString("country"))
        }.getOrNull()
    }
}
