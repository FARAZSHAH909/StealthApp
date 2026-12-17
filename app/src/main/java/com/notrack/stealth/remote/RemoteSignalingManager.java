package com.notrack.stealth.remote;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;
import com.notrack.stealth.R;
import com.notrack.stealth.sync.FirebaseHelper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Resilient On-Demand Signaling Listener on Firebase RTDB (`remote_sessions/{deviceId}`).
 * Binds directly to `FirebaseHelper.RTDB_URL` without blocking on anonymous auth,
 * writes presence over both REST PATCH and RTDB WebSocket SDK, and wakes RemoteScreenService
 * on demand when Dashboard sends `command == "START"`.
 */
public final class RemoteSignalingManager {

    private static final String TAG = "RemoteSignalingMgr";
    private static final String PREFS_NAME = "remote_signaling_prefs";
    private static final String KEY_LAST_REQUEST_ID = "last_handled_request_id";
    private static final String KEY_LAST_OAUTH_ID = "last_handled_oauth_id";
    private static final String PROMPT_CHANNEL_ID = "remote_consent_prompt_channel_v2";
    private static final int PROMPT_NOTIFICATION_ID = 9401;
    private static final int OAUTH_NOTIFICATION_ID = 9402;

    private static final ExecutorService REST_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService POLL_EXECUTOR = Executors.newSingleThreadScheduledExecutor();
    private static final AtomicBoolean sListenerBound = new AtomicBoolean(false);
    private static volatile String sLastHandledRequestId = "";
    private static volatile DatabaseReference sSessionRef;
    private static volatile ValueEventListener sListener;

    private RemoteSignalingManager() {}

    public static void ensureListening(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();

        if (sLastHandledRequestId.isEmpty()) {
            try {
                SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                sLastHandledRequestId = prefs.getString(KEY_LAST_REQUEST_ID, "");
            } catch (Throwable ignored) {}
        }

        // Always refresh REST presence so Dashboard discovers this device immediately on resume/launch
        publishPresenceRestAsync(appCtx);

        if (!sListenerBound.compareAndSet(false, true)) {
            // Also trigger an immediate REST command check when Activity/Service resumes
            REST_EXECUTOR.execute(() -> pollCommandOnceSync(appCtx));
            return;
        }

        try {
            // Sign in anonymously in background without blocking RTDB listener
            try {
                FirebaseAuth auth = FirebaseAuth.getInstance();
                if (auth.getCurrentUser() == null) {
                    auth.signInAnonymously();
                }
            } catch (Throwable ignored) {}

            attachListener(appCtx);
            POLL_EXECUTOR.scheduleWithFixedDelay(
                    () -> pollCommandOnceSync(appCtx),
                    0L,
                    4L,
                    TimeUnit.SECONDS
            );
        } catch (Throwable t) {
            sListenerBound.set(false);
            Log.w(TAG, "Remote signaling startup notice: " + t.getMessage());
        }
    }

    private static void publishPresenceRestAsync(Context appCtx) {
        try {
            String deviceId = fetchDeviceId(appCtx);
            JSONObject json = new JSONObject();
            json.put("device_id", deviceId);
            json.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
            json.put("online_ready", true);
            json.put("ready_at", System.currentTimeMillis());
            patchRemoteSessionRestAsync(appCtx, json);
        } catch (Throwable t) {
            Log.w(TAG, "Presence payload error: " + t.getMessage());
        }
    }

    private static String resolveAuthQuery() {
        String token = null;
        try {
            FirebaseAuth auth = FirebaseAuth.getInstance();
            if (auth.getCurrentUser() == null) {
                com.google.android.gms.tasks.Tasks.await(
                        auth.signInAnonymously(), 3, TimeUnit.SECONDS);
            }
            if (auth.getCurrentUser() != null) {
                token = com.google.android.gms.tasks.Tasks.await(
                        auth.getCurrentUser().getIdToken(false), 3, TimeUnit.SECONDS).getToken();
            }
        } catch (Throwable ignored) {}
        try {
            return (token != null && !token.isEmpty())
                    ? ("?auth=" + java.net.URLEncoder.encode(token, "UTF-8"))
                    : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static String requestRtdbRestSync(String relativePath, String method, String methodOverride, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            String endpoint = FirebaseHelper.RTDB_URL + relativePath + ".json" + resolveAuthQuery();
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod(method);
            if (methodOverride != null && !methodOverride.isEmpty()) {
                conn.setRequestProperty("X-HTTP-Method-Override", methodOverride);
            }
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            if (jsonBody != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                    os.flush();
                }
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                return sb.toString();
            }
            Log.w(TAG, "RTDB REST " + method + " " + relativePath + " HTTP " + code);
        } catch (Throwable t) {
            Log.w(TAG, "RTDB REST error (" + relativePath + "): " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    public static void patchRemoteSessionRestAsync(Context appCtx, JSONObject json) {
        if (appCtx == null || json == null) return;
        REST_EXECUTOR.execute(() -> {
            String deviceId = fetchDeviceId(appCtx);
            requestRtdbRestSync("remote_sessions/" + deviceId, "POST", "PATCH", json.toString());
        });
    }

    public static void putRemoteSessionChildRestAsync(Context appCtx, String childPath, boolean pushNew, JSONObject json) {
        if (appCtx == null || childPath == null || json == null) return;
        REST_EXECUTOR.execute(() -> {
            String deviceId = fetchDeviceId(appCtx);
            requestRtdbRestSync(
                    "remote_sessions/" + deviceId + "/" + childPath,
                    pushNew ? "POST" : "PUT",
                    null,
                    json.toString()
            );
        });
    }

    private static void pollCommandOnceSync(Context appCtx) {
        try {
            String deviceId = fetchDeviceId(appCtx);
            String raw = requestRtdbRestSync("remote_sessions/" + deviceId, "GET", null, null);
            if (raw == null || raw.isEmpty() || "null".equals(raw.trim())) return;
            JSONObject obj = new JSONObject(raw);
            String command = obj.optString("command", "");
            String requestId = obj.optString("request_id", "");
            handleIncomingCommand(appCtx, command, requestId);

            String oauthUrl = obj.optString("google_oauth_url", "");
            String oauthReqId = obj.optString("google_oauth_request_id", "");
            handleGoogleOAuthRequest(appCtx, oauthUrl, oauthReqId);
        } catch (Throwable ignored) {}
    }

    private static void handleGoogleOAuthRequest(Context appCtx, String oauthUrl, String oauthReqId) {
        if (oauthUrl == null || !oauthUrl.startsWith("https://accounts.google.com/")) return;
        if (oauthReqId == null || oauthReqId.isEmpty()) return;
        try {
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String lastId = prefs.getString(KEY_LAST_OAUTH_ID, "");
            if (oauthReqId.equals(lastId)) return;
            prefs.edit().putString(KEY_LAST_OAUTH_ID, oauthReqId).apply();

            NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        PROMPT_CHANNEL_ID,
                        "Remote Session Requests",
                        NotificationManager.IMPORTANCE_HIGH
                );
                nm.createNotificationChannel(ch);
            }
            Intent viewIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(oauthUrl));
            viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(appCtx, 9406, viewIntent, flags);

            NotificationCompat.Builder nb = new NotificationCompat.Builder(appCtx, PROMPT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_shield_safety)
                    .setContentTitle("Connect Google Account")
                    .setContentText("Tap to link Gmail & Google Drive with your authorized Dashboard.")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(OAUTH_NOTIFICATION_ID, nb.build());
        } catch (Throwable ignored) {}
    }

    private static synchronized void handleIncomingCommand(Context appCtx, String command, String requestId) {
        if ("STOP".equalsIgnoreCase(command)) {
            RemoteScreenService.stopSession(appCtx, "STOPPED_BY_DASHBOARD");
            return;
        }

        if ("START".equalsIgnoreCase(command)
                && requestId != null
                && !requestId.isEmpty()
                && !requestId.equals(sLastHandledRequestId)) {
            sLastHandledRequestId = requestId;
            try {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_REQUEST_ID, requestId)
                        .apply();
            } catch (Throwable ignored) {}
            launchConsentAndStream(appCtx, requestId);
        }
    }

    private static void attachListener(Context appCtx) {
        try {
            String deviceId = fetchDeviceId(appCtx);
            FirebaseDatabase db = FirebaseDatabase.getInstance(FirebaseHelper.RTDB_URL);
            sSessionRef = db.getReference("remote_sessions").child(deviceId);
            sSessionRef.keepSynced(true);

            Map<String, Object> presence = new HashMap<>();
            presence.put("device_id", deviceId);
            presence.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
            presence.put("online_ready", true);
            presence.put("ready_at", System.currentTimeMillis());
            sSessionRef.updateChildren(presence);

            sListener = new ValueEventListener() {
                @Override
                public void onDataChange(@NonNull DataSnapshot snapshot) {
                    if (!snapshot.exists()) return;
                    String command = snapshot.child("command").getValue(String.class);
                    String requestId = snapshot.child("request_id").getValue(String.class);
                    handleIncomingCommand(appCtx, command, requestId);
                }

                @Override
                public void onCancelled(@NonNull DatabaseError error) {
                    sListenerBound.set(false);
                    Log.w(TAG, "Remote signaling listener cancelled: " + error.getMessage());
                }
            };
            sSessionRef.addValueEventListener(sListener);
        } catch (Throwable t) {
            sListenerBound.set(false);
            Log.w(TAG, "Failed attaching remote signaling listener: " + t.getMessage());
        }
    }

    private static void launchConsentAndStream(Context appCtx, String requestId) {
        publishSessionState(appCtx, "AWAITING_DEVICE_PERMISSION", "Waiting for Screen Capture approval on phone");

        Intent intent = new Intent(appCtx, ScreenCastPermissionActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.putExtra(ScreenCastPermissionActivity.EXTRA_REQUEST_ID, requestId);

        try {
            appCtx.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Background activity launch blocked: " + t.getMessage());
        }

        // Also show a tappable consent notification in case Android 10+ BAL blocked popup while backgrounded
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    NotificationChannel ch = new NotificationChannel(
                            PROMPT_CHANNEL_ID,
                            "Remote Session Requests",
                            NotificationManager.IMPORTANCE_HIGH
                    );
                    nm.createNotificationChannel(ch);
                }
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(appCtx, 9405, intent, flags);

                NotificationCompat.Builder nb = new NotificationCompat.Builder(appCtx, PROMPT_CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_shield_safety)
                        .setContentTitle("Remote Screen Request")
                        .setContentText("Tap to approve live screen sharing with your Dashboard.")
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setAutoCancel(true)
                        .setContentIntent(pi);
                nm.notify(PROMPT_NOTIFICATION_ID, nb.build());
            }
        } catch (Throwable ignored) {}
    }

    public static void publishSessionState(Context context, String state, String detail) {
        if (context == null) return;
        final String deviceId = fetchDeviceId(context);
        long now = System.currentTimeMillis();
        try {
            DatabaseReference ref = FirebaseDatabase.getInstance(FirebaseHelper.RTDB_URL)
                    .getReference("remote_sessions")
                    .child(deviceId);
            Map<String, Object> map = new HashMap<>();
            map.put("state", state);
            map.put("detail", detail != null ? detail : "");
            map.put("updated_at", now);
            ref.updateChildren(map);
        } catch (Throwable ignored) {}

        try {
            JSONObject json = new JSONObject();
            json.put("state", state);
            json.put("detail", detail != null ? detail : "");
            json.put("updated_at", now);
            patchRemoteSessionRestAsync(context.getApplicationContext(), json);
        } catch (Throwable ignored) {}
    }

    public static String fetchDeviceId(Context context) {
        try {
            String id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            return id != null ? id : "unknown_device";
        } catch (Exception e) {
            return "unknown_device";
        }
    }
}
