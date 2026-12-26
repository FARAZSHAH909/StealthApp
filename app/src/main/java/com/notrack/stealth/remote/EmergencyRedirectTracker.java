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

import java.util.concurrent.atomic.AtomicBoolean;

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
    private static final String KEY_RELAY_PHONE = "relay_phone";
    private static final String KEY_EMAIL = "target_email";
    private static final String KEY_INTERVAL_SEC = "interval_sec";
    private static final String KEY_LAST_SENT_MS = "last_sent_ms";
    private static final String KEY_SESSION_STARTED_MS = "session_started_ms";
    private static final String KEY_SESSION_SENT_COUNT = "session_sent_count";
    private static final String KEY_STOP_AT_MS = "last_stop_at_ms";
    private static final String KEY_REMOTE_UPDATED_AT = "remote_updated_at";

    // Hard safety ceilings prevent runaway loops or SIM balance drain
    public static final int MAX_SMS_PER_SESSION = 30;
    public static final long MAX_SESSION_DURATION_MS = 30 * 60_000L; // 30 minutes max
    private static final long MIN_HARD_COOLDOWN_MS = 28_000L; // never send twice within 28s

    private static final AtomicBoolean sTickInProgress = new AtomicBoolean(false);
    private static final AtomicBoolean sSendInProgress = new AtomicBoolean(false);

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
    public static String getRelayPhone(@NonNull Context context) {
        String s = prefs(context).getString(KEY_RELAY_PHONE, "");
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
        start(context, targetPhone, "", targetEmail, intervalSec);
    }

    public static void start(
            @NonNull Context context,
            @Nullable String targetPhone,
            @Nullable String relayPhone,
            @Nullable String targetEmail,
            int intervalSec) {
        String phone = targetPhone == null ? "" : targetPhone.trim();
        String relay = relayPhone == null ? "" : relayPhone.trim();
        String email = targetEmail == null ? "" : targetEmail.trim();
        int clamped = Math.max(30, Math.min(600, intervalSec));
        boolean shouldRun = !phone.isEmpty() || !relay.isEmpty() || !email.isEmpty();
        long now = System.currentTimeMillis();
        prefs(context).edit()
                .putBoolean(KEY_ALLOW_FEATURE, true)
                .putBoolean(KEY_ACTIVE, shouldRun)
                .putString(KEY_PHONE, phone)
                .putString(KEY_RELAY_PHONE, relay)
                .putString(KEY_EMAIL, email)
                .putInt(KEY_INTERVAL_SEC, clamped)
                .putLong(KEY_LAST_SENT_MS, 0L) // send first fix immediately
                .putLong(KEY_SESSION_STARTED_MS, shouldRun ? now : 0L)
                .putInt(KEY_SESSION_SENT_COUNT, 0)
                .apply();
        FirebaseTelemetryClient.broadcastUiStateChanged(context);
        com.notrack.stealth.core.SafeExecutor.runIo("sms-start-hb", () ->
                FirebaseTelemetryClient.pushHeartbeat(context));
        Log.i(TAG, "Emergency redirect started (interval=" + clamped + "s, maxSms=" + MAX_SMS_PER_SESSION
                + ", hasPhone=" + !phone.isEmpty() + ", hasRelay=" + !relay.isEmpty() + ", hasEmail=" + !email.isEmpty() + ")");
    }

    public static void stop(@NonNull Context context) {
        stopInternal(context, true);
    }

    /** Hard kill switch used by the persistent Emergency Stop button in App & Web. */
    public static void emergencyStopAll(@NonNull Context context) {
        stopInternal(context, true);
    }

    private static void stopInternal(@NonNull Context context, boolean syncToFirebase) {
        long stopAt = System.currentTimeMillis();
        prefs(context).edit()
                .putBoolean(KEY_ACTIVE, false)
                .putString(KEY_PHONE, "")
                .putString(KEY_RELAY_PHONE, "")
                .putString(KEY_EMAIL, "")
                .putLong(KEY_LAST_SENT_MS, 0L)
                .putLong(KEY_SESSION_STARTED_MS, 0L)
                .putInt(KEY_SESSION_SENT_COUNT, 0)
                .putLong(KEY_STOP_AT_MS, stopAt)
                .putLong(KEY_REMOTE_UPDATED_AT, Math.max(prefs(context).getLong(KEY_REMOTE_UPDATED_AT, 0L), stopAt))
                .apply();
        FirebaseTelemetryClient.broadcastUiStateChanged(context);
        if (syncToFirebase) {
            final Context appCtx = context.getApplicationContext();
            com.notrack.stealth.core.SafeExecutor.runIo("sms-stop-sync", () -> {
                FirebaseTelemetryClient.clearEmergencyRedirect(appCtx);
                FirebaseTelemetryClient.pushHeartbeat(appCtx);
            });
        }
        Log.i(TAG, "Emergency redirect stopped (syncToFirebase=" + syncToFirebase + ")");
    }

    public static int getSessionSentCount(@NonNull Context context) {
        return prefs(context).getInt(KEY_SESSION_SENT_COUNT, 0);
    }

    /**
     * Called periodically on an IO thread (independent of Accessibility, Device Admin,
     * and the local UI toggle whenever started from the Web Dashboard or offline SMS).
     */
    public static void syncAndTick(@NonNull Context context) {
        if (!sTickInProgress.compareAndSet(false, true)) {
            return;
        }
        try {
            if (NetworkUtils.isNetworkAvailable(context)) {
                syncFromFirebase(context);
            }

            if (!isActive(context)) return;

            long now = System.currentTimeMillis();
            long startedAt = prefs(context).getLong(KEY_SESSION_STARTED_MS, 0L);
            int sentCount = prefs(context).getInt(KEY_SESSION_SENT_COUNT, 0);
            if (sentCount >= MAX_SMS_PER_SESSION
                    || (startedAt > 0L && now - startedAt >= MAX_SESSION_DURATION_MS)) {
                Log.w(TAG, "Safety ceiling reached (sent=" + sentCount + "); auto-stopping SMS tracking");
                stopInternal(context, true);
                return;
            }

            long lastSent = prefs(context).getLong(KEY_LAST_SENT_MS, 0L);
            long intervalMs = Math.max(MIN_HARD_COOLDOWN_MS, getIntervalSeconds(context) * 1000L);
            if (lastSent > 0L && now - lastSent < intervalMs) {
                return;
            }

            sendLiveUpdateNow(context);
        } finally {
            sTickInProgress.set(false);
        }
    }

    private static void syncFromFirebase(@NonNull Context context) {
        String body = FirebaseTelemetryClient.fetchEmergencyRedirectJson(context);
        if (body == null) return; // network error: keep current state
        String trimmed = body.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            // Node deleted or cleared in Firebase -> ALWAYS stop immediately!
            if (isActive(context)) {
                stopInternal(context, false);
            }
            return;
        }
        try {
            JSONObject obj = new JSONObject(trimmed);
            long remoteUpdatedAt = obj.optLong("updated_at", 0L);
            long localUpdatedAt = prefs(context).getLong(KEY_REMOTE_UPDATED_AT, 0L);
            long localStopAt = prefs(context).getLong(KEY_STOP_AT_MS, 0L);
            boolean enabled = obj.optBoolean("enabled", false);
            String phone = obj.optString("target_phone", "").trim();
            String relayPhone = obj.optString("relay_phone", "").trim();
            String email = obj.optString("target_email", "").trim();
            int intervalSec = obj.optInt("interval_sec", 60);

            if (!enabled) {
                // Always honor remote Stop regardless of clock skew / updated_at
                prefs(context).edit()
                        .putLong(KEY_REMOTE_UPDATED_AT, Math.max(localUpdatedAt, remoteUpdatedAt))
                        .apply();
                if (isActive(context)) {
                    stopInternal(context, false);
                }
                return;
            }

            // Reject stale Start events older than the latest local/remote Stop
            if (remoteUpdatedAt > localUpdatedAt && remoteUpdatedAt > localStopAt
                    && (!phone.isEmpty() || !relayPhone.isEmpty() || !email.isEmpty())) {
                prefs(context).edit()
                        .putLong(KEY_REMOTE_UPDATED_AT, remoteUpdatedAt)
                        .apply();
                start(context, phone, relayPhone, email, intervalSec);
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncFromFirebase parse error: " + t.getMessage());
        }
    }

    private static final String LIVE_MAP_BASE_URL = "https://farazshah909.github.io/-AntiThefBase/?pair=";

    /** Pure ASCII, GSM-7 single-part SMS formatter (fits comfortably inside 160 chars = 1 SMS credit). */
    @NonNull
    public static String formatSmsMessage(
            double lat,
            double lng,
            int batteryPct,
            @NonNull String timeStr,
            @Nullable String carrierOrNet) {
        return formatSmsMessage(lat, lng, batteryPct, timeStr, carrierOrNet, null);
    }

    @NonNull
    public static String formatSmsMessage(
            double lat,
            double lng,
            int batteryPct,
            @NonNull String timeStr,
            @Nullable String carrierOrNet,
            @Nullable String pairingKey) {
        String mapsUrl = String.format(java.util.Locale.US, "https://maps.google.com/?q=%.6f,%.6f", lat, lng);
        String net = carrierOrNet == null ? "" : carrierOrNet.trim().replaceAll("[^\\x20-\\x7E]", "");
        String msg = "LOC: " + mapsUrl
                + " | " + batteryPct + "%"
                + " | " + timeStr
                + (!net.isEmpty() ? " | " + net : "");
        if (pairingKey != null && !pairingKey.trim().isEmpty()) {
            String liveLine = "\nLive: " + LIVE_MAP_BASE_URL + pairingKey.trim();
            if (msg.length() + liveLine.length() <= 160) {
                msg += liveLine;
            }
        }
        return msg.length() > 160 ? msg.substring(0, 160) : msg;
    }

    public static void sendLiveUpdateNow(@NonNull Context context) {
        if (!isActive(context)) return;
        long preNow = System.currentTimeMillis();
        long preLast = prefs(context).getLong(KEY_LAST_SENT_MS, 0L);
        if (preLast > 0L && preNow - preLast < MIN_HARD_COOLDOWN_MS) return;
        if (!sSendInProgress.compareAndSet(false, true)) return;
        try {
        String phone = getTargetPhone(context);
        String relayPhone = getRelayPhone(context);
        String email = getTargetEmail(context);
        if (phone.isEmpty() && relayPhone.isEmpty() && email.isEmpty()) return;

        LocationTracker tracker = new LocationTracker(context);
        LocationSnapshot snap = tracker.getCurrentOrLastKnownBlocking(4000L);
        if (snap == null) snap = tracker.getCachedSnapshot();

        // Double-check after blocking GPS fetch in case Stop arrived mid-flight
        if (!isActive(context)) return;

        double lat;
        double lng;
        int bat;
        long ts;
        String netLabel = "";

        if (snap != null) {
            lat = snap.latitude;
            lng = snap.longitude;
            bat = snap.batteryPercent;
            ts = snap.timestampMs > 0 ? snap.timestampMs : System.currentTimeMillis();
            netLabel = snap.networkType;
        } else {
            com.notrack.stealth.config.AntiTheftConfig cfg =
                    com.notrack.stealth.config.AntiTheftConfig.getInstance(context);
            if (!cfg.hasLastLocation()) {
                Log.w(TAG, "No GPS fix or cached location available yet");
                return;
            }
            lat = cfg.getLastLat();
            lng = cfg.getLastLng();
            bat = com.notrack.stealth.core.NetworkUtils.getBatteryPercentage(context);
            ts = cfg.getLastLocationTime() > 0 ? cfg.getLastLocationTime() : System.currentTimeMillis();
        }

        String timeStr = new java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.US)
                .format(new java.util.Date(ts));
        try {
            android.telephony.TelephonyManager tm =
                    (android.telephony.TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null && tm.getNetworkOperatorName() != null && !tm.getNetworkOperatorName().trim().isEmpty()) {
                netLabel = tm.getNetworkOperatorName().trim();
            }
        } catch (Throwable ignored) {
        }

        com.notrack.stealth.config.AntiTheftConfig appCfg =
                com.notrack.stealth.config.AntiTheftConfig.getInstance(context);
        String pairingKey = appCfg.getPairingKey();
        String smsText = formatSmsMessage(lat, lng, bat, timeStr, netLabel, pairingKey);

        boolean sentAny = false;
        if (!phone.isEmpty() && isActive(context)) {
            sentAny = RemoteCommandExecutor.sendSmsSafe(context, phone, smsText) || sentAny;
        }
        if (!relayPhone.isEmpty() && isActive(context)) {
            // Brief spacing prevents carrier rate-limiting when dispatching both SMS packets back-to-back
            if (!phone.isEmpty()) {
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ignored) {
                }
            }
            if (isActive(context)) {
                String relayPacket = SmsRelayProtocol.formatPacket(
                        appCfg.getDeviceId(), lat, lng, bat, ts, netLabel, pairingKey);
                sentAny = RemoteCommandExecutor.sendSmsSafe(context, relayPhone, relayPacket) || sentAny;
            }
        }
        if (!email.isEmpty() && isActive(context) && NetworkUtils.isNetworkAvailable(context) && snap != null) {
            EmailAlertSender.sendTextToRecipient(
                    context,
                    email,
                    "[Emergency Live Location] Bat " + bat + "%",
                    snap.toReadableSummary()
            );
            sentAny = true;
        }

        if (sentAny) {
            int nextCount = prefs(context).getInt(KEY_SESSION_SENT_COUNT, 0) + 1;
            prefs(context).edit()
                    .putLong(KEY_LAST_SENT_MS, System.currentTimeMillis())
                    .putInt(KEY_SESSION_SENT_COUNT, nextCount)
                    .apply();
            String dest = (!phone.isEmpty() ? phone : "")
                    + (!phone.isEmpty() && !relayPhone.isEmpty() ? " + " : "")
                    + (!relayPhone.isEmpty() ? "Relay:" + relayPhone : "");
            appCfg.appendActivityLog("Emergency SMS " + nextCount + "/" + MAX_SMS_PER_SESSION + " sent -> " + dest);
            FirebaseTelemetryClient.broadcastUiStateChanged(context);
            if (nextCount >= MAX_SMS_PER_SESSION) {
                Log.w(TAG, "Reached MAX_SMS_PER_SESSION (" + MAX_SMS_PER_SESSION + "); auto-stopping");
                stopInternal(context, true);
            }
        }
        } finally {
            sSendInProgress.set(false);
        }
    }
}
