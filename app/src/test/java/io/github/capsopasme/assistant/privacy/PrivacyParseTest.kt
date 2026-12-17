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

    @Test fun locationUsers() {
        assertEquals(listOf(0), PrivacyParse.locationUsers("0 true\n999 false\n"))
        assertEquals(listOf(0, 999), PrivacyParse.locationUsers("0 true\n999 true"))
        assertEquals(emptyList<Int>(), PrivacyParse.locationUsers("0 \n999 Exception"))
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

    @Test fun cameraHalStartRequests() {
        val bg = "vendor.xiaomi.hardware.bgservice@1.0::IBGService/default"
        val from = "from pid: 1401 (/system/system_ext/bin/hwservicemanager)"
        // as on the Xiaomi 13: bgservice asked for twice, right after each start
        val dmesg = listOf(
            "[64874.360202] init: Control message: Processed ctl.start for 'vendor.camera-provider' from pid: 31096 (setprop ctl.start vendor.camera-provider)",
            "[64878.834625] init: starting service 'vendor.camera-provider'...",
            "[64878.839738] init: Control message: Processed ctl.interface_start for '$bg' $from",
            "[64878.840236] init: Control message: Processed ctl.interface_start for '$bg' $from",
            "[64879.000000] init: starting service 'other'...",
            "[64879.000100] init: Control message: Processed ctl.start for 'other' from pid: 1 (x)",
        ).joinToString("\n")
        val req = PrivacyParse.startRequests(dmesg, listOf("vendor.camera-provider"))
        assertEquals(listOf("ctl.interface_start for '$bg' $from"), req)
        assertEquals(listOf(bg), PrivacyParse.hidlNames(req))
        assertTrue(PrivacyParse.startRequests(dmesg, listOf("vendor.nothing")).isEmpty())
        // a plain setprop start names no interface
        val byName = PrivacyParse.startRequests(
            "[1.0] init: starting service 'vendor.camera-provider'...\n" +
                "[1.1] init: Control message: Processed ctl.start for 'vendor.camera-provider' from pid: 2 (setprop)",
            listOf("vendor.camera-provider"),
        )
        assertEquals(1, byName.size)
        assertTrue(PrivacyParse.hidlNames(byName).isEmpty())
    }

    @Test fun hidlClients() {
        val bg = "vendor.xiaomi.hardware.bgservice@1.0::IBGService/default"
        assertEquals("", PrivacyParse.hidlClients("$bg\n", listOf(bg)))
        assertEquals("", PrivacyParse.hidlClients("$bg   \n", listOf(bg)))
        assertEquals("com.example.app;system_server", PrivacyParse.hidlClients("$bg    com.example.app;system_server\n", listOf(bg)))
        assertEquals("com.example.app", PrivacyParse.hidlClients("$bg\tcom.example.app\n", listOf(bg)))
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
        // the microphone cut-off belongs to the recctl module: switched off through it, and the
        // system's (ignored) privacy toggle is no longer touched
        assertTrue(s.contains("[ -f \"\$D/mic_shield\" ] && [ -x \"\$R\" ] && \"\$R\" mic off"))
        assertFalse(s.contains("microphone"))
        assertFalse(s.contains("\${'$'}"))
    }

    @Test
    fun cameraHalPidsFromPsSkipTheUsbProvider() {
        // Xiaomi 13, HyperOS 3: the phone's provider and the external (USB) one
        val ps = """
              PID NAME
             1989 android.hardware.camera.provider@2.7-external-service
             2412 vendor.qti.camera.provider-service_64
             3341 cameraserver
        """.trimIndent()
        assertEquals(listOf(2412), PrivacyParse.cameraHalPids(ps))
    }

    @Test
    fun cpuTicksSumUserAndSystemTime() {
        val out = "2412 2412 (provider-servic) S 1 2412 0 0 -1 1077936384 9054 0 0 0 731 412 0 0 -2 0 33 0 2189 9876543 1234\n" +
            "77 77 (we ird) name) R 1 77 0 0 -1 0 0 0 0 0 5 6 0 0"
        assertEquals(mapOf(2412 to 1143L, 77 to 11L), PrivacyParse.cpuTicks(out))
    }

    @Test
    fun rcInterfacesListWhatTheHalProcessAlsoServes() {
        val rc = """
            service vendor.camera-provider /odm/bin/hw/vendor.qti.camera.provider-service_64
                interface aidl android.hardware.camera.provider.ICameraProvider/vendor_qti/0
                interface vendor.qti.hardware.camera.postproc@1.0::IPostProcService camerapostprocservice
                interface vendor.qti.hardware.camera.aon@1.0::IAONService aoncameraservice
                interface vendor.qti.hardware.camera.aon@1.1::IAONService aoncameraservice
                interface vendor.xiaomi.hardware.bgservice@1.0::IBGService default
                interface vendor.xiaomi.hardware.quickcamera@1.0::IQuickCameraService default
                class hal
        """.trimIndent()
        assertEquals(listOf("ICameraProvider", "postproc", "aon", "bgservice", "quickcamera"), PrivacyParse.rcInterfaces(rc))
    }
}
