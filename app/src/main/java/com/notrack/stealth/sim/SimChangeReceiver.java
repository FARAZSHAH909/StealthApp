package com.notrack.stealth.sim;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.location.AntiTheftMonitorService;

/**
 * Listens for Android SIM state transitions (ABSENT / LOADED / READY) and triggers
 * immediate SIM change verification and alerting.
 */
public class SimChangeReceiver extends BroadcastReceiver {

    private static final String TAG = "SimChangeReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!"android.telephony.action.SIM_STATE_CHANGED".equals(intent.getAction())) return;

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isProtectionArmed()) return;

        String stateExtra = intent.getStringExtra("ss");
        Log.i(TAG, "SIM_STATE_CHANGED received: ss=" + stateExtra);
        if ("ABSENT".equals(stateExtra) || "LOADED".equals(stateExtra) || "READY".equals(stateExtra)) {
            AntiTheftMonitorService.dispatchSimAlert(context);
        }
    }
}
