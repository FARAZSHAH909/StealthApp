package com.notrack.stealth.remote;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.UserManager;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;

/**
 * Free, no-root Device Owner (MDM) hardening controller.
 *
 * Once provisioned once via ADB (no root, no paid license):
 *   adb shell dpm set-device-owner com.notrack.stealth.antitheft/com.notrack.stealth.remote.AntiTheftDeviceAdminReceiver
 *
 * Enforces OS-level anti-tamper policies:
 *   - DISALLOW_FACTORY_RESET (blocks Settings reset)
 *   - DISALLOW_SAFE_BOOT (blocks Safe Mode bypass)
 *   - DISALLOW_DEBUGGING_FEATURES (blocks USB/ADB cable tampering)
 *   - DISALLOW_USB_FILE_TRANSFER (blocks MTP cable data extraction)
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

    public static boolean applyHardeningPolicies(@NonNull Context context) {
        if (!isDeviceOwner(context)) {
            return false;
        }
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = AntiTheftDeviceAdminReceiver.getComponentName(context);
            if (dpm == null) return false;

            dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET);
            dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT);
            dpm.addUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
            dpm.addUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                dpm.setUninstallBlocked(admin, context.getPackageName(), true);
            }

            AntiTheftConfig.getInstance(context).appendActivityLog(
                    "Device Owner hardening enabled (Reset/Uninstall/SafeBoot/USB blocked)");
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

            dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET);
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT);
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                dpm.setUninstallBlocked(admin, context.getPackageName(), false);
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
    public static String getAdbProvisionCommand(@NonNull Context context) {
        return "adb shell dpm set-device-owner "
                + context.getPackageName()
                + "/" + AntiTheftDeviceAdminReceiver.class.getName();
    }
}
