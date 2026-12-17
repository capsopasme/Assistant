package io.github.capsopasme.assistant.idea

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class Idea(val id: Long, val text: String, val created: Long)

/** The plain parts of the idea notes: the export text and when a dictation is over. */
object IdeaText {
    /** quiet for this long after something was heard: the idea is complete (people pause to think) */
    const val QUIET_MS = 3_000L
    /** a sentence is being recognized but no result comes: stop waiting for it */
    private const val PARTIAL_STALE_MS = 4_000L
    /** steady noise must not keep the recording open for ever */
    private const val LOUD_HOLD_MAX_MS = 5_000L

    /** every idea with its date, oldest first: what "复制全部" puts on the clipboard */
    fun export(ideas: List<Idea>, zone: TimeZone = TimeZone.getDefault()): String {
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).apply { timeZone = zone }
        return ideas.sortedWith(compareBy<Idea> { it.created }.thenBy { it.id })
            .joinToString("\n\n") { "${f.format(Date(it.created))}\n${it.text}" }
    }

    /**
     * Has the speaker finished? Times are elapsedRealtime, 0 = not yet in this dictation.
     * Nothing recognized yet: never (the recognizer's idle stop ends a silent dictation).
     */
    fun finished(now: Long, lastFinalAt: Long, partialPending: Boolean, lastPartialAt: Long, lastLoudAt: Long): Boolean {
        if (lastFinalAt == 0L && lastPartialAt == 0L) return false
        if (partialPending) {
            val since = now - lastPartialAt
            return since >= PARTIAL_STALE_MS && (now - lastLoudAt >= QUIET_MS || since >= LOUD_HOLD_MAX_MS)
        }
        if (lastFinalAt == 0L) return false
        // talking on after a pause: loud but not recognized yet
        val loud = if (lastLoudAt > lastFinalAt && now - lastFinalAt < LOUD_HOLD_MAX_MS) lastLoudAt else 0L
        return now - maxOf(lastFinalAt, loud) >= QUIET_MS
    }
}
