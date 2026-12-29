package io.github.capsopasme.assistant.system

import android.content.Context
import android.content.pm.PackageManager
import io.github.capsopasme.assistant.action.ActionResult
import org.json.JSONObject

/**
 * Turns the MineReal VPN (≥ v0.10.0, the first version with this package name) on or off through
 * its control receiver, sent as root with `am broadcast` (the receiver is guarded by a signature
 * permission; root is exempt, so the two apps need not share a signing key).
 *
 * The receiver answers only once the VPN is really up or down (or after its own timeout), so the
 * reported result is what happened, read back from MineReal itself. Commands are explicit
 * on / off, never "toggle".
 */
object MineVpn {
    const val PKG = "com.capsopasme.minereal"
    private const val RECEIVER = "$PKG/.vpn.ControlReceiver"
    private const val ACTION = "$PKG.action.CONTROL"

    // MineReal's result codes (docs/PLAN.md §11 there)
    const val OK = 1
    const val NO_NODE = 2
    const val NOT_AUTHORIZED = 3
    const val BG_REFUSED = 4
    const val FAILED = 5
    const val TIMEOUT = 6

    data class Reply(val code: Int, val state: String, val node: String, val error: String) {
        val on get() = state == "STARTED"
    }

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    // FLAG_RECEIVER_FOREGROUND: not deferred while MineReal's process is cached
    internal fun command(cmd: String) = "am broadcast -n $RECEIVER -a $ACTION --es cmd $cmd -f 0x10000000"

    /** null: no answer (MineReal not installed, its receiver did not run, or root failed). */
    suspend fun send(cmd: String): Reply? {
        val r = RootShell.run(command(cmd), 15_000)
        if (r.code == -1) return null
        return parse(r.out)
    }

    /** Parses `Broadcast completed: result=<code>, data="<json>"` from `am broadcast`. */
    fun parse(out: String): Reply? {
        val line = out.lines().lastOrNull { it.contains("Broadcast completed:") } ?: return null
        val code = Regex("result=(-?\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val start = line.indexOf("data=\"")
        val end = line.lastIndexOf('"')
        if (code <= 0 || start < 0 || end <= start + 6) return null // no receiver: result=0, no data
        return try {
            val o = JSONObject(line.substring(start + 6, end))
            Reply(code, o.optString("state"), o.optString("node"), o.optString("error"))
        } catch (_: Exception) {
            null
        }
    }

    /** Current state: true = connected, null = unknown. */
    suspend fun isOn(): Boolean? = send("status")?.on

    suspend fun set(context: Context, wanted: Boolean?): ActionResult {
        if (!installed(context)) return ActionResult(false, "没有安装 MineReal")
        if (!RootShell.available()) return ActionResult(false, "需要 root 权限才能控制 MineReal")
        val status = send("status")
            ?: return ActionResult(false, "MineReal 没有响应，请打开它看一下")
        val on = wanted ?: !(status.on || status.state == "STARTING")
        if (on && status.on) return ActionResult(true, "VPN 已经是打开状态${nodeSuffix(status.node)}")
        if (!on && status.state == "STOPPED") return ActionResult(true, "VPN 已经是关闭状态")

        var reply = send(if (on) "on" else "off")
            ?: return ActionResult(false, "MineReal 没有响应")
        // Fixable once with root, then retry: missing VPN consent (the same as tapping OK in the
        // system dialog), or background start refused (the same as "ignore battery optimisation")
        val fix = when (reply.code) {
            NOT_AUTHORIZED -> "appops set $PKG ACTIVATE_VPN allow"
            BG_REFUSED -> "dumpsys deviceidle whitelist +$PKG"
            else -> null
        }
        if (fix != null) {
            RootShell.run(fix, 5_000)
            reply = send(if (on) "on" else "off") ?: return ActionResult(false, "MineReal 没有响应")
        }
        return report(on, reply)
    }

    private fun report(on: Boolean, r: Reply): ActionResult = when (r.code) {
        OK -> if (on) ActionResult(true, "已打开 VPN${nodeSuffix(r.node)}") else ActionResult(true, "已关闭 VPN")
        NO_NODE -> ActionResult(false, "MineReal 里还没有节点，请先在应用里导入")
        NOT_AUTHORIZED -> ActionResult(false, "VPN 授权被系统拒绝，可能其他 VPN 设置了「始终开启」")
        BG_REFUSED -> ActionResult(false, "系统不允许 MineReal 在后台启动，请在它的设置里忽略电池优化")
        FAILED -> ActionResult(false, "${if (on) "打开" else "关闭"} VPN 失败${if (r.error.isNotBlank()) "：" + r.error.take(80) else ""}")
        TIMEOUT -> if (on) {
            ActionResult(false, "VPN 还在连接中，稍后看一下状态栏")
        } else {
            ActionResult(false, "VPN 还在断开中")
        }
        else -> ActionResult(false, "MineReal 返回了未知结果（${r.code}）")
    }

    private fun nodeSuffix(node: String) = if (node.isBlank()) "" else "（$node）"
}
