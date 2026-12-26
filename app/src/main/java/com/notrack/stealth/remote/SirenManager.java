package com.notrack.stealth.remote;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Self-contained high-decibel emergency siren generator using AudioTrack (USAGE_ALARM).
 * Forces STREAM_ALARM to maximum volume, holds a partial WakeLock while active,
 * and requires zero external audio asset files.
 */
public final class SirenManager {

    private static final String TAG = "SirenManager";
    public static final String ACTION_SIREN_STATE_CHANGED = "com.notrack.stealth.action.SIREN_STATE_CHANGED";
    private static final int SAMPLE_RATE = 22050;
    private static final long MAX_SIREN_DURATION_MS = 5 * 60_000L; // 5-minute safety ceiling
    private static final AtomicBoolean SIREN_RUNNING = new AtomicBoolean(false);
    private static volatile Thread sSirenThread;

    private SirenManager() {
    }

    public static boolean isRunning() {
        return SIREN_RUNNING.get();
    }

    public static synchronized void startSiren(@NonNull Context context) {
        final Context appCtx = context.getApplicationContext();
        AntiTheftConfig.getInstance(appCtx).setSirenActive(true);
        notifySirenState(appCtx, true);
        if (!SIREN_RUNNING.compareAndSet(false, true)) {
            return;
        }

        Thread t = new Thread(() -> runSirenLoop(appCtx), "AT-Siren");
        t.setDaemon(true);
        sSirenThread = t;
        t.start();
    }

    public static synchronized void stopSiren(@NonNull Context context) {
        final Context appCtx = context.getApplicationContext();
        AntiTheftConfig.getInstance(appCtx).setSirenActive(false);
        SIREN_RUNNING.set(false);
        Thread t = sSirenThread;
        if (t != null) {
            t.interrupt();
            sSirenThread = null;
        }
        notifySirenState(appCtx, false);
    }

    private static void notifySirenState(@NonNull Context appCtx, boolean active) {
        try {
            android.content.Intent i = new android.content.Intent(ACTION_SIREN_STATE_CHANGED);
            i.setPackage(appCtx.getPackageName());
            i.putExtra("active", active);
            appCtx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
        com.notrack.stealth.core.SafeExecutor.runIo("siren-hb", () -> {
            try {
                FirebaseTelemetryClient.pushHeartbeat(appCtx);
            } catch (Throwable ignored) {
            }
        });
    }

    private static void runSirenLoop(@NonNull Context ctx) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wakeLock = null;
        AudioTrack track = null;
        int previousAlarmVolume = -1;

        try {
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AntiTheft:SirenWakeLock");
                wakeLock.acquire(MAX_SIREN_DURATION_MS + 5000L);
            }

            if (am != null) {
                previousAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM);
                int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0);
            }

            int bufSamples = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            bufSamples = Math.max(bufSamples, 2048);

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();

            track = new AudioTrack(attrs, format, bufSamples, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            track.play();

            short[] buffer = new short[1024];
            double phase = 0.0;
            long startedAt = System.currentTimeMillis();
            long sampleCounter = 0;

            while (SIREN_RUNNING.get() && (System.currentTimeMillis() - startedAt) < MAX_SIREN_DURATION_MS) {
                // Keep alarm volume maxed in case thief tries to lower volume
                if (am != null) {
                    int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                    if (am.getStreamVolume(AudioManager.STREAM_ALARM) < maxVol) {
                        am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0);
                    }
                }

                for (int i = 0; i < buffer.length; i++) {
                    double timeSec = (double) sampleCounter / SAMPLE_RATE;
                    // Alternating urgent dual-tone European/emergency sweep (780 Hz <-> 1380 Hz)
                    double lfo = 0.5 * (1.0 + Math.sin(2.0 * Math.PI * 1.8 * timeSec));
                    double freq = 780.0 + (600.0 * lfo);
                    phase += (2.0 * Math.PI * freq) / SAMPLE_RATE;
                    if (phase > 2.0 * Math.PI) phase -= 2.0 * Math.PI;
                    buffer[i] = (short) (Math.sin(phase) * 32000.0);
                    sampleCounter++;
                }
                track.write(buffer, 0, buffer.length);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Siren playback error: " + t.getMessage(), t);
        } finally {
            SIREN_RUNNING.set(false);
            AntiTheftConfig.getInstance(ctx).setSirenActive(false);
            notifySirenState(ctx, false);
            if (track != null) {
                try {
                    track.stop();
                } catch (Throwable ignored) {
                }
                try {
                    track.release();
                } catch (Throwable ignored) {
                }
            }
            if (am != null && previousAlarmVolume >= 0) {
                try {
                    am.setStreamVolume(AudioManager.STREAM_ALARM, previousAlarmVolume, 0);
                } catch (Throwable ignored) {
                }
            }
            if (wakeLock != null && wakeLock.isHeld()) {
                try {
                    wakeLock.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
