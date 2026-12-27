package com.notrack.stealth.config;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;

import java.util.UUID;

/**
 * Thread-safe, hardware-backed (EncryptedSharedPreferences) configuration store
 * with graceful fallback to private SharedPreferences on older/restricted devices.
 */
public final class AntiTheftConfig {

    private static final String TAG = "AntiTheftConfig";
    private static final String PREFS_ENCRYPTED = "antitheft_secure_prefs_v1";
    private static final String PREFS_FALLBACK = "antitheft_prefs_fallback_v1";

    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_PAIRING_KEY = "device_pairing_key";
    private static final String KEY_WEB_PIN = "device_web_pin";
    private static final String KEY_ARMED = "protection_armed";
    private static final String KEY_FAKE_SHUTDOWN_ENABLED = "fake_shutdown_enabled";
    private static final String KEY_FAKE_SHUTDOWN_ACTIVE = "fake_shutdown_active";
    private static final String KEY_REMOTE_WIPE_ENABLED = "remote_wipe_enabled";
    private static final String KEY_LOW_BATTERY_SENT_AT = "low_battery_sent_at";

    private static final String KEY_PIN_HASH = "pin_hash";
    private static final String KEY_PIN_SALT = "pin_salt";
    private static final String KEY_SMS_PIN_HASH = "sms_pin_hash";
    private static final String KEY_SMS_PIN_SALT = "sms_pin_salt";

    private static final String KEY_OWNER_EMAIL = "owner_email";
    private static final String KEY_SMTP_EMAIL = "smtp_email";
    private static final String KEY_SMTP_APP_PASSWORD = "smtp_app_password";
    private static final String KEY_APPS_SCRIPT_URL = "apps_script_webhook_url";
    private static final String KEY_APPS_SCRIPT_SECRET = "apps_script_relay_secret";
    private static final String KEY_TRUSTED_PHONE = "trusted_phone";
    private static final String KEY_RTDB_BASE_URL = "rtdb_base_url";
    private static final String KEY_RTDB_AUTH_TOKEN = "rtdb_auth_token";

    private static final String KEY_FEAT_TRACKING = "feat_tracking";
    private static final String KEY_FEAT_INTRUDER = "feat_intruder";
    private static final String KEY_FEAT_SIM = "feat_sim";
    private static final String KEY_FEAT_REMOTE = "feat_remote";
    private static final String KEY_FEAT_SNATCH = "feat_snatch";
    private static final String KEY_FEAT_CHARGER = "feat_charger";
    private static final String KEY_FEAT_GEOFENCE = "feat_geofence";
    private static final String KEY_FEAT_LAST_GASP = "feat_last_gasp";
    private static final String KEY_SAFE_LAT = "safe_zone_lat";
    private static final String KEY_SAFE_LNG = "safe_zone_lng";
    private static final String KEY_SAFE_RADIUS = "safe_zone_radius_m";
    private static final String KEY_LOC_INTERVAL_SEC = "location_interval_sec";
    private static final String KEY_WIPE_OTP_HASH = "wipe_otp_hash";
    private static final String KEY_WIPE_OTP_SALT = "wipe_otp_salt";
    private static final String KEY_WIPE_OTP_EXPIRES = "wipe_otp_expires";
    private static final String KEY_ACTIVITY_LOG = "activity_log_json";
    private static final String KEY_REMOTE_CONFIG_UPDATED_AT = "remote_config_updated_at";

    private static final String KEY_LAST_LAT = "last_lat";
    private static final String KEY_LAST_LNG = "last_lng";
    private static final String KEY_LAST_ACC = "last_acc";
    private static final String KEY_LAST_PROVIDER = "last_provider";
    private static final String KEY_LAST_LOC_TIME = "last_loc_time";
    private static final String KEY_LAST_BATTERY = "last_battery";

    private static final String KEY_SIM_BASELINE_JSON = "sim_baseline_json";
    private static final String KEY_LAST_SIREN_ACTIVE = "siren_active";

    // Family Admin / Simple Member Mode
    private static final String KEY_MODE_CHOSEN = "mode_chosen_v2";
    private static final String KEY_APP_MODE = "app_mode"; // "personal" | "member"
    private static final String KEY_FAMILY_ID = "family_id";
    private static final String KEY_FAMILY_NAME = "family_name";
    private static final String KEY_MEMBER_LABEL = "member_label";
    private static final String KEY_LAST_MEMBER_LABEL = "last_member_label";
    private static final String KEY_APP_LOCK_TIMEOUT_MIN = "app_lock_timeout_min";
    private static final String KEY_FCM_TOKEN = "fcm_token";
    private static final String KEY_FAMILY_ROSTER_JSON = "family_roster_json";

    public static final String DEFAULT_RTDB_BASE_URL = "https://stealthapp-50da2-default-rtdb.firebaseio.com";

    private static volatile AntiTheftConfig sInstance;
    private final SharedPreferences prefs;
    private volatile boolean encryptedStorageActive = false;

    private AntiTheftConfig(@NonNull Context context) {
        this.prefs = createPreferences(context.getApplicationContext());
        ensureDeviceId();
        ensurePairingKey();
    }

    public boolean isUsingEncryptedStorage() {
        return encryptedStorageActive;
    }

    public static AntiTheftConfig getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (AntiTheftConfig.class) {
                if (sInstance == null) {
                    sInstance = new AntiTheftConfig(context);
                }
            }
        }
        return sInstance;
    }

    private SharedPreferences createPreferences(Context appCtx) {
        try {
            MasterKey masterKey = new MasterKey.Builder(appCtx)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build();
            SharedPreferences enc = EncryptedSharedPreferences.create(
                    appCtx,
                    PREFS_ENCRYPTED,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            );
            encryptedStorageActive = true;
            return enc;
        } catch (Throwable t) {
            encryptedStorageActive = false;
            Log.e(TAG, "SECURITY WARNING: EncryptedSharedPreferences unavailable — using fallback private prefs: " + t.getMessage());
            return appCtx.getSharedPreferences(PREFS_FALLBACK, Context.MODE_PRIVATE);
        }
    }

    private void ensureDeviceId() {
        String existing = prefs.getString(KEY_DEVICE_ID, "");
        if (existing == null || existing.trim().isEmpty()) {
            prefs.edit().putString(KEY_DEVICE_ID, "AT-" + UUID.randomUUID().toString().substring(0, 12)).apply();
        }
    }

    private void ensurePairingKey() {
        String existing = prefs.getString(KEY_PAIRING_KEY, "");
        if (existing == null || existing.trim().isEmpty()) {
            regeneratePairingKey();
        }
    }

    /** Generates a clean 8-char pairing key like K7P9-M2X4 (no ambiguous 0/O/1/I). */
    @NonNull
    public String regeneratePairingKey() {
        final String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        java.security.SecureRandom rng = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder(9);
        for (int i = 0; i < 8; i++) {
            if (i == 4) sb.append('-');
            sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
        }
        String key = sb.toString();
        prefs.edit().putString(KEY_PAIRING_KEY, key).apply();
        return key;
    }

    @NonNull
    public String getPairingKey() {
        String key = prefs.getString(KEY_PAIRING_KEY, "");
        if (key == null || key.trim().isEmpty()) {
            return regeneratePairingKey();
        }
        return key.trim().toUpperCase(java.util.Locale.US);
    }

    /** Normalized SHA-256 hex hash of the pairing key (safe to publish in RTDB status node). */
    @NonNull
    public String getPairingKeyHash() {
        return hashPairingKey(getPairingKey());
    }

    public void setEmergencyWebPin(@NonNull String pin) {
        prefs.edit().putString(KEY_WEB_PIN, safeTrim(pin)).apply();
    }

    public boolean hasEmergencyWebPin() {
        return !safeGet(KEY_WEB_PIN).isEmpty();
    }

    /** Normalized SHA-256 hex hash of the user's memorable Emergency Web PIN. */
    @NonNull
    public String getEmergencyWebPinHash() {
        String pin = safeGet(KEY_WEB_PIN);
        return pin.isEmpty() ? "" : hashPairingKey(pin);
    }

    @NonNull
    public static String hashPairingKey(@NonNull String rawKey) {
        try {
            String normalized = rawKey.trim().toUpperCase(java.util.Locale.US).replace("-", "").replace(" ", "");
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(java.util.Locale.US, "%02x", b & 0xFF));
            }
            return hex.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    @NonNull
    public String getDeviceId() {
        String id = prefs.getString(KEY_DEVICE_ID, "");
        if (id == null || id.isEmpty()) {
            ensureDeviceId();
            id = prefs.getString(KEY_DEVICE_ID, "AT-UNKNOWN");
        }
        return id;
    }

    public boolean isProtectionArmed() {
        return prefs.getBoolean(KEY_ARMED, false);
    }

    public void setProtectionArmed(boolean armed) {
        prefs.edit().putBoolean(KEY_ARMED, armed).apply();
    }

    public boolean isFakeShutdownEnabled() {
        return prefs.getBoolean(KEY_FAKE_SHUTDOWN_ENABLED, true);
    }

    public void setFakeShutdownEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FAKE_SHUTDOWN_ENABLED, enabled).apply();
    }

    public boolean isFakeShutdownActive() {
        return prefs.getBoolean(KEY_FAKE_SHUTDOWN_ACTIVE, false);
    }

    public void setFakeShutdownActive(boolean active) {
        prefs.edit().putBoolean(KEY_FAKE_SHUTDOWN_ACTIVE, active).apply();
    }

    public boolean isRemoteWipeEnabled() {
        return prefs.getBoolean(KEY_REMOTE_WIPE_ENABLED, false);
    }

    public void setRemoteWipeEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_REMOTE_WIPE_ENABLED, enabled).apply();
    }

    public boolean isSirenActive() {
        return prefs.getBoolean(KEY_LAST_SIREN_ACTIVE, false);
    }

    public void setSirenActive(boolean active) {
        prefs.edit().putBoolean(KEY_LAST_SIREN_ACTIVE, active).apply();
    }

    public void setUnlockPin(@NonNull String pin) {
        String salt = PasswordCrypto.generateSalt();
        String hash = PasswordCrypto.hashSecret(pin, salt);
        prefs.edit()
                .putString(KEY_PIN_SALT, salt)
                .putString(KEY_PIN_HASH, hash)
                .apply();
    }

    public boolean hasUnlockPin() {
        return !prefs.getString(KEY_PIN_HASH, "").isEmpty();
    }

    public boolean verifyUnlockPin(@Nullable String candidate) {
        String hash = prefs.getString(KEY_PIN_HASH, "");
        String salt = prefs.getString(KEY_PIN_SALT, "");
        return PasswordCrypto.verifySecret(candidate, hash, salt);
    }

    public void setSmsCommandPin(@NonNull String pin) {
        String salt = PasswordCrypto.generateSalt();
        String hash = PasswordCrypto.hashSecret(pin, salt);
        prefs.edit()
                .putString(KEY_SMS_PIN_SALT, salt)
                .putString(KEY_SMS_PIN_HASH, hash)
                .apply();
    }

    public boolean hasSmsCommandPin() {
        return !prefs.getString(KEY_SMS_PIN_HASH, "").isEmpty();
    }

    public boolean verifySmsCommandPin(@Nullable String candidate) {
        String hash = prefs.getString(KEY_SMS_PIN_HASH, "");
        String salt = prefs.getString(KEY_SMS_PIN_SALT, "");
        return PasswordCrypto.verifySecret(candidate, hash, salt);
    }

    public void setOwnerEmail(@Nullable String email) {
        prefs.edit().putString(KEY_OWNER_EMAIL, safeTrim(email)).apply();
    }

    @NonNull
    public String getOwnerEmail() {
        return safeGet(KEY_OWNER_EMAIL);
    }

    public void setSmtpEmail(@Nullable String email) {
        prefs.edit().putString(KEY_SMTP_EMAIL, safeTrim(email)).apply();
    }

    @NonNull
    public String getSmtpEmail() {
        String sender = safeGet(KEY_SMTP_EMAIL);
        return sender.isEmpty() ? getOwnerEmail() : sender;
    }

    public void setSmtpAppPassword(@Nullable String appPassword) {
        // Strip spaces users commonly copy from Google's 16-char App Password UI
        String cleaned = appPassword == null ? "" : appPassword.replace(" ", "").trim();
        prefs.edit().putString(KEY_SMTP_APP_PASSWORD, cleaned).apply();
    }

    @NonNull
    public String getSmtpAppPassword() {
        return safeGet(KEY_SMTP_APP_PASSWORD);
    }

    public void setAppsScriptWebhookUrl(@Nullable String url) {
        prefs.edit().putString(KEY_APPS_SCRIPT_URL, safeTrim(url)).apply();
    }

    @NonNull
    public String getAppsScriptWebhookUrl() {
        return safeGet(KEY_APPS_SCRIPT_URL);
    }

    public void setAppsScriptSecret(@Nullable String secret) {
        prefs.edit().putString(KEY_APPS_SCRIPT_SECRET, safeTrim(secret)).apply();
    }

    @NonNull
    public String getAppsScriptSecret() {
        return safeGet(KEY_APPS_SCRIPT_SECRET);
    }

    public boolean isAppsScriptConfigured() {
        String url = getAppsScriptWebhookUrl();
        return !getOwnerEmail().isEmpty() && url.startsWith("https://script.google.com/macros/s/");
    }

    public boolean isEmailConfigured() {
        return isAppsScriptConfigured()
                || (!getOwnerEmail().isEmpty() && !getSmtpEmail().isEmpty() && !getSmtpAppPassword().isEmpty());
    }

    public boolean isTrackingEnabled() {
        return prefs.getBoolean(KEY_FEAT_TRACKING, true);
    }

    public void setTrackingEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_TRACKING, enabled).apply();
    }

    public boolean isIntruderEnabled() {
        return prefs.getBoolean(KEY_FEAT_INTRUDER, true);
    }

    public void setIntruderEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_INTRUDER, enabled).apply();
    }

    public boolean isSimWatchdogEnabled() {
        return prefs.getBoolean(KEY_FEAT_SIM, true);
    }

    public void setSimWatchdogEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_SIM, enabled).apply();
    }

    public boolean isRemoteControlEnabled() {
        return prefs.getBoolean(KEY_FEAT_REMOTE, true);
    }

    public void setRemoteControlEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_REMOTE, enabled).apply();
    }

    public boolean isSnatchGuardEnabled() {
        return prefs.getBoolean(KEY_FEAT_SNATCH, false);
    }

    public void setSnatchGuardEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_SNATCH, enabled).apply();
    }

    public boolean isChargerGuardEnabled() {
        return prefs.getBoolean(KEY_FEAT_CHARGER, false);
    }

    public void setChargerGuardEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_CHARGER, enabled).apply();
    }

    public boolean isGeofenceEnabled() {
        return prefs.getBoolean(KEY_FEAT_GEOFENCE, false);
    }

    public void setGeofenceEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_GEOFENCE, enabled).apply();
    }

    public boolean isLastGaspEnabled() {
        return prefs.getBoolean(KEY_FEAT_LAST_GASP, false);
    }

    public void setLastGaspEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_FEAT_LAST_GASP, enabled).apply();
    }

    public void setSafeZone(double lat, double lng, float radiusMeters) {
        prefs.edit()
                .putString(KEY_SAFE_LAT, Double.toString(lat))
                .putString(KEY_SAFE_LNG, Double.toString(lng))
                .putFloat(KEY_SAFE_RADIUS, Math.max(50f, radiusMeters))
                .apply();
    }

    public boolean hasSafeZone() {
        return !safeGet(KEY_SAFE_LAT).isEmpty() && !safeGet(KEY_SAFE_LNG).isEmpty();
    }

    public double getSafeZoneLat() {
        try {
            return Double.parseDouble(safeGet(KEY_SAFE_LAT));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    public double getSafeZoneLng() {
        try {
            return Double.parseDouble(safeGet(KEY_SAFE_LNG));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    public float getSafeZoneRadiusMeters() {
        return prefs.getFloat(KEY_SAFE_RADIUS, 250f);
    }

    public int getLocationIntervalSeconds() {
        int val = prefs.getInt(KEY_LOC_INTERVAL_SEC, 30);
        return Math.max(10, Math.min(300, val));
    }

    public void setLocationIntervalSeconds(int seconds) {
        int clamped = Math.max(10, Math.min(300, seconds));
        prefs.edit().putInt(KEY_LOC_INTERVAL_SEC, clamped).apply();
    }

    public void setPendingWipeOtp(@NonNull String otp, long expiresAtMs) {
        String salt = PasswordCrypto.generateSalt();
        String hash = PasswordCrypto.hashSecret(otp, salt);
        prefs.edit()
                .putString(KEY_WIPE_OTP_SALT, salt)
                .putString(KEY_WIPE_OTP_HASH, hash)
                .putLong(KEY_WIPE_OTP_EXPIRES, expiresAtMs)
                .apply();
    }

    public boolean verifyAndConsumeWipeOtp(@NonNull String candidate) {
        long expires = prefs.getLong(KEY_WIPE_OTP_EXPIRES, 0L);
        String hash = safeGet(KEY_WIPE_OTP_HASH);
        String salt = safeGet(KEY_WIPE_OTP_SALT);
        if (expires == 0L || System.currentTimeMillis() > expires || hash.isEmpty() || salt.isEmpty()) {
            clearPendingWipeOtp();
            return false;
        }
        boolean ok = PasswordCrypto.verifySecret(candidate.trim(), hash, salt);
        if (ok) {
            clearPendingWipeOtp();
        }
        return ok;
    }

    public void clearPendingWipeOtp() {
        prefs.edit()
                .remove(KEY_WIPE_OTP_HASH)
                .remove(KEY_WIPE_OTP_SALT)
                .remove(KEY_WIPE_OTP_EXPIRES)
                .apply();
    }

    public synchronized void appendActivityLog(@NonNull String event) {
        try {
            org.json.JSONArray arr;
            String raw = safeGet(KEY_ACTIVITY_LOG);
            arr = raw.isEmpty() ? new org.json.JSONArray() : new org.json.JSONArray(raw);
            String stamp = new java.text.SimpleDateFormat("MMM dd, hh:mm a", java.util.Locale.US)
                    .format(new java.util.Date());
            org.json.JSONArray next = new org.json.JSONArray();
            next.put(stamp + "  •  " + event);
            int limit = Math.min(arr.length(), 24);
            for (int i = 0; i < limit; i++) {
                next.put(arr.getString(i));
            }
            prefs.edit().putString(KEY_ACTIVITY_LOG, next.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    @NonNull
    public java.util.List<String> getActivityLog() {
        java.util.List<String> list = new java.util.ArrayList<>();
        try {
            String raw = safeGet(KEY_ACTIVITY_LOG);
            if (!raw.isEmpty()) {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    list.add(arr.getString(i));
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    public void setTrustedPhone(@Nullable String phone) {
        prefs.edit().putString(KEY_TRUSTED_PHONE, safeTrim(phone)).apply();
    }

    @NonNull
    public String getTrustedPhone() {
        return safeGet(KEY_TRUSTED_PHONE);
    }

    public void setRtdbBaseUrl(@Nullable String url) {
        String cleaned = safeTrim(url);
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        prefs.edit().putString(KEY_RTDB_BASE_URL, cleaned.isEmpty() ? DEFAULT_RTDB_BASE_URL : cleaned).apply();
    }

    @NonNull
    public String getRtdbBaseUrl() {
        String val = safeGet(KEY_RTDB_BASE_URL);
        return val.isEmpty() ? DEFAULT_RTDB_BASE_URL : val;
    }

    public void setRtdbAuthToken(@Nullable String token) {
        prefs.edit().putString(KEY_RTDB_AUTH_TOKEN, safeTrim(token)).apply();
    }

    @NonNull
    public String getRtdbAuthToken() {
        return safeGet(KEY_RTDB_AUTH_TOKEN);
    }

    public void saveLastLocation(double lat, double lng, float accuracy, @NonNull String provider, int batteryPct, long timestampMs) {
        prefs.edit()
                .putString(KEY_LAST_LAT, Double.toString(lat))
                .putString(KEY_LAST_LNG, Double.toString(lng))
                .putFloat(KEY_LAST_ACC, accuracy)
                .putString(KEY_LAST_PROVIDER, provider)
                .putInt(KEY_LAST_BATTERY, batteryPct)
                .putLong(KEY_LAST_LOC_TIME, timestampMs)
                .apply();
    }

    public boolean hasLastLocation() {
        return !safeGet(KEY_LAST_LAT).isEmpty() && !safeGet(KEY_LAST_LNG).isEmpty();
    }

    public double getLastLat() {
        try {
            return Double.parseDouble(safeGet(KEY_LAST_LAT));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    public double getLastLng() {
        try {
            return Double.parseDouble(safeGet(KEY_LAST_LNG));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    public float getLastAccuracy() {
        return prefs.getFloat(KEY_LAST_ACC, 0f);
    }

    @NonNull
    public String getLastProvider() {
        return safeGet(KEY_LAST_PROVIDER);
    }

    public int getLastBatteryPct() {
        return prefs.getInt(KEY_LAST_BATTERY, -1);
    }

    public long getLastLocationTime() {
        return prefs.getLong(KEY_LAST_LOC_TIME, 0L);
    }

    public long getLowBatterySentAt() {
        return prefs.getLong(KEY_LOW_BATTERY_SENT_AT, 0L);
    }

    public void setLowBatterySentAt(long timestampMs) {
        prefs.edit().putLong(KEY_LOW_BATTERY_SENT_AT, timestampMs).apply();
    }

    public long getRemoteConfigUpdatedAt() {
        return prefs.getLong(KEY_REMOTE_CONFIG_UPDATED_AT, 0L);
    }

    public void setRemoteConfigUpdatedAt(long timestampMs) {
        prefs.edit().putLong(KEY_REMOTE_CONFIG_UPDATED_AT, timestampMs).apply();
    }

    public void setSimBaselineJson(@Nullable String json) {
        prefs.edit().putString(KEY_SIM_BASELINE_JSON, json == null ? "" : json).apply();
    }

    @NonNull
    public String getSimBaselineJson() {
        return safeGet(KEY_SIM_BASELINE_JSON);
    }

    // --- Family Admin / Simple Member Mode ---
    public boolean hasChosenMode() {
        return prefs.getBoolean(KEY_MODE_CHOSEN, false) || isFamilyMemberMode();
    }

    public void setModeChosen(boolean chosen) {
        prefs.edit().putBoolean(KEY_MODE_CHOSEN, chosen).apply();
    }

    @NonNull
    public String getAppMode() {
        String mode = safeGet(KEY_APP_MODE);
        return "member".equals(mode) ? "member" : "personal";
    }

    public boolean isFamilyMemberMode() {
        return "member".equals(getAppMode()) && !getFamilyId().isEmpty();
    }

    public void setAppMode(@NonNull String mode) {
        prefs.edit().putString(KEY_APP_MODE, "member".equals(mode) ? "member" : "personal").apply();
    }

    @NonNull
    public String getFamilyId() {
        return safeGet(KEY_FAMILY_ID);
    }

    public void setFamilyId(@Nullable String familyId) {
        prefs.edit().putString(KEY_FAMILY_ID, familyId == null ? "" : familyId.trim().toUpperCase(java.util.Locale.US)).apply();
    }

    @NonNull
    public String getFamilyName() {
        String name = safeGet(KEY_FAMILY_NAME);
        return name.isEmpty() ? "Family Admin" : name;
    }

    public void setFamilyName(@Nullable String name) {
        prefs.edit().putString(KEY_FAMILY_NAME, safeTrim(name)).apply();
    }

    @NonNull
    public String getMemberLabel() {
        return safeGet(KEY_MEMBER_LABEL);
    }

    public void setMemberLabel(@Nullable String label) {
        String clean = safeTrim(label);
        prefs.edit().putString(KEY_MEMBER_LABEL, clean).apply();
        if (!clean.isEmpty()) {
            prefs.edit().putString(KEY_LAST_MEMBER_LABEL, clean).apply();
        }
    }

    /** Remembered across Disconnect -> Rejoin so entering only Join Code auto-fetches name. */
    @NonNull
    public String getLastMemberLabel() {
        String saved = safeGet(KEY_LAST_MEMBER_LABEL);
        return saved.isEmpty() ? safeGet(KEY_MEMBER_LABEL) : saved;
    }

    public void setFcmToken(@Nullable String token) {
        prefs.edit().putString(KEY_FCM_TOKEN, safeTrim(token)).apply();
    }

    @NonNull
    public String getFcmToken() {
        return safeGet(KEY_FCM_TOKEN);
    }

    public int getAppLockTimeoutMinutes() {
        int v = prefs.getInt(KEY_APP_LOCK_TIMEOUT_MIN, 5);
        return Math.max(0, Math.min(60, v));
    }

    public void setAppLockTimeoutMinutes(int minutes) {
        prefs.edit().putInt(KEY_APP_LOCK_TIMEOUT_MIN, Math.max(0, Math.min(60, minutes))).apply();
    }

    public void setFamilyRosterJson(@Nullable String json) {
        prefs.edit().putString(KEY_FAMILY_ROSTER_JSON, json == null ? "" : json).apply();
    }

    @NonNull
    public String getFamilyRosterJson() {
        return safeGet(KEY_FAMILY_ROSTER_JSON);
    }

    public int getSmsFailedAttempts() {
        return prefs.getInt("sms_failed_attempts", 0);
    }

    public void setSmsFailedAttempts(int count) {
        prefs.edit().putInt("sms_failed_attempts", Math.max(0, count)).apply();
    }

    public long getSmsLockoutUntilMs() {
        return prefs.getLong("sms_lockout_until_ms", 0L);
    }

    public void setSmsLockoutUntilMs(long untilMs) {
        prefs.edit().putLong("sms_lockout_until_ms", Math.max(0L, untilMs)).apply();
    }

    public void clearFamilyMembership() {
        prefs.edit()
                .putString(KEY_APP_MODE, "personal")
                .putString(KEY_FAMILY_ID, "")
                .putString(KEY_FAMILY_NAME, "")
                .putString(KEY_MEMBER_LABEL, "")
                .putString(KEY_FAMILY_ROSTER_JSON, "")
                .apply();
    }

    @NonNull
    private String safeGet(String key) {
        String val = prefs.getString(key, "");
        return val == null ? "" : val;
    }

    @NonNull
    private static String safeTrim(@Nullable String val) {
        return val == null ? "" : val.trim();
    }
}
