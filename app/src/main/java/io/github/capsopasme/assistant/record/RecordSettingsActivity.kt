package io.github.capsopasme.assistant.record

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.system.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** recctl settings; also opened by long-pressing the record tile. */
class RecordSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.record_title)
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settingsContainer, RecordSettingsFragment()).commit()
        }
    }
}

class RecordSettingsFragment : PreferenceFragmentCompat() {

    private var st: RecordState.Snapshot? = null
    private var cfg: Map<String, String>? = null
    private var poll: Job? = null
    private var watch: Job? = null
    /** a long root task (self-test, restart…) is running: no polling meanwhile */
    private var busy = false
    private val store = ConfigStore()

    /**
     * Preference values come from the module's config (and the switch from its state); a change
     * goes to the module. Nothing is written before the module's real values are known:
     * preferences persist their initial value while they are inflated, and that must not reach
     * the module.
     */
    private inner class ConfigStore : PreferenceDataStore() {
        var syncing = true
        private val writable get() = !syncing && isResumed

        override fun getBoolean(key: String, defValue: Boolean): Boolean = when (key) {
            "RECORD" -> st?.active ?: defValue
            else -> cfg?.get(key)?.let { it == "1" } ?: defValue
        }

        override fun getInt(key: String, defValue: Int): Int = cfg?.get(key)?.toIntOrNull() ?: defValue

        override fun getString(key: String, defValue: String?): String? = when (key) {
            "rc_sensitivity" -> cfg?.let { sensitivity(it) } ?: defValue
            else -> cfg?.get(key) ?: defValue
        }

        override fun putBoolean(key: String, value: Boolean) {
            if (!writable) return
            if (key == "RECORD") {
                if (st == null) return
                act(if (value) "开始录音" else "停止录音") { if (value) RecCtl.start() else RecCtl.stop() }
            } else if (cfg != null) {
                write(key) { RecCtl.set(key, if (value) "1" else "0") }
            }
        }

        override fun putInt(key: String, value: Int) {
            if (!writable || cfg == null) return
            write(key) { RecCtl.set(key, value.toString()) }
        }

        override fun putString(key: String, value: String?) {
            if (!writable || value == null) return
            val c = cfg ?: return
            if (key == "rc_sensitivity") setSensitivity(c, value) else write(key) { RecCtl.set(key, value) }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = store
        setPreferencesFromResource(R.xml.record_preferences, rootKey)
        st = RecordState.current
        show()
        click("rc_status") { refreshNow(withConfig = true) }
        click("rc_pause") { pauseOrResume() }
        click("rc_mark") { markDialog() }
        click("rc_files") { showFiles() }
        click("rc_probe") { probe() }
        click("rc_config") { allConfig() }
        click("rc_log") { showLog() }
        click("rc_restart") { restart() }
    }

    override fun onResume() {
        super.onResume()
        poll?.cancel()
        watch?.cancel()
        // the daemon's pushes (stop by a guard, pause, …) show at once
        watch = viewLifecycleOwner.lifecycleScope.launch {
            RecordState.flow.collect { s -> if (s != null && !busy) { st = s; show() } }
        }
        poll = viewLifecycleOwner.lifecycleScope.launch {
            var first = true
            while (isActive) {
                if (!busy) refresh(withConfig = first || cfg == null)
                first = false
                // live counters while recording; otherwise the pushes are enough, poll slowly
                delay(if (st?.active == true) 3_000 else 15_000)
            }
        }
    }

    override fun onPause() {
        poll?.cancel()
        watch?.cancel()
        super.onPause()
    }

    private fun click(key: String, action: () -> Unit) {
        findPreference<Preference>(key)?.setOnPreferenceClickListener { action(); true }
    }

    private fun refreshNow(withConfig: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch { refresh(withConfig) }
    }

    private suspend fun refresh(withConfig: Boolean) {
        val s = withContext(Dispatchers.IO) { runCatching { RecCtl.status() }.getOrNull() }
        val c = if (s != null && withConfig) withContext(Dispatchers.IO) { runCatching { RecCtl.config() }.getOrNull() } else cfg
        if (!isAdded) return
        st = s
        cfg = if (s == null) null else c
        show()
    }

    /** Write one setting, report a failure or when it applies, then read back what the module made of it. */
    private fun write(what: String, block: suspend () -> RootShell.Result) {
        if (view == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { block() }.getOrElse { RootShell.Result(-1, it.message.orEmpty()) } }
            if (!isAdded) return@launch
            if (!r.ok) {
                toast("$what：${RecCtl.message(r)}")
            } else {
                // "PRESET=generic（下次开始录音时生效）": worth saying while a recording runs
                val note = Regex("（[^（）]*生效）").find(r.out)?.value
                if (note != null && st?.active == true) toast(note.trim('（', '）'))
            }
            delay(300)
            refresh(withConfig = true)
        }
    }

    /** A command to the daemon (start, stop, pause…): report a failure, then read the new state. */
    private fun act(what: String, ok: String? = null, block: suspend () -> RootShell.Result) {
        if (view == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { block() }.getOrElse { RootShell.Result(-1, it.message.orEmpty()) } }
            if (!isAdded) return@launch
            if (!r.ok) toast("$what：${RecCtl.message(r)}") else if (ok != null) toast(ok)
            delay(300)
            refresh(withConfig = false)
        }
    }

    // --- display ----------------------------------------------------------------------------------

    private val configKeys = listOf(
        "VAD", "rc_sensitivity", "HANGOVER_MS", "PRE_ROLL_MS",
        "PRESET", "BITRATE_KBPS", "SPLIT_SILENCE_MIN", "MAX_FILE_MIN", "RETAIN_DAYS", "NOMEDIA",
        "MAX_HOURS", "MIN_BATTERY", "MAX_TEMP_C", "MIN_FREE_MB", "PAUSE_ON_MIC_BLOCK", "AUTOSTART",
        "rc_config",
    )

    private fun show() {
        val status = findPreference<Preference>("rc_status") ?: return
        val s = st
        val c = cfg
        for (k in configKeys) findPreference<Preference>(k)?.isEnabled = s != null && c != null
        for (k in listOf("RECORD", "rc_files", "rc_log", "rc_restart")) findPreference<Preference>(k)?.isEnabled = s != null
        findPreference<Preference>("rc_probe")?.isEnabled = s != null && !s.active
        findPreference<Preference>("rc_mark")?.isEnabled = s != null && s.active && s.state != "starting"

        if (s == null) {
            status.title = "recctl"
            status.summary = when (RecordState.problem) {
                null -> "读取中…"
                "未安装录音模块" -> "✗ 没有安装 recctl 模块：在 KernelSU 管理器里刷入 recctl-v*.zip 后重启"
                "录音模块已停用" -> "✗ recctl 模块在 KernelSU 管理器里被停用了"
                "没有 root" -> "✗ 没有 root：在 KernelSU 管理器里给「助手」开启超级用户"
                else -> "✗ 读取失败（点这里重试）"
            }
            findPreference<Preference>("rc_pause")?.isEnabled = false
            return
        }

        status.title = "recctl ${s.version}".trim()
        status.summary = statusText(s, c)

        findPreference<Preference>("rc_pause")?.apply {
            isEnabled = s.recording || s.paused
            title = if (s.paused) "继续" else "暂停"
            summary = when {
                s.paused && s.reason == "user" -> "手动暂停中"
                s.paused -> "因${RecordState.reasonText(s.reason)}暂停，条件恢复后自动继续；也可以点这里立即继续"
                s.recording -> "暂停期间不录音，文件保持打开"
                else -> "录音时可用"
            }
        }
        findPreference<Preference>("rc_files")?.summary =
            RecordState.userPath(s.outDir.ifEmpty { c?.get("OUT_DIR").orEmpty() }).ifEmpty { "录音目录" }

        if (c == null) return
        store.syncing = true
        try {
            findPreference<SwitchPreferenceCompat>("RECORD")?.isChecked = s.active
            for (k in listOf("VAD", "HANGOVER_MS", "PRE_ROLL_MS", "PRESET", "BITRATE_KBPS", "SPLIT_SILENCE_MIN",
                "MAX_FILE_MIN", "RETAIN_DAYS", "MAX_HOURS", "MAX_TEMP_C", "MIN_FREE_MB")) {
                findPreference<ListPreference>(k)?.value = c[k]
            }
            findPreference<ListPreference>("rc_sensitivity")?.value = sensitivity(c)
            for (k in listOf("NOMEDIA", "PAUSE_ON_MIC_BLOCK", "AUTOSTART")) {
                findPreference<SwitchPreferenceCompat>(k)?.isChecked = c[k] == "1"
            }
            c["MIN_BATTERY"]?.toIntOrNull()?.let { findPreference<SeekBarPreference>("MIN_BATTERY")?.value = it }
        } finally {
            store.syncing = false
        }

        findPreference<SwitchPreferenceCompat>("RECORD")?.summary = when {
            s.state == "starting" -> "正在开始…"
            s.recording && s.sub == "silenced" -> "录音中，但系统把麦克风输入静音了"
            s.recording -> "录音中 ${RecordState.clock(s.elapsedNow())}"
            s.paused -> "已暂停（${RecordState.reasonText(s.reason)}）"
            else -> "下拉面板的「录音」磁贴也能开关"
        }
        for (k in listOf("VAD", "HANGOVER_MS", "PRE_ROLL_MS", "PRESET", "BITRATE_KBPS", "SPLIT_SILENCE_MIN",
            "MAX_FILE_MIN", "RETAIN_DAYS", "MAX_HOURS", "MAX_TEMP_C", "MIN_FREE_MB")) {
            listSummary(k, c[k])
        }
        val continuous = c["VAD"] == "continuous"
        for (k in listOf("rc_sensitivity", "HANGOVER_MS", "PRE_ROLL_MS")) findPreference<Preference>(k)?.isEnabled = !continuous
        findPreference<ListPreference>("rc_sensitivity")?.let { p ->
            p.summary = p.entry ?: "自定义（开口 ${c["VAD_START"]} / 维持 ${c["VAD_END"]}）"
        }
        findPreference<ListPreference>("VAD")?.let { p ->
            if (continuous) p.summary = "${p.entry}：不做人声检测，所有声音都录"
        }
        findPreference<ListPreference>("MAX_TEMP_C")?.let { p ->
            if (c["MAX_TEMP_C"] != "0") p.summary = "${p.summary}，降 3 °C 后自动继续"
        }
        findPreference<SeekBarPreference>("MIN_BATTERY")?.summary =
            c["MIN_BATTERY"]?.toIntOrNull()?.let { if (it <= 0) "不检查" else "未插电且电量低于 $it% 时停止（充电时不停）" }
        findPreference<SwitchPreferenceCompat>("PAUSE_ON_MIC_BLOCK")?.summary =
            if (c["PAUSE_ON_MIC_BLOCK"] == "1") "「麦克风断流」开着时不开始录音；录音中打开断流则暂停，关闭后自动继续"
            else "关：断流开着时照样录（录到的是静音）"
    }

    private fun listSummary(key: String, value: String?) {
        val p = findPreference<ListPreference>(key) ?: return
        p.summary = p.entry ?: value?.let { "自定义：$it" } ?: ""
    }

    private fun statusText(s: RecordState.Snapshot, c: Map<String, String>?): String {
        val lines = mutableListOf<String>()
        val elapsed = RecordState.clock(s.elapsedNow())
        lines += when {
            !s.daemon -> "未在录音（守护进程未运行，开始录音时自动启动）"
            s.state == "starting" -> "正在开始…"
            s.recording -> buildString {
                append("录音中 · 已录 ").append(elapsed).append(" · 人声 ").append(RecordState.clock(s.speechS))
                when (s.sub) {
                    "silenced" -> append("\n⚠ 系统把麦克风输入静音了（通话、断流或别的应用独占）")
                    "reconnecting" -> append("\n⚠ 麦克风流断开，正在重连")
                    else -> if (s.speaking) append(" · 正在说话")
                }
            }
            s.paused -> "已暂停（${RecordState.reasonText(s.reason)}）· 已录 $elapsed · 人声 ${RecordState.clock(s.speechS)}"
            s.reason.isNotEmpty() && s.reason != "user" && s.reason != "quit" -> "未在录音（上次因${RecordState.reasonText(s.reason)}停止）"
            else -> "未在录音"
        }
        if (s.files > 0 || s.active) {
            lines += buildString {
                append(s.files).append(" 个文件 · ").append(RecordState.size(s.bytes)).append(" · ").append(s.segments).append(" 段人声")
                if (s.marks > 0) append(" · ").append(s.marks).append(" 个标记")
            }
        }
        if (s.file.isNotEmpty()) lines += (if (s.active) "当前文件：" else "最后文件：") + s.file.substringAfterLast('/')
        if (s.active && (s.vad.isNotEmpty() || s.preset.isNotEmpty())) lines += "检测 ${s.vad} · 输入 ${s.preset}"
        if (s.active && s.xruns > 0) lines += "⚠ 丢帧 ${s.xruns} 次（系统太忙或缓冲太小）"
        if (s.warn.isNotEmpty()) lines += "⚠ ${s.warn}"
        if (s.micBlocked) {
            lines += if (c?.get("PAUSE_ON_MIC_BLOCK") == "0") "⚠ 「麦克风断流」开着：录到的会是静音"
            else "⚠ 「麦克风断流」开着：不会开始录音，录音中会暂停"
        }
        if (s.autostart) lines += "开机自动录音：开"
        return lines.joinToString("\n")
    }

    // --- VAD sensitivity: two thresholds as one choice --------------------------------------------

    private val sens = mapOf(
        "high" to ("0.45" to "0.28"),
        "normal" to ("0.55" to "0.35"),
        "low" to ("0.70" to "0.50"),
    )

    private fun sensitivity(c: Map<String, String>): String? {
        val start = c["VAD_START"]?.toDoubleOrNull() ?: return null
        val end = c["VAD_END"]?.toDoubleOrNull() ?: return null
        return sens.entries.firstOrNull { (_, v) ->
            abs(v.first.toDouble() - start) < 0.005 && abs(v.second.toDouble() - end) < 0.005
        }?.key
    }

    /** The module refuses VAD_END > VAD_START at every step, so the order of the two writes matters. */
    private fun setSensitivity(c: Map<String, String>, choice: String) {
        val (start, end) = sens[choice] ?: return
        val lowering = start.toDouble() < (c["VAD_START"]?.toDoubleOrNull() ?: 0.55)
        write("灵敏度") {
            val first = if (lowering) RecCtl.set("VAD_END", end) else RecCtl.set("VAD_START", start)
            if (!first.ok) first else if (lowering) RecCtl.set("VAD_START", start) else RecCtl.set("VAD_END", end)
        }
    }

    // --- actions ----------------------------------------------------------------------------------

    private fun pauseOrResume() {
        val s = st ?: return
        if (s.paused) act("继续录音") { RecCtl.resume() } else if (s.recording) act("暂停录音") { RecCtl.pause() }
    }

    private fun markDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            hint = "备注（可以不写）"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(ctx).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("打标记")
            .setView(box)
            .setPositiveButton("记下") { _, _ ->
                val note = input.text?.toString().orEmpty()
                act("打标记", ok = "已记下标记") { RecCtl.mark(note) }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showFiles() {
        viewLifecycleOwner.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { RecCtl.list(30) }.trim().ifEmpty { "（空）" }
            textDialog("最近的录音", RecordState.userPath(text).replace("/data/media/0/", "/sdcard/"))
        }
    }

    private fun probe() {
        val s = st ?: return
        if (s.active) {
            toast("录音时不能自检，请先停止录音")
            return
        }
        longTask("正在自检麦克风（约 5 秒），请正常说几句话…") { RecCtl.probe(5).out.ifBlank { "（没有输出）" } }
    }

    /** Every key of the module, including the advanced ones the page doesn't show. */
    private fun allConfig() {
        viewLifecycleOwner.lifecycleScope.launch {
            val (c, help) = withContext(Dispatchers.IO) { RecCtl.config() to RecCtl.configHelp() }
            if (!isAdded) return@launch
            if (c == null) {
                toast("读取配置失败")
                return@launch
            }
            val docs = parseHelp(help)
            val keys = c.keys.toList()
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("全部配置")
                .setItems(keys.map { "$it = ${c[it]}" }.toTypedArray()) { _, i -> editKey(keys[i], c[keys[i]].orEmpty(), docs[keys[i]]) }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    /** `recctl config help`: "  KEY  [range] 默认 x（即时生效）\n      what it does" per key. */
    private fun parseHelp(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        var key: String? = null
        val head = StringBuilder()
        for (line in text.lineSequence()) {
            val m = Regex("^\\s{2}([A-Z][A-Z0-9_]*)\\s+(.*)$").find(line)
            if (m != null && !line.startsWith("      ")) {
                key = m.groupValues[1]
                head.setLength(0)
                head.append(m.groupValues[2].trim())
            } else if (key != null && line.isNotBlank()) {
                out[key] = line.trim() + "\n" + head
                key = null
            }
        }
        return out
    }

    private fun editKey(key: String, value: String, doc: String?) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(value)
            setSelection(text.length)
            isSingleLine = true
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(ctx).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(key)
            .setMessage(doc ?: "")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text?.toString()?.trim().orEmpty()
                if (v != value && v.isNotEmpty()) write(key) { RecCtl.set(key, v) }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showLog() {
        viewLifecycleOwner.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { RecCtl.log(150) }.trim().ifEmpty { "（空）" }
            textDialog("recctl 日志", text)
        }
    }

    private fun restart() {
        val s = st ?: return
        val run = { longTask("正在重启守护进程…") { RecCtl.restart().out.ifBlank { "完成" } } }
        if (!s.active) {
            run()
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("重启守护进程")
            .setMessage("正在录音：重启会结束这次录音（文件正常收尾），之后需要重新开始。继续？")
            .setPositiveButton("重启") { _, _ -> run() }
            .setNegativeButton("取消", null)
            .show()
    }

    /** Runs a long root task behind a non-cancellable progress dialog, then shows its output. */
    private fun longTask(progress: String, block: suspend () -> String) {
        if (busy) return
        busy = true
        val dlg: AlertDialog = MaterialAlertDialogBuilder(requireContext())
            .setMessage(progress)
            .setCancelable(false)
            .show()
        viewLifecycleOwner.lifecycleScope.launch {
            val out = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                "✗ ${e.message}"
            } finally {
                busy = false
                dlg.dismiss()
            }
            if (!isAdded) return@launch
            textDialog("结果", out)
            refresh(withConfig = true)
        }
    }

    private fun textDialog(title: String, text: String) {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("复制") { _, _ ->
                val cm = requireContext().getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText(title, text))
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun toast(text: String) {
        context?.let { Toast.makeText(it, text, Toast.LENGTH_SHORT).show() }
    }
}
