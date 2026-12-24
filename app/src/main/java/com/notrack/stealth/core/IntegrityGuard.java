package com.notrack.stealth.core;

import android.content.Context;
import android.os.Build;
import android.os.Debug;

import androidx.annotation.NonNull;

import java.io.File;

/**
 * Lightweight runtime integrity check detecting root indicators, test-keys firmware,
 * and active debugger attachment.
 */
public final class IntegrityGuard {

    private static final String[] SU_PATHS = {
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/su/bin/su"
    };

    private IntegrityGuard() {
    }

    public static boolean isDeviceRooted() {
        String tags = Build.TAGS;
        if (tags != null && tags.contains("test-keys")) {
            return true;
        }
        for (String path : SU_PATHS) {
            try {
                if (new File(path).exists()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static boolean isDebuggerAttached() {
        try {
            return Debug.isDebuggerConnected() || Debug.waitingForDebugger();
        } catch (Throwable t) {
            return false;
        }
    }

    @NonNull
    public static String getIntegritySummary(@NonNull Context context) {
        boolean rooted = isDeviceRooted();
        boolean dbg = isDebuggerAttached();
        if (!rooted && !dbg) {
            return "VERIFIED (Clean)";
        }
        StringBuilder sb = new StringBuilder("WARNING:");
        if (rooted) sb.append(" ROOT_INDICATORS");
        if (dbg) sb.append(" DEBUGGER_ATTACHED");
        return sb.toString();
    }
}
