package com.notrack.stealth.remote;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import com.notrack.stealth.MainActivity;
import com.notrack.stealth.R;
import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.SafeExecutor;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.update.UpdateManager;

import java.util.Map;

/**
 * Industry-standard Firebase Cloud Messaging (FCM) receiver.
 * Works alongside local health alerts & SSE command stream so remote commands,
 * security warnings, and OTA update alerts wake the device reliably even when the app is closed.
 */
public class StealthFcmService extends FirebaseMessagingService {

    private static final String TAG = "StealthFcmService";
    private static final int FCM_NOTIFICATION_BASE_ID = 9200;

    /** Ensures the device FCM token is fetched and published to its isolated RTDB status node. */
    public static void syncTokenAsync(@NonNull Context context) {
        final Context appCtx = context.getApplicationContext();
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                if (!task.isSuccessful() || task.getResult() == null) {
                    Log.w(TAG, "FCM token fetch failed: " + (task.getException() != null ? task.getException().getMessage() : "unknown"));
                    return;
                }
                String token = task.getResult().trim();
                if (!token.isEmpty()) {
                    AntiTheftConfig cfg = AntiTheftConfig.getInstance(appCtx);
                    String prev = cfg.getFcmToken();
                    cfg.setFcmToken(token);
                    if (!token.equals(prev)) {
                        cfg.appendActivityLog("[FCM] Push token registered");
                    }
                    SafeExecutor.runIo("fcm-token-sync", () -> FirebaseTelemetryClient.pushHeartbeat(appCtx));
                    Log.i(TAG, "FCM token synced");
                }
            });
            // Subscribe all devices to OTA update topic for instant update broadcasts
            FirebaseMessaging.getInstance().subscribeToTopic("antitheft_updates");
        } catch (Throwable t) {
            Log.w(TAG, "FCM syncTokenAsync error: " + t.getMessage());
        }
    }

    @Override
    public void onNewToken(@NonNull String token) {
        super.onNewToken(token);
        String clean = token.trim();
        if (clean.isEmpty()) return;
        AntiTheftConfig.getInstance(this).setFcmToken(clean);
        SafeExecutor.runIo("fcm-new-token", () -> FirebaseTelemetryClient.pushHeartbeat(getApplicationContext()));
        Log.i(TAG, "New FCM token saved & synced");
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage message) {
        super.onMessageReceived(message);
        Context app = getApplicationContext();
        Map<String, String> data = message.getData();

        // 1. Security hardening (AND-02): never execute unauthenticated commands directly from FCM payloads.
        //    Only accept UPDATE_CHECK or generic wake hints to poll the authenticated command queue.
        String action = data.get("action");
        if (action != null && !action.trim().isEmpty()) {
            final String act = action.trim();
            SafeExecutor.runIo("fcm-wake-hint", () -> {
                if ("UPDATE_CHECK".equalsIgnoreCase(act)) {
                    UpdateManager.checkForUpdateSync(app);
                } else {
                    Log.i(TAG, "Ignoring direct FCM action [" + act + "]; polling command queue instead");
                    RemoteCommandExecutor.pollAndExecuteRemoteCommands(app);
                }
            });
        }

        // 2. Also handle update broadcast topic/type (hold execution until check starts)
        if ("update".equalsIgnoreCase(data.get("type")) && (action == null || action.trim().isEmpty())) {
            try {
                UpdateManager.checkForUpdateSync(app);
            } catch (Throwable ignored) {
                UpdateManager.checkForUpdateAsync(app);
            }
        }

        // 3. Display branded notification (app logo + name + high-priority channel)
        String title = data.get("title");
        String body = data.get("body");
        if (message.getNotification() != null) {
            if (title == null || title.isEmpty()) title = message.getNotification().getTitle();
            if (body == null || body.isEmpty()) body = message.getNotification().getBody();
        }
        if ((title != null && !title.isEmpty()) || (body != null && !body.isEmpty())) {
            String safeTitle = title != null && !title.isEmpty() ? title : getString(R.string.app_name);
            String safeBody = body != null ? body : "";
            try {
                AntiTheftConfig.getInstance(app).appendActivityLog("[FCM] " + safeTitle);
            } catch (Throwable ignored) {}
            showBrandedNotification(app, safeTitle, safeBody);
        } else if (action != null && !action.trim().isEmpty()) {
            try {
                AntiTheftConfig.getInstance(app).appendActivityLog("[FCM] Action: " + action.trim());
            } catch (Throwable ignored) {}
        }
    }

    private void showBrandedNotification(@NonNull Context app, @NonNull String title, @NonNull String body) {
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            AntiTheftMonitorService.ensureAlertChannel(app);

            Intent openIntent = new Intent(app, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(app, FCM_NOTIFICATION_BASE_ID, openIntent, piFlags);

            Notification notif = new NotificationCompat.Builder(app, AntiTheftMonitorService.ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_shield)
                    .setLargeIcon(UpdateManager.getAppIconBitmap(app))
                    .setColor(0xFF10B981)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build();

            int nid = FCM_NOTIFICATION_BASE_ID + (int) (System.currentTimeMillis() % 500);
            nm.notify(nid, notif);
        } catch (Throwable t) {
            Log.e(TAG, "showBrandedNotification error: " + t.getMessage(), t);
        }
    }
}
