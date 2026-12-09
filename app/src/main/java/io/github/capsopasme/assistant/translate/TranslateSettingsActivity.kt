package io.github.capsopasme.assistant.translate

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Offline translation: model file, engine settings, a test box and the engine's state. */
class TranslateSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.translate_title)
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settingsContainer, TranslateSettingsFragment()).commit()
        }
    }
}

class TranslateSettingsFragment : PreferenceFragmentCompat() {
    private var testing = false
    private var benchError: String? = null  // the last benchmark failed: shown until the next run

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) MtModels.import(requireContext(), uri)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.translate_preferences, rootKey)
        val ctx = requireContext().applicationContext
        MtModels.cleanup(ctx)

        findPreference<ListPreference>(Prefs.KEY_MT_MODEL)?.setOnPreferenceChangeListener { _, _ ->
            TranslateEngine.unload(ctx)
            view?.post { refresh() }
            true
        }
        findPreference<ListPreference>(Prefs.KEY_MT_THREADS)?.setOnPreferenceChangeListener { _, _ ->
            TranslateEngine.unload(ctx)
            true
        }
        click("mt_status") { onStatusClick() }
        click("mt_import") { pick.launch(arrayOf("application/octet-stream", "*/*")) }
        click("mt_delete") { confirmDelete() }
        click("mt_test") { testDialog() }
        click("mt_bench") { benchmark() }
        click("mt_enable") {
            TranslateEngine.resetCrashes(ctx)
            refresh()
        }
        click("mt_diag") { copyDiag() }
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MtModels.state.collect { refresh() }
            }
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
        val v = MtModels.selected(ctx)
        val installed = MtModels.installed(ctx, v)
        val part = MtModels.partialBytes(ctx, v)
        val status = findPreference<Preference>("mt_status") ?: return
        when (val s = MtModels.state.value) {
            is MtModels.State.Downloading -> {
                status.title = "正在下载（点按暂停）"
                status.summary = "${s.source}：${MtModels.gb(s.done)} / ${MtModels.gb(s.total)}" +
                    (if (s.bytesPerSec > 0) "，${MtModels.gb(s.bytesPerSec)}/s" else "") +
                    "，${s.done * 100 / s.total.coerceAtLeast(1)}%"
            }
            is MtModels.State.Verifying -> {
                status.title = "正在校验"
                status.summary = "SHA-256：${s.done * 100 / s.total.coerceAtLeast(1)}%"
            }
            is MtModels.State.Importing -> {
                status.title = "正在导入（点按取消）"
                status.summary = "${MtModels.gb(s.done)} / ${MtModels.gb(s.total)}"
            }
            else -> {
                status.title = when {
                    installed -> "已下载"
                    part > 0 -> "继续下载"
                    else -> "下载"
                }
                val failed = (s as? MtModels.State.Failed)?.message
                status.summary = when {
                    installed -> "${v.file}，${MtModels.gb(v.size)}，已校验"
                    failed != null -> "失败：$failed" + if (part > 0) "\n已下载 ${MtModels.gb(part)}，点按继续" else ""
                    part > 0 -> "已下载 ${MtModels.gb(part)} / ${MtModels.gb(v.size)}，点按继续（魔搭优先，失败时换 Hugging Face）"
                    else -> "${MtModels.gb(v.size)}，从魔搭 ModelScope 下载（失败时换 Hugging Face）；需要剩余空间 ${MtModels.gb(v.size + (1L shl 30))}"
                }
            }
        }
        val busy = MtModels.busy
        findPreference<Preference>("mt_import")?.isEnabled = !busy
        findPreference<Preference>("mt_delete")?.apply {
            isEnabled = !busy && (installed || part > 0)
            summary = when {
                installed -> "释放 ${MtModels.gb(v.size)}"
                part > 0 -> "删除未下载完的 ${MtModels.gb(part)}"
                else -> "没有文件"
            }
        }
        val usable = MtModels.usable(ctx) != null
        findPreference<Preference>("mt_test")?.isEnabled = usable && !testing
        findPreference<Preference>("mt_bench")?.apply {
            isEnabled = usable && !testing
            if (!testing) {
                val saved = savedBench(ctx)
                summary = benchError?.let { "测速失败：$it" }
                    ?: saved?.let { benchSummary(it) }
                    ?: "同一组句子分别用 2 / 3 / 4 线程各译一遍，比较速度（约一分钟）"
            }
        }
        findPreference<Preference>("mt_enable")?.isVisible = TranslateEngine.disabled(ctx)
        findPreference<Preference>("mt_diag")?.summary = diagText()
    }

    private fun onStatusClick() {
        val ctx = requireContext()
        when (MtModels.state.value) {
            is MtModels.State.Downloading, is MtModels.State.Importing, is MtModels.State.Verifying -> MtModels.cancel()
            else -> {
                val v = MtModels.selected(ctx)
                if (!MtModels.installed(ctx, v)) MtModels.download(ctx, v)
            }
        }
        refresh()
    }

    private fun confirmDelete() {
        val ctx = requireContext()
        val v = MtModels.selected(ctx)
        MaterialAlertDialogBuilder(ctx)
            .setTitle("删除 ${v.file}？")
            .setMessage("删除后要重新下载（${MtModels.gb(v.size)}）才能翻译和显示双语字幕。")
            .setPositiveButton("删除") { _, _ ->
                TranslateEngine.unload(ctx)
                MtModels.delete(ctx, v)
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = "例如：明天下午三点开会，别迟到"
            minLines = 2
        }
        val box = FrameLayout(ctx).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("试译")
            .setView(box)
            .setPositiveButton("翻译") { _, _ -> runTest(input.text.toString().trim()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runTest(text: String) {
        if (text.isEmpty()) return
        val ctx = requireContext().applicationContext
        // by script, not "has a Han character": Japanese has kanji too and goes into Chinese
        val lang = TextFilter.guessLang(text)
        val toEnglish = lang == "zh" || (lang.isEmpty() && TextFilter.cjkCount(text) > 0)
        val pref = findPreference<Preference>("mt_test") ?: return
        testing = true
        pref.summary = if (TranslateEngine.loaded) "翻译中…" else "加载模型并翻译中…（第一次要几秒）"
        refresh()
        viewLifecycleOwner.lifecycleScope.launch {
            val msg = try {
                val r = TranslateEngine.translate(ctx, text, if (toEnglish) "en" else "zh", if (toEnglish) "zh" else lang)
                if (r.ok) {
                    "${r.text}\n\n" + (if (r.loadMs > 300) "加载 ${r.loadMs} ms，" else "") +
                        "提示词 ${r.promptTokens} 词元（复用 ${r.reused}）${r.promptMs} ms，生成 ${r.genTokens} 词元 ${r.genMs} ms，" +
                        "%.1f 词元/秒".format(r.tokPerSec)
                } else "失败（${r.status}）：${r.error}"
            } catch (e: Exception) {
                "失败：${e.message}"
            }
            testing = false
            if (!isAdded) return@launch
            pref.summary = "输入一句话，中文译成英文，其他语言译成中文，显示用时"
            refresh()
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("译文")
                .setMessage(msg)
                .setPositiveButton("好", null)
                .setNeutralButton("复制") { _, _ ->
                    requireContext().getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("译文", msg.substringBefore("\n\n")))
                }
                .show()
        }
    }

    private fun benchmark() {
        val ctx = requireContext().applicationContext
        val pref = findPreference<Preference>("mt_bench") ?: return
        testing = true
        benchError = null
        refresh()
        viewLifecycleOwner.lifecycleScope.launch {
            val r = try {
                runCatching { TranslateEngine.benchmark(ctx) { p -> view?.post { pref.summary = p } } }
            } finally {
                // also when the page is closed mid-way: back to the configured thread count
                testing = false
                TranslateEngine.unload(ctx)
            }
            r.onFailure { benchError = it.message ?: it.javaClass.simpleName }
            if (!isAdded) return@launch
            refresh()
            r.onSuccess { j ->
                val best = j.optInt("best")
                if (best > 0 && best != Prefs.get(ctx).mtThreads) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle("测速结果")
                        .setMessage(benchSummary(j) + "\n\n改用 $best 线程？")
                        .setPositiveButton("改用") { _, _ ->
                            findPreference<ListPreference>(Prefs.KEY_MT_THREADS)?.value = best.toString()
                        }
                        .setNegativeButton("不改", null)
                        .show()
                }
            }
        }
    }

    /** the saved benchmark, if it was measured on the model selected now */
    private fun savedBench(ctx: android.content.Context): JSONObject? {
        val j = Prefs.get(ctx).mtBench?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return j.takeIf { it.optString("model") == MtModels.selected(ctx).file }
    }

    private fun benchSummary(j: JSONObject): String {
        val rows = j.optJSONArray("rows") ?: return ""
        val parts = (0 until rows.length()).map { i ->
            val r = rows.getJSONObject(i)
            "${r.optInt("threads")} 线程 %.1f 词元/秒".format(r.optDouble("tokPerSec"))
        }
        val best = j.optInt("best")
        val bestRow = (0 until rows.length()).map { rows.getJSONObject(it) }.firstOrNull { it.optInt("threads") == best }
        val cores = bestRow?.optString("engine")?.let { Regex("on cpu ([0-9,]+)").find(it)?.groupValues?.get(1) }
        val prompt = bestRow?.let { r ->
            val ms = r.optLong("promptMs")
            if (ms > 0) "，读入原文 %.0f 词元/秒".format(r.optInt("promptTokens") * 1000.0 / ms) else ""
        }.orEmpty()
        return parts.joinToString("，") +
            (if (best > 0) "（$best 线程最快" + (cores?.let { "，用 cpu $it" } ?: "") + prompt + "）" else "")
    }

    private fun diagText(): String {
        val ctx = context ?: return ""
        val lines = ArrayList<String>()
        lines += if (TranslateEngine.loaded) "模型已加载（加载用时 ${TranslateEngine.lastLoadMs} ms）" else "模型未加载（用到时才启动翻译进程）"
        TranslateEngine.last?.let { r ->
            lines += "上一次：${r.status}，生成 ${r.genTokens} 词元，" + "%.1f 词元/秒".format(r.tokPerSec) +
                (if (r.error.isNotEmpty()) "，${r.error}" else "")
        }
        TranslateEngine.lastExit?.let { lines += "翻译进程上次退出：$it" }
        if (TranslateEngine.disabled(ctx)) lines += "已因连续崩溃暂停"
        lines += "点按复制"
        return lines.joinToString("\n")
    }

    private fun copyDiag() {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val engine = TranslateEngine.describe()
            val text = buildString {
                appendLine("模型：${MtModels.selected(ctx).file}，已安装 ${MtModels.installed(ctx, MtModels.selected(ctx))}")
                if (engine.isNotEmpty()) appendLine("引擎：$engine")
                append(diagText().removeSuffix("点按复制").trim())
                savedBench(ctx)?.let { appendLine(); append("测速：").append(benchSummary(it)) }
            }
            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("翻译诊断", text))
            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show()
        }
    }
}
