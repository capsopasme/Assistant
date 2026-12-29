package io.github.capsopasme.assistant.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MineVpnTest {

    /** Must match the applicationId, receiver and action in MineReal's manifest, or every command goes nowhere. */
    @Test fun targetsMineReal() {
        assertEquals("com.capsopasme.minereal", MineVpn.PKG)
        assertEquals(
            "am broadcast -n com.capsopasme.minereal/.vpn.ControlReceiver -a com.capsopasme.minereal.action.CONTROL --es cmd on -f 0x10000000",
            MineVpn.command("on"),
        )
    }

    @Test fun parsesReply() {
        val out = """
            Broadcasting: Intent { act=com.capsopasme.minereal.action.CONTROL flg=0x10400000 cmp=com.capsopasme.minereal/.vpn.ControlReceiver (has extras) }
            Broadcast completed: result=1, data="{"state":"STARTED","node":"香港 \"01\"","error":""}"
        """.trimIndent()
        val r = MineVpn.parse(out)!!
        assertEquals(MineVpn.OK, r.code)
        assertTrue(r.on)
        assertEquals("香港 \"01\"", r.node)
    }

    @Test fun failureCarriesError() {
        val r = MineVpn.parse("""Broadcast completed: result=5, data="{"state":"STOPPED","node":"","error":"没有可用节点"}"""")!!
        assertEquals(MineVpn.FAILED, r.code)
        assertEquals("没有可用节点", r.error)
    }

    @Test fun oldVersionWithoutReceiver() {
        assertNull(MineVpn.parse("Broadcasting: Intent { … }\nBroadcast completed: result=0"))
        assertNull(MineVpn.parse("su: permission denied"))
    }
}
