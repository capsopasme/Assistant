package io.github.capsopasme.assistant.shot

import io.github.capsopasme.assistant.ocr.Box
import io.github.capsopasme.assistant.ocr.Ctc
import io.github.capsopasme.assistant.ocr.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiiTest {

    /** a line with evenly spaced characters, [cw] px each */
    private fun line(text: String, l: Int = 0, t: Int = 100, cw: Int = 30, h: Int = 40): OcrLine {
        val n = text.length
        return OcrLine(Box(l, t, l + n * cw, t + h), text, 0.9f, IntArray(n) { l + it * cw }, IntArray(n) { l + (it + 1) * cw })
    }

    /** what would be masked in these lines (one per row): the covered text and its kind */
    private fun found(vararg texts: String, keywords: List<String> = emptyList()): List<Pair<String, Pii.Kind>> {
        val lines = texts.mapIndexed { i, s -> line(s, t = 100 + i * 50) }
        return Pii.find(lines, keywords).map { lines[it.line].text.substring(it.start, it.end) to it.kind }
    }

    @Test fun numbers() {
        assertEquals(listOf("13812345678" to Pii.Kind.PHONE), found("电话：13812345678"))
        assertEquals(listOf("138 1234 5678"), found("手机 138 1234 5678 已验证").map { it.first })
        assertEquals(listOf(Pii.Kind.PHONE), found("13800O01111").map { it.second }) // OCR read a 0 as O
        assertEquals(listOf("110101199003071234"), found("身份证号 110101199003071234").map { it.first })
        assertEquals(listOf(Pii.Kind.BANK), found("6222 0212 3456 7890 123").map { it.second })
        assertEquals(listOf(Pii.Kind.BANK), found("4111 1111 1111 1111").map { it.second })
        assertEquals(listOf("192.168.1.20"), found("IP：192.168.1.20").map { it.first }.distinct())
        assertTrue(Pii.luhn("4111111111111111"))
        assertFalse(Pii.luhn("4111111111111112"))
    }

    @Test fun codesAndLabels() {
        assertEquals(listOf("482913"), found("【某银行】您的验证码是482913，5分钟内有效").map { it.first })
        assertEquals(listOf("2025120112345678"), found("订单号：2025120112345678").map { it.first })
        assertEquals(listOf("张三", "13900001111"), found("收货人：张三 电话：13900001111").map { it.first })
        assertEquals(listOf("foo.bar@example.com"), found("邮箱：foo.bar@example.com").map { it.first })
        assertEquals(listOf("浙A·12345"), found("车牌 浙A·12345 已入场").map { it.first })
        // the label alone on its line: the value is the line below
        assertEquals(listOf("浙江省杭州市西湖区文三路123号5栋"), found("收货地址", "浙江省杭州市西湖区文三路123号5栋").map { it.first })
        assertEquals(listOf(Pii.Kind.ADDRESS), found("北京市朝阳区建国路88号").map { it.second })
        assertEquals(listOf("张伟"), found("我是张伟，很高兴认识你", keywords = listOf("张伟")).map { it.first })
    }

    @Test fun ordinaryTextStaysVisible() {
        for (s in listOf(
            "版本 14.0.1", "2026年12月2日 14:30", "共 128 条评论", "138****5678", "价格 1999 元", "第1234期",
            "HyperOS 3.0.307.0", "我的手机", "联系人列表", "Wi-Fi 已连接", "已下载 2025 个文件",
        )) assertTrue(s, found(s).isEmpty())
        assertTrue(found("我的手机", "Xiaomi 13").isEmpty())
    }

    @Test fun onlyTheCharactersAreCovered() {
        val l = line("联系电话：13812345678（工作日9点到18点）")
        val m = Pii.masks(listOf(l), Pii.find(listOf(l)), 1080, 2400)
        assertEquals(1, m.size)
        // characters 5..15, half a character (15 px) wider on each side
        assertEquals(5 * 30 - 15, m[0].box.l)
        assertEquals(16 * 30 + 15, m[0].box.r)
        // most of the line: the whole box
        val whole = line("13812345678")
        assertEquals(0, Pii.masks(listOf(whole), Pii.find(listOf(whole)), 1080, 2400)[0].box.l)
    }

    @Test fun ctcSpans() {
        val seq = intArrayOf(1, 1, 0, 2, 3, 3, 0, 3)
        val p = FloatArray(seq.size * 4) { 0.01f }
        for ((t, c) in seq.withIndex()) p[t * 4 + c] = 0.97f
        val d = Ctc.decodeSpans(p, 0, seq.size, 4, listOf("a", "b", "c"))
        assertEquals("abcc", d.text)
        assertEquals(listOf(0, 3, 4, 7), d.first.toList())
        assertEquals(listOf(1, 3, 5, 7), d.last.toList())
        assertEquals(Ctc.decode(p, 0, seq.size, 4, listOf("a", "b", "c")).first, d.text)
    }
}
