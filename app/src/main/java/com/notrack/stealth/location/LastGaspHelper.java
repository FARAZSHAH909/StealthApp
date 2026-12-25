package com.notrack.stealth.location;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Cloud-Based Last-Gasp collector for shutdown, critical battery (<5%), SIM removal,
 * Fake Shutdown, and unexpected connectivity loss on non-rooted Android devices.
 *
 * Captures cached GPS, battery & charging state, timestamp, nearby Wi-Fi SSIDs,
 * carrier/SIM metadata, Android hardware identifiers (IMEI only where OS allows < Android 10),
 * and queues locally before triggering WorkManager upload + owner email report.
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
            long now = System.currentTimeMillis();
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

            obj.put("device_id", cfg.getDeviceId());
            obj.put("timestamp", now);
            obj.put("time_readable", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(new Date(now)));
            obj.put("trigger", trigger);
            obj.put("last_gasp", true);
            obj.put("charging", isCharging(appCtx));

            // Nearby cached Wi-Fi SSIDs (zero active scan battery drain)
            List<String> wifis = getNearbyWifiSsids(appCtx);
            JSONArray wifiArr = new JSONArray();
            for (String ssid : wifis) {
                wifiArr.put(ssid);
            }
            obj.put("nearby_wifi", wifiArr);

            // Hardware & OS forensic metadata
            obj.put("brand", Build.BRAND);
            obj.put("manufacturer", Build.MANUFACTURER);
            obj.put("model", Build.MODEL);
            obj.put("device", Build.DEVICE);
            obj.put("product", Build.PRODUCT);
            obj.put("hardware", Build.HARDWARE);
            obj.put("android_version", Build.VERSION.RELEASE);
            obj.put("sdk_int", Build.VERSION.SDK_INT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                obj.put("security_patch", Build.VERSION.SECURITY_PATCH);
            }
            obj.put("android_id", getAndroidId(appCtx));
            obj.put("imei", getImeiIfAllowed(appCtx));

            // Carrier & SIM details
            populateCarrierInfo(appCtx, obj);

            OfflineLocationQueue.enqueueJson(appCtx, obj);
            LastGaspSyncWorker.enqueue(appCtx);
            cfg.appendActivityLog("Last-Gasp saved: " + trigger);
            Log.i(TAG, "Last-Gasp recorded [" + trigger + "] with " + wifis.size() + " Wi-Fi SSID(s)");
        } catch (Throwable t) {
            Log.w(TAG, "recordLastGasp failed: " + t.getMessage());
        }
    }

    @NonNull
    public static String formatReadableReport(@NonNull JSONObject item) {
        StringBuilder sb = new StringBuilder();
        sb.append("LAST-GASP EMERGENCY REPORT\n");
        sb.append("Trigger: ").append(item.optString("trigger", "unknown")).append("\n");
        sb.append("Time: ").append(item.optString("time_readable", String.valueOf(item.optLong("timestamp", 0)))).append("\n\n");

        double lat = item.optDouble("lat", 0.0);
        double lng = item.optDouble("lng", 0.0);
        if (lat != 0.0 || lng != 0.0) {
            sb.append("Location: ").append(lat).append(", ").append(lng)
                    .append(" (±").append(Math.round(item.optDouble("accuracy_m", 0))).append("m)\n");
            sb.append("Google Maps: https://maps.google.com/?q=").append(lat).append(",").append(lng).append("\n\n");
        } else {
            sb.append("Location: Unavailable\n\n");
        }

        sb.append("Battery: ").append(item.optInt("battery_pct", -1)).append("%")
                .append(item.optBoolean("charging", false) ? " (Charging)" : " (Discharging)").append("\n");
        sb.append("Network: ").append(item.optString("network", "UNKNOWN")).append("\n");
        sb.append("Nearby Wi-Fi: ").append(item.optString("nearby_wifi", "[]")).append("\n\n");

        sb.append("DEVICE HARDWARE & IDENTITY\n");
        sb.append("Device ID: ").append(item.optString("device_id", "")).append("\n");
        sb.append("Model: ").append(item.optString("manufacturer", "")).append(" ")
                .append(item.optString("model", "")).append(" (").append(item.optString("device", "")).append(")\n");
        sb.append("Hardware: ").append(item.optString("hardware", "")).append("\n");
        sb.append("Android: ").append(item.optString("android_version", ""))
                .append(" (API ").append(item.optInt("sdk_int", 0)).append(")\n");
        if (item.has("security_patch")) {
            sb.append("Security Patch: ").append(item.optString("security_patch", "")).append("\n");
        }
        sb.append("Android ID: ").append(item.optString("android_id", "")).append("\n");
        sb.append("IMEI: ").append(item.optString("imei", "unavailable")).append("\n");
        sb.append("Carrier: ").append(item.optString("network_operator", "N/A")).append("\n");
        sb.append("SIM Operator: ").append(item.optString("sim_operator", "N/A"))
                .append(" (").append(item.optString("sim_country_iso", "")).append(")\n");
        return sb.toString();
    }

    private static boolean isCharging(@NonNull Context context) {
        try {
            Intent status = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (status == null) return false;
            int plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            return plugged != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressLint("HardwareIds")
    @NonNull
    private static String getAndroidId(@NonNull Context context) {
        try {
            String id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            return id != null ? id : "unavailable";
        } catch (Throwable ignored) {
            return "unavailable";
        }
    }

    @SuppressLint({"MissingPermission", "HardwareIds"})
    @NonNull
    private static String getImeiIfAllowed(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return "restricted_android10_plus";
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return "permission_missing";
        }
        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return "unavailable";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                String imei = tm.getImei();
                return imei != null && !imei.isEmpty() ? imei : "unavailable";
            }
            @SuppressWarnings("deprecation")
            String devId = tm.getDeviceId();
            return devId != null && !devId.isEmpty() ? devId : "unavailable";
        } catch (Throwable ignored) {
            return "restricted";
        }
    }

    private static void populateCarrierInfo(@NonNull Context context, @NonNull JSONObject obj) {
        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return;
            obj.put("network_operator", safe(tm.getNetworkOperatorName()));
            obj.put("sim_operator", safe(tm.getSimOperatorName()));
            obj.put("sim_country_iso", safe(tm.getSimCountryIso()).toUpperCase(Locale.US));
            obj.put("sim_state", tm.getSimState());
        } catch (Throwable ignored) {
        }
    }

    @NonNull
    private static String safe(String s) {
        return s == null ? "" : s.trim();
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
