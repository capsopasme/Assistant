package io.github.capsopasme.assistant.translate

/**
 * What is worth translating. Pure functions (unit tested): recognized sentences from SenseVoice
 * (language and audio event come with each sentence) and keyboard text.
 */
object TextFilter {
    /** SenseVoice's "<|zh|><|NEUTRAL|><|Speech|>" style tags, should any reach us */
    private val TAG = Regex("<\\|[^|<>]{1,24}\\|>")

    /** the sentence without recognizer tags and surrounding space */
    fun clean(text: String): String = text.replace(TAG, "").trim()

    /** at least one letter or digit in any script (not just punctuation, "嗯" is still a letter) */
    fun hasContent(text: String): Boolean = text.any { Character.isLetterOrDigit(it) }

    fun cjkCount(text: String): Int = text.count { isCjk(it) }

    fun isCjk(c: Char): Boolean {
        val b = Character.UnicodeBlock.of(c)
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
    }

    private fun isKana(c: Char) = c in '぀'..'ヿ'
    private fun isHangul(c: Char) = c in '가'..'힯' || c in 'ᄀ'..'ᇿ'

    /** language family of a code: Chinese variants count as one ("zh", "yue", "zh-Hant") */
    fun family(code: String): String = when {
        code.startsWith("zh") || code == "yue" -> "zh"
        else -> code.substringBefore('-')
    }

    /**
     * The language a text is most likely in, from its script alone; "" if it can't tell. A Latin
     * word weighs about as much as one or two Chinese characters ("用 iPhone 拍的" is Chinese).
     */
    fun guessLang(text: String): String {
        var han = 0; var kana = 0; var hangul = 0; var words = 0
        var inWord = false
        for (c in text) {
            val latin = c in 'A'..'Z' || c in 'a'..'z'
            if (latin && !inWord) words++
            inWord = latin
            when {
                isKana(c) -> kana++
                isHangul(c) -> hangul++
                isCjk(c) -> han++
            }
        }
        val latin = words * 1.5
        val total = han + kana + hangul + latin
        if (total == 0.0) return ""
        return when {
            kana > 0 && kana * 5 >= han -> "ja"
            hangul * 2 >= total -> "ko"
            han * 2 >= total -> "zh"
            latin * 2 >= total -> "en"
            else -> ""
        }
    }

    /** audio events that are not speech (SenseVoice); text under them is usually a mis-hearing */
    private val NON_SPEECH = setOf("BGM", "Laughter", "Applause", "Cry", "Sneeze", "Breath", "Cough")

    enum class Caption { SKIP, ORIGINAL_ONLY, TRANSLATE }

    /**
     * What to do with a recognized sentence for captions into [target]: skip it (noise, nothing
     * said), show it as it is (already in the target language), or translate it. [lang] and [event]
     * are SenseVoice's ("" when unknown).
     */
    fun caption(text: String, lang: String, event: String, target: String): Caption {
        val t = clean(text)
        if (!hasContent(t)) return Caption.SKIP
        if (lang == "nospeech") return Caption.SKIP
        val letters = t.count { Character.isLetter(it) }
        // a word or two under music or laughter: mostly hallucinated, no use translating
        if (event.trim('<', '|', '>') in NON_SPEECH && letters < 6) return Caption.SKIP
        // only digits and symbols ("2024", "3.5%"): the same in every language
        if (letters == 0) return Caption.ORIGINAL_ONLY
        val l = lang.ifEmpty { guessLang(t) }
        if (l.isNotEmpty() && family(l) == family(target)) return Caption.ORIGINAL_ONLY
        return Caption.TRANSLATE
    }

    /** keyboard 中→英: only text that has Chinese in it is sent to the model; the rest stays as typed */
    fun keyboardNeedsTranslation(text: String): Boolean = cjkCount(text) > 0

    /**
     * Previous sentences as background for the next caption: the last [max] chars of what was said,
     * whole sentences only.
     */
    fun background(previous: List<String>, max: Int = 120): String {
        val out = ArrayList<String>()
        var n = 0
        for (s in previous.asReversed()) {
            val c = clean(s)
            if (c.isEmpty()) continue
            if (n + c.length > max) break
            out += c
            n += c.length
        }
        return out.asReversed().joinToString(" ")
    }
}
