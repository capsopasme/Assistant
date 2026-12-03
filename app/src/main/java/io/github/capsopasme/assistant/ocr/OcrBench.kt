package io.github.capsopasme.assistant.ocr

import org.json.JSONObject
import java.util.Locale

/** Reading the speed test of [OcrEngine.benchmark]: a table, and the fastest settings. */
object OcrBench {
    class Row(
        val threads: Int, val big: Boolean, val fp16: Boolean,
        val detMs: Long, val recMsPerLine: Double, val diffLines: Int, val lines: Int, val ok: Boolean,
    )

    fun rows(j: JSONObject): List<Row> {
        val arr = j.optJSONArray("rows") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val r = arr.getJSONObject(i)
            Row(
                r.optInt("detThreads"), r.optBoolean("detBig"), r.optBoolean("fp16"),
                r.optLong("detMs", -1), r.optDouble("recMsPerLine", -1.0), r.optInt("diffLines", -1), r.optInt("lines"),
                !r.has("error"),
            )
        }
    }

    /**
     * The fastest threads / cores for detection and for recognition separately, among the rows of
     * the given arithmetic; null when none ran.
     */
    fun best(j: JSONObject, fp16: Boolean): OcrCfg? {
        val ok = rows(j).filter { it.ok && it.fp16 == fp16 }
        val det = ok.minByOrNull { it.detMs } ?: return null
        val rec = ok.minByOrNull { it.recMsPerLine } ?: return null
        return OcrCfg(det.threads, det.big, rec.threads, rec.big, fp16)
    }

    fun report(j: JSONObject, current: OcrCfg): String {
        j.optString("error").takeIf { it.isNotEmpty() }?.let { return "测速失败：$it" }
        val rows = rows(j)
        if (rows.isEmpty()) return "测速没有结果"
        val sb = StringBuilder()
        sb.append("渲染的整屏文字（1080×2400），检测按长边 ${j.optInt("detSide")}，识别 ${rows.first().lines} 行；")
            .append("耗时 ${j.optLong("totalMs") / 1000} 秒\n\n")
        sb.append("配置 · 检测 · 识别每行\n")
        for (r in rows) {
            sb.append(OcrCfg.threads(r.threads, r.big)).append(if (r.fp16) " fp16" else " fp32").append(" · ")
            if (!r.ok) { sb.append("运行失败\n"); continue }
            sb.append(r.detMs).append("ms · ").append(String.format(Locale.US, "%.1f", r.recMsPerLine)).append("ms")
            if (r.fp16 && r.diffLines >= 0) sb.append(if (r.diffLines == 0) "（与 fp32 一致）" else "（${r.diffLines} 行与 fp32 不同）")
            sb.append('\n')
        }
        sb.append("\n现在：").append(current.describe())
        best(j, current.fp16)?.let { b ->
            sb.append("\n最快：").append(b.describe())
            if (b == current) sb.append("（就是现在的设置）")
        }
        if (!current.fp16) sb.append("\n\n精度跟随「文字识别计算精度」设置：fp16 只在自检通过（或手动选 fp16）后才用。")
        return sb.toString()
    }
}
