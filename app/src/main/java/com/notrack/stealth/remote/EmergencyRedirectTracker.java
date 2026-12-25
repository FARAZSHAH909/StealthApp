package com.notrack.stealth.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.notrack.stealth.core.NetworkUtils;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.location.LocationTracker;

import org.json.JSONObject;

/**
 * Standalone Dynamic Emergency SMS & Email Location Redirect Tracker.
 * Completely independent of Accessibility and Device Admin — requires only
 * Location + SMS permissions (and Internet when redirecting via Web or Email).
 *
 * Triggered either:
 *  - From Web Map Dashboard (`antitheft_devices/<id>/emergency_redirect.json`)
 *  - Offline via SMS: `AT#<PIN>#TRACK_SMS` (or `AT#<PIN>#TRACK_SMS +92300...`),
 *    stopped with `AT#<PIN>#STOP_SMS`.
 */
public final class EmergencyRedirectTracker {

    private static final String TAG = "EmergencyRedirect";
    private static final String PREFS_NAME = "at_emergency_redirect_v1";
    private static final String KEY_ALLOW_FEATURE = "allow_feature";
    private static final String KEY_ACTIVE = "redirect_active";
    private static final String KEY_PHONE = "target_phone";
    private static final String KEY_EMAIL = "target_email";
    private static final String KEY_INTERVAL_SEC = "interval_sec";
    private static final String KEY_LAST_SENT_MS = "last_sent_ms";
    private static final String KEY_REMOTE_UPDATED_AT = "remote_updated_at";

    private EmergencyRedirectTracker() {
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isFeatureAllowed(@NonNull Context context) {
        return prefs(context).getBoolean(KEY_ALLOW_FEATURE, true);
    }

    public static void setFeatureAllowed(@NonNull Context context, boolean allowed) {
        prefs(context).edit().putBoolean(KEY_ALLOW_FEATURE, allowed).apply();
        if (!allowed) {
            stop(context);
        }
    }

    public static boolean isActive(@NonNull Context context) {
        return prefs(context).getBoolean(KEY_ACTIVE, false);
    }

    @NonNull
    public static String getTargetPhone(@NonNull Context context) {
        String s = prefs(context).getString(KEY_PHONE, "");
        return s == null ? "" : s.trim();
    }

    @NonNull
    public static String getTargetEmail(@NonNull Context context) {
        String s = prefs(context).getString(KEY_EMAIL, "");
        return s == null ? "" : s.trim();
    }

    public static int getIntervalSeconds(@NonNull Context context) {
        int val = prefs(context).getInt(KEY_INTERVAL_SEC, 60);
        return Math.max(30, Math.min(600, val));
    }

    public static void start(
            @NonNull Context context,
            @Nullable String targetPhone,
            @Nullable String targetEmail,
            int intervalSec) {
        String phone = targetPhone == null ? "" : targetPhone.trim();
        String email = targetEmail == null ? "" : targetEmail.trim();
        int clamped = Math.max(30, Math.min(600, intervalSec));
        prefs(context).edit()
                .putBoolean(KEY_ALLOW_FEATURE, true)
                .putBoolean(KEY_ACTIVE, !phone.isEmpty() || !email.isEmpty())
                .putString(KEY_PHONE, phone)
                .putString(KEY_EMAIL, email)
                .putInt(KEY_INTERVAL_SEC, clamped)
                .putLong(KEY_LAST_SENT_MS, 0L) // send first fix immediately
                .apply();
        Log.i(TAG, "Emergency redirect started (interval=" + clamped + "s, hasPhone=" + !phone.isEmpty() + ", hasEmail=" + !email.isEmpty() + ")");
    }

    public static void stop(@NonNull Context context) {
        prefs(context).edit()
                .putBoolean(KEY_ACTIVE, false)
                .putLong(KEY_LAST_SENT_MS, 0L)
                .apply();
        Log.i(TAG, "Emergency redirect stopped");
    }

    /** Called periodically on an IO thread (independent of Accessibility / Device Admin). */
    public static void syncAndTick(@NonNull Context context) {
        if (!isFeatureAllowed(context)) return;

        if (NetworkUtils.isNetworkAvailable(context)) {
            syncFromFirebase(context);
        }

        if (!isActive(context)) return;

        long now = System.currentTimeMillis();
        long lastSent = prefs(context).getLong(KEY_LAST_SENT_MS, 0L);
        long intervalMs = getIntervalSeconds(context) * 1000L;
        if (lastSent > 0L && now - lastSent < intervalMs) {
            return;
        }

        sendLiveUpdateNow(context);
    }

    private static void syncFromFirebase(@NonNull Context context) {
        String body = FirebaseTelemetryClient.fetchEmergencyRedirectJson(context);
        if (body == null || body.isEmpty() || "null".equalsIgnoreCase(body.trim())) return;
        try {
            JSONObject obj = new JSONObject(body);
            long remoteUpdatedAt = obj.optLong("updated_at", 0L);
            long localUpdatedAt = prefs(context).getLong(KEY_REMOTE_UPDATED_AT, 0L);
            if (remoteUpdatedAt <= localUpdatedAt) return;

            boolean enabled = obj.optBoolean("enabled", false);
            String phone = obj.optString("target_phone", "").trim();
            String email = obj.optString("target_email", "").trim();
            int intervalSec = obj.optInt("interval_sec", 60);

            prefs(context).edit()
                    .putLong(KEY_REMOTE_UPDATED_AT, remoteUpdatedAt)
                    .apply();

            if (enabled && (!phone.isEmpty() || !email.isEmpty())) {
                start(context, phone, email, intervalSec);
            } else {
                stop(context);
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncFromFirebase parse error: " + t.getMessage());
        }
    }

    public static void sendLiveUpdateNow(@NonNull Context context) {
        String phone = getTargetPhone(context);
        String email = getTargetEmail(context);
        if (phone.isEmpty() && email.isEmpty()) return;

        LocationTracker tracker = new LocationTracker(context);
        LocationSnapshot snap = tracker.getCurrentOrLastKnownBlocking(4000L);
        if (snap == null) snap = tracker.getCachedSnapshot();
        if (snap == null) return;

        String timeStr = new java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.US)
                .format(new java.util.Date(snap.timestampMs > 0 ? snap.timestampMs : System.currentTimeMillis()));
        String simCarrier = "";
        try {
            android.telephony.TelephonyManager tm =
                    (android.telephony.TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null && tm.getNetworkOperatorName() != null) {
                simCarrier = tm.getNetworkOperatorName().trim();
            }
        } catch (Throwable ignored) {
        }
        String netLabel = !simCarrier.isEmpty() ? simCarrier : snap.networkType;
        String smsText = "LOC: " + snap.getGoogleMapsUrl()
                + " | Bat " + snap.batteryPercent + "%"
                + " | " + timeStr
                + (netLabel != null && !netLabel.isEmpty() ? " | " + netLabel : "");

        if (!phone.isEmpty()) {
            RemoteCommandExecutor.sendSmsSafe(context, phone, smsText);
        }
        if (!email.isEmpty() && NetworkUtils.isNetworkAvailable(context)) {
            EmailAlertSender.sendTextToRecipient(
                    context,
                    email,
                    "[Emergency Live Location] Bat " + snap.batteryPercent + "%",
                    snap.toReadableSummary()
            );
        }

        prefs(context).edit().putLong(KEY_LAST_SENT_MS, System.currentTimeMillis()).apply();
    }
}
