package io.github.capsopasme.assistant.weather

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.system.KeepAliveService
import io.github.capsopasme.assistant.system.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import kotlin.math.roundToInt

/** Weather: the QWeather account, the place, the refresh interval and the notifications. */
class WeatherSettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.weather_title)
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settingsRoot)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settingsContainer, WeatherSettingsFragment()).commit()
        }
    }
}

class WeatherSettingsFragment : PreferenceFragmentCompat() {
    private lateinit var prefs: WeatherPrefs
    private val app: Context get() = requireContext().applicationContext
    private var testing: Job? = null

    private val pickKey = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) importFile(uri) }
    /** the switch waiting for the notification permission (survives a rotation behind the dialog) */
    private var pendingSwitch: String? = null
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val key = pendingSwitch ?: return@registerForActivityResult
        pendingSwitch = null
        if (granted && WeatherNotifier.allowed(app)) switchOn(key) else notificationsRefused()
    }
    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) followOn() else message("跟随当前位置", "没有位置权限，继续使用选定的地点。可以在系统设置里允许「大致位置」后再打开。")
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        prefs = WeatherPrefs(requireContext())
        pendingSwitch = savedInstanceState?.getString("pending")
        setPreferencesFromResource(R.xml.weather_preferences, rootKey)

        click("weather_open") { startActivity(Intent(requireContext(), WeatherActivity::class.java)) }
        click("weather_place_pick") { searchDialog() }
        click("weather_key_import") { keyDialog() }
        click("weather_test") { test() }
        click("weather_daily_time") { pickTime() }
        click("weather_channels") { openNotificationSettings() }
        click("weather_keepalive") {
            KeepAliveService.hideNotification(app)
            viewLifecycleOwner.lifecycleScope.launch {
                delay(6_000)
                if (!KeepAliveService.notificationHidden(app)) openKeepAliveChannel()
                refresh()
            }
        }

        field(WeatherPrefs.HOST, "在控制台「设置」里，形如 abc1234xyz.re.qweatherapi.com") { raw ->
            val host = QWeatherAccount.cleanHost(raw)
            when {
                host == null -> { toast("这不像一个域名"); null }
                QWeatherAccount.legacyHost(host) -> { toast("这是旧的公共地址，已在停用；请填控制台「设置」里的 API Host"); null }
                else -> host
            }
        }
        field(WeatherPrefs.DEVELOPER, "在控制台「设置」里，Q 开头的 10 位字母和数字。和风天气要求写进令牌（iss），缺了会认证失败") { it.uppercase() }
        field(WeatherPrefs.PROJECT, "在控制台「项目管理」里，点开项目可以看到") { it }
        field(WeatherPrefs.CREDENTIAL, "在控制台「项目管理」→ 项目 → 凭据里（选 JSON Web Token 类型的凭据）") { it }

        findPreference<ListPreference>(WeatherPrefs.INTERVAL)?.apply {
            summaryProvider = Preference.SummaryProvider<ListPreference> { p ->
                when (val v = p.value?.toLongOrNull() ?: 60L) {
                    0L -> "只在查看或提问时更新。降水提醒和灾害预警需要自动刷新，不会工作"
                    else -> "${p.entry}。电量低时自动暂停，充电或回升后恢复" + if (v > 120) "。间隔超过 2 小时，短时降水可能来不及提醒" else ""
                }
            }
            changed { WeatherScheduler.reset(app); refresh() }
        }
        findPreference<SwitchPreferenceCompat>(WeatherPrefs.FOLLOW)?.setOnPreferenceChangeListener { _, on ->
            if (on == true) {
                if (WeatherPlaces.hasLocation(app)) followOn() else askLocation.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                false // switched on by followOn
            } else {
                afterwards { placeChanged() }
                true
            }
        }
        for (key in listOf(WeatherPrefs.DAILY, WeatherPrefs.RAIN, WeatherPrefs.ALERTS)) {
            findPreference<SwitchPreferenceCompat>(key)?.setOnPreferenceChangeListener { _, on ->
                if (on != true) {
                    WeatherNotifier.clear(app, daily = key == WeatherPrefs.DAILY, rain = key == WeatherPrefs.RAIN, alerts = key == WeatherPrefs.ALERTS)
                    afterwards { WeatherScheduler.sync(app); refresh() }
                    true
                } else {
                    if (WeatherNotifier.allowed(app)) switchOn(key)
                    else if (Build.VERSION.SDK_INT >= 33) { pendingSwitch = key; askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    else notificationsRefused()
                    false // switched on by switchOn
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pending", pendingSwitch)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // --- helpers ----------------------------------------------------------------------------------

    private fun click(key: String, action: () -> Unit) {
        findPreference<Preference>(key)?.setOnPreferenceClickListener { action(); true }
    }

    /** once the new value is stored */
    private fun afterwards(action: () -> Unit) { view?.post { if (isAdded) action() } }

    private fun Preference.changed(action: () -> Unit) = setOnPreferenceChangeListener { _, _ -> afterwards(action); true }

    /** An id: one line, no autocorrect; [clean] returns what to store, or null to refuse it (and says why). */
    private fun field(key: String, help: String, clean: (String) -> String?) {
        findPreference<EditTextPreference>(key)?.apply {
            dialogMessage = help
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                it.setSingleLine()
                it.setSelection(it.length())
            }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> p.text.takeUnless { it.isNullOrBlank() } ?: "未填写" }
            setOnPreferenceChangeListener { p, v ->
                // ids are copied from a web page: stray spaces and line breaks come along
                val raw = (v as? String).orEmpty().filterNot { it.isWhitespace() }
                val value = if (raw.isEmpty()) "" else clean(raw)
                if (value != null) {
                    (p as EditTextPreference).text = value
                    afterwards { WeatherScheduler.reset(app); refresh() }
                }
                false
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(app, s, Toast.LENGTH_LONG).show()

    private fun message(title: String, text: String) {
        if (isAdded) MaterialAlertDialogBuilder(requireContext()).setTitle(title).setMessage(text).setPositiveButton("好", null).show()
    }

    private fun refresh() {
        val ctx = context ?: return
        val place = prefs.place
        findPreference<Preference>("weather_place_pick")?.summary = when {
            prefs.follow -> "当前：${WeatherPlaces.known(ctx)?.label() ?: "还没有定位到"}" + (place?.let { "\n定位不到时用：${it.label()}" } ?: "")
            place != null -> place.label()
            else -> "点这里搜索城市或区县"
        }
        val hasKey = !prefs.sp.getString(WeatherPrefs.KEY, null).isNullOrEmpty()
        findPreference<Preference>("weather_key_import")?.summary =
            if (hasKey) "已导入，加密保存在本机" else "未导入（Ed25519，PEM 格式）"
        findPreference<Preference>("weather_daily_time")?.summary = "%02d:%02d".format(prefs.dailyAt.hour, prefs.dailyAt.minute) +
            if (prefs.dailyAt.hour >= 17) "，播报明天的天气" else "，播报当天的天气"
        findPreference<Preference>("weather_channels")?.summary =
            if (WeatherNotifier.allowed(ctx)) "已允许。每种通知的铃声、横幅可以在系统设置里分别调整" else "没有通知权限"
        findPreference<Preference>("weather_keepalive")?.isVisible = WeatherNotifier.allowed(ctx) && !KeepAliveService.notificationHidden(ctx)
        viewLifecycleOwner.lifecycleScope.launch {
            val store = WeatherStore.get(ctx)
            val (nowText, status) = withContext(Dispatchers.IO) {
                val s = WeatherPlaces.known(ctx)?.let { WeatherRepo.snapshot(ctx, it) }
                val t = System.currentTimeMillis()
                val n = s?.now?.let { "${s.place.name} ${WeatherText.now(it)}（${WeatherText.ago(s.nowAt, t)}）" }
                val st = when {
                    !prefs.configured -> "还没有填完账户信息"
                    WeatherPlaces.known(ctx) == null && !prefs.follow -> "还没有选择地点"
                    store.halted -> "已停止：${store.lastError}\n改正后点「测试连接」恢复"
                    prefs.intervalMs == 0L -> "自动刷新已关闭"
                    WeatherScheduler.batteryLow(ctx) -> "电量低，已暂停"
                    store.lastError != null -> "上次失败：${store.lastError}" + if (store.pausedUntil > t) "\n${WeatherText.clock(store.pausedUntil)} 之后再试" else ""
                    store.lastTick > 0 -> "正常，上次自动刷新：${WeatherText.ago(store.lastTick, t)}"
                    else -> "等待第一次自动刷新"
                }
                n to st
            }
            findPreference<Preference>("weather_open")?.summary = nowText ?: "实时、24 小时、7 天、降水和预警"
            findPreference<Preference>("weather_status")?.summary = status
        }
    }

    // --- account ----------------------------------------------------------------------------------

    private fun keyDialog() {
        MaterialAlertDialogBuilder(requireContext()).setTitle("导入私钥")
            .setMessage(
                "选择用 openssl genpkey -algorithm ED25519 生成的私钥文件（ed25519-private.pem），或粘贴它的内容。\n\n" +
                    "只保存在本机，由系统密钥库加密，不备份、不上传；导入后原文件可以删掉。"
            )
            .setPositiveButton("选择文件") { _, _ ->
                // .pem has no reliable type: let every file be picked
                runCatching { pickKey.launch(arrayOf("*/*")) }.onFailure { toast("没有可用的文件管理器，请用粘贴") }
            }
            .setNegativeButton("粘贴") { _, _ -> pasteDialog() }
            .apply {
                if (!prefs.sp.getString(WeatherPrefs.KEY, null).isNullOrEmpty()) setNeutralButton("删除") { _, _ ->
                    prefs.setKey(null)
                    WeatherScheduler.reset(app)
                    refresh()
                }
            }
            .show()
    }

    private fun pasteDialog() {
        val input = EditText(requireContext()).apply {
            hint = "-----BEGIN PRIVATE KEY-----"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // the keyboard must not learn it
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            minLines = 3
            maxLines = 6
        }
        MaterialAlertDialogBuilder(requireContext()).setTitle("粘贴私钥").setView(padded(input))
            .setPositiveButton("导入") { _, _ -> importKey(input.text.toString()) }
            .setNegativeButton("取消", null).show()
    }

    private fun padded(v: EditText) = FrameLayout(requireContext()).apply {
        val p = (20 * resources.displayMetrics.density).toInt()
        setPadding(p, p / 4, p, 0)
        addView(v)
    }

    private fun importFile(uri: Uri) {
        val ctx = app
        viewLifecycleOwner.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)!!.use { s ->
                        // a key is a few hundred bytes: whatever is bigger is not one
                        val buf = ByteArray(MAX_KEY_FILE + 1)
                        var n = 0
                        while (n < buf.size) { val r = s.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                        if (n > MAX_KEY_FILE) null else String(buf, 0, n, Charsets.UTF_8)
                    }
                }
            }
            when {
                text.isFailure -> message("导入私钥", "读不了这个文件")
                text.getOrNull() == null -> message("导入私钥", "文件太大，不是私钥文件")
                else -> importKey(text.getOrThrow()!!)
            }
        }
    }

    private fun importKey(text: String) {
        val key = try {
            SigningKey.parse(text)
        } catch (e: KeyFormatException) {
            message("导入失败", e.message.orEmpty())
            return
        }
        prefs.setKey(key)
        if (prefs.account().key == null) {
            message("导入失败", "系统密钥库不可用，私钥没有保存")
            prefs.setKey(null)
            return
        }
        WeatherScheduler.reset(app)
        refresh()
        val pem = key.publicPem()
        MaterialAlertDialogBuilder(requireContext()).setTitle("私钥已导入")
            .setMessage("它对应的公钥是：\n\n$pem\n\n应当和控制台凭据里上传的公钥一致，不一致就会认证失败。")
            .setPositiveButton("好", null)
            .setNeutralButton("复制公钥") { _, _ ->
                app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("公钥", pem))
            }
            .show()
    }

    private fun test() {
        if (testing?.isActive == true) return
        val pref = findPreference<Preference>("weather_test") ?: return
        val ctx = app
        val missing = prefs.account().problems()
        if (missing.isNotEmpty()) { pref.summary = "✗ 还没有填写：${missing.joinToString("、")}"; return }
        pref.summary = "正在测试…"
        testing = viewLifecycleOwner.lifecycleScope.launch {
            val text = try {
                if (WeatherPlaces.known(ctx) == null && !prefs.follow) {
                    // the account can be checked before a place is chosen
                    WeatherRepo.search(ctx, "北京", 1)
                    "✓ 认证成功。接下来选择地点"
                } else {
                    val place = WeatherRepo.refresh(ctx, listOf(Product.NOW, Product.DAILY)) { if (it == Product.NOW) 0L else it.maxAgeMs }
                    val s = withContext(Dispatchers.IO) { WeatherRepo.snapshot(ctx, place) }
                    "✓ ${place.name}：" + (s.now?.let { WeatherText.now(it) } ?: "认证成功")
                }.also { WeatherScheduler.reset(ctx); WeatherNotifier.clear(ctx) }
            } catch (e: WeatherException) {
                "✗ ${e.message}"
            }
            pref.summary = text
            refresh()
        }
    }

    // --- place ------------------------------------------------------------------------------------

    private fun searchDialog() {
        val missing = prefs.account().problems()
        if (missing.isNotEmpty()) { message("地点", "先填好账户信息才能搜索地点，还缺少：${missing.joinToString("、")}"); return }
        val input = EditText(requireContext()).apply { hint = "城市或区县，例如 余杭"; inputType = InputType.TYPE_CLASS_TEXT; setSingleLine() }
        MaterialAlertDialogBuilder(requireContext()).setTitle("搜索地点").setView(padded(input))
            .setPositiveButton("搜索") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { search(it) } }
            .setNegativeButton("取消", null).show()
        input.requestFocus()
    }

    private fun search(name: String) {
        val ctx = app
        viewLifecycleOwner.lifecycleScope.launch {
            val found = try {
                WeatherRepo.search(ctx, name)
            } catch (e: WeatherException) {
                message("搜索失败", e.message.orEmpty())
                return@launch
            }
            if (!isAdded) return@launch
            if (found.isEmpty()) { message("搜索地点", "没有找到「$name」，换个写法试试（只写城市或区县名）"); return@launch }
            MaterialAlertDialogBuilder(requireContext()).setTitle("选择地点")
                .setItems(found.map { it.label() }.toTypedArray()) { _, i ->
                    val p = found[i]
                    prefs.place = p.copy(at = Coord((p.at.lat * 100).roundToInt() / 100.0, (p.at.lon * 100).roundToInt() / 100.0))
                    placeChanged()
                }
                .setNegativeButton("取消", null).show()
        }
    }

    private fun placeChanged() {
        if (!prefs.follow) WeatherNotifier.clear(app, daily = true, rain = true, alerts = true)
        WeatherScheduler.reset(app)
        WeatherScheduler.kick(app)
        refresh()
    }

    private fun followOn() {
        findPreference<SwitchPreferenceCompat>(WeatherPrefs.FOLLOW)?.isChecked = true
        placeChanged()
        if (WeatherPlaces.hasBackgroundLocation(app)) return
        MaterialAlertDialogBuilder(requireContext()).setTitle("后台也跟随？")
            .setMessage("自动刷新在后台进行，需要「始终允许」位置权限才能跟着换地点。不允许的话，打开天气页面时才更新地点。")
            .setPositiveButton("始终允许") { _, _ -> grantBackgroundLocation() }
            .setNegativeButton("只在打开时", null).show()
    }

    /** The user just agreed to it: with root in one step, otherwise on the system's page. */
    private fun grantBackgroundLocation() {
        val ctx = app
        viewLifecycleOwner.lifecycleScope.launch {
            if (RootShell.available()) RootShell.run("pm grant ${ctx.packageName} ${Manifest.permission.ACCESS_BACKGROUND_LOCATION}", 8_000)
            if (WeatherPlaces.hasBackgroundLocation(ctx)) toast("已允许") else {
                toast("请在「权限 → 位置信息」里选「始终允许」")
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }
            }
        }
    }

    // --- notifications ----------------------------------------------------------------------------

    private fun switchOn(key: String) {
        findPreference<SwitchPreferenceCompat>(key)?.isChecked = true
        WeatherScheduler.reset(app)
        // don't wait for the first period to find out about a warning in force
        WeatherScheduler.kick(app)
        refresh()
        KeepAliveService.hideNotification(app)
        if (key != WeatherPrefs.DAILY && prefs.intervalMs == 0L) message("需要自动刷新", "刷新间隔现在是「只在查看时更新」，请选一个间隔，否则收不到这类通知。")
    }

    private fun notificationsRefused() {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext()).setTitle("没有通知权限").setMessage("允许「助手」发送通知后，再打开这个开关。")
            .setPositiveButton("去设置") { _, _ -> openNotificationSettings() }
            .setNegativeButton("取消", null).show()
    }

    private fun openNotificationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)) }
    }

    private fun openKeepAliveChannel() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, KeepAliveService.CHANNEL)
            )
        }.onFailure { openNotificationSettings() }
    }

    private fun pickTime() {
        val at = prefs.dailyAt
        MaterialTimePicker.Builder().setTimeFormat(TimeFormat.CLOCK_24H).setHour(at.hour).setMinute(at.minute).setTitleText("每日预报时间").build().apply {
            addOnPositiveButtonClickListener {
                prefs.sp.edit().putString(WeatherPrefs.DAILY_AT, LocalTime.of(hour, minute).toString()).apply()
                WeatherScheduler.sync(requireContext().applicationContext)
                this@WeatherSettingsFragment.refresh()
            }
        }.show(childFragmentManager, "time")
    }

    private companion object {
        const val MAX_KEY_FILE = 16 * 1024
    }
}
