package io.github.capsopasme.assistant.ocr

import org.json.JSONObject

/** Wording of the fp16 self-test result (settings, diagnostics). */
object OcrSelfTest {
    fun describe(json: String?, error: Throwable?): String {
        if (error != null) return "自检失败：${error.message ?: error.javaClass.simpleName}"
        if (json == null) return "还没有运行过（精度为「自动」时，第一次识别后自动运行一次）"
        val j = runCatching { JSONObject(json) }.getOrNull() ?: return "自检结果无效"
        j.optString("error").takeIf { it.isNotEmpty() }?.let { return "自检失败：$it" }
        val ms = "fp32 ${j.optLong("fp32Ms")}ms / fp16 ${j.optLong("fp16Ms")}ms"
        return if (j.optBoolean("ok")) "通过：${j.optInt("same")} 行结果完全一致，「自动」会用 fp16（$ms）"
        else "未通过：${j.optInt("same")}/${j.optInt("total")} 行一致，「自动」继续用 fp32（$ms）"
    }
}
