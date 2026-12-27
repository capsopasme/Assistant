package io.github.capsopasme.assistant.voice

import android.app.KeyguardManager
import android.content.Context
import io.github.capsopasme.assistant.privacy.PrivacyGuard
import io.github.capsopasme.assistant.privacy.Shield
import io.github.capsopasme.assistant.record.RecCtl
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Dictation while the microphone cut-off is on.
 *
 * Nothing is switched here: the recctl module opens the microphone when it sees this app record
 * (MIC_IME_APPS, module v1.1.3) and closes it a second after the recording ends. So "only while
 * listening" follows from [VoiceInput] recording only while it listens, and an app that crashed
 * can't leave the microphone open. What the module does not know about is the lock screen: that
 * nothing records there during the cut-off is decided here, and by [VoiceInput] when the screen
 * goes off in the middle.
 */
object MicCutoff {
    enum class Refusal(val message: String) {
        LOCKED("锁屏时麦克风保持断开，先打字吧"),
        /** a module before v1.1.3, one whose old daemon still runs, or the app was taken off the list */
        NOT_LET_THROUGH("麦克风断流中，录音模块还没有放行助手，先打字吧。需要模块 v1.1.3 以上（更新后完整重启）；自己改过 MIC_IME_APPS 的话，把助手加进去"),
        /** recorded, but nothing except silence came in */
        SILENT("麦克风断流中，没有收到声音，先打字吧。可能正在通话，或录音模块没有放行助手"),
    }

    /** The first check needs a root shell; don't hold up the panel for it (see [refusal]). */
    private const val CHECK_MS = 800L

    fun on(context: Context) = PrivacyGuard.wanted(context, Shield.MIC)

    /**
     * Why dictation must not start now; null = go ahead. Asks the module only until it has said
     * yes once. When it can't be asked in time, dictation is tried: the module decides anyway, and
     * silence ends it after two seconds ([silent]).
     */
    suspend fun refusal(context: Context): Refusal? {
        if (!on(context)) return null
        if (locked(context)) return Refusal.LOCKED
        if (RecCtl.dictationKnownAllowed) return null
        val app = context.applicationContext
        // on the app's scope: root commands can't be interrupted, and a late yes is still of use
        val asked = AppScope.async { RecCtl.dictationAllowed(app.packageName) }
        val allowed = withTimeoutOrNull(CHECK_MS) { asked.await() }
        // time has passed: look again
        return decide(on(context), locked(context), allowed)
    }

    /** [allowed]: null = the module could not be asked */
    fun decide(cutOff: Boolean, locked: Boolean, allowed: Boolean?): Refusal? = when {
        !cutOff -> null
        locked -> Refusal.LOCKED
        allowed == false -> Refusal.NOT_LET_THROUGH
        else -> null
    }

    /** Only silence was recorded. During the cut-off: ask the module again next time. */
    fun silent(context: Context): Refusal? {
        if (!on(context)) return null
        RecCtl.forgetDictation()
        return Refusal.SILENT
    }

    fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
}
