package com.notrack.stealth.core;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight health checker for the 3 critical anti-theft requirements:
 * Notifications, SMS (SEND + RECEIVE), and Location (runtime permission + device GPS toggle).
 */
public final class PermissionHealthHelper {

    public static final class Status {
        public final boolean notificationsEnabled;
        public final boolean smsGranted;
        public final boolean locationGranted;
        public final boolean gpsEnabled;

        public Status(boolean notificationsEnabled, boolean smsGranted, boolean locationGranted, boolean gpsEnabled) {
            this.notificationsEnabled = notificationsEnabled;
            this.smsGranted = smsGranted;
            this.locationGranted = locationGranted;
            this.gpsEnabled = gpsEnabled;
        }

        public boolean allOk() {
            return notificationsEnabled && smsGranted && locationGranted && gpsEnabled;
        }

        @NonNull
        public List<String> missingLabels() {
            List<String> list = new ArrayList<>();
            if (!notificationsEnabled) list.add("Notifications");
            if (!smsGranted) list.add("SMS");
            if (!locationGranted) list.add("Location Permission");
            if (!gpsEnabled) list.add("GPS / Location Service");
            return list;
        }
    }

    private PermissionHealthHelper() {
    }

    @NonNull
    public static Status check(@NonNull Context context) {
        Context app = context.getApplicationContext();

        boolean notifPermOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        boolean notifSysOk = false;
        try {
            notifSysOk = NotificationManagerCompat.from(app).areNotificationsEnabled();
            if (notifSysOk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.NotificationManager nm =
                        (android.app.NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    android.app.NotificationChannel ch = nm.getNotificationChannel(
                            com.notrack.stealth.location.AntiTheftMonitorService.ALERT_CHANNEL_ID);
                    if (ch != null && ch.getImportance() == android.app.NotificationManager.IMPORTANCE_NONE) {
                        notifSysOk = false;
                    }
                }
            }
        } catch (Throwable ignored) {
            notifSysOk = notifPermOk;
        }
        boolean notifOk = notifPermOk && notifSysOk;

        boolean smsOk = ContextCompat.checkSelfPermission(app, Manifest.permission.SEND_SMS)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(app, Manifest.permission.RECEIVE_SMS)
                == PackageManager.PERMISSION_GRANTED;

        boolean locOk = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;

        boolean gpsOk = false;
        try {
            LocationManager lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    gpsOk = lm.isLocationEnabled();
                } else {
                    gpsOk = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                            || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
                }
            }
        } catch (Throwable ignored) {
        }

        return new Status(notifOk, smsOk, locOk, gpsOk);
    }
}
