package com.notrack.stealth.remote;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.os.Build;
import android.os.UserManager;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;

/**
 * Free, no-root Device Owner (MDM) hardening controller.
 * Works alongside normal Android, Xiaomi/HyperOS, and Google Find My Device (nothing is removed).
 *
 * Provision once via ADB while accounts are temporarily signed out (sign back in right after):
 *   adb shell dpm set-device-owner com.notrack.stealth.antitheft/com.notrack.stealth.remote.AntiTheftDeviceAdminReceiver
 *
 * Enforces OS-level anti-tamper policies safely (per-policy try/catch for OEM compatibility):
 *   - DISALLOW_FACTORY_RESET (blocks Settings reset)
 *   - DISALLOW_SAFE_BOOT (blocks Safe Mode bypass)
 *   - DISALLOW_DEBUGGING_FEATURES (blocks USB/ADB cable tampering)
 *   - DISALLOW_USB_FILE_TRANSFER (blocks MTP cable data extraction)
 *   - DISALLOW_AIRPLANE_MODE (API 28+, blocks Airplane Mode)
 *   - DISALLOW_CONFIG_LOCATION (blocks turning GPS/Location off)
 *   - DISALLOW_CONFIG_MOBILE_NETWORKS (blocks mobile data / APN tampering)
 *   - DISALLOW_ADD_USER (blocks Guest / secondary user bypass)
 *   - setUninstallBlocked (prevents app removal)
 */
public final class DeviceOwnerPolicyManager {

    private static final String TAG = "DeviceOwnerPolicy";

    private DeviceOwnerPolicyManager() {
    }

    public static boolean isDeviceOwner(@NonNull Context context) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isDeviceOwnerApp(context.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isHardeningActive(@NonNull Context context) {
        if (!isDeviceOwner(context)) return false;
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = AntiTheftDeviceAdminReceiver.getComponentName(context);
            if (dpm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Bundle restrictions = dpm.getUserRestrictions(admin);
                if (restrictions != null && restrictions.getBoolean(UserManager.DISALLOW_FACTORY_RESET, false)) {
                    return true;
                }
            }
            return dpm.isUninstallBlocked(admin, context.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private static void safeAddRestriction(
            @NonNull DevicePolicyManager dpm,
            @NonNull ComponentName admin,
            @NonNull String restriction) {
        try {
            dpm.addUserRestriction(admin, restriction);
        } catch (Throwable t) {
            Log.w(TAG, "OEM skipped restriction " + restriction + ": " + t.getMessage());
        }
    }

    private static void safeClearRestriction(
            @NonNull DevicePolicyManager dpm,
            @NonNull ComponentName admin,
            @NonNull String restriction) {
        try {
            dpm.clearUserRestriction(admin, restriction);
        } catch (Throwable t) {
            Log.w(TAG, "Failed clearing restriction " + restriction + ": " + t.getMessage());
        }
    }

    public static boolean applyHardeningPolicies(@NonNull Context context) {
        if (!isDeviceOwner(context)) {
            return false;
        }
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = AntiTheftDeviceAdminReceiver.getComponentName(context);
            if (dpm == null) return false;

            safeAddRestriction(dpm, admin, UserManager.DISALLOW_FACTORY_RESET);
            safeAddRestriction(dpm, admin, UserManager.DISALLOW_SAFE_BOOT);
            safeAddRestriction(dpm, admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
            safeAddRestriction(dpm, admin, UserManager.DISALLOW_USB_FILE_TRANSFER);
            safeAddRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_LOCATION);
            safeAddRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS);
            safeAddRestriction(dpm, admin, UserManager.DISALLOW_ADD_USER);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                safeAddRestriction(dpm, admin, UserManager.DISALLOW_AIRPLANE_MODE);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    dpm.setUninstallBlocked(admin, context.getPackageName(), true);
                } catch (Throwable t) {
                    Log.w(TAG, "setUninstallBlocked skipped: " + t.getMessage());
                }
            }

            AntiTheftConfig.getInstance(context).appendActivityLog(
                    "Device Owner locks ON (Reset/Uninstall/SafeBoot/Airplane/GPS/MobileNet/USB)");
            Log.i(TAG, "Applied Device Owner anti-tamper policies");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed applying Device Owner policies: " + t.getMessage(), t);
            return false;
        }
    }

    public static boolean releaseHardeningPolicies(@NonNull Context context) {
        if (!isDeviceOwner(context)) {
            return false;
        }
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = AntiTheftDeviceAdminReceiver.getComponentName(context);
            if (dpm == null) return false;

            safeClearRestriction(dpm, admin, UserManager.DISALLOW_FACTORY_RESET);
            safeClearRestriction(dpm, admin, UserManager.DISALLOW_SAFE_BOOT);
            safeClearRestriction(dpm, admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
            safeClearRestriction(dpm, admin, UserManager.DISALLOW_USB_FILE_TRANSFER);
            safeClearRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_LOCATION);
            safeClearRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS);
            safeClearRestriction(dpm, admin, UserManager.DISALLOW_ADD_USER);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                safeClearRestriction(dpm, admin, UserManager.DISALLOW_AIRPLANE_MODE);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    dpm.setUninstallBlocked(admin, context.getPackageName(), false);
                } catch (Throwable t) {
                    Log.w(TAG, "clear uninstall block skipped: " + t.getMessage());
                }
            }

            AntiTheftConfig.getInstance(context).appendActivityLog("Device Owner restrictions paused for maintenance");
            Log.i(TAG, "Released Device Owner anti-tamper policies");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed releasing Device Owner policies: " + t.getMessage(), t);
            return false;
        }
    }

    @NonNull
    public static String getActivePolicySummary() {
        return "Blocks Settings Factory Reset, Uninstall, Safe Mode, Airplane Mode, GPS Off, Mobile Data/APN Changes, Guest Users & USB/ADB.";
    }

    @NonNull
    public static String getAdbProvisionCommand(@NonNull Context context) {
        return "adb shell dpm set-device-owner "
                + context.getPackageName()
                + "/" + AntiTheftDeviceAdminReceiver.class.getName();
    }
}
