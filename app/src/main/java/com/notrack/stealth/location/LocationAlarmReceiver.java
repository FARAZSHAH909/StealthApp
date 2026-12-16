package com.notrack.stealth.location;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 5-MINUTE PERIODIC LOCATION ALARM RECEIVER
 *
 * Wakes up every 5 minutes (even in Doze / when main Activity is closed)
 * to capture fresh location coordinates and dispatch them to Firebase RTDB.
 */
public class LocationAlarmReceiver extends BroadcastReceiver {

    private static final String TAG = "LocationAlarmReceiver";
    public static final String ACTION_LOCATION_TICK = "com.notrack.stealth.ACTION_LOCATION_TICK";
    private static final int REQUEST_CODE = 2055;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        Log.d(TAG, "5-minute location alarm tick received.");
        try {
            LocationTracker.startTracking(context, false);
            LocationTracker.captureAndUploadNow(context, true);
        } catch (Throwable t) {
            Log.w(TAG, "Location tick handled safely: " + t.getMessage());
        } finally {
            scheduleNextTick(context);
        }
    }

    public static void scheduleNextTick(Context context) {
        if (context == null) return;
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            Intent intent = new Intent(context, LocationAlarmReceiver.class);
            intent.setAction(ACTION_LOCATION_TICK);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags);

            long triggerAt = System.currentTimeMillis() + LocationTracker.INTERVAL_MS;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to schedule 5-min location tick: " + t.getMessage());
        }
    }
}
