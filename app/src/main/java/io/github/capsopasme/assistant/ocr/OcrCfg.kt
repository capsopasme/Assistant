package io.github.capsopasme.assistant.ocr

/**
 * How the two networks run: threads, and whether they are kept on the big cores ("big": MNN
 * Power_High, never on the little cores; otherwise the system places the threads), for detection
 * (one big image) and recognition (many small ones) separately; and the arithmetic.
 */
data class OcrCfg(
    val detThreads: Int, val detBig: Boolean,
    val recThreads: Int, val recBig: Boolean,
    val fp16: Boolean,
) {
    val key get() = "$detThreads/$detBig/$recThreads/$recBig/$fp16"

    fun describe() = "检测 ${threads(detThreads, detBig)}，识别 ${threads(recThreads, recBig)}，${if (fp16) "fp16" else "fp32"}"

    companion object {
        fun threads(n: Int, big: Boolean) = "${n}线程·${if (big) "大核" else "系统调度"}"
    }
}
