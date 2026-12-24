package com.notrack.stealth;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

/**
 * Reschedules OTA update checks after device boot or package update.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "AntiTheftBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        Log.i(TAG, "Received action: " + action);

        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || "com.notrack.stealth.ACTION_CHECK_UPDATE".equals(action)) {
            UpdateCheckWorker.schedulePeriodic(context);
            UpdateManager.checkForUpdateAsync(context);
        }
    }
}
