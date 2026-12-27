package io.github.capsopasme.assistant.weather

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class WeatherRulesTest {
    private val min = 60_000L
    private val hour = 60 * min
    private val t0 = 1_800_000_000_000L
    private val zone = ZoneId.of("Asia/Shanghai")

    // --- parsing (shapes from the documentation) --------------------------------------------------

    @Test fun parsesCurrentWeather() {
        val n = WeatherParse.now(JSONObject("""{"metadata":{"tag":"x"},"validTime":"2024-05-31T03:15Z","condition":{"text":"少云","code":"102"},
            "temperature":{"value":31.71,"unit":"°C"},"feelsLike":{"value":33.64,"unit":"°C"},"humidity":0.69,
            "wind":{"direction":{"degree":226,"compass":"sw"},"speed":{"value":4.74,"unit":"m/s"},"scale":3},
            "precipitation":{"amount":{"value":0,"unit":"mm"},"intensity":{"value":0,"unit":"mm/h"},"type":"none"},
            "visibility":{"value":29020,"unit":"m"},"uvIndex":0}"""))!!
        assertEquals("少云 32°C（体感 34°C），湿度 69%，西南风 3 级", WeatherText.now(n))
        // missing and null parts don't matter, a missing temperature does
        assertNotNull(WeatherParse.now(JSONObject("""{"condition":{"text":"晴","code":"100"},"temperature":{"value":1},"humidity":null,"wind":null}""")))
        assertNull(WeatherParse.now(JSONObject("""{"condition":{"text":"晴","code":"100"},"temperature":null}""")))
    }

    private fun dayJson(date: String, min: Double, max: Double, pop: Double, type: String, text: String = "多云", night: String = "小雨", scale: Int = 2) = """{
        "forecastStartTime":"${date}T00:00+08:00","forecastEndTime":"${date}T23:59+08:00",
        "astro":{"sunrise":"${date}T07:04+08:00","sunset":"${date}T17:05+08:00","moonrise":null},
        "temperatureMax":{"value":$max},"temperatureMin":{"value":$min},"uvIndexMax":3,
        "daytime":{"condition":{"text":"$text","code":"101"},"humidity":0.5,"wind":{"direction":{"compass":"w"},"scale":$scale},
          "precipitation":{"amount":{"value":0.75},"type":"$type","probability":$pop}},
        "nighttime":{"condition":{"text":"$night","code":"305"},"wind":{"direction":{"compass":"none"},"scale":0},
          "precipitation":{"amount":{"value":0},"type":"none","probability":0.05}}}"""

    @Test fun parsesDaysByTheirOwnCalendar() {
        val d = WeatherParse.days(JSONObject("""{"days":[${dayJson("2026-12-27", 9.4, 16.2, 0.64, "rain")},${dayJson("2026-12-28", 2.0, 8.0, 0.0, "none", "晴", "晴", 7)}]}"""))
        assertEquals(listOf(LocalDate.of(2026, 12, 27), LocalDate.of(2026, 12, 28)), d.map { it.date })
        assertEquals("多云转小雨，9~16°C", WeatherText.line(d[0]))
        assertEquals("白天 64% 可能下雨", WeatherText.precipitation(d[0]))
        assertNull(WeatherText.precipitation(d[1]))
        val (title, body) = WeatherText.daily("余杭", d[1], d[0], LocalDate.of(2026, 12, 27))
        assertEquals("⛅ 余杭明天 晴，2~8°C", title)
        assertEquals("比前一天冷 8°C · 风大（7 级）", body)
    }

    @Test fun parsesAlertsAndRain() {
        val a = WeatherParse.alerts(JSONObject("""{"metadata":{"zeroResult":false},"alerts":[{"id":"A1","senderName":null,"issuedTime":"2025-10-16T21:00Z",
            "messageType":{"code":"update","supersedes":["A0"]},"eventType":{"name":"大风","code":"1006"},"severity":"moderate","certainty":null,
            "color":{"code":"orange","red":255},"effectiveTime":"2025-10-17T10:00Z","onsetTime":null,"expireTime":"2025-10-18T00:00Z",
            "headline":"大风橙色预警","description":"正文","instruction":null}]}""")).single()
        assertEquals("", a.sender)
        assertEquals("", a.instruction)
        assertEquals(3, a.rank)
        assertEquals(listOf("A0"), a.supersedes)
        assertEquals(emptyList<Alert>(), WeatherParse.alerts(JSONObject("""{"metadata":{"zeroResult":true},"alerts":[]}""")))
        assertEquals(emptyList<Alert>(), WeatherParse.alerts(JSONObject("""{"metadata":{"zeroResult":true}}""")))
        val r = WeatherParse.rain(JSONObject("""{"code":"200","minutely":[{"fxTime":"2021-12-16T18:55+08:00","precip":"0.15","type":"rain"},{"fxTime":"bad","precip":"1"},{"fxTime":"2021-12-16T19:00+08:00","precip":"","type":"rain"}]}"""))
        assertEquals(listOf(0.15, 0.0), r.map { it.mm })
    }

    // --- rain -------------------------------------------------------------------------------------

    /** 24 steps of five minutes from [from]; [mm] by step */
    private fun slots(from: Long, snow: Boolean = false, mm: (Int) -> Double) = (0 until 24).map { RainSlot(from + it * 5 * min, mm(it), snow) }

    @Test fun findsTheNextSpell() {
        assertNull(RainRule.next(slots(t0) { 0.0 }, t0))
        // a single wet step, or a trace, is noise
        assertNull(RainRule.next(slots(t0) { if (it == 5) 0.4 else 0.0 }, t0))
        assertNull(RainRule.next(slots(t0) { 0.01 }, t0))
        // short gaps belong to the same spell
        val e = RainRule.next(slots(t0) { if (it in 5..8 || it in 11..12) 0.1 else 0.0 }, t0)!!
        assertEquals(t0 + 25 * min, e.start)
        assertEquals(t0 + 65 * min, e.end)
        assertFalse(e.now)
        assertEquals("约 25 分钟后有小雨", WeatherText.rainTitle(e, t0))
        // stored data from half an hour ago: only what is still ahead counts
        assertEquals("约 5 分钟后有小雨", WeatherText.rainTitle(RainRule.next(slots(t0 - 30 * min) { if (it >= 7) 0.1 else 0.0 }, t0)!!, t0))
        val now = RainRule.next(slots(t0) { 0.8 }, t0)!!
        assertTrue(now.now)
        assertNull(now.end)
        assertEquals("正在下大雨", WeatherText.rainTitle(now, t0))
        assertEquals("两小时内不会停", WeatherText.rainBody(now, t0, zone))
        assertEquals("小雪", RainRule.strength(RainRule.next(slots(t0, snow = true) { 0.05 }, t0)!!))
    }

    @Test fun oneRainOneNotification() {
        // steady rain for six hours, starting in 40 minutes, looked at every hour
        val start = t0 + 40 * min
        val stop = start + 6 * hour
        var covered = 0L
        var said = 0
        for (i in 0..9) {
            val t = t0 + i * hour
            val e = RainRule.next(slots(t) { s -> if (t + s * 5 * min in start until stop) 0.2 else 0.0 }, t)
            val (say, c) = RainRule.decide(e, t, covered, hour)
            covered = c
            if (say) said++
        }
        assertEquals(1, said)
        // the same with refreshes further apart than the forecast reaches
        covered = 0; said = 0
        for (i in 0..3) {
            val t = t0 + i * 3 * hour
            val e = RainRule.next(slots(t) { s -> if (t + s * 5 * min in start until start + 12 * hour) 0.2 else 0.0 }, t)
            RainRule.decide(e, t, covered, 3 * hour).let { covered = it.second; if (it.first) said++ }
        }
        assertEquals(1, said)
        // another shower hours later is news again
        val t = stop + 5 * hour
        assertTrue(RainRule.decide(RainRule.next(slots(t) { if (it > 6) 0.2 else 0.0 }, t), t, stop, hour).first)
        // about to stop: not worth a sound
        assertFalse(RainRule.decide(RainRule.next(slots(t) { if (it < 2) 0.2 else 0.0 }, t), t, 0L, hour).first)
        // a clock that was a year ahead once doesn't silence it for a year
        assertTrue(RainRule.decide(RainRule.next(slots(t) { if (it > 6) 0.2 else 0.0 }, t), t, t + 365 * 24 * hour, hour).first)
    }

    // --- daily ------------------------------------------------------------------------------------

    @Test fun dailyForecastOncePerDay() {
        val day = LocalDate.of(2026, 12, 27)
        val at = LocalTime.of(7, 30)
        fun due(h: Int, m: Int, shown: LocalDate? = null, d: LocalDate = day, t: LocalTime = at) = DailyRule.due(LocalDateTime.of(d, LocalTime.of(h, m)), t, shown)?.day
        assertNull(due(7, 29))
        assertEquals(day, due(7, 30))
        assertEquals(day, due(11, 0)) // switched on late: still useful
        assertNull(due(11, 30))
        assertNull(due(8, 0, shown = day))
        assertEquals(day, due(8, 0, shown = day.minusDays(1)))
        // in the evening it's about tomorrow, also when the phone gets to it after midnight
        val late = LocalTime.of(23, 0)
        assertEquals(day.plusDays(1), due(23, 5, t = late))
        assertEquals(day.plusDays(1), due(0, 30, d = day.plusDays(1), t = late))
        assertNull(due(0, 30, shown = day.plusDays(1), d = day.plusDays(1), t = late))
        assertEquals(LocalDateTime.of(day, at), DailyRule.next(LocalDateTime.of(day, LocalTime.of(7, 0)), at))
        assertEquals(LocalDateTime.of(day.plusDays(1), at), DailyRule.next(LocalDateTime.of(day, at), at))
    }

    // --- warnings ---------------------------------------------------------------------------------

    private fun alert(id: String, color: String = "blue", type: String = "alert", sup: List<String> = emptyList(), exp: Long? = t0 + 6 * hour, code: String = "1006", sender: String = "杭州市气象台") =
        Alert(id, sender, t0, exp, type, sup, "大风", code, color, "minor", "大风预警", "正文", "")

    @Test fun warningLifeCycle() {
        var p = AlertRule.plan(listOf(alert("A")), emptyList(), t0)
        assertEquals(listOf(AlertRule.Post(alert("A"), "A", true)), p.post)
        // unchanged: nothing, so a warning the user swiped away stays away
        p = AlertRule.plan(listOf(alert("A")), AlertRule.load(AlertRule.save(p.state)), t0 + hour)
        assertTrue(p.post.isEmpty() && p.cancel.isEmpty())
        // updated: replaces the same notification quietly
        p = AlertRule.plan(listOf(alert("B", sup = listOf("A"), type = "update")), p.state, t0 + 2 * hour)
        assertEquals(listOf("A" to false), p.post.map { it.tag to it.loud })
        // more serious: heard again; the old message may still be in the list
        p = AlertRule.plan(listOf(alert("B", sup = listOf("A"), type = "update"), alert("C", "orange", "update", listOf("B"))), p.state, t0 + 2 * hour)
        assertEquals(listOf("A" to true), p.post.map { it.tag to it.loud })
        assertTrue(p.cancel.isEmpty())
        // lifted
        p = AlertRule.plan(listOf(alert("D", type = "cancel", sup = listOf("C"))), p.state, t0 + 3 * hour)
        assertTrue(p.post.isEmpty())
        assertEquals(listOf("A"), p.cancel)
        p = AlertRule.plan(emptyList(), p.state, t0 + 4 * hour)
        assertTrue(p.post.isEmpty() && p.cancel.isEmpty())
    }

    @Test fun warningsReissuedOrMissingOnce() {
        var p = AlertRule.plan(listOf(alert("A")), emptyList(), t0)
        // the list came back empty once: taken down, then back without a sound
        p = AlertRule.plan(emptyList(), p.state, t0 + hour)
        assertEquals(listOf("A"), p.cancel)
        p = AlertRule.plan(listOf(alert("A")), p.state, t0 + 2 * hour)
        assertEquals(listOf("A" to false), p.post.map { it.tag to it.loud })
        // issued again under a new id without naming the old one: still the same warning
        p = AlertRule.plan(listOf(alert("X")), p.state, t0 + 3 * hour)
        assertEquals(listOf("A" to false), p.post.map { it.tag to it.loud })
        // two offices, or two hazards, are two warnings
        p = AlertRule.plan(listOf(alert("X"), alert("Y", sender = "浙江省气象台"), alert("Z", code = "1003")), p.state, t0 + 3 * hour)
        assertEquals(setOf("Y", "Z"), p.post.map { it.tag }.toSet())
        assertTrue(p.post.all { it.loud })
        // over
        assertTrue(AlertRule.active(listOf(alert("A", exp = t0)), t0).isEmpty())
        assertEquals(1, AlertRule.active(listOf(alert("A", exp = null)), t0).size)
    }

    // --- questions --------------------------------------------------------------------------------

    @Test fun understandsPlainQuestions() {
        fun q(s: String) = WeatherQuestion.parse(s)
        fun is_(s: String, place: String?, time: WeatherWhen) = assertEquals(s, WeatherQuestion.Parsed(place, time), q(s))
        val tomorrow = WeatherWhen.Offset(1)
        is_("天气", null, WeatherWhen.Today)
        is_("天气怎么样", null, WeatherWhen.Today)
        is_("今天天气怎么样", null, WeatherWhen.Today)
        is_("查一下明天的天气", null, tomorrow)
        is_("明天会下雨", null, tomorrow)
        is_("明天会不会下雨", null, tomorrow)
        is_("外面下雨了", null, WeatherWhen.Today)
        is_("今天要带伞", null, WeatherWhen.Today)
        is_("后天有雨", null, WeatherWhen.Offset(2))
        is_("大后天天气", null, WeatherWhen.Offset(3))
        is_("北京天气", "北京", WeatherWhen.Today)
        is_("北京明天天气怎么样", "北京", tomorrow)
        is_("明天北京的天气", "北京", tomorrow)
        is_("周六杭州会下雨", "杭州", WeatherWhen.Weekday(DayOfWeek.SATURDAY))
        is_("下周三天气", null, WeatherWhen.Weekday(DayOfWeek.WEDNESDAY, true))
        is_("这周末天气", null, WeatherWhen.Weekend)
        is_("未来几天天气", null, WeatherWhen.Week)
        is_("外面多少度", null, WeatherWhen.Today)
        is_("现在几度", null, WeatherWhen.Today)
        is_("明天最高气温多少", null, tomorrow)
        is_("明天冷不冷", null, tomorrow)
        for (other in listOf(
            "打开天气", "搜索天气", "手机温度", "电池温度多少", "水温多少度", "为什么会下雨", "昨天天气", "我喜欢下雨", "下雨", "明天适合爬山", "下周天气",
            "下午会下雨", "天气不错", "多少", "明天", "播放晴天", "下雨了怎么办", "空调多少度", "提醒我带伞", "明天早上七点叫我",
        )) assertNull(other, q(other))
    }

    @Test fun resolvesDays() {
        val sunday = LocalDate.of(2026, 12, 27)
        assertEquals(listOf(sunday), WeatherWhen.Weekend.dates(sunday))
        assertEquals(listOf(sunday.plusDays(6), sunday.plusDays(7)), WeatherWhen.Weekend.dates(sunday.plusDays(1)))
        assertEquals(listOf(sunday.plusDays(3)), WeatherWhen.Weekday(DayOfWeek.WEDNESDAY).dates(sunday))
        assertEquals(listOf(sunday), WeatherWhen.Weekday(DayOfWeek.SUNDAY).dates(sunday))
        val tuesday = sunday.plusDays(2)
        assertEquals(listOf(tuesday.plusDays(8)), WeatherWhen.Weekday(DayOfWeek.WEDNESDAY, true).dates(tuesday))
        assertEquals(7, WeatherWhen.Week.dates(sunday).size)
    }

    @Test fun distances() {
        val hangzhou = Coord(30.27, 120.15)
        assertEquals(1125.0, hangzhou.distanceKm(Coord(39.92, 116.41)), 15.0)
        assertEquals(0.0, hangzhou.distanceKm(hangzhou), 1e-6)
        assertEquals(hangzhou, Place.fromJson(Place("杭州", hangzhou, "浙江省").toJson())!!.at)
        assertNull(Place.fromJson(null))
        assertNull(Place.fromJson("{}"))
    }
}
