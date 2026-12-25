package com.notrack.stealth.location;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Cloud-Based Last-Gasp collector for shutdown, critical battery (<5%), SIM removal,
 * and unexpected connectivity loss on non-rooted Android devices.
 *
 * Uses cached GPS + battery + timestamp + cached nearby Wi-Fi SSIDs (zero active scan drain)
 * and persists synchronously to OfflineLocationQueue before scheduling WorkManager upload.
 */
public final class LastGaspHelper {

    private static final String TAG = "LastGaspHelper";
    private static final int MAX_WIFI_SSIDS = 10;

    private LastGaspHelper() {
    }

    public static void recordLastGasp(@NonNull Context context, @NonNull String trigger) {
        Context appCtx = context.getApplicationContext();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(appCtx);
        if (!cfg.isLastGaspEnabled()) {
            return;
        }
        try {
            LocationSnapshot snap = new LocationTracker(appCtx).getCachedSnapshot();
            JSONObject obj;
            if (snap != null) {
                obj = snap.toJson();
            } else {
                obj = new JSONObject();
                obj.put("lat", 0.0);
                obj.put("lng", 0.0);
                obj.put("accuracy_m", 0.0);
                obj.put("provider", "none");
                obj.put("battery_pct", NetworkUtils.getBatteryPercentage(appCtx));
                obj.put("network", NetworkUtils.getNetworkTransportLabel(appCtx));
            }
            obj.put("timestamp", System.currentTimeMillis());
            obj.put("trigger", trigger);
            obj.put("last_gasp", true);

            List<String> wifis = getNearbyWifiSsids(appCtx);
            JSONArray wifiArr = new JSONArray();
            for (String ssid : wifis) {
                wifiArr.put(ssid);
            }
            obj.put("nearby_wifi", wifiArr);

            OfflineLocationQueue.enqueueJson(appCtx, obj);
            LastGaspSyncWorker.enqueue(appCtx);
            cfg.appendActivityLog("Last-Gasp saved: " + trigger);
            Log.i(TAG, "Last-Gasp recorded [" + trigger + "] with " + wifis.size() + " Wi-Fi SSID(s)");
        } catch (Throwable t) {
            Log.w(TAG, "recordLastGasp failed: " + t.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    @NonNull
    public static List<String> getNearbyWifiSsids(@NonNull Context context) {
        Set<String> ssids = new LinkedHashSet<>();
        boolean hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasWifiState = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_WIFI_STATE)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasFine || !hasWifiState) {
            return new ArrayList<>();
        }
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                List<ScanResult> results = wm.getScanResults();
                if (results != null) {
                    for (ScanResult r : results) {
                        if (r.SSID != null && !r.SSID.trim().isEmpty()) {
                            ssids.add(r.SSID.trim());
                            if (ssids.size() >= MAX_WIFI_SSIDS) break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<>(ssids);
    }
}
