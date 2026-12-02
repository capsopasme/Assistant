package io.github.capsopasme.assistant.ocr

import kotlin.math.max
import kotlin.math.min

/**
 * Text boxes → rows and paragraph blocks for the overlay and for reading the screen (no Android
 * types, unit-tested). Detection and recognition themselves run in the native core (see cpp/).
 */

/** An axis-aligned box in screen pixels; [r] and [b] are exclusive. */
data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
    val w get() = r - l
    val h get() = b - t
    val cy get() = (t + b) / 2
}

/** A visual line: one or more detected boxes side by side (indices into the box list). */
data class Row(val parts: List<Int>, val box: Box)

/** A paragraph block shown in the overlay. */
data class Block(val rows: List<Row>, val box: Box) {
    /** all box indices of the block in reading order */
    val parts: List<Int> get() = rows.flatMap { it.parts }
}

object Layout {
    /**
     * Groups detected boxes into rows (fragments of one line split by wide spacing) and rows into
     * paragraph blocks: a row joins the block above when it follows closely (gap below about a
     * line height), has a similar height, and lines up with it (left-aligned, or mostly
     * overlapping, which covers centred text). Two columns or a chat's two sides stay apart.
     * Blocks come in reading order: top to bottom, then left to right.
     */
    fun blocks(boxes: List<Box>): List<Block> {
        val rows = rows(boxes)
        class Open(val rows: MutableList<Row>, var box: Box)
        val open = ArrayList<Open>()
        for (row in rows) {
            var best: Open? = null
            var bestGap = Int.MAX_VALUE
            for (b in open) {
                val last = b.rows.last().box
                val hMin = min(last.h, row.box.h).coerceAtLeast(1)
                val hMax = max(last.h, row.box.h)
                if (hMax > hMin * 1.4f) continue
                val gap = row.box.t - last.b
                if (gap < -hMin * 0.3f || gap > hMin * 0.9f) continue
                val leftAligned = kotlin.math.abs(row.box.l - b.box.l) <= hMin * 1.2f
                val overlap = min(row.box.r, last.r) - max(row.box.l, last.l)
                val overlapping = overlap >= 0.5f * min(row.box.w, last.w)
                if (!leftAligned && !overlapping) continue
                if (gap < bestGap) { bestGap = gap; best = b }
            }
            if (best == null) open.add(Open(mutableListOf(row), row.box))
            else {
                best.rows.add(row)
                best.box = union(best.box, row.box)
            }
        }
        return open.map { Block(it.rows.toList(), it.box) }
            .sortedWith(compareBy({ it.box.t / 8 }, { it.box.l }))
    }

    /** boxes on the same line with only a word-sized (up to two characters) gap become one row */
    fun rows(boxes: List<Box>): List<Row> {
        val order = boxes.indices.sortedWith(compareBy({ boxes[it].t }, { boxes[it].l }))
        val rows = ArrayList<MutableList<Int>>()
        val rowBox = ArrayList<Box>()
        for (i in order) {
            val b = boxes[i]
            var joined = false
            for (k in rows.indices.reversed()) {
                val rb = rowBox[k]
                if (rb.b < b.t) continue // entirely above this box
                // boxes come by their top, so a fragment slightly higher on the right can come
                // first: join on either side of the row
                val hRow = rows[k].maxOf { boxes[it].h }
                val tol = 0.8f * min(hRow, b.h).coerceAtLeast(1)
                val right = b.l >= rb.r - tol
                val left = !right && b.r <= rb.l + tol
                if (!right && !left) continue
                val near = if (right) rows[k].maxBy { boxes[it].r } else rows[k].minBy { boxes[it].l }
                val last = boxes[near]
                val hMin = min(last.h, b.h).coerceAtLeast(1)
                val vOverlap = min(last.b, b.b) - max(last.t, b.t)
                if (vOverlap < 0.6f * hMin || max(last.h, b.h) > hMin * 1.5f) continue
                val gap = if (right) b.l - last.r else last.l - b.r
                // detection boxes are grown ("unclipped"), so fragments of one line overlap a little;
                // a wider gap (a full-width space) still joins on one baseline at one size, table
                // columns far apart do not (same rule as the native layout without the picture)
                val sameLine = vOverlap >= 0.8f * hMin && max(last.h, b.h) <= hMin * 1.25f
                if (gap < -0.8f * hMin || gap > (if (sameLine) 2.0f else 0.6f) * hMin) continue
                if (right) rows[k].add(i) else rows[k].add(0, i)
                rowBox[k] = union(rb, b)
                joined = true
                break
            }
            if (!joined) {
                rows.add(mutableListOf(i))
                rowBox.add(b)
            }
        }
        return rows.indices.map { Row(rows[it].toList(), rowBox[it]) }
            .sortedWith(compareBy({ it.box.t }, { it.box.l }))
    }

    /**
     * The block's text. Fragments of a row are joined with a space (none next to CJK); a row that
     * reaches the block's right edge wrapped and continues on the next row (joined the same way),
     * any other row ends with a line break. Empty fragments (nothing recognized) are skipped.
     */
    fun text(block: Block, texts: List<String?>): String {
        val sb = StringBuilder()
        var prevRow: Row? = null
        for (row in block.rows) {
            val line = joinWords(row.parts.mapNotNull { texts.getOrNull(it)?.trim()?.takeIf(String::isNotEmpty) })
            if (line.isEmpty()) continue
            val p = prevRow
            if (p != null && sb.isNotEmpty()) {
                val wrapped = p.box.r >= block.box.r - p.box.h * 1.5f
                sb.append(if (wrapped) separator(sb.last(), line.first()) else "\n")
            }
            sb.append(line)
            prevRow = row
        }
        return sb.toString()
    }

    fun joinWords(words: List<String>): String {
        val sb = StringBuilder()
        for (w in words) {
            if (sb.isNotEmpty()) sb.append(separator(sb.last(), w.first()))
            sb.append(w)
        }
        return sb.toString()
    }

    private fun separator(a: Char, b: Char) = if (isCjk(a) || isCjk(b)) "" else " "

    fun isCjk(c: Char): Boolean = c in '一'..'鿿' || c in '㐀'..'䶿' ||
        c in '぀'..'ヿ' || c in '　'..'〿' || c in '＀'..'￯' ||
        c in '가'..'힯'

    private fun union(a: Box, b: Box) = Box(min(a.l, b.l), min(a.t, b.t), max(a.r, b.r), max(a.b, b.b))
}
