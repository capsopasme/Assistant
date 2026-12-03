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
        // results of earlier versions have no box comparison / no score against the drawn text
        val det = if (j.has("detTotal")) "，检测框 ${j.optInt("detMatched")}/${j.optInt("detTotal")} 个对上" else ""
        val score = if (j.has("err32")) "；对照原文 ${j.optInt("chars")} 字：fp32 错 ${j.optInt("err32")} 字，fp16 错 ${j.optInt("err16")} 字" else ""
        val head = if (j.optBoolean("ok")) "通过：同样的框识别 ${j.optInt("same")}/${j.optInt("total")} 行一致$det$score，「自动」会用 fp16"
        else "未通过：同样的框识别 ${j.optInt("same")}/${j.optInt("total")} 行一致$det$score，「自动」继续用 fp32"
        val sb = StringBuilder(head).append("（").append(ms).append("）")
        j.optJSONArray("diffs")?.let { d ->
            for (i in 0 until d.length()) {
                val x = d.getJSONObject(i)
                sb.append("\n· 原文「").append(x.optString("truth")).append("」\n  fp32「").append(x.optString("fp32"))
                    .append("」\n  fp16「").append(x.optString("fp16")).append("」")
            }
        }
        return sb.toString()
    }
}
