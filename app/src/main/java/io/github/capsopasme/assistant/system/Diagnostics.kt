package io.github.capsopasme.assistant.system

import android.content.Context
import android.os.Process
import android.os.SystemClock
import io.github.capsopasme.assistant.BuildConfig
import io.github.capsopasme.assistant.util.Marks
import io.github.capsopasme.assistant.vis.AssistVoiceService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Collects what's needed to tell why a power-key press didn't open the panel: the assistant
 * settings, whether the system has our service bound, whether our process is frozen, system apps
 * that were disabled or uninstalled, the gesture module's own log, and the relevant recent log
 * lines. Text only, for pasting.
 */
object Diagnostics {

    suspend fun collect(context: Context): String {
        val pkg = context.packageName
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        fun t(ms: Long) = if (ms == 0L) "从未" else fmt.format(Date(ms))
        val out = StringBuilder()
        out.append("助手 ").append(BuildConfig.VERSION_NAME).append('\n')
        out.append("最近一次收到长按：").append(t(Marks.read(context, Marks.SHOW)))
            .append("；面板显示：").append(t(Marks.read(context, Marks.PANEL))).append('\n')
        out.append("最近收到的手势线手势（新的在前）：")
        Marks.readText(context, Marks.GESTURE).let { if (it.isEmpty()) out.append("从未\n") else out.append("\n  ").append(it.replace("\n", "\n  ")).append('\n') }
        out.append("进程启动：").append(t(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()))).append('\n')
        out.append("助手服务：").append(if (AssistVoiceService.instance != null) "已连接" else "✗ 没有连接").append('\n')
        out.append("上次自动修复：").append(t(Marks.read(context, Marks.REPAIR)))
            .append(' ').append(Marks.readText(context, Marks.REPAIR)).append('\n')
        Marks.readText(context, ForeignPlayback.MARK).takeIf { it.isNotEmpty() }?.let {
            out.append("最近一次暂停不响应音频焦点的应用：").append(it).append('\n')
        }
        out.append("最近一次识别屏幕文字：").append(io.github.capsopasme.assistant.ocr.OcrStats.summary()).append('\n')
        val prefs = io.github.capsopasme.assistant.util.Prefs.get(context)
        out.append("识别精度：").append(prefs.ocrPrecision).append(if (prefs.ocrFastDetect) "，快速检测" else "，官方分辨率")
            .append("；自检：").append(io.github.capsopasme.assistant.ocr.OcrSelfTest.describe(prefs.ocrSelfTest, null)).append('\n')
        out.append("识别线程：").append(io.github.capsopasme.assistant.ocr.OcrEngine.currentCfg(context).describe()).append('\n')
        if (io.github.capsopasme.assistant.ocr.OcrEngine.loaded) {
            out.append("OCR 进程：").append(io.github.capsopasme.assistant.ocr.OcrEngine.nativeStats(context)).append('\n')
        }
        io.github.capsopasme.assistant.weather.WeatherStore.get(context).let { w ->
            out.append("天气：上次自动刷新 ").append(t(w.lastTick)).append(if (w.halted) "，已停止" else "")
            w.lastError?.let { out.append("，").append(it) }
            out.append("；常驻通知").append(if (KeepAliveService.notificationHidden(context)) "已隐藏" else "未隐藏").append('\n')
        }
        out.append("现在：").append(fmt.format(Date())).append("\n\n")

        if (!RootShell.available()) {
            out.append("（没有 root，无法收集更多信息）\n")
            return out.toString()
        }
        val script = """
            echo "== 系统"; getprop ro.mi.os.version.incremental; getprop ro.build.version.incremental
            echo "== 设置"
            for k in long_press_power_key; do echo "system/${'$'}k=${'$'}(settings get system ${'$'}k)"; done
            for k in voice_interaction_service assistant voice_recognition_service assist_structure_enabled; do echo "secure/${'$'}k=${'$'}(settings get secure ${'$'}k)"; done
            echo "global/power_button_long_press=${'$'}(settings get global power_button_long_press)"
            echo "role=${'$'}(cmd role get-role-holders android.app.role.ASSISTANT)"
            echo "== 权限 / 省电"
            for op in 10021 10020 10008 RUN_ANY_IN_BACKGROUND SYSTEM_ALERT_WINDOW; do echo "${'$'}op: ${'$'}(appops get $pkg ${'$'}op 2>&1 | head -1)"; done
            echo "deviceidle: ${'$'}(dumpsys deviceidle whitelist | grep -c $pkg)"
            echo "standby: ${'$'}(am get-standby-bucket $pkg)"
            echo "== 进程"
            for p in ${'$'}(pidof $pkg); do
              echo "pid ${'$'}p oom_score_adj=${'$'}(cat /proc/${'$'}p/oom_score_adj)"
              for f in /sys/fs/cgroup/uid_*/pid_${'$'}p/cgroup.freeze; do [ -f "${'$'}f" ] && echo "  cgroup.freeze=${'$'}(cat ${'$'}f)"; done
              grep -h "^State" /proc/${'$'}p/status
            done
            dumpsys activity processes $pkg 2>/dev/null | grep -E "oom:|procState|frozen|isFreezeExempt|mFrozen" | head -8
            dumpsys activity services $pkg 2>/dev/null | grep -E "ServiceRecord|isForeground" | head -6
            echo "== 手势模块"
            m=/data/adb/modules/statusbar_dt2s
            if [ -d ${'$'}m ]; then
              grep -E "^version=" ${'$'}m/module.prop
              for f in disable remove pause; do [ -e ${'$'}m/${'$'}f ] && echo "✗ 有 ${'$'}f 标记：手势不工作"; done
              echo "进程：${'$'}(pidof sbdt2s || echo ✗ 没有运行)"
              grep -E "^(NAV_|LONG_PRESS|LANDSCAPE|CHECK_WINDOW)" ${'$'}m/config.conf | tr '\n' ' '; echo
              tail -n 40 ${'$'}m/sbdt2s.log 2>&1
            else echo "✗ 没有安装 statusbar_dt2s"; fi
            echo "== 语音交互服务"
            vi=${'$'}(dumpsys voiceinteraction 2>/dev/null)
            echo "${'$'}vi" | grep -E -i "mComponent|mBound|mValid|mDisabledShowContext|mShown|ActiveSession|mSession|Interactor" | head -20
            [ -z "${'$'}(echo "${'$'}vi" | grep -i mComponent)" ] && { echo "（没有绑定的语音交互服务）"; echo "${'$'}vi" | head -15; }
            echo "== 停用 / 卸载的小米系统应用"
            pm list packages -d 2>/dev/null | grep -i -E "miui|xiaomi|mi\.|voiceassist|mibrain|powerkeeper|securitycenter|millet" | sed 's/package://'
            pm list packages -u 2>/dev/null | sed 's/package://' | sort > /data/local/tmp/.assist_all
            pm list packages 2>/dev/null | sed 's/package://' | sort > /data/local/tmp/.assist_inst
            echo "-- 已卸载："; comm -23 /data/local/tmp/.assist_all /data/local/tmp/.assist_inst | grep -i -E "miui|xiaomi|voiceassist|mibrain|powerkeeper|securitycenter|millet|systemui|input"
            rm -f /data/local/tmp/.assist_all /data/local/tmp/.assist_inst
            echo "== 日志"
            logcat -d -b main,system,events -t 4000 2>/dev/null | grep -i -E "VoiceInteract|AssistantSetup|capsopasme|assistant|launch_google|long_press|longPress|PowerKey|ShortCut|voiceassist|Greeze|Millet|freez" | grep -v -i "chatty" | tail -120
        """.trimIndent()
        val r = RootShell.run(script, 20_000)
        out.append(r.out.ifBlank { "（命令没有输出，code=${r.code}）" })
        return out.toString()
    }
}
