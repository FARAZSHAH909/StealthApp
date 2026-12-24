package com.notrack.stealth.location;

import androidx.annotation.NonNull;

import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Immutable snapshot of device coordinates, accuracy, provider, battery, and network state.
 */
public final class LocationSnapshot {

    public final double latitude;
    public final double longitude;
    public final float accuracyMeters;
    @NonNull
    public final String provider;
    public final int batteryPercent;
    @NonNull
    public final String networkType;
    public final long timestampMs;

    public LocationSnapshot(
            double latitude,
            double longitude,
            float accuracyMeters,
            @NonNull String provider,
            int batteryPercent,
            @NonNull String networkType,
            long timestampMs) {
        this.latitude = latitude;
        this.longitude = longitude;
        this.accuracyMeters = accuracyMeters;
        this.provider = provider;
        this.batteryPercent = batteryPercent;
        this.networkType = networkType;
        this.timestampMs = timestampMs;
    }

    @NonNull
    public String getGoogleMapsUrl() {
        return String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", latitude, longitude);
    }

    @NonNull
    public String getFormattedTime() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(new Date(timestampMs));
    }

    @NonNull
    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("lat", latitude);
            obj.put("lng", longitude);
            obj.put("accuracy_m", accuracyMeters);
            obj.put("provider", provider);
            obj.put("battery_pct", batteryPercent);
            obj.put("network", networkType);
            obj.put("timestamp", timestampMs);
            obj.put("time_readable", getFormattedTime());
            obj.put("maps_url", getGoogleMapsUrl());
        } catch (JSONException ignored) {
        }
        return obj;
    }

    @NonNull
    public String toReadableSummary() {
        return String.format(
                Locale.US,
                "Location: %.6f, %.6f (+/-%.0fm via %s)\nMaps: %s\nBattery: %d%% | Network: %s\nTime: %s",
                latitude, longitude, accuracyMeters, provider,
                getGoogleMapsUrl(), batteryPercent, networkType, getFormattedTime()
        );
    }
}
