package io.github.capsopasme.assistant.translate

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.util.Log
import io.github.capsopasme.assistant.util.AppScope
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.security.MessageDigest
import io.github.capsopasme.assistant.translate.TranslateProtocol as P

/**
 * Lets Audio Input's voice keyboard (capsopasme/audio_input) translate what was dictated: its
 * 中→英 button sends each recognized sentence here and commits the English that comes back.
 * Requests go to [TranslateEngine] with keyboard priority (ahead of captions).
 *
 * Only allowed callers are served: one of the [ALLOWED] packages, signed with this app's key, or
 * else with the key it had the first time it used this service (pinned), the same rule as Audio
 * Input's recognizer bridge for this app.
 */
class TranslateBridgeService : Service() {
    private var allowedUid = -1
    private val jobs = HashMap<Int, Job>()  // main thread only

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    })

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onUnbind(intent: Intent?): Boolean {
        cancelAll()
        allowedUid = -1
        return false
    }

    override fun onDestroy() {
        cancelAll()
        super.onDestroy()
    }

    private fun cancelAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }

    private fun handle(msg: Message) {
        val to = msg.replyTo
        if (!allowed(msg.sendingUid)) {
            Log.w(TAG, "refused a request from uid ${msg.sendingUid}")
            when (msg.what) {
                P.MSG_STATUS -> reply(to, P.EVT_STATUS, msg.arg1) {
                    putBoolean(P.KEY_AVAILABLE, false)
                    putString(P.KEY_MESSAGE, REFUSED_MESSAGE)
                }
                P.MSG_TRANSLATE -> reply(to, P.EVT_RESULT, msg.arg1) {
                    putString(P.KEY_STATUS, P.STATUS_REFUSED)
                    putString(P.KEY_MESSAGE, REFUSED_MESSAGE)
                }
            }
            return
        }
        val prefs = Prefs.get(this)
        when (msg.what) {
            P.MSG_STATUS -> reply(to, P.EVT_STATUS, msg.arg1) {
                val reason = unavailable(prefs)
                putBoolean(P.KEY_AVAILABLE, reason == null)
                putString(P.KEY_MESSAGE, reason.orEmpty())
            }
            P.MSG_PRELOAD -> if (unavailable(prefs) == null) TranslateEngine.preload(this)
            P.MSG_CANCEL -> {
                if (msg.arg1 == 0) cancelAll() else jobs.remove(msg.arg1)?.cancel()
            }
            P.MSG_TRANSLATE -> translate(msg.arg1, to, msg.data, prefs)
        }
    }

    private fun unavailable(prefs: Prefs): String? = when {
        !prefs.mtBridge -> "助手里关闭了「允许纯语音输入法调用」"
        MtModels.usable(this) == null -> "助手里还没有翻译模型（本地翻译 → 下载）"
        TranslateEngine.disabled(this) -> "翻译进程多次崩溃已暂停（助手 → 本地翻译 → 重新启用）"
        else -> null
    }

    private fun translate(id: Int, to: Messenger?, d: Bundle, prefs: Prefs) {
        val text = d.getString(P.KEY_TEXT).orEmpty()
        val target = d.getString(P.KEY_TARGET).orEmpty().ifEmpty { "en" }
        val source = d.getString(P.KEY_SOURCE).orEmpty()
        val reason = unavailable(prefs)
        if (reason != null || text.isBlank()) {
            reply(to, P.EVT_RESULT, id) {
                putString(
                    P.KEY_STATUS,
                    when {
                        reason == null -> "ok"  // blank text: nothing to translate
                        !prefs.mtBridge || TranslateEngine.disabled(this@TranslateBridgeService) -> P.STATUS_DISABLED
                        else -> P.STATUS_NO_MODEL
                    },
                )
                putString(P.KEY_TEXT, "")
                putString(P.KEY_MESSAGE, reason.orEmpty())
            }
            return
        }
        jobs.remove(id)?.cancel()
        val app = applicationContext
        jobs[id] = AppScope.launch {
            val (status, out, message, genMs) = try {
                val r = TranslateEngine.translate(app, text, target, source, priority = TranslateEngine.Priority.KEYBOARD)
                Quad(r.status, r.text, r.error, r.genMs)
            } catch (e: CancellationException) {
                Quad("cancelled", "", "", 0L)
            } catch (e: TranslateEngine.NoModel) {
                Quad(P.STATUS_NO_MODEL, "", e.message.orEmpty(), 0L)
            } catch (e: TranslateEngine.Disabled) {
                Quad(P.STATUS_DISABLED, "", e.message.orEmpty(), 0L)
            } catch (e: Exception) {
                Quad("error", "", e.message ?: e.javaClass.simpleName, 0L)
            }
            if (jobs[id] === coroutineContext[Job]) jobs.remove(id)
            reply(to, P.EVT_RESULT, id) {
                putString(P.KEY_STATUS, status)
                putString(P.KEY_TEXT, out)
                putString(P.KEY_MESSAGE, message)
                putLong(P.KEY_GEN_MS, genMs)
            }
        }
    }

    private data class Quad(val status: String, val text: String, val message: String, val genMs: Long)

    private fun reply(to: Messenger?, what: Int, id: Int, fill: Bundle.() -> Unit) {
        to ?: return
        val m = Message.obtain(null, what, id, 0)
        m.data = Bundle().apply {
            putInt(P.KEY_VERSION, P.VERSION)
            fill()
        }
        try {
            to.send(m)
        } catch (_: RemoteException) {
            // the keyboard went away
        }
    }

    /**
     * The caller must be one of the [ALLOWED] packages, signed with this app's own key or, if Audio
     * Input is signed with another key, with the same key as the first time it was served.
     */
    private fun allowed(uid: Int): Boolean {
        if (uid == allowedUid) return true
        val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull { it in ALLOWED } ?: return false
        val ok = packageManager.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH ||
            pinnedSignerMatches(pkg)
        if (ok) allowedUid = uid
        return ok
    }

    private fun pinnedSignerMatches(pkg: String): Boolean {
        val signer = signerDigest(pkg) ?: return false
        val pins = getSharedPreferences(PINS_FILE, Context.MODE_PRIVATE)
        val pinned = pins.getString(pkg, null)
        if (pinned == null) {
            Log.i(TAG, "pinning the signing key of $pkg")
            pins.edit().putString(pkg, signer).apply()
            return true
        }
        if (pinned != signer) Log.w(TAG, "$pkg is signed with another key than before, refused")
        return pinned == signer
    }

    /** SHA-256 of the package's original signing certificate (key rotation keeps it) */
    private fun signerDigest(pkg: String): String? {
        val info = try {
            packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } ?: return null
        val certs = if (info.hasMultipleSigners()) {
            info.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
        } else {
            listOfNotNull(info.signingCertificateHistory?.firstOrNull()?.toByteArray())
        }
        return if (certs.isEmpty()) null else certs.map { sha256(it) }.sorted().joinToString(",")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "TranslateBridge"
        private const val PINS_FILE = "translate_bridge_signers"
        private const val REFUSED_MESSAGE = "助手拒绝了这个输入法：签名与第一次使用时不同"

        /** packages allowed to translate through this service */
        private val ALLOWED = setOf("io.github.capsopasme.audioinput", "io.github.capsopasme.audioinput.debug")
    }
}
