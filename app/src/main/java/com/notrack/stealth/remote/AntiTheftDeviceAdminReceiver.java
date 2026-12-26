package com.notrack.stealth.remote;

import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.UserHandle;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.location.AntiTheftMonitorService;

/**
 * Device Administrator receiver providing:
 *  - Immediate silent intruder evidence capture on system lockscreen password failures
 *  - Remote instant device lock (DevicePolicyManager.lockNow)
 *  - Remote factory data wipe when explicitly enabled by the owner
 */
public class AntiTheftDeviceAdminReceiver extends DeviceAdminReceiver {

    private static final String TAG = "AntiTheftDeviceAdmin";
    private static final String PREFS_PWD = "at_pwd_attempts_v1";
    private static final String KEY_FAIL_COUNT = "fail_count";
    private static final String KEY_FIRST_FAIL_MS = "first_fail_ms";
    private static final int INTRUDER_TRIGGER_THRESHOLD = 3; // Wait for 3 wrong attempts before photo/SMS alert
    private static final long FAIL_WINDOW_MS = 2 * 60_000L; // Reset count after 2 minutes of calm

    @NonNull
    public static ComponentName getComponentName(@NonNull Context context) {
        return new ComponentName(context.getApplicationContext(), AntiTheftDeviceAdminReceiver.class);
    }

    public static boolean isAdminActive(@NonNull Context context) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isAdminActive(getComponentName(context));
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean lockDevice(@NonNull Context context) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null && dpm.isAdminActive(getComponentName(context))) {
                dpm.lockNow();
                Log.i(TAG, "Device locked via DevicePolicyManager");
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "lockDevice failed: " + t.getMessage());
        }
        return false;
    }

    public static boolean wipeDeviceIfAuthorized(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isRemoteWipeEnabled()) {
            Log.w(TAG, "Remote wipe blocked: disabled in settings");
            return false;
        }
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null && dpm.isAdminActive(getComponentName(context))) {
                Log.w(TAG, "Executing authorized remote factory wipe");
                dpm.wipeData(0);
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "wipeDevice failed: " + t.getMessage());
        }
        return false;
    }

    @Override
    public void onEnabled(@NonNull Context context, @NonNull Intent intent) {
        super.onEnabled(context, intent);
        Log.i(TAG, "Device Admin enabled");
        if (AntiTheftConfig.getInstance(context).isProtectionArmed()) {
            DeviceOwnerPolicyManager.applyHardeningPolicies(context);
        }
    }

    @Override
    public void onDisabled(@NonNull Context context, @NonNull Intent intent) {
        super.onDisabled(context, intent);
        Log.w(TAG, "Device Admin disabled");
    }

    @Override
    public void onPasswordFailed(@NonNull Context context, @NonNull Intent intent, @NonNull UserHandle user) {
        super.onPasswordFailed(context, intent, user);
        handleLockscreenPasswordFailure(context);
    }

    @Override
    public void onPasswordFailed(@NonNull Context context, @NonNull Intent intent) {
        super.onPasswordFailed(context, intent);
        handleLockscreenPasswordFailure(context);
    }

    @Override
    public void onPasswordSucceeded(@NonNull Context context, @NonNull Intent intent, @NonNull UserHandle user) {
        super.onPasswordSucceeded(context, intent, user);
        resetPasswordFailureCount(context);
    }

    @Override
    public void onPasswordSucceeded(@NonNull Context context, @NonNull Intent intent) {
        super.onPasswordSucceeded(context, intent);
        resetPasswordFailureCount(context);
    }

    private void resetPasswordFailureCount(@NonNull Context context) {
        context.getApplicationContext()
                .getSharedPreferences(PREFS_PWD, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_FAIL_COUNT, 0)
                .putLong(KEY_FIRST_FAIL_MS, 0L)
                .apply();
    }

    private void handleLockscreenPasswordFailure(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isProtectionArmed()) return;
        android.content.SharedPreferences p = context.getApplicationContext()
                .getSharedPreferences(PREFS_PWD, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long firstFail = p.getLong(KEY_FIRST_FAIL_MS, 0L);
        int count = p.getInt(KEY_FAIL_COUNT, 0);
        if (firstFail == 0L || now - firstFail > FAIL_WINDOW_MS) {
            firstFail = now;
            count = 0;
        }
        count++;
        if (count >= INTRUDER_TRIGGER_THRESHOLD) {
            p.edit().putInt(KEY_FAIL_COUNT, 0).putLong(KEY_FIRST_FAIL_MS, 0L).apply();
            Log.w(TAG, "Lockscreen failed " + count + " times — triggering intruder capture");
            AntiTheftMonitorService.triggerIntruderCapture(
                    context, "System Lockscreen Wrong Password (" + count + " attempts)");
        } else {
            p.edit().putInt(KEY_FAIL_COUNT, count).putLong(KEY_FIRST_FAIL_MS, firstFail).apply();
            Log.i(TAG, "Lockscreen wrong attempt " + count + "/" + INTRUDER_TRIGGER_THRESHOLD + " (waiting)");
        }
    }
}
