package com.notrack.stealth.location;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.notrack.stealth.config.AntiTheftConfig;

/**
 * Captures a fast synchronous Last-Gasp snapshot on ACTION_SHUTDOWN / QUICKBOOT_POWEROFF
 * before Android powers off the device.
 */
public class LastGaspShutdownReceiver extends BroadcastReceiver {

    private static final String TAG = "LastGaspShutdown";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_SHUTDOWN.equals(action)
                || "android.intent.action.QUICKBOOT_POWEROFF".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWEROFF".equals(action)) {
            AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
            if (!cfg.isProtectionArmed() || !cfg.isLastGaspEnabled()) return;
            Log.w(TAG, "Shutdown detected — capturing Last-Gasp snapshot");
            LastGaspHelper.recordLastGasp(context, "shutdown_last_gasp");
        }
    }
}
