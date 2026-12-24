package com.notrack.stealth.shutdown;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.notrack.stealth.config.AntiTheftConfig;

import java.util.List;

/**
 * Optional Accessibility Guard that detects when a thief opens the system Power Off / Restart dialog
 * while Anti-Theft Fake Shutdown Protection is armed, dismisses the system power menu,
 * and presents the realistic PIN-protected FakeShutdownActivity instead.
 */
public class PowerMenuAccessibilityService extends AccessibilityService {

    private static final String TAG = "PowerMenuGuard";
    private static volatile boolean sConnected = false;
    private long lastTriggerMs = 0L;

    public static boolean isServiceConnected() {
        return sConnected;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sConnected = true;
        Log.i(TAG, "PowerMenuAccessibilityService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (!cfg.isProtectionArmed() || !cfg.isFakeShutdownEnabled() || cfg.isFakeShutdownActive()) {
            return;
        }

        CharSequence pkg = event.getPackageName();
        if (pkg == null) return;
        String pkgStr = pkg.toString();
        if (!"com.android.systemui".equals(pkgStr) && !"android".equals(pkgStr)) {
            return;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        try {
            if (containsPowerMenuText(root)) {
                long now = System.currentTimeMillis();
                if (now - lastTriggerMs < 3000L) return;
                lastTriggerMs = now;

                Log.w(TAG, "System power menu detected while armed — intercepting with Fake Shutdown");
                performGlobalAction(GLOBAL_ACTION_BACK);
                FakeShutdownActivity.launch(this);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Power menu inspection error: " + t.getMessage());
        } finally {
            root.recycle();
        }
    }

    private boolean containsPowerMenuText(AccessibilityNodeInfo root) {
        String[] keywords = {"Power off", "Shut down", "Restart", "Emergency"};
        int hits = 0;
        for (String kw : keywords) {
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

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        sConnected = false;
        super.onDestroy();
    }
}
