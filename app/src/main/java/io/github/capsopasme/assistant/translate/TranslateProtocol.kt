package io.github.capsopasme.assistant.translate

/**
 * Messenger protocol of [TranslateBridgeService], used by Audio Input's keyboard (中→英). The same
 * constants live in Audio Input (asr/TranslateProtocol.kt): change both together.
 *
 * `Message.arg1` carries the client's request id; replies go to `Message.replyTo`.
 */
object TranslateProtocol {
    const val VERSION = 1

    // client -> service
    /** translate KEY_TEXT into KEY_TARGET (KEY_SOURCE optional); answered with EVT_RESULT */
    const val MSG_TRANSLATE = 1
    /** drop request arg1 (0: all requests of this client); its EVT_RESULT says "cancelled" */
    const val MSG_CANCEL = 2
    /** map the model in the background (the toggle was turned on); no reply */
    const val MSG_PRELOAD = 3
    /** is translation usable? answered with EVT_STATUS */
    const val MSG_STATUS = 4

    // service -> client
    /** KEY_STATUS, KEY_TEXT (the translation when "ok"), KEY_MESSAGE (why not) */
    const val EVT_RESULT = 101
    /** KEY_AVAILABLE, KEY_MESSAGE */
    const val EVT_STATUS = 102

    const val KEY_VERSION = "version"
    const val KEY_TEXT = "text"
    const val KEY_TARGET = "target"
    const val KEY_SOURCE = "source"
    const val KEY_STATUS = "status"
    const val KEY_MESSAGE = "message"
    const val KEY_AVAILABLE = "available"
    const val KEY_GEN_MS = "gen_ms"

    // KEY_STATUS values besides TranslateEngine's ("ok", "cancelled", "timeout", "error", "too_long")
    const val STATUS_NO_MODEL = "no_model"
    const val STATUS_DISABLED = "disabled"
    const val STATUS_REFUSED = "refused"
}
