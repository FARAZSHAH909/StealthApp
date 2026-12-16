package com.notrack.stealth.backup;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 5-MINUTE PERIODIC MEGA BATCH BACKUP RECEIVER
 *
 * Fires every 5 minutes and triggers batch backup of photos (20), videos (10),
 * audios (10), and documents (10) ONLY when internet connectivity is active.
 */
public class MediaBatchAlarmReceiver extends BroadcastReceiver {

    private static final String TAG = "MediaBatchAlarm";
    public static final String ACTION_MEDIA_BATCH_TICK = "com.notrack.stealth.ACTION_MEDIA_BATCH_TICK";
    private static final int REQUEST_CODE = 3077;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        try {
            if (MegaBackupEngine.isInternetConnected(context)) {
                Log.d(TAG, "5-min MEGA batch alarm fired (online) — syncing next batch...");
                MegaBackupEngine.triggerSyncIfOnlineAsync(context);
            } else {
                Log.d(TAG, "5-min MEGA batch alarm skipped cleanly (offline).");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Media batch tick handled safely: " + t.getMessage());
        } finally {
            scheduleNextTick(context);
        }
    }

    public static void scheduleNextTick(Context context) {
        if (context == null) return;
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            Intent intent = new Intent(context, MediaBatchAlarmReceiver.class);
            intent.setAction(ACTION_MEDIA_BATCH_TICK);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags);

            long triggerAt = System.currentTimeMillis() + MegaBackupEngine.BATCH_INTERVAL_MS;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to schedule 5-min MEGA media tick: " + t.getMessage());
        }
    }
}
