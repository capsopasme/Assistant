package io.github.capsopasme.assistant.weather

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextPaint
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.google.android.material.color.MaterialColors
import io.github.capsopasme.assistant.R
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The charts of the weather page, drawn once per change: no animation, nothing runs while they are
 * on screen. Text keeps the text colours, the colour of a series is only on its mark; sizes follow
 * the system's font size.
 */
abstract class ChartView(context: Context) : View(context) {
    protected val density = resources.displayMetrics.density
    protected fun dp(v: Float) = v * density
    protected fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
    protected fun color(attr: Int) = MaterialColors.getColor(this, attr)

    protected val ink = color(com.google.android.material.R.attr.colorOnSurface)
    protected val muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant)
    protected val hairline = color(com.google.android.material.R.attr.colorOutlineVariant)
    /** the card the chart lies on: rings around marks are cut out in this colour */
    protected val surface = color(com.google.android.material.R.attr.colorSurfaceContainer)

    protected fun text(size: Float, tint: Int, bold: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(size)
        color = tint
        textAlign = Paint.Align.CENTER
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    protected fun TextPaint.line() = fontMetrics.let { it.descent - it.ascent }
    /** draws with the top of the line at [top] */
    protected fun Canvas.textAt(s: String, x: Float, top: Float, p: TextPaint) = drawText(s, x, top - p.fontMetrics.ascent, p)

    /** a value beside a curve: cut out of it where the curve is steep enough to run through */
    protected fun Canvas.value(s: String, x: Float, top: Float, p: TextPaint, behind: Int = surface) {
        val tint = p.color
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(4f)
        p.strokeJoin = Paint.Join.ROUND
        p.color = behind
        textAt(s, x, top, p)
        p.style = Paint.Style.FILL
        p.color = tint
        textAt(s, x, top, p)
    }

    protected fun line(tint: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(2f); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = tint
    }
    protected fun fill(tint: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint }

    protected fun Canvas.dot(x: Float, y: Float, mark: Paint, ring: Paint, r: Float = 4f) {
        drawCircle(x, y, dp(r + 2), ring)
        drawCircle(x, y, dp(r), mark)
    }

    private val icons = HashMap<Int, Drawable>()
    protected fun Canvas.icon(@DrawableRes id: Int, cx: Float, top: Float, size: Float) {
        val d = icons.getOrPut(id) { context.getDrawable(id)!!.mutate() }
        val l = (cx - size / 2).roundToInt()
        d.setBounds(l, top.roundToInt(), l + size.roundToInt(), (top + size).roundToInt())
        d.draw(this)
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(
        resolveSize(chartWidth(MeasureSpec.getSize(w)), w), resolveSize(chartHeight().roundToInt() + paddingTop + paddingBottom, h),
    )
    protected open fun chartWidth(available: Int) = available
    protected abstract fun chartHeight(): Float
}

/** A chart in columns; each one can be tapped and is read out by TalkBack on its own. */
abstract class ColumnsView(context: Context) : ChartView(context) {
    protected abstract val count: Int
    protected abstract val columnWidth: Float
    protected abstract fun describe(i: Int): String
    /** null: columns are not selectable */
    var onPick: ((Int) -> Unit)? = null
    protected open fun isPicked(i: Int) = false

    protected fun centre(i: Int) = columnWidth * (i + 0.5f)

    private val access = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float) = columnAt(x) ?: HOST_ID
        override fun getVisibleVirtualViews(ids: MutableList<Int>) { for (i in 0 until count) ids += i }
        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            node.contentDescription = if (id in 0 until count) describe(id) else ""
            @Suppress("DEPRECATION") // relative to this view, the way the helper wants them
            node.setBoundsInParent(Rect((columnWidth * id).toInt(), 0, (columnWidth * (id + 1)).toInt().coerceAtLeast(1), height.coerceAtLeast(1)))
            if (onPick != null) {
                node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
                node.isSelected = isPicked(id)
            }
        }
        override fun onPerformActionForVirtualView(id: Int, action: Int, args: Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || onPick == null || id !in 0 until count) return false
            onPick?.invoke(id)
            return true
        }
    }

    init { ViewCompat.setAccessibilityDelegate(this, access) }

    protected fun changed() {
        access.invalidateRoot()
        requestLayout()
        invalidate()
    }

    private fun columnAt(x: Float) = (x / columnWidth).toInt().takeIf { count > 0 && it in 0 until count }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = onPick != null
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val i = columnAt(e.x) ?: return false
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onPick?.invoke(i)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility") // every column is a virtual view with its own click action
    override fun onTouchEvent(e: MotionEvent) = taps.onTouchEvent(e) || super.onTouchEvent(e)
    override fun dispatchHoverEvent(e: MotionEvent) = access.dispatchHoverEvent(e) || super.dispatchHoverEvent(e)
    override fun dispatchKeyEvent(e: KeyEvent) = access.dispatchKeyEvent(e) || super.dispatchKeyEvent(e)
}

/** 24 hours: the temperature as a curve, the chance of rain or snow as bars in a band of its own. */
class HourlyView(context: Context) : ColumnsView(context) {
    private var hours: List<Hour> = emptyList()
    private var now = 0L

    fun bind(h: List<Hour>, now: Long) { hours = h; this.now = now; curve = null; changed() }

    override val count get() = hours.size
    private val clock = text(13f, muted)
    private val day = text(13f, ink, bold = true)
    private val temp = text(15f, ink)
    private val percent = text(12f, muted)
    private val warm = line(context.getColor(R.color.chart_warm))
    private val warmFill = fill(context.getColor(R.color.chart_warm))
    private val ring = fill(surface)
    private val wash = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rain = fill(context.getColor(R.color.chart_rain))
    private val rule = Paint().apply { color = hairline; strokeWidth = density.coerceAtLeast(1f) }

    override val columnWidth get() = maxOf(dp(54f), temp.measureText("-00°") + dp(12f))
    override fun chartWidth(available: Int) = maxOf(available.takeIf { count == 0 } ?: 0, (columnWidth * count).roundToInt())

    /** worth a band only if there is something to show */
    val wet get() = hours.any { (it.pop ?: 0) >= 10 }

    private val iconTop get() = clock.line() + dp(6f)
    private val curveTop get() = iconTop + dp(30f) + dp(8f) + temp.line() + dp(6f)
    private val curveHeight get() = dp(76f)
    private val barTop get() = curveTop + curveHeight + dp(16f)
    private val barHeight get() = dp(32f)
    override fun chartHeight() = if (wet) barTop + percent.line() + dp(2f) + barHeight + dp(2f) else curveTop + curveHeight + dp(8f)

    private fun isNow(h: Hour) = now - h.time.toInstant().toEpochMilli() in 0 until 3600_000L
    private fun hourLabel(i: Int): String {
        val h = hours[i]
        return if (isNow(h)) "现在" else if (h.time.hour == 0) WeatherText.weekday(h.time.dayOfWeek) else "${h.time.hour} 时"
    }
    override fun describe(i: Int): String {
        val h = hours[i]
        return (if (isNow(h)) "现在" else "${WeatherText.weekday(h.time.dayOfWeek)} ${h.time.hour} 时") + "，${h.text}，${h.temp} 度" +
            (h.pop?.takeIf { it > 0 }?.let { "，降水概率 $it%" } ?: "")
    }

    private var curve: Path? = null
    private var area: Path? = null
    private var ys = FloatArray(0)

    private fun build() {
        val (lo, hi) = Curve.range(hours.map { it.temp })
        val xs = FloatArray(count) { centre(it) }
        ys = FloatArray(count) { curveTop + curveHeight * (hi - hours[it].temp) / (hi - lo) }
        val c = Curve.path(xs, ys)
        curve = c
        area = Path(c).apply { lineTo(xs.last(), curveTop + curveHeight + dp(8f)); lineTo(xs.first(), curveTop + curveHeight + dp(8f)); close() }
        val tint = warm.color
        wash.shader = LinearGradient(0f, curveTop, 0f, curveTop + curveHeight + dp(8f), ColorUtils.setAlphaComponent(tint, 46), ColorUtils.setAlphaComponent(tint, 0), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        if (hours.isEmpty()) return
        if (curve == null) build()
        // a new day begins
        for (i in 1 until count) if (hours[i].time.hour == 0) c.drawLine(columnWidth * i, clock.line() + dp(4f), columnWidth * i, curveTop + curveHeight + dp(8f), rule)
        c.drawPath(area!!, wash)
        c.drawPath(curve!!, warm)
        for (i in hours.indices) {
            val h = hours[i]
            val x = centre(i)
            c.textAt(hourLabel(i), x, 0f, if (isNow(h) || h.time.hour == 0) day else clock)
            c.icon(WeatherIcons.of(h.code), x, iconTop, dp(30f))
            c.value("${h.temp}°", x + dp(2f), ys[i] - dp(6f) - temp.line(), temp)
            if (isNow(h)) c.dot(x, ys[i], warmFill, ring)
        }
        if (!wet) return
        val base = barTop + percent.line() + dp(2f) + barHeight
        c.drawLine(0f, base, columnWidth * count, base, rule)
        for (i in hours.indices) {
            val p = hours[i].pop ?: 0
            if (p < 5) continue
            val x = centre(i)
            val top = base - (barHeight * p / 100f).coerceAtLeast(dp(2f))
            c.column(x - dp(7f), top, x + dp(7f), base, rain)
            if (p >= 10) c.textAt("$p%", x, top - dp(2f) - percent.line(), percent)
        }
    }
}

/** round at the data end, square on the baseline */
private val corner = Path()
private fun Canvas.column(l: Float, t: Float, r: Float, b: Float, p: Paint) {
    val q = minOf((r - l) / 2, (b - t), (r - l) * 0.28f)
    corner.rewind()
    corner.addRoundRect(l, t, r, b, floatArrayOf(q, q, q, q, 0f, 0f, 0f, 0f), Path.Direction.CW)
    drawPath(corner, p)
}

/** The week: highs and lows as two curves over the same scale, one column a day; a tap picks the day. */
class DailyView(context: Context) : ColumnsView(context) {
    private var days: List<Day> = emptyList()
    private var today: LocalDate = LocalDate.MIN
    var picked = 0
        set(v) { field = v; changed() }

    fun bind(d: List<Day>, today: LocalDate) { days = d; this.today = today; lines = null; picked = picked.coerceIn(0, maxOf(0, d.size - 1)) }

    override val count get() = days.size
    override fun isPicked(i: Int) = i == picked
    override val columnWidth get() = if (count == 0) 1f else width.toFloat() / count

    private val name = text(14f, ink)
    private val nameBold = text(14f, ink, bold = true)
    private val small = text(12f, muted)
    private val temp = text(15f, ink)
    private val warm = context.getColor(R.color.chart_warm)
    private val cool = context.getColor(R.color.chart_cool)
    private val ring = fill(surface)
    private val pickedColor = color(com.google.android.material.R.attr.colorSurfaceContainerHighest)
    private val pick = fill(pickedColor)
    private val pickedRing = fill(pickedColor)
    private val high = line(warm)
    private val highDot = fill(warm)
    private val low = line(cool)
    private val lowDot = fill(cool)

    private val iconTop get() = dp(10f) + name.line() + small.line() + dp(6f)
    private val icon get() = dp(30f)
    private val curveTop get() = iconTop + icon + dp(8f) + temp.line() + dp(8f)
    private val curveHeight get() = dp(104f)
    private val nightTop get() = curveTop + curveHeight + dp(8f) + temp.line() + dp(8f)
    val wet get() = days.any { chance(it) >= 10 }
    override fun chartHeight() = nightTop + icon + (if (wet) dp(4f) + small.line() else 0f) + dp(10f)

    private fun chance(d: Day) = maxOf(d.day.pop ?: 0, d.night.pop ?: 0)
    override fun describe(i: Int): String = days[i].let { d ->
        "${WeatherText.dayName(d.date, today)}，${WeatherText.condition(d)}，最高 ${d.max} 度，最低 ${d.min} 度" +
            (chance(d).takeIf { it >= 10 }?.let { "，降水概率 $it%" } ?: "")
    }

    /** made once for the data and the width, not on every draw */
    private class Lines(val xs: FloatArray, val highs: FloatArray, val lows: FloatArray) {
        val high = Curve.path(xs, highs)
        val low = Curve.path(xs, lows)
    }
    private var lines: Lines? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { lines = null }

    private fun build(): Lines {
        val (lo, hi) = Curve.range(days.flatMap { listOf(it.max, it.min) }, 8)
        fun y(t: Int) = curveTop + curveHeight * (hi - t) / (hi - lo)
        return Lines(FloatArray(count) { centre(it) }, FloatArray(count) { y(days[it].max) }, FloatArray(count) { y(days[it].min) })
    }

    override fun onDraw(c: Canvas) {
        if (days.isEmpty()) return
        val at = lines ?: build().also { lines = it }
        val xs = at.xs
        val highs = at.highs
        val lows = at.lows
        c.drawRoundRect(columnWidth * picked + dp(1f), 0f, columnWidth * (picked + 1) - dp(1f), height.toFloat(), dp(16f), dp(16f), pick)
        c.drawPath(at.high, high)
        c.drawPath(at.low, low)
        for ((i, d) in days.withIndex()) {
            val x = xs[i]
            c.textAt(WeatherText.dayName(d.date, today), x, dp(10f), if (i == picked) nameBold else name)
            c.textAt("${d.date.monthValue}/${d.date.dayOfMonth}", x, dp(10f) + name.line(), small)
            c.icon(WeatherIcons.of(d.day.code), x, iconTop, icon)
            val r = if (i == picked) pickedRing else ring
            c.dot(x, highs[i], highDot, r)
            c.dot(x, lows[i], lowDot, r)
            val behind = if (i == picked) pickedColor else surface
            c.value("${d.max}°", x + dp(2f), highs[i] - dp(8f) - temp.line(), temp, behind)
            c.value("${d.min}°", x + dp(2f), lows[i] + dp(8f), temp, behind)
            c.icon(WeatherIcons.of(d.night.code, night = true), x, nightTop, icon)
            chance(d).takeIf { it >= 10 }?.let { c.textAt("$it%", x, nightTop + icon + dp(4f), small) }
        }
    }
}

/** Rain or snow in the next two hours, a bar for every five minutes. */
class RainView(context: Context) : ChartView(context) {
    private var slots: List<RainSlot> = emptyList()

    fun bind(s: List<RainSlot>) { slots = s.take(SLOTS); requestLayout(); invalidate() }

    private val small = text(12f, muted)
    private val bar = fill(context.getColor(R.color.chart_rain))
    private val rule = Paint().apply { color = hairline; strokeWidth = density.coerceAtLeast(1f) }
    private val plot get() = dp(64f)
    override fun chartHeight() = plot + dp(6f) + small.line()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat() / SLOTS
        // a drizzle must not fill the chart like a downpour does
        val top = maxOf(slots.maxOfOrNull { it.mm } ?: 0.0, FULL_MM).toFloat()
        for ((i, s) in slots.withIndex()) {
            if (s.mm <= 0.0) continue
            val h = (plot * s.mm.toFloat() / top).coerceAtLeast(dp(2f))
            c.column(w * i + dp(1f), plot - h, w * (i + 1) - dp(1f), plot, bar)
        }
        c.drawLine(0f, plot, width.toFloat(), plot, rule)
        for ((k, s) in listOf("现在", "30 分", "1 小时", "90 分", "2 小时").withIndex()) {
            small.textAlign = when (k) { 0 -> Paint.Align.LEFT; 4 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            c.textAt(s, width * k / 4f, plot + dp(6f), small)
        }
    }

    companion object {
        const val SLOTS = 24
        /** 3 mm an hour, as five minutes of it */
        private const val FULL_MM = 0.25
    }
}

/** The sun's way from rise to set, and where it is on it. */
class SunView(context: Context) : ChartView(context) {
    private var rise: OffsetDateTime? = null
    private var set: OffsetDateTime? = null
    private var at: Float? = null

    fun bind(rise: OffsetDateTime, set: OffsetDateTime, now: Long) {
        this.rise = rise
        this.set = set
        val length = Duration.between(rise, set).toMillis().coerceAtLeast(1)
        at = ((now - rise.toInstant().toEpochMilli()).toFloat() / length).takeIf { it in 0f..1f }
        contentDescription = "日出 ${WeatherText.clock(rise)}，日落 ${WeatherText.clock(set)}"
        requestLayout()
        invalidate()
    }

    private val value = text(16f, ink)
    private val small = text(13f, muted)
    private val track = line(hairline)
    private val sun = line(context.getColor(R.color.wx_sun))
    private val sunDot = fill(context.getColor(R.color.wx_sun))
    private val ring = fill(surface)
    private val rule = Paint().apply { color = hairline; strokeWidth = density.coerceAtLeast(1f) }
    private val arc get() = dp(78f)
    private val box = RectF()
    override fun chartHeight() = arc + dp(18f) + small.line() + value.line()

    override fun onDraw(c: Canvas) {
        val r = rise ?: return
        val s = set ?: return
        val base = arc + dp(8f)
        val half = minOf(width / 2f - dp(28f), dp(150f))
        val mid = width / 2f
        box.set(mid - half, base - (arc - dp(2f)), mid + half, base + (arc - dp(2f)))
        c.drawLine(0f, base, width.toFloat(), base, rule)
        c.drawArc(box, 180f, 180f, false, track)
        at?.let {
            c.drawArc(box, 180f, 180f * it, false, sun)
            val a = PI * (1 - it)
            c.dot(mid + half * cos(a).toFloat(), base - (arc - dp(2f)) * sin(a).toFloat(), sunDot, ring, 7f)
        }
        val row = base + dp(10f)
        val length = Duration.between(r, s).toMinutes()
        for ((k, t) in listOf("日出" to WeatherText.clock(r), "白昼" to "${length / 60} 小时 ${length % 60} 分", "日落" to WeatherText.clock(s)).withIndex()) {
            val align = when (k) { 0 -> Paint.Align.LEFT; 2 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            small.textAlign = align
            value.textAlign = align
            c.textAt(t.first, width * k / 2f, row, small)
            c.textAt(t.second, width * k / 2f, row + small.line(), value)
        }
    }
}
