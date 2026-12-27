package io.github.capsopasme.assistant.system

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Marks
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.vis.AssistVoiceService
import io.github.capsopasme.assistant.vis.StubRecognitionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Makes this app the phone's digital assistant and routes the power-key long press to it.
 *
 * HyperOS (China) specifics, see README:
 * - the long press only reaches a third-party assistant with system setting
 *   long_press_power_key = launch_google_search ("数字助理"); the default value starts 小爱;
 * - on boot HyperOS re-initialises the assistant and falls back to 小爱 when the configured
 *   speech recognizer isn't a working one, so the recognizer is pointed at Xiaomi's own engine
 *   (com.xiaomi.mibrain.speech) when it's installed;
 * - everything is re-applied after boot / app updates ([BootReceiver]) and checked whenever the
 *   assistant service is bound;
 * - the system can clear voice_interaction_service on its own while leaving the role and the
 *   `assistant` setting in place (AOSP initForUser only auto-selects *system* assistants, and
 *   小爱 is uninstalled, so it falls back to ""). SystemUI then tries to start our service as an
 *   activity and the press does nothing. The service is unbound at that point, so it can't notice;
 *   [KeepAliveService] watches the setting and the settings screen checks it on open.
 */
object AssistantSetup {

    private const val MIBRAIN_RECOGNIZER = "com.xiaomi.mibrain.speech/com.xiaomi.mibrain.speech.asr.AsrService"
    const val POWER_KEY_ASSISTANT = "launch_google_search"
    private const val OP_SHOW_WHEN_LOCKED = 10020
    private const val OP_BACKGROUND_START_ACTIVITY = 10021

    data class Status(
        val roleHeld: Boolean,
        val interactionService: Boolean,
        val powerKey: String?,
        val recognizer: String?,
    ) {
        val powerKeyOk get() = powerKey == POWER_KEY_ASSISTANT
        val allOk get() = roleHeld && interactionService && powerKeyOk
    }

    fun vis(context: Context) = ComponentName(context, AssistVoiceService::class.java).flattenToShortString()
    private fun visFull(context: Context) = ComponentName(context, AssistVoiceService::class.java).flattenToString()

    fun status(context: Context): Status {
        val cr = context.contentResolver
        val role = runCatching {
            context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)
        }.getOrDefault(false)
        // the role alone says nothing about voice_interaction_service (it can be "" while the role
        // is held): prefer the value read through root, then a direct read, and only then the role
        val visSetting = lastVis
            ?: runCatching { Settings.Secure.getString(cr, "voice_interaction_service") }.getOrNull()
        val visOk = if (visSetting == null) role else ComponentName.unflattenFromString(visSetting)?.packageName == context.packageName
        // long_press_power_key is a hidden system setting: apps targeting Android 12+ may not read
        // it directly, so it comes from the last root check
        return Status(role, visOk, lastPowerKey, runCatching { Settings.Secure.getString(cr, "voice_recognition_service") }.getOrNull())
    }

    @Volatile private var lastPowerKey: String? = null
    /** voice_interaction_service as last read through root; "" = cleared, null = not read yet. */
    @Volatile private var lastVis: String? = null

    /** Reads the hidden settings through root (also refreshes [status]). */
    suspend fun refreshHidden(): Boolean {
        val r = RootShell.run(
            "echo \"P=\$(settings get system long_press_power_key)\"; echo \"V=\$(settings get secure voice_interaction_service)\"",
            4_000,
        )
        if (!r.ok) return false
        for (line in r.out.lines()) {
            val v = line.trim()
            when {
                v.startsWith("P=") -> lastPowerKey = v.removePrefix("P=").trim()
                // `settings get` prints "null" for a missing key: treat it like a cleared one
                v.startsWith("V=") -> lastVis = v.removePrefix("V=").trim().takeUnless { it == "null" }.orEmpty()
            }
        }
        return true
    }

    private fun recognizer(context: Context): String {
        val mibrain = runCatching {
            context.packageManager.getServiceInfo(ComponentName.unflattenFromString(MIBRAIN_RECOGNIZER)!!, 0).isEnabled
        }.getOrDefault(false)
        return if (mibrain) MIBRAIN_RECOGNIZER else ComponentName(context, StubRecognitionService::class.java).flattenToString()
    }

    /**
     * Applies everything through root. Returns a human-readable report, one line per step.
     * Safe to run repeatedly.
     */
    suspend fun apply(context: Context): Pair<Boolean, String> {
        if (!RootShell.available()) {
            return false to "没有 root 权限：请在 KernelSU 管理器里给「助手」开启超级用户，然后再试"
        }
        val pkg = context.packageName
        val vis = visFull(context)
        val steps = listOf(
            "设为默认数字助理" to "cmd role add-role-holder --user 0 android.app.role.ASSISTANT $pkg 0 || cmd role add-role-holder android.app.role.ASSISTANT $pkg",
            "语音交互服务" to "settings put secure voice_interaction_service $vis && settings put secure assistant $vis",
            "语音识别服务" to "settings put secure voice_recognition_service ${recognizer(context)}",
            "长按电源键唤起助理" to "settings put system long_press_power_key $POWER_KEY_ASSISTANT && settings put global power_button_long_press 0",
            // the assistant never looks at the screen: no screenshot / view-tree capture on every launch
            "关闭读屏与截屏" to "settings put secure assist_structure_enabled 0; settings put secure assist_screenshot_enabled 0; true",
            "授予麦克风权限" to "pm grant $pkg ${Manifest.permission.RECORD_AUDIO}",
            "授予修改系统设置" to "appops set $pkg WRITE_SETTINGS allow",
            // the assistant window can't show permission dialogs nicely: grant what calls need up front
            "授予通讯录和拨号权限" to "pm grant $pkg ${Manifest.permission.READ_CONTACTS} && pm grant $pkg ${Manifest.permission.CALL_PHONE}",
            // HyperOS blocks activity starts from the background per app ("后台弹出界面", MIUI
            // app-op 10021): needed to open other apps from the panel
            "允许后台弹出界面" to "appops set $pkg $OP_BACKGROUND_START_ACTIVITY allow",
            "允许锁屏显示" to "appops set $pkg $OP_SHOW_WHEN_LOCKED allow",
            // the AOSP exemption from background-start limits; harmless if HyperOS ignores it
            "允许显示在其他应用上层" to "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            // keep HyperOS' battery saver from freezing / restricting the assistant in the background
            "省电策略豁免" to "dumpsys deviceidle whitelist +$pkg >/dev/null; cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow; cmd appops set $pkg RUN_IN_BACKGROUND allow; am set-standby-bucket $pkg active; true",
            // HyperOS' "自启动" (10008) and boot broadcast (10007): let the boot receiver re-apply this
            "允许自启动" to "appops set $pkg 10008 allow 2>/dev/null; appops set $pkg 10007 allow 2>/dev/null; true",
        )
        val report = StringBuilder()
        var allOk = true
        for ((name, cmd) in steps) {
            val r = RootShell.run(cmd, 10_000)
            val ok = r.ok
            if (!ok) allOk = false
            report.append(if (ok) "✓ " else "✗ ").append(name)
            if (!ok && r.out.isNotBlank()) report.append("：").append(r.out.lines().last().take(80))
            report.append('\n')
        }
        refreshHidden()
        val s = status(context)
        if (!s.roleHeld || !s.interactionService) {
            allOk = false
            report.append("✗ 系统没有接受本应用为数字助理，请在系统设置「默认应用 → 数字助理应用」里手动选择「助手」\n")
        }
        return allOk to report.toString().trim()
    }

    private val ensureLock = Mutex()
    private val recentRepairs = ArrayDeque<Long>()

    /**
     * Re-applies silently when the system has reset part of the setup (after boot, an update, or
     * voice_interaction_service cleared). Returns true if a repair was made.
     */
    suspend fun ensure(context: Context, reason: String = ""): Boolean {
        ensureLock.withLock { return ensureLocked(context, reason) }
    }

    private suspend fun ensureLocked(context: Context, reason: String): Boolean {
        if (!refreshHidden()) return false // no root: nothing we could fix anyway
        val s = status(context)
        if (s.allOk && backgroundStartAllowed(context) != false) return false
        // never get into a tug-of-war with the system: at most 5 repairs in 10 minutes
        val now = System.currentTimeMillis()
        while (recentRepairs.isNotEmpty() && now - recentRepairs.first() > 600_000) recentRepairs.removeFirst()
        if (recentRepairs.size >= 5) {
            Log.w(TAG, "setup keeps getting reset, not repairing again for now")
            return false
        }
        recentRepairs.addLast(now)
        val what = buildList {
            if (!s.roleHeld) add("角色")
            if (!s.interactionService) add("语音交互服务=${lastVis?.ifEmpty { "空" } ?: "?"}")
            if (!s.powerKeyOk) add("电源键=${s.powerKey}")
        }.ifEmpty { listOf("后台弹出界面") }.joinToString("，")
        Log.i(TAG, "repairing ($reason): $what")
        Marks.write(context, Marks.REPAIR)
        Marks.writeText(context, Marks.REPAIR, listOf(reason, what).filter { it.isNotEmpty() }.joinToString("："))
        apply(context)
        return true
    }

    @Volatile private var lastRebind = 0L

    /**
     * Waits for the system to connect [AssistVoiceService] (it does so by itself after a start or an
     * update). [since]: only a connection made after that moment counts.
     */
    suspend fun awaitBound(timeoutMs: Long, since: Long = 0L): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (AssistVoiceService.instance == null || AssistVoiceService.readyAt < since) {
            if (SystemClock.elapsedRealtime() >= end) return false
            delay(50)
        }
        return true
    }

    /**
     * Makes the system connect the assistant service again. All settings can be right and the
     * service still not connected (after an app update or a cold start): the power key and the
     * gestures then do nothing, and [ensure] sees nothing to repair. A force stop clears the setting
     * as well. Taking the setting away for a moment and writing it back covers both and takes about
     * a second; whatever else is off is repaired afterwards. At most once a minute.
     * @param force also when this process believes it is connected
     * @return connected now
     */
    suspend fun rebind(context: Context, reason: String, force: Boolean = false): Boolean {
        val connected = ensureLock.withLock {
            if (AssistVoiceService.instance != null && !force) return true
            val now = SystemClock.elapsedRealtime()
            if (lastRebind != 0L && now - lastRebind < 60_000) return@withLock !force && awaitBound(1_000)
            // the user looks after the setting himself and has chosen another assistant: leave it
            if (!Prefs.get(context).keepAssistant && !(refreshHidden() && status(context).interactionService)) return@withLock false
            lastRebind = now
            Log.i(TAG, "assistant service not connected ($reason): connecting again")
            val vis = visFull(context)
            // the pause: the system reads the setting on a handler, two quick writes would look like
            // none. The write back comes in any case: the setting must never be left empty
            val r = RootShell.run(
                "settings put secure voice_interaction_service '' ; sleep 0.4; " +
                    "settings put secure voice_interaction_service $vis && settings put secure assistant $vis", 6_000,
            )
            val ok = r.ok && awaitBound(3_000, since = now)
            Marks.write(context, Marks.REPAIR)
            Marks.writeText(context, Marks.REPAIR, "$reason：重连助手服务，${if (ok) "已连上" else "没有连上"}")
            ok
        }
        // the role, the power key…: a force stop takes more than the connection
        if (Prefs.get(context).keepAssistant) AppScope.launch(Dispatchers.IO) { runCatching { ensure(context, reason) } }
        return connected
    }

    private const val TAG = "AssistantSetup"

    /** HyperOS "后台弹出界面" for this app: true / false, null if it can't be read (no root). */
    suspend fun backgroundStartAllowed(context: Context): Boolean? {
        val r = RootShell.run("appops get ${context.packageName} $OP_BACKGROUND_START_ACTIVITY", 4_000)
        if (r.code == -1) return null
        return Regex(":\\s*allow").containsMatchIn(r.out.lowercase())
    }

    /** System page for picking the digital assistant (the manual route without root). */
    fun assistantSettingsIntent(): Intent =
        Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun manageDefaultAppsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** HyperOS' autostart page for this app; falls back to the app's info page. */
    fun autostartIntents(context: Context): List<Intent> = listOf(
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}")),
    ).map { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
}
