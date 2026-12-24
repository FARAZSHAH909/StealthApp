package com.notrack.stealth.guards;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.remote.FirebaseTelemetryClient;
import com.notrack.stealth.remote.RemoteCommandExecutor;

/**
 * Pure-Java Haversine Safe Zone (Home/Office Geofence) monitor.
 * Dispatches immediate Firebase, email, and trusted SMS alerts if the phone leaves
 * the configured safe radius while armed.
 */
public final class GeofenceSafeZoneManager {

    private static final String TAG = "GeofenceSafeZone";
    private static final double EARTH_RADIUS_M = 6_371_000.0;
    private static final long ALERT_COOLDOWN_MS = 15 * 60_000L;
    private static volatile long sLastExitAlertMs = 0L;

    private GeofenceSafeZoneManager() {
    }

    public static void checkLocation(@NonNull Context context, @NonNull LocationSnapshot snap) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isProtectionArmed() || !cfg.isGeofenceEnabled() || !cfg.hasSafeZone()) {
            return;
        }

        double dist = distanceMeters(
                cfg.getSafeZoneLat(), cfg.getSafeZoneLng(),
                snap.latitude, snap.longitude
        );
        float radius = cfg.getSafeZoneRadiusMeters();

        if (dist <= radius) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - sLastExitAlertMs < ALERT_COOLDOWN_MS) {
            return;
        }
        sLastExitAlertMs = now;

        String detail = String.format("Device left Safe Zone (%.0fm away, radius %.0fm)", dist, radius);
        Log.w(TAG, detail);
        cfg.appendActivityLog("Geofence Alert: " + detail);
        FirebaseTelemetryClient.pushAlertEvent(context, "GEOFENCE_EXIT", detail, snap);
        EmailAlertSender.sendTextAlertOrQueue(
                context,
                "[Anti-Theft] SAFE ZONE EXIT ALERT",
                detail + "\n\n" + snap.toReadableSummary()
        );
        String trusted = cfg.getTrustedPhone();
        if (!trusted.isEmpty()) {
            RemoteCommandExecutor.sendSmsSafe(
                    context, trusted,
                    "ANTI-THEFT SAFE ZONE EXIT: " + snap.getGoogleMapsUrl()
            );
        }
    }

    /**
     * Computes great-circle distance in meters using the Haversine formula.
     */
    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return EARTH_RADIUS_M * c;
    }
}
