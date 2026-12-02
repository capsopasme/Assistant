package io.github.capsopasme.assistant.privacy

/**
 * Parsing of the shell output the privacy shields depend on. Pure Kotlin, unit-tested: the formats
 * differ between Android versions and ROMs, so every parser tolerates the variants and says
 * "don't know" (null / empty) rather than guessing.
 */
object PrivacyParse {

    /** `pm list users`: "UserInfo{0:机主:c13} running", "UserInfo{999:XSpace:801010}" → [0, 999] */
    fun users(out: String): List<Int> {
        val ids = Regex("UserInfo\\{(\\d+):").findAll(out).mapNotNull { it.groupValues[1].toIntOrNull() }.toMutableList()
        if (0 !in ids) ids.add(0, 0)
        return ids.distinct()
    }

    /**
     * Init services that run the phone's own cameras: name contains both "camera" and "provider",
     * but not the external (USB / UVC webcam) provider and never cameraserver itself.
     * Input: `getprop` lines like "[init.svc.vendor.camera-provider]: [running]".
     */
    fun cameraHals(getprop: String): List<String> =
        Regex("^\\[init\\.svc\\.([^\\]]+)]:", RegexOption.MULTILINE).findAll(getprop)
            .map { it.groupValues[1] }
            .filter { n ->
                val l = n.lowercase()
                "camera" in l && "provider" in l && !Regex("uvc|external|usb|ext-|-ext\\b").containsMatchIn(l)
            }
            .distinct().toList()

    /** the state of one init service from `getprop init.svc.NAME`: "running", "stopped", "restarting"… */
    fun svcState(out: String): String = out.trim().lines().lastOrNull()?.trim().orEmpty()

    /** Packages holding a camera right now, from `dumpsys media.camera`. */
    fun cameraClients(dump: String): List<String> =
        Regex("Client (?:[Pp]ackage(?: [Nn]ame)?):\\s*([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)")
            .findAll(dump).map { it.groupValues[1] }.distinct().toList()

    /**
     * Software toggle state of a sensor from `dumpsys sensor_privacy`, for user [user]:
     * true / false, or null when the dump doesn't say (an untouched toggle isn't listed at all,
     * which means off — but a format we don't know looks the same, so the caller decides).
     *
     * Known shapes (text proto dump), one block per toggle:
     *   user_id=0 … sensor=MICROPHONE … is_enabled=true … toggle_type=SOFTWARE
     *   or "state_type=ENABLED" instead of "is_enabled", or "enabled=true".
     */
    fun sensorToggle(dump: String, sensor: String, user: Int = 0): Boolean? {
        var currentUser = 0
        var inToggle = false
        var sensorHit = false
        var enabled: Boolean? = null
        var software = true
        var result: Boolean? = null
        fun close() {
            if (inToggle && sensorHit && software && enabled != null && result == null) result = enabled
            inToggle = false; sensorHit = false; enabled = null; software = true
        }
        val want = sensor.lowercase()
        for (raw in dump.lines()) {
            val line = raw.trim()
            Regex("^user_?id\\s*[=:]\\s*(\\d+)", RegexOption.IGNORE_CASE).find(line)?.let {
                close()
                currentUser = it.groupValues[1].toInt()
                return@let
            }
            if (currentUser != user) continue
            val sm = Regex("^sensor\\s*[=:]\\s*([A-Za-z_]+)", RegexOption.IGNORE_CASE).find(line)
            if (sm != null) {
                close()
                inToggle = true
                sensorHit = sm.groupValues[1].lowercase() == want
                continue
            }
            if (!inToggle) continue
            Regex("^(?:is_)?enabled\\s*[=:]\\s*(true|false)", RegexOption.IGNORE_CASE).find(line)?.let {
                enabled = it.groupValues[1].equals("true", ignoreCase = true)
            }
            Regex("^state_type\\s*[=:]\\s*([A-Za-z_]+)", RegexOption.IGNORE_CASE).find(line)?.let {
                enabled = it.groupValues[1].equals("ENABLED", ignoreCase = true)
            }
            Regex("^toggle_type\\s*[=:]\\s*([A-Za-z_]+)", RegexOption.IGNORE_CASE).find(line)?.let {
                software = !it.groupValues[1].equals("HARDWARE", ignoreCase = true)
            }
        }
        close()
        return result
    }

    /** `name=value` lines (our own `echo "k=$(settings get …)"`) → map; "null" stays "null" */
    fun keyValues(out: String): Map<String, String> =
        out.lines().mapNotNull { l ->
            val i = l.indexOf('=')
            if (i > 0) l.substring(0, i).trim() to l.substring(i + 1).trim() else null
        }.toMap()
}
