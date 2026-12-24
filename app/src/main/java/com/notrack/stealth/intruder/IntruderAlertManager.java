package com.notrack.stealth.intruder;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.SafeExecutor;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.location.LocationTracker;
import com.notrack.stealth.remote.FirebaseTelemetryClient;
import com.notrack.stealth.remote.RemoteCommandExecutor;
import com.notrack.stealth.sim.SimMonitorManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates single-flight intruder evidence capture so hardware Camera2 and Mic resources
 * never collide under rapid repeated wrong password attempts:
 *   1. Captures 5 silent low-light-enhanced front camera photos (flash OFF)
 *   2. Captures a 6-second front camera MP4 video with audio (flash OFF)
 *   3. Captures a separate 6-second noise-suppressed WAV speech clip
 *   4. Resolves fresh GPS/Wi-Fi/Cell location + SIM status
 *   5. Emails all evidence via Gmail SMTP (or queues offline) and logs to Firebase RTDB
 */
public final class IntruderAlertManager {

    private static final String TAG = "IntruderAlertManager";
    private static final AtomicBoolean CAPTURE_IN_PROGRESS = new AtomicBoolean(false);
    private static final long MIN_COOLDOWN_MS = 20_000L;
    private static volatile long sLastCompletedAt = 0L;

    private IntruderAlertManager() {
    }

    public static void captureAndAlertAsync(@NonNull Context context, @NonNull String triggerReason) {
        final Context appCtx = context.getApplicationContext();
        long now = System.currentTimeMillis();
        if (now - sLastCompletedAt < MIN_COOLDOWN_MS) {
            Log.d(TAG, "Intruder capture throttled by cooldown");
            return;
        }
        if (!CAPTURE_IN_PROGRESS.compareAndSet(false, true)) {
            Log.d(TAG, "Intruder capture already running; skipping duplicate trigger");
            return;
        }

        SafeExecutor.runAlertSequential("intruder-capture-pipeline", () -> {
            try {
                executePipeline(appCtx, triggerReason);
            } finally {
                sLastCompletedAt = System.currentTimeMillis();
                CAPTURE_IN_PROGRESS.set(false);
            }
        });
    }

    private static void executePipeline(@NonNull Context ctx, @NonNull String triggerReason) {
        Log.i(TAG, "Starting intruder evidence capture: " + triggerReason);
        File evidenceDir = new File(ctx.getFilesDir(), "intruder_evidence");
        if (!evidenceDir.exists()) evidenceDir.mkdirs();

        String prefix = "intruder_" + System.currentTimeMillis();
        List<File> attachments = new ArrayList<>();

        // 1. Burst front photos (5 clear enhanced frames, zero flash)
        List<File> burstPhotos = SilentCameraCapturer.captureBurstBlocking(ctx, evidenceDir, prefix);
        attachments.addAll(burstPhotos);

        // 2. Front video clip (6s MP4)
        File videoFile = SilentVideoCapturer.recordFrontVideoBlocking(ctx, evidenceDir, prefix);
        if (videoFile != null) {
            attachments.add(videoFile);
        }

        // 3. Separate noise-suppressed audio clip (6s clean WAV)
        File cleanAudio = NoiseSuppressedAudioRecorder.recordCleanClipBlocking(ctx, evidenceDir, prefix);
        if (cleanAudio != null) {
            attachments.add(cleanAudio);
        }

        // 4. Current location & telemetry
        LocationTracker tracker = new LocationTracker(ctx);
        LocationSnapshot snap = tracker.getCurrentOrLastKnownBlocking(5000L);
        String simSummary = SimMonitorManager.getCurrentSimSummary(ctx);

        StringBuilder body = new StringBuilder();
        body.append("ANTI-THEFT INTRUDER ALERT\n");
        body.append("=========================\n");
        body.append("Device ID: ").append(AntiTheftConfig.getInstance(ctx).getDeviceId()).append("\n");
        body.append("Model: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        body.append("Trigger: ").append(triggerReason).append("\n");
        body.append("Captured: ").append(burstPhotos.size()).append(" photos, ")
                .append(videoFile != null ? "1 video" : "0 video").append(", ")
                .append(cleanAudio != null ? "1 clean audio" : "0 audio").append("\n\n");

        if (snap != null) {
            body.append(snap.toReadableSummary()).append("\n\n");
            FirebaseTelemetryClient.pushLocation(ctx, snap, "intruder_alert");
        } else {
            body.append("Location: Unavailable (GPS/Network disabled or no permission)\n\n");
        }
        body.append("SIM Info:\n").append(simSummary).append("\n");

        FirebaseTelemetryClient.pushAlertEvent(ctx, "INTRUDER", triggerReason, snap);
        EmailAlertSender.sendAlertOrQueue(
                ctx,
                "[Anti-Theft] INTRUDER ALERT - " + triggerReason,
                body.toString(),
                attachments
        );

        String trusted = AntiTheftConfig.getInstance(ctx).getTrustedPhone();
        if (!trusted.isEmpty()) {
            String maps = snap != null ? snap.getGoogleMapsUrl() : "Location unavailable";
            RemoteCommandExecutor.sendSmsSafe(ctx, trusted,
                    "ANTI-THEFT INTRUDER (" + triggerReason + "): " + maps);
        }

        pruneOldEvidence(evidenceDir, 30);
    }

    private static void pruneOldEvidence(File dir, int maxFiles) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length <= maxFiles) return;
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            int toDelete = files.length - maxFiles;
            for (int i = 0; i < toDelete; i++) {
                files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }
}
