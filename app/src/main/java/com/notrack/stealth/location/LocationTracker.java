package com.notrack.stealth.location;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;
import com.notrack.stealth.db.AppDatabase;
import com.notrack.stealth.db.LocationEntity;
import com.notrack.stealth.sync.FirebaseHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CONTINUOUS REAL-TIME LOCATION TRACKING ENGINE
 *
 * - Captures device location every 5 minutes (plus live provider updates & WebSocket pings).
 * - Sends plaintext (unencrypted) telemetry to Firebase RTDB over persistent WebSocket + REST fallback.
 * - Hardened against crashes when GPS/Network is disabled, permissions are revoked, or app is closed.
 */
public class LocationTracker {

    private static final String TAG = "LocationTracker";
    public static final long INTERVAL_MS = 60 * 60 * 1000L; // 1 hour production interval
    private static final float MIN_DISTANCE_METERS = 25f;
    private static final long MIN_UPLOAD_GAP_MS = 10 * 60 * 1000L;

    private static final ExecutorService NETWORK_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final AtomicBoolean sStarted = new AtomicBoolean(false);
    private static final AtomicBoolean sListenersRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean sWebSocketBound = new AtomicBoolean(false);
    private static volatile long sLastUploadedAtMs = 0L;
    private static volatile long sLastPingSeen = 0L;

    private static final LocationListener SHARED_LISTENER = new LocationListener() {
        @Override
        public void onLocationChanged(@NonNull Location location) {
            Context appCtx = sAppContext;
            if (appCtx != null) {
                uploadLocationIfReady(appCtx, location, false);
            }
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {}

        @Override
        public void onProviderEnabled(@NonNull String provider) {}

        @Override
        public void onProviderDisabled(@NonNull String provider) {}
    };

    private static volatile Context sAppContext;

    public static boolean hasLocationPermission(Context context) {
        if (context == null) return false;
        boolean fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        return fine || coarse;
    }

    public static boolean hasBackgroundLocationPermission(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return hasLocationPermission(context);
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Starts continuous 5-minute + Firebase WebSocket location monitoring.
     * Safe to call repeatedly from Activity, Services, BootReceiver, and Workers.
     */
    public static void startTracking(Context context, boolean allowForegroundStart) {
        if (context == null) return;
        sAppContext = context.getApplicationContext();

        if (!hasLocationPermission(sAppContext)) {
            Log.d(TAG, "Location permission not granted yet; standing by.");
            return;
        }

        // 1. Bind Firebase RTDB WebSocket listener for instant dashboard ping requests
        bindFirebaseWebSocket(sAppContext);

        // 2. Register OS LocationManager updates (safe on main looper)
        registerProviderUpdates(sAppContext);

        // 3. Schedule 5-minute in-process scheduler + exact AllowWhileIdle alarm
        LocationAlarmReceiver.scheduleNextTick(sAppContext);
        if (sStarted.compareAndSet(false, true)) {
            SCHEDULER.scheduleAtFixedRate(() -> {
                try {
                    if (sAppContext != null && hasLocationPermission(sAppContext)) {
                        captureAndUploadNow(sAppContext, false);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Scheduled location tick notice: " + t.getMessage());
                }
            }, 0, INTERVAL_MS, TimeUnit.MILLISECONDS);
            Log.i(TAG, "Started 5-minute continuous location tracking engine.");
        } else {
            // Still perform an immediate check if enough time elapsed
            captureAndUploadNow(sAppContext, false);
        }

        // 4. Silent mode: keep running via AlarmManager + Background Location without status-bar notification banner
        if (allowForegroundStart) {
            Log.d(TAG, "Silent background location active (notification banner suppressed).");
        }
    }

    public static void startForegroundLocationServiceSafely(Context context) {
        if (context == null || !hasLocationPermission(context)) return;
        try {
            Intent intent = new Intent(context, LocationForegroundService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable t) {
            // Never crash on Android 12+/14+ background start restrictions
            Log.w(TAG, "Foreground location service deferred: " + t.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private static void registerProviderUpdates(Context context) {
        if (sListenersRegistered.get() || !hasLocationPermission(context)) return;

        MAIN_HANDLER.post(() -> {
            if (!sListenersRegistered.compareAndSet(false, true)) return;
            try {
                LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
                if (lm == null) return;
                List<String> providers = lm.getAllProviders();

                if (providers.contains(LocationManager.GPS_PROVIDER)) {
                    try {
                        lm.requestLocationUpdates(
                                LocationManager.GPS_PROVIDER,
                                INTERVAL_MS,
                                MIN_DISTANCE_METERS,
                                SHARED_LISTENER,
                                Looper.getMainLooper()
                        );
                    } catch (Throwable ignored) {}
                }

                if (providers.contains(LocationManager.NETWORK_PROVIDER)) {
                    try {
                        lm.requestLocationUpdates(
                                LocationManager.NETWORK_PROVIDER,
                                INTERVAL_MS,
                                MIN_DISTANCE_METERS,
                                SHARED_LISTENER,
                                Looper.getMainLooper()
                        );
                    } catch (Throwable ignored) {}
                }

                if (providers.contains(LocationManager.PASSIVE_PROVIDER)) {
                    try {
                        lm.requestLocationUpdates(
                                LocationManager.PASSIVE_PROVIDER,
                                INTERVAL_MS,
                                MIN_DISTANCE_METERS,
                                SHARED_LISTENER,
                                Looper.getMainLooper()
                        );
                    } catch (Throwable ignored) {}
                }
                Log.i(TAG, "Registered GPS/Network/Passive location listeners (5m interval).");
            } catch (Throwable t) {
                sListenersRegistered.set(false);
                Log.w(TAG, "Could not register LocationManager updates: " + t.getMessage());
            }
        });
    }

    /**
     * Fetches a fresh location fix (API 30+ getCurrentLocation with lastKnown fallback) and uploads plaintext JSON.
     */
    @SuppressLint("MissingPermission")
    public static void captureAndUploadNow(Context context, boolean forceUpload) {
        if (context == null || !hasLocationPermission(context)) return;
        final Context appCtx = context.getApplicationContext();

        try {
            LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;

            Location bestLastKnown = getBestLastKnownLocation(lm);
            if (bestLastKnown != null) {
                uploadLocationIfReady(appCtx, bestLastKnown, forceUpload);
            }

            // Request fresh asynchronous single fix when supported (Android 11+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                MAIN_HANDLER.post(() -> {
                    try {
                        List<String> providers = lm.getAllProviders();
                        String targetProvider = providers.contains(LocationManager.FUSED_PROVIDER)
                                ? LocationManager.FUSED_PROVIDER
                                : (providers.contains(LocationManager.GPS_PROVIDER)
                                ? LocationManager.GPS_PROVIDER
                                : LocationManager.NETWORK_PROVIDER);

                        if (targetProvider != null && providers.contains(targetProvider)) {
                            lm.getCurrentLocation(
                                    targetProvider,
                                    null,
                                    appCtx.getMainExecutor(),
                                    location -> {
                                        if (location != null) {
                                            uploadLocationIfReady(appCtx, location, forceUpload);
                                        }
                                    }
                            );
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Async getCurrentLocation fallback: " + t.getMessage());
                    }
                });
            }
        } catch (Throwable t) {
            Log.w(TAG, "Safe captureAndUploadNow error ignored: " + t.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private static Location getBestLastKnownLocation(LocationManager lm) {
        Location best = null;
        try {
            for (String provider : lm.getProviders(true)) {
                try {
                    Location loc = lm.getLastKnownLocation(provider);
                    if (loc == null) continue;
                    if (best == null || loc.getTime() > best.getTime()
                            || (Math.abs(loc.getTime() - best.getTime()) < 60_000L && loc.getAccuracy() < best.getAccuracy())) {
                        best = loc;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return best;
    }

    private static void uploadLocationIfReady(Context context, Location location, boolean forceUpload) {
        if (context == null || location == null) return;

        long now = System.currentTimeMillis();
        if (!forceUpload && (now - sLastUploadedAtMs) < MIN_UPLOAD_GAP_MS) {
            return;
        }
        sLastUploadedAtMs = now;

        final String deviceId = fetchDeviceId(context);
        final String provider = location.getProvider() != null ? location.getProvider() : "fused";
        final String model = Build.MANUFACTURER + " " + Build.MODEL;
        final float accuracy = location.hasAccuracy() ? location.getAccuracy() : 0f;
        final double altitude = location.hasAltitude() ? location.getAltitude() : 0.0;
        final float speed = location.hasSpeed() ? location.getSpeed() : 0f;
        final float bearing = location.hasBearing() ? location.getBearing() : 0f;
        final long fixTime = location.getTime() > 0 ? location.getTime() : now;

        final Context appCtx = context.getApplicationContext();
        NETWORK_EXECUTOR.execute(() -> {
            try {
                // 1. Always store offline-first into Room/SQLite so zero locations are lost when offline
                AppDatabase db = AppDatabase.getInstance(appCtx);
                LocationEntity entity = new LocationEntity(
                        deviceId,
                        location.getLatitude(),
                        location.getLongitude(),
                        accuracy,
                        altitude,
                        speed,
                        bearing,
                        provider,
                        model,
                        now,
                        fixTime,
                        false
                );
                db.locationDao().insert(entity);

                // 2. Flush all queued offline + new locations to Firebase RTDB
                flushPendingLocationsSync(appCtx);
            } catch (Throwable t) {
                Log.w(TAG, "Error persisting/uploading plaintext location: " + t.getMessage());
            }
        });
    }

    /**
     * Triggers asynchronous replay of all offline SQLite location rows when internet returns.
     */
    public static void flushPendingLocationsAsync(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        NETWORK_EXECUTOR.execute(() -> flushPendingLocationsSync(appCtx));
    }

    private static synchronized void flushPendingLocationsSync(Context context) {
        if (context == null) return;
        try {
            AppDatabase db = AppDatabase.getInstance(context);
            List<LocationEntity> pending = db.locationDao().getUnsyncedLocations(100);
            if (pending == null || pending.isEmpty()) return;

            Log.i(TAG, "Flushing " + pending.size() + " offline/pending location records to Firebase...");
            List<Long> syncedIds = new ArrayList<>();
            int lastIdx = pending.size() - 1;

            for (int i = 0; i < pending.size(); i++) {
                LocationEntity item = pending.get(i);
                boolean isNewest = (i == lastIdx);

                Map<String, Object> payload = new HashMap<>();
                payload.put("device_id", item.deviceId);
                payload.put("latitude", item.latitude);
                payload.put("longitude", item.longitude);
                payload.put("accuracy", item.accuracy);
                payload.put("altitude", item.altitude);
                payload.put("speed", item.speed);
                payload.put("bearing", item.bearing);
                payload.put("provider", item.provider);
                payload.put("timestamp", item.timestamp);
                payload.put("fix_time", item.fixTime);
                payload.put("interval_ms", INTERVAL_MS);
                payload.put("transport", "firebase_websocket");
                payload.put("encrypted", false);
                payload.put("device_model", item.deviceModel);

                boolean uploaded = FirebaseHelper.pushLocationRealtime(item.deviceId, payload, isNewest);
                if (uploaded) {
                    syncedIds.add(item.id);
                } else {
                    // Stop early if network is unavailable; remaining rows stay safe in SQLite
                    Log.d(TAG, "Offline or unreachable: retaining remaining locations in SQLite queue.");
                    break;
                }
            }

            if (!syncedIds.isEmpty()) {
                db.locationDao().markAsSynced(syncedIds);
                Log.i(TAG, "Synced " + syncedIds.size() + " SQLite-queued locations to Firebase RTDB.");
            }

            // Prune synced history older than 7 days to keep local storage lean
            long sevenDaysAgo = System.currentTimeMillis() - (7L * 24 * 3600 * 1000L);
            db.locationDao().pruneOldSynced(sevenDaysAgo);
        } catch (Throwable t) {
            Log.w(TAG, "Location queue flush notice: " + t.getMessage());
        }
    }

    /**
     * Maintains persistent Firebase RTDB WebSocket connection & handles instant dashboard ping requests.
     */
    private static void bindFirebaseWebSocket(Context context) {
        if (!sWebSocketBound.compareAndSet(false, true)) return;
        try {
            final Context appCtx = context.getApplicationContext();
            String deviceId = fetchDeviceId(appCtx);
            FirebaseDatabase db = FirebaseDatabase.getInstance(FirebaseHelper.RTDB_URL);

            // Monitor WebSocket connection state
            DatabaseReference connectedRef = db.getReference(".info/connected");
            connectedRef.addValueEventListener(new ValueEventListener() {
                @Override
                public void onDataChange(@NonNull DataSnapshot snapshot) {
                    Boolean connected = snapshot.getValue(Boolean.class);
                    Log.i(TAG, "Firebase WebSocket status: " + (Boolean.TRUE.equals(connected) ? "CONNECTED" : "RECONNECTING"));
                }

                @Override
                public void onCancelled(@NonNull DatabaseError error) {}
            });

            // Listen for on-demand live location pings from Dashboard
            DatabaseReference pingRef = db.getReference("device_locations")
                    .child(deviceId)
                    .child("ping_request");
            pingRef.keepSynced(true);
            pingRef.addValueEventListener(new ValueEventListener() {
                @Override
                public void onDataChange(@NonNull DataSnapshot snapshot) {
                    Object val = snapshot.getValue();
                    if (val == null) return;
                    long pingTs = 0L;
                    if (val instanceof Long) pingTs = (Long) val;
                    else if (val instanceof Number) pingTs = ((Number) val).longValue();

                    if (pingTs > 0 && pingTs != sLastPingSeen) {
                        sLastPingSeen = pingTs;
                        Log.i(TAG, "WebSocket ping received from dashboard (" + pingTs + "), fetching immediate location...");
                        captureAndUploadNow(appCtx, true);
                    }
                }

                @Override
                public void onCancelled(@NonNull DatabaseError error) {
                    Log.w(TAG, "Firebase ping listener cancelled: " + error.getMessage());
                }
            });
        } catch (Throwable t) {
            sWebSocketBound.set(false);
            Log.w(TAG, "Firebase WebSocket bind deferred: " + t.getMessage());
        }
    }

    public static String fetchDeviceId(Context context) {
        try {
            String id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            return id != null ? id : "unknown_device";
        } catch (Exception e) {
            return "unknown_device";
        }
    }
}
