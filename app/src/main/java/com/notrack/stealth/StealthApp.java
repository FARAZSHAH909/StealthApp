package com.notrack.stealth;

import android.app.Application;
import android.util.Log;

import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

/**
 * Clean Application initializer for the `anti-theft-base` branch.
 * Only schedules background OTA update checks and notifications.
 */
public class StealthApp extends Application {

    private static final String TAG = "AntiTheftBaseApp";

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "Initializing clean Anti-Theft Base (OTA Update module only)");
        UpdateCheckWorker.schedulePeriodic(this);
        UpdateManager.checkForUpdateAsync(this);
    }
}
