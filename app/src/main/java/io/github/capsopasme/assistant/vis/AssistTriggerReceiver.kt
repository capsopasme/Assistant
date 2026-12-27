package io.github.capsopasme.assistant.vis

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import io.github.capsopasme.assistant.ocr.OcrLauncher
import io.github.capsopasme.assistant.system.AssistantSetup
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Marks
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.launch

/**
 * Sent by statusbar_dt2s for the gesture line at the bottom, through `cmd activity broadcast` as
 * root: a long press opens the assistant, a double tap an idea note. Protected by a signature
 * permission: root is exempt, no other app can send it. Both open like the power key does (the
 * session window, drawn over any app, no activity start). The module gives the haptic.
 *
 * What became of the last gesture is written down ([Marks.GESTURE], shown in the diagnostics):
 * nothing there means the module never sent one, anything else says why nothing opened.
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
            bound = AssistVoiceService.instance != null,
        )
        if (session?.onScreen == false) {
            Log.w(TAG, "a session that is not on screen was still taken for open")
            AssistSession.forget(session)
        }
        when (step) {
            Step.SHOW -> done(ctx, note, show(note))
            Step.REBIND -> {
                done(ctx, note, "助手服务没有连上，正在重连")
                // not goAsync(): root commands can outlast a foreground broadcast's ten seconds
                AppScope.launch {
                    val result = if (AssistantSetup.rebind(ctx, "手势唤起")) show(note) else "助手服务连不上"
                    done(ctx, note, result)
                    if (result != SHOWN) Toast.makeText(ctx, "助手没有连上系统，请在设置里点「一键配置」", Toast.LENGTH_LONG).show()
                }
            }
            else -> done(ctx, note, step.why)
        }
    }

    private fun show(note: Boolean): String {
        val vis = AssistVoiceService.instance ?: return "助手服务断开了"
        val args = Bundle()
        if (note) args.putString(OcrLauncher.EXTRA_MODE, MODE_NOTE)
        return try {
            vis.showSession(args, 0)
            SHOWN
        } catch (e: Exception) {
            Log.w(TAG, "showSession failed", e)
            "系统拒绝打开：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun done(ctx: Context, note: Boolean, result: String) {
        Log.i(TAG, "${if (note) "note" else "assist"}: $result")
        Marks.write(ctx, Marks.GESTURE)
        Marks.writeText(ctx, Marks.GESTURE, "${if (note) "双击" else "长按"} → $result")
    }

    enum class Step(val why: String) {
        SHOW(""),
        /** the system has not connected (or lost) the assistant service */
        REBIND(""),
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
        private const val SHOWN = "已唤起"

        fun decide(enabled: Boolean, locked: Boolean, open: Boolean, bound: Boolean): Step = when {
            !enabled -> Step.OFF
            locked -> Step.LOCKED
            open -> Step.ALREADY_OPEN
            !bound -> Step.REBIND
            else -> Step.SHOW
        }
    }
}
