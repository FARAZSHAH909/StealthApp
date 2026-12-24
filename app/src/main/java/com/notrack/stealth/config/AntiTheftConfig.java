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
    private static final String KEY_TRUSTED_PHONE = "trusted_phone";
    private static final String KEY_RTDB_BASE_URL = "rtdb_base_url";
    private static final String KEY_RTDB_AUTH_TOKEN = "rtdb_auth_token";

    private static final String KEY_LAST_LAT = "last_lat";
    private static final String KEY_LAST_LNG = "last_lng";
    private static final String KEY_LAST_ACC = "last_acc";
    private static final String KEY_LAST_PROVIDER = "last_provider";
    private static final String KEY_LAST_LOC_TIME = "last_loc_time";
    private static final String KEY_LAST_BATTERY = "last_battery";

    private static final String KEY_SIM_BASELINE_JSON = "sim_baseline_json";
    private static final String KEY_LAST_SIREN_ACTIVE = "siren_active";

    public static final String DEFAULT_RTDB_BASE_URL = "https://stealthapp-50da2-default-rtdb.firebaseio.com";

    private static volatile AntiTheftConfig sInstance;
    private final SharedPreferences prefs;

    private AntiTheftConfig(@NonNull Context context) {
        this.prefs = createPreferences(context.getApplicationContext());
        ensureDeviceId();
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
            return EncryptedSharedPreferences.create(
                    appCtx,
                    PREFS_ENCRYPTED,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            );
        } catch (Throwable t) {
            Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to private prefs: " + t.getMessage());
            return appCtx.getSharedPreferences(PREFS_FALLBACK, Context.MODE_PRIVATE);
        }
    }

    private void ensureDeviceId() {
        String existing = prefs.getString(KEY_DEVICE_ID, "");
        if (existing == null || existing.trim().isEmpty()) {
            prefs.edit().putString(KEY_DEVICE_ID, "AT-" + UUID.randomUUID().toString().substring(0, 12)).apply();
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

    public boolean isEmailConfigured() {
        return !getOwnerEmail().isEmpty() && !getSmtpEmail().isEmpty() && !getSmtpAppPassword().isEmpty();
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

    public void setSimBaselineJson(@Nullable String json) {
        prefs.edit().putString(KEY_SIM_BASELINE_JSON, json == null ? "" : json).apply();
    }

    @NonNull
    public String getSimBaselineJson() {
        return safeGet(KEY_SIM_BASELINE_JSON);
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
