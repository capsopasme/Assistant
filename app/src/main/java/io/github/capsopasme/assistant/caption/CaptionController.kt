package io.github.capsopasme.assistant.caption

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

    data class Status(val phase: Phase, val message: String = "")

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

    // why we are not capturing right now
    private var screenOff = false
    private var dictation = false

    // why we are not translating right now
    private var hot = false
    private var lowBattery = false
    private var translatorBroken = ""

    private var retries = 0
    private var runningSince = 0L

    // what is on screen
    private var seq = 0
    private var shownSeq = 0
    private var shownOriginal = ""
    private var shownTranslation = ""
    private var partialShown = false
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
            begin(ctx)
            val note = when {
                prefs.captionShow == Prefs.CAPTION_ORIGINAL -> "（只显示原文）"
                !TranslateEngine.available(ctx) -> "（还没有翻译模型，先只显示原文：在「本地翻译」里下载）"
                else -> ""
            }
            ActionResult(true, "已打开双语字幕$note")
        }
    }

    private fun begin(ctx: Context) {
        app = ctx
        lastError = ""
        retries = 0
        hot = false
        lowBattery = false
        translatorBroken = ""
        dictation = false
        clearScreen()
        _status.value = Status(Phase.STARTING, "正在启动…")
        CaptionOverlay.show(ctx) {
            stop(ctx, "")
            Toast.makeText(ctx, "已关闭双语字幕", Toast.LENGTH_SHORT).show()
        }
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
        if (translating) holdTranslator(ctx)
        _status.value = Status(Phase.STARTING, "正在启动…")
        VoiceInput.startCaption(ctx, listener, MAX_SEGMENT_MS)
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
            if (Prefs.get(ctx).captionShow == Prefs.CAPTION_TRANSLATION && translating) return
            val t = TextFilter.clean(text)
            if (t.isEmpty()) {
                if (partialShown) {
                    partialShown = false
                    show(shownOriginal, shownTranslation)
                }
                return
            }
            partialShown = true
            // the previous sentence's translation makes way for what is being said now
            show(t, "")
        }

        override fun onFinal(text: String, lang: String, event: String) {
            val ctx = app ?: return
            partialShown = false
            if (SystemClockCompat.elapsed() - runningSince > STABLE_MS) retries = 0
            val prefs = Prefs.get(ctx)
            val target = prefs.captionTarget
            val t = TextFilter.clean(text)
            when (TextFilter.caption(t, lang, event, target)) {
                TextFilter.Caption.SKIP -> {
                    show(shownOriginal, shownTranslation)
                    return
                }
                TextFilter.Caption.ORIGINAL_ONLY -> {
                    // already in the target language: it is its own translation
                    line(t, t, translate = false)
                }
                TextFilter.Caption.TRANSLATE -> line(t, "", translate = translating, lang = lang)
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

    /** a finished sentence: shown now, its translation filled in when it comes */
    private fun line(original: String, translation: String, translate: Boolean, lang: String = "") {
        val ctx = app ?: return
        val id = ++seq
        shownSeq = id
        val showOriginal = Prefs.get(ctx).captionShow != Prefs.CAPTION_TRANSLATION || !translate
        shownOriginal = if (showOriginal || translation.isEmpty()) original else ""
        shownTranslation = translation
        if (translation.isNotEmpty() && translation == original) shownOriginal = ""
        show(shownOriginal, shownTranslation)
        val background = if (Prefs.get(ctx).captionContext) TextFilter.background(history.toList()) else ""
        history.addLast(original)
        while (history.size > HISTORY) history.removeFirst()
        if (!translate) return
        val source = lang.takeIf { it in SOURCES }.orEmpty()
        val target = Prefs.get(ctx).captionTarget
        jobs[id] = AppScope.launch {
            val r = try {
                TranslateEngine.translate(ctx, original, target, source, background, TranslateEngine.Priority.CAPTION)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranslateEngine.NoModel) {
                translatorBroken = e.message.orEmpty()
                null
            } catch (e: TranslateEngine.Disabled) {
                translatorBroken = e.message.orEmpty()
                null
            } catch (e: Exception) {
                Log.w(TAG, "translate failed: ${e.message}")
                null
            } finally {
                jobs.remove(id)
            }
            if (!on || id != shownSeq || partialShown) return@launch
            if (r != null && r.ok && r.text.isNotBlank()) {
                shownTranslation = r.text.trim()
                // translation only: the original made way while waiting
                if (Prefs.get(ctx).captionShow == Prefs.CAPTION_TRANSLATION) shownOriginal = ""
                show(shownOriginal, shownTranslation)
            } else if (shownOriginal.isEmpty()) {
                // nothing came (dropped / timed out): show at least what was said
                shownOriginal = original
                show(shownOriginal, "")
            }
        }
    }

    private fun show(original: String, translation: String) {
        CaptionOverlay.render(original, translation)
        main.removeCallbacks(clearRun)
        if (original.isNotEmpty() || translation.isNotEmpty()) main.postDelayed(clearRun, CLEAR_AFTER_MS)
    }

    private val clearRun = Runnable {
        shownOriginal = ""
        shownTranslation = ""
        if (!partialShown) CaptionOverlay.render("", "")
    }

    private fun clearScreen() {
        seq++
        shownSeq = seq
        shownOriginal = ""
        shownTranslation = ""
        partialShown = false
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
        TranslateEngine.release(ctx)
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
        val wasTranslating = translating
        hot = prefs.captionHeatGuard && (if (hot) temp > HOT_RESUME_C else temp >= HOT_PAUSE_C)
        lowBattery = prefs.captionBatteryGuard && !plugged && (if (lowBattery) pct < LOW_RESUME_PCT else pct <= LOW_PAUSE_PCT)
        if (wasTranslating && !translating) {
            Log.i(TAG, "translation paused: temp=$temp pct=$pct")
            cancelTranslations()
            releaseTranslator(ctx)
            val why = if (hot) "手机发热（${temp}°C），暂停翻译，只显示原文" else "电量低（$pct%），暂停翻译，只显示原文"
            Toast.makeText(ctx, why, Toast.LENGTH_SHORT).show()
        } else if (!wasTranslating && translating && _status.value.phase == Phase.RUNNING) {
            holdTranslator(ctx)
        }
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
    private val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 15_000)
    private const val BATTERY_CHECK_MS = 60_000L
    private const val HOT_PAUSE_C = 42f
    private const val HOT_RESUME_C = 39f
    private const val LOW_PAUSE_PCT = 15
    private const val LOW_RESUME_PCT = 20
    /** what SenseVoice can tell, handed to the translator as the source language */
    private val SOURCES = setOf("zh", "en", "ja", "ko", "yue")
}
