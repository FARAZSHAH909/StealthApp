package com.notrack.stealth;

import android.app.Application;
import android.util.Log;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.AntiTheftWatchdogWorker;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

/**
 * Application initializer for the `anti-theft-base` branch.
 * Initializes both the isolated OTA update pipeline and Anti-Theft Guard resilience services.
 */
public class StealthApp extends Application {

    private static final String TAG = "AntiTheftBaseApp";

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "Initializing Anti-Theft Guard + OTA Update module");

        // Always ensure high-priority alert & FCM default channel exists on process start
        AntiTheftMonitorService.ensureAlertChannel(this);

        // Existing OTA pipeline
        UpdateCheckWorker.schedulePeriodic(this);
        UpdateManager.checkForUpdateAsync(this);

        // Keep FCM token & topic subscribed even when UI isn't opened
        com.notrack.stealth.remote.StealthFcmService.syncTokenAsync(this);

        // Anti-Theft self-healing watchdog & service resume
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (cfg.isProtectionArmed()) {
            AntiTheftWatchdogWorker.schedulePeriodic(this);
            AntiTheftMonitorService.startProtection(this);
        }
    }
}
