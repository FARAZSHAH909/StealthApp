package com.notrack.stealth.remote;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;
import com.notrack.stealth.location.LocationSnapshot;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * TLS-only HTTPS REST client for Firebase Realtime Database (`stealthapp-50da2-default-rtdb.firebaseio.com`).
 * Zero paid SDK/backend costs: syncs live device location, alerts, heartbeat, and polls remote commands.
 */
public final class FirebaseTelemetryClient {

    private static final String TAG = "FirebaseTelemetry";
    private static final String NODE_ROOT = "antitheft_devices";

    public static final class RemoteCommand {
        @NonNull public final String id;
        @NonNull public final String action;
        @NonNull public final String status;

        public RemoteCommand(@NonNull String id, @NonNull String action, @NonNull String status) {
            this.id = id;
            this.action = action;
            this.status = status;
        }
    }

    private FirebaseTelemetryClient() {
    }

    public static boolean pushLocation(@NonNull Context context, @NonNull LocationSnapshot snap, @NonNull String trigger) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!NetworkUtils.isNetworkAvailable(context)) {
            com.notrack.stealth.location.OfflineLocationQueue.enqueue(context, snap, trigger);
            return false;
        }
        try {
            JSONObject payload = snap.toJson();
            payload.put("trigger", trigger);
            payload.put("device_id", cfg.getDeviceId());
            payload.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            payload.put("armed", cfg.isProtectionArmed());
            payload.put("fake_shutdown", cfg.isFakeShutdownActive());

            String devicePath = NODE_ROOT + "/" + cfg.getDeviceId();
            String res1 = sendJson(cfg, "PUT", devicePath + "/location.json", payload.toString());
            String res2 = sendJson(cfg, "PUT", devicePath + "/history/" + snap.timestampMs + ".json", payload.toString());
            boolean ok = (res1 != null || res2 != null);
            if (!ok) {
                com.notrack.stealth.location.OfflineLocationQueue.enqueue(context, snap, trigger);
            }
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "pushLocation failed: " + t.getMessage());
            com.notrack.stealth.location.OfflineLocationQueue.enqueue(context, snap, trigger);
            return false;
        }
    }

    public static void flushOfflineLocations(@NonNull Context context) {
        if (!NetworkUtils.isNetworkAvailable(context)) return;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        List<JSONObject> queued = com.notrack.stealth.location.OfflineLocationQueue.peekAll(context);
        if (queued.isEmpty()) return;

        int sentCount = 0;
        String devicePath = NODE_ROOT + "/" + cfg.getDeviceId();
        for (JSONObject item : queued) {
            try {
                item.put("device_id", cfg.getDeviceId());
                item.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                item.put("synced_from_offline", true);
                long ts = item.optLong("timestamp", System.currentTimeMillis());
                String res = sendJson(cfg, "PUT", devicePath + "/history/" + ts + ".json", item.toString());
                if (res != null) {
                    sentCount++;
                    sendJson(cfg, "PUT", devicePath + "/location.json", item.toString());
                    if (item.optBoolean("last_gasp", false)) {
                        // Store full forensic Last-Gasp payload in its own dedicated RTDB node
                        sendJson(cfg, "PUT", devicePath + "/last_gasp/" + ts + ".json", item.toString());
                        // Also dispatch full report to owner's configured email (Apps Script relay)
                        String trig = item.optString("trigger", "last_gasp");
                        com.notrack.stealth.intruder.EmailAlertSender.sendTextAlertOrQueue(
                                context,
                                "[Last-Gasp Alert] " + trig.toUpperCase(java.util.Locale.US)
                                        + " • Bat " + item.optInt("battery_pct", -1) + "%",
                                com.notrack.stealth.location.LastGaspHelper.formatReadableReport(item)
                        );
                    }
                } else {
                    break;
                }
            } catch (Throwable t) {
                break;
            }
        }
        if (sentCount > 0) {
            com.notrack.stealth.location.OfflineLocationQueue.removeFirstN(context, sentCount);
            cfg.appendActivityLog("Synced " + sentCount + " offline location(s)");
            Log.i(TAG, "Flushed " + sentCount + " offline location snapshot(s)");
        }
    }

    public static void pushHeartbeat(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        try {
            JSONObject status = new JSONObject();
            status.put("device_id", cfg.getDeviceId());
            status.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            status.put("armed", cfg.isProtectionArmed());
            status.put("fake_shutdown", cfg.isFakeShutdownActive());
            status.put("siren_active", SirenManager.isRunning());
            status.put("battery_pct", NetworkUtils.getBatteryPercentage(context));
            status.put("network", NetworkUtils.getNetworkTransportLabel(context));
            status.put("last_seen", System.currentTimeMillis());

            com.notrack.stealth.core.PermissionHealthHelper.Status h =
                    com.notrack.stealth.core.PermissionHealthHelper.check(context);
            status.put("notif_ok", h.notificationsEnabled);
            status.put("sms_ok", h.smsGranted);
            status.put("loc_ok", h.locationGranted);
            status.put("gps_on", h.gpsEnabled);
            // Only SHA-256 hashes are published so Web Dashboard can verify ownership privately
            status.put("pairing_key_hash", cfg.getPairingKeyHash());
            String webPinHash = cfg.getEmergencyWebPinHash();
            if (!webPinHash.isEmpty()) {
                status.put("web_pin_hash", webPinHash);
            }

            sendJson(cfg, "PATCH", NODE_ROOT + "/" + cfg.getDeviceId() + "/status.json", status.toString());
        } catch (Throwable t) {
            Log.w(TAG, "pushHeartbeat failed: " + t.getMessage());
        }
    }

    public static void pushAlertEvent(
            @NonNull Context context,
            @NonNull String type,
            @NonNull String details,
            @Nullable LocationSnapshot snap) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        try {
            long ts = System.currentTimeMillis();
            JSONObject alert = new JSONObject();
            alert.put("type", type);
            alert.put("details", details);
            alert.put("timestamp", ts);
            alert.put("battery_pct", NetworkUtils.getBatteryPercentage(context));
            if (snap != null) {
                alert.put("lat", snap.latitude);
                alert.put("lng", snap.longitude);
                alert.put("maps_url", snap.getGoogleMapsUrl());
            }
            sendJson(cfg, "PUT", NODE_ROOT + "/" + cfg.getDeviceId() + "/alerts/" + ts + ".json", alert.toString());
        } catch (Throwable t) {
            Log.w(TAG, "pushAlertEvent failed: " + t.getMessage());
        }
    }

    @NonNull
    public static List<RemoteCommand> fetchPendingCommands(@NonNull Context context) {
        List<RemoteCommand> list = new ArrayList<>();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String body = sendJson(cfg, "GET", NODE_ROOT + "/" + cfg.getDeviceId() + "/commands.json", null);
        if (body == null || body.isEmpty() || "null".equalsIgnoreCase(body.trim())) {
            return list;
        }

        try {
            JSONObject root = new JSONObject(body);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                Object val = root.opt(id);
                if (val instanceof JSONObject) {
                    JSONObject cmd = (JSONObject) val;
                    String action = cmd.optString("action", "");
                    String status = cmd.optString("status", "pending");
                    if (!action.isEmpty() && "pending".equalsIgnoreCase(status)) {
                        list.add(new RemoteCommand(id, action, status));
                    }
                } else if (val instanceof String) {
                    // Support simple shorthand: { "cmd1": "SIREN" }
                    list.add(new RemoteCommand(id, (String) val, "pending"));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "fetchPendingCommands parse error: " + t.getMessage());
        }
        return list;
    }

    public static void markCommandExecuted(@NonNull Context context, @NonNull String cmdId, @NonNull String resultMessage) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "executed");
            patch.put("result", resultMessage);
            patch.put("executed_at", System.currentTimeMillis());
            sendJson(cfg, "PATCH", NODE_ROOT + "/" + cfg.getDeviceId() + "/commands/" + cmdId + ".json", patch.toString());
        } catch (Throwable t) {
            Log.w(TAG, "markCommandExecuted error: " + t.getMessage());
        }
    }

    /**
     * Uploads a relayed offline GPS fix into the target stolen device's dedicated
     * relay_locations node without touching its status, pairing hash, or own history.
     * Path: antitheft_devices/<targetDeviceId>/relay_locations/<timestampMs>.json
     */
    public static boolean pushRelayLocation(
            @NonNull Context context,
            @NonNull String targetDeviceId,
            long timestampMs,
            @NonNull String jsonPayload) {
        if (!NetworkUtils.isNetworkAvailable(context)) return false;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String res = sendJson(
                cfg,
                "PUT",
                NODE_ROOT + "/" + targetDeviceId + "/relay_locations/" + timestampMs + ".json",
                jsonPayload
        );
        return res != null;
    }

    /**
     * Fetches the standalone Emergency SMS/Email Redirect configuration from:
     * antitheft_devices/<deviceId>/emergency_redirect.json
     */
    @Nullable
    public static String fetchEmergencyRedirectJson(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        return sendJson(cfg, "GET", NODE_ROOT + "/" + cfg.getDeviceId() + "/emergency_redirect.json", null);
    }

    /**
     * Pulls alert & emergency contact configuration managed from the Web Map Dashboard.
     * Path: antitheft_devices/<deviceId>/config.json
     * Never wipes existing local values when a remote field is empty, and never logs secrets.
     */
    public static boolean fetchAndApplyRemoteConfig(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String body = sendJson(cfg, "GET", NODE_ROOT + "/" + cfg.getDeviceId() + "/config.json", null);
        if (body == null || body.isEmpty() || "null".equalsIgnoreCase(body.trim())) {
            return false;
        }
        try {
            JSONObject remote = new JSONObject(body);
            boolean changed = false;
            long remoteUpdatedAt = remote.optLong("updated_at", 0L);
            long lastAppliedAt = cfg.getRemoteConfigUpdatedAt();

            String ownerEmail = remote.optString("owner_email", "").trim();
            if (!ownerEmail.isEmpty() && ownerEmail.contains("@") && !ownerEmail.equals(cfg.getOwnerEmail())) {
                cfg.setOwnerEmail(ownerEmail);
                cfg.setSmtpEmail(ownerEmail);
                changed = true;
            }

            String scriptUrl = remote.optString("apps_script_url", "").trim();
            if (!scriptUrl.isEmpty() && scriptUrl.startsWith("https://")
                    && !scriptUrl.equals(cfg.getAppsScriptWebhookUrl())) {
                cfg.setAppsScriptWebhookUrl(scriptUrl);
                changed = true;
            }

            String trustedPhone = remote.optString("trusted_phone", "").trim();
            if (!trustedPhone.isEmpty() && !trustedPhone.equals(cfg.getTrustedPhone())) {
                cfg.setTrustedPhone(trustedPhone);
                changed = true;
            }

            String smsPin = remote.optString("sms_pin", "").trim();
            if (!smsPin.isEmpty() && smsPin.matches("\\d{4,8}") && remoteUpdatedAt > lastAppliedAt) {
                cfg.setSmsCommandPin(smsPin);
                changed = true;
            }

            if (remoteUpdatedAt > lastAppliedAt) {
                cfg.setRemoteConfigUpdatedAt(remoteUpdatedAt);
            }

            if (changed) {
                cfg.appendActivityLog("Alert config synced from Web Dashboard");
                Log.i(TAG, "Applied updated remote alert config from Web Dashboard");
            }
            return changed;
        } catch (Throwable t) {
            Log.w(TAG, "fetchAndApplyRemoteConfig parse error: " + t.getMessage());
            return false;
        }
    }

    @Nullable
    private static String sendJson(
            @NonNull AntiTheftConfig cfg,
            @NonNull String method,
            @NonNull String path,
            @Nullable String jsonBody) {
        HttpURLConnection conn = null;
        try {
            String baseUrl = cfg.getRtdbBaseUrl();
            if (!baseUrl.startsWith("https://")) {
                Log.e(TAG, "Blocked non-HTTPS RTDB URL: " + baseUrl);
                return null;
            }
            String token = cfg.getRtdbAuthToken();
            String fullUrl = baseUrl + "/" + path + (token.isEmpty() ? "" : "?auth=" + token);

            conn = (HttpURLConnection) new URL(fullUrl).openConnection();
            if ("PATCH".equalsIgnoreCase(method)) {
                conn.setRequestMethod("POST");
                conn.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            } else {
                conn.setRequestMethod(method);
            }
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", "application/json");

            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            }

            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            if (is == null) return null;

            BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();

            if (code >= 200 && code < 300) {
                return sb.toString();
            }
            Log.w(TAG, "Firebase HTTP " + code + " on " + path + ": " + sb);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "Firebase request error (" + method + " " + path + "): " + t.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
