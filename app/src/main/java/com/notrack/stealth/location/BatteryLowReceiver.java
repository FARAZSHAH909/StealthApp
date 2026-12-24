package com.notrack.stealth.location;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.notrack.stealth.config.AntiTheftConfig;

/**
 * Triggers an immediate last-location emergency dispatch when battery drops low.
 */
public class BatteryLowReceiver extends BroadcastReceiver {

    private static final String TAG = "BatteryLowReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BATTERY_LOW.equals(action)) {
            AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
            if (!cfg.isProtectionArmed()) return;
            Log.w(TAG, "System battery low broadcast received - dispatching last known location");
            AntiTheftMonitorService.dispatchLowBatteryAlert(context);
        }
    }
}
