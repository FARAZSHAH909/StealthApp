package com.notrack.stealth.location;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dual-engine location tracker using Google FusedLocationProviderClient (GPS + Wi-Fi + Cell)
 * with automatic Android LocationManager fallback so coordinates still resolve on devices
 * without Play Services or weak GPS.
 */
public final class LocationTracker {

    private static final String TAG = "LocationTracker";
    private static final long UPDATE_INTERVAL_MS = 30_000L;
    private static final long MIN_UPDATE_INTERVAL_MS = 15_000L;

    public interface Listener {
        void onLocationUpdated(@NonNull LocationSnapshot snapshot);
    }

    private final Context appContext;
    private final FusedLocationProviderClient fusedClient;
    private final LocationManager locationManager;
    private LocationCallback fusedCallback;
    private LocationListener legacyListener;
    private volatile boolean isTracking = false;

    public LocationTracker(@NonNull Context context) {
        this.appContext = context.getApplicationContext();
        this.fusedClient = LocationServices.getFusedLocationProviderClient(appContext);
        this.locationManager = (LocationManager) appContext.getSystemService(Context.LOCATION_SERVICE);
    }

    public boolean hasLocationPermission() {
        boolean fine = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        return fine || coarse;
    }

    @SuppressLint("MissingPermission")
    public synchronized void startContinuousTracking(@NonNull Listener listener) {
        if (isTracking) return;
        if (!hasLocationPermission()) {
            Log.w(TAG, "Cannot start tracking: location permission not granted");
            return;
        }
        isTracking = true;

        long configuredIntervalMs = AntiTheftConfig.getInstance(appContext).getLocationIntervalSeconds() * 1000L;
        long minIntervalMs = Math.max(5_000L, configuredIntervalMs / 2L);

        try {
            LocationRequest request = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, configuredIntervalMs)
                    .setMinUpdateIntervalMillis(minIntervalMs)
                    .setWaitForAccurateLocation(false)
                    .build();

            fusedCallback = new LocationCallback() {
                @Override
                public void onLocationResult(@NonNull LocationResult result) {
                    Location loc = result.getLastLocation();
                    if (loc != null) {
                        LocationSnapshot snapshot = buildAndPersistSnapshot(loc);
                        listener.onLocationUpdated(snapshot);
                    }
                }
            };
            fusedClient.requestLocationUpdates(request, fusedCallback, Looper.getMainLooper());
            Log.i(TAG, "FusedLocationProvider continuous tracking started");
        } catch (Throwable t) {
            Log.w(TAG, "FusedLocationProvider unavailable, using LocationManager fallback: " + t.getMessage());
            startLegacyFallback(listener);
        }

        // Also seed immediately with last known location if available
        try {
            fusedClient.getLastLocation().addOnSuccessListener(loc -> {
                if (loc != null) {
                    listener.onLocationUpdated(buildAndPersistSnapshot(loc));
                }
            });
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("MissingPermission")
    private void startLegacyFallback(@NonNull Listener listener) {
        if (locationManager == null || !hasLocationPermission()) return;
        legacyListener = new LocationListener() {
            @Override
            public void onLocationChanged(@NonNull Location location) {
                listener.onLocationUpdated(buildAndPersistSnapshot(location));
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }
        };
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, UPDATE_INTERVAL_MS, 10f, legacyListener, Looper.getMainLooper());
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, UPDATE_INTERVAL_MS, 25f, legacyListener, Looper.getMainLooper());
            }
        } catch (Throwable t) {
            Log.e(TAG, "Legacy location listener failed: " + t.getMessage());
        }
    }

    public synchronized void stopTracking() {
        isTracking = false;
        try {
            if (fusedCallback != null) {
                fusedClient.removeLocationUpdates(fusedCallback);
                fusedCallback = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (legacyListener != null && locationManager != null) {
                locationManager.removeUpdates(legacyListener);
                legacyListener = null;
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Blocking helper (call only on background thread) that tries to obtain a fresh fix within timeoutMs,
     * falling back to cached/last-known location if GPS is temporarily unavailable indoors.
     */
    @SuppressLint("MissingPermission")
    @Nullable
    public LocationSnapshot getCurrentOrLastKnownBlocking(long timeoutMs) {
        if (!hasLocationPermission()) {
            return getCachedSnapshot();
        }
        final AtomicReference<Location> ref = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                    .addOnSuccessListener(loc -> {
                        if (loc != null) ref.set(loc);
                        latch.countDown();
                    })
                    .addOnFailureListener(e -> latch.countDown());
            latch.await(Math.max(1500L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "getCurrentLocation interrupted: " + t.getMessage());
        }

        Location loc = ref.get();
        if (loc == null) {
            loc = getBestLegacyLastKnown();
        }
        if (loc != null) {
            return buildAndPersistSnapshot(loc);
        }
        return getCachedSnapshot();
    }

    @SuppressLint("MissingPermission")
    @Nullable
    private Location getBestLegacyLastKnown() {
        if (locationManager == null || !hasLocationPermission()) return null;
        Location best = null;
        String[] providers = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
        for (String p : providers) {
            try {
                Location candidate = locationManager.getLastKnownLocation(p);
                if (candidate != null && (best == null || candidate.getTime() > best.getTime())) {
                    best = candidate;
                }
            } catch (Throwable ignored) {
            }
        }
        return best;
    }

    @Nullable
    public LocationSnapshot getCachedSnapshot() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(appContext);
        if (!cfg.hasLastLocation()) return null;
        return new LocationSnapshot(
                cfg.getLastLat(),
                cfg.getLastLng(),
                cfg.getLastAccuracy(),
                cfg.getLastProvider().isEmpty() ? "cached" : cfg.getLastProvider(),
                NetworkUtils.getBatteryPercentage(appContext),
                NetworkUtils.getNetworkTransportLabel(appContext),
                cfg.getLastLocationTime()
        );
    }

    @NonNull
    public LocationSnapshot buildAndPersistSnapshot(@NonNull Location loc) {
        int battery = NetworkUtils.getBatteryPercentage(appContext);
        String network = NetworkUtils.getNetworkTransportLabel(appContext);
        String provider = loc.getProvider() != null ? loc.getProvider() : "fused";
        long time = loc.getTime() > 0 ? loc.getTime() : System.currentTimeMillis();
        AntiTheftConfig.getInstance(appContext).saveLastLocation(
                loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), provider, battery, time);
        return new LocationSnapshot(
                loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), provider, battery, network, time);
    }
}
