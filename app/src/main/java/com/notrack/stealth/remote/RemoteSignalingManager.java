package com.notrack.stealth.remote;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight On-Demand Signaling Listener on Firebase RTDB (`remote_sessions/{deviceId}`).
 * Uses ZERO CPU/video/encoder resources while idle. Wakes RemoteScreenService only when the
 * authorized Dashboard explicitly requests a remote session (`command == "START"`).
 */
public final class RemoteSignalingManager {

    private static final String TAG = "RemoteSignalingMgr";
    private static final AtomicBoolean sListening = new AtomicBoolean(false);
    private static volatile String sLastHandledRequestId = "";
    private static volatile DatabaseReference sSessionRef;
    private static volatile ValueEventListener sListener;

    private RemoteSignalingManager() {}

    public static void ensureListening(Context context) {
        if (context == null) return;
        if (!sListening.compareAndSet(false, true)) return;

        final Context appCtx = context.getApplicationContext();
        try {
            FirebaseAuth auth = FirebaseAuth.getInstance();
            if (auth.getCurrentUser() == null) {
                auth.signInAnonymously()
                        .addOnSuccessListener(res -> attachListener(appCtx))
                        .addOnFailureListener(err -> {
                            sListening.set(false);
                            Log.d(TAG, "Deferred remote listener auth: " + err.getMessage());
                        });
            } else {
                attachListener(appCtx);
            }
        } catch (Throwable t) {
            sListening.set(false);
            Log.d(TAG, "Remote signaling startup deferred: " + t.getMessage());
        }
    }

    private static void attachListener(Context appCtx) {
        try {
            String deviceId = fetchDeviceId(appCtx);
            sSessionRef = FirebaseDatabase.getInstance()
                    .getReference("remote_sessions")
                    .child(deviceId);

            // Publish passive readiness status cleanly (no active stream)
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
                    Long requestedAt = snapshot.child("requested_at").getValue(Long.class);

                    if ("STOP".equalsIgnoreCase(command)) {
                        RemoteScreenService.stopSession(appCtx, "STOPPED_BY_DASHBOARD");
                        return;
                    }

                    if ("START".equalsIgnoreCase(command)
                            && requestId != null
                            && !requestId.isEmpty()
                            && !requestId.equals(sLastHandledRequestId)) {
                        long ageMs = requestedAt != null ? (System.currentTimeMillis() - requestedAt) : 0L;
                        if (ageMs > 60_000L) {
                            return; // Ignore stale commands from previous sessions
                        }
                        sLastHandledRequestId = requestId;
                        launchConsentAndStream(appCtx, requestId);
                    }
                }

                @Override
                public void onCancelled(@NonNull DatabaseError error) {
                    Log.w(TAG, "Remote signaling listener cancelled: " + error.getMessage());
                }
            };
            sSessionRef.addValueEventListener(sListener);
        } catch (Throwable t) {
            sListening.set(false);
            Log.w(TAG, "Failed attaching remote signaling listener: " + t.getMessage());
        }
    }

    private static void launchConsentAndStream(Context appCtx, String requestId) {
        try {
            Map<String, Object> update = new HashMap<>();
            update.put("state", "AWAITING_DEVICE_PERMISSION");
            update.put("updated_at", System.currentTimeMillis());
            if (sSessionRef != null) {
                sSessionRef.updateChildren(update);
            }

            Intent intent = new Intent(appCtx, ScreenCastPermissionActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra(ScreenCastPermissionActivity.EXTRA_REQUEST_ID, requestId);
            appCtx.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to open MediaProjection consent prompt from background: " + t.getMessage());
            publishSessionState(appCtx, "ERROR_NEEDS_FOREGROUND", t.getMessage());
        }
    }

    public static void publishSessionState(Context context, String state, String detail) {
        if (context == null) return;
        try {
            String deviceId = fetchDeviceId(context);
            DatabaseReference ref = FirebaseDatabase.getInstance()
                    .getReference("remote_sessions")
                    .child(deviceId);
            Map<String, Object> map = new HashMap<>();
            map.put("state", state);
            map.put("detail", detail != null ? detail : "");
            map.put("updated_at", System.currentTimeMillis());
            ref.updateChildren(map);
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
