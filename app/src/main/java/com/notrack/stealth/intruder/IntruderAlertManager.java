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

        // 1. Capture FRONT (4) + BACK (3) silent enhanced photos + quick location -> INSTANT Email #1
        List<File> frontPhotos = SilentCameraCapturer.captureBurstBlockingForLens(
                ctx, evidenceDir, prefix,
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT, 4, "front");
        List<File> backPhotos = SilentCameraCapturer.captureBurstBlockingForLens(
                ctx, evidenceDir, prefix,
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK, 3, "back");

        List<File> allPhotos = new ArrayList<>();
        allPhotos.addAll(frontPhotos);
        allPhotos.addAll(backPhotos);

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
        fastBody.append("ANTI-THEFT INTRUDER ALERT (FRONT + BACK PHOTOS)\n");
        fastBody.append("================================================\n");
        fastBody.append("Device ID: ").append(deviceId).append("\n");
        fastBody.append("Model: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        fastBody.append("Trigger: ").append(triggerReason).append("\n");
        fastBody.append("Photos: ").append(frontPhotos.size()).append(" Front + ")
                .append(backPhotos.size()).append(" Back\n\n");
        fastBody.append(snap != null ? snap.toReadableSummary() : "Location: Unavailable").append("\n\n");
        fastBody.append("SIM Info:\n").append(simSummary).append("\n");
        fastBody.append("\n2 videos (12s Front + 12s Back) and 30s clean audio follow immediately.");

        final List<File> photosCopy = new ArrayList<>(allPhotos);
        final String fastEmailBody = fastBody.toString();
        SafeExecutor.runIo("intruder-fast-email", () ->
                EmailAlertSender.sendAlertOrQueue(
                        ctx,
                        "[Anti-Theft] INTRUDER PHOTOS (F+B) - " + triggerReason,
                        fastEmailBody,
                        photosCopy
                ));

        // 2. Record 2 longer videos (12s Front + 12s Back) -> Email #2
        List<File> videoAttachments = new ArrayList<>();
        File frontVideo = SilentVideoCapturer.recordVideoForLensBlocking(
                ctx, evidenceDir, prefix,
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT, 12_000, "front");
        if (frontVideo != null) videoAttachments.add(frontVideo);

        File backVideo = SilentVideoCapturer.recordVideoForLensBlocking(
                ctx, evidenceDir, prefix,
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK, 12_000, "back");
        if (backVideo != null) videoAttachments.add(backVideo);

        if (!videoAttachments.isEmpty()) {
            final List<File> videosCopy = new ArrayList<>(videoAttachments);
            final String videoBody = "ANTI-THEFT INTRUDER VIDEOS (12s FRONT + 12s BACK)\n"
                    + "Device ID: " + deviceId + "\n"
                    + "Trigger: " + triggerReason + "\n"
                    + "Attached: " + videosCopy.size() + " MP4 video(s)\n\n"
                    + (snap != null ? snap.toReadableSummary() : "Location: Unavailable");
            SafeExecutor.runIo("intruder-video-email", () ->
                    EmailAlertSender.sendAlertOrQueue(
                            ctx,
                            "[Anti-Theft] INTRUDER VIDEOS (F+B) - " + triggerReason,
                            videoBody,
                            videosCopy
                    ));
        }

        // 3. Record continuous 30-second noise-suppressed audio clip -> Email #3
        File cleanAudio = NoiseSuppressedAudioRecorder.recordCleanClipBlocking(ctx, evidenceDir, prefix);
        AntiTheftConfig.getInstance(ctx).appendActivityLog(
                "Captured " + frontPhotos.size() + "F+" + backPhotos.size() + "B photos, "
                        + videoAttachments.size() + " videos, "
                        + (cleanAudio != null ? "30s audio" : "0 audio") + " (" + triggerReason + ")");

        if (cleanAudio != null) {
            List<File> audioList = new ArrayList<>();
            audioList.add(cleanAudio);
            String audioBody = "ANTI-THEFT CONTINUOUS CLEAN AUDIO (30s)\n"
                    + "Device ID: " + deviceId + "\n"
                    + "Trigger: " + triggerReason + "\n\n"
                    + (snap != null ? snap.toReadableSummary() : "Location: Unavailable");
            EmailAlertSender.sendAlertOrQueue(
                    ctx,
                    "[Anti-Theft] INTRUDER AUDIO (30s) - " + triggerReason,
                    audioBody,
                    audioList
            );
        }

        pruneOldEvidence(evidenceDir, 45);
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
