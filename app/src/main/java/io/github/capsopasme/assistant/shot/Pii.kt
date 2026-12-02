package io.github.capsopasme.assistant.shot

import io.github.capsopasme.assistant.ocr.Box
import io.github.capsopasme.assistant.ocr.OcrLine
import kotlin.math.max
import kotlin.math.min

/**
 * What to mask in a screenshot, found on the phone from the recognized text (no network).
 * Pure Kotlin, unit-tested.
 *
 * Patterns with a check where one exists (ID card dates, the Luhn digit of bank cards), values
 * after a label ("收货人：", "订单号", "验证码"…), also when the value sits to the right on the same
 * row or on the line below, street addresses without a label, and the user's own words. Only the
 * characters that matter are covered, not the whole line, unless they are most of it.
 */
object Pii {
    enum class Kind(val label: String) {
        PHONE("手机号"), LANDLINE("电话"), ID("证件号"), BANK("银行卡号"), EMAIL("邮箱"), PLATE("车牌"),
        IP("IP 地址"), CODE("验证码"), NAME("姓名"), ADDRESS("地址"), ACCOUNT("账号 / 单号"), SECRET("密码"),
        KEYWORD("关键词"), QR("二维码 / 条码"), MANUAL("手动"),
    }

    /** characters [start, end) of line [line] */
    data class Span(val line: Int, val start: Int, val end: Int, val kind: Kind)

    data class Mask(val box: Box, val kind: Kind)

    // --- normalization ---------------------------------------------------------------------------

    /**
     * Same length as the input, so indices stay valid: full-width ASCII → ASCII, and the letters
     * OCR confuses with digits (O o → 0, l I | → 1) inside digit runs.
     */
    fun normalize(s: String): String {
        val c = CharArray(s.length) { i ->
            val ch = s[i]
            when (ch) {
                in '！'..'～' -> (ch.code - 0xFEE0).toChar()
                '　' -> ' '
                else -> ch
            }
        }
        fun digitAt(i: Int) = i in c.indices && c[i] in '0'..'9'
        for (i in c.indices) {
            val ch = c[i]
            if (ch !in "OoIl|") continue
            // a letter between digits ("138O1234567"), or right after / before a run of them
            val between = digitAt(i - 1) && digitAt(i + 1)
            val before = digitAt(i - 1) && digitAt(i - 2)
            val after = digitAt(i + 1) && digitAt(i + 2)
            if (between || before || after) c[i] = if (ch == 'O' || ch == 'o') '0' else '1'
        }
        return String(c)
    }

    // --- patterns --------------------------------------------------------------------------------

    private val PHONE = Regex("(?<![0-9])(?:\\+?86[ -]?)?1[3-9][0-9](?:[ -]?[0-9]){8}(?![0-9])")
    private val LANDLINE = Regex("(?<![0-9])0[1-9][0-9]{1,2}[ -]?[2-9][0-9]{6,7}(?![0-9])")
    private val ID = Regex(
        "(?<![0-9A-Za-z])[1-9][0-9]{5}(?:18|19|20)[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[0-9]{3}[0-9Xx](?![0-9A-Za-z])",
    )
    private val CARD = Regex("(?<![0-9])[0-9]{4}(?:[ -]?[0-9]{2,4}){2,4}(?![0-9])")
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}")
    private val PLATE = Regex("[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-HJ-NP-Z][·•・. ]?[A-HJ-NP-Z0-9]{4,5}[A-HJ-NP-Z0-9挂学警港澳](?![A-Za-z0-9])")
    private val IPV4 = Regex("(?<![0-9.])((?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(?![0-9.])")
    private val CODE_HINT = Regex("验证码|校验码|动态码|动态密码|确认码|激活码|短信码|取件码|提货码|verification code|security code|\\bcode\\b", RegexOption.IGNORE_CASE)
    private val CODE_TOKEN = Regex("(?<![0-9A-Za-z])(?:[0-9]{4,8}|(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{4,8})(?![0-9A-Za-z])")
    private val BANK_HINT = Regex("卡号|银行卡|储蓄卡|信用卡|借记卡|账号|帐号|尾号")
    private val IP_HINT = Regex("(?i)\\bip\\b|地址|address|服务器|server")

    /** a label starts its line or follows a separator ("收货人：张三 电话：138…"), not inside a word */
    private const val AT = "(?:^|(?<=[\\s,，。;；|｜/、]))"
    private val NAME_LABEL = Regex(AT + "(?:真实姓名|患者姓名|姓\\s*名|名字|收件人|收货人|联系人|寄件人|签收人|户名|开户名|持卡人|乘车人|乘机人|入住人|就诊人|被保险人|投保人|申请人)(?:\\s*[:：]\\s*|\\s+|$)")
    // (a name needs a colon or a space after its label: "联系人列表" is a heading, not a name)
    private val ADDRESS_LABEL = Regex("(?:收货地址|收件地址|寄件地址|家庭住址|详细地址|联系地址|通讯地址|户籍地址|现住址|居住地|所在地区|住址|地址)\\s*[:：]?\\s*")
    private val ACCOUNT_LABEL = Regex(
        AT + "(?:微信号|支付宝账号|QQ号|身份证号码?|证件号码?|护照号码?|银行卡号|卡号|订单编号|订单号|运单号|快递单号|物流单号|交易单号|商户单号|退款单号|交易号|流水号|会员号|学号|工号|用户名|账号|帐号|手机号码?|联系电话|联系方式|电话|手机|邮箱|UID|uid|ID号|车牌号|房号)\\s*[:：]?\\s*",
    )
    private val SECRET_LABEL = Regex(AT + "(?:支付密码|密码|口令|安全码|CVV2?|CVN2|PIN码?)\\s*[:：]?\\s*", RegexOption.IGNORE_CASE)

    private val NAME_VALUE = Regex("^(?:[\\u4e00-\\u9fa5·]{2,5}|[A-Za-z][A-Za-z .'-]{1,24}[A-Za-z])")
    private val TOKEN_VALUE = Regex("^[A-Za-z0-9_@.#+-]+(?: [0-9A-Za-z]{2,})*")
    private val ADDRESS_STRONG = Regex(
        "[\\u4e00-\\u9fa5]{2,}(?:省|市|自治区|特别行政区)?[\\u4e00-\\u9fa5]{0,8}?(?:市|区|县|旗)[\\u4e00-\\u9fa5A-Za-z0-9]{0,16}?" +
            "(?:大道|胡同|路|街|道|巷|弄|里|村|镇|乡)[0-9一二三四五六七八九十〇零]+(?:号|弄|栋|幢|座|单元|室|巷)",
    )
    private val ADDRESS_UNIT = Regex(
        "[\\u4e00-\\u9fa5]{2,8}(?:小区|花园|公寓|大厦|家园|苑|府|城|广场|新村)[0-9A-Za-z一二三四五六七八九十]+(?:号楼|栋|幢|座)[0-9A-Za-z一二三四五六七八九十-]*(?:单元)?[0-9]*(?:室|号)?",
    )

    // --- finding ---------------------------------------------------------------------------------

    fun find(lines: List<OcrLine>, keywords: List<String> = emptyList()): List<Span> {
        val norm = lines.map { normalize(it.text) }
        val out = ArrayList<Span>()
        fun add(li: Int, s: Int, e: Int, k: Kind) {
            if (e > s && s >= 0 && e <= norm[li].length) out += Span(li, s, e, k)
        }
        for ((li, t) in norm.withIndex()) {
            PHONE.findAll(t).forEach { add(li, it.range.first, it.range.last + 1, Kind.PHONE) }
            ID.findAll(t).forEach { add(li, it.range.first, it.range.last + 1, Kind.ID) }
            EMAIL.findAll(t).forEach { add(li, it.range.first, it.range.last + 1, Kind.EMAIL) }
            PLATE.findAll(t).forEach { add(li, it.range.first, it.range.last + 1, Kind.PLATE) }
            LANDLINE.findAll(t).forEach { m -> if (!overlaps(out, li, m.range)) add(li, m.range.first, m.range.last + 1, Kind.LANDLINE) }
            val bankHint = BANK_HINT.containsMatchIn(t)
            CARD.findAll(t).forEach { m ->
                val digits = m.value.filter { it.isDigit() }
                if (digits.length in 13..19 && !overlaps(out, li, m.range) && (luhn(digits) || digits.startsWith("62") || bankHint)) {
                    add(li, m.range.first, m.range.last + 1, Kind.BANK)
                }
            }
            IPV4.findAll(t).forEach { m ->
                val first = m.value.substringBefore('.').toIntOrNull() ?: 0
                if (first >= 10 || IP_HINT.containsMatchIn(t)) add(li, m.range.first, m.range.last + 1, Kind.IP)
            }
            if (CODE_HINT.containsMatchIn(t)) {
                CODE_TOKEN.findAll(t).forEach { m -> if (!overlaps(out, li, m.range)) add(li, m.range.first, m.range.last + 1, Kind.CODE) }
            }
            ADDRESS_STRONG.find(t)?.let { m -> add(li, m.range.first, t.length, Kind.ADDRESS) }
            ADDRESS_UNIT.find(t)?.let { m -> add(li, m.range.first, m.range.last + 1, Kind.ADDRESS) }
            for (k in keywords) {
                var from = 0
                while (true) {
                    val i = t.indexOf(k, from, ignoreCase = true)
                    if (i < 0) break
                    add(li, i, i + k.length, Kind.KEYWORD)
                    from = i + k.length
                }
            }
        }
        // values after labels, on the same line or the next one
        for ((li, t) in norm.withIndex()) {
            labelled(lines, norm, li, t, NAME_LABEL, Kind.NAME) { v -> NAME_VALUE.find(v)?.value?.length }?.let { out += it }
            labelled(lines, norm, li, t, ADDRESS_LABEL, Kind.ADDRESS) { v -> v.trimEnd().length.takeIf { it >= 2 } }?.let { out += it }
            labelled(lines, norm, li, t, ACCOUNT_LABEL, Kind.ACCOUNT) { v -> tokenLength(v) }?.let { out += it }
            labelled(lines, norm, li, t, SECRET_LABEL, Kind.SECRET) { v -> tokenLength(v, min = 1) }?.let { out += it }
            if (CODE_HINT.containsMatchIn(t) && CODE_TOKEN.find(t) == null) {
                // "验证码" alone on its line: the code is to its right or below
                neighbour(lines, li)?.let { ni -> CODE_TOKEN.find(norm[ni])?.let { m -> out += Span(ni, m.range.first, m.range.last + 1, Kind.CODE) } }
            }
        }
        return merge(out)
    }

    /** a token value's length (digits, letters, "@._-#"), already-masked values ("***") skipped */
    private fun tokenLength(v: String, min: Int = 3): Int? {
        val m = TOKEN_VALUE.find(v) ?: return null
        val s = m.value.trimEnd()
        if (s.length < min || s.count { it == '*' } >= 3) return null
        return s.length
    }

    /**
     * The value after a [label] on line [li]: right after it, or (label at the end of its line)
     * the text to the right on the same row / on the line below.
     */
    private fun labelled(
        lines: List<OcrLine>, norm: List<String>, li: Int, t: String, label: Regex, kind: Kind, valueLen: (String) -> Int?,
    ): Span? {
        val m = label.find(t) ?: return null
        val start = m.range.last + 1
        if (start < t.length) {
            val n = valueLen(t.substring(start)) ?: return null
            return Span(li, start, start + n, kind)
        }
        // the label ends its line: only a line that is just the label ("收货地址") looks further
        if (t.substring(0, m.range.first).isNotBlank()) return null
        val ni = neighbour(lines, li) ?: return null
        val v = norm[ni]
        val lead = v.length - v.trimStart().length
        val n = valueLen(v.substring(lead)) ?: return null
        return Span(ni, lead, lead + n, kind)
    }

    /** the line that continues line [li]: to its right on the same row, else right below it */
    private fun neighbour(lines: List<OcrLine>, li: Int): Int? {
        val a = lines[li].box
        var best: Int? = null
        var bestDx = Int.MAX_VALUE
        for ((i, l) in lines.withIndex()) {
            if (i == li) continue
            val b = l.box
            val vOverlap = min(a.b, b.b) - max(a.t, b.t)
            if (vOverlap >= 0.5 * min(a.h, b.h) && b.l >= a.r - 4) {
                val dx = b.l - a.r
                if (dx < bestDx && dx < a.h * 12) { bestDx = dx; best = i }
            }
        }
        if (best != null) return best
        var bestDy = Int.MAX_VALUE
        for ((i, l) in lines.withIndex()) {
            if (i == li) continue
            val b = l.box
            val dy = b.t - a.b
            val hOverlap = min(a.r, b.r) - max(a.l, b.l)
            val aligned = kotlin.math.abs(b.l - a.l) <= a.h * 2 || hOverlap > 0
            if (dy >= -a.h / 3 && dy <= a.h * 1.6 && aligned && dy < bestDy) { bestDy = dy; best = i }
        }
        return best
    }

    private fun overlaps(spans: List<Span>, li: Int, r: IntRange) = spans.any { it.line == li && it.start <= r.last && r.first < it.end }

    /** overlapping spans of a line become one (the first kind found wins) */
    private fun merge(spans: List<Span>): List<Span> {
        val out = ArrayList<Span>()
        for (group in spans.groupBy { it.line }.values) {
            var cur: Span? = null
            for (s in group.sortedBy { it.start }) {
                val c = cur
                cur = if (c != null && s.start <= c.end) c.copy(end = max(c.end, s.end)) else {
                    if (c != null) out += c
                    s
                }
            }
            cur?.let { out += it }
        }
        return out.sortedWith(compareBy({ it.line }, { it.start }))
    }

    fun luhn(digits: String): Boolean {
        var sum = 0
        var alt = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (alt) { d *= 2; if (d > 9) d -= 9 }
            sum += d
            alt = !alt
        }
        return digits.isNotEmpty() && sum % 10 == 0
    }

    // --- pixels ----------------------------------------------------------------------------------

    /**
     * Rectangles to cover, in screenshot pixels: the characters of each span, half a character
     * wider on each side (the positions come from the recognizer's time steps, about a character
     * accurate); the whole box when the span is most of it. Overlapping rectangles merge.
     */
    fun masks(lines: List<OcrLine>, spans: List<Span>, width: Int, height: Int): List<Mask> {
        val raw = ArrayList<Mask>()
        for (s in spans) {
            val l = lines[s.line]
            val b = l.box
            val n = l.text.length
            if (n == 0) continue
            val charW = max(4, b.w / n)
            val pad = max(3, charW / 2)
            val box = if (s.end - s.start >= n * 0.7 || l.left.size != n) {
                Box(b.l - 3, b.t - 3, b.r + 3, b.b + 3)
            } else {
                val x0 = l.left[s.start.coerceIn(0, n - 1)] - pad
                val x1 = l.right[(s.end - 1).coerceIn(0, n - 1)] + pad
                Box(max(b.l - pad, x0), b.t - 3, min(b.r + pad, x1), b.b + 3)
            }
            raw += Mask(clamp(box, width, height), s.kind)
        }
        return mergeMasks(raw, width, height)
    }

    fun clamp(b: Box, w: Int, h: Int) = Box(b.l.coerceIn(0, w), b.t.coerceIn(0, h), b.r.coerceIn(0, w), b.b.coerceIn(0, h))

    /** masks that overlap (or nearly touch) become one */
    fun mergeMasks(masks: List<Mask>, width: Int, height: Int): List<Mask> {
        val list = masks.filter { it.box.w > 1 && it.box.h > 1 }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            outer@ for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    val a = list[i].box
                    val b = list[j].box
                    if (a.l <= b.r + 4 && b.l <= a.r + 4 && a.t <= b.b && b.t <= a.b) {
                        list[i] = Mask(clamp(Box(min(a.l, b.l), min(a.t, b.t), max(a.r, b.r), max(a.b, b.b)), width, height), list[i].kind)
                        list.removeAt(j)
                        changed = true
                        break@outer
                    }
                }
            }
        }
        return list
    }
}
