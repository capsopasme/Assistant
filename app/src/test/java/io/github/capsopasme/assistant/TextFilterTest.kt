package io.github.capsopasme.assistant

import io.github.capsopasme.assistant.translate.MtModels
import io.github.capsopasme.assistant.translate.TextFilter
import io.github.capsopasme.assistant.translate.TextFilter.Caption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TextFilterTest {
    @Test
    fun cleansTags() {
        assertEquals("你好", TextFilter.clean("<|zh|><|NEUTRAL|><|Speech|> 你好 "))
        assertEquals("a < b", TextFilter.clean("a < b"))
    }

    @Test
    fun guessesLanguageFromScript() {
        assertEquals("zh", TextFilter.guessLang("今天天气不错"))
        assertEquals("en", TextFilter.guessLang("It's a nice day, isn't it?"))
        assertEquals("ja", TextFilter.guessLang("今日はいい天気ですね"))
        assertEquals("ko", TextFilter.guessLang("오늘 날씨 좋네요"))
        assertEquals("zh", TextFilter.guessLang("用 iPhone 拍的照片"))
        assertEquals("", TextFilter.guessLang("123 !!"))
    }

    @Test
    fun captionDecisions() {
        assertEquals(Caption.TRANSLATE, TextFilter.caption("How are you doing today?", "en", "Speech", "zh"))
        assertEquals(Caption.ORIGINAL_ONLY, TextFilter.caption("你今天怎么样", "zh", "Speech", "zh"))
        assertEquals(Caption.ORIGINAL_ONLY, TextFilter.caption("你今日点呀", "yue", "Speech", "zh"))
        assertEquals(Caption.ORIGINAL_ONLY, TextFilter.caption("How are you?", "en", "Speech", "en"))
        assertEquals(Caption.TRANSLATE, TextFilter.caption("你今天怎么样", "zh", "Speech", "en"))
        assertEquals(Caption.SKIP, TextFilter.caption("。。", "zh", "Speech", "zh"))
        assertEquals(Caption.SKIP, TextFilter.caption("嗯", "nospeech", "", "zh"))
        assertEquals(Caption.SKIP, TextFilter.caption("Yeah", "en", "<|BGM|>", "zh"))
        assertEquals(Caption.TRANSLATE, TextFilter.caption("I will always love you, my dear", "en", "BGM", "zh"))
        // unknown language: from the script
        assertEquals(Caption.TRANSLATE, TextFilter.caption("See you tomorrow", "", "", "zh"))
        assertEquals(Caption.ORIGINAL_ONLY, TextFilter.caption("明天见", "", "", "zh"))
        assertEquals(Caption.TRANSLATE, TextFilter.caption("また明日", "ja", "Speech", "zh"))
        // nothing to translate in digits and symbols
        assertEquals(Caption.ORIGINAL_ONLY, TextFilter.caption("2024", "en", "Speech", "zh"))
        assertEquals(Caption.ORIGINAL_ONLY, TextFilter.caption("3.5%", "", "", "zh"))
    }

    @Test
    fun resumedDownloadMustContinueWhereThePartEnds() {
        val size = 1_000L
        MtModels.checkRange("bytes 400-999/1000", 400, size)
        MtModels.checkRange("bytes 400-999/*", 400, size)
        assertThrows(IOException::class.java) { MtModels.checkRange("bytes 0-999/1000", 400, size) }
        assertThrows(IOException::class.java) { MtModels.checkRange("bytes 400-1199/1200", 400, size) }
        assertThrows(IOException::class.java) { MtModels.checkRange(null, 400, size) }
    }

    @Test
    fun keyboard() {
        assertTrue(TextFilter.keyboardNeedsTranslation("明天下午三点开会"))
        assertTrue(TextFilter.keyboardNeedsTranslation("用 GitHub 提交"))
        assertFalse(TextFilter.keyboardNeedsTranslation("OK 123"))
        assertFalse(TextFilter.keyboardNeedsTranslation("，。"))
    }

    @Test
    fun backgroundKeepsWholeRecentSentences() {
        assertEquals("b c", TextFilter.background(listOf("a", "b", "c"), max = 2))
        assertEquals("", TextFilter.background(listOf("x".repeat(200)), max = 120))
        assertEquals("one two", TextFilter.background(listOf("", "one", "two")))
    }
}
