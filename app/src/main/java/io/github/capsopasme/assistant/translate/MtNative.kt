package io.github.capsopasme.assistant.translate

/** The native translation core (cpp/mt/). Only ever loaded in the ":translate" process, see [TranslateService]. */
object MtNative {
    init {
        System.loadLibrary("mtcore")
    }

    fun interface PartialListener {
        fun onPartial(text: String)
    }

    /** an engine (nothing loaded yet); cpus null = the mid cluster */
    external fun create(threads: Int, cpus: IntArray?, nCtx: Int, warmup: Boolean): Long
    /** null on success, else the reason; only [abort] stops it */
    external fun load(handle: Long, path: String): String?

    /**
     * Must run on the thread that called [load]. Null unless it succeeded ([lastError] then says why). [stats] (8 longs): status (see
     * [STATUS_OK]...), prompt tokens, reused tokens, generated tokens, prompt ms, generation ms,
     * stopped by EOS, loop cut.
     */
    external fun translate(
        handle: Long, id: Long, text: String, target: String, source: String, context: String,
        greedy: Boolean, timeoutMs: Int, listener: PartialListener?, partialMs: Int, stats: LongArray?,
    ): String?

    external fun lastError(): String?
    /** from any thread: stops request [id] (running, or the next to start with that id) */
    external fun cancel(handle: Long, id: Long)
    /** from any thread: stops the load and every request for good (the engine is being released) */
    external fun abort(handle: Long)
    external fun clearCache(handle: Long)
    external fun describe(handle: Long): String
    external fun destroy(handle: Long)

    const val STATUS_OK = 0
    const val STATUS_CANCELLED = 1
    const val STATUS_TIMEOUT = 2
    const val STATUS_ERROR = 3
    const val STATUS_TOO_LONG = 4

    fun statusName(s: Int) = when (s) {
        STATUS_OK -> "ok"
        STATUS_CANCELLED -> "cancelled"
        STATUS_TIMEOUT -> "timeout"
        STATUS_TOO_LONG -> "too_long"
        else -> "error"
    }
}
