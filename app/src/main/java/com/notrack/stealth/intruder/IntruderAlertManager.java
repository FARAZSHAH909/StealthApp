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
        String deviceId = AntiTheftConfig.getInstance(ctx).getDeviceId();
        String simSummary = SimMonitorManager.getCurrentSimSummary(ctx);

        // 1. Capture 5 silent enhanced front photos + quick location and send INSTANT Email #1
        List<File> burstPhotos = SilentCameraCapturer.captureBurstBlocking(ctx, evidenceDir, prefix);
        LocationTracker tracker = new LocationTracker(ctx);
        LocationSnapshot snap = tracker.getCurrentOrLastKnownBlocking(4000L);
        if (snap != null) {
            FirebaseTelemetryClient.pushLocation(ctx, snap, "intruder_alert");
        }
        FirebaseTelemetryClient.pushAlertEvent(ctx, "INTRUDER", triggerReason, snap);

        String trusted = AntiTheftConfig.getInstance(ctx).getTrustedPhone();
        if (!trusted.isEmpty()) {
            String maps = snap != null ? snap.getGoogleMapsUrl() : "Location unavailable";
            RemoteCommandExecutor.sendSmsSafe(ctx, trusted,
                    "ANTI-THEFT INTRUDER (" + triggerReason + "): " + maps);
        }

        StringBuilder fastBody = new StringBuilder();
        fastBody.append("ANTI-THEFT INTRUDER ALERT (PHOTOS + LOCATION)\n");
        fastBody.append("==============================================\n");
        fastBody.append("Device ID: ").append(deviceId).append("\n");
        fastBody.append("Model: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        fastBody.append("Trigger: ").append(triggerReason).append("\n");
        fastBody.append("Photos Captured: ").append(burstPhotos.size()).append("\n\n");
        fastBody.append(snap != null ? snap.toReadableSummary() : "Location: Unavailable").append("\n\n");
        fastBody.append("SIM Info:\n").append(simSummary).append("\n");
        fastBody.append("\nVideo + noise-suppressed audio follow in the next email.");

        // Dispatch Email #1 immediately (small payload -> arrives fast in inbox!)
        final List<File> photosCopy = new ArrayList<>(burstPhotos);
        final String fastEmailBody = fastBody.toString();
        SafeExecutor.runIo("intruder-fast-email", () ->
                EmailAlertSender.sendAlertOrQueue(
                        ctx,
                        "[Anti-Theft] INTRUDER PHOTOS - " + triggerReason,
                        fastEmailBody,
                        photosCopy
                ));

        // 2. Record front video clip (6s MP4) + separate clean audio (6s WAV)
        List<File> mediaAttachments = new ArrayList<>();
        File videoFile = SilentVideoCapturer.recordFrontVideoBlocking(ctx, evidenceDir, prefix);
        if (videoFile != null) {
            mediaAttachments.add(videoFile);
        }

        File cleanAudio = NoiseSuppressedAudioRecorder.recordCleanClipBlocking(ctx, evidenceDir, prefix);
        if (cleanAudio != null) {
            mediaAttachments.add(cleanAudio);
        }

        AntiTheftConfig.getInstance(ctx).appendActivityLog(
                "Captured " + burstPhotos.size() + " photos, "
                        + (videoFile != null ? "1 video" : "0 video") + ", "
                        + (cleanAudio != null ? "1 audio" : "0 audio") + " (" + triggerReason + ")");

        if (!mediaAttachments.isEmpty()) {
            StringBuilder mediaBody = new StringBuilder();
            mediaBody.append("ANTI-THEFT INTRUDER ALERT (VIDEO + CLEAN AUDIO)\n");
            mediaBody.append("================================================\n");
            mediaBody.append("Device ID: ").append(deviceId).append("\n");
            mediaBody.append("Trigger: ").append(triggerReason).append("\n");
            mediaBody.append("Attached: ")
                    .append(videoFile != null ? "1 video (MP4)" : "0 video").append(", ")
                    .append(cleanAudio != null ? "1 clean audio (WAV)" : "0 audio").append("\n\n");
            mediaBody.append(snap != null ? snap.toReadableSummary() : "Location: Unavailable").append("\n");

            EmailAlertSender.sendAlertOrQueue(
                    ctx,
                    "[Anti-Theft] INTRUDER VIDEO & AUDIO - " + triggerReason,
                    mediaBody.toString(),
                    mediaAttachments
            );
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
