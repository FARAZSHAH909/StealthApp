package com.notrack.stealth;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.AntiTheftWatchdogWorker;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.shutdown.FakeShutdownActivity;
import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

/**
 * Reschedules OTA update checks and immediately resumes Anti-Theft background tracking,
 * watchdog recovery, SIM monitoring, and Fake Shutdown lock state after device boot or package update.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "AntiTheftBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        Log.i(TAG, "Received action: " + action);

        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.notrack.stealth.ACTION_CHECK_UPDATE".equals(action)) {

            // 1. Preserve existing OTA update checks
            UpdateCheckWorker.schedulePeriodic(context);
            UpdateManager.checkForUpdateAsync(context);

            // 2. Always flush any saved Last-Gasp / offline snapshots after restart
            if (com.notrack.stealth.location.OfflineLocationQueue.hasPending(context)) {
                com.notrack.stealth.location.LastGaspSyncWorker.enqueue(context);
            }

            // 3. Always auto-enforce Device Owner anti-reset locks if provisioned
            com.notrack.stealth.remote.DeviceOwnerPolicyManager.autoEnforceIfOwner(context);

            // 4. Resume Anti-Theft Guard if armed, or lightweight remote command stream otherwise
            AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
            AntiTheftWatchdogWorker.schedulePeriodic(context);
            if (cfg.isProtectionArmed()) {
                AntiTheftMonitorService.startProtection(context);
                AntiTheftMonitorService.dispatchSimAlert(context);
                if (cfg.isFakeShutdownActive()) {
                    FakeShutdownActivity.launch(context);
                }
            } else {
                AntiTheftMonitorService.startRemoteListener(context);
            }
        }
    }
}
