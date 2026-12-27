package io.github.capsopasme.assistant.weather

import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.capsopasme.assistant.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * The forecast on one page: opened by the weather notifications and from the settings. Shows what
 * is stored at once, then fetches what is out of date. Nothing runs while it is open.
 */
class WeatherActivity : AppCompatActivity() {
    private lateinit var page: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private var loading: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        toolbar = findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.weather_title)
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
            menu.add("刷新").setIcon(R.drawable.ic_refresh).setShowAsActionFlags(MenuItem.SHOW_AS_ACTION_ALWAYS)
                .setOnMenuItemClickListener { load(force = true); true }
            menu.add("设置").setIcon(R.drawable.ic_settings).setShowAsActionFlags(MenuItem.SHOW_AS_ACTION_ALWAYS)
                .setOnMenuItemClickListener { startActivity(Intent(context, WeatherSettingsActivity::class.java)); true }
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(24))
        }
        findViewById<FrameLayout>(R.id.settingsContainer).addView(ScrollView(this).apply { addView(page) })
    }

    override fun onStart() {
        super.onStart()
        load(force = false)
    }

    private fun load(force: Boolean) {
        if (loading?.isActive == true) return
        loading = lifecycleScope.launch {
            val ctx = applicationContext
            val prefs = WeatherPrefs(ctx)
            if (!prefs.configured || (WeatherPlaces.known(ctx) == null && !prefs.follow)) {
                page.removeAllViews()
                text("还没有配置好。到右上角的设置里填写和风天气的账户信息，并选择地点。", 16f, muted = true)
                return@launch
            }
            WeatherPlaces.known(ctx)?.let { p -> show(withContext(Dispatchers.IO) { WeatherRepo.snapshot(ctx, p) }, "正在更新…") }
            var problem: String? = null
            val place = try {
                // a tap on refresh again and again still asks at most every half minute
                WeatherRepo.refresh(ctx, Product.entries) { if (force) 30_000L else it.maxAgeMs }
            } catch (e: WeatherException) {
                problem = e.message
                WeatherPlaces.known(ctx)
            }
            if (place == null) {
                page.removeAllViews()
                text(problem ?: "没有数据", 16f, muted = true)
            } else {
                show(withContext(Dispatchers.IO) { WeatherRepo.snapshot(ctx, place) }, problem?.let { "更新失败：$it" })
            }
        }
    }

    private fun show(s: Snapshot, status: String?) {
        page.removeAllViews()
        val t = System.currentTimeMillis()
        toolbar.title = s.place.name
        val updated = maxOf(s.nowAt, s.daysAt)
        text(listOfNotNull(if (updated > 0) "${WeatherText.ago(updated, t)}更新" else null, status).joinToString(" · "), 13f, muted = true)

        s.now?.let { n ->
            text("${WeatherText.emoji(n.code)}  ${n.temp}°", 52f, top = 8)
            text(WeatherText.now(n), 16f, top = 2)
        }
        for (a in s.alerts.orEmpty()) {
            text("⚠ ${WeatherText.alertTitle(a)}", 16f, top = 14).apply {
                setTextColor(MaterialColors.getColor(this, if (a.rank >= 3) androidx.appcompat.R.attr.colorError else com.google.android.material.R.attr.colorTertiary))
                setOnClickListener { showAlert(a) }
            }
            val until = a.expires?.let { "，到 ${WeatherText.clock(it)}" }.orEmpty()
            text("${a.sender}${if (a.issued > 0) " ${WeatherText.clock(a.issued)} 发布" else ""}$until（点标题看全文）", 13f, muted = true)
        }

        heading("短时降水")
        val outlook = s.rain?.takeIf { t - s.rainAt < 2 * 3600_000L }?.let { WeatherText.rainOutlook(it, t) }
        text(
            outlook ?: if (WeatherStore.get(this).rainUnsupported(s.place.at, t)) "这个地点没有分钟级降水预报（只覆盖中国大陆）"
            else "还没有最新数据", 16f,
        )

        if (s.hours.isNotEmpty()) {
            heading("24 小时")
            val row = LinearLayout(this)
            for (h in s.hours.take(24)) {
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, 0, dp(18), 0) }
                text("${h.time.hour} 时", 13f, muted = true, into = col)
                text(WeatherText.emoji(h.code), 20f, top = 4, into = col).contentDescription = h.text
                text("${h.temp}°", 16f, top = 4, into = col)
                text(h.pop?.takeIf { it >= 10 }?.let { "$it%" } ?: " ", 12f, muted = true, into = col)
                row.addView(col)
            }
            page.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        }

        val today = s.days.firstOrNull()?.sunrise?.offset?.let { java.time.OffsetDateTime.now(it).toLocalDate() } ?: LocalDate.now()
        val days = s.days.filter { it.date >= today }
        if (days.isNotEmpty()) heading("未来 ${days.size} 天")
        for (d in days) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            text(WeatherText.dayName(d.date, today), 16f, into = row).layoutParams = LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT)
            val pop = maxOf(d.day.pop ?: 0, d.night.pop ?: 0)
            text("${WeatherText.emoji(d.day.code)} ${WeatherText.condition(d)}" + if (pop >= 20) "  $pop%" else "", 16f, into = row)
                .layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            text("${d.min}° / ${d.max}°", 16f, into = row)
            row.setPadding(0, dp(7), 0, dp(7))
            page.addView(row)
        }
        days.firstOrNull()?.let { d ->
            if (d.sunrise != null && d.sunset != null) text(
                "日出 ${d.sunrise.hour}:%02d · 日落 ${d.sunset.hour}:%02d".format(d.sunrise.minute, d.sunset.minute), 13f, muted = true, top = 6,
            )
        }
        // the service's terms ask for this next to the data
        text("天气数据来自和风天气 QWeather", 12f, muted = true, top = 20)
    }

    private fun showAlert(a: Alert) {
        MaterialAlertDialogBuilder(this).setTitle(WeatherText.alertTitle(a)).setMessage(WeatherText.alertBody(a).ifEmpty { "没有详细内容" })
            .setPositiveButton("好", null).show()
    }

    private fun heading(s: String) = text(s, 14f, top = 22).apply {
        setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
        setPadding(0, 0, 0, dp(6))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun text(s: String, sp: Float, muted: Boolean = false, top: Int = 0, into: ViewGroup = page): TextView {
        val v = TextView(this).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(MaterialColors.getColor(this, if (muted) com.google.android.material.R.attr.colorOnSurfaceVariant else com.google.android.material.R.attr.colorOnSurface))
        }
        v.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        into.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
        return v
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
