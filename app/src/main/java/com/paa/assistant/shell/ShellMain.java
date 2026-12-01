package com.paa.assistant.shell;

import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;

/**
 * PAA's "phone powers" helper. PAA starts it through its own wireless-adb connection (like Shizuku, but built in), so
 * it runs as the adb shell user (uid 2000), which Android lets use phone-call audio (CALL_AUDIO_INTERCEPTION) — no root.
 *
 * It hands PAA a Binder (in a broadcast to PAA only; Android stamps the sender as the shell) and serves only calls
 * whose uid is PAA's. It can only do these things:
 *   PING              → version + audio mode
 *   MUTE on/off       → the phone's microphone (so the room isn't heard during an AI call)
 *   TAP source        → a pipe streaming the call's audio (8 kHz 16-bit mono PCM): 3 = other person, 2 = owner, 4 = both
 *   SPEAK mode        → a pipe whose PCM is played 1 = into the call, 2 = into the call and to the owner, 3 = to the owner only
 *   SILENT on/off     → "call redirect" mode: the call keeps going through PAA but the phone's earpiece/mic path is
 *                       taken down (AI calls with no earbuds connected), and back to a normal call
 *   HELLO binder      → PAA says it has the handle (stop re-sending until PAA's process dies)
 * Nothing is stored; audio only passes through.
 */
public final class ShellMain {
    static final int VERSION = 2;
    static final int RATE = 8000;
    static final String ACTION = "com.paa.assistant.POWERS_BINDER";
    public static final int PING = 1, MUTE = 2, TAP = 3, SPEAK = 4, SILENT = 5, HELLO = 9;

    static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
        }
        @Override public Context getApplicationContext() { return this; }
    }

    static Context sys, ctx;
    static AudioManager am;
    static int allowedUid;
    static String token;
    static volatile boolean appHasBinder = false;

    public static void main(String[] args) throws Exception {
        allowedUid = Integer.parseInt(args[0]);
        token = args.length > 1 ? args[1] : "";
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        sys = (Context) at.getMethod("getSystemContext").invoke(thread);
        ctx = new ShellContext(sys);
        am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        final Powers powers = new Powers();
        // Hand the Binder to PAA; repeat until PAA says it has it (and again whenever PAA's process restarts)
        new Thread(() -> {
            while (true) {
                if (!appHasBinder) sendBinder(powers);
                try { Thread.sleep(appHasBinder ? 60_000 : 3_000); } catch (InterruptedException e) { return; }
            }
        }).start();
        Looper.loop();
    }

    static void sendBinder(IBinder b) {
        try {
            Bundle extras = new Bundle();
            extras.putBinder("binder", b);
            extras.putString("token", token);   // the secret PAA started us with: proves the Binder is ours
            Intent i = new Intent(ACTION).setComponent(new ComponentName("com.paa.assistant",
                    "com.paa.assistant.core.shell.PowersBinderReceiver")).putExtras(extras)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES | 0x01000000 /* FLAG_RECEIVER_INCLUDE_BACKGROUND */);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    static final class Powers extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (Binder.getCallingUid() != allowedUid) return false;
            try {
                switch (code) {
                    case PING:
                        reply.writeInt(VERSION); reply.writeInt(am.getMode()); return true;
                    case MUTE:
                        am.setMicrophoneMute(data.readInt() == 1); reply.writeInt(1); return true;
                    case SILENT: {
                        boolean on = data.readInt() == 1;
                        // off = withdraw our request (NORMAL): the phone app's own call mode takes over again. Never claim
                        // MODE_IN_CALL ourselves — that would hold the phone "in a call" after it ends.
                        am.setMode(on ? 5 /* MODE_CALL_REDIRECT */ : AudioManager.MODE_NORMAL);
                        reply.writeInt(am.getMode()); return true;
                    }
                    case TAP: {
                        int src = data.readInt();
                        ParcelFileDescriptor[] p = ParcelFileDescriptor.createPipe();
                        new Thread(() -> tap(src, p[1])).start();
                        reply.writeInt(1); p[0].writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        return true;
                    }
                    case SPEAK: {
                        int mode = data.dataAvail() >= 4 ? data.readInt() : 1;
                        ParcelFileDescriptor[] p = ParcelFileDescriptor.createPipe();
                        new Thread(() -> speak(p[0], mode)).start();
                        reply.writeInt(1); p[1].writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        return true;
                    }
                    case HELLO: {
                        IBinder app = data.readStrongBinder();
                        appHasBinder = true;
                        if (app != null) app.linkToDeath(() -> appHasBinder = false, 0);
                        reply.writeInt(1); return true;
                    }
                }
            } catch (Throwable t) {
                reply.writeInt(0);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    static void tap(int source, ParcelFileDescriptor w) {
        AudioRecord r = null;
        try (FileOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(w)) {
            AudioFormat fmt = new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
            r = new AudioRecord.Builder().setContext(ctx).setAudioSource(source).setAudioFormat(fmt)
                    .setBufferSizeInBytes(RATE * 2).build();
            if (r.getState() != AudioRecord.STATE_INITIALIZED) return;
            byte[] buf = new byte[320];   // 20 ms
            r.startRecording();
            while (true) {
                int n = r.read(buf, 0, buf.length);
                if (n < 0) break;
                out.write(buf, 0, n);     // fails once PAA closes its end
            }
        } catch (IOException ignored) {
        } finally {
            if (r != null) { try { r.stop(); } catch (Throwable ignored) {} r.release(); }
        }
    }

    static void speak(ParcelFileDescriptor rd, int mode) {
        AudioTrack t = null, local = null;
        try (FileInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(rd)) {
            AudioFormat fmt = new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
            if (mode != 3) {
                Method m = AudioManager.class.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class);
                t = (AudioTrack) m.invoke(am, fmt);
                t.play();
            }
            if (mode != 1) {
                // the owner hears it too: played into the call's own output (earpiece / earbuds), not the loudspeaker
                local = new AudioTrack.Builder().setAudioFormat(fmt).setAudioAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setBufferSizeInBytes(RATE * 2).setTransferMode(AudioTrack.MODE_STREAM).build();
                local.play();
            }
            byte[] buf = new byte[1600];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (t != null) t.write(buf, 0, n);
                if (local != null) local.write(buf, 0, n);
            }
            Thread.sleep(300);
        } catch (Throwable ignored) {
        } finally {
            if (t != null) { try { t.stop(); } catch (Throwable ignored) {} t.release(); }
            if (local != null) { try { local.stop(); } catch (Throwable ignored) {} local.release(); }
        }
    }
}
