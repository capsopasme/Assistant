package io.github.capsopasme.assistant.weather

import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.capsopasme.assistant.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The forecast on one page ([WeatherPage]): "打开天气", the weather notifications and the settings
 * lead here. Shows what is stored at once, then fetches what is out of date. Nothing runs while it
 * is open.
 */
class WeatherActivity : AppCompatActivity() {
    private lateinit var page: WeatherPage
    private lateinit var toolbar: MaterialToolbar
    private lateinit var progress: LinearProgressIndicator
    private var loading: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        toolbar = findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.weather_title)
            setNavigationIcon(R.drawable.ic_back)
            navigationContentDescription = "返回"
            setNavigationOnClickListener { finish() }
            menu.add("刷新").setIcon(R.drawable.ic_refresh).setShowAsActionFlags(MenuItem.SHOW_AS_ACTION_ALWAYS)
                .setOnMenuItemClickListener { load(force = true); true }
            menu.add("设置").setIcon(R.drawable.ic_settings).setShowAsActionFlags(MenuItem.SHOW_AS_ACTION_ALWAYS)
                .setOnMenuItemClickListener { openSettings(); true }
        }
        page = WeatherPage(this).apply {
            onAlert = ::showAlert
            onSettings = ::openSettings
        }
        progress = LinearProgressIndicator(this).apply { isIndeterminate = true; visibility = View.INVISIBLE }
        val root = findViewById<LinearLayout>(R.id.settingsRoot)
        root.addView(progress, 1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        findViewById<FrameLayout>(R.id.settingsContainer).addView(page)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            // the page scrolls on under the gesture line and ends above it
            page.updatePadding(bottom = bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        load(force = false)
    }

    private fun openSettings() = startActivity(Intent(this, WeatherSettingsActivity::class.java))

    private fun load(force: Boolean) {
        if (loading?.isActive == true) return
        loading = lifecycleScope.launch {
            val ctx = applicationContext
            val prefs = WeatherPrefs(ctx)
            if (!prefs.configured || (WeatherPlaces.known(ctx) == null && !prefs.follow)) {
                title(null)
                page.nothing("天气还没有配置好。\n填写和风天气的账户信息，并选择地点。", settings = true)
                return@launch
            }
            val stored = WeatherPlaces.known(ctx)?.let { p -> withContext(Dispatchers.IO) { WeatherRepo.snapshot(ctx, p) } }?.takeIf { it.now != null || it.days.isNotEmpty() }
            if (stored != null) show(stored, null) else page.nothing("正在获取天气…", settings = false)
            progress.show()
            try {
                var problem: String? = null
                val place = try {
                    // a tap on refresh again and again still asks at most every half minute
                    WeatherRepo.refresh(ctx, Product.entries) { if (force) 30_000L else it.maxAgeMs }
                } catch (e: WeatherException) {
                    problem = e.message
                    WeatherPlaces.known(ctx)
                }
                val s = place?.let { withContext(Dispatchers.IO) { WeatherRepo.snapshot(ctx, it) } }
                if (s == null || (s.now == null && s.days.isEmpty())) page.nothing(problem ?: "没有数据", settings = problem != null)
                else show(s, problem?.let { "更新失败：$it" })
            } finally {
                progress.hide()
            }
        }
    }

    private fun title(s: Snapshot?) {
        toolbar.title = s?.place?.name ?: getString(R.string.weather_title)
        val updated = s?.let { maxOf(it.nowAt, it.daysAt) } ?: 0L
        toolbar.subtitle = if (updated > 0) "${WeatherText.ago(updated, System.currentTimeMillis())}更新" else null
    }

    private fun show(s: Snapshot, problem: String?) {
        val t = System.currentTimeMillis()
        title(s)
        page.bind(s, problem, t, WeatherStore.get(this).rainUnsupported(s.place.at, t))
    }

    private fun showAlert(a: Alert) {
        MaterialAlertDialogBuilder(this).setTitle(WeatherText.alertTitle(a)).setMessage(WeatherText.alertBody(a).ifEmpty { "没有详细内容" })
            .setPositiveButton("好", null).show()
    }
}
