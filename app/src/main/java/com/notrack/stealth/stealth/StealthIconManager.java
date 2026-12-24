package com.notrack.stealth.stealth;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;

/**
 * Safely hides or restores the launcher app icon via an Android activity-alias.
 * When hidden, all background services continue running and the owner can reopen
 * the app from Settings -> Apps -> Anti-Theft Shield -> Open, or unhide via SMS:
 *   AT#<PIN>#UNHIDE
 */
public final class StealthIconManager {

    private static final String TAG = "StealthIconManager";
    private static final String ALIAS_CLASS_NAME = "com.notrack.stealth.LauncherAlias";

    private StealthIconManager() {
    }

    public static boolean isIconHidden(@NonNull Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            ComponentName alias = new ComponentName(context.getPackageName(), ALIAS_CLASS_NAME);
            int state = pm.getComponentEnabledSetting(alias);
            return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setIconHidden(@NonNull Context context, boolean hide) {
        try {
            PackageManager pm = context.getPackageManager();
            ComponentName alias = new ComponentName(context.getPackageName(), ALIAS_CLASS_NAME);
            int newState = hide
                    ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            pm.setComponentEnabledSetting(alias, newState, PackageManager.DONT_KILL_APP);
            AntiTheftConfig.getInstance(context).appendActivityLog(
                    hide ? "Launcher icon hidden (Stealth Mode ON)" : "Launcher icon restored");
            Log.i(TAG, "Launcher icon hidden=" + hide);
        } catch (Throwable t) {
            Log.e(TAG, "Failed updating launcher alias state: " + t.getMessage(), t);
        }
    }
}
