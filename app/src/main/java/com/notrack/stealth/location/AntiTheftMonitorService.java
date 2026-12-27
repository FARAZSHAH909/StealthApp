package com.notrack.stealth.location;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.MainActivity;
import com.notrack.stealth.R;
import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;
import com.notrack.stealth.core.SafeExecutor;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.intruder.IntruderAlertManager;
import com.notrack.stealth.remote.FirebaseTelemetryClient;
import com.notrack.stealth.remote.RemoteCommandExecutor;
import com.notrack.stealth.remote.SirenManager;
import com.notrack.stealth.sim.SimMonitorManager;

/**
 * Resilient START_STICKY Foreground Service powering continuous background anti-theft protection:
 *  - FusedLocationProvider GPS + Wi-Fi + Cell tracking
 *  - Low-battery automatic location dispatch (<= 15% or ACTION_BATTERY_LOW)
 *  - Firebase RTDB telemetry sync & remote command polling
 *  - Offline alert queue flushing upon network recovery
 *  - Optional screen-unlock intruder capture when device has no system lockscreen PIN
 */
public class AntiTheftMonitorService extends Service {

    private static final String TAG = "AntiTheftMonitorService";
    private static final String CHANNEL_ID = "antitheft_guard_channel_v1";
    public static final String ALERT_CHANNEL_ID = "antitheft_health_alerts_v5";
    public static final int HEALTH_ALERT_NOTIFICATION_ID = 7099;
    private static final int NOTIFICATION_ID = 7001;

    public static final String ACTION_START_PROTECTION = "com.notrack.stealth.action.START_PROTECTION";
    public static final String ACTION_START_REMOTE_ONLY = "com.notrack.stealth.action.START_REMOTE_ONLY";
    public static final String ACTION_STOP_PROTECTION = "com.notrack.stealth.action.STOP_PROTECTION";
    public static final String ACTION_LOW_BATTERY_ALERT = "com.notrack.stealth.action.LOW_BATTERY_ALERT";
    public static final String ACTION_TRIGGER_INTRUDER = "com.notrack.stealth.action.TRIGGER_INTRUDER";
    public static final String ACTION_SIM_ALERT = "com.notrack.stealth.action.SIM_ALERT";
    public static final String ACTION_FLUSH_LOCATION = "com.notrack.stealth.action.FLUSH_LOCATION";
    public static final String EXTRA_REASON = "extra_reason";

    private static final long SYNC_POLL_INTERVAL_MS = 20_000L;
    private static final long FAST_CMD_POLL_INTERVAL_MS = 4_000L;
    private static final long STANDBY_HEARTBEAT_INTERVAL_MS = 30_000L;
    private static final long UPDATE_CHECK_INTERVAL_MS = 5 * 60_000L;
    private static final long LOW_BATTERY_COOLDOWN_MS = 15 * 60_000L;
    private static final int LOW_BATTERY_THRESHOLD_PCT = 15;
    private static final int CRITICAL_BATTERY_THRESHOLD_PCT = 5;

    private static volatile boolean sIsRunning = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private LocationTracker locationTracker;
    private com.notrack.stealth.guards.SnatchAndChargerGuard snatchAndChargerGuard;
    private com.notrack.stealth.guards.ConnectivityDropTrap connectivityDropTrap;
    private volatile LocationSnapshot latestSnapshot;
    private BroadcastReceiver dynamicReceiver;
    private android.database.ContentObserver locationModeObserver;
    private boolean receiversRegistered = false;
    private long lastRtdbLocationPushMs = 0L;
    private long lastCommandPollMs = 0L;
    private long lastStandbyHeartbeatMs = 0L;
    private long lastUpdateCheckMs = System.currentTimeMillis();
    private final java.util.concurrent.atomic.AtomicBoolean commandPollInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);

    private void triggerFastCommandPoll() {
        // Always evaluate permission health immediately on every tick (never blocked by network I/O)
        checkAndNotifyPermissionHealth(getApplicationContext());
        long now = System.currentTimeMillis();
        if (now - lastCommandPollMs < 4_000L) return;
        if (!commandPollInFlight.compareAndSet(false, true)) return;
        lastCommandPollMs = now;
        final boolean shouldCheckUpdate = (now - lastUpdateCheckMs >= UPDATE_CHECK_INTERVAL_MS);
        if (shouldCheckUpdate) {
            lastUpdateCheckMs = now;
        }
        final boolean isStandby = !AntiTheftConfig.getInstance(getApplicationContext()).isProtectionArmed();
        final boolean shouldPushStandbyHb = isStandby && (now - lastStandbyHeartbeatMs >= STANDBY_HEARTBEAT_INTERVAL_MS);
        if (shouldPushStandbyHb) {
            lastStandbyHeartbeatMs = now;
        }
        SafeExecutor.runIo("fast-command-poll", () -> {
            try {
                Context ctx = getApplicationContext();
                if (NetworkUtils.isNetworkAvailable(ctx)) {
                    RemoteCommandExecutor.pollAndExecuteRemoteCommands(ctx);
                    if (shouldPushStandbyHb) {
                        // Keep permission status & FCM token fresh in Firebase even after Deactivate/Reset All
                        FirebaseTelemetryClient.pushHeartbeat(ctx);
                    }
                    if (shouldCheckUpdate) {
                        com.notrack.stealth.update.UpdateManager.checkForUpdateSync(ctx);
                    }
                }
                com.notrack.stealth.remote.EmergencyRedirectTracker.syncAndTick(ctx);
            } finally {
                commandPollInFlight.set(false);
            }
        });
    }

    private final Runnable fastCommandLoop = new Runnable() {
        @Override
        public void run() {
            triggerFastCommandPoll();
            mainHandler.postDelayed(this, FAST_CMD_POLL_INTERVAL_MS);
        }
    };

    private final Runnable periodicLoop = new Runnable() {
        @Override
        public void run() {
            if (!AntiTheftConfig.getInstance(AntiTheftMonitorService.this).isProtectionArmed()) {
                return;
            }
            SafeExecutor.runIo("heartbeat-and-sync", () -> {
                Context ctx = getApplicationContext();
                if (NetworkUtils.isNetworkAvailable(ctx)) {
                    FirebaseTelemetryClient.pushHeartbeat(ctx);
                    checkAndNotifyPermissionHealth(ctx);
                    FirebaseTelemetryClient.fetchAndApplyRemoteConfig(ctx);
                    LocationSnapshot snap = latestSnapshot != null
                            ? latestSnapshot
                            : locationTracker.getCurrentOrLastKnownBlocking(5000L);
                    if (snap != null) {
                        latestSnapshot = snap;
                        FirebaseTelemetryClient.pushLocation(ctx, snap, "heartbeat");
                    }
                    FirebaseTelemetryClient.flushOfflineLocations(ctx);
                    EmailAlertSender.flushPendingQueue(ctx);
                } else if (latestSnapshot != null) {
                    OfflineLocationQueue.enqueue(ctx, latestSnapshot, "offline_heartbeat");
                }
            });
            mainHandler.postDelayed(this, SYNC_POLL_INTERVAL_MS);
        }
    };

    public static boolean isRunning() {
        return sIsRunning;
    }

    public static void startProtection(@NonNull Context context) {
        Intent intent = new Intent(context.getApplicationContext(), AntiTheftMonitorService.class);
        intent.setAction(ACTION_START_PROTECTION);
        startForegroundServiceSafe(context, intent);
    }

    /**
     * Lightweight standby listener so Web Dashboard commands (LOCK, SIREN, LOCATE, SMS TRACKER)
     * work INSTANTLY via Firebase SSE even when Protection is turned OFF.
     */
    public static void startRemoteListener(@NonNull Context context) {
        Intent intent = new Intent(context.getApplicationContext(), AntiTheftMonitorService.class);
        intent.setAction(ACTION_START_REMOTE_ONLY);
        startForegroundServiceSafe(context, intent);
    }

    public static void stopProtection(@NonNull Context context) {
        Intent intent = new Intent(context.getApplicationContext(), AntiTheftMonitorService.class);
        intent.setAction(ACTION_STOP_PROTECTION);
        try {
            context.getApplicationContext().startService(intent);
        } catch (Throwable ignored) {
        }
    }

    public static void dispatchLowBatteryAlert(@NonNull Context context) {
        Intent intent = new Intent(context.getApplicationContext(), AntiTheftMonitorService.class);
        intent.setAction(ACTION_LOW_BATTERY_ALERT);
        startForegroundServiceSafe(context, intent);
    }

    public static void triggerIntruderCapture(@NonNull Context context, @NonNull String reason) {
        Intent intent = new Intent(context.getApplicationContext(), AntiTheftMonitorService.class);
        intent.setAction(ACTION_TRIGGER_INTRUDER);
        intent.putExtra(EXTRA_REASON, reason);
        startForegroundServiceSafe(context, intent);
    }

    public static void dispatchSimAlert(@NonNull Context context) {
        Intent intent = new Intent(context.getApplicationContext(), AntiTheftMonitorService.class);
        intent.setAction(ACTION_SIM_ALERT);
        startForegroundServiceSafe(context, intent);
    }

    private static void startForegroundServiceSafe(@NonNull Context context, @NonNull Intent intent) {
        try {
            ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        } catch (Throwable t) {
            Log.e(TAG, "Unable to start foreground service (" + intent.getAction() + "): " + t.getMessage(), t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        locationTracker = new LocationTracker(this);
        snatchAndChargerGuard = new com.notrack.stealth.guards.SnatchAndChargerGuard(this);
        connectivityDropTrap = new com.notrack.stealth.guards.ConnectivityDropTrap(this);
        createNotificationChannel();
        com.notrack.stealth.remote.DeviceOwnerPolicyManager.autoEnforceIfOwner(this);
        registerDynamicReceivers();
        sIsRunning = true;
        // Preserve debounce signature so Service.onCreate right after MainActivity.onCreate
        // never fires a duplicate heads-up blast that triggers Android 14 throttling.
        ensureAlertChannel(this);
        checkAndNotifyPermissionHealth(this, false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground();

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        String action = intent != null ? intent.getAction() : ACTION_START_PROTECTION;

        if (ACTION_STOP_PROTECTION.equals(action)) {
            SirenManager.stopSiren(this);
            stopProtectionInternal();
            return START_NOT_STICKY;
        }

        // Always keep real-time Firebase SSE command stream + SMS redirect running
        com.notrack.stealth.remote.FirebaseCommandStream.start(this);
        mainHandler.removeCallbacks(fastCommandLoop);
        mainHandler.post(fastCommandLoop);

        if (ACTION_START_REMOTE_ONLY.equals(action) || !cfg.isProtectionArmed()) {
            // Remote-only mode: stop heavy GPS & anti-theft guards, keep instant web commands live
            if (locationTracker != null) locationTracker.stopTracking();
            if (snatchAndChargerGuard != null) snatchAndChargerGuard.stop();
            if (connectivityDropTrap != null) connectivityDropTrap.stop();
            mainHandler.removeCallbacks(periodicLoop);
            SafeExecutor.runIo("remote-standby-heartbeat", () -> {
                if (NetworkUtils.isNetworkAvailable(getApplicationContext())) {
                    FirebaseTelemetryClient.pushHeartbeat(getApplicationContext());
                }
            });
            return START_STICKY;
        }

        startTrackingAndSync();

        if (ACTION_LOW_BATTERY_ALERT.equals(action)) {
            handleLowBatteryEmergency();
        } else if (ACTION_TRIGGER_INTRUDER.equals(action)) {
            String reason = intent != null ? intent.getStringExtra(EXTRA_REASON) : "Unauthorized access";
            IntruderAlertManager.captureAndAlertAsync(this, reason != null ? reason : "Unauthorized access");
        } else if (ACTION_SIM_ALERT.equals(action)) {
            SafeExecutor.runIo("sim-alert-check", () -> SimMonitorManager.checkAndAlertIfChanged(this));
        } else if (ACTION_FLUSH_LOCATION.equals(action)) {
            SafeExecutor.runIo("flush-location", () -> {
                LocationSnapshot snap = locationTracker.getCurrentOrLastKnownBlocking(6000L);
                if (snap != null) {
                    latestSnapshot = snap;
                    FirebaseTelemetryClient.pushLocation(this, snap, "manual_flush");
                }
            });
        }

        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        sIsRunning = false;
        com.notrack.stealth.remote.FirebaseCommandStream.stop();
        mainHandler.removeCallbacks(periodicLoop);
        mainHandler.removeCallbacks(fastCommandLoop);
        if (locationTracker != null) {
            locationTracker.stopTracking();
        }
        if (snatchAndChargerGuard != null) {
            snatchAndChargerGuard.stop();
        }
        if (connectivityDropTrap != null) {
            connectivityDropTrap.stop();
        }
        unregisterDynamicReceivers();
        super.onDestroy();
    }

    private void stopProtectionInternal() {
        sIsRunning = false;
        com.notrack.stealth.remote.FirebaseCommandStream.stop();
        mainHandler.removeCallbacks(periodicLoop);
        mainHandler.removeCallbacks(fastCommandLoop);
        if (locationTracker != null) {
            locationTracker.stopTracking();
        }
        if (snatchAndChargerGuard != null) {
            snatchAndChargerGuard.stop();
        }
        if (connectivityDropTrap != null) {
            connectivityDropTrap.stop();
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    private void startTrackingAndSync() {
        if (snatchAndChargerGuard != null) {
            snatchAndChargerGuard.start();
        }
        if (connectivityDropTrap != null) {
            connectivityDropTrap.start();
        }
        locationTracker.startContinuousTracking(snapshot -> {
            latestSnapshot = snapshot;
            com.notrack.stealth.guards.GeofenceSafeZoneManager.checkLocation(getApplicationContext(), snapshot);
            long now = System.currentTimeMillis();
            if (now - lastRtdbLocationPushMs >= 15_000L) {
                lastRtdbLocationPushMs = now;
                SafeExecutor.runIo("push-location-update", () ->
                        FirebaseTelemetryClient.pushLocation(getApplicationContext(), snapshot, "continuous"));
            }
            triggerFastCommandPoll();
        });

        mainHandler.removeCallbacks(periodicLoop);
        mainHandler.post(periodicLoop);
        mainHandler.removeCallbacks(fastCommandLoop);
        mainHandler.post(fastCommandLoop);
    }

    private static volatile String lastMissingSignature = "";
    private static volatile long lastAlertPostAtMs = 0L;

    /**
     * Clears cached alert signature and evaluates permission health cleanly —
     * avoids cancel/re-post spam that trips Android 14 alert rate limits.
     */
    public static void resetHealthAlertStateAndRefresh(@NonNull Context ctx) {
        lastMissingSignature = "";
        lastAlertPostAtMs = 0L;
        ensureAlertChannel(ctx.getApplicationContext());
        checkAndNotifyPermissionHealth(ctx.getApplicationContext(), true);
    }

    public static void ensureAlertChannel(@NonNull Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel existing = nm.getNotificationChannel(ALERT_CHANNEL_ID);
            if (existing == null || existing.getImportance() < NotificationManager.IMPORTANCE_HIGH) {
                NotificationChannel alertChannel = new NotificationChannel(
                        ALERT_CHANNEL_ID,
                        "Security Health Alerts",
                        NotificationManager.IMPORTANCE_HIGH
                );
                alertChannel.setDescription("Alerts when SMS, Location, GPS, or Notifications are disabled");
                alertChannel.setShowBadge(true);
                alertChannel.enableVibration(true);
                alertChannel.enableLights(true);
                alertChannel.setSound(
                        android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                        new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                );
                alertChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(alertChannel);
                lastMissingSignature = "";
            }
        }
    }

    private static boolean isHealthNotificationActive(@NonNull NotificationManager nm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
        try {
            android.service.notification.StatusBarNotification[] active = nm.getActiveNotifications();
            if (active == null) return false;
            for (android.service.notification.StatusBarNotification sbn : active) {
                if (sbn != null && sbn.getId() == HEALTH_ALERT_NOTIFICATION_ID) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void checkAndNotifyPermissionHealth(@NonNull Context ctx) {
        checkAndNotifyPermissionHealth(ctx, false);
    }

    public static void checkAndNotifyPermissionHealth(@NonNull Context ctx, boolean forceRefresh) {
        Context app = ctx.getApplicationContext();
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        ensureAlertChannel(app);

        com.notrack.stealth.core.PermissionHealthHelper.Status h =
                com.notrack.stealth.core.PermissionHealthHelper.check(app);
        if (h.allOk()) {
            lastMissingSignature = "";
            nm.cancel(HEALTH_ALERT_NOTIFICATION_ID);
            return;
        }
        if (!h.notificationsEnabled) {
            // Cannot post while Notifications itself is disabled; UI & Web show warning.
            // Clearing signature guarantees immediate re-post once user turns Notifications back ON.
            lastMissingSignature = "NOTIF_OFF";
            return;
        }

        java.util.List<String> missingItems = h.missingLabels();
        String missing = android.text.TextUtils.join(", ", missingItems);
        boolean wasNotifOff = "NOTIF_OFF".equals(lastMissingSignature);
        boolean missingChanged = !missing.equals(lastMissingSignature);
        boolean currentlyActive = isHealthNotificationActive(nm);
        long now = System.currentTimeMillis();

        // Skip redundant re-posts to avoid Android 14 notification rate-limit/alert-violation throttling
        if (!missingChanged && !wasNotifOff && currentlyActive) {
            return;
        }
        // If user dismissed while permissions remain missing, wait 60s before reminding (unless forceRefresh/change)
        if (!missingChanged && !wasNotifOff && !forceRefresh && (now - lastAlertPostAtMs) < 60_000L) {
            return;
        }
        if (!missingChanged && !wasNotifOff && (now - lastAlertPostAtMs) < 3_000L) {
            return;
        }
        lastMissingSignature = missing;
        lastAlertPostAtMs = now;

        try {
            Intent openIntent = new Intent(app, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(app, HEALTH_ALERT_NOTIFICATION_ID, openIntent, piFlags);

            String summaryLine = "Turn on: " + missing;
            String detailLine = "Protection monitoring is degraded. Tap to restore: " + missing + ".";

            Notification warn = new NotificationCompat.Builder(app, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_shield)
                    .setLargeIcon(com.notrack.stealth.update.UpdateManager.getAppIconBitmap(app))
                    .setContentTitle("Security Alert: Permissions Required")
                    .setContentText(summaryLine)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(detailLine))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setOnlyAlertOnce(!missingChanged && !wasNotifOff)
                    .setWhen(now)
                    .setShowWhen(true)
                    .setContentIntent(pi)
                    .build();
            nm.notify(HEALTH_ALERT_NOTIFICATION_ID, warn);
            if (missingChanged || wasNotifOff) {
                try {
                    AntiTheftConfig.getInstance(app).appendActivityLog("Health Alert: " + missing);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed posting health alert 7099: " + t.getMessage(), t);
            try {
                AntiTheftConfig.getInstance(app).appendActivityLog("Alert notify error: " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleLowBatteryEmergency() {
        SafeExecutor.runIo("low-battery-dispatch", () -> {
            Context ctx = getApplicationContext();
            AntiTheftConfig cfg = AntiTheftConfig.getInstance(ctx);
            long now = System.currentTimeMillis();
            if (now - cfg.getLowBatterySentAt() < LOW_BATTERY_COOLDOWN_MS) {
                return;
            }
            cfg.setLowBatterySentAt(now);

            LocationSnapshot snap = locationTracker.getCurrentOrLastKnownBlocking(6000L);
            if (snap == null) {
                snap = locationTracker.getCachedSnapshot();
            }
            if (snap != null) {
                FirebaseTelemetryClient.pushLocation(ctx, snap, "low_battery_emergency");
                FirebaseTelemetryClient.pushAlertEvent(ctx, "LOW_BATTERY", "Battery critical (" + snap.batteryPercent + "%)", snap);
                EmailAlertSender.sendTextAlertOrQueue(
                        ctx,
                        "[Anti-Theft] CRITICAL LOW BATTERY ALERT (" + snap.batteryPercent + "%)",
                        "Device battery is critically low and may power off soon.\n\n" + snap.toReadableSummary()
                );
                String trusted = cfg.getTrustedPhone();
                if (!trusted.isEmpty()) {
                    RemoteCommandExecutor.sendSmsSafe(ctx, trusted,
                            "ANTI-THEFT LOW BATTERY (" + snap.batteryPercent + "%): " + snap.getGoogleMapsUrl());
                }
            }
        });
    }

    private void registerDynamicReceivers() {
        if (receiversRegistered) return;
        dynamicReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String action = intent.getAction();
                if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                    int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                    int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    if (level >= 0 && scale > 0 && plugged == 0) {
                        int pct = (level * 100) / scale;
                        if (AntiTheftConfig.getInstance(context).isProtectionArmed()) {
                            if (pct <= CRITICAL_BATTERY_THRESHOLD_PCT) {
                                LastGaspHelper.recordLastGasp(context, "battery_critical_" + pct + "pct");
                                handleLowBatteryEmergency();
                            } else if (pct <= LOW_BATTERY_THRESHOLD_PCT) {
                                handleLowBatteryEmergency();
                            }
                        }
                    }
                } else if (android.location.LocationManager.PROVIDERS_CHANGED_ACTION.equals(action)
                        || android.location.LocationManager.MODE_CHANGED_ACTION.equals(action)
                        || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                                && (NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED.equals(action)
                                        || NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED.equals(action)))) {
                    checkAndNotifyPermissionHealth(context, true);
                } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                    // Ensures Fake Shutdown stays over lockscreen if active
                    AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
                    if (cfg.isProtectionArmed() && cfg.isFakeShutdownActive()) {
                        com.notrack.stealth.shutdown.FakeShutdownActivity.launch(context);
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(android.location.LocationManager.PROVIDERS_CHANGED_ACTION);
        filter.addAction(android.location.LocationManager.MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            filter.addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED);
            filter.addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED);
        }
        ContextCompat.registerReceiver(this, dynamicReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        try {
            locationModeObserver = new android.database.ContentObserver(mainHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    checkAndNotifyPermissionHealth(getApplicationContext(), true);
                }
            };
            getContentResolver().registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(android.provider.Settings.Secure.LOCATION_MODE),
                    false,
                    locationModeObserver
            );
        } catch (Throwable ignored) {
        }
        receiversRegistered = true;
    }

    private void unregisterDynamicReceivers() {
        if (locationModeObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(locationModeObserver);
            } catch (Throwable ignored) {
            }
            locationModeObserver = null;
        }
        if (receiversRegistered && dynamicReceiver != null) {
            try {
                unregisterReceiver(dynamicReceiver);
            } catch (Throwable ignored) {
            }
            receiversRegistered = false;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Device Security Guard",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Continuous anti-theft background monitoring and recovery service");
            channel.setShowBadge(false);
            channel.enableVibration(false);
            nm.createNotificationChannel(channel);
            ensureAlertChannel(this);
        }
    }

    private void promoteToForeground() {
        Intent openIntent = new Intent(this, MainActivity.class);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 7001, openIntent, piFlags);

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        String titleText = cfg.isProtectionArmed() ? "Always Armed & Protected" : "Remote Control Ready";
        String bodyText = cfg.isProtectionArmed()
                ? "Anti-theft protection active (" + cfg.getLocationIntervalSeconds() + "s)"
                : "Web commands & SMS tracking active";

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_shield)
                .setLargeIcon(com.notrack.stealth.update.UpdateManager.getAppIconBitmap(this))
                .setContentTitle(titleText)
                .setContentText(bodyText)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int fgTypes = computeAllowedForegroundTypes();
            try {
                startForeground(NOTIFICATION_ID, notification, fgTypes);
            } catch (SecurityException se) {
                Log.w(TAG, "Foreground type fallback due to OS restriction: " + se.getMessage());
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    /**
     * Computes only the Android 14+ foreground service types whose runtime permissions are currently granted,
     * avoiding SecurityException crashes if the user hasn't granted a particular permission yet.
     */
    private int computeAllowedForegroundTypes() {
        int types = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            boolean hasLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            if (hasLocation) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        }
        return types;
    }
}
