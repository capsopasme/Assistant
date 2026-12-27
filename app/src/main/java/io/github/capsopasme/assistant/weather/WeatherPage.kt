package io.github.capsopasme.assistant.weather

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import io.github.capsopasme.assistant.R
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * The forecast as one scrolling page of cards. Built once and filled again by [bind], so an update
 * keeps the scroll positions and the picked day. Everything on it is still: nothing is drawn while
 * nobody touches it.
 */
class WeatherPage(context: Context) : ScrollView(context) {
    var onAlert: (Alert) -> Unit = {}
    var onSettings: () -> Unit = {}

    private val page = column().apply { setPadding(dp(16), dp(4), dp(16), dp(24)) }
    private val message = text("", 14f, muted = true)

    private val hero = column().apply { setPadding(dp(24), dp(22), dp(20), dp(22)) }
    private val heroIcon = ImageView(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val heroTemp = white(80f, 300)
    private val heroText = white(22f, 500)
    private val heroMore = white(15f, 400)

    private val alerts = column()

    private val rainText = text("", 16f)
    private val rainPeak = text("", 13f, muted = true)
    private val rainView = RainView(context)
    private val rainCard: View

    private val hourly = HourlyView(context)
    private val hourlyRain: View
    private val hourlyCard: View

    private val daily = DailyView(context)
    private val dailyTitle: TextView
    private val dayTitle = text("", 16f, bold = true)
    private val dayText = text("", 14f, muted = true)
    private val dailyCard: View

    private val tiles = column()

    private val sun = SunView(context)
    private val sunCard: View

    private val source = text("天气数据来自和风天气 QWeather", 12f, muted = true)
    private val empty = column().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(72), dp(24), 0) }
    private val emptyText = text("", 16f, muted = true).apply { gravity = Gravity.CENTER }
    private val emptyButton = MaterialButton(context).apply { text = "打开天气设置"; setOnClickListener { onSettings() } }

    private var days: List<Day> = emptyList()
    private var today: LocalDate = LocalDate.MIN
    private var shownPlace: Place? = null

    init {
        isFillViewport = true
        clipToPadding = false
        addView(page, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        page.add(message, top = 0)
        (message.layoutParams as LinearLayout.LayoutParams).apply { leftMargin = dp(8); bottomMargin = dp(8) }

        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val words = column().apply { addView(heroTemp); addView(heroText) }
        row.addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(heroIcon, LinearLayout.LayoutParams(dp(112), dp(112)))
        hero.addView(row, MATCH_WRAP())
        hero.add(heroMore, top = 6)
        page.add(hero)

        page.add(alerts, top = 0)

        rainCard = card(title("两小时降水", rainPeak), rainText, rainView)

        hourlyRain = key(R.color.chart_rain, "降水概率", bar = true)
        val scroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(10), 0, dp(10), 0)
            addView(hourly)
        }
        hourlyCard = card(title("24 小时", key(R.color.chart_warm, "气温"), hourlyRain), scroller, wide = scroller)

        val head = title("", key(R.color.chart_warm, "最高"), key(R.color.chart_cool, "最低"))
        dailyTitle = head.getChildAt(0) as TextView
        val detail = column().apply { setPadding(dp(16), dp(12), dp(16), 0); addView(dayTitle); add(dayText, top = 4) }
        val week = column().apply { addView(daily, MATCH_WRAP()); addView(detail, MATCH_WRAP()) }
        dailyCard = card(head, week, wide = week)
        dayText.setLineSpacing(0f, 1.25f)
        daily.onPick = { daily.picked = it; showDay() }

        page.add(tiles, top = 0)
        sunCard = card(title("日出日落"), sun)
        page.add(source.apply { gravity = Gravity.CENTER_HORIZONTAL }, top = 20)

        empty.addView(ImageView(context).apply { setImageResource(R.drawable.wx_partly_day); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(96), dp(96)))
        empty.add(emptyText, top = 12)
        empty.addView(emptyButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        page.add(empty, top = 0)
        nothing("", settings = false)
    }

    /** Nothing to show (yet): only [why], and the way to the settings if that is where to go. */
    fun nothing(why: String, settings: Boolean) {
        for (i in 0 until page.childCount) page.getChildAt(i).visibility = GONE
        empty.visibility = if (why.isEmpty()) GONE else VISIBLE
        emptyText.text = why
        emptyButton.visibility = if (settings) VISIBLE else GONE
    }

    fun bind(s: Snapshot, problem: String?, now: Long, rainUnsupported: Boolean) {
        empty.visibility = GONE
        message.show(problem.orEmpty())
        source.visibility = VISIBLE
        if (s.place.at != shownPlace?.at) { daily.picked = 0; scrollTo(0, 0) }
        shownPlace = s.place

        // the calendar and the clock of the place itself, not the phone's
        val zone = (s.hours.firstOrNull()?.time ?: s.days.firstOrNull()?.sunrise)?.offset ?: OffsetDateTime.now().offset
        val here = java.time.Instant.ofEpochMilli(now).atOffset(zone)
        today = here.toLocalDate()
        days = s.days.filter { it.date >= today }
        val first = days.firstOrNull()
        val night = first?.sunrise?.let { r -> first.sunset?.let { here < r || here >= it } } ?: (here.hour !in 6..18)

        bindHero(s, first?.takeIf { it.date == today }, night)
        bindAlerts(s.alerts.orEmpty())
        bindRain(s, now, rainUnsupported)

        hourlyCard.visibility = if (s.hours.isEmpty()) GONE else VISIBLE
        hourly.bind(s.hours.take(24), now)
        hourlyRain.visibility = if (hourly.wet) VISIBLE else GONE

        dailyCard.visibility = if (days.isEmpty()) GONE else VISIBLE
        dailyTitle.text = "未来 ${days.size} 天"
        daily.bind(days, today)
        showDay()

        bindTiles(s.now, first?.takeIf { it.date == today })
        val rise = first?.sunrise
        val set = first?.sunset
        sunCard.visibility = if (rise == null || set == null || rise >= set) GONE else VISIBLE
        if (rise != null && set != null && rise < set) sun.bind(rise, set, now)
    }

    private fun bindHero(s: Snapshot, day: Day?, night: Boolean) {
        val n = s.now
        hero.visibility = if (n == null) GONE else VISIBLE
        if (n == null) return
        val (top, bottom) = WeatherIcons.sky(n.code, night)
        hero.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)).apply { cornerRadius = dp(28).toFloat() }
        heroTemp.text = "${n.temp}°"
        heroTemp.contentDescription = "${n.temp} 度"
        heroText.text = n.text
        heroIcon.setImageDrawable(headerIcon(WeatherIcons.of(n.code, night)))
        heroMore.text = listOfNotNull(
            n.feels?.let { "体感 $it°" },
            day?.let { "最高 ${it.max}° · 最低 ${it.min}°" },
        ).joinToString(" · ")
    }

    private fun bindAlerts(list: List<Alert>) {
        alerts.removeAllViews()
        for (a in list) {
            val tint = context.getColor(when (a.rank) { 1 -> R.color.alert_blue; 2 -> R.color.alert_yellow; 3 -> R.color.alert_orange; else -> R.color.alert_red })
            val badge = ImageView(context).apply {
                setImageResource(R.drawable.ic_alert)
                imageTintList = ColorStateList.valueOf(if (a.rank == 2) 0xFF201A00.toInt() else Color.WHITE)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(tint) }
                setPadding(dp(9), dp(8), dp(9), dp(10))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val issued = if (a.issued > 0) " ${WeatherText.clock(a.issued)} 发布" else ""
            val until = a.expires?.let { "，到 ${WeatherText.clock(it)}" }.orEmpty()
            val words = column().apply {
                addView(text(WeatherText.alertTitle(a), 16f, bold = true))
                add(text("${a.sender}$issued$until", 13f, muted = true), top = 2)
            }
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(badge, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(14) })
            }
            alerts.add(shell().apply {
                addView(row)
                isClickable = true
                setOnClickListener { onAlert(a) }
            })
        }
        alerts.visibility = if (list.isEmpty()) GONE else VISIBLE
    }

    private fun bindRain(s: Snapshot, now: Long, unsupported: Boolean) {
        val slots = s.rain?.takeIf { now - s.rainAt < 2 * 3600_000L }?.filter { it.at + 5 * 60_000L > now }.orEmpty()
        val outlook = WeatherText.rainOutlook(slots, now)
        // no minute forecast for this place: nothing is wrong, there is just nothing to say
        rainCard.visibility = if (outlook == null && unsupported) GONE else VISIBLE
        rainText.text = outlook ?: "还没有最新数据"
        val peak = slots.take(RainView.SLOTS).maxOfOrNull { it.mm } ?: 0.0
        val wet = outlook != null && peak > 0
        rainView.visibility = if (wet) VISIBLE else GONE
        rainPeak.show(if (wet) "最大 ${WeatherText.number(peak * 12)} 毫米/小时" else "")
        if (wet) {
            rainView.bind(slots)
            rainView.contentDescription = rainText.text
        }
    }

    private fun showDay() {
        val d = days.getOrNull(daily.picked) ?: return
        dayTitle.text = "${WeatherText.dayName(d.date, today)} ${d.date.monthValue} 月 ${d.date.dayOfMonth} 日 · ${WeatherText.condition(d)}"
        fun half(name: String, h: Half) = listOfNotNull(
            h.text.ifEmpty { null }, h.pop?.takeIf { it > 0 }?.let { "降水 $it%" + if (h.precipMm >= 0.1) "（${WeatherText.number(h.precipMm)} 毫米）" else "" }, h.wind.ifEmpty { null },
        ).takeIf { it.isNotEmpty() }?.joinToString("，")?.let { "$name　$it" }
        dayText.show(
            listOfNotNull(
                half("白天", d.day), half("夜间", d.night),
                listOfNotNull(
                    d.uv?.let { "紫外线 $it（${WeatherText.uvLevel(it)}）" },
                    d.sunrise?.let { r -> d.sunset?.let { "日出 ${WeatherText.clock(r)}，日落 ${WeatherText.clock(it)}" } },
                ).takeIf { it.isNotEmpty() }?.joinToString("，"),
            ).joinToString("\n"),
        )
    }

    private fun bindTiles(n: Now?, day: Day?) {
        tiles.removeAllViews()
        val list = buildList {
            n?.humidity?.let { add(Triple("湿度", "$it%", if (it < 30) "干燥" else if (it <= 70) "舒适" else "潮湿")) }
            n?.wind?.takeIf { it.isNotEmpty() }?.let { w ->
                // "东北风 3 级" → the scale large, the direction below
                val scale = w.substringAfter(' ', "")
                if (scale.isEmpty()) add(Triple("风", w, "")) else add(Triple("风", scale, w.substringBefore(' ')))
            }
            (n?.uv ?: day?.uv)?.let { add(Triple(if (n?.uv != null) "紫外线" else "今日紫外线", "$it", WeatherText.uvLevel(it))) }
            n?.visibilityKm?.let { add(Triple("能见度", "${WeatherText.number(it)} 公里", if (it < 1) "很差" else if (it < 5) "较差" else if (it < 10) "一般" else "良好")) }
        }
        for (pair in list.chunked(2)) {
            val row = LinearLayout(context).apply { isBaselineAligned = false }
            for ((i, t) in pair.withIndex()) {
                val box = column().apply {
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    addView(text(t.first, 13f, muted = true))
                    // one line height whether or not there is a Chinese character in it: the tiles of a row line up
                    add(text(t.second, 24f).apply { isFallbackLineSpacing = false }, top = 4)
                    if (t.third.isNotEmpty()) add(text(t.third, 13f, muted = true), top = 2)
                    contentDescription = "${t.first} ${t.second} ${t.third}"
                }
                row.addView(shell().apply { addView(box) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { if (i > 0) leftMargin = dp(GAP) })
            }
            if (pair.size == 1) row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(GAP) })
            tiles.add(row)
        }
        tiles.visibility = if (list.isEmpty()) GONE else VISIBLE
    }

    // --- parts ------------------------------------------------------------------------------------

    private val onHeader = ContextThemeWrapper(context, R.style.ThemeOverlay_Assistant_WeatherHeader)

    /** Read afresh, past the resource cache: the charts use the same icons in the cards' colours. */
    @SuppressLint("ResourceType") // a vector drawable is an XML resource
    private fun headerIcon(@DrawableRes id: Int): Drawable = Drawable.createFromXml(resources, resources.getXml(id), onHeader.theme)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun MATCH_WRAP() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun LinearLayout.add(v: View, top: Int = GAP) = addView(v, MATCH_WRAP().apply { topMargin = dp(top) })
    private fun TextView.show(s: String) { text = s; visibility = if (s.isEmpty()) GONE else VISIBLE }

    private fun text(s: String, sp: Float, muted: Boolean = false, bold: Boolean = false) = TextView(context).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        setTextColor(MaterialColors.getColor(this, if (muted) com.google.android.material.R.attr.colorOnSurfaceVariant else com.google.android.material.R.attr.colorOnSurface))
    }

    private fun white(sp: Float, weight: Int) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(Color.WHITE)
        includeFontPadding = false
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        if (sp > 40) setPadding(0, 0, 0, dp(6))
    }

    private fun shell() = MaterialCardView(context).apply {
        radius = dp(24).toFloat()
        strokeWidth = 0
        cardElevation = 0f
        setCardBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainer))
    }

    /** a heading, and at its end the keys of the chart below */
    private fun title(s: String, vararg end: View) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(text(s, 15f, bold = true).also { ViewCompat.setAccessibilityHeading(it, true) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        for (v in end) addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(14) })
    }

    private fun key(color: Int, name: String, bar: Boolean = false) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(View(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(context.getColor(color)) }
        }, LinearLayout.LayoutParams(dp(if (bar) 8 else 14), dp(if (bar) 10 else 3)))
        addView(text(name, 13f, muted = true), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
    }

    /** @param wide the part that goes to the edges of the card (it brings its own margins) */
    private fun card(vararg parts: View, wide: View? = null): View {
        val inside = column().apply { setPadding(0, dp(16), 0, dp(16)) }
        for ((i, p) in parts.withIndex()) inside.addView(p, MATCH_WRAP().apply {
            if (i > 0) topMargin = dp(if (p is TextView) 8 else 14)
            val side = dp(if (p === wide) (if (p is FrameLayout) 0 else 6) else 18)
            leftMargin = side
            rightMargin = side
        })
        return shell().apply { addView(inside, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }.also { page.add(it) }
    }

    private companion object {
        /** between cards */
        const val GAP = 12
    }
}
