import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;

import java.lang.reflect.Method;

/**
 * Call-audio feasibility probe, run as the adb shell user (uid 2000, which holds CALL_AUDIO_INTERCEPTION):
 *   adb push calltap.dex /data/local/tmp/ && adb shell CLASSPATH=/data/local/tmp/calltap.dex app_process / CallTap
 * Waits for a phone call, then (1) measures the other side's loudness from the call downlink and (2) plays a short
 * tone into the call uplink. Prints levels only; no audio is stored.
 * Technique from the open-source android-voice-sip-agent / AirSIM projects (Shizuku, no root).
 */
public class CallTap {
    static final int RATE = 8000;

    /** A Context that says "I am com.android.shell / uid 2000", so AudioFlinger accepts the shell's permissions. */
    static class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
        }
        @Override public Context getApplicationContext() { return this; }
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
        Context ctx = new ShellContext(sys);
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        try {
            Method m = AudioManager.class.getMethod("isPstnCallAudioInterceptable");
            System.out.println("isPstnCallAudioInterceptable=" + m.invoke(am));
        } catch (Throwable t) { System.out.println("isPstnCallAudioInterceptable: " + t); }

        long until = System.currentTimeMillis() + 90_000;
        while (am.getMode() != AudioManager.MODE_IN_CALL && System.currentTimeMillis() < until) Thread.sleep(500);
        System.out.println("mode=" + am.getMode() + (am.getMode() == AudioManager.MODE_IN_CALL ? " (in call)" : " (no call)"));
        if (am.getMode() != AudioManager.MODE_IN_CALL) return;
        Thread.sleep(4000);

        AudioFormat fmt = new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        // (1a) plain sources, shell-attributed
        for (int src : new int[]{MediaRecorder.AudioSource.VOICE_DOWNLINK, MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_UPLINK}) {
            try {
                AudioRecord r = new AudioRecord.Builder().setContext(ctx).setAudioSource(src).setAudioFormat(fmt)
                        .setBufferSizeInBytes(RATE * 2).build();
                System.out.println("source " + src + ": " + level(r, 4));
            } catch (Throwable t) { System.out.println("source " + src + ": " + t); }
        }
        // (1b) the system helper for the call downlink
        try {
            Method m = AudioManager.class.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class);
            AudioRecord r = (AudioRecord) m.invoke(am, fmt);
            System.out.println("downlinkExtraction: " + level(r, 4));
        } catch (Throwable t) { System.out.println("downlinkExtraction: " + rootCause(t)); }
        // (1c) silent mode: MODE_CALL_REDIRECT (5) tears down the earpiece/mic path; can we still hear the call?
        if (args.length > 0 && args[0].equals("redirect")) {
            try {
                am.setMode(5);
                Thread.sleep(800);
                System.out.println("redirect: mode now " + am.getMode());
                AudioRecord r = new AudioRecord.Builder().setContext(ctx).setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                        .setAudioFormat(fmt).setBufferSizeInBytes(RATE * 2).build();
                System.out.println("redirect source 3: " + level(r, 4));
                Method m2 = AudioManager.class.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class);
                try { System.out.println("redirect downlinkExtraction: " + level((AudioRecord) m2.invoke(am, fmt), 4)); }
                catch (Throwable t) { System.out.println("redirect downlinkExtraction: " + rootCause(t)); }
            } catch (Throwable t) { System.out.println("redirect: " + rootCause(t)); }
        }
        // (2) inject a soft 440 Hz tone into the uplink for 3 s
        try {
            AudioFormat out = new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
            Method m = AudioManager.class.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class);
            AudioTrack t = (AudioTrack) m.invoke(am, out);
            short[] tone = new short[RATE * 3];
            for (int i = 0; i < tone.length; i++) tone[i] = (short) (6000 * Math.sin(2 * Math.PI * 440 * i / RATE));
            t.play();
            int w = t.write(tone, 0, tone.length);
            Thread.sleep(3200);
            System.out.println("uplinkInjection: wrote " + w + " samples, playState=" + t.getPlayState());
            t.stop(); t.release();
        } catch (Throwable t) { System.out.println("uplinkInjection: " + rootCause(t)); }
        if (args.length > 0 && args[0].equals("redirect")) {
            am.setMode(AudioManager.MODE_NORMAL);   // withdraw (claiming IN_CALL left the phone stuck "in a call")
            System.out.println("restored mode " + am.getMode());
        }
    }

    static String level(AudioRecord r, int seconds) {
        if (r.getState() != AudioRecord.STATE_INITIALIZED) { r.release(); return "not initialized"; }
        r.startRecording();
        short[] buf = new short[RATE / 10];
        double sum = 0; long n = 0; long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            int k = r.read(buf, 0, buf.length);
            if (k < 0) { r.release(); return "read error " + k; }
            for (int i = 0; i < k; i++) { sum += buf[i] * (double) buf[i]; n++; }
        }
        r.stop(); r.release();
        double rms = n == 0 ? 0 : Math.sqrt(sum / n);
        return String.format("rms %.0f (%.0f dB)", rms, rms < 1 ? -96 : 20 * Math.log10(rms / 32768));
    }

    static String rootCause(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.toString();
    }
}
