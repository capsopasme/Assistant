package io.github.capsopasme.assistant.vis

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import io.github.capsopasme.assistant.util.Prefs

/**
 * Sent by statusbar_dt2s on a long press of the gesture line at the bottom, through
 * `cmd activity broadcast` as root. Protected by a signature permission: root is exempt, no other
 * app can send it. Opens the assistant exactly like the power key does (the session window, drawn
 * over any app, no activity start).
 */
class AssistTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val ctx = context.applicationContext
        if (!Prefs.get(ctx).gestureNav) return
        // the lock screen has its own way in (the power key); a stray touch there must not open it
        if (ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return
        // already open (panel, OCR or the screenshot editor): leave it as it is
        if (AssistSession.active != null) return
        val vis = AssistVoiceService.instance
        if (vis == null) {
            Toast.makeText(ctx, "「助手」不是默认数字助理，无法唤起", Toast.LENGTH_SHORT).show()
            return
        }
        vis.showSession(Bundle(), 0)
    }

    companion object {
        const val ACTION = "io.github.capsopasme.assistant.action.ASSIST"
    }
}
