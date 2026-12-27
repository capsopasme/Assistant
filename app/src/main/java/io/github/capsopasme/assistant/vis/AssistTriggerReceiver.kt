package io.github.capsopasme.assistant.vis

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import io.github.capsopasme.assistant.ocr.OcrLauncher
import io.github.capsopasme.assistant.system.AssistantSetup
import io.github.capsopasme.assistant.system.KeepAliveService
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Marks
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Sent by statusbar_dt2s for the gesture line at the bottom, through `cmd activity broadcast` as
 * root: a long press opens the assistant, a double tap an idea note. Protected by a signature
 * permission: root is exempt, no other app can send it. Both open like the power key does (the
 * session window, drawn over any app, no activity start). The module gives the haptic.
 *
 * What became of the last gestures is written down ([GestureLog], shown in the diagnostics): a
 * gesture missing there was never sent by the module, anything else says why nothing opened.
 */
class AssistTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val note = when (intent.action) {
            ACTION -> false
            ACTION_NOTE -> true
            else -> return
        }
        val ctx = context.applicationContext
        val prefs = Prefs.get(ctx)
        val session = AssistSession.active
        val step = decide(
            enabled = if (note) prefs.gestureNote else prefs.gestureNav,
            locked = ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true,
            open = session?.onScreen == true,
        )
        if (session?.onScreen == false) {
            Log.w(TAG, "a session that is not on screen was still taken for open")
            AssistSession.forget(session)
        }
        val entry = GestureLog.Entry(ctx, note)
        if (step != Step.SHOW) {
            entry.write(step.why)
            return
        }
        // written before anything is tried: should the process end here, the gesture did arrive
        entry.write("收到了，没有打开完")
        // not goAsync(): the module's `cmd activity broadcast` waits for the end of this broadcast,
        // and its next gesture would wait with it
        AppScope.launch { entry.write(Summon.open(ctx, note)) }
    }

    enum class Step(val why: String) {
        SHOW(""),
        OFF("设置里关着"),
        /** the lock screen has its own way in (the power key); a stray touch there must not open it */
        LOCKED("锁屏时不响应"),
        /** panel, OCR or the screenshot editor: left as it is */
        ALREADY_OPEN("助手已经开着"),
    }

    companion object {
        private const val TAG = "AssistTrigger"
        const val ACTION = "io.github.capsopasme.assistant.action.ASSIST"
        const val ACTION_NOTE = "io.github.capsopasme.assistant.action.NOTE"
        const val MODE_NOTE = "note"

        fun decide(enabled: Boolean, locked: Boolean, open: Boolean): Step = when {
            !enabled -> Step.OFF
            locked -> Step.LOCKED
            open -> Step.ALREADY_OPEN
            else -> Step.SHOW
        }
    }
}

/**
 * Opens the session window for a gesture and sees to it that it really opens. Three things can be
 * wrong after an app update, a cold start or a force stop, none of which says so by itself: the
 * system has not connected the assistant service yet, it has lost it for good, or it takes the
 * request and shows nothing. Each is repaired once, at the moment someone asks for the assistant.
 */
internal object Summon {
    private const val TAG = "AssistTrigger"
    /** the process was started for this very gesture: the system usually connects the service at once */
    private const val COLD_START_MS = 1_500L
    /** from the request to the window; it takes a few frames, more when the service starts cold */
    private const val SHOW_MS = 3_000L

    private var busy = false

    /** @return what came of it, for the diagnostics. Main thread. */
    suspend fun open(ctx: Context, note: Boolean): String {
        // a second gesture while the first is being repaired: one window is enough
        if (busy) return "上一次还在处理"
        busy = true
        try {
            var how = ""
            if (AssistVoiceService.instance == null) {
                // after a force stop nothing else brings this back, and without it the process is frozen again
                KeepAliveService.sync(ctx)
                how = if (AssistantSetup.awaitBound(COLD_START_MS)) "（等系统连上服务后）" else {
                    if (!AssistantSetup.rebind(ctx, "手势唤起")) return failed(ctx, "助手服务连不上")
                    "（重连服务后）"
                }
            }
            if (show(note)) return "已唤起$how"
            if (locked(ctx)) return "打开时锁屏了"
            // connected as far as this process knows, but nothing came up: start over with a new connection
            Log.w(TAG, "the system did not open the window")
            if (how != "（重连服务后）" && AssistantSetup.rebind(ctx, "手势唤起后没有打开", force = true) && show(note)) return "已唤起（第一次系统没有打开，重连后）"
            return failed(ctx, "系统没有打开助手窗口")
        } finally {
            busy = false
        }
    }

    private suspend fun show(note: Boolean): Boolean {
        val vis = AssistVoiceService.instance ?: return false
        val args = Bundle()
        if (note) args.putString(OcrLauncher.EXTRA_MODE, AssistTriggerReceiver.MODE_NOTE)
        val asked = SystemClock.elapsedRealtime()
        try {
            vis.showSession(args, 0)
        } catch (e: Exception) {
            Log.w(TAG, "showSession failed", e)
            return false
        }
        var again = false
        while (AssistSession.lastShownAt < asked) {
            val waited = SystemClock.elapsedRealtime() - asked
            if (waited > SHOW_MS) return false
            // the request met a window that was just closing: that one is gone by now
            if (waited > SHOW_MS / 2 && !again) {
                again = true
                runCatching { vis.showSession(args, 0) }
            }
            delay(50)
        }
        return true
    }

    private fun locked(ctx: Context) = ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun failed(ctx: Context, why: String): String {
        Toast.makeText(ctx, "$why，请在助手的设置里点「一键配置」", Toast.LENGTH_LONG).show()
        return "✗ $why"
    }
}

/** The last few gestures and what came of them, newest first: a failure is still there after it works again. */
internal object GestureLog {
    private const val KEEP = 8

    class Entry(private val ctx: Context, note: Boolean) {
        private val head = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date()) + (if (note) " 双击" else " 长按") +
            ((SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000).let { if (it < 60) "（进程启动 $it 秒）" else "" } + " → "

        /** Writes the outcome; a later one for the same gesture takes its place. */
        fun write(result: String) {
            Log.i("AssistTrigger", head + result)
            Marks.writeText(ctx, Marks.GESTURE, put(Marks.readText(ctx, Marks.GESTURE), head, result))
        }
    }

    fun put(old: String, head: String, result: String): String =
        (listOf(head + result) + old.lines().filter { it.isNotBlank() && !it.startsWith(head) }).take(KEEP).joinToString("\n")
}
