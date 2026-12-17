package com.notrack.stealth.accessibility;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.notrack.stealth.security.EncryptionUtils;
import com.notrack.stealth.sync.FirebaseHelper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Offline-resilient Firebase RTDB synchronization manager for Full Screen Accessibility telemetry.
 *
 * Encrypts sensitive UI hierarchy payloads (window title, captured texts, button states) using
 * AES-256-GCM (compatible with Dashboard WebCrypto decryption) and queues unsynced records in a
 * bounded local JSONL file so offline captures are never lost and never cause OOM.
 */
public final class AccessibilitySyncManager {

    private static final String TAG = "AccessibilitySyncMgr";
    private static final String QUEUE_FILE_NAME = "a11y_pending_queue.jsonl";
    public static final int MAX_PENDING_QUEUE = 400;
    private static final int FLUSH_BATCH_LIMIT = 80;
    private static final long SYNC_INTERVAL_MS = 60 * 60 * 1000L; // 1 hour production batch flush

    private static final Object FILE_LOCK = new Object();
    private static volatile ThreadPoolExecutor sSyncExecutor;
    private static volatile long sLastFlushAttemptMs = 0L;

    public static final class QueuedRecord {
        public final String eventId;
        public final String deviceId;
        public final String jsonPayload;

        public QueuedRecord(@NonNull String eventId, @NonNull String deviceId, @NonNull String jsonPayload) {
            this.eventId = eventId;
            this.deviceId = deviceId;
            this.jsonPayload = jsonPayload;
        }
    }

    private AccessibilitySyncManager() {}

    public static void enqueueSnapshot(@Nullable Context context, @Nullable ScreenHierarchySnapshot snapshot) {
        if (context == null || snapshot == null) return;
        final Context appCtx = context.getApplicationContext();

        ensureExecutor().execute(() -> {
            try {
                QueuedRecord record = buildQueuedRecord(appCtx, snapshot);
                File queueFile = new File(appCtx.getFilesDir(), QUEUE_FILE_NAME);
                appendToQueueFile(queueFile, record, MAX_PENDING_QUEUE);
                long now = System.currentTimeMillis();
                // Always store locally in backup queue immediately; push to cloud hourly (or when buffer fills)
                if ((now - sLastFlushAttemptMs) >= SYNC_INTERVAL_MS
                        || countLinesFast(queueFile) >= 200) {
                    sLastFlushAttemptMs = now;
                    flushPendingQueueSync(appCtx);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed enqueueing accessibility snapshot: " + t.getMessage());
            }
        });
    }

    private static int countLinesFast(@NonNull File file) {
        if (!file.exists()) return 0;
        int lines = 0;
        synchronized (FILE_LOCK) {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                while (br.readLine() != null) lines++;
            } catch (Exception ignored) {}
        }
        return lines;
    }

    public static void flushPendingQueueAsync(@Nullable Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        ensureExecutor().execute(() -> flushPendingQueueSync(appCtx));
    }

    public static void publishDeviceStatusAsync(@Nullable Context context,
                                                @Nullable String activePackage,
                                                boolean loggingActive,
                                                @Nullable String reason) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        ensureExecutor().execute(() -> {
            try {
                String deviceId = fetchDeviceId(appCtx);
                String model = Build.MANUFACTURER + " " + Build.MODEL;
                long now = System.currentTimeMillis();
                String statusJson = buildStatusJson(deviceId, model, activePackage, loggingActive, reason, now);
                FirebaseHelper.sendAccessibilityStatusRestPut(deviceId, statusJson);
            } catch (Throwable t) {
                Log.d(TAG, "Accessibility status publish skipped: " + t.getMessage());
            }
        });
    }

    public static void flushPendingQueueSync(@Nullable Context context) {
        if (context == null) return;
        File queueFile = new File(context.getFilesDir(), QUEUE_FILE_NAME);
        List<QueuedRecord> pending = readQueueFile(queueFile);
        if (pending.isEmpty()) return;

        int attempted = 0;
        int syncedCount = 0;
        List<QueuedRecord> remaining = new ArrayList<>();

        for (int i = 0; i < pending.size(); i++) {
            QueuedRecord record = pending.get(i);
            if (attempted < FLUSH_BATCH_LIMIT) {
                attempted++;
                boolean ok = FirebaseHelper.sendAccessibilityRestPut(
                        record.deviceId, record.eventId, record.jsonPayload);
                if (ok) {
                    syncedCount++;
                    continue;
                }
                // Network offline or unreachable: keep current and all following records queued
                for (int j = i; j < pending.size(); j++) {
                    remaining.add(pending.get(j));
                }
                break;
            } else {
                remaining.add(record);
            }
        }

        if (syncedCount > 0) {
            rewriteQueueFile(queueFile, remaining);
            Log.i(TAG, "Synced " + syncedCount + " accessibility snapshots to Firebase RTDB (remaining=" + remaining.size() + ")");
        }
    }

    @NonNull
    static QueuedRecord buildQueuedRecord(@NonNull Context context, @NonNull ScreenHierarchySnapshot snapshot) {
        String deviceId = fetchDeviceId(context);
        String deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
        String hashPrefix = snapshot.contentHash != null && snapshot.contentHash.length() >= 8
                ? snapshot.contentHash.substring(0, 8)
                : Integer.toHexString(snapshot.hashCode());
        String eventId = snapshot.timestampMs + "_" + hashPrefix;

        EncryptionUtils.EncryptedPayload titleEnc = EncryptionUtils.encryptWebCrypto(snapshot.windowTitle);
        EncryptionUtils.EncryptedPayload payloadEnc = EncryptionUtils.encryptWebCrypto(snapshot.toCompactJson());

        String json = buildRecordJson(
                eventId,
                deviceId,
                deviceModel,
                snapshot.packageName,
                snapshot.eventTypeName,
                titleEnc.ciphertextBase64,
                payloadEnc.ciphertextBase64,
                payloadEnc.nonceBase64,
                snapshot.textEntries.size(),
                snapshot.buttonStates.size(),
                snapshot.visitedNodes,
                snapshot.truncated,
                snapshot.contentHash,
                snapshot.timestampMs
        );
        return new QueuedRecord(eventId, deviceId, json);
    }

    @NonNull
    public static String buildRecordJson(String eventId,
                                         String deviceId,
                                         String deviceModel,
                                         String appPackageName,
                                         String eventType,
                                         String encryptedTitle,
                                         String encryptedPayload,
                                         String iv,
                                         int textCount,
                                         int buttonCount,
                                         int visitedNodes,
                                         boolean truncated,
                                         String contentHash,
                                         long timestamp) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        appendStr(sb, "event_id", eventId, true);
        appendStr(sb, "device_id", deviceId, false);
        appendStr(sb, "device_model", deviceModel, false);
        appendStr(sb, "app_package_name", appPackageName, false);
        appendStr(sb, "event_type", eventType, false);
        appendStr(sb, "window_title", encryptedTitle, false);
        appendStr(sb, "payload", encryptedPayload, false);
        appendStr(sb, "iv", iv, false);
        appendStr(sb, "encryption_algorithm", "AES-256-GCM", false);
        sb.append(",\"text_count\":").append(textCount);
        sb.append(",\"button_count\":").append(buttonCount);
        sb.append(",\"visited_nodes\":").append(visitedNodes);
        sb.append(",\"truncated\":").append(truncated);
        appendStr(sb, "content_hash", contentHash, false);
        sb.append(",\"timestamp\":").append(timestamp);
        sb.append(",\"sync_status\":true");
        sb.append('}');
        return sb.toString();
    }

    @NonNull
    public static String buildStatusJson(String deviceId,
                                         String deviceModel,
                                         String activePackage,
                                         boolean loggingActive,
                                         String reason,
                                         long updatedAt) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        appendStr(sb, "device_id", deviceId, true);
        appendStr(sb, "device_model", deviceModel, false);
        appendStr(sb, "active_package", activePackage != null ? activePackage : "", false);
        sb.append(",\"logging_active\":").append(loggingActive);
        appendStr(sb, "reason", reason != null ? reason : "", false);
        sb.append(",\"updated_at\":").append(updatedAt);
        sb.append('}');
        return sb.toString();
    }

    static void appendToQueueFile(@NonNull File queueFile, @NonNull QueuedRecord record, int maxEntries) {
        synchronized (FILE_LOCK) {
            List<QueuedRecord> existing = readQueueFileLocked(queueFile);
            existing.add(record);
            while (existing.size() > maxEntries) {
                existing.remove(0);
            }
            rewriteQueueFileLocked(queueFile, existing);
        }
    }

    @NonNull
    static List<QueuedRecord> readQueueFile(@NonNull File queueFile) {
        synchronized (FILE_LOCK) {
            return readQueueFileLocked(queueFile);
        }
    }

    static void rewriteQueueFile(@NonNull File queueFile, @NonNull List<QueuedRecord> records) {
        synchronized (FILE_LOCK) {
            rewriteQueueFileLocked(queueFile, records);
        }
    }

    @NonNull
    private static List<QueuedRecord> readQueueFileLocked(@NonNull File queueFile) {
        List<QueuedRecord> out = new ArrayList<>();
        if (!queueFile.exists()) return out;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(queueFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                int firstSep = line.indexOf('\t');
                if (firstSep <= 0) continue;
                int secondSep = line.indexOf('\t', firstSep + 1);
                if (secondSep <= firstSep + 1) continue;
                String devId = line.substring(0, firstSep);
                String evId = line.substring(firstSep + 1, secondSep);
                String json = line.substring(secondSep + 1);
                out.add(new QueuedRecord(evId, devId, json));
            }
        } catch (Exception e) {
            Log.w(TAG, "Error reading accessibility queue file: " + e.getMessage());
        }
        return out;
    }

    private static void rewriteQueueFileLocked(@NonNull File queueFile, @NonNull List<QueuedRecord> records) {
        File parent = queueFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        if (records.isEmpty()) {
            if (queueFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                queueFile.delete();
            }
            return;
        }
        File temp = new File(queueFile.getAbsolutePath() + ".tmp");
        try (BufferedWriter bw = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(temp, false), StandardCharsets.UTF_8))) {
            for (QueuedRecord r : records) {
                String cleanDev = r.deviceId.replace('\t', '_').replace('\n', '_').replace('\r', '_');
                String cleanEv = r.eventId.replace('\t', '_').replace('\n', '_').replace('\r', '_');
                String cleanJson = r.jsonPayload.replace('\n', ' ').replace('\r', ' ');
                bw.write(cleanDev);
                bw.write('\t');
                bw.write(cleanEv);
                bw.write('\t');
                bw.write(cleanJson);
                bw.newLine();
            }
            bw.flush();
        } catch (Exception e) {
            Log.w(TAG, "Error writing accessibility queue temp file: " + e.getMessage());
            return;
        }
        if (queueFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            queueFile.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        temp.renameTo(queueFile);
    }

    private static synchronized ThreadPoolExecutor ensureExecutor() {
        if (sSyncExecutor == null || sSyncExecutor.isShutdown() || sSyncExecutor.isTerminated()) {
            sSyncExecutor = new ThreadPoolExecutor(
                    1,
                    1,
                    30L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(32),
                    r -> {
                        Thread t = new Thread(r, "a11y-firebase-sync");
                        t.setDaemon(true);
                        t.setPriority(Thread.NORM_PRIORITY - 1);
                        return t;
                    },
                    new ThreadPoolExecutor.DiscardOldestPolicy()
            );
            sSyncExecutor.allowCoreThreadTimeOut(true);
        }
        return sSyncExecutor;
    }

    public static String fetchDeviceId(@NonNull Context context) {
        try {
            String id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            return id != null && !id.isEmpty() ? id : "unknown_device";
        } catch (Exception e) {
            return "unknown_device";
        }
    }

    private static void appendStr(StringBuilder sb, String key, String value, boolean first) {
        if (!first) sb.append(',');
        appendEscaped(sb, key);
        sb.append(':');
        appendEscaped(sb, value != null ? value : "");
    }

    private static void appendEscaped(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
