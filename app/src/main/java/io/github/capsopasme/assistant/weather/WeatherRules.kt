package io.github.capsopasme.assistant.weather

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** When something is worth a notification. Pure (data and clock in, decision out), so every rule is unit-tested. */

/** A spell of rain or snow within the two hours the minute forecast covers. */
data class RainEvent(
    val start: Long,
    /** null: goes on past the end of the forecast */
    val end: Long?,
    val snow: Boolean,
    /** heaviest step, as mm per hour */
    val peak: Double,
    /** it is already falling */
    val now: Boolean,
)

object RainRule {
    private const val STEP = 5 * 60_000L
    /** mm in five minutes that counts as rain (0.36 mm/h): less is drizzle nobody notices, or noise */
    private const val WET = 0.03
    /** shorter dry gaps belong to the same spell */
    private const val GAP_STEPS = 3
    /** the same rain, seen again by a later refresh */
    const val SAME_EVENT_MS = 30 * 60_000L
    /** already raining: only worth saying if it goes on for a while */
    private const val MIN_LEFT_MS = 15 * 60_000L

    /** The first spell of at least two wet steps from [now] on; stored data may start in the past. */
    fun next(slots: List<RainSlot>, now: Long): RainEvent? {
        val s = slots.filter { it.at + STEP > now }
        var i = 0
        while (i < s.size) {
            if (s[i].mm < WET || (i + 1 < s.size && s[i + 1].mm < WET)) { i++; continue }
            if (i + 1 >= s.size) return null // a single wet step at the very end: the next refresh knows more
            var last = i
            var j = i + 1
            while (j < s.size && j - last <= GAP_STEPS) { if (s[j].mm >= WET) last = j; j++ }
            val spell = s.subList(i, last + 1)
            return RainEvent(
                start = s[i].at, end = if (last >= s.size - 1 - 1) null else s[last].at + STEP,
                snow = spell.count { it.snow } * 2 > spell.size, peak = spell.maxOf { it.mm } * 12, now = s[i].at <= now + STEP / 2,
            )
        }
        return null
    }

    /**
     * @param coveredUntil the end of the spell the user was last told about (0 = none)
     * @param gapMs how much later a spell must start to count as another one: at least the time
     *        between two refreshes, or steady rain would be announced again and again
     * @return whether to notify, and the new coveredUntil
     */
    fun decide(e: RainEvent?, now: Long, coveredUntil: Long, gapMs: Long): Pair<Boolean, Long> {
        if (e == null) return false to coveredUntil
        val until = e.end ?: (now + 2 * 3600_000L)
        val gap = maxOf(gapMs, SAME_EVENT_MS)
        // a clock set back must not silence this for good
        val covered = coveredUntil.takeIf { it < now + 24 * 3600_000L } ?: 0L
        if (e.start <= covered + gap) return false to maxOf(covered, until)
        if (e.now && until - now < MIN_LEFT_MS) return false to covered
        return true to until
    }

    /** rainfall grades per hour (GB/T 28592) */
    fun strength(e: RainEvent): String = if (e.snow) (if (e.peak < 1.0) "小雪" else if (e.peak < 3.0) "中雪" else "大雪")
    else when { e.peak < 1.6 -> "小雨"; e.peak < 7.0 -> "中雨"; e.peak < 15.0 -> "大雨"; else -> "暴雨" }
}

object DailyRule {
    /** the phone was off or offline at the set time: still worth showing for this long */
    private const val LATE_HOURS = 4L

    /** A summary in the evening is about the next day. */
    fun target(at: LocalTime, today: LocalDate): LocalDate = if (at.hour >= 17) today.plusDays(1) else today

    /** [day]: the forecast day to show; [since]: when it became due */
    data class Due(val day: LocalDate, val since: LocalDateTime)

    /** @param shown the forecast day shown last; @return null: nothing to show now */
    fun due(now: LocalDateTime, at: LocalTime, shown: LocalDate?): Due? {
        // just after midnight, a late evening time still belongs to yesterday
        for (day in listOf(now.toLocalDate(), now.toLocalDate().minusDays(1))) {
            val t = day.atTime(at)
            if (now < t || now >= t.plusHours(LATE_HOURS)) continue
            val target = target(at, day)
            return if (target == shown) null else Due(target, t)
        }
        return null
    }

    fun next(now: LocalDateTime, at: LocalTime): LocalDateTime = now.toLocalDate().atTime(at).let { if (it > now) it else it.plusDays(1) }
}

object QuietHours {
    fun at(t: LocalTime) = t.hour >= 23 || t.hour < 7
}

/** One notification and every alert message it has stood for: a warning is re-issued many times. */
data class PostedAlert(
    /** the notification's tag: the first message's id */
    val tag: String,
    val ids: Set<String>, val rank: Int, val sender: String, val eventCode: String,
    /** on screen as far as we know (or swiped away by the user, which must be respected) */
    val shown: Boolean,
    val until: Long,
)

object AlertRule {
    /** [loud]: a new warning, or one that got more serious; the rest only updates what is there */
    data class Post(val alert: Alert, val tag: String, val loud: Boolean)
    data class Plan(val post: List<Post>, val cancel: List<String>, val state: List<PostedAlert>)

    /** what is in force: no cancellations, nothing expired, nothing a newer message replaces; worst first */
    fun active(all: List<Alert>, now: Long): List<Alert> {
        val replaced = all.flatMapTo(HashSet()) { it.supersedes }
        return all.filter { it.type != "cancel" && it.id !in replaced && (it.expires == null || it.expires > now) }
            .distinctBy { it.id }.sortedWith(compareByDescending<Alert> { it.rank }.thenByDescending { it.issued })
    }

    fun plan(all: List<Alert>, posted: List<PostedAlert>, now: Long): Plan {
        val active = active(all, now)
        val ids = active.mapTo(HashSet()) { it.id }
        val left = posted.filter { it.until > now }.toMutableList()
        val post = ArrayList<Post>()
        val state = ArrayList<PostedAlert>()
        for (a in active) {
            val old = left.firstOrNull { a.id in it.ids || a.supersedes.any { s -> s in it.ids } }
                // re-issued without saying what it replaces: same office, same hazard, and the old one is gone
                ?: left.firstOrNull { a.eventCode.isNotEmpty() && it.sender == a.sender && it.eventCode == a.eventCode && it.ids.none { i -> i in ids } }
            if (old != null) left -= old
            val tag = old?.tag ?: a.id
            val known = old != null && a.id in old.ids
            if (!known || !old!!.shown) post += Post(a, tag, loud = old == null || a.rank > old.rank)
            state += PostedAlert(
                tag, old?.ids.orEmpty().toList().takeLast(20).toSet() + a.id + a.supersedes, a.rank, a.sender, a.eventCode, true,
                // remembered a while after its end, in case the list comes back incomplete once
                maxOf(a.expires ?: (now + DAY), now) + HOUR,
            )
        }
        // no longer in the list: lifted, replaced or over
        val cancel = left.filter { it.shown }.map { it.tag } + posted.filter { it.until <= now }.map { it.tag }
        state += left.map { it.copy(shown = false) }
        return Plan(post, cancel, state)
    }

    fun save(s: List<PostedAlert>): String = JSONArray().apply {
        for (p in s) put(
            JSONObject().put("tag", p.tag).put("ids", JSONArray(p.ids)).put("rank", p.rank).put("sender", p.sender)
                .put("event", p.eventCode).put("shown", p.shown).put("until", p.until)
        )
    }.toString()

    fun load(s: String?): List<PostedAlert> = runCatching {
        val a = JSONArray(s!!)
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val ids = o.getJSONArray("ids")
            PostedAlert(
                o.getString("tag"), (0 until ids.length()).mapTo(LinkedHashSet()) { ids.getString(it) }, o.getInt("rank"),
                o.optString("sender"), o.optString("event"), o.getBoolean("shown"), o.getLong("until"),
            )
        }
    }.getOrDefault(emptyList())

    private const val HOUR = 3600_000L
    private const val DAY = 24 * HOUR
}
