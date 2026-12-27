package io.github.capsopasme.assistant

import io.github.capsopasme.assistant.record.RecCtl
import io.github.capsopasme.assistant.voice.MicCutoff
import io.github.capsopasme.assistant.voice.MicCutoff.Refusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicCutoffTest {
    private val pkg = "io.github.capsopasme.assistant"

    @Test
    fun listensOnlyUnlockedAndLetThrough() {
        // cut-off off: nothing changes, the lock screen included
        for (locked in listOf(false, true)) for (allowed in listOf(true, false, null)) {
            assertNull(MicCutoff.decide(cutOff = false, locked = locked, allowed = allowed))
        }
        assertNull(MicCutoff.decide(cutOff = true, locked = false, allowed = true))
        assertEquals(Refusal.NOT_LET_THROUGH, MicCutoff.decide(cutOff = true, locked = false, allowed = false))
        // the module didn't answer in time: tried, the module itself still decides
        assertNull(MicCutoff.decide(cutOff = true, locked = false, allowed = null))
        // never on the lock screen, whatever the module says
        for (allowed in listOf(true, false, null)) {
            assertEquals(Refusal.LOCKED, MicCutoff.decide(cutOff = true, locked = true, allowed = allowed))
        }
    }

    @Test
    fun moduleList() {
        val old = "io.github.capsopasme.audioinput,org.fcitx.fcitx5.android"
        assertTrue(RecCtl.listed("$old,$pkg\n", pkg))
        assertTrue(RecCtl.listed("$old, $pkg", pkg))
        assertFalse(RecCtl.listed("$old\n", pkg))
        assertFalse(RecCtl.listed("$old,$pkg.debug", pkg))
        // emptied by the user
        assertFalse(RecCtl.listed("\n", pkg))
        assertFalse(RecCtl.listed("", pkg))
    }
}
