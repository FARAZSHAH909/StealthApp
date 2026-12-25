package com.notrack.stealth.remote;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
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
 * Automatically enforces selected anti-reset & anti-tamper policies whenever the app is
 * Device Owner (never silently left at "none"), with per-policy toggles inside Settings.
 */
public final class DeviceOwnerPolicyManager {

    private static final String TAG = "DeviceOwnerPolicy";
    private static final String PREFS = "at_device_owner_v1";

    public static final String POL_FACTORY_RESET = "pol_factory_reset";
    public static final String POL_NETWORK_RESET = "pol_network_reset";
    public static final String POL_UNINSTALL = "pol_uninstall";
    public static final String POL_SAFE_BOOT = "pol_safe_boot";
    public static final String POL_AIRPLANE = "pol_airplane";
    public static final String POL_LOCATION = "pol_location";
    public static final String POL_MOBILE_NET = "pol_mobile_net";
    public static final String POL_ADD_USER = "pol_add_user";
    public static final String POL_APPS_CONTROL = "pol_apps_control";
    public static final String POL_USB_ADB = "pol_usb_adb";

    private static final String KEY_AUTO_APPLIED = "auto_enforced_once";

    private DeviceOwnerPolicyManager() {
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isPolicyEnabled(@NonNull Context context, @NonNull String key) {
        // Safe core anti-reset policies default ON once Device Owner is active.
        // USB/ADB & Apps Control default OFF so user doesn't lock out maintenance/ADB by surprise.
        boolean defaultOn = !POL_USB_ADB.equals(key) && !POL_APPS_CONTROL.equals(key);
        return prefs(context).getBoolean(key, defaultOn);
    }

    public static boolean setPolicyEnabled(@NonNull Context context, @NonNull String key, boolean enabled) {
        prefs(context).edit().putBoolean(key, enabled).apply();
        if (!isDeviceOwner(context)) return false;
        applyConfiguredPolicies(context);
        return true;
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

    public static boolean isSystemRestrictionActive(@NonNull Context context, @NonNull String key) {
        if (!isDeviceOwner(context)) return false;
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = AntiTheftDeviceAdminReceiver.getComponentName(context);
            if (dpm == null) return false;
            if (POL_UNINSTALL.equals(key)) {
                return dpm.isUninstallBlocked(admin, context.getPackageName());
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Bundle r = dpm.getUserRestrictions(admin);
                if (r == null) return false;
                switch (key) {
                    case POL_FACTORY_RESET: return r.getBoolean(UserManager.DISALLOW_FACTORY_RESET, false);
                    case POL_NETWORK_RESET:
                        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                                && r.getBoolean(UserManager.DISALLOW_NETWORK_RESET, false);
                    case POL_SAFE_BOOT: return r.getBoolean(UserManager.DISALLOW_SAFE_BOOT, false);
                    case POL_AIRPLANE:
                        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                                && r.getBoolean(UserManager.DISALLOW_AIRPLANE_MODE, false);
                    case POL_LOCATION: return r.getBoolean(UserManager.DISALLOW_CONFIG_LOCATION, false);
                    case POL_MOBILE_NET: return r.getBoolean(UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS, false);
                    case POL_ADD_USER: return r.getBoolean(UserManager.DISALLOW_ADD_USER, false);
                    case POL_APPS_CONTROL: return r.getBoolean(UserManager.DISALLOW_APPS_CONTROL, false);
                    case POL_USB_ADB: return r.getBoolean(UserManager.DISALLOW_DEBUGGING_FEATURES, false);
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void safeSetRestriction(
            @NonNull DevicePolicyManager dpm,
            @NonNull ComponentName admin,
            @NonNull String restriction,
            boolean enable) {
        try {
            if (enable) {
                dpm.addUserRestriction(admin, restriction);
            } else {
                dpm.clearUserRestriction(admin, restriction);
            }
        } catch (Throwable t) {
            Log.w(TAG, "OEM skipped restriction " + restriction + " (enable=" + enable + "): " + t.getMessage());
        }
    }

    /** Called automatically on app launch, service start & boot so Device Owner never sits at "none". */
    public static void autoEnforceIfOwner(@NonNull Context context) {
        if (!isDeviceOwner(context)) return;
        applyConfiguredPolicies(context);
        if (!prefs(context).getBoolean(KEY_AUTO_APPLIED, false)) {
            prefs(context).edit().putBoolean(KEY_AUTO_APPLIED, true).apply();
            AntiTheftConfig.getInstance(context).appendActivityLog(
                    "Device Owner auto-enforced Anti-Reset locks");
        }
    }

    /** Applies the exact per-policy selections configured in Settings. */
    public static boolean applyConfiguredPolicies(@NonNull Context context) {
        if (!isDeviceOwner(context)) return false;
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = AntiTheftDeviceAdminReceiver.getComponentName(context);
            if (dpm == null) return false;

            safeSetRestriction(dpm, admin, UserManager.DISALLOW_FACTORY_RESET, isPolicyEnabled(context, POL_FACTORY_RESET));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                safeSetRestriction(dpm, admin, UserManager.DISALLOW_NETWORK_RESET, isPolicyEnabled(context, POL_NETWORK_RESET));
            }
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_SAFE_BOOT, isPolicyEnabled(context, POL_SAFE_BOOT));
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_LOCATION, isPolicyEnabled(context, POL_LOCATION));
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS, isPolicyEnabled(context, POL_MOBILE_NET));
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_ADD_USER, isPolicyEnabled(context, POL_ADD_USER));
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_APPS_CONTROL, isPolicyEnabled(context, POL_APPS_CONTROL));
            boolean usbLock = isPolicyEnabled(context, POL_USB_ADB);
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_DEBUGGING_FEATURES, usbLock);
            safeSetRestriction(dpm, admin, UserManager.DISALLOW_USB_FILE_TRANSFER, usbLock);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                safeSetRestriction(dpm, admin, UserManager.DISALLOW_AIRPLANE_MODE, isPolicyEnabled(context, POL_AIRPLANE));
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    dpm.setUninstallBlocked(admin, context.getPackageName(), isPolicyEnabled(context, POL_UNINSTALL));
                } catch (Throwable t) {
                    Log.w(TAG, "setUninstallBlocked skipped: " + t.getMessage());
                }
            }
            Log.i(TAG, "Synchronized Device Owner anti-tamper policies");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed applying Device Owner policies: " + t.getMessage(), t);
            return false;
        }
    }

    /** Turns ALL anti-reset & anti-tamper locks ON (used by Master Arm or Enable All button). */
    public static boolean applyHardeningPolicies(@NonNull Context context) {
        if (!isDeviceOwner(context)) return false;
        prefs(context).edit()
                .putBoolean(POL_FACTORY_RESET, true)
                .putBoolean(POL_NETWORK_RESET, true)
                .putBoolean(POL_UNINSTALL, true)
                .putBoolean(POL_SAFE_BOOT, true)
                .putBoolean(POL_AIRPLANE, true)
                .putBoolean(POL_LOCATION, true)
                .putBoolean(POL_MOBILE_NET, true)
                .putBoolean(POL_ADD_USER, true)
                .apply();
        boolean ok = applyConfiguredPolicies(context);
        if (ok) {
            AntiTheftConfig.getInstance(context).appendActivityLog(
                    "Device Owner locks ON (FactoryReset/NetReset/Uninstall/SafeBoot/Airplane/GPS/MobileNet/Guest)");
        }
        return ok;
    }

    /** Pauses ALL anti-reset & anti-tamper restrictions (for owner maintenance / ADB). */
    public static boolean releaseHardeningPolicies(@NonNull Context context) {
        if (!isDeviceOwner(context)) return false;
        prefs(context).edit()
                .putBoolean(POL_FACTORY_RESET, false)
                .putBoolean(POL_NETWORK_RESET, false)
                .putBoolean(POL_UNINSTALL, false)
                .putBoolean(POL_SAFE_BOOT, false)
                .putBoolean(POL_AIRPLANE, false)
                .putBoolean(POL_LOCATION, false)
                .putBoolean(POL_MOBILE_NET, false)
                .putBoolean(POL_ADD_USER, false)
                .putBoolean(POL_APPS_CONTROL, false)
                .putBoolean(POL_USB_ADB, false)
                .apply();
        boolean ok = applyConfiguredPolicies(context);
        if (ok) {
            AntiTheftConfig.getInstance(context).appendActivityLog("Device Owner restrictions paused for maintenance");
        }
        return ok;
    }

    @NonNull
    public static String getActivePolicySummary() {
        return "Blocks Settings Factory Reset, Network Reset, Uninstall, Safe Mode, Airplane Mode, GPS Off, Mobile Data/APN Changes & Guest Users.";
    }

    @NonNull
    public static String getAdbProvisionCommand(@NonNull Context context) {
        return "adb shell dpm set-device-owner "
                + context.getPackageName()
                + "/" + AntiTheftDeviceAdminReceiver.class.getName();
    }
}
