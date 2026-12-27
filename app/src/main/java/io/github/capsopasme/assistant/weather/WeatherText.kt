package io.github.capsopasme.assistant.weather

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** The data in words: notifications, spoken questions and the weather page say things the same way. */
object WeatherText {
    private val HM = DateTimeFormatter.ofPattern("H:mm", Locale.US)

    fun clock(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = HM.format(Instant.ofEpochMilli(ms).atZone(zone))

    /** in the time of the place itself */
    fun clock(t: OffsetDateTime): String = HM.format(t)

    fun weekday(d: DayOfWeek) = "周" + "一二三四五六日"[d.value - 1]

    fun dayName(d: LocalDate, today: LocalDate): String = when (d) {
        today -> "今天"
        today.plusDays(1) -> "明天"
        today.plusDays(2) -> "后天"
        else -> weekday(d.dayOfWeek)
    }

    /** a picture for a condition code (100 sunny … 5xx fog and dust, see QWeather's icon list) */
    fun emoji(code: Int): String = when (code) {
        100 -> "☀️"
        150 -> "🌙"
        101, 102, 103 -> "⛅"
        151, 152, 153, 104, 154 -> "☁️"
        in 302..304 -> "⛈️"
        in 300..399 -> "🌧️"
        in 400..499 -> "🌨️"
        in 500..599 -> "🌫️"
        900 -> "🥵"
        901 -> "🥶"
        else -> "🌡️"
    }

    /** "多云转小雨", or just "多云" when the night stays the same */
    fun condition(d: Day): String {
        val a = d.day.text
        val b = d.night.text
        return when {
            a.isEmpty() -> b
            b.isEmpty() || a == b -> a
            else -> "${a}转$b"
        }
    }

    private fun wet(h: Half) = h.precipType.isNotEmpty() && h.precipType != "none" && h.precipType != "unknown"

    /** "白天 64%、夜间 20% 可能下雨" or null when it stays dry */
    fun precipitation(d: Day): String? {
        val parts = listOf("白天" to d.day, "夜间" to d.night).mapNotNull { (name, h) ->
            val pop = h.pop ?: if (wet(h)) 100 else 0
            if (pop >= 30 && (wet(h) || pop >= 50)) name to (h to pop) else null
        }
        if (parts.isEmpty()) return null
        val snow = parts.all { it.second.first.precipType == "snow" }
        val what = if (snow) "下雪" else if (parts.any { it.second.first.precipType in setOf("snow", "mixed", "ice") }) "有雨雪" else "下雨"
        return parts.joinToString("、") { (name, p) -> if (p.first.pop == null) name else "$name ${p.second}%" } + " 可能$what"
    }

    fun line(d: Day): String = "${condition(d)}，${d.min}~${d.max}°C"

    /** What to mind on that day: rain, a big change from the day before, wind, sun. */
    fun hints(d: Day, before: Day?): List<String> = buildList {
        precipitation(d)?.let { add(it) }
        if (before != null) {
            val diff = d.max - before.max
            if (diff <= -5) add("比前一天冷 ${-diff}°C") else if (diff >= 5) add("比前一天热 $diff°C")
        }
        val gust = maxOf(d.day.windScale ?: 0, d.night.windScale ?: 0)
        if (gust >= 6) add("风大（$gust 级）")
        if ((d.uv ?: 0) >= 8) add("紫外线很强")
    }

    /** Title and body of the daily notification. */
    fun daily(place: String, d: Day, before: Day?, today: LocalDate): Pair<String, String> {
        val title = "${emoji(d.day.code)} $place${dayName(d.date, today)} ${line(d)}"
        val body = hints(d, before).joinToString(" · ").ifEmpty { "没有降水" + if (d.day.wind.isEmpty()) "" else " · ${d.day.wind}" }
        return title to body
    }

    private fun minutes(ms: Long): Int = (ms / 60_000.0).roundToInt()
    private fun span(ms: Long): String = minutes(ms).let { if (it < 60) "$it 分钟" else if (it % 60 == 0) "${it / 60} 小时" else "${it / 60} 小时 ${it % 60} 分钟" }

    fun rainTitle(e: RainEvent, now: Long): String {
        val what = RainRule.strength(e)
        return if (e.now) "正在下$what" else "约 ${span((e.start - now).coerceAtLeast(60_000))}后有$what"
    }

    fun rainBody(e: RainEvent, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val end = e.end ?: return if (e.now) "两小时内不会停" else "${clock(e.start, zone)} 开始，两小时内不会停"
        return if (e.now) "约 ${span(end - now)}后停（${clock(end, zone)}）"
        else "${clock(e.start, zone)} 开始，持续约 ${span(end - e.start)}"
    }

    /** "未来两小时没有降水" / "约 25 分钟后有小雨，…"; null when the stored data is too old to say */
    fun rainOutlook(slots: List<RainSlot>, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
        val last = slots.lastOrNull()?.at ?: return null
        if (last - now < 30 * 60_000L) return null
        val e = RainRule.next(slots, now) ?: return if (last - now > 90 * 60_000L) "未来两小时没有降水" else "未来 ${span(last - now)}没有降水"
        return rainTitle(e, now) + "，" + rainBody(e, now, zone)
    }

    fun now(n: Now): String = buildString {
        append("${n.text} ${n.temp}°C")
        if (n.feels != null && kotlin.math.abs(n.feels - n.temp) >= 2) append("（体感 ${n.feels}°C）")
        n.humidity?.let { append("，湿度 $it%") }
        if (n.wind.isNotEmpty()) append("，${n.wind}")
    }

    fun uvLevel(uv: Int): String = when (uv) { in Int.MIN_VALUE..2 -> "弱"; in 3..5 -> "中等"; in 6..7 -> "强"; in 8..10 -> "很强"; else -> "极强" }

    /** "2.4", "30" */
    fun number(v: Double): String = if (v >= 10 || v == Math.rint(v)) v.roundToInt().toString() else String.format(Locale.US, "%.1f", v)

    fun alertTitle(a: Alert): String = a.headline.ifEmpty { a.event.ifEmpty { "气象预警" } }

    fun alertBody(a: Alert): String = listOf(a.text, a.instruction).filter { it.isNotEmpty() }.joinToString("\n\n")

    /** minutes / hours / a time for "updated …" */
    fun ago(ms: Long, now: Long): String = when (val m = (now - ms) / 60_000) {
        in Long.MIN_VALUE..0 -> "刚刚"
        in 1..59 -> "$m 分钟前"
        in 60..(24 * 60 - 1) -> "${m / 60} 小时前"
        else -> "${m / 1440} 天前"
    }
}
