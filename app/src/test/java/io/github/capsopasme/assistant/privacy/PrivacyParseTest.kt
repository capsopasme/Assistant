package io.github.capsopasme.assistant.privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyParseTest {

    @Test fun users() {
        assertEquals(listOf(0, 999), PrivacyParse.users("Users:\n\tUserInfo{0:机主:c13} running\n\tUserInfo{999:XSpace:801010} running\n"))
        assertEquals(listOf(0), PrivacyParse.users("Users:\n\tUserInfo{0:Owner:c13} running"))
        // unreadable output: user 0 is always there
        assertEquals(listOf(0), PrivacyParse.users(""))
    }

    @Test fun cameraHalsOfTheXiaomi13() {
        val getprop = """
            [init.svc.cameraserver]: [running]
            [init.svc.gnss_service]: [running]
            [init.svc.vendor.camera-provider]: [running]
            [init.svc.vendor.camera-provider-2-7-ext-uvc]: [running]
            [init.svc_debug_pid.vendor.camera-provider]: [2271]
        """.trimIndent()
        assertEquals(listOf("vendor.camera-provider"), PrivacyParse.cameraHals(getprop))
        assertEquals(
            listOf("vendor.qti.camera.provider", "vendor.camera-provider-2-7"),
            PrivacyParse.cameraHals("[init.svc.vendor.qti.camera.provider]: [running]\n[init.svc.vendor.camera-provider-2-7]: [stopped]\n[init.svc.vendor.camera-provider-external]: [running]"),
        )
        assertTrue(PrivacyParse.cameraHals("[init.svc.cameraserver]: [running]").isEmpty())
    }

    @Test fun cameraClients() {
        val dump = """
            == Service global info: ==
            Number of camera devices: 5
            Active Camera Clients:
            [
            (Camera ID: 0, Cost: 100, PID: 12345, Score: 0, State: 2User Id: 0, Client Package Name: com.android.camera, Conflicting Client Devices: {})
            ]
            == Camera device 0 dynamic info: ==
              Device 0 is open. Client instance dump:
                Client priority score: 0 state: 2
                Client PID: 12345
                Client package: com.android.camera
        """.trimIndent()
        assertEquals(listOf("com.android.camera"), PrivacyParse.cameraClients(dump))
        assertTrue(PrivacyParse.cameraClients("Number of camera devices: 5\n  Device 0 is closed, no client instance").isEmpty())
    }

    @Test fun sensorToggle() {
        // the Xiaomi 13 with no toggle ever set: nothing listed
        val empty = "SENSOR PRIVACY MANAGER STATE (dumpsys sensor_privacy)\n{\n  storage_implementation=com.android.server.sensorprivacy.SensorPrivacyStateControllerImpl\n}"
        assertNull(PrivacyParse.sensorToggle(empty, "MICROPHONE"))
        val on = """
            SENSOR PRIVACY MANAGER STATE (dumpsys sensor_privacy)
            {
              storage_implementation=com.android.server.sensorprivacy.SensorPrivacyStateControllerImpl
              users=[
                {
                  user_id=0
                  toggles=[
                    {
                      sensor=MICROPHONE
                      is_enabled=true
                      toggle_type=SOFTWARE
                      last_change=1764660000000
                    }
                    {
                      sensor=CAMERA
                      state_type=DISABLED
                      toggle_type=SOFTWARE
                    }
                    {
                      sensor=CAMERA
                      is_enabled=true
                      toggle_type=HARDWARE
                    }
                  ]
                }
                {
                  user_id=999
                  toggles=[
                    {
                      sensor=CAMERA
                      is_enabled=true
                      toggle_type=SOFTWARE
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        assertEquals(true, PrivacyParse.sensorToggle(on, "MICROPHONE"))
        assertEquals(false, PrivacyParse.sensorToggle(on, "CAMERA")) // the hardware toggle doesn't count
        assertEquals(true, PrivacyParse.sensorToggle(on, "CAMERA", user = 999))
        assertNull(PrivacyParse.sensorToggle(on, "MICROPHONE", user = 999))
        val other = "user_id: 0\nsensor: MICROPHONE\nenabled: false\n"
        assertEquals(false, PrivacyParse.sensorToggle(other, "microphone"))
    }

    @Test fun keyValues() {
        val kv = PrivacyParse.keyValues("wifi_scan_always_enabled=1\nble_scan_always_enabled=null\nassisted_gps_enabled=0\n")
        assertEquals("1", kv["wifi_scan_always_enabled"])
        assertEquals("null", kv["ble_scan_always_enabled"])
        assertFalse(kv.containsKey("nothing"))
    }

    @Test fun bootScriptMentionsItsPackageAndUndoesOnUninstall() {
        val s = PrivacyGuard.bootScript("io.github.capsopasme.assistant")
        assertTrue(s.startsWith("#!/system/bin/sh"))
        assertTrue(s.contains("/data/app/*/io.github.capsopasme.assistant-*"))
        assertTrue(s.contains("cmd sensor_privacy disable \"\$u\" camera"))
        assertTrue(s.contains("setprop ctl.stop \"\$s\""))
        assertFalse(s.contains("\${'$'}"))
    }
}
