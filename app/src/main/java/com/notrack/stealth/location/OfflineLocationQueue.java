package com.notrack.stealth.location;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight persistent offline queue for GPS/Wi-Fi/Cell locations.
 * Whenever internet is unavailable, snapshots are appended locally (capped at 250 entries)
 * and automatically flushed to Firebase RTDB once connectivity returns.
 */
public final class OfflineLocationQueue {

    private static final String TAG = "OfflineLocationQueue";
    private static final String FILE_NAME = "offline_locations_queue.json";
    private static final int MAX_ENTRIES = 250;

    private OfflineLocationQueue() {
    }

    public static synchronized void enqueue(@NonNull Context context, @NonNull LocationSnapshot snap, @NonNull String trigger) {
        try {
            JSONObject obj = snap.toJson();
            obj.put("trigger", trigger);
            enqueueJson(context, obj);
        } catch (Throwable t) {
            Log.w(TAG, "enqueue failed: " + t.getMessage());
        }
    }

    public static synchronized void enqueueJson(@NonNull Context context, @NonNull JSONObject obj) {
        try {
            JSONArray arr = loadArray(context);
            arr.put(obj);

            if (arr.length() > MAX_ENTRIES) {
                JSONArray trimmed = new JSONArray();
                int start = arr.length() - MAX_ENTRIES;
                for (int i = start; i < arr.length(); i++) {
                    trimmed.put(arr.get(i));
                }
                arr = trimmed;
            }
            saveArray(context, arr);
        } catch (Throwable t) {
            Log.w(TAG, "enqueueJson failed: " + t.getMessage());
        }
    }

    public static boolean hasPending(@NonNull Context context) {
        return !peekAll(context).isEmpty();
    }

    @NonNull
    public static synchronized List<JSONObject> peekAll(@NonNull Context context) {
        List<JSONObject> list = new ArrayList<>();
        try {
            JSONArray arr = loadArray(context);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null) {
                    list.add(obj);
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    public static synchronized void removeFirstN(@NonNull Context context, int count) {
        if (count <= 0) return;
        try {
            JSONArray arr = loadArray(context);
            if (count >= arr.length()) {
                saveArray(context, new JSONArray());
                return;
            }
            JSONArray remaining = new JSONArray();
            for (int i = count; i < arr.length(); i++) {
                remaining.put(arr.get(i));
            }
            saveArray(context, remaining);
        } catch (Throwable ignored) {
        }
    }

    private static JSONArray loadArray(Context context) {
        File file = new File(context.getFilesDir(), FILE_NAME);
        if (!file.exists() || file.length() == 0) {
            return new JSONArray();
        }
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int len;
            while ((len = fis.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            String raw = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            String plain = com.notrack.stealth.core.LocalCryptoBox.decryptOrPlain(raw);
            if (plain == null || plain.isEmpty()) return new JSONArray();
            return new JSONArray(plain);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static void saveArray(Context context, JSONArray arr) {
        File file = new File(context.getFilesDir(), FILE_NAME);
        String enc = com.notrack.stealth.core.LocalCryptoBox.encrypt(arr.toString());
        if (enc == null) {
            Log.w(TAG, "saveArray skipped: Keystore encryption unavailable");
            return;
        }
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(enc.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable t) {
            Log.w(TAG, "saveArray failed: " + t.getMessage());
        }
    }
}
