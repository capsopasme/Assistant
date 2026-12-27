package io.github.capsopasme.assistant

import io.github.capsopasme.assistant.record.RecordState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordParseTest {

    @Test
    fun snapshotFromDaemonStatus() {
        val text = """
            v=1
            daemon=1
            state=recording
            sub=
            reason=
            warn=
            speaking=1
            started=2026-12-08T18:00:00+08:00
            started_ms=1765188000000
            elapsed_s=3725
            speech_s=812
            segments=57
            files=2
            bytes=4404019
            marks=1
            file=/data/media/0/Recordings/RecCtl/2026-12-08/180000.opus
            out_dir=/data/media/0/Recordings/RecCtl
            vad=tenvad
            preset=voice_recognition
            xruns=0
            mic_blocked=0
            autostart=1
            version=1.0.0
            ts=1765191725000
        """.trimIndent()
        val s = RecordState.Snapshot.parse(text, readAt = 10_000)
        assertEquals(1, s.proto)
        assertTrue(s.daemon && s.active && s.recording && s.speaking && s.autostart)
        assertFalse(s.paused || s.micBlocked)
        assertEquals(3725, s.elapsedS)
        assertEquals(812, s.speechS)
        assertEquals(57, s.segments)
        assertEquals(4404019, s.bytes)
        assertEquals("tenvad", s.vad)
        assertEquals("1.0.0", s.version)
        // counted on locally from the read
        assertEquals(3725, s.elapsedNow(10_000))
        assertEquals(3725 + 65, s.elapsedNow(10_000 + 65_400))
        assertEquals(3725, s.elapsedNow(5_000))
    }

    @Test
    fun daemonNotRunning() {
        // what `recctl status --kv` prints (exit 3) when the daemon is gone
        val text = "v=1\ndaemon=0\nstate=idle\nout_dir=/data/media/0/Recordings/RecCtl\nmic_blocked=1\nversion=1.0.0\n"
        assertTrue(RecordState.Snapshot.looksLikeStatus(text))
        val s = RecordState.Snapshot.parse(text, readAt = 1)
        assertFalse(s.daemon)
        assertFalse(s.active)
        assertEquals("idle", s.state)
        assertTrue(s.micBlocked)
        assertEquals(0, s.elapsedNow(999_999))
    }

    @Test
    fun stateWithoutDaemonIsIdle() {
        // a stale "recording" must not survive the daemon's last push (daemon=0)
        val s = RecordState.Snapshot.parse("v=1\ndaemon=0\nstate=recording\nreason=quit\n", readAt = 1)
        assertFalse(s.active)
        assertEquals("quit", s.reason)
    }

    @Test
    fun pausedByGuard() {
        val s = RecordState.Snapshot.parse("v=1\ndaemon=1\nstate=paused\nreason=thermal\nelapsed_s=100\n", readAt = 1_000)
        assertTrue(s.paused && s.active)
        assertFalse(s.recording)
        assertEquals("温度过高", RecordState.reasonText(s.reason))
        assertEquals("麦克风断流", RecordState.reasonText("privacy"))
        assertEquals("手动", RecordState.reasonText("user"))
        assertEquals("something_new", RecordState.reasonText("something_new"))
    }

    @Test
    fun errorTextIsNotStatus() {
        assertFalse(RecordState.Snapshot.looksLikeStatus("失败：麦克风已断流，请先在 Assistant 中恢复"))
        assertFalse(RecordState.Snapshot.looksLikeStatus(""))
    }

    @Test
    fun formatting() {
        assertEquals("0分钟", RecordState.shortDuration(59))
        assertEquals("1分钟", RecordState.shortDuration(75))
        assertEquals("1小时05分", RecordState.shortDuration(3_900))
        assertEquals("0:59", RecordState.clock(59))
        assertEquals("1:05", RecordState.clock(65))
        assertEquals("1:05:05", RecordState.clock(3_905))
        assertEquals("4.2 MB", RecordState.size(4_404_019))
        assertEquals("512 KB", RecordState.size(524_288))
        assertEquals("/sdcard/Recordings/RecCtl", RecordState.userPath("/data/media/0/Recordings/RecCtl"))
        assertEquals("/data/media/01/x", RecordState.userPath("/data/media/01/x"))
    }

    @Test
    fun microphoneCutOff() {
        val base = "v=1\ndaemon=1\nstate=paused\nreason=privacy\nmic_blocked=1\nmic_proto=1\nmic_shield=1\n"
        val closed = RecordState.Snapshot.parse(base + "mic=closed\nmic_why=\nmic_blocked_n=3\n", readAt = 1)
        assertEquals(1, closed.micProto)
        assertTrue(closed.micShield && closed.micBlocked)
        assertEquals("closed", closed.mic)
        assertEquals(3, closed.micBlockedN)
        assertEquals("已断开", RecordState.micText(closed))

        fun text(kv: String) = RecordState.micText(RecordState.Snapshot.parse(base + kv, readAt = 1))
        assertEquals("通话放行", text("mic=open\nmic_why=call\n"))
        assertEquals("微信通话放行", text("mic=open\nmic_why=voip:com.tencent.mm\n"))
        assertEquals("微信通话放行", text("mic=open\nmic_why=voip:com.tencent.mm@999\n"))
        assertEquals("QQ 通话放行", text("mic=open\nmic_why=voip:com.tencent.mobileqq\n"))
        assertEquals("输入法放行", text("mic=open\nmic_why=ime:io.github.capsopasme.audioinput\n"))
        assertEquals("助手听写放行", text("mic=open\nmic_why=ime:io.github.capsopasme.assistant\n"))
        assertEquals("⚠ 未生效（点一下重试）", text("mic=fail\nmic_warn=x\n"))
        assertEquals("正在断开…", text("mic=starting\n"))

        // a module before v1.1: no mic keys at all
        val old = RecordState.Snapshot.parse("v=1\ndaemon=1\nstate=idle\nmic_blocked=0\n", readAt = 1)
        assertEquals(0, old.micProto)
        assertEquals("off", old.mic)
        assertEquals("⚠ 录音模块版本过旧", RecordState.micText(old))
        // the module updated, its old daemon still running: the CLI adds its own version
        val stale = RecordState.Snapshot.parse("v=1\ndaemon=1\nstate=idle\nversion=1.0.0\ncli=1.1.1\n", readAt = 1)
        assertTrue(RecordState.oldDaemon(stale))
        assertEquals("⚠ 守护进程还是旧版（点一下切换）", RecordState.micText(stale))
        assertFalse(RecordState.oldDaemon(RecordState.Snapshot.parse("v=1\ndaemon=1\nversion=1.1.1\ncli=1.1.1\n", readAt = 1)))
        // the daemon gone
        val gone = RecordState.Snapshot.parse("v=1\ndaemon=0\nmic_proto=1\nmic_shield=1\nmic=off\n", readAt = 1)
        assertEquals("⚠ 录音模块未运行", RecordState.micText(gone))
        // cut-off off: nothing to say
        val off = RecordState.Snapshot.parse("v=1\ndaemon=1\nmic_proto=1\nmic_shield=0\nmic=off\n", readAt = 1)
        assertEquals(null, RecordState.micText(off))
    }
}
