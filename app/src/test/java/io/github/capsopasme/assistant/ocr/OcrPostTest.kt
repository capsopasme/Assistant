package io.github.capsopasme.assistant.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrPostTest {

    @Test
    fun paragraphLinesFormOneBlockAndJoinWrappedCjk() {
        // two wrapped lines of a paragraph, then a separate setting row far below
        val boxes = listOf(
            Box(40, 100, 1040, 140),
            Box(40, 150, 600, 190),
            Box(40, 400, 300, 440),
        )
        val blocks = Layout.blocks(boxes)
        assertEquals(2, blocks.size)
        assertEquals(listOf(0, 1), blocks[0].parts)
        val text = Layout.text(blocks[0], listOf("第一行写满了", "接着第二行。", "蓝牙"))
        assertEquals("第一行写满了接着第二行。", text)
    }

    @Test
    fun shortLinesKeepLineBreaksAndLatinGetsSpaces() {
        val boxes = listOf(
            Box(40, 100, 400, 140),
            Box(40, 150, 1040, 190),
            Box(40, 200, 500, 240),
        )
        val b = Layout.blocks(boxes).single()
        assertEquals("Title\nthe wrapped first line continues here", Layout.text(b, listOf("Title", "the wrapped first line", "continues here")))
    }

    @Test
    fun columnsAndChatSidesStayApart() {
        val boxes = listOf(
            Box(40, 100, 400, 140), Box(680, 100, 1040, 140), // same row, far apart
            Box(40, 150, 400, 190), Box(680, 150, 1040, 190),
        )
        val blocks = Layout.blocks(boxes)
        assertEquals(2, blocks.size)
        assertEquals(listOf(0, 2), blocks[0].parts)
        assertEquals(listOf(1, 3), blocks[1].parts)
    }

    @Test
    fun fragmentsOfOneLineBecomeOneRow() {
        val boxes = listOf(Box(40, 100, 200, 140), Box(215, 102, 400, 141))
        val rows = Layout.rows(boxes)
        assertEquals(1, rows.size)
        val b = Layout.blocks(boxes).single()
        assertEquals("Hello world", Layout.text(b, listOf("Hello", "world")))
        assertEquals("你好世界", Layout.text(b, listOf("你好", "世界")))
    }

    @Test
    fun aSlightlyHigherRightFragmentStillJoinsTheRow() {
        // the right fragment's box starts 2 px higher, so it comes first in top order
        val boxes = listOf(Box(40, 100, 260, 140), Box(300, 98, 500, 138))
        val rows = Layout.rows(boxes)
        assertEquals(1, rows.size)
        assertEquals(listOf(0, 1), rows[0].parts)
    }

    @Test
    fun emptyRecognitionIsSkipped() {
        val boxes = listOf(Box(40, 100, 400, 140), Box(40, 150, 400, 190))
        val b = Layout.blocks(boxes).single()
        assertEquals("second", Layout.text(b, listOf(null, "second")))
        assertEquals("", Layout.text(b, listOf("", null)))
    }
}
