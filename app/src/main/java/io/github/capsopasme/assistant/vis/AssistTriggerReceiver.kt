package io.github.capsopasme.assistant.vis

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import io.github.capsopasme.assistant.ocr.OcrLauncher
import io.github.capsopasme.assistant.util.Prefs

/**
 * Sent by statusbar_dt2s for the gesture line at the bottom, through `cmd activity broadcast` as
 * root: a long press opens the assistant, a double tap an idea note. Protected by a signature
 * permission: root is exempt, no other app can send it. Both open like the power key does (the
 * session window, drawn over any app, no activity start). The module gives the haptic.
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
        if (!(if (note) prefs.gestureNote else prefs.gestureNav)) return
        // the lock screen has its own way in (the power key); a stray touch there must not open it
        if (ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return
        // already open (panel, OCR or the screenshot editor): leave it as it is
        if (AssistSession.active != null) return
        val vis = AssistVoiceService.instance
        if (vis == null) {
            Toast.makeText(ctx, "「助手」不是默认数字助理，无法唤起", Toast.LENGTH_SHORT).show()
            return
        }
        val args = Bundle()
        if (note) args.putString(OcrLauncher.EXTRA_MODE, MODE_NOTE)
        vis.showSession(args, 0)
    }

    companion object {
        const val ACTION = "io.github.capsopasme.assistant.action.ASSIST"
        const val ACTION_NOTE = "io.github.capsopasme.assistant.action.NOTE"
        const val MODE_NOTE = "note"
    }
}
