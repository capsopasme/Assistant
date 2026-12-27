package io.github.capsopasme.assistant.privacy

import android.content.Context
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.capsopasme.assistant.record.RecCtl
import io.github.capsopasme.assistant.record.RecordState
import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** The three privacy shields behind the quick-settings tiles. */
enum class Shield(val key: String, val label: String, val tileLabel: String) {
    MIC("mic", "麦克风", "麦克风断流"),
    CAMERA("camera", "摄像头", "摄像头断流"),
    LOCATION("location", "定位", "定位深禁"),
}

/**
 * Microphone and camera cut-off, deep location off. All through root, each step read back.
 *
 * - **Microphone**: done by the recctl module (`recctl mic on|off`). HyperOS ignores the system's
 *   microphone privacy toggle, so the module mutes the microphone in the audio HAL and locks the
 *   mute: every app and system component records exact silence, playback is untouched. The module
 *   itself lets phone calls, WeChat / QQ calls, the voice input method and this app's dictation
 *   ([io.github.capsopasme.assistant.voice.MicCutoff]) through, and pushes its state
 *   ([RecordState]); the tile shows that state.
 * - **Cameras**: the camera privacy toggle first (instantly black frames for whoever is using a
 *   camera), then the camera HAL process is stopped, so nothing can drive the sensors at all: the
 *   system then has no cameras. The HAL is only ever stopped while no camera is open (a holder is
 *   asked to let go through cameraserver, the normal close path), so no session is torn down in the
 *   middle. While cut off, a camera reappearing (something restarted the HAL) stops it again, at
 *   most a few times; boot re-applies it through a KernelSU boot-completed script.
 * - **Location**: location off for every user, background Wi-Fi / Bluetooth scanning and assisted
 *   GPS off; what was there before is restored afterwards, but only where nobody changed it since.
 *   Emergency calls keep their location (the system's emergency bypass is not touched).
 *
 * One operation at a time ([mutex]); the desired state is kept in the app's preferences, the root
 * side only keeps flags for the boot script.
 */
object PrivacyGuard {
    private const val PREFS = "privacy"
    const val FLAG_DIR = "/data/adb/assistant/privacy"
    private const val BOOT_DIR = "/data/adb/boot-completed.d"
    private const val BOOT_SCRIPT = "$BOOT_DIR/assistant_privacy.sh"
    private val GLOBALS = listOf("wifi_scan_always_enabled", "ble_scan_always_enabled", "assisted_gps_enabled")
    const val KEY_LOC_ENFORCE = "privacy_loc_enforce"

    data class Result(val ok: Boolean, val message: String)
    data class TileView(val active: Boolean, val subtitle: String)

    private val mutex = Mutex()
    private val _changes = MutableStateFlow(0)
    /** bumps whenever a shield's state or note changes (tiles re-render) */
    val changes: StateFlow<Int> = _changes
    private val busy = ConcurrentHashMap<Shield, Boolean>()
    /** requests per shield: a request that a newer one for the same shield overtook is skipped */
    private val generation = ConcurrentHashMap<Shield, Int>()

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun wanted(ctx: Context, s: Shield): Boolean = sp(ctx).getBoolean(s.key, false)
    fun anyWanted(ctx: Context) = Shield.entries.any { wanted(ctx, it) }

    /**
     * What a tap on the tile does: true = cut off. Normally the opposite of [wanted]; but a
     * microphone cut-off the module reports as not in effect is still "wanted", and its tile says
     * "tap to retry" (`fail`) or "tap to switch over" (an old daemon still runs after a module
     * update): then a tap tries again (and a failed attempt switches it off).
     */
    fun tapBlocks(ctx: Context, s: Shield): Boolean =
        !wanted(ctx, s) || (
            s == Shield.MIC && RecordState.current?.let {
                (it.micShield && it.mic == "fail") || (it.micProto == 0 && RecordState.oldDaemon(it))
            } == true
        )
    private fun setWanted(ctx: Context, s: Shield, on: Boolean) = sp(ctx).edit().putBoolean(s.key, on).apply()
    private fun note(ctx: Context, s: Shield): String? = sp(ctx).getString(s.key + "_note", null)
    internal fun setNote(ctx: Context, s: Shield, note: String?) {
        sp(ctx).edit().putString(s.key + "_note", note).apply()
        bump()
    }
    fun bump() = _changes.update { it + 1 }

    fun locationOn(ctx: Context) = ctx.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    /** What a tile shows; cheap (no root), called whenever the panel is pulled down. */
    fun tileView(ctx: Context, s: Shield): TileView {
        busy[s]?.let { target -> return TileView(target, if (target) "正在断开…" else "正在恢复…") }
        val w = wanted(ctx, s)
        return when (s) {
            Shield.MIC -> when {
                !w -> TileView(false, "可用")
                else -> {
                    val st = RecordState.current
                    val text = RecordState.problem?.let { "⚠ $it" } ?: st?.let { RecordState.micText(it) }
                    TileView(true, text ?: note(ctx, s) ?: "已断开")
                }
            }
            Shield.CAMERA -> if (w) TileView(true, note(ctx, s) ?: "已断流") else TileView(false, "可用")
            Shield.LOCATION -> if (w) TileView(true, note(ctx, s) ?: "已深度关闭") else TileView(false, if (locationOn(ctx)) "定位开" else "定位关")
        }
    }

    /**
     * Turns a shield on ([block]) or off. Every outcome is logged; the tiles follow [changes]. Taps
     * in quick succession don't queue up: only the last target is carried out (a camera HAL is never
     * stopped and started back to back for nothing).
     */
    suspend fun set(ctx: Context, s: Shield, block: Boolean): Result {
        val app = ctx.applicationContext
        if (s == Shield.MIC && block) onMicBlocked(app)
        val mine = generation.merge(s, 1, Int::plus)!!
        busy[s] = block
        bump()
        var superseded = false
        return try {
            mutex.withLock {
                if (generation[s] != mine) {
                    superseded = true
                    Result(true, "已被后一次操作取代")
                } else if (!RootShell.available()) {
                    Result(false, "需要 root：在 KernelSU 管理器里给「助手」开启超级用户")
                } else when (s) {
                    Shield.MIC -> mic(app, block)
                    Shield.CAMERA -> camera(app, block)
                    Shield.LOCATION -> location(app, block, keepLocationOn = false)
                }
            }.also { if (!superseded) PrivacyLog.add(app, "${s.label} → ${if (block) "断开" else "恢复"}：${if (it.ok) "✓" else "✗"} ${it.message}") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PrivacyLog.add(app, "${s.label}：出错 ${e.javaClass.simpleName}: ${e.message}")
            Result(false, "${s.label}：出错了（${e.message ?: e.javaClass.simpleName}）")
        } finally {
            if (s == Shield.MIC) micSetAt = SystemClock.elapsedRealtime()
            if (generation[s] == mine) busy.remove(s)
            withContext(NonCancellable) {
                runCatching { mutex.withLock { syncBootScript(app) } }
                withContext(Dispatchers.Main) { PrivacyWatch.sync(app) }
            }
            bump()
        }
    }

    // --- users ------------------------------------------------------------------------------------

    private suspend fun users(): List<Int> =
        PrivacyParse.users(RootShell.run("pm list users 2>/dev/null || cmd user list", 8_000).out)

    /** the system's sensor privacy toggle; user 0 must take it, other users are best effort */
    private suspend fun sensorPrivacy(sensor: String, on: Boolean, users: List<Int>): Result {
        val verb = if (on) "enable" else "disable"
        val r = RootShell.run("cmd sensor_privacy $verb 0 $sensor", 8_000)
        if (!r.ok || BAD_OUTPUT.containsMatchIn(r.out)) {
            return Result(false, "系统不接受 $sensor 隐私开关（${r.out.ifBlank { "code ${r.code}" }.take(100)}）")
        }
        val others = users.filter { it != 0 }
        if (others.isNotEmpty()) {
            RootShell.run(others.joinToString("; ") { "cmd sensor_privacy $verb $it $sensor >/dev/null 2>&1" } + "; true", 8_000)
        }
        return Result(true, "")
    }

    private val BAD_OUTPUT = Regex("(?i)unknown command|invalid|exception|error|not supported|usage:")

    // --- microphone -------------------------------------------------------------------------------

    private suspend fun mic(ctx: Context, block: Boolean): Result {
        legacyMicCleanup(ctx)
        val r = RecCtl.mic(block)
        PrivacyLog.add(ctx, "麦克风：recctl mic ${if (block) "on" else "off"} → ${r.state?.let { "${it.mic} ${it.micWhy}".trim() } ?: "无状态"}${if (r.ok) "" else "（${r.message}）"}")
        if (block && !r.ok) {
            // not in effect: don't leave a cut-off that only looks on; the module drops it too
            if (r.state?.micShield == true) RecCtl.mic(false)
            setWanted(ctx, Shield.MIC, false)
            flag(MIC_FLAG, null)
            setNote(ctx, Shield.MIC, null)
            return Result(false, "麦克风没有断开：${r.message}")
        }
        if (!block && !r.ok) {
            // still on in the module (or unknown): the tile keeps showing what the module says
            return Result(false, "麦克风没有恢复：${r.message}")
        }
        setWanted(ctx, Shield.MIC, block)
        flag(MIC_FLAG, if (block) "1" else null)
        setNote(ctx, Shield.MIC, null)
        return if (block) {
            val why = r.state?.takeIf { it.mic == "open" }?.micWhy.orEmpty()
            Result(
                true,
                "麦克风已断开：在音频硬件层静音，系统组件也收不到声音；电话、微信/QQ 通话、语音输入法和助手听写会自动放行" +
                    if (why.isEmpty()) "" else "（当前${RecordState.micWhyText(why)}中，${if (why.startsWith("ime:")) "结束" else "挂断"}后断开）",
            )
        } else {
            Result(true, "麦克风已恢复")
        }
    }

    /** switched on: whatever is using the microphone right now ends, dictation can be started again */
    private fun onMicBlocked(ctx: Context) {
        io.github.capsopasme.assistant.caption.CaptionController.onMicBlocked(ctx)
        io.github.capsopasme.assistant.voice.VoiceInput.onMicBlocked()
    }

    @Volatile private var micSetAt = -60_000L

    /** the flag for the boot script: the module's cut-off was switched on from this app */
    private const val MIC_FLAG = "mic_shield"

    /**
     * Versions before the module took over drove the system's microphone privacy toggle (which
     * HyperOS ignores): switch it off once, for every user, so nothing is left of it.
     */
    private suspend fun legacyMicCleanup(ctx: Context) {
        if (sp(ctx).getBoolean("mic_legacy_cleaned", false)) return
        val us = users()
        RootShell.run(us.joinToString("; ") { "cmd sensor_privacy disable $it microphone >/dev/null 2>&1" } + "; true", 8_000)
        sp(ctx).edit().putBoolean("mic_legacy_cleaned", true).apply()
        PrivacyLog.add(ctx, "麦克风：已关闭旧版使用的系统麦克风隐私开关（用户 $us）")
    }

    /**
     * From the module's state push or a read: the module is the source of truth for the microphone
     * cut-off (it keeps its own flag across reboots, and `recctl mic` works from a shell too).
     * Adopts its on/off when it differs, unless a switch from this app is under way.
     */
    fun onRecctlState(ctx: Context, s: RecordState.Snapshot) {
        val app = ctx.applicationContext
        // pushes still on their way from before a switch made here would undo it for a moment
        val settled = SystemClock.elapsedRealtime() - micSetAt > 5_000
        if (s.daemon && s.micProto > 0 && busy[Shield.MIC] == null && settled && s.micShield != wanted(app, Shield.MIC)) {
            setWanted(app, Shield.MIC, s.micShield)
            setNote(app, Shield.MIC, null)
            PrivacyLog.add(app, "麦克风：录音模块报告断流${if (s.micShield) "已开启" else "已关闭"}，跟随")
            AppScope.launch {
                runCatching { mutex.withLock { flag(MIC_FLAG, if (s.micShield) "1" else null); syncBootScript(app) } }
            }
            if (s.micShield) onMicBlocked(app)
        }
        bump()
    }

    // --- cameras ----------------------------------------------------------------------------------

    private suspend fun camera(ctx: Context, block: Boolean): Result {
        // switched by hand: restarts are counted afresh
        restops.clear()
        val users = users()
        resetSavedUids(ctx)
        if (block) {
            // the torch first, while the HAL is still there to switch it off (otherwise the system
            // keeps showing it as on); then the black-frames toggle, then the HAL itself
            val torches = torchesOff(ctx)
            if (torches.isNotEmpty()) PrivacyLog.add(ctx, "摄像头：先关掉了手电筒（${torches.joinToString()}）")
            sensorPrivacy("camera", true, users).let { if (!it.ok) return it }
            setWanted(ctx, Shield.CAMERA, true)
            val hals = findHals()
            if (hals.isEmpty()) {
                setNote(ctx, Shield.CAMERA, "已遮黑（没找到相机服务）")
                flag("camera", "")
                return Result(true, "摄像头已遮黑（应用只能拿到黑画面），但没找到相机服务，没能彻底断流")
            }
            sp(ctx).edit().putString("camera_hals", hals.joinToString(" ")).apply()
            flag("camera", hals.joinToString("\n"))
            return cutCameras(ctx, hals, reason = "断开")
        }
        // restore: no longer wanted first, so the watch doesn't stop the HAL as it comes back
        setWanted(ctx, Shield.CAMERA, false)
        withContext(Dispatchers.Main) { PrivacyWatch.sync(ctx) }
        flag("camera", null)
        val hals = savedHals(ctx).ifEmpty { findHals() }
        if (hals.isNotEmpty()) {
            RootShell.run(hals.joinToString("; ") { "setprop ctl.start ${RootShell.q(it)}" }, 5_000)
            halStartedAt = SystemClock.elapsedRealtime()
            waitSvc(hals, "running", 4_000)
        }
        var back = waitCameras(ctx, present = true, timeoutMs = 6_000)
        if (!back && hals.isNotEmpty()) {
            PrivacyLog.add(ctx, "摄像头：相机服务启动后 6 秒还没有相机，重启 cameraserver")
            RootShell.run("setprop ctl.restart cameraserver", 5_000)
            back = waitCameras(ctx, present = true, timeoutMs = 6_000)
        }
        val off = sensorPrivacy("camera", false, users)
        setNote(ctx, Shield.CAMERA, null)
        return when {
            !off.ok -> Result(false, "相机服务已恢复，但隐私开关没关掉：${off.message}")
            back -> Result(true, "摄像头已恢复")
            else -> Result(false, "相机服务已启动，但系统里还没有出现相机，稍等或重启手机")
        }
    }

    /**
     * Stops the camera HAL once no camera is open. A camera in use is first released through
     * cameraserver (its holder's uid is marked idle: the normal close path); if it is still open
     * after a moment, the cut-off waits for [PrivacyWatch] to see it closed.
     */
    private suspend fun cutCameras(ctx: Context, hals: List<String>, reason: String): Result {
        // a HAL that was just (re)started is still probing its sensors and being enumerated by
        // cameraserver: let it finish first
        val sinceStart = SystemClock.elapsedRealtime() - halStartedAt
        if (sinceStart in 0 until HAL_SETTLE_MS) {
            waitCameras(ctx, present = true, timeoutMs = 4_000)
            delay(HAL_SETTLE_MS - (SystemClock.elapsedRealtime() - halStartedAt).coerceIn(0L, HAL_SETTLE_MS))
        }
        var idled = emptyList<String>()
        if (CameraUse.openIds(ctx).isNotEmpty()) {
            idled = PrivacyParse.cameraClients(RootShell.run("dumpsys media.camera", 8_000).out).filter { it != ctx.packageName }
            if (idled.isNotEmpty()) {
                saveUids(ctx, idled) // reset even if this process dies before it gets to do it
                // per user: the same package in the second space (999) is another uid
                val us = users()
                RootShell.run(
                    idled.flatMap { p -> us.map { u -> "cmd media.camera set-uid-state $p idle --user $u >/dev/null 2>&1" } }
                        .joinToString("; ") + "; true",
                    6_000,
                )
            }
            val closed = CameraUse.waitAllClosed(ctx, 2_500)
            PrivacyLog.add(ctx, "摄像头：有应用正在用相机（${idled.joinToString().ifEmpty { "未知" }}），${if (closed) "已让它正常关闭" else "2.5 秒内没有关闭"}")
            if (!closed) {
                resetUid(ctx, idled)
                setNote(ctx, Shield.CAMERA, "已遮黑·相机关闭后断流")
                return Result(true, "摄像头已遮黑；有应用正占着相机，它一关闭就自动断流")
            }
        }
        // closed is not finished: the HAL may still be tearing down a session or processing a photo
        // in the background (Xiaomi's bgservice lives in the same process). Wait until it is idle.
        val quiet = waitHalQuiet()
        if (!quiet) PrivacyLog.add(ctx, "摄像头：相机服务 4 秒内没有完全空闲，仍然继续")
        // last look right before stopping: an app opening a camera just now keeps it
        if (CameraUse.openIds(ctx).isNotEmpty()) {
            resetUid(ctx, idled)
            setNote(ctx, Shield.CAMERA, "已遮黑·相机关闭后断流")
            return Result(true, "摄像头已遮黑；有应用刚打开了相机，它一关闭就自动断流")
        }
        logHostedOnce(ctx, hals)
        val serverBefore = RootShell.run("pidof cameraserver", 3_000).out.trim()
        RootShell.run(hals.joinToString("; ") { "setprop ctl.stop ${RootShell.q(it)}" }, 5_000)
        val stopped = waitSvc(hals, "stopped", 3_000)
        // the idle mark kept the app from reopening the camera until the HAL was gone
        resetUid(ctx, idled)
        val gone = waitCameras(ctx, present = false, timeoutMs = 2_500)
        val serverAfter = RootShell.run("pidof cameraserver", 3_000).out.trim()
        if (serverBefore.isNotEmpty() && serverAfter.isNotEmpty() && serverBefore != serverAfter) {
            PrivacyLog.add(ctx, "摄像头：cameraserver 重启了（$serverBefore → $serverAfter），可能有应用在停止的瞬间打开了相机")
        }
        PrivacyLog.add(ctx, "摄像头：$reason，停止 ${hals.joinToString()} → ${if (stopped) "已停止" else "未确认停止"}，系统里的相机${if (gone) "已消失" else "还在"}")
        return if (stopped && gone) {
            setNote(ctx, Shield.CAMERA, "已断流")
            Result(true, "摄像头已断流：相机服务已停止，任何应用都用不了前后摄像头（控制中心的手电筒也暂时不可用）")
        } else {
            setNote(ctx, Shield.CAMERA, "已遮黑（相机服务未停）")
            Result(false, "摄像头已遮黑，但相机服务没有停下来（日志里有详情）")
        }
    }

    @Volatile private var halStartedAt = -HAL_SETTLE_MS
    private const val HAL_SETTLE_MS = 3_000L

    /** turns every torch off and waits for the system to confirm; returns the ids that were on */
    private suspend fun torchesOff(ctx: Context): List<String> {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return emptyList()
        val on = java.util.Collections.synchronizedSet(HashSet<String>())
        val main = Handler(Looper.getMainLooper())
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (enabled) on.add(cameraId) else on.remove(cameraId)
            }
        }
        return try {
            runCatching { cm.registerTorchCallback(cb, main) }.getOrElse { return emptyList() }
            delay(200) // the current states arrive right after registering
            val ids = on.toList()
            for (id in ids) runCatching { cm.setTorchMode(id, false) }
            val end = SystemClock.elapsedRealtime() + 1_000
            while (on.isNotEmpty() && SystemClock.elapsedRealtime() < end) delay(50)
            ids
        } finally {
            runCatching { cm.unregisterTorchCallback(cb) }
        }
    }

    /** the camera HAL processes use (almost) no CPU for two samples in a row; false after 4 s */
    private suspend fun waitHalQuiet(): Boolean {
        val pids = PrivacyParse.cameraHalPids(RootShell.run("ps -A -o PID,NAME", 5_000).out)
        if (pids.isEmpty()) return true
        val cmd = pids.joinToString("; ") { "echo \"$it $(cat /proc/$it/stat 2>/dev/null)\"" }
        var last = PrivacyParse.cpuTicks(RootShell.run(cmd, 3_000).out)
        var calm = 0
        val end = SystemClock.elapsedRealtime() + 4_000
        while (SystemClock.elapsedRealtime() < end) {
            delay(300)
            val now = PrivacyParse.cpuTicks(RootShell.run(cmd, 3_000).out)
            val busyTicks = now.entries.sumOf { (pid, t) -> t - (last[pid] ?: t) }
            last = now
            // 2 ticks (20 ms) of CPU in 300 ms: the occasional housekeeping, nothing being processed
            calm = if (busyTicks <= 2) calm + 1 else 0
            if (calm >= 2) return true
        }
        return false
    }

    private var hostedLogged = false

    /** once: what else lives in the HAL process (stopping it stops those too) */
    private suspend fun logHostedOnce(ctx: Context, hals: List<String>) {
        if (hostedLogged) return
        hostedLogged = true
        val rc = RootShell.run(
            hals.joinToString("; ") { svc ->
                "for f in /vendor/etc/init/*.rc /odm/etc/init/*.rc /system/etc/init/*.rc; do " +
                    "sed -n '/^service ${svc.replace("/", "")} /,/^service /p' \"\$f\" 2>/dev/null; done"
            },
            6_000,
        ).out
        val names = PrivacyParse.rcInterfaces(rc).filter { it != "ICameraProvider" }
        if (names.isNotEmpty()) PrivacyLog.add(ctx, "摄像头：相机服务进程同时提供 ${names.joinToString()}，断流期间它们也不可用")
    }

    // set-uid-state overrides last until cameraserver restarts: remember them until reset
    private const val KEY_IDLED = "camera_idled"

    private fun saveUids(ctx: Context, pkgs: List<String>) {
        val old = sp(ctx).getString(KEY_IDLED, null).orEmpty().split(',').filter { it.isNotBlank() }
        sp(ctx).edit().putString(KEY_IDLED, (old + pkgs).distinct().joinToString(",")).commit()
    }

    private suspend fun resetSavedUids(ctx: Context) {
        val saved = sp(ctx).getString(KEY_IDLED, null).orEmpty().split(',').filter { it.isNotBlank() }
        if (saved.isEmpty()) return
        PrivacyLog.add(ctx, "摄像头：撤销上次没来得及撤销的相机占用标记（${saved.joinToString()}）")
        resetUid(ctx, saved)
    }

    private suspend fun resetUid(ctx: Context, pkgs: List<String>) {
        if (pkgs.isEmpty()) return
        val us = users()
        RootShell.run(
            pkgs.flatMap { p -> us.map { u -> "cmd media.camera reset-uid-state $p --user $u >/dev/null 2>&1" } }.joinToString("; ") + "; true",
            6_000,
        )
        val left = sp(ctx).getString(KEY_IDLED, null).orEmpty().split(',').filter { it.isNotBlank() && it !in pkgs }
        sp(ctx).edit().putString(KEY_IDLED, left.joinToString(",")).commit()
    }

    private fun savedHals(ctx: Context) = sp(ctx).getString("camera_hals", null).orEmpty().split(' ').filter { it.isNotBlank() }

    private suspend fun findHals(): List<String> = PrivacyParse.cameraHals(RootShell.run("getprop | grep '^\\[init\\.svc\\.'", 6_000).out)

    private suspend fun svcStates(hals: List<String>): Map<String, String> {
        val out = RootShell.run(hals.joinToString("; ") { "echo \"$it=$(getprop init.svc.$it)\"" }, 5_000).out
        return PrivacyParse.keyValues(out)
    }

    /** waits until every service in [hals] is [state]; true when they all are */
    private suspend fun waitSvc(hals: List<String>, state: String, timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val st = svcStates(hals)
            if (hals.all { st[it] == state }) return true
            if (SystemClock.elapsedRealtime() > end) return false
            delay(150)
        }
    }

    private fun cameraIds(ctx: Context): List<String> =
        runCatching { ctx.getSystemService(CameraManager::class.java)?.cameraIdList?.toList() }.getOrNull().orEmpty()

    private suspend fun waitCameras(ctx: Context, present: Boolean, timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (withContext(Dispatchers.IO) { cameraIds(ctx) }.isNotEmpty() == present) return true
            if (SystemClock.elapsedRealtime() > end) return false
            delay(200)
        }
    }

    private val restops = ArrayDeque<Long>()

    /**
     * From [PrivacyWatch]: cameras became available while cut off. Either the camera that kept the
     * cut-off waiting was closed, or something started the HAL again: stop it (again). Restarts are
     * fought at most 3 times in 10 minutes (a switch by hand starts the count again), then left
     * alone (the privacy toggle still blacks out every camera) — no tug-of-war with the system.
     */
    suspend fun onCamerasAvailable(ctx: Context) {
        val app = ctx.applicationContext
        mutex.withLock {
            if (!wanted(app, Shield.CAMERA) || busy.containsKey(Shield.CAMERA)) return
            val hals = savedHals(app)
            if (hals.isEmpty()) return
            val running = svcStates(hals).filterValues { it == "running" || it == "restarting" }.keys
            if (running.isEmpty()) return
            if (CameraUse.openIds(app).isNotEmpty()) return // in use: wait for it to close (next callback)
            val pending = note(app, Shield.CAMERA)?.contains("相机关闭后") == true
            if (!pending) {
                val now = SystemClock.elapsedRealtime()
                while (restops.isNotEmpty() && now - restops.first() > 600_000) restops.removeFirst()
                if (restops.size >= 3) {
                    if (note(app, Shield.CAMERA) != STOP_FIGHTING) {
                        setNote(app, Shield.CAMERA, STOP_FIGHTING)
                        PrivacyLog.add(app, "摄像头：相机服务 10 分钟内被拉起 3 次以上，不再停止它（隐私开关仍让所有相机只有黑画面）；${restartSource(hals)}")
                        PrivacyWatch.toast(app, "相机服务反复被系统拉起，已停止对抗：摄像头仍然只有黑画面")
                    }
                    return
                }
                restops.addLast(now)
                halStartedAt = SystemClock.elapsedRealtime()
                // asked while the HAL still runs: whoever wanted it is still connected
                PrivacyLog.add(app, "摄像头：相机服务被重新拉起（${running.joinToString()}），再次停止；${restartSource(hals)}")
            }
            cutCameras(app, hals, reason = if (pending) "相机已关闭，继续断流" else "被拉起后再次断流")
        }
    }

    private const val STOP_FIGHTING = "已遮黑（相机服务被反复拉起）"

    /**
     * For the log: the request that made init start the camera HAL again, and for a HIDL interface
     * the processes connected to it. A HAL can be started on demand by the name of any interface it
     * serves (Xiaomi's bgservice lives in it), so our own stop commands tell nothing. Only run when
     * that happens, never on a timer; reads only.
     */
    private suspend fun restartSource(hals: List<String>): String {
        val dmesg = RootShell.run(
            "dmesg 2>/dev/null | grep -E 'init: (starting service |Control message: Processed ctl\\.(interface_)?start )' | tail -n 200",
            4_000,
        ).out
        val requests = PrivacyParse.startRequests(dmesg, hals)
        if (requests.isEmpty()) return "启动请求：系统日志里没查到"
        val wanted = PrivacyParse.hidlNames(requests)
        val res = StringBuilder("启动请求：").append(requests.joinToString("；"))
        if (wanted.isNotEmpty()) {
            val out = RootShell.run(
                "timeout 4 lshal -icm 2>/dev/null | grep -F " + wanted.joinToString(" ") { "-e " + RootShell.q(it) },
                6_000,
            ).out
            res.append("；调用方：").append(PrivacyParse.hidlClients(out, wanted).ifEmpty { "没看到" })
        }
        return res.toString()
    }

    // --- location ---------------------------------------------------------------------------------

    private suspend fun location(ctx: Context, block: Boolean, keepLocationOn: Boolean): Result {
        val users = users()
        val sp = sp(ctx)
        if (block) {
            if (sp.getString("loc_snapshot", null) == null) {
                val kv = PrivacyParse.keyValues(RootShell.run(GLOBALS.joinToString("; ") { "echo \"$it=$(settings get global $it)\"" }, 6_000).out)
                // per user: restoring must not switch location on for a user (a second space) that had it off
                val onUsers = PrivacyParse.locationUsers(
                    RootShell.run(users.joinToString("; ") { "echo \"$it $(cmd location is-location-enabled --user $it 2>/dev/null)\"" }, 6_000).out,
                )
                val snap = JSONObject().put("location", locationOn(ctx)).put("locUsers", JSONArray(onUsers))
                for (k in GLOBALS) snap.put(k, kv[k] ?: "null")
                sp.edit().putString("loc_snapshot", snap.toString()).commit()
                PrivacyLog.add(ctx, "定位：深禁前 $snap")
            }
            setWanted(ctx, Shield.LOCATION, true)
            writeLocationFlag(ctx)
            val cmd = users.joinToString("; ") { "cmd location set-location-enabled --user $it false" } + "; " +
                GLOBALS.joinToString("; ") { "settings put global $it 0" }
            RootShell.run(cmd, 10_000)
            val end = SystemClock.elapsedRealtime() + 1_500
            while (locationOn(ctx) && SystemClock.elapsedRealtime() < end) delay(150)
            if (locationOn(ctx)) return Result(false, "系统没有关闭定位").also { setNote(ctx, Shield.LOCATION, "定位没关掉") }
            setNote(ctx, Shield.LOCATION, "已深度关闭")
            return Result(true, "定位已深度关闭：定位服务、WLAN / 蓝牙后台扫描和辅助定位都已关闭（紧急呼叫时系统仍能定位）")
        }
        setWanted(ctx, Shield.LOCATION, false)
        withContext(Dispatchers.Main) { PrivacyWatch.sync(ctx) }
        flag("location", null)
        val snap = sp.getString("loc_snapshot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val now = PrivacyParse.keyValues(RootShell.run(GLOBALS.joinToString("; ") { "echo \"$it=$(settings get global $it)\"" }, 6_000).out)
        val restore = ArrayList<String>()
        for (k in GLOBALS) {
            val was = snap?.optString(k, "null") ?: continue
            // only what is still the way deep-off left it: someone else's change since then stays
            if (now[k] != "0" || was == "0") continue
            restore += if (was == "null" || was.isEmpty()) "settings delete global $k" else "settings put global $k ${RootShell.q(was)}"
        }
        val turnOn = !keepLocationOn && snap?.optBoolean("location", false) == true && !locationOn(ctx)
        if (turnOn) restore += locationUsersToRestore(snap, users).map { "cmd location set-location-enabled --user $it true" }
        if (restore.isNotEmpty()) RootShell.run(restore.joinToString("; "), 10_000)
        sp.edit().remove("loc_snapshot").apply()
        setNote(ctx, Shield.LOCATION, null)
        PrivacyLog.add(ctx, "定位：恢复 ${restore.size} 项（${restore.joinToString(" | ")}）")
        return Result(true, if (turnOn) "定位已恢复（已重新打开定位）" else "定位深禁已解除（后台扫描等已恢复到深禁前的样子）")
    }

    /** the users whose location was on before deep-off (snapshots of older versions: all users) */
    private fun locationUsersToRestore(snap: JSONObject?, users: List<Int>): List<Int> {
        val saved = snap?.optJSONArray("locUsers") ?: return users
        val on = (0 until saved.length()).map { saved.optInt(it, -1) }.filter { it >= 0 }.toSet()
        // (location was on for this user, or nothing would be restored: at least this user)
        return users.filter { it in on }.ifEmpty { users.take(1) }
    }

    /**
     * The location flag for the boot script holds what to put back if the app is uninstalled while
     * deep-off is on (nothing would be left to do it): the users to switch location on for again
     * and the scan settings as they were.
     */
    private suspend fun writeLocationFlag(ctx: Context) {
        val snap = sp(ctx).getString("loc_snapshot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val lines = ArrayList<String>()
        if (snap != null && snap.optBoolean("location", false)) {
            val saved = snap.optJSONArray("locUsers")
            val us = if (saved != null) (0 until saved.length()).map { saved.optInt(it, -1) }.filter { it >= 0 } else listOf(0)
            lines += "users=" + us.joinToString(" ")
        }
        for (k in GLOBALS) {
            val v = snap?.optString(k, "null") ?: continue
            if (v != "0") lines += "$k=$v"
        }
        flag("location", lines.joinToString("\n").ifEmpty { "-" })
    }

    private val locFixes = ArrayDeque<Long>()

    /**
     * From [PrivacyWatch]: something turned location (or a scan setting) back on during deep-off.
     * By default it is turned off again (查找设备 and the like can switch it on remotely); with the
     * option off, someone switching location on ends deep-off instead. At most 6 times in 10 min.
     */
    suspend fun onLocationChanged(ctx: Context) {
        val app = ctx.applicationContext
        mutex.withLock {
            if (!wanted(app, Shield.LOCATION) || busy.containsKey(Shield.LOCATION)) return
            val enforce = androidx.preference.PreferenceManager.getDefaultSharedPreferences(app).getBoolean(KEY_LOC_ENFORCE, true)
            val on = locationOn(app)
            val kv = PrivacyParse.keyValues(RootShell.run(GLOBALS.joinToString("; ") { "echo \"$it=$(settings get global $it)\"" }, 6_000).out)
            val scans = GLOBALS.filter { kv[it] != null && kv[it] != "0" }
            if (!on && scans.isEmpty()) return
            if (on && !enforce) {
                PrivacyLog.add(app, "定位：被打开，按设置退出深禁")
                location(app, false, keepLocationOn = true)
                PrivacyWatch.toast(app, "定位被打开，已退出定位深禁")
                return
            }
            val now = SystemClock.elapsedRealtime()
            while (locFixes.isNotEmpty() && now - locFixes.first() > 600_000) locFixes.removeFirst()
            if (locFixes.size >= 6) {
                if (note(app, Shield.LOCATION) != "被反复打开，已停止对抗") {
                    setNote(app, Shield.LOCATION, "被反复打开，已停止对抗")
                    PrivacyLog.add(app, "定位：10 分钟内被打开 6 次以上，不再关回")
                }
                return
            }
            locFixes.addLast(now)
            val users = users()
            val cmd = buildList {
                if (on) addAll(users.map { "cmd location set-location-enabled --user $it false" })
                addAll(scans.map { "settings put global $it 0" })
            }.joinToString("; ")
            RootShell.run(cmd, 10_000)
            PrivacyLog.add(app, "定位：深禁期间被打开（定位=$on，扫描=${scans.joinToString()}），已关回")
            if (on) PrivacyWatch.toast(app, "定位深禁中，已重新关闭定位（在控制中心点「定位深禁」解除）")
        }
    }

    // --- boot / process start ---------------------------------------------------------------------

    /**
     * After boot or a process start: put back what should be in force. The camera HAL starts with
     * the phone (the boot script normally stopped it already); microphone and location settings
     * persist by themselves and are only checked.
     */
    suspend fun reconcile(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        if (!anyWanted(app)) {
            runCatching { mutex.withLock { syncBootScript(app) } }
            return
        }
        if (!RootShell.available()) return
        runCatching { mutex.withLock { syncBootScript(app) } }
        runCatching { mutex.withLock { resetSavedUids(app) } }
        if (wanted(app, Shield.CAMERA)) {
            val hals = savedHals(app)
            if (hals.isNotEmpty() && svcStates(hals).values.any { it == "running" }) {
                PrivacyLog.add(app, "摄像头：$reason 后相机服务在运行，断流")
                mutex.withLock { if (wanted(app, Shield.CAMERA)) cutCameras(app, hals, reason) }
            } else if (hals.isNotEmpty()) {
                // stopped (the boot script did it): a note from before, "kept being restarted"
                // included, no longer holds. Unknown state (no answer): leave the note.
                mutex.withLock {
                    val states = svcStates(hals)
                    if (wanted(app, Shield.CAMERA) && hals.all { states[it] == "stopped" } && note(app, Shield.CAMERA) != "已断流") {
                        setNote(app, Shield.CAMERA, "已断流")
                    }
                }
            }
        }
        if (wanted(app, Shield.MIC)) {
            runCatching { mutex.withLock { legacyMicCleanup(app) } }
            // the module re-applies the cut-off itself after a boot; read what it reports
            RecCtl.status()?.let { onRecctlState(app, it) }
                ?: PrivacyLog.add(app, "麦克风：$reason 后读不到录音模块状态（${RecordState.problem ?: "?"}）")
        }
        if (wanted(app, Shield.LOCATION)) {
            runCatching { mutex.withLock { if (wanted(app, Shield.LOCATION)) writeLocationFlag(app) } }
            onLocationChanged(app)
        }
        bump()
    }

    // --- root-side flags and the boot script ------------------------------------------------------

    /** writes (content) or removes (null) a flag file for the boot script */
    private suspend fun flag(name: String, content: String?) {
        val path = "$FLAG_DIR/$name"
        if (content == null) RootShell.run("rm -f $path", 5_000)
        else RootShell.run("mkdir -p $FLAG_DIR && printf '%s\\n' ${RootShell.q(content)} > $path", 5_000)
    }

    /**
     * Installs the boot script while any shield is on, removes it (and the flags) when none is.
     * Called holding [mutex]: otherwise one shield's removal could delete the flag another one
     * has just written.
     */
    private suspend fun syncBootScript(ctx: Context) {
        if (anyWanted(ctx)) {
            val script = bootScript(ctx.packageName)
            val have = RootShell.run("cat $BOOT_SCRIPT 2>/dev/null", 5_000).out
            if (have.trim() != script.trim()) {
                RootShell.run(
                    "mkdir -p $BOOT_DIR && printf '%s\\n' ${RootShell.q(script)} > $BOOT_SCRIPT.tmp && " +
                        "chmod 0755 $BOOT_SCRIPT.tmp && mv -f $BOOT_SCRIPT.tmp $BOOT_SCRIPT",
                    5_000,
                )
            }
        } else {
            RootShell.run("rm -f $BOOT_SCRIPT; rm -rf $FLAG_DIR", 5_000)
        }
    }

    /**
     * Runs as root after every boot (KernelSU general script): stops the camera HAL again while
     * the cut-off is on. If the app has been uninstalled, it undoes the shields instead (there
     * would be no UI left to do it) and deletes itself.
     */
    internal fun bootScript(pkg: String): String = """
#!/system/bin/sh
# 由「助手」($pkg) 安装：摄像头断流在重启后继续有效。在助手里解除全部断流后会自动删除。
D=$FLAG_DIR
[ -d "${'$'}D" ] || exit 0
users() { pm list users 2>/dev/null | sed -n 's/.*UserInfo{\([0-9]*\):.*/\1/p'; }
set -- /data/app/*/$pkg-*
if [ ! -e "${'$'}1" ]; then
    # 助手已卸载：撤销它做过的屏蔽，然后删除自己
    for u in ${'$'}(users); do
        [ -f "${'$'}D/camera" ] && cmd sensor_privacy disable "${'$'}u" camera
    done
    # 麦克风断流由录音模块执行：关掉它
    R=/data/adb/modules/recctl/bin/recctl
    [ -f "${'$'}D/$MIC_FLAG" ] && [ -x "${'$'}R" ] && "${'$'}R" mic off >/dev/null 2>&1
    # 定位深禁：按深禁前的样子还原（只还原仍是深禁时关掉状态的项）
    if [ -f "${'$'}D/location" ]; then
        while IFS='=' read -r k v; do
            case "${'$'}k" in
                users)
                    for u in ${'$'}v; do
                        case "${'$'}u" in ''|*[!0-9]*) ;; *) cmd location set-location-enabled --user "${'$'}u" true ;; esac
                    done ;;
                wifi_scan_always_enabled|ble_scan_always_enabled|assisted_gps_enabled)
                    [ "${'$'}(settings get global "${'$'}k")" = 0 ] || continue
                    case "${'$'}v" in
                        ''|null) settings delete global "${'$'}k" ;;
                        *[!0-9]*) ;;
                        *) settings put global "${'$'}k" "${'$'}v" ;;
                    esac ;;
            esac
        done < "${'$'}D/location"
    fi
    rm -rf /data/adb/assistant/privacy
    rm -f "${'$'}0"
    exit 0
fi
[ -f "${'$'}D/camera" ] || exit 0
# wait for cameraserver to have enumerated the cameras (stopping the HAL in the middle of that
# leaves cameraserver needing a restart later), then a moment for the HAL to settle; in the
# background, so the boot stage isn't held up
(
    i=0
    while [ ${'$'}i -lt 30 ]; do
        if [ "${'$'}(getprop init.svc.cameraserver)" = running ] && dumpsys media.camera 2>/dev/null | grep -q 'Number of camera devices: [1-9]'; then
            break
        fi
        sleep 1
        i=${'$'}((i + 1))
    done
    sleep 2
    for s in ${'$'}(cat "${'$'}D/camera"); do
        setprop ctl.stop "${'$'}s"
    done
    echo "${'$'}(date '+%m-%d %H:%M:%S') boot: stopped ${'$'}(tr '\n' ' ' < "${'$'}D/camera") after ${'$'}{i}s" >> "${'$'}D/boot.log"
) &
""".trimStart()
}

/**
 * Which cameras are open right now, through the public availability callback: it reports every
 * camera's state right after registering (available = closed), and changes from then on.
 */
object CameraUse {
    private val main = Handler(Looper.getMainLooper())

    /** ids of the cameras that are open; empty when none is (or there are no cameras) */
    suspend fun openIds(ctx: Context): Set<String> = watch(ctx, 250) { false }

    /** waits up to [timeoutMs] for every camera to be closed */
    suspend fun waitAllClosed(ctx: Context, timeoutMs: Long): Boolean = watch(ctx, timeoutMs) { it.isEmpty() }.isEmpty()

    /** collects the open set for at most [ms], or until [done] says it may stop early */
    private suspend fun watch(ctx: Context, ms: Long, done: (Set<String>) -> Boolean): Set<String> {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return emptySet()
        val open = java.util.Collections.synchronizedSet(HashSet<String>())
        var registered: CameraManager.AvailabilityCallback? = null
        try {
            withTimeoutOrNull(ms) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val check = Runnable { if (cont.isActive && done(open.toSet())) cont.resume(Unit) }
                    val cb = object : CameraManager.AvailabilityCallback() {
                        override fun onCameraAvailable(cameraId: String) {
                            open.remove(cameraId)
                            // the initial burst arrives right after registering: decide a moment later
                            main.postDelayed(check, 120)
                        }

                        override fun onCameraUnavailable(cameraId: String) {
                            open.add(cameraId)
                        }
                    }
                    registered = cb
                    runCatching { cm.registerAvailabilityCallback(cb, main) }
                    // no cameras at all (HAL stopped): nothing will ever be reported
                    main.postDelayed(check, 200)
                }
            }
        } finally {
            registered?.let { cb -> runCatching { cm.unregisterAvailabilityCallback(cb) } }
        }
        return open.toSet()
    }
}

