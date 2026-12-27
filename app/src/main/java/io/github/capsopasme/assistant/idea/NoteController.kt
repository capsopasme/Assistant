package io.github.capsopasme.assistant.idea

import android.Manifest
import android.content.Context
import android.content.res.ColorStateList
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.color.MaterialColors
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.panel.PanelHost
import io.github.capsopasme.assistant.parse.LocalParser
import io.github.capsopasme.assistant.system.ForeignPlayback
import io.github.capsopasme.assistant.system.KeepAliveService
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Feedback
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.voice.MicCutoff
import io.github.capsopasme.assistant.voice.VoiceInput
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The "记灵感" card (double tap on the gesture line): dictate, save by itself after a pause, close.
 * Apart from [io.github.capsopasme.assistant.panel.PanelController] on purpose: nothing here can
 * reach a model or a local command — whatever is said is only written down.
 *
 * Whatever closes the card (a tap outside, home, the screen going off) keeps what was heard;
 * only "丢弃" throws it away. "全部" keeps it too, then shows the list ([IdeasActivity]).
 */
class NoteController(
    private val context: Context,
    val root: View,
    private val host: PanelHost,
) {
    private val prefs = Prefs.get(context)

    private val card: View = root.findViewById(R.id.card)
    private val status: TextView = root.findViewById(R.id.status)
    private val input: EditText = root.findViewById(R.id.input)
    private val mic: ImageButton = root.findViewById(R.id.mic)

    /** the field without the live partial */
    private var heard = ""
    /** what was there when this dictation started */
    private var before = ""
    private var suppressWatcher = false
    private var partialPending = false
    private var lastFinalAt = 0L
    private var lastPartialAt = 0L
    private var lastLoudAt = 0L
    /** the user tapped the field: nothing is saved by itself any more */
    private var typing = false
    /** waiting for the recognizer's last sentence before saving */
    private var finishing = false
    /** saved or thrown away: closing must not save again */
    private var done = false
    /** the idea is in the database */
    private var stored = false
    /** "全部" was tapped: the list follows once what was said is saved */
    private var toList = false
    private var disposed = false
    private var started = false
    private var starting = false
    private var retained = false
    private var micStep = 0
    private var listeningSince = 0L
    private var finishJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null

    private val partialColor by lazy { MaterialColors.getColor(input, com.google.android.material.R.attr.colorOnSurfaceVariant) }

    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> if (hasFocus) start() }

    init {
        root.setOnClickListener { host.close() }
        card.setOnClickListener { /* swallow taps on the card itself */ }
        root.findViewById<View>(R.id.save).setOnClickListener { finish() }
        root.findViewById<View>(R.id.discard).setOnClickListener { discard() }
        root.findViewById<View>(R.id.all).setOnClickListener { showAll() }
        mic.setOnClickListener {
            // done talking = save; after typing or a failure, the button dictates (more)
            if (VoiceInput.isListening && !typing) finish() else startListening()
        }
        input.showSoftInputOnFocus = false
        input.setOnClickListener { typeInstead(null) }
        input.setOnFocusChangeListener { _, has -> if (has && typing) showKeyboard() }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!suppressWatcher) heard = s?.toString().orEmpty()
            }
        })
        input.setHorizontallyScrolling(false)
        input.maxLines = 6
        input.setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        // tinted here: the session window inflates without AppCompat's view inflater
        mic.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(mic, com.google.android.material.R.attr.colorOnSecondaryContainer))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bottom = maxOf(
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
            )
            card.updatePadding(bottom = dp(12) + bottom)
            insets
        }
        root.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)

        if (VoiceInput.availability(context) == VoiceInput.Availability.OK) {
            VoiceInput.retain(context)
            retained = true
            VoiceInput.preload()
        }
        Feedback.prepare(context)
    }

    /** Called once the card is in the window. */
    fun onShown() {
        card.translationY = dp(48).toFloat()
        card.alpha = 0f
        card.animate().translationY(0f).alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator(1.6f)).start()
        if (root.hasWindowFocus()) start()
    }

    /** After a permission dialog. */
    fun refocus() {
        input.requestFocus()
        if (typing) showKeyboard()
    }

    private fun start() {
        if (started || disposed) return
        started = true
        // focused from the start (no keyboard): the first tap on the field then already means typing
        input.requestFocus()
        startListening()
    }

    private fun startListening() {
        if (disposed || done || finishing || starting) return
        if (VoiceInput.availability(context) != VoiceInput.Availability.OK) {
            typeInstead("「离线语音输入」不可用，可以打字记")
            return
        }
        typing = false
        input.showSoftInputOnFocus = false
        hideKeyboard()
        starting = true
        host.scope.launch {
            var refusal: MicCutoff.Refusal? = null
            val allowed = try {
                (VoiceInput.hasMicPermission(context) || host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))).also {
                    // during the microphone cut-off: only where the module lets us through, never locked
                    if (it) refusal = MicCutoff.refusal(context)
                }
            } finally {
                starting = false
            }
            if (disposed || done || typing) return@launch
            if (!allowed) {
                typeInstead("没有麦克风权限，可以打字记")
                return@launch
            }
            refusal?.let {
                typeInstead(it.message)
                return@launch
            }
            if (!retained) { VoiceInput.retain(context); retained = true }
            before = heard
            partialPending = false
            lastFinalAt = 0L
            lastPartialAt = 0L
            lastLoudAt = 0L
            requestAudioFocus()
            KeepAliveService.setMicrophone(true)
            status.text = "正在连接语音识别…"
            listeningSince = SystemClock.elapsedRealtime()
            // a long idea must not be cut off by the screen timeout (MAX_DICTATION_MS bounds this)
            root.keepScreenOn = true
            if (VoiceInput.start(context, voiceListener, idleStopMs = IDLE_STOP_MS)) updateMic() else {
                listeningEnded()
                abandonAudioFocus()
            }
        }
    }

    /** The field is edited by hand from here on. */
    private fun typeInstead(message: String?) {
        if (disposed || done || finishing) return
        val first = !typing
        typing = true
        if (VoiceInput.isListening) {
            // the sentence in progress comes back as its result: don't let an edit keep a second copy
            if (partialPending) show("")
            VoiceInput.stop()
        }
        if (message != null) status.text = message else if (first) status.text = "打字中，点「保存」记下"
        input.showSoftInputOnFocus = true
        showKeyboard()
    }

    private val voiceListener = object : VoiceInput.Listener {
        override fun onLoading() { if (!finishing && !typing) status.text = "正在加载语音模型…" }
        override fun onListening() { if (!finishing && !typing) status.text = "说吧，停顿 3 秒自动记下" }

        override fun onLevel(level: Float) {
            val step = (level * MIC_STEPS).toInt().coerceIn(0, MIC_STEPS)
            if (step != micStep) {
                micStep = step
                val scale = 1f + 0.22f * step / MIC_STEPS
                mic.animate().scaleX(scale).scaleY(scale).setDuration(90).start()
            }
            val now = SystemClock.elapsedRealtime()
            if (level >= LOUD_LEVEL) lastLoudAt = now
            // levels arrive ten times a second while recording: the pause clock, no timer needed
            if (typing || finishing) return
            // the upper bound is for a room that never goes quiet (a television)
            if (now - listeningSince >= MAX_DICTATION_MS || IdeaText.finished(now, lastFinalAt, partialPending, lastPartialAt, lastLoudAt)) finish()
        }

        override fun onPartial(text: String) {
            partialPending = true
            lastPartialAt = SystemClock.elapsedRealtime()
            show(text)
        }

        override fun onFinal(text: String) {
            partialPending = false
            // a breath recognized as "嗯。" is not part of the idea
            if (!LocalParser.isFiller(text)) {
                heard += text
                lastFinalAt = SystemClock.elapsedRealtime()
            }
            show("")
        }

        override fun onDone(autoStopped: Boolean) {
            listeningEnded()
            when {
                finishing -> save()
                typing -> {}
                !input.text.isNullOrBlank() -> save()
                // double tapped by accident and nobody spoke
                autoStopped -> host.close()
                else -> status.text = "没听到内容，点麦克风再说"
            }
            abandonUnlessSaved()
        }

        override fun onError(message: String) {
            listeningEnded()
            val refusal = if (message == VoiceInput.NO_SOUND) MicCutoff.silent(context) else null
            when {
                finishing -> save()
                refusal != null -> typeInstead(refusal.message)
                else -> status.text = "语音识别：$message"
            }
            abandonUnlessSaved()
        }
    }

    /** "保存", the microphone button or a long enough pause: take the last sentence, then save. */
    private fun finish() {
        if (disposed || done || finishing) return
        if (!VoiceInput.isListening) {
            save()
            return
        }
        finishing = true
        status.text = "正在记下…"
        VoiceInput.stop()
        // should the recognizer never answer, what is in the field is saved anyway
        finishJob = host.scope.launch {
            delay(FINISH_TIMEOUT_MS)
            save()
        }
    }

    /** "全部": keep what was said, then show the list. */
    private fun showAll() {
        if (disposed) return
        if (done) {
            // saved and about to close, or still being written
            if (stored) openList() else toList = true
            return
        }
        toList = true
        if (finishing) return
        // a sentence still on its way is worth waiting for; without one there is nothing to wait for
        if (VoiceInput.isListening && (typing || partialPending || lastLoudAt > lastFinalAt)) finish() else save()
    }

    /** Started while the card is still up (a visible window may start activities), then it closes. */
    private fun openList() {
        try {
            context.startActivity(IdeasActivity.intent(context))
        } catch (e: Exception) {
            Log.w(TAG, "could not open the list", e)
            Toast.makeText(context.applicationContext, "打不开列表，可在设置里查看", Toast.LENGTH_SHORT).show()
        }
        host.close()
    }

    private fun save() {
        if (disposed || done) return
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            done = true
            if (toList) openList() else host.close()
            return
        }
        done = true
        finishJob?.takeIf { !it.isCompleted }?.cancel()
        VoiceInput.cancel()
        listeningEnded()
        hideKeyboard()
        input.isEnabled = false
        status.text = "正在记下…"
        val app = context.applicationContext
        val saved = store(app, text)
        host.scope.launch {
            val chime = if (saved.await()) {
                stored = true
                // the list itself shows it was saved: no chime, no wait
                if (toList) {
                    openList()
                    return@launch
                }
                status.text = "已记下 ✓"
                Feedback.success(context, root)
            } else {
                status.text = "没存上，已复制到剪贴板"
                Feedback.failure(context, root)
                0L
            }
            delay(maxOf(CLOSE_DELAY_MS, chime))
            host.close()
        }
    }

    /** on the app's own scope: the card may be gone before the write is done */
    private fun store(app: Context, text: String): Deferred<Boolean> = AppScope.async(Dispatchers.IO) {
        try {
            IdeaStore.get(app).add(text)
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not save", e)
            // the last place the words are still around: the clipboard
            app.getSystemService(android.content.ClipboardManager::class.java)
                ?.setPrimaryClip(android.content.ClipData.newPlainText("灵感", text))
            AppScope.launch(Dispatchers.Main) { Toast.makeText(app, "灵感没存上，已复制到剪贴板", Toast.LENGTH_LONG).show() }
            false
        }
    }

    private fun discard() {
        if (disposed || done) return
        done = true
        host.close()
    }

    /** Releases everything; anything heard and not yet saved is saved. */
    fun dispose() {
        if (disposed) return
        val text = input.text?.toString()?.trim().orEmpty()
        if (!done && text.isNotEmpty()) {
            done = true
            val app = context.applicationContext
            val saved = store(app, text)
            AppScope.launch { if (saved.await()) Toast.makeText(app, "灵感已记下", Toast.LENGTH_SHORT).show() }
        }
        disposed = true
        finishJob?.cancel()
        runCatching { root.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener) }
        VoiceInput.cancel()
        listeningEnded()
        abandonAudioFocus()
        // without a resident model, keep the recognizer around briefly for a quick follow-up
        if (retained) VoiceInput.release(if (prefs.voiceResident) 0 else 60_000)
        retained = false
    }

    private fun show(partial: String) {
        suppressWatcher = true
        val sb = SpannableStringBuilder(heard)
        if (partial.isNotEmpty()) {
            val from = sb.length
            sb.append(partial)
            sb.setSpan(ForegroundColorSpan(partialColor), from, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        input.setText(sb)
        input.setSelection(input.length())
        suppressWatcher = false
    }

    private fun listeningEnded() {
        micStep = 0
        root.keepScreenOn = false
        mic.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        KeepAliveService.setMicrophone(false)
        updateMic()
    }

    private fun updateMic() {
        val listening = VoiceInput.isListening
        mic.setImageResource(if (listening) R.drawable.ic_stop else R.drawable.ic_mic)
        mic.contentDescription = if (listening) "说完了" else "语音输入"
    }

    /** after a save the focus is kept until the card closes, so music doesn't cut into the chime */
    private fun abandonUnlessSaved() {
        if (!done) abandonAudioFocus()
    }

    /** as in the panel: music pauses while listening, and players that ignore that are paused */
    private fun requestAudioFocus() {
        if (focusRequest != null) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setOnAudioFocusChangeListener { }
            .build()
        val wasPlaying = ForeignPlayback.musicActive(context)
        if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = req
            if (wasPlaying) ForeignPlayback.onFocusTaken(context) { pausedAny ->
                // what was "heard" until now was the video talking
                if (pausedAny && !disposed && !done && !typing && !finishing) {
                    heard = before
                    lastFinalAt = 0L
                    lastPartialAt = 0L
                    partialPending = false
                    show("")
                }
            }
        }
    }

    private fun abandonAudioFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req)
        ForeignPlayback.onFocusReleased(context)
    }

    private fun showKeyboard() {
        input.post {
            if (disposed || done) return@post
            input.requestFocus()
            context.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            ViewCompat.getWindowInsetsController(input)?.show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun hideKeyboard() {
        ViewCompat.getWindowInsetsController(input)?.hide(WindowInsetsCompat.Type.ime())
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "NoteController"
        /** nobody said anything: the card closes (or saves what was there) */
        private const val IDLE_STOP_MS = 8_000
        private const val MIC_STEPS = 4
        private const val LOUD_LEVEL = 0.25f
        private const val FINISH_TIMEOUT_MS = 5_000L
        private const val MAX_DICTATION_MS = 180_000L
        private const val CLOSE_DELAY_MS = 900L
    }
}
