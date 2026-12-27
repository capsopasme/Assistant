package io.github.capsopasme.assistant.weather

import java.time.DayOfWeek
import java.time.LocalDate

/** Which day(s) a question is about, still relative: the parser has no calendar. */
sealed interface WeatherWhen {
    /** now and today */
    data object Today : WeatherWhen
    data class Offset(val days: Int) : WeatherWhen
    /** the next such weekday; [nextWeek]: "下周三" */
    data class Weekday(val day: DayOfWeek, val nextWeek: Boolean = false) : WeatherWhen
    data object Weekend : WeatherWhen
    /** "这几天", "未来一周" */
    data object Week : WeatherWhen

    /** the dates it means, counted from [today] */
    fun dates(today: LocalDate): List<LocalDate> = when (this) {
        Today -> listOf(today)
        is Offset -> listOf(today.plusDays(days.toLong()))
        is Weekday -> {
            val monday = today.minusDays(today.dayOfWeek.value - 1L)
            val d = monday.plusDays(day.value - 1L)
            listOf(if (nextWeek) d.plusWeeks(1) else if (d < today) d.plusWeeks(1) else d)
        }
        Weekend -> {
            val sat = today.plusDays(((6 - today.dayOfWeek.value) + 7) % 7L)
            if (today.dayOfWeek == DayOfWeek.SUNDAY) listOf(today) else listOf(sat, sat.plusDays(1))
        }
        Week -> (0L..6L).map { today.plusDays(it) }
    }
}

/**
 * Plain weather questions, answered on the phone without the model: "天气怎么样", "明天会下雨吗",
 * "周六杭州天气", "外面多少度". Must match the whole sentence, like every local rule; anything
 * else ("明天适合爬山吗") goes to the model, which has the same data through get_weather.
 */
object WeatherQuestion {
    private const val DAY = "今天晚上|今天白天|今天|今日|今晚|现在|当前|目前|这会儿|外面|室外|明天晚上|明天早上|明天|明日|明早|明晚|大后天|后天|" +
        "下?(?:周|星期|礼拜)[一二三四五六日天]|这?周末|这几天|最近几天|最近|未来几天|未来一周|未来七天|接下来几天|这一?周|一周|本周"
    private val LEAD = Regex("^(?:查一下|查下|查查|查询|查|看一下|看下|看看|告诉我|说一下|说说|问一下|问|想知道|播报一下|播报)")
    /** 天气 and rain questions may name a place; its name must not swallow the day or the verb */
    private val SKY = Regex(
        "^(?:($DAY))?(?:的)?([\\u4e00-\\u9fa5]{2,8}?)??(?:的)?(?:($DAY))?(?:的)?" +
            "(?:天气(?:预报|情况|状况)?(?:怎么样|怎样|如何|咋样|好不好|好|是什么|什么样)?|" +
            "(?:会不会|有没有|是不是|会|要|有|在|还)?(?:下雨|下雪|有雨|有雪|降水|降温)(?:了|了没|没有|没|不)?|" +
            "(?:要不要|用不用|需不需要|需要|要|用)?(?:带伞|打伞|带雨伞))$"
    )
    /** temperature: only the weather's ("手机温度", "水温" are something else), so no place */
    private val HEAT = Regex(
        "^(?:($DAY))?(?:的)?(?:最高|最低)?(?:气温|温度)?(?:是)?(?:多少度|几度|多少)$|^(?:($DAY))?(?:的)?(?:气温|温度)$|" +
            "^($DAY)(?:会)?(?:冷不冷|热不热|冷|热|凉不凉)$"
    )
    private val NOT_PLACE = Regex("打开|开启|运行|进入|切换|关闭|关掉|启动|搜|播放|放一首|设置|提醒|记|应用|软件|什么|怎么|为什么|哪|谁|我|你|他|她|它|手机|电池|室内|空调|冰箱|水|适合|如果|昨|前天|去年|历史|音乐|歌|不|了|吗|时候|是|的|天气|晴|周|星期|礼拜|月|号|日|年|点|小时|分钟|上午|下午|早上|晚上|中午|半夜|凌晨|傍晚|现在")

    data class Parsed(val place: String?, val time: WeatherWhen)

    /** [t]: cleaned by LocalParser (no punctuation, politeness or trailing 吗/呢) */
    fun parse(t: String): Parsed? {
        val s = LEAD.replace(t, "").ifEmpty { return null }
        HEAT.matchEntire(s)?.let { m ->
            val day = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
            // "多少" / "多少度" alone could be about anything
            if (day == null && !Regex("气温|多少度|几度").containsMatchIn(s)) return null
            return Parsed(null, time(day))
        }
        val m = SKY.matchEntire(s) ?: return null
        val (d1, place, d2) = m.destructured
        if (d1.isNotEmpty() && d2.isNotEmpty()) return null
        if (place.isNotEmpty() && (NOT_PLACE.containsMatchIn(place) || Regex(DAY).containsMatchIn(place))) return null
        // a bare "下雨" or "带伞" is no question
        if (d1.isEmpty() && d2.isEmpty() && place.isEmpty() && s in setOf("下雨", "下雪", "降水", "降温", "带伞", "打伞", "带雨伞", "有雨", "有雪")) return null
        return Parsed(place.ifEmpty { null }, time(d1.ifEmpty { d2 }))
    }

    private fun time(day: String?): WeatherWhen {
        val d = day.orEmpty()
        return when {
            d.isEmpty() -> WeatherWhen.Today
            d.startsWith("明") -> WeatherWhen.Offset(1)
            d == "后天" -> WeatherWhen.Offset(2)
            d == "大后天" -> WeatherWhen.Offset(3)
            d.endsWith("周末") -> WeatherWhen.Weekend
            Regex("(周|星期|礼拜)[一二三四五六日天]$").containsMatchIn(d) -> {
                val i = "一二三四五六日天".indexOf(d.last())
                WeatherWhen.Weekday(DayOfWeek.of(if (i >= 6) 7 else i + 1), d.startsWith("下"))
            }
            Regex("最近|几天|周|七天").containsMatchIn(d) -> WeatherWhen.Week
            else -> WeatherWhen.Today
        }
    }
}
