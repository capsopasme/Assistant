package io.github.capsopasme.assistant.panel

import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.res.ColorStateList
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.annotation.SuppressLint
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.color.MaterialColors
import io.github.capsopasme.assistant.R
import io.github.capsopasme.assistant.action.Action
import io.github.capsopasme.assistant.action.ActionExecutor
import io.github.capsopasme.assistant.action.ActionResult
import io.github.capsopasme.assistant.action.AppIndex
import io.github.capsopasme.assistant.action.PermissionGate
import io.github.capsopasme.assistant.action.SwitchTarget
import android.app.KeyguardManager
import io.github.capsopasme.assistant.chat.ChatHistoryStore
import io.github.capsopasme.assistant.chat.ChatMessage
import io.github.capsopasme.assistant.chat.ChatSession
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.llm.Agent
import io.github.capsopasme.assistant.llm.ScreenSource
import io.github.capsopasme.assistant.memory.MemoryCommand
import io.github.capsopasme.assistant.memory.MemoryParser
import io.github.capsopasme.assistant.memory.MemoryStore
import io.github.capsopasme.assistant.ocr.OcrEngine
import io.github.capsopasme.assistant.screen.ScreenContent
import io.github.capsopasme.assistant.screen.ScreenIntent
import io.github.capsopasme.assistant.share.Attachments
import io.github.capsopasme.assistant.share.Inbox
import io.github.capsopasme.assistant.util.Feedback
import kotlinx.coroutines.withContext
import io.github.capsopasme.assistant.llm.LlmClient
import io.github.capsopasme.assistant.llm.LlmException
import io.github.capsopasme.assistant.parse.LocalParser
import io.github.capsopasme.assistant.settings.SettingsActivity
import io.github.capsopasme.assistant.system.ForeignPlayback
import io.github.capsopasme.assistant.system.KeepAliveService
import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.util.Marks
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.voice.MicCutoff
import io.github.capsopasme.assistant.voice.VoiceInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Calendar
import kotlin.math.abs

/** What the panel needs from whatever shows it: the assistant session window, or an activity. */
interface PanelHost {
    val scope: CoroutineScope
    /** Closes the panel. */
    fun close()
    /** Asks the user for runtime permissions. */
    suspend fun requestPermissions(permissions: Array<String>): Boolean
    /** A screenshot of what is under the panel (the panel hidden for a moment). */
    suspend fun captureScreen(): android.graphics.Bitmap
}

/**
 * The assistant panel: a sheet at the bottom of the screen with a text field and a microphone
 * button. Speech is recognized by Audio Input's offline recognizer ([VoiceInput]) with no keyboard
 * on screen; tapping the text field brings up the normal keyboard for typing instead. Local
 * commands run instantly; everything else goes to the selected model with the phone's tools.
 *
 * Normally shown in the assistant session's own window, which the system draws over any app (no
 * activity start, so no background-start restrictions); [PanelActivity] hosts it otherwise.
 */
class PanelController(
    private val context: Context,
    val root: View,
    private val host: PanelHost,
) {
    private val prefs = Prefs.get(context)
    private val executor = ActionExecutor(context, PermissionGate { host.requestPermissions(it) })
    private val agent = Agent(context, executor)

    private val card: View = root.findViewById(R.id.card)
    private val scroll: ScrollView = root.findViewById(R.id.scroll)
    private val messages: LinearLayout = root.findViewById(R.id.messages)
    private val statusRow: View = root.findViewById(R.id.statusRow)
    private val status: TextView = root.findViewById(R.id.status)
    private val input: EditText = root.findViewById(R.id.input)
    private val mic: ImageButton = root.findViewById(R.id.mic)
    private val title: TextView = root.findViewById(R.id.title)
    private val newChat: ImageButton = root.findViewById(R.id.newChat)
    private val historyButton: ImageButton = root.findViewById(R.id.history)
    private val historyScroll: ScrollView = root.findViewById(R.id.historyScroll)
    private val historyList: LinearLayout = root.findViewById(R.id.historyList)
    private val inputRow: View = root.findViewById(R.id.inputRow)

    private var work: Job? = null
    private var autoCloseJob: Job? = null
    private var startedInput = false
    private var suppressWatcher = false
    private var disposed = false
    private var maxScrollPx = Int.MAX_VALUE

    /** text recognized in the current utterance, shown in the field with the live partial after it */
    private var heard = ""

    // auto-send bookkeeping (elapsedRealtime): send once the speaker has been quiet long enough
    private var heardIsCommand = false
    private var partialPending = false
    private var lastFinalAt = 0L
    private var lastPartialAt = 0L
    private var lastLoudAt = 0L
    private var retained = true
    private var lastRequestByVoice = false
    private var keyboardMode = false
    private var focusRequest: AudioFocusRequest? = null
    /** a foreign player is being checked / paused: hold auto-send (see ForeignPlayback) */
    private var foreignCheck = false
    private var foreignGen = 0
    /** shared files being read (see [takeInbox]); a request waits for it */
    private var extractJob: Job? = null
    /** the screen was looked at during this showing of the panel */
    private var lookedThisTime = false
    /** why the microphone can't be used during the cut-off: said once per reason in this panel */
    private var micRefusalShown: MicCutoff.Refusal? = null
    /** asking whether dictation may start during the cut-off: a second tap must not start it twice */
    private var micChecking = false
    /** the keyboard is on screen (window insets) */
    private var imeVisible = false
    /** the stored conversations are listed instead of the chat */
    private var historyMode = false
    private var historyJob: Job? = null
    private var sessionJob: Job? = null
    /** conversations listed so far (paged) */
    private var historyLoaded = 0
    /** what to note with the next saved round: files shared, the screen looked at (never their content) */
    private val pendingNotes = LinkedHashSet<String>()
    /** the microphone button's size step for the input level (changed only when the step does) */
    private var micStep = 0
    /** the model's read_screen: the newest look becomes the conversation's screen (pinned) */
    private val screenSource: ScreenSource = { capture(pin = true) }

    private val partialColor by lazy { MaterialColors.getColor(input, com.google.android.material.R.attr.colorOnSurfaceVariant) }

    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        // e.g. back from the bouncer: unlocked now, the history button may show
        if (hasFocus && !disposed) updateButtons()
        if (hasFocus && !startedInput && !disposed) {
            startedInput = true
            beginInput()
        }
    }

    init {
        root.setOnClickListener { host.close() }
        card.setOnClickListener { /* swallow taps on the sheet itself */ }
        root.findViewById<View>(R.id.settings).setOnClickListener {
            runCatching {
                context.startActivity(Intent(context, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            host.close()
        }
        root.findViewById<View>(R.id.send).setOnClickListener { submit() }
        mic.setOnClickListener { toggleVoice() }
        newChat.setOnClickListener { startNewChat() }
        historyButton.setOnClickListener { if (historyMode) closeHistory() else openHistory() }
        // tapping the text field means typing: stop listening, bring up the keyboard (again, after
        // a tap on the conversation put it away: the session window doesn't always bring it back)
        input.showSoftInputOnFocus = false
        input.setOnClickListener { if (!keyboardMode) switchToKeyboard() else if (!imeVisible) showKeyboard() }
        // the first tap on the field after it lost focus takes the focus instead of clicking
        input.setOnFocusChangeListener { _, has -> if (has && keyboardMode && !imeVisible && !disposed && !historyMode) showKeyboard() }
        // a tap on the conversation (not on a reply's text, see addBubble) puts the keyboard away
        onPlainTap(scroll) { onConversationTap() }
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                submit(); true
            } else false
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = onInputChanged()
        })
        input.setHorizontallyScrolling(false)
        input.maxLines = 4
        // multi-line display, but the keyboard's action key sends
        input.setRawInputType(InputType.TYPE_CLASS_TEXT)

        // icons tinted here: the session window inflates without AppCompat's view inflater
        mic.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(mic, com.google.android.material.R.attr.colorOnSecondaryContainer))
        root.findViewById<ImageButton>(R.id.send).let {
            it.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(it, com.google.android.material.R.attr.colorOnPrimary))
        }
        for (id in intArrayOf(R.id.settings, R.id.newChat, R.id.history)) {
            root.findViewById<ImageButton>(id).let {
                it.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(it, com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
        }

        // keyboard and navigation bar: the sheet sits right above whichever is taller
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
            )
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            card.updatePadding(bottom = dp(12) + bottom)
            // keep the conversation within the space above the keyboard
            maxScrollPx = ((root.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels) - bottom - top - dp(140))
                .coerceAtLeast(dp(120))
            applyScrollMax()
            insets
        }
        messages.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyScrollMax() }
        historyList.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyScrollMax() }
        root.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)

        updateTitle()
        updateMicState()
        // connect to the recognizer early, so the model is (or gets) loaded before anyone speaks
        if (VoiceInput.availability(context) == VoiceInput.Availability.OK) {
            VoiceInput.retain(context)
            VoiceInput.preload()
        } else retained = false
        // build the app list in the background so "打开…" is instant
        host.scope.launch(Dispatchers.Default) { runCatching { AppIndex.apps(context.applicationContext) } }
        Feedback.prepare(context)
        // a screen pinned a while ago belongs to another moment
        agent.dropScreenOlderThan(SCREEN_REUSE_MS)
    }

    // --- shared files, the screen -------------------------------------------------------------

    /** Picks up what was shared to the assistant ([ShareActivity]) and reads it for the model. */
    fun takeInbox() {
        val (files, text) = Inbox.take() ?: return
        autoCloseJob?.cancel()
        val names = files.map { it.name } + listOfNotNull(text?.let { "分享的文字" })
        val note = "📎 " + MemoryParser.short(names.joinToString("、"), 60)
        addBubble(note, user = true)
        pendingNotes += note
        setStatus("正在读取…")
        val withImages = prefs.screenImage && prefs.provider.supportsImages
        extractJob?.cancel()
        extractJob = host.scope.launch {
            val list = try {
                Attachments.extract(context.applicationContext, files, text, withImages)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addBubble("读取失败：${e.message ?: e.javaClass.simpleName}", error = true)
                emptyList()
            }
            if (list.isEmpty()) { setStatus(null); return@launch }
            if (list.any { it.usable }) agent.pinFiles(list)
            if (work?.isActive != true) setStatus(null)
            addBubble(list.joinToString("\n") { "${it.name}：${it.note}" }, error = list.none { it.usable })
        }
    }

    /** "问助手" from the OCR view: what was on screen becomes the conversation's context. */
    fun attachScreen(content: ScreenContent) {
        agent.pinScreen(content)
        lookedThisTime = true
        pendingNotes += "🖥 带上了屏幕内容"
        addBubble(if (content.text != null) "已带上屏幕内容（${content.text.length} 字），想问什么？" else "已带上屏幕截图，想问什么？")
    }

    /**
     * Looks at the screen under the panel: screenshot (the panel blinks out for it), OCR and a JPEG.
     * [pin]: keep it as the conversation's screen (asked directly); the read_screen tool doesn't.
     */
    private suspend fun capture(pin: Boolean): ScreenContent? {
        if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            addBubble("锁屏时不能看屏幕", error = true)
            return null
        }
        setStatus("正在看屏幕…")
        val imeShown = ViewCompat.getRootWindowInsets(input)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (imeShown) { hideKeyboard(); delay(320) }
        OcrEngine.preload(context)
        val shot = try {
            host.captureScreen()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setStatus(null)
            addBubble("截屏失败：${e.message ?: e.javaClass.simpleName}", error = true)
            return null
        }
        return try {
            val c = ScreenContent.from(context, shot, prefs.screenImage && prefs.provider.supportsImages)
            lookedThisTime = true
            pendingNotes += "🖥 看了屏幕"
            if (pin) agent.pinScreen(c)
            if (c.black) addBubble("这个页面禁止截屏（例如密码、支付页面），看不到内容", error = true)
            c
        } finally {
            shot.recycle()
            OcrEngine.scheduleRelease(context)
            setStatus("思考中…")
        }
    }

    // --- memory ---------------------------------------------------------------------------------

    /**
     * @param allowRecall false for a request about the screen: "这个是什么" reads like a question to
     *        the memory, but it is about what's on screen
     * @return null: not a memory command (or nothing matched locally), let the request go on
     */
    private suspend fun memoryCommand(text: String, allowRecall: Boolean): Boolean? {
        val cmd = MemoryParser.parse(text) ?: return null
        if (cmd is MemoryCommand.Recall && !allowRecall) return null
        val store = MemoryStore.get(context)
        return when (cmd) {
            is MemoryCommand.Remember -> {
                if (MemoryParser.looksSecret(cmd.content)) {
                    return finishWith(listOf(ActionResult(false, "密码、卡号、证件号这类不记在助手里：会以明文存在手机上，提问时还会发给大模型")), null)
                }
                val (_, old) = withContext(Dispatchers.IO) { store.remember(cmd.subject, cmd.content) }
                val replaced = if (old != null && old.content != cmd.content) "（替换了之前的「${MemoryParser.short(old.content, 24)}」）" else ""
                return finishWith(listOf(ActionResult(true, "记住了：${cmd.content}$replaced")), null)
            }
            is MemoryCommand.Forget -> {
                if (cmd.all) {
                    val n = withContext(Dispatchers.IO) { store.clear() }
                    return finishWith(listOf(ActionResult(n > 0, if (n > 0) "已清空全部 $n 条记忆" else "还没有记住任何事")), null)
                }
                val gone = withContext(Dispatchers.IO) { store.forget(cmd.query) }
                if (gone.isEmpty()) return null // the model sees the list and may know what was meant
                return finishWith(listOf(ActionResult(true, "已忘掉：" + gone.joinToString("；") { MemoryParser.short(it.content, 30) })), null)
            }
            is MemoryCommand.Recall -> {
                val (m, score) = withContext(Dispatchers.IO) { store.best(cmd.query) } ?: return null
                if (score < MemoryParser.RECALL_MIN) return null
                return finishWith(emptyList(), "${m.content}（${m.whenText()}记的）")
            }
        }
    }

    /** Called every time the panel is (re)shown. */
    fun onShown() {
        Marks.write(context, Marks.PANEL)
        autoCloseJob?.cancel()
        if (!historyMode) updateTitle()
        updateButtons()
        card.translationY = dp(48).toFloat()
        card.alpha = 0f
        card.animate().translationY(0f).alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator(1.6f)).start()
        if (startedInput) beginInput()
        else if (root.hasWindowFocus() && !disposed) {
            // the window already had focus (the panel replaced the OCR view in a visible session):
            // the focus listener won't fire, so start here
            startedInput = true
            beginInput()
        }
    }

    /** Releases everything; the keyboard is switched back even though the panel is going away. */
    fun dispose() {
        if (disposed) return
        disposed = true
        work?.cancel()
        autoCloseJob?.cancel()
        historyJob?.cancel()
        sessionJob?.cancel()
        runCatching { root.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener) }
        VoiceInput.cancel()
        listeningEnded()
        abandonAudioFocus()
        // without a resident model, keep the recognizer around briefly for a quick follow-up
        if (retained) VoiceInput.release(if (prefs.voiceResident) 0 else 60_000)
        retained = false
    }

    /** After a permission dialog: back to typing. */
    fun refocus() {
        input.requestFocus()
        if (keyboardMode) showKeyboard()
    }

    // --- input ----------------------------------------------------------------------------------

    private fun voiceUsable() = VoiceInput.availability(context) == VoiceInput.Availability.OK

    /** On open: listen right away (no keyboard), or show the keyboard. */
    private fun beginInput() {
        // reading the stored conversations: nothing starts until the user goes back to the chat
        if (historyMode) return
        input.requestFocus()
        if (prefs.autoVoice && voiceUsable() && !keyboardMode) startListening() else switchToKeyboard()
    }

    private fun switchToKeyboard() {
        if (VoiceInput.isListening) VoiceInput.stop()
        keyboardMode = true
        input.showSoftInputOnFocus = true
        showKeyboard()
        updateMicState()
    }

    private fun showKeyboard() {
        input.post {
            if (disposed) return@post
            input.requestFocus()
            context.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            ViewCompat.getWindowInsetsController(input)?.show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun hideKeyboard() {
        ViewCompat.getWindowInsetsController(input)?.hide(WindowInsetsCompat.Type.ime())
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
    }

    /**
     * A tap on the conversation (a reply, the space around it): the user is reading. The keyboard
     * goes away (it stays the input mode: the next tap on the field brings it back, the microphone
     * is not started), and the field lets go of the focus so its cursor stops blinking.
     */
    private fun onConversationTap() {
        autoCloseJob?.cancel()
        if (!imeVisible) return
        hideKeyboard()
        input.clearFocus()
    }

    /**
     * [onTap] for a plain tap on [v]: not a scroll, a long press or a tap that only clears a text
     * selection. The touch itself goes on to the view as before (scrolling, selecting text).
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun onPlainTap(v: View, onTap: () -> Unit) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val longPress = ViewConfiguration.getLongPressTimeout()
        var downX = 0f
        var downY = 0f
        var moved = false
        var hadSelection = false
        // a scroll view only sees the rest of a gesture its child started once it takes it over
        var sawDown = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    moved = false
                    sawDown = true
                    hadSelection = (v as? TextView)?.hasSelection() == true
                }
                MotionEvent.ACTION_MOVE -> if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) moved = true
                MotionEvent.ACTION_CANCEL -> sawDown = false
                MotionEvent.ACTION_UP -> {
                    if (sawDown && !moved && !hadSelection && (v as? TextView)?.hasSelection() != true &&
                        e.eventTime - e.downTime < longPress
                    ) onTap()
                    sawDown = false
                }
            }
            false
        }
    }

    private fun toggleVoice() {
        autoCloseJob?.cancel()
        if (VoiceInput.isListening) {
            // done talking: the sentence in progress is still recognized
            VoiceInput.stop()
            return
        }
        when (VoiceInput.availability(context)) {
            VoiceInput.Availability.NOT_INSTALLED -> {
                Toast.makeText(context, "需要安装「离线语音输入」（Audio Input）", Toast.LENGTH_SHORT).show(); return
            }
            VoiceInput.Availability.TOO_OLD -> {
                Toast.makeText(context, "请把「离线语音输入」更新到最新版", Toast.LENGTH_SHORT).show(); return
            }
            VoiceInput.Availability.OK -> {}
        }
        keyboardMode = false
        input.showSoftInputOnFocus = false
        hideKeyboard()
        startListening()
    }

    /** @param afterRequest called by the request itself as it finishes (its job is still active then) */
    private fun startListening(afterRequest: Boolean = false) {
        if (disposed || historyMode || (!afterRequest && work?.isActive == true)) return
        host.scope.launch {
            if (!VoiceInput.hasMicPermission(context) && !host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))) {
                setStatus(null)
                addBubble("没有麦克风权限，无法语音输入（可在助手里点一键配置授予）", error = true)
                switchToKeyboard()
                return@launch
            }
            if (disposed) return@launch
            if (MicCutoff.on(context) && !mayListen(afterRequest)) return@launch
            if (!retained) { VoiceInput.retain(context); retained = true }
            heard = ""
            heardIsCommand = false
            partialPending = false
            requestAudioFocus()
            KeepAliveService.setMicrophone(true)
            setStatus("正在连接语音识别…")
            val ok = VoiceInput.start(context, voiceListener, idleStopMs = IDLE_STOP_MS)
            if (ok) updateMicState() else {
                listeningEnded()
                abandonAudioFocus()
            }
        }
    }

    /** During the microphone cut-off: only where the module lets us through, never locked. */
    private suspend fun mayListen(afterRequest: Boolean): Boolean {
        if (micChecking) return false
        micChecking = true
        val refusal = try {
            MicCutoff.refusal(context)
        } finally {
            micChecking = false
        }
        // the first check takes a moment: the user may have gone on to something else meanwhile
        if (disposed) return false
        if (historyMode || keyboardMode || (!afterRequest && work?.isActive == true)) {
            if (work?.isActive != true) abandonAudioFocus()
            return false
        }
        if (refusal != null) micRefused(refusal)
        return refusal == null
    }

    private fun micRefused(why: MicCutoff.Refusal) {
        abandonAudioFocus()
        if (micRefusalShown != why) {
            micRefusalShown = why
            addBubble(why.message, error = true)
        }
        if (!keyboardMode) switchToKeyboard()
    }

    private val voiceListener = object : VoiceInput.Listener {
        override fun onLoading() = setStatus("正在加载语音模型…")
        override fun onListening() = setStatus("正在听…")

        override fun onLevel(level: Float) {
            // a few steps: the button only animates when the step changes, not ten times a second
            val step = (level * MIC_STEPS).toInt().coerceIn(0, MIC_STEPS)
            if (step != micStep) {
                micStep = step
                val scale = 1f + 0.22f * step / MIC_STEPS
                mic.animate().scaleX(scale).scaleY(scale).setDuration(90).start()
            }
            if (level >= LOUD_LEVEL) lastLoudAt = SystemClock.elapsedRealtime()
            // levels arrive ten times a second while recording: the auto-send clock, no timer needed
            maybeAutoSend()
        }

        override fun onPartial(text: String) {
            autoCloseJob?.cancel()
            partialPending = true
            lastPartialAt = SystemClock.elapsedRealtime()
            showHeard(text)
        }

        override fun onFinal(text: String) {
            partialPending = false
            // breathing or a hesitation recognized as "嗯。": not part of the request
            if (LocalParser.isFiller(text)) {
                showHeard("")
                return
            }
            heard = LocalParser.joinUtterances(heard, text, nowMinutes())
            lastFinalAt = SystemClock.elapsedRealtime()
            val local = LocalParser.parse(heard, nowMinutes())
            heardIsCommand = local != null
            showHeard("")
            // use the wait before sending: start what the request will need
            if (prefs.autoSend && !keyboardMode) {
                when {
                    local == null -> warmUpModel()
                    needsRoot(local) -> RootShell.warmUp()
                }
            }
            maybeAutoSend()
        }

        override fun onDone(autoStopped: Boolean) {
            listeningEnded()
            setStatus(null)
            if (prefs.autoSend && !keyboardMode && heard.isNotBlank() && work?.isActive != true) {
                submit()
                return
            }
            // nothing will be sent: let the music play again
            if (work?.isActive != true) abandonAudioFocus()
            if (autoStopped && input.text.isNullOrBlank() && messages.childCount == 0) host.close()
        }

        override fun onError(message: String) {
            listeningEnded()
            setStatus(null)
            if (work?.isActive != true) abandonAudioFocus()
            if (message == VoiceInput.NO_SOUND) MicCutoff.silent(context)?.let { micRefused(it); return }
            addBubble("语音识别：$message", error = true)
        }
    }

    /**
     * Sends what was heard once the speaker has paused: briefly after a complete phone command,
     * longer after anything else (a question tends to have a second half), and later still while
     * the microphone hears speech that hasn't been recognized yet (talking on after a pause).
     */
    private fun maybeAutoSend() {
        if (!prefs.autoSend || keyboardMode || disposed || heard.isBlank() || !VoiceInput.isListening ||
            work?.isActive == true || foreignCheck
        ) return
        val now = SystemClock.elapsedRealtime()
        val wait = when {
            // a sentence is being recognized; if its result never comes (nothing recognizable), go on
            partialPending -> PARTIAL_STALE_MS
            heardIsCommand -> COMMAND_SEND_DELAY_MS
            else -> prefs.sendWaitMs
        }
        // loudness only holds the send back for a while: steady background noise must not block it
        val loud = if (lastLoudAt > lastFinalAt && now - lastFinalAt < LOUD_HOLD_MAX_MS) lastLoudAt else 0L
        val quietSince = maxOf(lastFinalAt, if (partialPending) lastPartialAt else 0L, loud)
        if (now - quietSince >= wait) submit()
    }

    private fun nowMinutes() = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

    private fun needsRoot(a: Action) = (a is Action.Switch && a.target != SwitchTarget.FLASHLIGHT) || a is Action.Brightness

    /** The request will go to the model: have the connection ready by the time it's sent. */
    private fun warmUpModel() {
        val p = prefs.provider
        if (prefs.apiKey(p).isBlank() || !online()) return
        LlmClient.warmUp(prefs.baseUrl(p))
    }

    /** Recognized text plus the live partial (dimmed) in the field. */
    private fun showHeard(partial: String) {
        suppressWatcher = true
        val sb = SpannableStringBuilder(heard)
        if (partial.isNotEmpty()) {
            val start = sb.length
            sb.append(partial)
            sb.setSpan(ForegroundColorSpan(partialColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        input.setText(sb)
        input.setSelection(input.length())
        suppressWatcher = false
    }

    private fun listeningEnded() {
        micStep = 0
        mic.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        KeepAliveService.setMicrophone(false)
        updateMicState()
    }

    private fun requestAudioFocus() {
        if (focusRequest != null) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        // music pauses while listening (better recognition) and resumes when the request is done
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
            // players that ignore the focus loss (红果短剧) are paused through their own session;
            // until that's settled, what the microphone hears may be the video, so don't auto-send
            if (wasPlaying) {
                foreignCheck = true
                val gen = ++foreignGen
                ForeignPlayback.onFocusTaken(context) { pausedAny ->
                    if (gen != foreignGen) return@onFocusTaken // a newer check replaced this one
                    foreignCheck = false
                    if (!disposed && pausedAny && work?.isActive != true) {
                        heard = ""
                        heardIsCommand = false
                        if (VoiceInput.isListening) showHeard("")
                    }
                    if (!disposed) maybeAutoSend()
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

    private fun updateMicState() {
        val listening = VoiceInput.isListening
        mic.setImageResource(if (listening) R.drawable.ic_stop else R.drawable.ic_mic)
        mic.contentDescription = if (listening) "停止听写" else "语音输入"
    }

    private fun onInputChanged() {
        if (suppressWatcher || disposed) return
        // the user is typing / editing: don't close or send on their behalf
        autoCloseJob?.cancel()
        if (VoiceInput.isListening) switchToKeyboard()
    }

    // --- requests -------------------------------------------------------------------------------

    private fun submit() {
        autoCloseJob?.cancel()
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty() || work?.isActive == true || disposed) return
        lastRequestByVoice = VoiceInput.isListening || heard.isNotEmpty()
        if (VoiceInput.isListening) VoiceInput.cancel()
        listeningEnded()
        heard = ""
        suppressWatcher = true
        input.setText("")
        suppressWatcher = false
        addBubble(text, user = true)
        work = host.scope.launch { handle(text) }
    }

    private suspend fun handle(text: String) {
        var listenAgain = false
        try {
            listenAgain = handleRequest(text)
        } finally {
            // after the action: a "暂停" sent while we held focus keeps the music paused. When
            // listening again right away, keep the focus instead of letting the music blip.
            if (!listenAgain) abandonAudioFocus()
        }
        // the request's job is still active here, so this skips the "busy" check
        if (listenAgain && !disposed) startListening(afterRequest = true)
    }

    /** @return listen again for a follow-up */
    private suspend fun handleRequest(text: String): Boolean {
        val screenWords = ScreenIntent.matches(text)
        memoryCommand(text, allowRecall = !screenWords)?.let { return it }
        val local = LocalParser.parse(text, nowMinutes())
        if (local != null) {
            setStatus(if (local is Action.Weather) "正在查天气…" else "正在执行…")
            val result = executor.execute(local)
            setStatus(null)
            // an answer, not something done: it stays on screen, without the chime
            if (local is Action.Weather && result.ok) return finishWith(emptyList(), result.message)
            if (!result.fallbackToModel) return finishWith(listOf(result), null)
        }
        // "看看屏幕" / "这段什么意思": the screen, unless the user shared files to talk about
        val aboutScreen = screenWords && (!agent.hasFiles || Regex("屏幕|页面|界面").containsMatchIn(text))
        var lookedNow = false
        if (aboutScreen && (agent.pinnedScreen == null || !lookedThisTime || ScreenIntent.wantsFresh(text))) {
            if (prefs.apiKey(prefs.provider).isBlank() || !online()) return askModel(text) // explains what's missing
            capture(pin = true) ?: run { setStatus(null); return false }
            lookedNow = true
        }
        return askModel(text, lookedNow)
    }

    /** @param lookedNow the screen was just captured for this request (no second look by the model) */
    private suspend fun askModel(text: String, lookedNow: Boolean = false): Boolean {
        val provider = prefs.provider
        if (prefs.apiKey(provider).isBlank()) {
            addBubble("这句需要大模型来处理，但还没有填写 ${provider.label} 的 API Key。点右上角 ⚙ 去设置。", error = true)
            return false
        }
        if (!online()) {
            addBubble("没有网络连接。", error = true)
            return false
        }
        extractJob?.let { job ->
            if (job.isActive) { setStatus("正在读取文件…"); job.join() }
        }
        setStatus("思考中…")
        return try {
            val outcome = agent.run(text, screenSource, lookedNow) { step -> root.post { setStatus("正在$step…") } }
            setStatus(null)
            if (outcome.text == null && outcome.results.isEmpty()) {
                // the model returned nothing usable (empty reply, or only tool calls until the round limit)
                addBubble("没有得到回答，换个说法再试一次", error = true)
                Feedback.failure(context, card)
                return lastRequestByVoice && !keyboardMode && prefs.autoVoice
            }
            record(text, outcome.stamped, shown(outcome.results, outcome.text))
            finishWith(outcome.results, outcome.text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            setStatus(null)
            addBubble(e.message ?: "请求失败", error = true)
            false
        } catch (e: Exception) {
            setStatus(null)
            addBubble("出错了：${e.message ?: e.javaClass.simpleName}", error = true)
            false
        }
    }

    /**
     * Shows what happened and decides whether the panel stays open.
     * @return listen again: nothing was done on the phone (an answer, a question back, a failure)
     * and the request was spoken
     */
    private fun finishWith(results: List<ActionResult>, answer: String?): Boolean {
        val leftApp = results.any { it.leftApp }
        val allOk = results.isNotEmpty() && results.all { it.ok }
        for ((text, error) in shown(results, answer)) addBubble(text, error = error)
        // something was done on the phone: chime + tick; a failure: a different tick, no sound
        when {
            allOk -> Feedback.success(context, card)
            results.any { !it.ok } -> Feedback.failure(context, card)
        }
        when {
            // another app is in front now: the panel's job is done
            leftApp && allOk -> host.close()
            // something was switched / set in place: show the result, then get out of the way
            allOk -> scheduleClose(if (answer == null) 1600 else (2000L + 120L * answer.length).coerceAtMost(8000))
            // an answer or a problem: stay, and listen for a follow-up if the request was spoken
            // (the recognizer ends the session by itself after a few silent seconds)
            else -> return lastRequestByVoice && !keyboardMode && prefs.autoVoice
        }
        return false
    }

    /**
     * What a finished request shows, in order (text, is an error): what was done (read back from
     * the phone), then the model's words; after a failure the model's reply explains it, so the
     * raw results are only shown when there is none.
     */
    private fun shown(results: List<ActionResult>, answer: String?): List<Pair<String, Boolean>> {
        val allOk = results.isNotEmpty() && results.all { it.ok }
        val list = ArrayList<Pair<String, Boolean>>()
        if (allOk || answer == null) for (r in results) list += r.message to !r.ok
        if (answer != null) list += answer to false
        return list
    }

    // --- chat history ---------------------------------------------------------------------------

    /**
     * Saves a round that went to the model (local commands are not kept), in the background: one
     * transaction, after the answer. The question is skipped if it looks like a password or a card
     * number (the memory refuses those too).
     */
    private fun record(userText: String, stamped: String, shown: List<Pair<String, Boolean>>) {
        val notes = pendingNotes.toList()
        pendingNotes.clear()
        if (!prefs.chatHistory || shown.isEmpty() || stamped.isEmpty() || MemoryParser.looksSecret(userText)) return
        val provider = prefs.provider
        val model = prefs.model(provider)
        val keep = prefs.chatKeep
        val session = agent.ensureSession()
        val rows = ArrayList<ChatHistoryStore.Row>()
        for (n in notes) rows += ChatHistoryStore.Row(ChatHistoryStore.NOTE, n)
        rows += ChatHistoryStore.Row(ChatHistoryStore.USER, userText, stamp = stamped)
        for ((t, error) in shown) rows += ChatHistoryStore.Row(ChatHistoryStore.ASSISTANT, t, error = error)
        val app = context.applicationContext
        // not the panel's scope: it may close right after the answer
        AppScope.launch(SAVE) {
            runCatching { ChatHistoryStore.get(app).saveRound(session, MemoryParser.short(userText, 40), provider.label, model, rows, keep) }
                .onFailure { Log.w(TAG, "chat history not saved", it) }
        }
    }

    private fun locked() = MicCutoff.locked(context)

    /** the history button (not on the lock screen: anyone could read it there), "new chat" with a chat */
    private fun updateButtons() {
        historyButton.visibility = if (historyMode || (prefs.chatHistory && !locked())) View.VISIBLE else View.GONE
        newChat.visibility = if (!historyMode && messages.childCount > 0) View.VISIBLE else View.GONE
    }

    /** "新对话": the panel and the model start over (what was asked so far stays in the history) */
    private fun startNewChat() {
        if (disposed) return
        if (work?.isActive == true) {
            work?.cancel()
            if (focusRequest != null) abandonAudioFocus()
        }
        extractJob?.cancel()
        autoCloseJob?.cancel()
        agent.clearHistory()
        pendingNotes.clear()
        messages.removeAllViews()
        scroll.visibility = View.GONE
        setStatus(null)
        updateButtons()
        if (keyboardMode && !imeVisible) showKeyboard()
    }

    /** the stored conversations, in the card instead of the chat (no dialog: the session window has no activity) */
    private fun openHistory() {
        if (historyMode || disposed || locked()) return
        autoCloseJob?.cancel()
        if (VoiceInput.isListening) {
            VoiceInput.cancel()
            listeningEnded()
            if (work?.isActive != true) abandonAudioFocus()
        }
        if (imeVisible) hideKeyboard()
        historyMode = true
        scroll.visibility = View.GONE
        statusRow.visibility = View.GONE
        inputRow.visibility = View.GONE
        historyScroll.visibility = View.VISIBLE
        historyScroll.scrollTo(0, 0)
        title.text = "对话历史"
        historyButton.setImageResource(R.drawable.ic_back)
        historyButton.contentDescription = "返回对话"
        historyList.removeAllViews()
        historyLoaded = 0
        updateButtons()
        loadHistoryPage()
    }

    private fun closeHistory() {
        if (!historyMode) return
        historyMode = false
        historyJob?.cancel()
        historyScroll.visibility = View.GONE
        historyList.removeAllViews()
        scroll.visibility = if (messages.childCount > 0) View.VISIBLE else View.GONE
        statusRow.visibility = if (status.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        inputRow.visibility = View.VISIBLE
        historyButton.setImageResource(R.drawable.ic_history)
        historyButton.contentDescription = "对话历史"
        updateTitle()
        updateButtons()
    }

    /** Back: from the history to the chat first. @return handled (the panel stays) */
    fun onBack(): Boolean {
        if (!historyMode) return false
        closeHistory()
        return true
    }

    private fun loadHistoryPage() {
        val app = context.applicationContext
        val offset = historyLoaded
        historyJob?.cancel()
        historyJob = host.scope.launch {
            val page = withContext(Dispatchers.IO) {
                runCatching { ChatHistoryStore.get(app).sessions(HISTORY_PAGE, offset) }.getOrDefault(emptyList())
            }
            if (!historyMode || disposed) return@launch
            historyList.findViewWithTag<View>(MORE_TAG)?.let { historyList.removeView(it) }
            if (offset == 0 && page.isEmpty()) {
                historyList.addView(hintRow("还没有对话记录。问过大模型的对话会保存在这里（只存在手机上）；本地指令、截图和文件内容不保存。"))
                return@launch
            }
            val current = agent.currentSession()
            for (s in page) historyList.addView(sessionRow(s, s.id == current))
            historyLoaded += page.size
            if (page.size == HISTORY_PAGE) {
                historyList.addView(linkRow("更多", MORE_TAG) { loadHistoryPage() })
            }
        }
    }

    private fun sessionRow(s: ChatSession, current: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), 0, dp(8))
            setBackgroundResource(attrRes(android.R.attr.selectableItemBackground))
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(context).apply {
            text = s.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(context).apply {
            text = "${s.whenText()} · ${s.rounds} 轮" + if (current) " · 当前对话" else ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val variant = MaterialColors.getColor(row, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val del = TextView(context).apply {
            text = "删除"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(variant)
            setPadding(dp(12), dp(10), dp(10), dp(10))
        }
        // two taps, no dialog: "删除" → "确认删除"
        var armed = false
        val disarm = Runnable { armed = false; del.text = "删除"; del.setTextColor(variant) }
        del.setOnClickListener {
            if (!armed) {
                armed = true
                del.text = "确认删除"
                del.setTextColor(MaterialColors.getColor(del, androidx.appcompat.R.attr.colorError))
                del.postDelayed(disarm, 3_000)
            } else {
                del.removeCallbacks(disarm)
                deleteSession(s, row)
            }
        }
        row.addView(del)
        row.setOnClickListener { openSession(s) }
        return row
    }

    private fun deleteSession(s: ChatSession, row: View) {
        val app = context.applicationContext
        host.scope.launch {
            withContext(Dispatchers.IO) { runCatching { ChatHistoryStore.get(app).delete(s.id) } }
            if (disposed) return@launch
            historyList.removeView(row)
            historyLoaded = (historyLoaded - 1).coerceAtLeast(0)
            // the conversation going on was deleted: the model forgets it too
            if (s.id == agent.currentSession()) {
                agent.clearHistory()
                pendingNotes.clear()
                messages.removeAllViews()
            }
            if (historyMode && historyList.childCount == 0) {
                historyList.addView(hintRow("没有对话记录了。"))
            }
        }
    }

    /** Shows stored conversation [s] in the chat and continues it from there; nothing starts by itself. */
    private fun openSession(s: ChatSession) {
        if (work?.isActive == true) {
            Toast.makeText(context, "等这次回答完再打开", Toast.LENGTH_SHORT).show()
            return
        }
        val app = context.applicationContext
        sessionJob?.cancel()
        sessionJob = host.scope.launch {
            val store = ChatHistoryStore.get(app)
            val loaded = withContext(Dispatchers.IO) {
                runCatching { store.messages(s.id, null, SESSION_PAGE) to store.rounds(s.id, Agent.RESTORE_ROUNDS) }.getOrNull()
            }
            if (disposed) return@launch
            if (loaded == null || loaded.first.isEmpty()) {
                Toast.makeText(context, "读不到这段对话", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val (msgs, rounds) = loaded
            agent.continueSession(s.id, rounds)
            pendingNotes.clear()
            extractJob?.cancel()
            messages.removeAllViews()
            closeHistory()
            if (msgs.size == SESSION_PAGE) messages.addView(earlierRow(s.id, msgs.first().id))
            for (m in msgs) storedBubble(m, messages.childCount)
            scroll.visibility = View.VISIBLE
            updateButtons()
            messages.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    /** "更早的消息" above a stored conversation: the page before message [before] */
    private fun earlierRow(session: Long, before: Long): View = linkRow("更早的消息", EARLIER_TAG) {
        val app = context.applicationContext
        sessionJob?.cancel()
        sessionJob = host.scope.launch {
            val older = withContext(Dispatchers.IO) {
                runCatching { ChatHistoryStore.get(app).messages(session, before, SESSION_PAGE) }.getOrDefault(emptyList())
            }
            if (disposed) return@launch
            val header = messages.findViewWithTag<View>(EARLIER_TAG) ?: return@launch
            val oldHeight = messages.height
            messages.removeView(header)
            var at = 0
            if (older.size == SESSION_PAGE) messages.addView(earlierRow(session, older.first().id), at++)
            for (m in older) storedBubble(m, at++)
            // keep what was on screen where it was
            messages.post { scroll.scrollBy(0, messages.height - oldHeight) }
        }
    }

    private fun storedBubble(m: ChatMessage, index: Int) {
        val (tv, lp) = bubble(m.text, user = m.role != ChatHistoryStore.ASSISTANT, error = m.error)
        messages.addView(tv, index, lp)
    }

    private fun linkRow(text: String, tag: String, onClick: () -> Unit): View = TextView(context).apply {
        this.text = text
        this.tag = tag
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
        setPadding(dp(8), dp(10), dp(8), dp(10))
        setBackgroundResource(attrRes(android.R.attr.selectableItemBackground))
        setOnClickListener { onClick() }
    }

    private fun hintRow(text: String): View = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setLineSpacing(0f, 1.15f)
        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        setPadding(dp(4), dp(12), dp(4), dp(12))
    }

    private fun attrRes(attr: Int): Int {
        val tv = TypedValue()
        context.theme.resolveAttribute(attr, tv, true)
        return tv.resourceId
    }

    private fun scheduleClose(ms: Long) {
        autoCloseJob?.cancel()
        autoCloseJob = host.scope.launch {
            delay(ms)
            if (input.text.isNullOrBlank()) host.close()
        }
    }

    private fun online(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // --- views ----------------------------------------------------------------------------------

    private fun updateTitle() {
        val p = prefs.provider
        title.text = "助手 · ${p.label} ${prefs.model(p)}"
    }

    private fun setStatus(text: String?) {
        statusRow.visibility = if (text == null || historyMode) View.GONE else View.VISIBLE
        status.text = text.orEmpty()
    }

    private fun addBubble(text: String, user: Boolean = false, error: Boolean = false) {
        if (disposed) return
        if (!historyMode) scroll.visibility = View.VISIBLE
        val (tv, lp) = bubble(text, user, error)
        messages.addView(tv, lp)
        // a long conversation (a stored one continued) drops its oldest bubbles first
        while (messages.childCount > MAX_BUBBLES) messages.removeViewAt(0)
        updateButtons()
        messages.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(text: String, user: Boolean, error: Boolean): Pair<TextView, LinearLayout.LayoutParams> {
        val tv = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (user) 15f else 16f)
            setLineSpacing(0f, 1.15f)
            val color = when {
                error -> MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError)
                user -> MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimaryContainer)
                else -> MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
            }
            setTextColor(color)
            if (user) {
                setBackgroundResource(R.drawable.bubble_user)
                setPadding(dp(14), dp(8), dp(14), dp(8))
            } else {
                setTextIsSelectable(true)
                setPadding(dp(2), dp(6), dp(2), dp(6))
            }
        }
        // a selectable reply takes the touch itself (long press to select): a plain tap on it puts
        // the keyboard away like a tap beside it
        if (!user) onPlainTap(tv) { onConversationTap() }
        val lp = LinearLayout.LayoutParams(
            if (user) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = if (user) Gravity.END else Gravity.START
            topMargin = dp(6)
            if (user) marginStart = dp(48)
        }
        return tv to lp
    }

    private fun applyScrollMax() {
        fit(scroll, messages)
        fit(historyScroll, historyList)
    }

    private fun fit(sv: ScrollView, content: View) {
        val want = if (content.height > maxScrollPx) maxScrollPx else ViewGroup.LayoutParams.WRAP_CONTENT
        val lp = sv.layoutParams
        if (lp.height != want) {
            lp.height = want
            sv.post { sv.layoutParams = lp }
        }
    }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "Panel"
        private const val IDLE_STOP_MS = 8_000
        private const val MIC_STEPS = 4
        /** conversations listed per page in the history */
        private const val HISTORY_PAGE = 30
        /** messages of a stored conversation shown per page */
        private const val SESSION_PAGE = 30
        /** bubbles kept in the chat; the oldest go first */
        private const val MAX_BUBBLES = 120
        private const val MORE_TAG = "more"
        private const val EARLIER_TAG = "earlier"
        /** chat history writes, one after another in the order the rounds finished */
        private val SAVE = Dispatchers.IO.limitedParallelism(1)
        /** quiet time after a sentence that is a complete phone command (handled locally) */
        private const val COMMAND_SEND_DELAY_MS = 300L
        /** a sentence is being recognized but its result doesn't come: send what we have */
        private const val PARTIAL_STALE_MS = 2_500L
        /** microphone level (0..1, see VoiceInput) that counts as someone talking */
        private const val LOUD_LEVEL = 0.25f
        /** talking that isn't recognized as speech holds the send back at most this long */
        private const val LOUD_HOLD_MAX_MS = 2_000L
        /** a screen looked at longer ago than this is not reused for a new showing of the panel */
        private const val SCREEN_REUSE_MS = 120_000L
    }
}
