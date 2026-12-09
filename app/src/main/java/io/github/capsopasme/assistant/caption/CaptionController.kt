package io.github.capsopasme.assistant.caption

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.capsopasme.assistant.action.ActionResult
import io.github.capsopasme.assistant.privacy.PrivacyGuard
import io.github.capsopasme.assistant.privacy.Shield
import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.translate.TextFilter
import io.github.capsopasme.assistant.translate.TranslateEngine
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.voice.VoiceInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Live bilingual captions: what the phone plays (or the microphone hears) → Audio Input's
 * recognizer (SenseVoice, through [VoiceInput]'s low-priority caption channel) → each finished
 * sentence translated on the phone ([TranslateEngine], caption priority) → [CaptionOverlay].
 *
 * What is shown follows the "显示内容" setting, also when it changes while running:
 *  - both: the original small above, the target-language text large below. The large line keeps
 *    the latest translation until the next one arrives, so a new sentence (or what is being said
 *    now, shown small) never wipes a translation before it could be read, and a translation that
 *    comes late is still shown unless a newer one is already up.
 *  - translation only: one large line with the translations (or sentences already in the target
 *    language); no partial results are even requested from the recognizer.
 *  - original only, or while translation is paused: one large line with what is said.
 *
 * Power: nothing is translated that needn't be (noise, music, sentences already in the target
 * language, partial results); exact silence isn't even sent across; with the screen off
 * everything stops (capture, recognizer session, translator hold) and comes back with it. The
 * translation (the heavy part, on the CPU) pauses while the battery is hot or low; the
 * originals keep coming. Dictation always wins: the panel's or the keyboard's dictation pauses
 * the captions, which resume by themselves afterwards.
 *
 * Main thread only.
 */
object CaptionController {
    private const val TAG = "Captions"

    enum class Phase { OFF, STARTING, RUNNING, PAUSED }

    /** [rev] only makes a new value when the description changed but phase and message did not */
    data class Status(val phase: Phase, val message: String = "", val rev: Int = 0)

    private val _status = MutableStateFlow(Status(Phase.OFF))
    val status: StateFlow<Status> = _status

    /** why the last run ended by itself, for the settings page */
    @Volatile var lastError: String = ""
        private set

    val on get() = _status.value.phase != Phase.OFF

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var capture: CaptureSource? = null
    private var holdingTranslator = false
    private var lastTranslateAt = 0L  // elapsed realtime of the last sentence sent to translation

    // why we are not capturing right now
    private var screenOff = false
    private var dictation = false

    // why we are not translating right now
    private var hot = false
    private var lowBattery = false
    private var translatorBroken = ""

    private var retries = 0
    private var runningSince = 0L
    private var lastTranslating: Boolean? = null  // for noticing a change of [translating]
    private var sessionPartial = true  // the recognizer session sends partial results

    // what is on screen (see render)
    private var seq = 0               // the newest finished sentence
    private var lineOriginal = ""     // its text
    private var translationId = 0     // the sentence whose translation is shown (or a newer one)
    private var translationText = ""  // that translation ("" = none)
    private var partial = ""          // what is being said now
    private val history = ArrayDeque<String>()
    private val jobs = HashMap<Int, Job>()

    // --- on / off ----------------------------------------------------------------------------

    suspend fun toggle(context: Context): ActionResult =
        if (on) withContext(Dispatchers.Main) { stop(context, ""); ActionResult(true, "已关闭双语字幕") } else start(context)

    /** turns the captions on; checks what they need first */
    suspend fun start(context: Context): ActionResult {
        val ctx = context.applicationContext
        if (on) return ActionResult(true, "双语字幕已经开着")
        when (VoiceInput.availability(ctx)) {
            VoiceInput.Availability.NOT_INSTALLED -> return ActionResult(false, "双语字幕要用「离线语音输入」识别：先安装 capsopasme/audio_input")
            VoiceInput.Availability.TOO_OLD -> return ActionResult(false, "「离线语音输入」版本太旧，更新后才能用双语字幕")
            VoiceInput.Availability.OK -> {}
        }
        if (!Settings.canDrawOverlays(ctx)) {
            val opened = runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            return ActionResult(false, "字幕要显示在其他应用上层：请允许「显示在其他应用的上层」" + if (opened) "，已打开设置页" else "", leftApp = opened)
        }
        val prefs = Prefs.get(ctx)
        if (prefs.captionSource == Prefs.CAPTION_MIC && PrivacyGuard.wanted(ctx, Shield.MIC)) {
            return ActionResult(false, "麦克风断流中，不能给现场说话做字幕")
        }
        if (!RootShell.available()) return ActionResult(false, "双语字幕需要 root 来抓取声音：在 KernelSU 管理器里给「助手」开启超级用户")
        return withContext(Dispatchers.Main) {
            if (on) return@withContext ActionResult(true, "双语字幕已经开着")
            if (!begin(ctx)) return@withContext ActionResult(false, lastError)
            val note = when {
                prefs.captionShow == Prefs.CAPTION_ORIGINAL -> "（只显示原文）"
                !TranslateEngine.available(ctx) -> "（还没有翻译模型，先只显示原文：在「本地翻译」里下载）"
                else -> ""
            }
            ActionResult(true, "已打开双语字幕$note")
        }
    }

    /** false if the caption bar can't be shown: nothing is started then */
    private fun begin(ctx: Context): Boolean {
        val shown = CaptionOverlay.show(ctx) {
            stop(ctx, "")
            Toast.makeText(ctx, "已关闭双语字幕", Toast.LENGTH_SHORT).show()
        }
        if (!shown) {
            // capture, recognition and translation without a bar would only burn power
            lastError = "无法显示字幕悬浮条：请允许助手「显示在其他应用的上层」和后台弹出界面"
            _status.value = Status(Phase.OFF, lastError)
            return false
        }
        app = ctx
        lastError = ""
        retries = 0
        hot = false
        lowBattery = false
        translatorBroken = ""
        dictation = false
        lastTranslating = null
        clearScreen()
        _status.value = Status(Phase.STARTING, "正在启动…")
        Prefs.get(ctx).sp.registerOnSharedPreferenceChangeListener(prefsListener)
        runCatching {
            ContextCompat.registerReceiver(ctx, screenEvents, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        screenOff = ctx.getSystemService(PowerManager::class.java)?.isInteractive == false || locked(ctx)
        checkBattery()
        resume()
        return true
    }

    /** turns everything off; [error] (if any) is kept for the settings page */
    fun stop(context: Context, error: String) {
        if (!on) return
        val ctx = app ?: context.applicationContext
        Log.i(TAG, "stop${if (error.isNotEmpty()) ": $error" else ""}")
        lastError = error
        main.removeCallbacksAndMessages(null)
        stopCapture()
        VoiceInput.stopCaption()
        cancelTranslations()
        releaseTranslator(ctx)
        runCatching { ctx.unregisterReceiver(screenEvents) }
        Prefs.get(ctx).sp.unregisterOnSharedPreferenceChangeListener(prefsListener)
        CaptionOverlay.hide()
        clearScreen()
        app = null
        _status.value = Status(Phase.OFF, error)
    }

    /** the microphone shield was switched on: captions of the microphone can't go on */
    fun onMicBlocked(context: Context) {
        main.post {
            val ctx = app ?: return@post
            if (on && Prefs.get(ctx).captionSource == Prefs.CAPTION_MIC) {
                stop(context, "麦克风已断流，字幕已关闭")
                Toast.makeText(ctx, "麦克风已断流，双语字幕已关闭", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // --- running -----------------------------------------------------------------------------

    private val translating: Boolean
        get() {
            val ctx = app ?: return false
            return Prefs.get(ctx).captionShow != Prefs.CAPTION_ORIGINAL && TranslateEngine.available(ctx) &&
                !hot && !lowBattery && translatorBroken.isEmpty()
        }

    /** (re)starts the recognizer session if nothing keeps it paused; capture follows when it is ready */
    private fun resume() {
        val ctx = app ?: return
        main.removeCallbacks(retryRun)
        if (screenOff) {
            pauseAll(ctx, "息屏或锁屏中")
            return
        }
        if (dictation) return
        if (translating) {
            holdTranslator(ctx)
            lastTranslateAt = SystemClockCompat.elapsed()
            scheduleIdleRelease()
        }
        _status.value = Status(Phase.STARTING, "正在启动…")
        sessionPartial = wantPartial(ctx)
        VoiceInput.startCaption(ctx, listener, MAX_SEGMENT_MS, sessionPartial)
        main.removeCallbacks(batteryCheck)
        main.postDelayed(batteryCheck, BATTERY_CHECK_MS)
    }

    private fun pauseAll(ctx: Context, why: String) {
        stopCapture()
        VoiceInput.stopCaption()
        cancelTranslations()
        releaseTranslator(ctx)
        main.removeCallbacks(batteryCheck)
        clearScreen()
        _status.value = Status(Phase.PAUSED, why)
    }

    private val listener = object : VoiceInput.CaptionListener {
        override fun onListening() {
            if (!on) return
            startCapture()
        }

        override fun onPartial(text: String) {
            val ctx = app ?: return
            if (!wantPartial(ctx)) return
            val t = TextFilter.clean(text)
            if (t == partial) return
            partial = t
            render()
        }

        override fun onFinal(text: String, lang: String, event: String) {
            val ctx = app ?: return
            partial = ""
            if (SystemClockCompat.elapsed() - runningSince > STABLE_MS) retries = 0
            // the model came back (downloaded again, translation re-enabled): translate again
            if (translatorBroken.isNotEmpty() && TranslateEngine.available(ctx)) {
                translatorBroken = ""
                syncTranslating(ctx)
            }
            val target = Prefs.get(ctx).captionTarget
            val t = TextFilter.clean(text)
            when (TextFilter.caption(t, lang, event, target)) {
                TextFilter.Caption.SKIP -> render()
                // already in the target language: it is its own translation
                TextFilter.Caption.ORIGINAL_ONLY -> line(t, inTarget = true, translate = false)
                TextFilter.Caption.TRANSLATE -> line(t, inTarget = false, translate = translating, lang = lang)
            }
        }

        override fun onPaused() {
            val ctx = app ?: return
            dictation = true
            stopCapture()
            cancelTranslations()
            clearScreen()
            _status.value = Status(Phase.PAUSED, "正在听写，字幕暂停")
            Log.i(TAG, "paused for dictation")
            main.removeCallbacks(batteryCheck)
            // the translator stays loaded: dictation is short
            if (!translating) releaseTranslator(ctx)
        }

        override fun onResumable() {
            dictation = false
            Log.i(TAG, "dictation over, resuming")
            resume()
        }

        override fun onError(message: String) {
            if (!on) return
            // a pause for dictation is over too (the recognizer went away): retrying must not wait for it
            dictation = false
            stopCapture()
            retryOrStop("识别出错：$message")
        }
    }

    private fun startCapture() {
        val ctx = app ?: return
        if (capture != null) {
            _status.value = Status(Phase.RUNNING)
            return
        }
        val source = if (Prefs.get(ctx).captionSource == Prefs.CAPTION_MIC) "mic" else "playback"
        val c = CaptureSource(ctx, source,
            onStarted = {
                runningSince = SystemClockCompat.elapsed()
                _status.value = Status(Phase.RUNNING)
            },
            onAudio = { pcm -> VoiceInput.sendCaptionAudio(pcm) },
            onFailed = { message, afterStart -> onCaptureFailed(source, message, afterStart) },
        )
        capture = c
        c.start()
    }

    private fun stopCapture() {
        capture?.stop()
        capture = null
    }

    private fun onCaptureFailed(source: String, message: String, afterStart: Boolean) {
        capture = null
        val ctx = app ?: return
        if (afterStart) {
            retryOrStop("抓取声音中断：$message")
            return
        }
        // it never worked: retrying won't help
        val hint = if (source == "playback") "。可在双语字幕设置里先「检测系统声音抓取」，或改用麦克风" else ""
        stop(ctx, "抓取声音失败：$message$hint")
        Toast.makeText(ctx, "双语字幕已关闭：$message", Toast.LENGTH_LONG).show()
    }

    private fun retryOrStop(message: String) {
        val ctx = app ?: return
        Log.w(TAG, message)
        if (retries >= RETRY_DELAYS_MS.size) {
            stop(ctx, message)
            Toast.makeText(ctx, "双语字幕已关闭：$message", Toast.LENGTH_LONG).show()
            return
        }
        val delayMs = RETRY_DELAYS_MS[retries++]
        VoiceInput.stopCaption()
        _status.value = Status(Phase.STARTING, "$message，${delayMs / 1000} 秒后重试")
        main.removeCallbacks(retryRun)
        main.postDelayed(retryRun, delayMs)
    }

    private val retryRun = Runnable { if (on) resume() }

    // --- lines -------------------------------------------------------------------------------

    /** partial results are shown unless only translations are, or the setting says not to */
    private fun wantPartial(ctx: Context): Boolean {
        val prefs = Prefs.get(ctx)
        return prefs.captionPartial && prefs.captionShow != Prefs.CAPTION_TRANSLATION
    }

    /** a finished sentence: shown now, its translation filled in when it comes */
    private fun line(original: String, inTarget: Boolean, translate: Boolean, lang: String = "") {
        val ctx = app ?: return
        val id = ++seq
        lineOriginal = original
        if (inTarget) {
            translationId = id
            translationText = original
        }
        render()
        val background = if (Prefs.get(ctx).captionContext) TextFilter.background(history.toList()) else ""
        history.addLast(original)
        while (history.size > HISTORY) history.removeFirst()
        if (!translate) return
        // let go after a while without anything to translate (see idleRelease); hold again now
        lastTranslateAt = SystemClockCompat.elapsed()
        holdTranslator(ctx)
        scheduleIdleRelease()
        val source = lang.takeIf { it in SOURCES }.orEmpty()
        val target = Prefs.get(ctx).captionTarget
        jobs[id] = AppScope.launch {
            val r = try {
                TranslateEngine.translate(ctx, original, target, source, background, TranslateEngine.Priority.CAPTION)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranslateEngine.NoModel) {
                markBroken(ctx, e.message.orEmpty())
                null
            } catch (e: TranslateEngine.Disabled) {
                markBroken(ctx, e.message.orEmpty())
                null
            } catch (e: Exception) {
                Log.w(TAG, "translate failed: ${e.message}")
                null
            } finally {
                jobs.remove(id)
            }
            if (on) translated(id, original, r)
        }
    }

    private fun translated(id: Int, original: String, r: TranslateEngine.Result?) {
        val ctx = app ?: return
        if (id <= translationId) return  // a newer sentence's translation is up already
        when {
            r != null && r.ok && r.text.isNotBlank() -> {
                translationId = id
                translationText = r.text.trim()
            }
            // replaced by a newer sentence, or dictation took over: something else comes
            r != null && (r.status == "dropped" || r.status == "cancelled") -> return
            // the newest sentence, and no translation will come (timed out, failed): the large line
            // must not keep an older sentence's translation under it; translation only shows the
            // original instead of nothing
            id == seq -> {
                translationId = id
                translationText = if (Prefs.get(ctx).captionShow == Prefs.CAPTION_TRANSLATION) original else ""
            }
            else -> return
        }
        render()
    }

    /** what the setting and the state say to show; see the class comment */
    private fun render() {
        val ctx = app ?: return
        val mode = Prefs.get(ctx).captionShow
        when {
            mode == Prefs.CAPTION_ORIGINAL || !translating -> show("", partial.ifEmpty { lineOriginal })
            mode == Prefs.CAPTION_TRANSLATION -> show("", translationText)
            else -> {
                val o = partial.ifEmpty { lineOriginal }
                show(if (o == translationText) "" else o, translationText)
            }
        }
    }

    private fun show(original: String, translation: String) {
        CaptionOverlay.render(original, translation)
        main.removeCallbacks(clearRun)
        if (original.isNotEmpty() || translation.isNotEmpty()) main.postDelayed(clearRun, CLEAR_AFTER_MS)
    }

    /** nothing new for a while: the bar goes (what is being said now stays) */
    private val clearRun = Runnable {
        lineOriginal = ""
        translationText = ""
        render()
    }

    private fun clearScreen() {
        seq++
        translationId = seq  // translations still on their way are for what was cleared
        lineOriginal = ""
        translationText = ""
        partial = ""
        history.clear()
        main.removeCallbacks(clearRun)
        CaptionOverlay.render("", "")
    }

    private fun cancelTranslations() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        TranslateEngine.cancelCaptions()
    }

    // --- translator / guards -----------------------------------------------------------------

    private fun holdTranslator(ctx: Context) {
        if (holdingTranslator) return
        holdingTranslator = true
        TranslateEngine.hold(ctx)
    }

    private fun releaseTranslator(ctx: Context) {
        if (!holdingTranslator) return
        holdingTranslator = false
        main.removeCallbacks(idleRelease)
        TranslateEngine.release(ctx)
    }

    /**
     * Nothing to translate for [IDLE_RELEASE_MS] (a Chinese video, a long pause): the model is let
     * go like after the keyboard's last request, so the translator process and its buffers don't
     * stay pinned for as long as the captions are on. The next sentence to translate loads it
     * again (a few hundred ms while its pages are still cached).
     */
    private val idleRelease: Runnable = Runnable {
        val ctx = app ?: return@Runnable
        if (!holdingTranslator) return@Runnable
        val idle = SystemClockCompat.elapsed() - lastTranslateAt
        if (jobs.isEmpty() && idle >= IDLE_RELEASE_MS) {
            Log.i(TAG, "nothing to translate for ${idle / 1000} s: translator let go")
            releaseTranslator(ctx)
        } else {
            main.postDelayed(idleRelease, (IDLE_RELEASE_MS - idle).coerceAtLeast(10_000L))
        }
    }

    private fun scheduleIdleRelease() {
        main.removeCallbacks(idleRelease)
        main.postDelayed(idleRelease, IDLE_RELEASE_MS)
    }

    /** no model, or translation switched off after crashes: originals only until it is back */
    private fun markBroken(ctx: Context, why: String) {
        if (!on || translatorBroken.isNotEmpty()) return
        translatorBroken = why.ifEmpty { "翻译不可用" }
        syncTranslating(ctx)
    }

    /**
     * Brings everything in line with [translating] after it may have changed (battery, setting,
     * model): the model held or let go (a "只显示原文" left running must not keep 1.9 GB mapped), the
     * screen redrawn the new way, the settings page and the tile told.
     */
    private fun syncTranslating(ctx: Context, why: String? = null) {
        val now = translating
        if (now == lastTranslating) return
        val before = lastTranslating
        lastTranslating = now
        if (now) {
            if (!screenOff && !dictation && _status.value.phase != Phase.PAUSED) {
                holdTranslator(ctx)
                lastTranslateAt = SystemClockCompat.elapsed()
                scheduleIdleRelease()
            }
        } else {
            cancelTranslations()
            releaseTranslator(ctx)
        }
        // what is up was shown the other way
        translationId = seq
        translationText = ""
        render()
        touch()
        if (before == true && why != null) Toast.makeText(ctx, why, Toast.LENGTH_SHORT).show()
    }

    /** the description changed (the tile and the settings page draw it from the status) */
    private fun touch() {
        _status.value = _status.value.let { it.copy(rev = it.rev + 1) }
    }

    /** settings changed while running: applied at once */
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        main.post { onSettingChanged(key) }
    }

    private fun onSettingChanged(key: String?) {
        val ctx = app ?: return
        if (!on) return
        when (key) {
            Prefs.KEY_CAPTION_SHOW, Prefs.KEY_CAPTION_PARTIAL -> {
                syncTranslating(ctx)
                val active = !screenOff && !dictation && _status.value.phase != Phase.PAUSED
                if (active && wantPartial(ctx) != sessionPartial) {
                    // partial results on or off: a new recognizer session (capture goes on)
                    partial = ""
                    VoiceInput.stopCaption()
                    resume()
                }
                render()
                touch()
            }
            Prefs.KEY_CAPTION_HEAT_GUARD, Prefs.KEY_CAPTION_BATTERY_GUARD -> checkBattery()
            Prefs.KEY_CAPTION_TARGET -> {
                cancelTranslations()
                translationId = seq
                translationText = ""
                render()
            }
            Prefs.KEY_MT_MODEL, Prefs.KEY_MT_CRASHES -> {
                if (translatorBroken.isNotEmpty() && TranslateEngine.available(ctx)) translatorBroken = ""
                syncTranslating(ctx)
            }
        }
    }

    private val batteryCheck = Runnable {
        checkBattery()
        if (on && !screenOff && !dictation) scheduleBatteryCheck()
    }

    private fun scheduleBatteryCheck() {
        main.removeCallbacks(batteryCheck)
        main.postDelayed(batteryCheck, BATTERY_CHECK_MS)
    }

    /** battery temperature and level, from the sticky broadcast (no receiver kept registered) */
    private fun checkBattery() {
        val ctx = app ?: return
        val prefs = Prefs.get(ctx)
        val i = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull() ?: return
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level < 0) 100 else level * 100 / scale
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        hot = prefs.captionHeatGuard && (if (hot) temp > HOT_RESUME_C else temp >= HOT_PAUSE_C)
        lowBattery = prefs.captionBatteryGuard && !plugged && (if (lowBattery) pct < LOW_RESUME_PCT else pct <= LOW_PAUSE_PCT)
        if (translatorBroken.isNotEmpty() && TranslateEngine.available(ctx)) translatorBroken = ""
        val why = when {
            hot -> "手机发热（${temp}°C），暂停翻译，只显示原文"
            lowBattery -> "电量低（$pct%），暂停翻译，只显示原文"
            else -> null
        }
        if (why != null && lastTranslating == true) Log.i(TAG, "translation paused: temp=$temp pct=$pct")
        syncTranslating(ctx, why)
    }

    /** for the tile / settings: what is going on, in a few words */
    fun describe(context: Context): String {
        val s = _status.value
        return when (s.phase) {
            Phase.OFF -> if (lastError.isNotEmpty()) "已关闭：$lastError" else "关"
            Phase.STARTING -> s.message.ifEmpty { "正在启动…" }
            Phase.PAUSED -> "暂停：${s.message}"
            Phase.RUNNING -> when {
                Prefs.get(context).captionShow == Prefs.CAPTION_ORIGINAL -> "开（只显示原文）"
                hot -> "开（发热，暂停翻译）"
                lowBattery -> "开（电量低，暂停翻译）"
                translatorBroken.isNotEmpty() -> "开（翻译不可用，只显示原文）"
                !TranslateEngine.available(context) -> "开（没有翻译模型，只显示原文）"
                else -> "开"
            }
        }
    }

    private fun locked(ctx: Context) =
        ctx.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true

    /**
     * Screen off, or on but still locked (the bar can't show over the lock screen): nothing runs.
     * Back when the screen is on and unlocked.
     */
    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!on) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (screenOff) return
                    screenOff = true
                    // whatever was paused for (dictation) is over by the time the screen is back
                    dictation = false
                    app?.let { pauseAll(it, "息屏或锁屏中") }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    val ctx = app ?: return
                    if (!screenOff || locked(ctx)) return
                    screenOff = false
                    retries = 0
                    checkBattery()
                    resume()
                }
            }
        }
    }

    private object SystemClockCompat {
        fun elapsed() = android.os.SystemClock.elapsedRealtime()
    }

    /** captions want short lines: a sentence is cut after this much speech at the latest */
    private const val MAX_SEGMENT_MS = 10_000
    private const val CLEAR_AFTER_MS = 7_000L
    private const val HISTORY = 4
    private const val STABLE_MS = 60_000L
    private const val IDLE_RELEASE_MS = 3 * 60_000L
    private val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 15_000)
    private const val BATTERY_CHECK_MS = 60_000L
    private const val HOT_PAUSE_C = 42f
    private const val HOT_RESUME_C = 39f
    private const val LOW_PAUSE_PCT = 15
    private const val LOW_RESUME_PCT = 20
    /** what SenseVoice can tell, handed to the translator as the source language */
    private val SOURCES = setOf("zh", "en", "ja", "ko", "yue")
}
