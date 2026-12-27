package io.github.capsopasme.assistant

import io.github.capsopasme.assistant.action.OwnPages
import io.github.capsopasme.assistant.vis.AssistTriggerReceiver.Companion.decide
import io.github.capsopasme.assistant.vis.AssistTriggerReceiver.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureTest {
    @Test
    fun whatAGestureDoes() {
        assertEquals(Step.SHOW, decide(enabled = true, locked = false, open = false, bound = true))
        // the system lost the service: connect it again instead of giving up
        assertEquals(Step.REBIND, decide(enabled = true, locked = false, open = false, bound = false))
        assertEquals(Step.ALREADY_OPEN, decide(enabled = true, locked = false, open = true, bound = true))
        // never on the lock screen, never when switched off, whatever else is wrong
        for (open in listOf(true, false)) for (bound in listOf(true, false)) {
            assertEquals(Step.LOCKED, decide(enabled = true, locked = true, open = open, bound = bound))
            assertEquals(Step.OFF, decide(enabled = false, locked = false, open = open, bound = bound))
        }
        // every way of not opening says why
        for (s in Step.entries) if (s != Step.SHOW && s != Step.REBIND) assertTrue(s.why.isNotEmpty())
    }

    @Test
    fun ownWeatherPage() {
        for (n in listOf("天气", "天气预报", "天气app", "天气页面", "助手的天气", "天气详情", "天气曲线", " 天气。")) assertTrue(n, OwnPages.isWeather(n))
        for (n in listOf("微信", "杭州天气", "天气通", "墨迹天气", "彩云天气", "")) assertFalse(n, OwnPages.isWeather(n))
    }
}
