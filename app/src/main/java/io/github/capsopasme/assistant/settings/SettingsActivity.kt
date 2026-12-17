package io.github.capsopasme.assistant.settings

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.capsopasme.assistant.BuildConfig
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.charge.ChargeSettingsActivity
import io.github.capsopasme.assistant.charge.ChgCtl
import io.github.capsopasme.assistant.llm.LlmClient
import io.github.capsopasme.assistant.llm.LlmException
import io.github.capsopasme.assistant.llm.Provider
import io.github.capsopasme.assistant.panel.PanelActivity
import io.github.capsopasme.assistant.system.AssistantSetup
import io.github.capsopasme.assistant.system.Diagnostics
import io.github.capsopasme.assistant.system.KeepAliveService
import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.util.Marks
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.util.SecretDataStore
import io.github.capsopasme.assistant.voice.VoiceInput
import io.github.capsopasme.assistant.idea.IdeaStore
import io.github.capsopasme.assistant.idea.IdeaText
import io.github.capsopasme.assistant.memory.Memory
import io.github.capsopasme.assistant.memory.MemoryStore
import io.github.capsopasme.assistant.chat.ChatHistoryActivity
import io.github.capsopasme.assistant.chat.ChatHistoryStore
import io.github.capsopasme.assistant.privacy.PrivacyGuard
import io.github.capsopasme.assistant.privacy.PrivacyLog
import io.github.capsopasme.assistant.privacy.Shield
import io.github.capsopasme.assistant.record.RecCtl
import io.github.capsopasme.assistant.record.RecordSettingsActivity
import io.github.capsopasme.assistant.caption.CaptionController
import io.github.capsopasme.assistant.caption.CaptionSettingsActivity
import io.github.capsopasme.assistant.translate.MtModels
import io.github.capsopasme.assistant.translate.TranslateEngine
import io.github.capsopasme.assistant.translate.TranslateSettingsActivity
import io.github.capsopasme.assistant.record.RecordState
import io.github.capsopasme.assistant.system.GestureSetup
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).title = getString(R.string.app_name)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settingsContainer, SettingsFragment()).commit()
        }
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

    private lateinit var prefs: Prefs
    private var refreshJob: Job? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        prefs = Prefs.get(requireContext())
        setPreferencesFromResource(R.xml.preferences, rootKey)

        for (p in Provider.entries) setupProvider(p)

        click("setup_apply") { applySetup() }
        click("status_assistant") { openFirst(AssistantSetup.assistantSettingsIntent(), AssistantSetup.manageDefaultAppsIntent()) }
        click("status_power") { applySetup() }
        click("status_root") { refreshStatus() }
        click("status_bgstart") { applySetup() }
        click("status_last") { refreshStatus() }
        click("status_voice") { applySetup() }
        click("autostart") { openFirst(*AssistantSetup.autostartIntents(requireContext()).toTypedArray()) }
        click("open_panel") { startActivity(Intent(requireContext(), PanelActivity::class.java)) }
        click("charge") { startActivity(Intent(requireContext(), ChargeSettingsActivity::class.java)) }
        click("record") { startActivity(Intent(requireContext(), RecordSettingsActivity::class.java)) }
        click("translate") { startActivity(Intent(requireContext(), TranslateSettingsActivity::class.java)) }
        click("caption") { startActivity(Intent(requireContext(), CaptionSettingsActivity::class.java)) }
        click("test_model") { testModel() }
        click("diagnostics") { showDiagnostics() }
        click("ocr_selftest") { runOcrSelfTest() }
        click("ocr_bench") { runOcrBench() }
        click("shot_report_share") { shareShotReport() }
        click("memory") { showMemory() }
        click("ideas") { showIdeas() }
        click("chat_history_manage") { startActivity(Intent(requireContext(), ChatHistoryActivity::class.java)) }
        findPreference<Preference>(Prefs.KEY_CHAT_KEEP)?.setOnPreferenceChangeListener { _, value ->
            // fewer kept: the oldest go now, not with the next conversation
            val keep = (value as? String)?.toIntOrNull()
            val ctx = requireContext().applicationContext
            if (keep != null) AppScope.launch(Dispatchers.IO) { runCatching { ChatHistoryStore.get(ctx).prune(keep) } }
            true
        }
        click("privacy_status") { refreshPrivacy() }
        click("privacy_log") { showPrivacyLog() }
        findPreference<Preference>(Prefs.KEY_GESTURE_SHOT)?.setOnPreferenceChangeListener { _, _ ->
            // applied once the new value is stored
            view?.post {
                val ctx = context?.applicationContext ?: return@post
                AppScope.launch(Dispatchers.IO) { runCatching { GestureSetup.sync(ctx) } }
            }
            true
        }
        findPreference<EditTextPreference>(Prefs.KEY_SHOT_KEYWORDS)?.apply {
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; it.minLines = 3 }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> {
                val n = prefs.shotKeywords.size
                if (n == 0) "例如你的名字、小区、公司：截屏里出现就打码" else "已设置 $n 个"
            }
        }
        findPreference<Preference>(Prefs.KEY_VOICE_RESIDENT)?.setOnPreferenceChangeListener { _, value ->
            // takes effect where the binding is held: the keep-alive service
            VoiceInput.setResident(requireContext(), value == true && prefs.keepAlive)
            true
        }
        findPreference<Preference>(Prefs.KEY_KEEP_ALIVE)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { KeepAliveService.sync(requireContext()) }
            true
        }

        findPreference<Preference>("version")?.summary = BuildConfig.VERSION_NAME
        findPreference<EditTextPreference>(Prefs.KEY_ALIASES)?.apply {
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; it.minLines = 4 }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                val n = p.text.orEmpty().lines().count { it.contains('=') || it.contains('＝') }
                if (n == 0) "例如「书架=Anx Reader」，让助手认识你自己的叫法" else "已设置 $n 个"
            }
        }
        findPreference<ListPreference>(Prefs.KEY_PROVIDER)?.setOnPreferenceChangeListener { _, _ ->
            view?.post { highlightProvider() }
            true
        }
        highlightProvider()
    }

    override fun onResume() {
        super.onResume()
        findPreference<Preference>("ocr_selftest")?.summary =
            io.github.capsopasme.assistant.ocr.OcrSelfTest.describe(Prefs.get(requireContext()).ocrSelfTest, null)
        refreshOcrBenchSummary()
        KeepAliveService.sync(requireContext())
        refreshStatus()
        refreshPrivacy()
        refreshTranslate()
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            updateMemorySummary(withContext(Dispatchers.IO) { runCatching { MemoryStore.get(ctx).count() }.getOrDefault(0) })
            updateIdeasSummary(withContext(Dispatchers.IO) { runCatching { IdeaStore.get(ctx).count() }.getOrDefault(0) })
            val chats = withContext(Dispatchers.IO) { runCatching { ChatHistoryStore.get(ctx).count() }.getOrDefault(0) }
            findPreference<Preference>("chat_history_manage")?.summary = if (chats == 0) "还没有记录" else "$chats 段对话 · 搜索、复制、删除"
        }
    }

    /** what the assistant was asked to remember: tap one to delete it */
    private fun showMemory() {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val store = MemoryStore.get(ctx)
            val list = withContext(Dispatchers.IO) { store.all() }
            updateMemorySummary(list.size)
            if (list.isEmpty()) {
                MaterialAlertDialogBuilder(ctx).setTitle("记住的事")
                    .setMessage("还没有。对助手说「记住……」，例如「记住我的车位在 B2-117」，之后问「车停哪了」就能答上来（不联网也行）。\n\n密码、卡号、证件号不会保存。")
                    .setPositiveButton("好", null).show()
                return@launch
            }
            val items = list.map { "${it.content}\n${it.whenText()}" }.toTypedArray()
            MaterialAlertDialogBuilder(ctx).setTitle("记住的事（点一条删除）")
                .setItems(items) { _, which ->
                    val m = list[which]
                    MaterialAlertDialogBuilder(ctx).setMessage("删除「${m.content}」？")
                        .setPositiveButton("删除") { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch {
                                withContext(Dispatchers.IO) { store.delete(m.id) }
                                showMemory()
                            }
                        }
                        .setNegativeButton("取消", null).show()
                }
                .setNeutralButton("全部清空") { _, _ ->
                    MaterialAlertDialogBuilder(ctx).setMessage("清空全部 ${list.size} 条记忆？无法恢复。")
                        .setPositiveButton("清空") { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch {
                                withContext(Dispatchers.IO) { store.clear() }
                                updateMemorySummary(0)
                            }
                        }
                        .setNegativeButton("取消", null).show()
                }
                .setPositiveButton("关闭", null).show()
        }
    }

    /** the three shields as the tiles show them */
    private fun refreshPrivacy() {
        val ctx = context ?: return
        findPreference<Preference>("privacy_status")?.summary = Shield.entries.joinToString("\n") { s ->
            val v = PrivacyGuard.tileView(ctx, s)
            "${s.tileLabel}：${if (v.active) "● " else ""}${v.subtitle}"
        } + "\n（在控制中心编辑里添加这三个磁贴；长按磁贴回到这里）"
    }

    private fun showPrivacyLog() {
        val ctx = requireContext()
        val text = PrivacyLog.read(ctx)
        MaterialAlertDialogBuilder(ctx).setTitle("断流日志").setMessage(text)
            .setPositiveButton("复制") { _, _ ->
                ctx.getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("断流日志", text))
            }
            .setNegativeButton("关闭", null).show()
    }

    /** the spoken ideas: tap one to copy or delete it */
    private fun showIdeas() {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val store = IdeaStore.get(ctx)
            val list = withContext(Dispatchers.IO) { store.all() }
            updateIdeasSummary(list.size)
            if (list.isEmpty()) {
                MaterialAlertDialogBuilder(ctx).setTitle("记下的灵感")
                    .setMessage("还没有。双击屏幕底部的手势提示线，直接说出来就行（需要状态栏手势模块 v2.4.0）。")
                    .setPositiveButton("好", null).show()
                return@launch
            }
            val items = list.map { "${it.text}\n${Memory(it.id, "", "", it.created).whenText()}" }.toTypedArray()
            MaterialAlertDialogBuilder(ctx).setTitle("记下的灵感（${list.size}）")
                .setItems(items) { _, which ->
                    val idea = list[which]
                    MaterialAlertDialogBuilder(ctx).setTitle(Memory(idea.id, "", "", idea.created).whenText())
                        .setMessage(idea.text)
                        .setPositiveButton("复制") { _, _ -> copyIdeas(idea.text) }
                        .setNegativeButton("删除") { _, _ ->
                            MaterialAlertDialogBuilder(ctx).setMessage("删除这条灵感？无法恢复。")
                                .setPositiveButton("删除") { _, _ ->
                                    viewLifecycleOwner.lifecycleScope.launch {
                                        withContext(Dispatchers.IO) { store.delete(idea.id) }
                                        showIdeas()
                                    }
                                }
                                .setNegativeButton("取消") { _, _ -> showIdeas() }.show()
                        }
                        .setNeutralButton("返回") { _, _ -> showIdeas() }.show()
                }
                .setPositiveButton("复制全部") { _, _ -> copyIdeas(IdeaText.export(list)) }
                .setNeutralButton("全部清空") { _, _ ->
                    MaterialAlertDialogBuilder(ctx).setMessage("清空全部 ${list.size} 条灵感？无法恢复。")
                        .setPositiveButton("清空") { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch {
                                withContext(Dispatchers.IO) { store.clear() }
                                updateIdeasSummary(0)
                            }
                        }
                        .setNegativeButton("取消", null).show()
                }
                .setNegativeButton("关闭", null).show()
        }
    }

    private fun copyIdeas(text: String) {
        requireContext().getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText("灵感", text))
    }

    private fun updateIdeasSummary(n: Int) {
        findPreference<Preference>("ideas")?.summary = if (n == 0) "还没有记录" else "$n 条 · 查看、复制、删除"
    }

    private fun updateMemorySummary(n: Int) {
        findPreference<Preference>("memory")?.summary =
            if (n == 0) "说「记住我的车位在 B2-117」，之后问「车停哪了」。点这里查看、删除" else "已记住 $n 件事，点这里查看、删除"
    }

    private fun click(key: String, action: () -> Unit) {
        findPreference<Preference>(key)?.setOnPreferenceClickListener { action(); true }
    }

    private fun openFirst(vararg intents: Intent) {
        for (i in intents) {
            if (runCatching { startActivity(i) }.isSuccess) return
        }
    }

    private fun highlightProvider() {
        val current = prefs.provider
        for (p in Provider.entries) {
            findPreference<Preference>("cat_${p.id}")?.title = if (p == current) "${p.label}（使用中）" else p.label
        }
    }

    private fun setupProvider(p: Provider) {
        findPreference<EditTextPreference>(p.keyPref)?.apply {
            preferenceDataStore = SecretDataStore(prefs.sp)
            dialogMessage = "在 ${p.keyHelpUrl} 创建。保存在本机，经系统密钥库加密。"
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                it.setSingleLine()
            }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> {
                val key = prefs.apiKey(p)
                if (key.isEmpty()) "未填写" else "已填写（…${key.takeLast(4)}）"
            }
        }
        findPreference<EditTextPreference>(p.modelPref)?.apply {
            setOnBindEditTextListener { it.setSingleLine(); if (it.text.isEmpty()) it.hint = p.defaultModel }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
                pref.text?.trim().takeUnless { it.isNullOrEmpty() } ?: "默认：${p.defaultModel}"
            }
        }
        findPreference<EditTextPreference>(p.urlPref)?.apply {
            setOnBindEditTextListener {
                it.setSingleLine()
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                if (it.text.isEmpty()) it.hint = p.defaultBaseUrl
            }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
                pref.text?.trim().takeUnless { it.isNullOrEmpty() } ?: "默认：${p.defaultBaseUrl}"
            }
        }
        click("pick_${p.id}") { pickModel(p) }
    }

    private fun client(p: Provider) = LlmClient(p, prefs.apiKey(p), prefs.model(p), prefs.baseUrl(p))

    private fun pickModel(p: Provider) {
        val pref = findPreference<Preference>("pick_${p.id}")
        pref?.summary = "正在获取…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val models = client(p).listModels()
                pref?.summary = null
                if (models.isEmpty()) {
                    message("${p.label}", "服务器没有返回模型列表，请手动填写模型名。")
                    return@launch
                }
                val current = prefs.model(p)
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("选择 ${p.label} 模型")
                    .setSingleChoiceItems(models.toTypedArray<CharSequence>(), models.indexOf(current)) { d, which ->
                        findPreference<EditTextPreference>(p.modelPref)?.text = models[which]
                        d.dismiss()
                        if (p == prefs.provider) refreshStatus()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } catch (e: LlmException) {
                pref?.summary = null
                message(p.label, e.message ?: "获取失败")
            }
        }
    }

    private fun testModel() {
        val p = prefs.provider
        val pref = findPreference<Preference>("test_model")
        pref?.summary = "正在测试 ${p.label} · ${prefs.model(p)} …"
        viewLifecycleOwner.lifecycleScope.launch {
            val start = SystemClock.elapsedRealtime()
            val text = try {
                val reply = client(p).chat(
                    JSONArray().put(JSONObject().put("role", "user").put("content", "用一句话介绍你自己（不超过20个字）")),
                    null,
                )
                "✓ ${SystemClock.elapsedRealtime() - start} ms：${reply.text ?: "（空回复）"}"
            } catch (e: LlmException) {
                "✗ ${e.message}"
            }
            pref?.summary = text
        }
    }

    private fun refreshStatus() {
        val ctx = context ?: return
        refreshJob?.cancel()
        val s0 = AssistantSetup.status(ctx)
        findPreference<Preference>("status_assistant")?.summary =
            if (s0.roleHeld) "✓ 已是默认数字助理" else "✗ 还不是（点一键配置，或点这里手动选择「助手」）"
        findPreference<Preference>("status_voice")?.summary = when (VoiceInput.availability(ctx)) {
            VoiceInput.Availability.OK ->
                if (VoiceInput.hasMicPermission(ctx)) "✓ 使用「离线语音输入」的识别，不弹键盘" else "✗ 缺少麦克风权限（点一键配置授予）"
            VoiceInput.Availability.TOO_OLD -> "✗ 「离线语音输入」版本太旧，请更新到最新版"
            VoiceInput.Availability.NOT_INSTALLED -> "✗ 没有安装「离线语音输入」（Audio Input），只能打字"
        }
        findPreference<Preference>("status_last")?.summary = lastPressSummary(ctx)
        findPreference<Preference>("status_root")?.summary = "检查中…"
        findPreference<Preference>("status_power")?.summary = "检查中…"
        findPreference<Preference>("status_bgstart")?.summary = "检查中…"
        refreshJob = viewLifecycleOwner.lifecycleScope.launch {
            val root = RootShell.available()
            findPreference<Preference>("status_root")?.summary =
                if (root) "✓ 已授权" else "✗ 未授权：在 KernelSU 管理器里给「助手」开启超级用户（KernelSU 不会弹窗询问）"
            if (root) refreshCharge()
            if (root) refreshRecord()
            // opening the app is a moment to put back what the system may have reset
            // (voice_interaction_service cleared while the role stays: the press then does nothing)
            if (root && Prefs.get(ctx).keepAssistant && AssistantSetup.ensure(ctx.applicationContext, "打开助手")) {
                findPreference<Preference>("status_last")?.summary = lastPressSummary(ctx)
            }
            val power = if (root && AssistantSetup.refreshHidden()) {
                val s = AssistantSetup.status(ctx)
                findPreference<Preference>("status_assistant")?.summary = when {
                    !s.roleHeld -> "✗ 还不是（点一键配置，或点这里手动选择「助手」）"
                    !s.interactionService -> "✗ 是默认助理，但系统没有绑定语音交互服务（点一键配置）"
                    else -> "✓ 已是默认数字助理"
                }
                if (s.powerKeyOk) "✓ 长按电源键唤起助手" else "✗ 当前是「${s.powerKey ?: "未知"}」（点这里一键配置）"
            } else "需要 root 才能检查和设置"
            findPreference<Preference>("status_power")?.summary = power
            findPreference<Preference>("status_bgstart")?.summary = when (AssistantSetup.backgroundStartAllowed(ctx)) {
                true -> "✓ 已允许"
                false -> "✗ 未允许：长按电源键只在助手界面里有效（点这里一键配置）"
                null -> "需要 root 才能检查；也可在 应用管理 → 助手 → 其他权限 里手动允许"
            }
        }
    }

    private suspend fun refreshCharge() {
        val s = ChgCtl.status()
        findPreference<Preference>("charge")?.summary = when {
            s == null -> "没有安装 ChgCtl 模块"
            !s.running -> "ChgCtl 守护进程未运行"
            else -> buildString {
                append(ChgCtl.modeText(s.mode))
                if (s.bypass && !s.plugged) append("（旁路待命）")
                append(" · 上限 ").append(if (s.limit >= 100) "不限" else "${s.limit}%")
                if (s.auto != "off") append(" · 自动旁路").append(if (s.auto == "screen") "（亮屏）" else "（插电）")
                if (!s.supported) append("\n⚠ 模块需要升级到 v1.3.0")
            }
        }
    }

    private fun refreshTranslate() {
        val ctx = requireContext()
        findPreference<Preference>("translate")?.summary = when {
            TranslateEngine.disabled(ctx) -> "翻译进程多次崩溃，已暂停（点进去重新启用）"
            MtModels.usable(ctx) != null -> "模型已就绪 · ${MtModels.selected(ctx).label}"
            else -> "还没有模型：点进去下载或导入（约 1.3–1.9 GB）"
        }
        findPreference<Preference>("caption")?.summary =
            if (CaptionController.on) "字幕：" + CaptionController.describe(ctx)
            else "给手机正在播放的声音实时加中英字幕（需要 root、离线语音输入）"
    }

    private suspend fun refreshRecord() {
        val s = RecCtl.status()
        findPreference<Preference>("record")?.summary = when {
            s == null -> when (RecordState.problem) {
                "录音模块已停用" -> "recctl 模块已停用"
                "未安装录音模块" -> "没有安装 recctl 模块"
                else -> "读取 recctl 状态失败"
            }
            s.recording -> "录音中 ${RecordState.clock(s.elapsedNow())} · 人声 ${RecordState.clock(s.speechS)}" +
                if (s.sub == "silenced") "（输入被静音）" else ""
            s.paused -> "已暂停（${RecordState.reasonText(s.reason)}）"
            s.state == "starting" -> "正在开始…"
            s.reason.isNotEmpty() && s.reason != "user" && s.reason != "quit" -> "未在录音（上次因${RecordState.reasonText(s.reason)}停止）"
            else -> "未在录音" + if (s.autostart) " · 开机自动录音" else ""
        }
    }

    /** What happened on the last power-key press, from the marks the two processes leave. */
    private fun lastPressSummary(ctx: android.content.Context): String {
        val show = Marks.read(ctx, Marks.SHOW)
        if (show == 0L) return "还没有收到过（长按电源键后回来看这里）"
        val ago = (System.currentTimeMillis() - show) / 1000
        val agoText = when {
            ago < 60 -> "$ago 秒前"
            ago < 3600 -> "${ago / 60} 分钟前"
            ago < 86400 -> "${ago / 3600} 小时前"
            else -> "${ago / 86400} 天前"
        }
        val panel = Marks.read(ctx, Marks.PANEL)
        val last = when {
            panel >= show -> "$agoText：正常打开了面板"
            else -> "$agoText：收到了，但面板没有显示出来"
        }
        val repair = Marks.read(ctx, Marks.REPAIR)
        if (repair == 0L) return last
        val at = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(repair))
        return "$last\n上次自动修复：$at（${Marks.readText(ctx, Marks.REPAIR)}）"
    }

    private fun applySetup() {
        val pref = findPreference<Preference>("setup_apply")
        pref?.summary = "正在配置…"
        viewLifecycleOwner.lifecycleScope.launch {
            val (ok, report) = AssistantSetup.apply(requireContext().applicationContext)
            pref?.summary = if (ok) "✓ 已配置，长按电源键试试" else "部分步骤失败，详见结果"
            message(if (ok) "配置完成" else "配置结果", report + if (ok) "\n\n长按电源键即可唤起助手。若没反应，重启一次手机后再试。" else "")
            refreshStatus()
        }
    }

    private fun showDiagnostics() {
        val pref = findPreference<Preference>("diagnostics")
        pref?.summary = "正在收集…"
        viewLifecycleOwner.lifecycleScope.launch {
            val text = Diagnostics.collect(requireContext().applicationContext)
            pref?.summary = "长按电源键没反应后，回到这里点一下，把结果复制给开发者"
            if (!isAdded) return@launch
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("诊断信息")
                .setMessage(text)
                .setPositiveButton("复制") { _, _ ->
                    val cm = requireContext().getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("助手诊断", text))
                }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun runOcrSelfTest() {
        val pref = findPreference<Preference>("ocr_selftest") ?: return
        val ctx = requireContext().applicationContext
        pref.summary = "正在自检（约几秒）…"
        viewLifecycleOwner.lifecycleScope.launch {
            val r = runCatching { io.github.capsopasme.assistant.ocr.OcrEngine.selfTest(ctx) }
            io.github.capsopasme.assistant.ocr.OcrEngine.scheduleRelease(ctx)
            pref.summary = io.github.capsopasme.assistant.ocr.OcrSelfTest.describe(r.getOrNull()?.toString(), r.exceptionOrNull())
        }
    }

    private fun refreshOcrBenchSummary() {
        val cfg = io.github.capsopasme.assistant.ocr.OcrEngine.currentCfg(requireContext())
        findPreference<Preference>("ocr_bench")?.summary = "现在：${cfg.describe()}。点一下在渲染的整屏文字上比较几种线程和核心的速度（约半分钟），可一键采用最快的"
    }

    private fun runOcrBench() {
        val pref = findPreference<Preference>("ocr_bench") ?: return
        if (!pref.isEnabled) return
        val ctx = requireContext().applicationContext
        pref.isEnabled = false
        pref.summary = "正在测速（约半分钟，期间别做别的）…"
        viewLifecycleOwner.lifecycleScope.launch {
            val r = runCatching { io.github.capsopasme.assistant.ocr.OcrEngine.benchmark(ctx) }
            io.github.capsopasme.assistant.ocr.OcrEngine.scheduleRelease(ctx)
            pref.isEnabled = true
            val ui = context ?: return@launch
            refreshOcrBenchSummary()
            val j = r.getOrElse { message("文字识别测速", "测速失败：${it.message ?: it.javaClass.simpleName}"); return@launch }
            val p = Prefs.get(ctx)
            p.ocrBench = j.toString()
            val current = io.github.capsopasme.assistant.ocr.OcrEngine.currentCfg(ctx)
            val best = io.github.capsopasme.assistant.ocr.OcrBench.best(j, current.fp16)
            val text = io.github.capsopasme.assistant.ocr.OcrBench.report(j, current)
            val d = MaterialAlertDialogBuilder(ui).setTitle("文字识别测速").setMessage(text)
                .setNeutralButton("复制") { _, _ ->
                    val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("文字识别测速", text))
                }
                .setNegativeButton("关闭", null)
            if (best != null && best != current) {
                d.setPositiveButton("采用最快") { _, _ ->
                    p.ocrDetThreads = best.detThreads
                    p.ocrDetBig = best.detBig
                    p.ocrRecThreads = best.recThreads
                    p.ocrRecBig = best.recBig
                    refreshOcrBenchSummary()
                }
            }
            d.show()
        }
    }

    private fun shareShotReport() {
        val ctx = requireContext()
        val f = io.github.capsopasme.assistant.shot.MaskedShot.reportFile(ctx)
        if (!f.isFile) { message("打码自检报告", "还没有报告：打开开关后三指上滑截一张图"); return }
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, f.readText())
        }
        startActivity(android.content.Intent.createChooser(send, "分享打码报告"))
    }

    private fun message(title: String, text: String) {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext()).setTitle(title).setMessage(text).setPositiveButton("好", null).show()
    }
}
