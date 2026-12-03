package io.github.capsopasme.assistant.ocr

import java.nio.ByteBuffer

/** The native core (cpp/). Only ever loaded in the ":ocr" process, see [OcrService]. */
object OcrNative {
    init {
        System.loadLibrary("ocrcore")
    }

    /** 0 on failure, see [lastError]; the buffers are copied */
    external fun create(
        det: ByteBuffer, rec: ByteBuffer, dict: String,
        detThreads: Int, detBig: Boolean, recThreads: Int, recBig: Boolean, fp16: Boolean,
    ): Long
    external fun lastError(): String?
    external fun destroy(handle: Long)
    external fun cancel(handle: Long)
    external fun detect(handle: Long, px: ByteBuffer, w: Int, h: Int, stride: Int, maxSide: Int): FloatArray?
    external fun recognize(handle: Long, px: ByteBuffer, w: Int, h: Int, stride: Int, quads: FloatArray, minConf: Float): Array<String>?
    external fun planMasks(handle: Long, px: ByteBuffer, w: Int, h: Int, stride: Int, config: String, withText: Boolean): String?
    external fun stats(handle: Long): String
}
