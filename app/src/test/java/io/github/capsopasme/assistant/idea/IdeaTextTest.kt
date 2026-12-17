package io.github.capsopasme.assistant.idea

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class IdeaTextTest {
    @Test fun exportIsOldestFirstWithDates() {
        val ideas = listOf(Idea(2, "后一个", 86_400_000L), Idea(1, "先一个\n两行", 0L))
        assertEquals(
            "1970-01-01 00:00\n先一个\n两行\n\n1970-01-02 00:00\n后一个",
            IdeaText.export(ideas, TimeZone.getTimeZone("UTC")),
        )
    }

    @Test fun silenceAloneNeverFinishes() {
        assertFalse(IdeaText.finished(60_000, lastFinalAt = 0, partialPending = false, lastPartialAt = 0, lastLoudAt = 0))
        // only a filler came back ("嗯。"): still waiting for the idea
        assertFalse(IdeaText.finished(60_000, lastFinalAt = 0, partialPending = false, lastPartialAt = 1_000, lastLoudAt = 0))
    }

    @Test fun finishesAfterAPause() {
        assertFalse(IdeaText.finished(12_999, lastFinalAt = 10_000, partialPending = false, lastPartialAt = 9_500, lastLoudAt = 9_800))
        assertTrue(IdeaText.finished(13_000, lastFinalAt = 10_000, partialPending = false, lastPartialAt = 9_500, lastLoudAt = 9_800))
    }

    @Test fun talkingOnHoldsItOpenButNoiseNotForEver() {
        // speaking again, nothing recognized yet
        assertFalse(IdeaText.finished(13_500, lastFinalAt = 10_000, partialPending = false, lastPartialAt = 9_500, lastLoudAt = 13_400))
        // steady noise: it ends all the same
        assertTrue(IdeaText.finished(16_000, lastFinalAt = 10_000, partialPending = false, lastPartialAt = 9_500, lastLoudAt = 15_900))
    }

    @Test fun aPendingSentenceIsWaitedFor() {
        assertFalse(IdeaText.finished(13_999, lastFinalAt = 0, partialPending = true, lastPartialAt = 10_000, lastLoudAt = 10_000))
        assertTrue(IdeaText.finished(14_000, lastFinalAt = 0, partialPending = true, lastPartialAt = 10_000, lastLoudAt = 10_000))
        // noise holds it for a moment longer, not for ever
        assertFalse(IdeaText.finished(14_500, lastFinalAt = 0, partialPending = true, lastPartialAt = 10_000, lastLoudAt = 14_000))
        assertTrue(IdeaText.finished(15_000, lastFinalAt = 0, partialPending = true, lastPartialAt = 10_000, lastLoudAt = 14_900))
    }
}
