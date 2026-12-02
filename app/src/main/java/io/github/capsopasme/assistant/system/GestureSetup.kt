package io.github.capsopasme.assistant.system

import android.content.Context
import android.util.Log
import io.github.capsopasme.assistant.util.Prefs

/**
 * The three-finger swipe up belongs to the masked screenshot (statusbar_dt2s sends it here).
 * HyperOS has its own action for that gesture (system setting three_gesture_up, launch_ai_memory
 * on the Xiaomi 13, with no entry in Settings to change it): set to "none" while ours is on, the
 * original kept in a backup and put back when ours is switched off. Three fingers down
 * (screenshot) and three-finger long press (partial screenshot) stay as they are.
 */
object GestureSetup {
    private const val TAG = "GestureSetup"
    private const val KEY = "three_gesture_up"
    private const val NONE = "none"
    private const val BACKUP = "/data/adb/assistant/three_gesture_up.bak"

    suspend fun sync(context: Context) {
        val on = Prefs.get(context).gestureShot
        if (RootShell.lastAvailable == false) return
        val cur = RootShell.run("settings get system $KEY", 5_000)
        if (cur.code == -1) return
        val value = cur.out.trim().lines().lastOrNull()?.trim().orEmpty()
        if (on) {
            if (value == NONE) return
            // the first original is the one to keep (a later run must not back up "none")
            RootShell.run(
                "mkdir -p /data/adb/assistant && { [ -f $BACKUP ] || printf '%s' ${RootShell.q(value)} > $BACKUP; } && " +
                    "settings put system $KEY $NONE",
                5_000,
            )
            Log.i(TAG, "three_gesture_up: $value -> none")
        } else {
            if (value != NONE) return
            val bak = RootShell.run("cat $BACKUP 2>/dev/null", 5_000).out.trim()
            val restore = when {
                bak.isEmpty() || bak == NONE -> null
                bak == "null" -> "settings delete system $KEY"
                else -> "settings put system $KEY ${RootShell.q(bak)}"
            }
            RootShell.run((restore?.let { "$it; " } ?: "") + "rm -f $BACKUP", 5_000)
            Log.i(TAG, "three_gesture_up: none -> ${bak.ifEmpty { "(no backup, left as none)" }}")
        }
    }
}
