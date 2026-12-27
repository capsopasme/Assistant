package io.github.capsopasme.assistant.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import kotlin.math.sqrt

/**
 * Dictation through the offline recognizer of Audio Input (capsopasme/audio_input), without its
 * keyboard: this app records the microphone and streams 16 kHz PCM to Audio Input's
 * RecognizerBridgeService, which recognizes with the model chosen in Audio Input's settings.
 *
 * The binding is reference-counted ([retain] / [release]). While anything holds it, Audio Input's
 * recognizer process stays alive with its model loaded, so speaking doesn't wait for a reload.
 * [setResident] keeps it held for good (from the keep-alive service).
 *
 * Live captions use a second, low-priority channel over the same bridge ([startCaption]): their
 * audio comes from the root capture, and they give way to dictation, the panel's here and the
 * keyboard's in Audio Input, resuming by themselves once it is over.
 *
 * Main thread only; callbacks arrive on the main thread.
 */
object VoiceInput {
    private const val TAG = "VoiceInput"
    const val AUDIO_INPUT_PKG = "io.github.capsopasme.audioinput"
    private val BRIDGE = ComponentName(AUDIO_INPUT_PKG, "$AUDIO_INPUT_PKG.asr.RecognizerBridgeService")

    // message protocol, shared with Audio Input (asr/VoiceProtocol.kt)
    private const val MSG_START = 1
    private const val MSG_AUDIO = 2
    private const val MSG_STOP = 3
    private const val MSG_CANCEL = 4
    private const val MSG_PRELOAD = 6
    private const val EVT_LOADING = 101
    private const val EVT_READY = 102
    private const val EVT_PARTIAL = 103
    private const val EVT_FINAL = 104
    private const val EVT_ERROR = 105
    private const val EVT_DONE = 106
    private const val EVT_PREEMPT_ENDED = 108
    private const val KEY_PARTIAL = "partial"
    private const val KEY_IDLE_STOP_MS = "idle_stop_ms"
    private const val KEY_AUTO_STOPPED = "auto_stopped"
    private const val KEY_PCM16 = "pcm16"
    private const val KEY_TEXT = "text"
    private const val KEY_MESSAGE = "message"
    private const val KEY_LOW_PRIORITY = "low_priority"
    private const val KEY_MAX_SEGMENT_MS = "max_segment_ms"
    private const val KEY_LANG = "lang"
    private const val KEY_EVENT = "event"
    private const val KEY_REASON = "reason"
    private const val KEY_LANGUAGE = "language"
    private const val REASON_PREEMPTED = "preempted"

    private const val SAMPLE_RATE = 16000
    private const val CHUNK = SAMPLE_RATE / 10 // 100 ms
    private const val MAX_PENDING = 300

    interface Listener {
        fun onLoading() {}
        fun onListening() {}
        /** 0..1, about ten times a second */
        fun onLevel(level: Float) {}
        fun onPartial(text: String) {}
        fun onFinal(text: String) {}
        /** @param autoStopped nobody spoke for a while */
        fun onDone(autoStopped: Boolean) {}
        fun onError(message: String) {}
    }

    /** the live captions' channel ([startCaption]) */
    interface CaptionListener {
        fun onListening() {}
        fun onPartial(text: String) {}
        /** [lang] / [event]: what SenseVoice detected, "" if the recognizer doesn't tell */
        fun onFinal(text: String, lang: String, event: String) {}
        /** dictation (the panel's or the keyboard's) took over: stop feeding audio for now */
        fun onPaused() {}
        /** that dictation is over: start the caption session again */
        fun onResumable() {}
        /** the session ended for another reason */
        fun onError(message: String) {}
    }

    /** [Listener.onError]: exact silence for two seconds */
    const val NO_SOUND = "麦克风没有声音（被通话占用或被系统静音）"
    private const val MIC_CUT_OFF = "麦克风已断开"

    enum class Availability { OK, NOT_INSTALLED, TOO_OLD }

    fun availability(context: Context): Availability {
        val pm = context.packageManager
        val installed = runCatching { pm.getPackageInfo(AUDIO_INPUT_PKG, 0); true }.getOrDefault(false)
        if (!installed) return Availability.NOT_INSTALLED
        val hasBridge = pm.resolveService(Intent().setComponent(BRIDGE), 0) != null
        return if (hasBridge) Availability.OK else Availability.TOO_OLD
    }

    fun hasMicPermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var refs = 0
    private var resident = false
    private var bound = false
    private var service: Messenger? = null
    private val pending = ArrayDeque<Message>()

    private var listener: Listener? = null
    private var sessionId = 0
    private var nextId = 1
    private var recorder: Recorder? = null

    private var captionListener: CaptionListener? = null
    private var captionId = 0
    /** the captions gave way to the panel's dictation / to the keyboard's */
    private var captionWaitsForPanel = false
    private var captionWaitsForKeyboard = false

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg -> handleEvent(msg); true })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
            service = Messenger(binder)
            while (pending.isNotEmpty()) send(pending.removeFirst())
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            pending.clear()
            if (sessionId != 0) failSession("语音识别服务断开了")
            // also while the captions wait for the keyboard: the "keyboard is done" message would
            // have come over this connection and is lost with it
            if (captionId != 0 || captionWaitsForKeyboard) failCaption("语音识别服务断开了")
            // the system rebinds by itself while the binding exists
        }

        override fun onBindingDied(name: ComponentName?) {
            // the package was updated or removed: bind afresh
            unbindNow()
            if (refs > 0) bind()
        }
    }

    private val unbindLater = Runnable { if (refs == 0) unbindNow() }

    /** Starts / keeps the binding. */
    fun retain(context: Context) {
        appContext = context.applicationContext
        refs++
        main.removeCallbacks(unbindLater)
        bind()
    }

    /** Drops a [retain]; the binding goes [delayMs] after the last one is released. */
    fun release(delayMs: Long = 0) {
        if (refs == 0) return
        refs--
        if (refs == 0) {
            main.removeCallbacks(unbindLater)
            if (delayMs <= 0) unbindNow() else main.postDelayed(unbindLater, delayMs)
        }
    }

    /** Keeps the model loaded for good (or stops doing so). */
    fun setResident(context: Context, on: Boolean) {
        if (on == resident) return
        resident = on
        if (on) {
            if (availability(context) != Availability.OK) { resident = false; return }
            retain(context)
            preload()
        } else {
            release()
        }
    }

    /** Loads the model now, so the first sentence doesn't wait for it. */
    fun preload() {
        if (!bound || sessionId != 0) return
        enqueue(Message.obtain(null, MSG_PRELOAD, 0, 0).apply { data = Bundle() })
    }

    private fun bind() {
        if (bound) return
        val ctx = appContext ?: return
        bound = try {
            ctx.bindService(Intent().setComponent(BRIDGE), connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        } catch (e: SecurityException) {
            false
        }
        if (!bound) runCatching { ctx.unbindService(connection) }
    }

    private fun unbindNow() {
        if (!bound) return
        if (sessionId != 0) cancel()
        // as in onServiceDisconnected: a "keyboard done" can't come any more
        if (captionId != 0 || captionWaitsForKeyboard) failCaption("语音识别服务断开了")
        runCatching { appContext?.unbindService(connection) }
        bound = false
        service = null
        pending.clear()
    }

    val isListening get() = sessionId != 0

    /**
     * Starts listening. The caller has checked [availability] and the microphone permission.
     * @param idleStopMs end the session when nobody speaks for this long
     */
    fun start(context: Context, listener: Listener, idleStopMs: Int): Boolean {
        if (sessionId != 0) cancel()
        appContext = context.applicationContext
        if (!bound) bind()
        if (!bound) {
            listener.onError("连不上离线语音输入")
            return false
        }
        pauseCaptionForPanel()
        this.listener = listener
        val id = nextId++.also { if (nextId == 0) nextId = 1 }
        sessionId = id
        enqueue(Message.obtain(null, MSG_START, id, 0).apply {
            data = Bundle().apply {
                putBoolean(KEY_PARTIAL, true)
                putInt(KEY_IDLE_STOP_MS, idleStopMs)
            }
        })
        val rec = Recorder(id)
        recorder = rec
        if (!rec.start()) {
            failSession("无法打开麦克风（可能正被其他应用使用）")
            return false
        }
        if (MicCutoff.on(context)) watchScreen()
        return true
    }

    /** the microphone cut-off was just switched on: a dictation in progress ends */
    fun onMicBlocked() {
        main.post { if (recorder != null) failSession(MIC_CUT_OFF) }
    }

    // --- microphone cut-off: nothing records once the screen is off -------------------------------

    /**
     * The panel closes by itself when the screen goes off, but how soon is up to the system. While
     * the cut-off is on, this app recording is what holds the microphone open, so it ends at once.
     * Registered only during such a dictation.
     */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // done talking, the last sentence being recognized: the microphone is closed already
            if (recorder != null) failSession(MIC_CUT_OFF)
        }
    }
    private var watching = false

    private fun watchScreen() {
        val ctx = appContext ?: return
        if (watching) return
        watching = true
        ctx.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    private fun unwatchScreen() {
        if (!watching) return
        watching = false
        runCatching { appContext?.unregisterReceiver(screenOff) }
    }

    /** the session is over, however it ended */
    private fun sessionEnded() {
        unwatchScreen()
        panelDictationEnded()
    }

    /** Stops listening; the sentence being spoken is still recognized and delivered. */
    fun stop() {
        val id = sessionId
        if (id == 0) return
        // the recorder posts its last chunk, then MSG_STOP, in order on the main thread
        recorder?.finish { enqueue(Message.obtain(null, MSG_STOP, id, 0).apply { data = Bundle() }) }
            ?: enqueue(Message.obtain(null, MSG_STOP, id, 0).apply { data = Bundle() })
        recorder = null
    }

    /** Stops listening and drops whatever hasn't been recognized yet. */
    fun cancel() {
        val id = sessionId
        if (id == 0) return
        recorder?.abort()
        recorder = null
        enqueue(Message.obtain(null, MSG_CANCEL, id, 0).apply { data = Bundle() })
        sessionId = 0
        listener = null
        sessionEnded()
    }

    private fun failSession(message: String) {
        val l = listener
        recorder?.abort()
        recorder = null
        if (sessionId != 0) enqueue(Message.obtain(null, MSG_CANCEL, sessionId, 0).apply { data = Bundle() })
        sessionId = 0
        listener = null
        sessionEnded()
        l?.onError(message)
    }

    private fun sendAudio(pcm: ShortArray, id: Int) {
        if (id != sessionId) return
        if (service == null && pending.size >= MAX_PENDING) return
        enqueue(Message.obtain(null, MSG_AUDIO, id, 0).apply { data = Bundle().apply { putShortArray(KEY_PCM16, pcm) } })
    }

    private fun enqueue(m: Message) {
        if (service != null) send(m) else if (bound) pending.addLast(m)
    }

    private fun send(m: Message) {
        m.replyTo = incoming
        try {
            service?.send(m)
        } catch (e: RemoteException) {
            Log.w(TAG, "send failed", e)
        }
    }

    private fun handleEvent(msg: Message) {
        if (msg.what == EVT_PREEMPT_ENDED) {
            onKeyboardDone()
            return
        }
        if (msg.arg1 != 0 && msg.arg1 == captionId) {
            handleCaptionEvent(msg)
            return
        }
        if (msg.arg1 == 0 || msg.arg1 != sessionId) return
        val l = listener ?: return
        val d = msg.data
        when (msg.what) {
            EVT_LOADING -> l.onLoading()
            EVT_READY -> l.onListening()
            EVT_PARTIAL -> l.onPartial(d.getString(KEY_TEXT).orEmpty())
            EVT_FINAL -> l.onFinal(d.getString(KEY_TEXT).orEmpty())
            EVT_ERROR -> {
                recorder?.abort()
                recorder = null
                sessionId = 0
                listener = null
                val m = d.getString(KEY_MESSAGE).orEmpty()
                sessionEnded()
                l.onError(if (m == "not allowed") "离线语音输入拒绝了请求" else m.ifBlank { "识别出错" })
            }
            EVT_DONE -> {
                recorder?.abort()
                recorder = null
                sessionId = 0
                listener = null
                sessionEnded()
                l.onDone(d.getBoolean(KEY_AUTO_STOPPED, false))
            }
        }
    }

    // --- live captions ----------------------------------------------------------------------------

    val captionActive get() = captionListener != null

    /**
     * Starts (or resumes) the caption session: low priority, no idle stop, sentences cut after
     * [maxSegmentMs]. Audio goes in with [sendCaptionAudio]. While the panel dictates it only
     * waits ([CaptionListener.onPaused] now, [CaptionListener.onResumable] later). Holds the
     * binding until [stopCaption]. [partial]: whether partial results are wanted (they cost a
     * decode of the whole sentence every half second). The language is always detected: the
     * keyboard's language setting is for what the user says, not for what the phone plays.
     */
    fun startCaption(context: Context, l: CaptionListener, maxSegmentMs: Int, partial: Boolean = true): Boolean {
        appContext = context.applicationContext
        if (captionListener == null) retain(context)
        captionListener = l
        if (!bound) {
            stopCaption()
            l.onError("连不上离线语音输入")
            return false
        }
        if (captionId != 0) enqueue(Message.obtain(null, MSG_CANCEL, captionId, 0).apply { data = Bundle() })
        captionId = 0
        main.removeCallbacks(resumeCaption)
        main.removeCallbacks(keyboardCheck)
        if (sessionId != 0) {
            captionWaitsForPanel = true
            l.onPaused()
            return true
        }
        captionWaitsForPanel = false
        captionWaitsForKeyboard = false
        val id = nextId++.also { if (nextId == 0) nextId = 1 }
        captionId = id
        enqueue(Message.obtain(null, MSG_START, id, 0).apply {
            data = Bundle().apply {
                putBoolean(KEY_PARTIAL, partial)
                putString(KEY_LANGUAGE, "auto")  // older Audio Input versions ignore it
                putInt(KEY_IDLE_STOP_MS, 0)
                putBoolean(KEY_LOW_PRIORITY, true)
                putInt(KEY_MAX_SEGMENT_MS, maxSegmentMs)
            }
        })
        return true
    }

    /** 16 kHz mono PCM from the capture; dropped while the session isn't running */
    fun sendCaptionAudio(pcm: ShortArray) {
        val id = captionId
        if (id == 0) return
        if (service == null && pending.size >= MAX_PENDING) return
        enqueue(Message.obtain(null, MSG_AUDIO, id, 0).apply { data = Bundle().apply { putShortArray(KEY_PCM16, pcm) } })
    }

    /** captions off: ends the session and lets the binding go */
    fun stopCaption() {
        main.removeCallbacks(resumeCaption)
        main.removeCallbacks(keyboardCheck)
        if (captionId != 0) enqueue(Message.obtain(null, MSG_CANCEL, captionId, 0).apply { data = Bundle() })
        captionId = 0
        captionWaitsForPanel = false
        captionWaitsForKeyboard = false
        if (captionListener != null) {
            captionListener = null
            release(5_000)
        }
    }

    private fun handleCaptionEvent(msg: Message) {
        val l = captionListener ?: return
        val d = msg.data
        when (msg.what) {
            EVT_READY -> l.onListening()
            EVT_PARTIAL -> l.onPartial(d.getString(KEY_TEXT).orEmpty())
            EVT_FINAL -> l.onFinal(d.getString(KEY_TEXT).orEmpty(), d.getString(KEY_LANG).orEmpty(), d.getString(KEY_EVENT).orEmpty())
            EVT_ERROR -> {
                captionId = 0
                if (d.getString(KEY_REASON) == REASON_PREEMPTED) {
                    // the keyboard is dictating: Audio Input tells us (EVT_PREEMPT_ENDED) when it's done,
                    // and should that message ever get lost, a new try every so often finds out
                    captionWaitsForKeyboard = true
                    main.removeCallbacks(keyboardCheck)
                    main.postDelayed(keyboardCheck, KEYBOARD_CHECK_MS)
                    l.onPaused()
                } else {
                    val m = d.getString(KEY_MESSAGE).orEmpty()
                    l.onError(if (m == "not allowed") "离线语音输入拒绝了请求" else m.ifBlank { "识别出错" })
                }
            }
            EVT_DONE -> {
                captionId = 0
                l.onError("字幕识别结束了")
            }
        }
    }

    private fun failCaption(message: String) {
        captionId = 0
        captionWaitsForKeyboard = false
        main.removeCallbacks(keyboardCheck)
        captionListener?.onError(message)
    }

    /** the panel starts dictating: the caption session makes room (the bridge serves one at a time) */
    private fun pauseCaptionForPanel() {
        main.removeCallbacks(resumeCaption)
        main.removeCallbacks(keyboardCheck)
        // Audio Input forgets that the captions gave way to the keyboard when the panel starts a
        // session, so no "keyboard done" will come: after the panel the captions simply try again
        // (still dictating, the keyboard makes them wait once more)
        captionWaitsForKeyboard = false
        val l = captionListener ?: return
        if (captionId != 0) {
            enqueue(Message.obtain(null, MSG_CANCEL, captionId, 0).apply { data = Bundle() })
            captionId = 0
        }
        if (!captionWaitsForPanel) {
            captionWaitsForPanel = true
            l.onPaused()
        }
    }

    private fun panelDictationEnded() {
        if (!captionWaitsForPanel) return
        main.removeCallbacks(resumeCaption)
        main.postDelayed(resumeCaption, CAPTION_RESUME_DELAY_MS)
    }

    private val resumeCaption = Runnable {
        if (sessionId != 0 || !captionWaitsForPanel) return@Runnable
        captionWaitsForPanel = false
        if (!captionWaitsForKeyboard) captionListener?.onResumable()
    }

    private fun onKeyboardDone() {
        if (!captionWaitsForKeyboard) return
        captionWaitsForKeyboard = false
        main.removeCallbacks(keyboardCheck)
        if (captionId == 0 && !captionWaitsForPanel) captionListener?.onResumable()
    }

    /** still waiting for the keyboard after a long while: try again (it answers "wait" if still busy) */
    private val keyboardCheck = Runnable {
        if (captionWaitsForKeyboard && captionId == 0 && sessionId == 0 && !captionWaitsForPanel) {
            captionWaitsForKeyboard = false
            captionListener?.onResumable()
        }
    }

    /** the panel often listens again right away (a follow-up question): don't restart in between */
    private const val CAPTION_RESUME_DELAY_MS = 1_500L
    private const val KEYBOARD_CHECK_MS = 30_000L

    /** Microphone capture on its own thread; chunks are handed to the main thread in order. */
    private class Recorder(private val id: Int) {
        @Volatile private var running = true
        @Volatile private var onFinished: (() -> Unit)? = null
        private var thread: Thread? = null

        @SuppressLint("MissingPermission")
        fun start(): Boolean {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return false
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 2 * 4),
                )
            } catch (e: Exception) {
                return false
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return false
            }
            try {
                record.startRecording()
            } catch (e: Exception) {
                record.release()
                return false
            }
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                record.release()
                return false
            }
            thread = Thread({ loop(record) }, "voice-capture").apply { start() }
            return true
        }

        private fun loop(record: AudioRecord) {
            var silentSamples = 0
            var anySound = false
            try {
                while (running) {
                    val buf = ShortArray(CHUNK)
                    var filled = 0
                    while (filled < CHUNK && running) {
                        val n = record.read(buf, filled, CHUNK - filled)
                        if (n < 0) throw IllegalStateException("read error $n")
                        filled += n
                    }
                    if (filled == 0) break
                    val chunk = if (filled == CHUNK) buf else buf.copyOf(filled)
                    var sum = 0.0
                    var nonZero = false
                    for (s in chunk) {
                        sum += s.toDouble() * s
                        if (s.toInt() != 0) nonZero = true
                    }
                    if (nonZero) anySound = true else silentSamples += chunk.size
                    val rms = sqrt(sum / chunk.size) / 32768.0
                    val level = (rms * 12).coerceIn(0.0, 1.0).toFloat()
                    main.post {
                        sendAudio(chunk, id)
                        if (id == sessionId) listener?.onLevel(level)
                    }
                    // exact zeros for 2 s: the microphone is muted by the privacy toggle or held by a call
                    if (!anySound && silentSamples >= SAMPLE_RATE * 2) {
                        main.post { if (id == sessionId) failSession(NO_SOUND) }
                        running = false
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "capture failed", e)
                main.post { if (id == sessionId) failSession("录音中断：${e.message ?: "未知错误"}") }
            } finally {
                runCatching { record.stop() }
                record.release()
                onFinished?.let { done -> main.post(done) }
            }
        }

        /** Ends capture; [then] runs on the main thread after the last chunk was handed over. */
        fun finish(then: () -> Unit) {
            onFinished = then
            running = false
        }

        fun abort() {
            onFinished = null
            running = false
        }
    }
}
