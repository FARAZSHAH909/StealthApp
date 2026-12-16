package com.notrack.stealth.location;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.notrack.stealth.R;

/**
 * FOREGROUND LOCATION KEEP-ALIVE SERVICE
 *
 * Ensures uninterrupted 5-minute GPS/Network updates and Firebase WebSocket streaming
 * even when the user closes the UI activity from recents.
 */
public class LocationForegroundService extends Service {

    private static final String TAG = "LocationFgService";
    private static final String CHANNEL_ID = "safety_location_core";
    private static final int NOTIFICATION_ID = 4409;

    @Override
    public void onCreate() {
        super.onCreate();
        promoteToForegroundSafely();
        LocationTracker.startTracking(this, false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForegroundSafely();
        LocationTracker.startTracking(this, false);
        return START_STICKY;
    }

    private void promoteToForegroundSafely() {
        try {
            if (!LocationTracker.hasLocationPermission(this)) {
                stopSelf();
                return;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) {
                    NotificationChannel channel = new NotificationChannel(
                            CHANNEL_ID,
                            "System Safety Location Core",
                            NotificationManager.IMPORTANCE_MIN
                    );
                    channel.setShowBadge(false);
                    nm.createNotificationChannel(channel);
                }
            }

            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Android System Safety Core")
                    .setContentText("Background safety protection active")
                    .setSmallIcon(R.drawable.ic_shield_safety)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .setOngoing(true)
                    .setSilent(true)
                    .build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Foreground service promotion skipped safely: " + t.getMessage());
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try {
            LocationAlarmReceiver.scheduleNextTick(getApplicationContext());
        } catch (Throwable ignored) {}
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
