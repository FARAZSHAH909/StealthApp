package com.notrack.stealth.shutdown;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.notrack.stealth.config.AntiTheftConfig;

import java.util.List;
import java.util.Locale;

/**
 * Accessibility Guard that:
 *  1. Detects the system Power Off / Restart menu across Samsung One UI, Xiaomi MIUI/HyperOS,
 *     Pixel/AOSP, Oppo/Realme, and Vivo devices, dismissing it and launching FakeShutdownActivity.
 *  2. Blocks pulling down the Notification Shade / Quick Settings panel while the phone is locked
 *     so a thief cannot disable Mobile Data, Wi-Fi, Location, or enable Airplane Mode.
 */
public class PowerMenuAccessibilityService extends AccessibilityService {

    private static final String TAG = "PowerMenuGuard";
    private static volatile boolean sConnected = false;
    private static volatile PowerMenuAccessibilityService sInstance;
    private long lastTriggerMs = 0L;
    private long lastShadeDismissMs = 0L;

    private static final String[] POWER_CLASS_MARKERS = {
            "globalactions", "powermenu", "shutdown", "powerdialog", "reboot"
    };

    private static final String[] POWER_TEXT_KEYWORDS = {
            "Power off", "Shut down", "Slide to power off", "Tap to power off",
            "Restart", "Reboot", "Emergency mode"
    };

    private static final String[] QUICK_SETTINGS_KEYWORDS = {
            "Airplane mode", "Flight mode", "Mobile data", "Bluetooth", "Hotspot"
    };

    public static boolean isServiceConnected() {
        return sConnected;
    }

    public static boolean disableSelfIfConnected() {
        PowerMenuAccessibilityService svc = sInstance;
        if (svc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                svc.disableSelf();
                sConnected = false;
                sInstance = null;
                Log.i(TAG, "PowerMenuAccessibilityService disabled via master reset");
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "disableSelf failed: " + t.getMessage());
            }
        }
        return false;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sConnected = true;
        sInstance = this;
        Log.i(TAG, "PowerMenuAccessibilityService connected");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        sConnected = false;
        sInstance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (!cfg.isProtectionArmed()) {
            return;
        }

        // Fast-path: while Fake Shutdown is active, block Home / Recents / Settings / other apps immediately!
        if (cfg.isFakeShutdownActive()) {
            if (!FakeShutdownActivity.sAwaitingUnlock) {
                CharSequence activePkg = event.getPackageName();
                if (activePkg != null) {
                    String p = activePkg.toString();
                    if (!p.equals(getPackageName())
                            && !p.contains("keyguard")
                            && !p.contains("lockscreen")
                            && !p.equals("com.android.systemui")) {
                        long now = System.currentTimeMillis();
                        if (now - lastTriggerMs > 250L) {
                            lastTriggerMs = now;
                            FakeShutdownActivity.launch(this);
                        }
                    } else if (p.equals("com.android.systemui")) {
                        // Collapse notification shade / quick settings immediately if pulled down
                        performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
                    }
                }
            }
            return;
        }

        if (!cfg.isFakeShutdownEnabled()) {
            return;
        }

        CharSequence pkg = event.getPackageName();
        if (pkg == null) return;
        String pkgStr = pkg.toString().toLowerCase(Locale.US);
        boolean isSystemPackage = pkgStr.contains("systemui")
                || pkgStr.equals("android")
                || pkgStr.contains("poweroff")
                || pkgStr.contains("globalactions");
        if (!isSystemPackage) {
            return;
        }

        // Only inspect actual window openings (prevents random triggers during normal app use)
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }

        // Fast-path: check explicit power-menu window class name directly
        String cls = event.getClassName() != null ? event.getClassName().toString().toLowerCase(Locale.US) : "";
        for (String marker : POWER_CLASS_MARKERS) {
            if (cls.contains(marker)) {
                interceptWithFakeShutdown("class:" + cls);
                return;
            }
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        try {
            // Never inspect normal user apps, Settings, browsers, or our own app
            CharSequence rootPkg = root.getPackageName();
            String rootPkgStr = rootPkg != null ? rootPkg.toString().toLowerCase(Locale.US) : "";
            if (rootPkgStr.equals(getPackageName().toLowerCase(Locale.US))
                    || rootPkgStr.contains("settings")
                    || rootPkgStr.contains("chrome")
                    || rootPkgStr.contains("launcher")
                    || rootPkgStr.contains("home")) {
                return;
            }

            if (isDeviceLocked() && containsQuickSettingsText(root)) {
                dismissNotificationShade();
                return;
            }

            // Require system/overlay root AND 2+ distinct power menu keywords
            boolean rootIsSystem = rootPkgStr.contains("systemui")
                    || rootPkgStr.equals("android")
                    || rootPkgStr.contains("poweroff")
                    || rootPkgStr.contains("globalactions");
            if (rootIsSystem && containsPowerMenuText(root)) {
                interceptWithFakeShutdown("text-match:" + rootPkgStr);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Power menu inspection error: " + t.getMessage());
        } finally {
            root.recycle();
        }
    }

    private boolean isDeviceLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private boolean containsQuickSettingsText(AccessibilityNodeInfo root) {
        int hits = 0;
        for (String kw : QUICK_SETTINGS_KEYWORDS) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(kw);
            if (nodes != null && !nodes.isEmpty()) {
                hits++;
                for (AccessibilityNodeInfo n : nodes) {
                    n.recycle();
                }
            }
        }
        return hits >= 2;
    }

    private void dismissNotificationShade() {
        long now = System.currentTimeMillis();
        if (now - lastShadeDismissMs < 900L) return;
        lastShadeDismissMs = now;
        Log.i(TAG, "Blocked Quick Settings panel on lockscreen");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
    }

    private void interceptWithFakeShutdown(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastTriggerMs < 2500L) return;
        lastTriggerMs = now;

        Log.w(TAG, "System power menu detected (" + reason + ") — launching Fake Shutdown");
        AntiTheftConfig.getInstance(this).appendActivityLog("Power menu intercepted → Fake Shutdown");
        performGlobalAction(GLOBAL_ACTION_BACK);
        FakeShutdownActivity.launch(this);
    }

    private boolean containsPowerMenuText(AccessibilityNodeInfo root) {
        boolean hasPowerOff = false;
        boolean hasRestartOrOther = false;
        for (String kw : POWER_TEXT_KEYWORDS) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(kw);
            if (nodes != null && !nodes.isEmpty()) {
                String low = kw.toLowerCase(Locale.US);
                if (low.contains("power off") || low.contains("shut down")) {
                    hasPowerOff = true;
                } else {
                    hasRestartOrOther = true;
                }
                for (AccessibilityNodeInfo n : nodes) {
                    n.recycle();
                }
            }
        }
        // Require BOTH a Power Off/Shut down label AND Restart/Reboot/Emergency to prevent false positives
        return hasPowerOff && hasRestartOrOther;
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        sConnected = false;
        sInstance = null;
        super.onDestroy();
    }
}
