package io.github.capsopasme.assistant

import io.github.capsopasme.assistant.action.OwnPages
import io.github.capsopasme.assistant.vis.AssistTriggerReceiver.Companion.decide
import io.github.capsopasme.assistant.vis.AssistTriggerReceiver.Step
import io.github.capsopasme.assistant.vis.GestureLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureTest {
    @Test
    fun whatAGestureDoes() {
        assertEquals(Step.SHOW, decide(enabled = true, locked = false, open = false))
        assertEquals(Step.ALREADY_OPEN, decide(enabled = true, locked = false, open = true))
        // never on the lock screen, never when switched off
        for (open in listOf(true, false)) {
            assertEquals(Step.LOCKED, decide(enabled = true, locked = true, open = open))
            assertEquals(Step.OFF, decide(enabled = false, locked = false, open = open))
        }
        // every way of not opening says why
        for (s in Step.entries) if (s != Step.SHOW) assertTrue(s.why.isNotEmpty())
    }

    @Test
    fun theLogKeepsAFailureForAWhile() {
        // the outcome replaces "arrived", it doesn't add a line
        var log = GestureLog.put(GestureLog.put("", "t0 ", "arrived"), "t0 ", "bad")
        assertEquals("t0 bad", log)
        for (i in 1..7) log = GestureLog.put(log, "t$i ", "ok")
        assertEquals("t7 ok", log.lines().first())
        assertEquals("t0 bad", log.lines().last())
        assertEquals(8, GestureLog.put(log, "t8 ", "ok").lines().size)
    }

    @Test
    fun ownWeatherPage() {
        for (n in listOf("天气", "天气预报", "天气app", "天气页面", "助手的天气", "天气详情", "天气曲线", " 天气。")) assertTrue(n, OwnPages.isWeather(n))
        for (n in listOf("微信", "杭州天气", "天气通", "墨迹天气", "彩云天气", "")) assertFalse(n, OwnPages.isWeather(n))
    }
}
