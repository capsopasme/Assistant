package io.github.capsopasme.assistant.caption

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.translate.MtModels
import io.github.capsopasme.assistant.translate.TranslateSettingsActivity
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.launch
import java.util.Locale

/** Live bilingual captions: on/off, sound source (with a probe of the playback capture), display. */
class CaptionSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.caption_title)
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settingsContainer, CaptionSettingsFragment()).commit()
        }
    }
}

class CaptionSettingsFragment : PreferenceFragmentCompat() {
    private var probing = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.caption_preferences, rootKey)
        val ctx = requireContext().applicationContext
        click("caption_toggle") {
            lifecycleScope.launch {
                val r = CaptionController.toggle(ctx)
                if (!r.ok || r.leftApp) Toast.makeText(ctx, r.message, Toast.LENGTH_LONG).show()
                refresh()
            }
        }
        click("caption_probe") { probe() }
        click("caption_translate") { startActivity(Intent(ctx, TranslateSettingsActivity::class.java)) }
        // a running caption session picks the changes up when it next starts
        for (key in listOf(Prefs.KEY_CAPTION_SOURCE, Prefs.KEY_CAPTION_TEXT_SP)) {
            findPreference<ListPreference>(key)?.setOnPreferenceChangeListener { _, _ ->
                if (CaptionController.on) Toast.makeText(ctx, "关掉再打开字幕后生效", Toast.LENGTH_SHORT).show()
                true
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { CaptionController.status.collect { refresh() } }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun click(key: String, action: () -> Unit) {
        findPreference<Preference>(key)?.setOnPreferenceClickListener { action(); true }
    }

    private fun refresh() {
        val ctx = context ?: return
        findPreference<Preference>("caption_toggle")?.apply {
            title = if (CaptionController.on) "关闭双语字幕" else "打开双语字幕"
            summary = CaptionController.describe(ctx)
        }
        findPreference<Preference>("caption_translate")?.summary =
            if (MtModels.usable(ctx) != null) "翻译模型已就绪" else "还没有翻译模型：没有时字幕只显示原文"
        findPreference<Preference>("caption_probe")?.isEnabled = !probing
    }

    private fun probe() {
        val ctx = requireContext().applicationContext
        probing = true
        refresh()
        findPreference<Preference>("caption_probe")?.summary = "正在录 5 秒…"
        lifecycleScope.launch {
            val line = try {
                CaptureSource.probe(ctx, "playback", 5)
            } finally {
                probing = false
            }
            findPreference<Preference>("caption_probe")?.summary = explain(line)
            refresh()
        }
    }

    /** "PROBE frames=.. rms=.. peak=.. nonzero=.." → a verdict in words */
    private fun explain(line: String): String {
        if (line.startsWith("ERR")) return "抓取失败：${line.removePrefix("ERR").trim()}\n可以改用麦克风做字幕"
        if (!line.startsWith("PROBE")) return "检测失败：$line"
        val kv = line.removePrefix("PROBE").trim().split(' ').mapNotNull {
            val i = it.indexOf('=')
            if (i > 0) it.substring(0, i) to it.substring(i + 1) else null
        }.toMap()
        val frames = kv["frames"]?.toLongOrNull() ?: 0
        val rms = kv["rms"]?.toDoubleOrNull() ?: 0.0
        val nonZero = kv["nonzero"]?.toDoubleOrNull() ?: 0.0
        val detail = String.format(Locale.ROOT, "（%.1f 秒，音量 %.4f，有声 %.0f%%）", frames / 16000.0, rms, nonZero * 100)
        return when {
            frames == 0L -> "没有收到任何音频$detail"
            nonZero < 0.05 || rms < 0.0005 -> "听不到声音$detail：确认正在播放且音量不为零；部分应用禁止被录制时也会这样"
            else -> "能听到手机播放的声音 ✓$detail"
        }
    }
}
