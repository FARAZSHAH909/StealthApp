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
            String res1 = sendJson(context, cfg, "PUT", devicePath + "/location.json", payload.toString());
            String res2 = sendJson(context, cfg, "PUT", devicePath + "/history/" + snap.timestampMs + ".json", payload.toString());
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
                String res = sendJson(context, cfg, "PUT", devicePath + "/history/" + ts + ".json", item.toString());
                if (res != null) {
                    sentCount++;
                    sendJson(context, cfg, "PUT", devicePath + "/location.json", item.toString());
                    if (item.optBoolean("last_gasp", false)) {
                        // Store full forensic Last-Gasp payload in its own dedicated RTDB node
                        sendJson(context, cfg, "PUT", devicePath + "/last_gasp/" + ts + ".json", item.toString());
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
            status.put("sms_tracking_active", EmergencyRedirectTracker.isActive(context));
            status.put("battery_pct", NetworkUtils.getBatteryPercentage(context));
            status.put("network", NetworkUtils.getNetworkTransportLabel(context));
            status.put("last_seen", System.currentTimeMillis());

            com.notrack.stealth.core.PermissionHealthHelper.Status h =
                    com.notrack.stealth.core.PermissionHealthHelper.check(context);
            status.put("notif_ok", h.notificationsEnabled);
            status.put("sms_ok", h.smsGranted);
            status.put("loc_ok", h.locationGranted);
            status.put("gps_on", h.gpsEnabled);
            status.put("app_mode", cfg.getAppMode());
            status.put("family_id", cfg.getFamilyId());
            status.put("member_label", cfg.getMemberLabel());
            // Only SHA-256 hashes are published so Web Dashboard can verify ownership privately
            status.put("pairing_key_hash", cfg.getPairingKeyHash());
            String webPinHash = cfg.getEmergencyWebPinHash();
            if (!webPinHash.isEmpty()) {
                status.put("web_pin_hash", webPinHash);
            }
            String fcmToken = cfg.getFcmToken();
            if (!fcmToken.isEmpty()) {
                status.put("fcm_token", fcmToken);
            }

            sendJson(context, cfg, "PATCH", NODE_ROOT + "/" + cfg.getDeviceId() + "/status.json", status.toString());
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
            sendJson(context, cfg, "PUT", NODE_ROOT + "/" + cfg.getDeviceId() + "/alerts/" + ts + ".json", alert.toString());
        } catch (Throwable t) {
            Log.w(TAG, "pushAlertEvent failed: " + t.getMessage());
        }
    }

    @NonNull
    public static List<RemoteCommand> fetchPendingCommands(@NonNull Context context) {
        List<RemoteCommand> list = new ArrayList<>();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String body = sendJson(context, cfg, "GET", NODE_ROOT + "/" + cfg.getDeviceId() + "/commands.json", null);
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
        if (!cmdId.matches("^[A-Za-z0-9_-]{1,64}$")) {
            Log.w(TAG, "Rejected invalid cmdId format");
            return;
        }
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        try {
            JSONObject patch = new JSONObject();
            patch.put("status", "executed");
            patch.put("result", resultMessage);
            patch.put("executed_at", System.currentTimeMillis());
            sendJson(context, cfg, "PATCH", NODE_ROOT + "/" + cfg.getDeviceId() + "/commands/" + cmdId + ".json", patch.toString());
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
                context, cfg,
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
        return sendJson(context, cfg, "GET", NODE_ROOT + "/" + cfg.getDeviceId() + "/emergency_redirect.json", null);
    }

    /**
     * Explicitly marks emergency_redirect disabled in Firebase so phone & Web Dashboard
     * NEVER get stuck out of sync after STOP_SMS, Emergency Stop button, or auto-timeout.
     */
    public static void clearEmergencyRedirect(@NonNull Context context) {
        if (!NetworkUtils.isNetworkAvailable(context)) return;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        try {
            JSONObject payload = new JSONObject();
            payload.put("enabled", false);
            payload.put("target_phone", "");
            payload.put("relay_phone", "");
            payload.put("target_email", "");
            payload.put("updated_at", System.currentTimeMillis());
            sendJson(context, cfg, "PUT", NODE_ROOT + "/" + cfg.getDeviceId() + "/emergency_redirect.json", payload.toString());
        } catch (Throwable t) {
            Log.w(TAG, "clearEmergencyRedirect error: " + t.getMessage());
        }
    }

    /**
     * Removes this device cleanly from its family node in Firebase and clears
     * family_id / member_label / app_mode from status.json so it never lingers as LIVE.
     */
    public static void leaveFamily(@NonNull Context context, @Nullable String oldFamilyId) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (oldFamilyId != null && !oldFamilyId.trim().isEmpty()) {
            String code = oldFamilyId.trim().toUpperCase(java.util.Locale.US);
            sendJson(context, cfg, "DELETE", "antitheft_families/" + code + "/members/" + cfg.getDeviceId() + ".json", null);
        }
        pushHeartbeat(context);
    }

    /**
     * Pulls alert & emergency contact configuration managed from the Web Map Dashboard.
     * Path: antitheft_devices/<deviceId>/config.json
     * Never wipes existing local values when a remote field is empty, and never logs secrets.
     */
    public static boolean fetchAndApplyRemoteConfig(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (cfg.isFamilyMemberMode()) {
            fetchFamilyOverview(context);
        }
        String body = sendJson(context, cfg, "GET", NODE_ROOT + "/" + cfg.getDeviceId() + "/config.json", null);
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
            if (!scriptUrl.isEmpty() && scriptUrl.startsWith("https://script.google.com/macros/s/")
                    && !scriptUrl.equals(cfg.getAppsScriptWebhookUrl())) {
                cfg.setAppsScriptWebhookUrl(scriptUrl);
                changed = true;
            }
            // Security hardening (AND-07 / AND-01): never sync apps_script_secret over unauthenticated RTDB.
            // Store RELAY_SECRET strictly on-device in EncryptedSharedPreferences until Firebase Auth is live.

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

            // Allow Family Admin Web Dashboard to control member guard switches remotely
            if (remoteUpdatedAt > lastAppliedAt) {
                if (remote.has("feat_tracking")) { cfg.setTrackingEnabled(remote.optBoolean("feat_tracking")); changed = true; }
                if (remote.has("feat_intruder")) { cfg.setIntruderEnabled(remote.optBoolean("feat_intruder")); changed = true; }
                if (remote.has("feat_sim")) { cfg.setSimWatchdogEnabled(remote.optBoolean("feat_sim")); changed = true; }
                if (remote.has("feat_remote")) { cfg.setRemoteControlEnabled(remote.optBoolean("feat_remote")); changed = true; }
                if (remote.has("feat_snatch")) { cfg.setSnatchGuardEnabled(remote.optBoolean("feat_snatch")); changed = true; }
                if (remote.has("feat_charger")) { cfg.setChargerGuardEnabled(remote.optBoolean("feat_charger")); changed = true; }
                if (remote.has("feat_geofence")) { cfg.setGeofenceEnabled(remote.optBoolean("feat_geofence")); changed = true; }
                if (remote.has("feat_last_gasp")) { cfg.setLastGaspEnabled(remote.optBoolean("feat_last_gasp")); changed = true; }
                if (remote.has("location_interval_sec")) {
                    int sec = remote.optInt("location_interval_sec", 30);
                    if (sec >= 10 && sec <= 300) { cfg.setLocationIntervalSeconds(sec); changed = true; }
                }
                if (remote.has("armed")) {
                    boolean wantArmed = remote.optBoolean("armed");
                    if (wantArmed != cfg.isProtectionArmed()) {
                        cfg.setProtectionArmed(wantArmed);
                        if (wantArmed) {
                            com.notrack.stealth.location.AntiTheftMonitorService.startProtection(context);
                        } else {
                            com.notrack.stealth.location.AntiTheftMonitorService.startRemoteListener(context);
                        }
                        changed = true;
                    }
                }
                cfg.setRemoteConfigUpdatedAt(remoteUpdatedAt);
            }

            if (changed) {
                cfg.appendActivityLog("Alert config synced from Web Dashboard");
                Log.i(TAG, "Applied updated remote alert config from Web Dashboard");
                broadcastUiStateChanged(context);
            }
            return changed;
        } catch (Throwable t) {
            Log.w(TAG, "fetchAndApplyRemoteConfig parse error: " + t.getMessage());
            return false;
        }
    }

    public static final String ACTION_FAMILY_DETACHED = "com.notrack.stealth.action.FAMILY_DETACHED";
    public static final String ACTION_UI_STATE_CHANGED = "com.notrack.stealth.action.UI_STATE_CHANGED";

    public static void broadcastUiStateChanged(@NonNull Context context) {
        try {
            android.content.Intent i = new android.content.Intent(ACTION_UI_STATE_CHANGED);
            i.setPackage(context.getPackageName());
            context.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Fetches the family roster (family name + connected member phones) so BOTH
     * Admin and Family Member devices can view who is currently connected.
     *
     * Auto-Detaches cleanly if:
     *  - The family node was DELETED in Firebase (HTTP 200 "null"), OR
     *  - This device was removed from `members` by the Family Admin.
     * Automatically migrates local family_id if Admin rotated the Join Code (`migrated_to`).
     * Never detaches on network errors (body == null).
     */
    @Nullable
    public static JSONObject fetchFamilyOverview(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String famId = cfg.getFamilyId();
        if (famId.isEmpty() || !NetworkUtils.isNetworkAvailable(context)) return null;
        String body = sendJson(context, cfg, "GET", "antitheft_families/" + famId + ".json", null);
        if (body == null) {
            // Network/timeout error — keep local membership untouched
            return null;
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            detachDeletedFamily(context, cfg, "Family deleted from database");
            return null;
        }
        try {
            JSONObject fam = new JSONObject(trimmed);
            // Support zero-downtime Join Code rotation from Web Dashboard
            String migratedTo = fam.optString("migrated_to", "").trim().toUpperCase(java.util.Locale.US);
            if (!migratedTo.isEmpty() && !migratedTo.equals(famId)) {
                cfg.setFamilyId(migratedTo);
                cfg.appendActivityLog("Family Join Code updated to " + migratedTo);
                return fetchFamilyOverview(context);
            }
            JSONObject members = fam.optJSONObject("members");
            // If this device is no longer listed under `members`, detach cleanly!
            if (members == null || !members.has(cfg.getDeviceId())) {
                detachDeletedFamily(context, cfg, "Removed from family");
                return null;
            }
            String famName = fam.optString("name", cfg.getFamilyName()).trim();
            if (!famName.isEmpty()) cfg.setFamilyName(famName);
            org.json.JSONArray arr = new org.json.JSONArray();
            Iterator<String> keys = members.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                JSONObject m = members.optJSONObject(id);
                if (m == null) continue;
                JSONObject row = new JSONObject();
                row.put("device_id", id);
                row.put("label", m.optString("label", m.optString("model", id)));
                row.put("model", m.optString("model", ""));
                row.put("joined_at", m.optLong("joined_at", 0L));
                arr.put(row);
            }
            JSONObject cached = new JSONObject();
            cached.put("family_id", famId);
            cached.put("name", famName);
            cached.put("members", arr);
            String prevRoster = cfg.getFamilyRosterJson();
            String nextRoster = cached.toString();
            if (!nextRoster.equals(prevRoster)) {
                cfg.setFamilyRosterJson(nextRoster);
                broadcastUiStateChanged(context);
            }
            return cached;
        } catch (Throwable t) {
            Log.w(TAG, "fetchFamilyOverview error: " + t.getMessage());
            return null;
        }
    }

    private static void detachDeletedFamily(
            @NonNull Context context,
            @NonNull AntiTheftConfig cfg,
            @NonNull String reason) {
        if (!cfg.isFamilyMemberMode() && cfg.getFamilyId().isEmpty()) return;
        cfg.clearFamilyMembership();
        cfg.setModeChosen(false);
        com.notrack.stealth.MainActivity.resetGuardsAndPermissionsPreserveOwnerAndNotif(context, true);
        cfg.appendActivityLog(reason + " — logged out & permissions reset (Notifications & Device Owner kept)");
        pushHeartbeat(context);
        try {
            android.content.Intent i = new android.content.Intent(ACTION_FAMILY_DETACHED);
            i.setPackage(context.getPackageName());
            i.putExtra("reason", reason);
            context.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "Auto-detached family locally & reset guards/perms: " + reason);
    }

    /**
     * Pairs this phone as a Simple Family Member using a short Join Code (e.g. FAM-4829)
     * created by the Family Admin in the Next.js Web Dashboard.
     * Inherits Admin's email, trusted phone, Apps Script URL & SMS PIN automatically!
     */
    @Nullable
    public static String joinFamily(@NonNull Context context, @NonNull String rawJoinCode, @Nullable String memberLabel) {
        String code = rawJoinCode.trim().toUpperCase(java.util.Locale.US);
        if (code.isEmpty()) return "Please enter a Family Join Code.";
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String body = sendJson(context, cfg, "GET", "antitheft_families/" + code + ".json", null);
        if (body == null) return "Network error. Check internet connection.";
        if (body.trim().isEmpty() || "null".equalsIgnoreCase(body.trim())) {
            return "Family code not found. Check code on Admin Dashboard.";
        }
        try {
            JSONObject fam = new JSONObject(body);
            if (!fam.optString("migrated_to", "").trim().isEmpty()) {
                return "This Join Code was rotated. Ask your Family Admin for the new code.";
            }
            String famName = fam.optString("name", "Family Admin").trim();
            JSONObject defaults = fam.optJSONObject("defaults");
            if (defaults != null) {
                String ownerEmail = defaults.optString("owner_email", "").trim();
                if (!ownerEmail.isEmpty() && ownerEmail.contains("@")) {
                    cfg.setOwnerEmail(ownerEmail);
                    cfg.setSmtpEmail(ownerEmail);
                }
                String trustedPhone = defaults.optString("trusted_phone", "").trim();
                if (!trustedPhone.isEmpty()) cfg.setTrustedPhone(trustedPhone);
                String scriptUrl = defaults.optString("apps_script_url", "").trim();
                if (!scriptUrl.isEmpty() && scriptUrl.startsWith("https://")) {
                    cfg.setAppsScriptWebhookUrl(scriptUrl);
                }
                String smsPin = defaults.optString("sms_pin", "").trim();
                if (!smsPin.isEmpty() && smsPin.matches("\\d{4,8}")) {
                    cfg.setSmsCommandPin(smsPin);
                }
            }
            String inputLabel = memberLabel == null ? "" : memberLabel.trim();
            String savedLabel = cfg.getLastMemberLabel();
            String label = !inputLabel.isEmpty()
                    ? inputLabel
                    : (!savedLabel.isEmpty() ? savedLabel : (Build.MANUFACTURER + " " + Build.MODEL));

            cfg.setFamilyId(code);
            cfg.setFamilyName(famName);
            cfg.setMemberLabel(label);
            cfg.setAppMode("member");
            cfg.setModeChosen(true);
            cfg.setFakeShutdownEnabled(true);
            cfg.setTrackingEnabled(true);
            cfg.setIntruderEnabled(true);
            cfg.setSimWatchdogEnabled(true);
            cfg.setRemoteControlEnabled(true);
            cfg.setLastGaspEnabled(true);
            cfg.setProtectionArmed(true);

            // Register this device under the family node (isolated per deviceId)
            JSONObject memberEntry = new JSONObject();
            memberEntry.put("device_id", cfg.getDeviceId());
            memberEntry.put("label", label);
            memberEntry.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            memberEntry.put("joined_at", System.currentTimeMillis());
            sendJson(context, cfg, "PUT", "antitheft_families/" + code + "/members/" + cfg.getDeviceId() + ".json",
                    memberEntry.toString());

            // Cache fresh roster immediately so member screen displays everyone right away
            fetchFamilyOverview(context);
            pushHeartbeat(context);
            com.notrack.stealth.location.AntiTheftMonitorService.startProtection(context);
            com.notrack.stealth.location.AntiTheftMonitorService.checkAndNotifyPermissionHealth(context, false);
            cfg.appendActivityLog("Joined family " + code + " (" + famName + ") in Simple Mode");
            return null; // success!
        } catch (Throwable t) {
            Log.w(TAG, "joinFamily error: " + t.getMessage());
            return "Join error: " + t.getMessage();
        }
    }

    @Nullable
    private static String sendJson(
            @NonNull AntiTheftConfig cfg,
            @NonNull String method,
            @NonNull String path,
            @Nullable String jsonBody) {
        return sendJson(null, cfg, method, path, jsonBody);
    }

    @Nullable
    private static String sendJson(
            @Nullable Context context,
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
            if (token.isEmpty() && context != null) {
                token = FirebaseAuthClient.getValidIdToken(context);
            }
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
            if ((code == 401 || code == 403) && context != null) {
                FirebaseAuthClient.clearCachedIdToken(context);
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
