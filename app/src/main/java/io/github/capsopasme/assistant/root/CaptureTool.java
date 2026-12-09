package io.github.capsopasme.assistant.root;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Audio for the live captions, captured as root through app_process like {@link MediaTool}:
 *
 *   CLASSPATH=&lt;apk&gt; app_process /system/bin io.github.capsopasme.assistant.root.CaptureTool playback|mic [--probe S]
 *
 * playback: what the phone plays, the way scrcpy's "--audio-source=playback --audio-dup" does it:
 *   a dynamic audio policy whose mix matches the players (media, game, unknown usage) and is routed
 *   both to a loopback recorder and, as usual, to the speaker/headphones (ROUTE_FLAG_LOOP_BACK |
 *   ROUTE_FLAG_RENDER): nothing changes for what the user hears. Apps that opted out of playback
 *   capture are captured too (root holds CAPTURE_AUDIO_OUTPUT). Android 13+.
 * mic: the microphone (VOICE_RECOGNITION), recorded by root, so the assistant needs neither a
 *   microphone foreground service nor to be in the foreground.
 *
 * Output on stdout: one text line, "OK rate=16000 ch=1 src=... in=...", or "ERR message" (exit 1),
 * then raw 16 kHz mono s16le PCM. Exact digital silence (nothing playing) is not written after
 * 2.5 s of it: the reader then just waits, nothing wakes up for nothing (2.5 s: longer than the
 * longest pause Audio Input may wait for to end a sentence, 2 s, so the last sentence before a
 * pause is still finished). Ends when stdin reaches EOF (the assistant closed it, or died) or
 * stdout breaks; the policy is unregistered on the way out (and by the audio service itself if
 * this process is gone: it watches the policy's binder). This process runs as root, so the
 * assistant cannot kill it: on EOF it always ends by itself, even while starting up or with a
 * read that does not return (then it halts after a grace period).
 *
 * --probe S: capture S seconds and print "PROBE frames=.. rms=.. peak=.. nonzero=.." instead.
 */
public final class CaptureTool {
    private static final int OUT_RATE = 16000;
    private static final int CHUNK = OUT_RATE / 10; // 100 ms out
    private static final int SILENCE_KEEP = OUT_RATE * 5 / 2; // zeros still written after sound
    private static final long EXIT_GRACE_MS = 2000; // after EOF on stdin, for the orderly way out
    private static final String SHELL = "com.android.shell";

    private static volatile boolean running = true;

    private CaptureTool() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            line("ERR " + c.getClass().getSimpleName() + ": " + c.getMessage());
            code = 1;
        }
        System.exit(code);
    }

    private static void line(String s) {
        try {
            OutputStream out = new FileOutputStream(FileDescriptor.out);
            out.write((s + "\n").getBytes("UTF-8"));
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static int run(String[] args) throws Exception {
        if (args.length < 1 || !(args[0].equals("playback") || args[0].equals("mic"))) {
            line("ERR usage: playback|mic [--probe SECONDS]");
            return 1;
        }
        boolean playback = args[0].equals("playback");
        int probe = 0;
        if (args.length >= 3 && args[1].equals("--probe")) probe = Math.max(1, Math.min(30, Integer.parseInt(args[2])));
        if (playback && Build.VERSION.SDK_INT < 33) {
            line("ERR 抓取系统声音需要 Android 13 或更高");
            return 1;
        }
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Context ctx = fakeContext();

        Source src = playback ? new PlaybackSource(ctx) : new MicSource(ctx);
        // before starting: a start-up that hangs must end too when the assistant gives up on it
        if (probe == 0) watchStdin();
        try {
            src.start();
            if (probe > 0) return probe(src, probe);
            line("OK rate=" + OUT_RATE + " ch=1 src=" + args[0] + " in=" + src.describe());
            pump(src);
            return 0;
        } finally {
            src.close();
        }
    }

    /**
     * stdin closed: the assistant stopped the captions or went away. The pump then ends, the
     * policy is unregistered and the process exits; if that does not happen within
     * {@link #EXIT_GRACE_MS} (a start that hangs, a read that never returns) it halts: nobody else
     * can end a root process, and the audio service drops the policy once this process is gone.
     */
    private static void watchStdin() {
        Thread t = new Thread(() -> {
            try {
                InputStream in = System.in;
                byte[] b = new byte[64];
                while (in.read(b) >= 0) {
                    // nothing is expected on stdin; anything sent is ignored
                }
            } catch (IOException ignored) {
            }
            running = false;
            try {
                Thread.sleep(EXIT_GRACE_MS);
            } catch (InterruptedException ignored) {
            }
            Runtime.getRuntime().halt(0);
        }, "stdin-watch");
        t.setDaemon(true);
        t.start();
    }

    private static void pump(Source src) throws IOException {
        FileOutputStream out = new FileOutputStream(FileDescriptor.out);
        short[] chunk = new short[CHUNK];
        byte[] bytes = new byte[CHUNK * 2];
        int zeroRun = 0;
        while (running) {
            int n = src.read(chunk);
            if (n < 0) throw new IOException("read error " + n);
            if (n == 0) continue;
            boolean silent = true;
            for (int i = 0; i < n; i++) {
                if (chunk[i] != 0) {
                    silent = false;
                    break;
                }
            }
            if (silent) {
                zeroRun = Math.min(zeroRun + n, Integer.MAX_VALUE - CHUNK);  // days of silence: no overflow
                if (zeroRun > SILENCE_KEEP) continue; // nothing playing: don't write, don't wake anyone
            } else {
                zeroRun = 0;
            }
            for (int i = 0; i < n; i++) {
                bytes[2 * i] = (byte) chunk[i];
                bytes[2 * i + 1] = (byte) (chunk[i] >> 8);
            }
            out.write(bytes, 0, n * 2); // throws once the reader is gone (EPIPE)
        }
    }

    private static int probe(Source src, int seconds) throws IOException {
        short[] chunk = new short[CHUNK];
        long frames = 0;
        long nonZero = 0;
        double sum = 0;
        int peak = 0;
        long end = SystemClock.elapsedRealtime() + seconds * 1000L;
        while (SystemClock.elapsedRealtime() < end) {
            int n = src.read(chunk);
            if (n < 0) throw new IOException("read error " + n);
            for (int i = 0; i < n; i++) {
                int v = chunk[i];
                if (v != 0) nonZero++;
                sum += (double) v * v;
                peak = Math.max(peak, Math.abs(v));
            }
            frames += n;
        }
        double rms = frames > 0 ? Math.sqrt(sum / frames) / 32768.0 : 0;
        line(String.format(java.util.Locale.ROOT, "PROBE frames=%d rms=%.5f peak=%d nonzero=%.3f in=%s",
            frames, rms, peak, frames > 0 ? (double) nonZero / frames : 0.0, src.describe()));
        return 0;
    }

    // --- sources -------------------------------------------------------------------------------

    private interface Source {
        void start() throws Exception;

        /** fills up to out.length samples (16 kHz mono), blocking; returns how many, < 0 on error */
        int read(short[] out);

        String describe();

        void close();
    }

    private static void startRecording(AudioRecord r) {
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            throw new IllegalStateException("录音初始化失败");
        }
        r.startRecording();
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            r.release();
            throw new IllegalStateException("录音没有开始（被占用或被系统拒绝）");
        }
    }

    /** the microphone, directly at 16 kHz mono */
    private static final class MicSource implements Source {
        private final Context ctx;
        private AudioRecord record;

        MicSource(Context ctx) {
            this.ctx = ctx;
        }

        @SuppressLint("MissingPermission")
        @Override
        public void start() {
            AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(OUT_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
            int min = AudioRecord.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord.Builder b = new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(min, CHUNK * 2 * 4));
            if (Build.VERSION.SDK_INT >= 31) b.setContext(ctx);
            record = b.build();
            startRecording(record);
        }

        @Override
        public int read(short[] out) {
            int filled = 0;
            while (filled < out.length && running) {
                int n = record.read(out, filled, out.length - filled);
                if (n < 0) return n;
                filled += n;
            }
            return filled;
        }

        @Override
        public String describe() {
            return "mic16000x1";
        }

        @Override
        public void close() {
            if (record == null) return;
            try {
                record.stop();
            } catch (Exception ignored) {
            }
            record.release();
            record = null;
        }
    }

    /** the players' mix through a loopback + render audio policy, 48 kHz stereo, resampled here */
    private static final class PlaybackSource implements Source {
        private static final int IN_RATE = 48000;
        private final Context ctx;
        private Object policy;
        private AudioRecord record;
        private short[] in = new short[0];
        private final Decimator decimator = new Decimator();

        PlaybackSource(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public void start() throws Exception {
            AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(IN_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();

            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
            int rolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null);
            ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, rolePlayers);
            int matchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
            Method addMixRule = ruleBuilderClass.getMethod("addMixRule", int.class, Object.class);
            for (int usage : new int[]{AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN}) {
                addMixRule.invoke(ruleBuilder, matchUsage, new AudioAttributes.Builder().setUsage(usage).build());
            }
            // No USAGE_VOICE_COMMUNICATION rule: calls are not routed through this policy (call audio
            // paths are delicate), so voiceCommunicationCaptureAllowed would change nothing.
            Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, fmt);
            int flags;
            try {
                flags = mixClass.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null);
            } catch (NoSuchFieldException e) {
                flags = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null) | mixClass.getField("ROUTE_FLAG_RENDER").getInt(null);
            }
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, flags);
            Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

            Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(ctx);
            policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix);
            Object p = policyBuilderClass.getMethod("build").invoke(policyBuilder);

            Method register = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
            register.setAccessible(true);
            int res = (Integer) register.invoke(null, p);
            if (res != 0) throw new IllegalStateException("registerAudioPolicy 返回 " + res);
            policy = p;
            record = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(p, mix);
            if (record == null) throw new IllegalStateException("createAudioRecordSink 返回空");
            startRecording(record);
        }

        @Override
        public int read(short[] out) {
            // 3 stereo frames in per sample out
            int need = out.length * 3 * 2;
            if (in.length < need) in = new short[need];
            int filled = 0;
            while (filled < need && running) {
                int n = record.read(in, filled, need - filled);
                if (n < 0) return n;
                filled += n;
            }
            return decimator.process(in, filled / 2, out);
        }

        @Override
        public String describe() {
            return "playback" + IN_RATE + "x2";
        }

        @Override
        public void close() {
            if (record != null) {
                try {
                    record.stop();
                } catch (Exception ignored) {
                }
                record.release();
                record = null;
            }
            if (policy != null) {
                try {
                    Method unregister = AudioManager.class.getDeclaredMethod(
                        "unregisterAudioPolicyAsyncStatic", Class.forName("android.media.audiopolicy.AudioPolicy"));
                    unregister.setAccessible(true);
                    unregister.invoke(null, policy);
                } catch (Exception ignored) {
                    // the audio service drops it anyway once this process is gone
                }
                policy = null;
            }
        }
    }

    /**
     * 48 kHz stereo → 16 kHz mono: average the channels, low-pass (windowed sinc, 7 kHz, 63 taps)
     * and keep every third sample. Speech recognition only looks below 8 kHz.
     */
    static final class Decimator {
        private static final int TAPS = 63;
        private static final float[] H = new float[TAPS];
        private final float[] hist = new float[TAPS];
        private int pos = 0; // next write index in hist
        private int phase = 0; // input samples since the last output, mod 3
        private int zeros = 0; // zero samples in a row at the end of hist (>= TAPS: hist is all zeros)

        static {
            double fc = 7000.0 / 48000.0;
            double sum = 0;
            int m = TAPS - 1;
            for (int i = 0; i < TAPS; i++) {
                double x = i - m / 2.0;
                double sinc = x == 0 ? 2 * fc : Math.sin(2 * Math.PI * fc * x) / (Math.PI * x);
                double w = 0.42 - 0.5 * Math.cos(2 * Math.PI * i / m) + 0.08 * Math.cos(4 * Math.PI * i / m); // Blackman
                H[i] = (float) (sinc * w);
                sum += H[i];
            }
            for (int i = 0; i < TAPS; i++) H[i] /= (float) sum;
        }

        /** @param frames stereo frames in [in]; returns samples written to [out] */
        int process(short[] in, int frames, short[] out) {
            if (zeros >= TAPS && allZero(in, frames * 2)) {
                // digital silence with a silent history: every output is exactly 0, no filtering
                // (an all-zero ring buffer looks the same from any position, so pos may stay)
                int o = 0;
                for (int f = 0; f < frames && o < out.length; f++) {
                    if (++phase < 3) continue;
                    phase = 0;
                    out[o++] = 0;
                }
                return o;
            }
            int o = 0;
            for (int f = 0; f < frames && o < out.length; f++) {
                float x = (in[2 * f] + in[2 * f + 1]) * 0.5f;
                hist[pos] = x;
                zeros = x == 0f ? Math.min(zeros + 1, TAPS) : 0;
                pos = pos + 1 == TAPS ? 0 : pos + 1;
                if (++phase < 3) continue;
                phase = 0;
                float acc = 0;
                int k = pos; // oldest sample
                for (int i = 0; i < TAPS; i++) {
                    acc += H[i] * hist[k];
                    k = k + 1 == TAPS ? 0 : k + 1;
                }
                int v = Math.round(acc);
                out[o++] = (short) Math.max(-32768, Math.min(32767, v));
            }
            return o;
        }

        private static boolean allZero(short[] a, int n) {
            for (int i = 0; i < n; i++) if (a[i] != 0) return false;
            return true;
        }
    }

    // --- a context for app_process --------------------------------------------------------------

    /**
     * The system context of a bare ActivityThread, presented as the shell package (as scrcpy does):
     * AudioPolicy.Builder and AudioRecord.Builder want a context, and attribute what they do to
     * its package. Root's uid passes every permission check of the audio service.
     */
    private static Context fakeContext() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object thread = atClass.getDeclaredMethod("currentActivityThread").invoke(null);
        if (thread == null) {
            Constructor<?> ctor = atClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            thread = ctor.newInstance();
            Field current = atClass.getDeclaredField("sCurrentActivityThread");
            current.setAccessible(true);
            current.set(null, thread);
        }
        Method getSystemContext = atClass.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        Context system = (Context) getSystemContext.invoke(thread);
        return new ShellContext(system);
    }

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL;
        }

        @Override
        public String getOpPackageName() {
            return SHELL;
        }

        @Override
        public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build();
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }
}
