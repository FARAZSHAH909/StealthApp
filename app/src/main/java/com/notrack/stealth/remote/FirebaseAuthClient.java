package com.notrack.stealth.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.core.LocalCryptoBox;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Zero-dependency Firebase Anonymous Auth REST client (AND-01).
 * Automatically obtains and refreshes a short-lived Firebase Auth idToken using the
 * google-services generated R.string.google_api_key (zero hardcoded keys in Java).
 *
 * Zero-downtime behavior:
 *  - If Anonymous Auth is enabled in Firebase Console, every RTDB call includes ?auth=<idToken>.
 *  - If Anonymous Auth is NOT yet enabled (HTTP 400 OPERATION_NOT_ALLOWED), backs off cleanly
 *    for 10 minutes and returns "" so live telemetry continues without interruption.
 */
public final class FirebaseAuthClient {

    private static final String TAG = "FirebaseAuthClient";
    private static final String PREFS = "at_fb_auth_cache_v1";
    private static final String KEY_ID_TOKEN = "id_token_enc";
    private static final String KEY_REFRESH_TOKEN = "refresh_token_enc";
    private static final String KEY_EXPIRES_AT = "expires_at_ms";
    private static final String KEY_UID = "uid";
    private static final long DISABLED_BACKOFF_MS = 10 * 60_000L;

    private static volatile long sNextAttemptAfterMs = 0L;
    private static volatile String sCachedIdToken = "";
    private static volatile long sCachedExpiresAtMs = 0L;

    private FirebaseAuthClient() {
    }

    @NonNull
    public static String getValidIdToken(@NonNull Context context) {
        long now = System.currentTimeMillis();
        if (!sCachedIdToken.isEmpty() && now < sCachedExpiresAtMs - 120_000L) {
            return sCachedIdToken;
        }
        if (now < sNextAttemptAfterMs) {
            return "";
        }

        synchronized (FirebaseAuthClient.class) {
            now = System.currentTimeMillis();
            if (!sCachedIdToken.isEmpty() && now < sCachedExpiresAtMs - 120_000L) {
                return sCachedIdToken;
            }
            if (now < sNextAttemptAfterMs) {
                return "";
            }

            Context app = context.getApplicationContext();
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String storedId = LocalCryptoBox.decryptOrPlain(sp.getString(KEY_ID_TOKEN, ""));
            String storedRefresh = LocalCryptoBox.decryptOrPlain(sp.getString(KEY_REFRESH_TOKEN, ""));
            long storedExp = sp.getLong(KEY_EXPIRES_AT, 0L);

            if (storedId != null && !storedId.isEmpty() && now < storedExp - 120_000L) {
                sCachedIdToken = storedId;
                sCachedExpiresAtMs = storedExp;
                return storedId;
            }

            String apiKey = readGoogleApiKey(app);
            if (apiKey.isEmpty()) {
                sNextAttemptAfterMs = now + DISABLED_BACKOFF_MS;
                return "";
            }

            if (storedRefresh != null && !storedRefresh.isEmpty()) {
                String refreshed = refreshIdToken(app, sp, apiKey, storedRefresh);
                if (!refreshed.isEmpty()) return refreshed;
            }

            return signInAnonymously(app, sp, apiKey);
        }
    }

    public static synchronized void clearCachedIdToken(@NonNull Context context) {
        sCachedIdToken = "";
        sCachedExpiresAtMs = 0L;
        sNextAttemptAfterMs = 0L;
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ID_TOKEN)
                .remove(KEY_EXPIRES_AT)
                .apply();
    }

    @NonNull
    public static String getUid(@NonNull Context context) {
        String s = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_UID, "");
        return s == null ? "" : s;
    }

    private static String readGoogleApiKey(Context app) {
        try {
            int resId = app.getResources().getIdentifier("google_api_key", "string", app.getPackageName());
            if (resId != 0) {
                String key = app.getString(resId);
                return key == null ? "" : key.trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String signInAnonymously(Context app, SharedPreferences sp, String apiKey) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=" + apiKey);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(8_000);
            conn.setReadTimeout(10_000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            byte[] body = "{\"returnSecureToken\":true}".getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code == 200 && !resp.isEmpty()) {
                JSONObject json = new JSONObject(resp);
                String idToken = json.optString("idToken", "");
                String refreshToken = json.optString("refreshToken", "");
                String uid = json.optString("localId", "");
                long expiresInSec = Long.parseLong(json.optString("expiresIn", "3600"));
                return saveTokens(sp, idToken, refreshToken, uid, System.currentTimeMillis() + expiresInSec * 1000L);
            }
            Log.w(TAG, "Firebase Anonymous Auth unavailable (HTTP " + code + "); backing off 10m");
            sNextAttemptAfterMs = System.currentTimeMillis() + DISABLED_BACKOFF_MS;
        } catch (Throwable t) {
            Log.w(TAG, "signInAnonymously error: " + t.getMessage());
            sNextAttemptAfterMs = System.currentTimeMillis() + 60_000L;
        } finally {
            if (conn != null) conn.disconnect();
        }
        return "";
    }

    private static String refreshIdToken(Context app, SharedPreferences sp, String apiKey, String refreshToken) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://securetoken.googleapis.com/v1/token?key=" + apiKey);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(8_000);
            conn.setReadTimeout(10_000);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] body = ("grant_type=refresh_token&refresh_token=" + java.net.URLEncoder.encode(refreshToken, "UTF-8"))
                    .getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code == 200 && !resp.isEmpty()) {
                JSONObject json = new JSONObject(resp);
                String idToken = json.optString("id_token", "");
                String newRefresh = json.optString("refresh_token", refreshToken);
                String uid = json.optString("user_id", getUid(app));
                long expiresInSec = Long.parseLong(json.optString("expires_in", "3600"));
                return saveTokens(sp, idToken, newRefresh, uid, System.currentTimeMillis() + expiresInSec * 1000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "refreshIdToken failed: " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return "";
    }

    private static String saveTokens(SharedPreferences sp, String idToken, String refreshToken, String uid, long expMs) {
        if (idToken.isEmpty()) return "";
        String encId = LocalCryptoBox.encrypt(idToken);
        String encRef = refreshToken.isEmpty() ? "" : LocalCryptoBox.encrypt(refreshToken);
        if (encId != null) {
            sp.edit()
                    .putString(KEY_ID_TOKEN, encId)
                    .putString(KEY_REFRESH_TOKEN, encRef != null ? encRef : "")
                    .putString(KEY_UID, uid)
                    .putLong(KEY_EXPIRES_AT, expMs)
                    .apply();
        }
        sCachedIdToken = idToken;
        sCachedExpiresAtMs = expMs;
        return idToken;
    }

    private static String readAll(InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
