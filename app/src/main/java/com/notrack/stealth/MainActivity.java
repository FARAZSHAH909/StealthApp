package com.notrack.stealth;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.AntiTheftWatchdogWorker;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.remote.AntiTheftDeviceAdminReceiver;
import com.notrack.stealth.remote.DeviceOwnerPolicyManager;
import com.notrack.stealth.remote.SirenManager;
import com.notrack.stealth.shutdown.PowerMenuAccessibilityService;
import com.notrack.stealth.sim.SimMonitorManager;
import com.notrack.stealth.stealth.StealthIconManager;
import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Ultra-minimal monochrome Security UI for `anti-theft-base`.
 * Follows clean system-settings aesthetics: matte dark surfaces, hairline dividers,
 * plain language labels, and zero distracting colors.
 */
public class MainActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 201;
    private static final int REQ_CORE_PERMISSIONS = 301;
    private static final int REQ_BG_LOCATION = 302;
    private static final int REQ_DEVICE_ADMIN = 303;
    private static final int REQ_APP_UNLOCK = 401;
    private static final int REQ_DEVICE_OWNER_UNLOCK = 402;
    private static final int REQ_ADMIN_ACCESS_UNLOCK = 403;

    private static final int TAB_HOME = 0;
    private static final int TAB_SECURITY = 1;
    private static final int TAB_LOG = 2;
    private static final int TAB_SETTINGS = 3;
    private static final int TAB_DEVICE_OWNER = 4;

    // Minimal monochrome palette
    private static final String C_BG = "#0D0D0F";
    private static final String C_SURFACE = "#18181B";
    private static final String C_BORDER = "#27272A";
    private static final String C_TEXT = "#FAFAFA";
    private static final String C_MUTED = "#A1A1AA";
    private static final String C_DIM = "#71717A";
    private static final String C_GREEN = "#10B981";
    private static final String C_RED = "#EF4444";
    private static final String C_EMERALD_BG = "#08241C";
    private static final String C_EMERALD_BORDER = "#135943";
    private static final String C_WARN_BG = "#26180B";
    private static final String C_WARN_BORDER = "#78350F";
    private static final String C_WARN_TEXT = "#FBBF24";

    private static long sLastUnlockedAtMs = 0L;
    private int currentTab = TAB_HOME;
    private boolean sessionAuthenticated = false;
    private boolean awaitingAppUnlock = false;
    private boolean awaitingExternalIntent = false;
    private String lastUiHealthSig = null;
    private final android.os.Handler liveHealthHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable liveHealthTick = new Runnable() {
        @Override
        public void run() {
            checkHealthAndRefreshIfChanged();
            liveHealthHandler.postDelayed(this, 1500L);
        }
    };
    private final android.content.BroadcastReceiver liveLocationReceiver = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent != null ? intent.getAction() : "";
            if (com.notrack.stealth.remote.FirebaseTelemetryClient.ACTION_FAMILY_DETACHED.equals(action)) {
                forceShowWelcome = true;
                adminTempUnlocked = false;
                String reason = intent.getStringExtra("reason");
                Toast.makeText(MainActivity.this,
                        (reason != null ? reason : "Family disconnected") + " — choose mode again",
                        Toast.LENGTH_LONG).show();
                renderTab(TAB_HOME);
                return;
            }
            if (SirenManager.ACTION_SIREN_STATE_CHANGED.equals(action)
                    || com.notrack.stealth.remote.FirebaseTelemetryClient.ACTION_UI_STATE_CHANGED.equals(action)) {
                // Never interrupt user while typing on Welcome Screen unless Siren is ringing
                if (!isWelcomeModeActive(AntiTheftConfig.getInstance(MainActivity.this)) || SirenManager.isRunning()) {
                    renderTab(currentTab);
                }
                return;
            }
            checkHealthAndRefreshIfChanged();
        }
    };
    private boolean liveReceiverRegistered = false;

    private void checkHealthAndRefreshIfChanged() {
        AntiTheftMonitorService.checkAndNotifyPermissionHealth(this);
        String sig = com.notrack.stealth.core.PermissionHealthHelper.check(this).missingLabels().toString();
        if (lastUiHealthSig != null && !lastUiHealthSig.equals(sig)) {
            lastUiHealthSig = sig;
            if (currentTab == TAB_HOME && !isWelcomeModeActive(AntiTheftConfig.getInstance(this))) {
                renderTab(TAB_HOME);
            }
        } else if (lastUiHealthSig == null) {
            lastUiHealthSig = sig;
        }
    }

    private void openNotificationSettings() {
        awaitingExternalIntent = true;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                startActivity(i);
                return;
            }
        } catch (Throwable ignored) {
        }
        openAppInfoSettings();
    }

    private void requestOrOpenNotificationPermission() {
        AntiTheftMonitorService.ensureAlertChannel(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            awaitingExternalIntent = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
            return;
        }
        openNotificationSettings();
    }

    private FrameLayout contentContainer;
    private LinearLayout bottomNavBar;
    private View bottomNavHairline;
    private boolean adminTempUnlocked = false;
    private boolean forceShowWelcome = false;
    private long lastRosterRefreshMs = 0L;
    private final TextView[] navItems = new TextView[4];
    private TextView mUpdateStatusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        buildShell();
        UpdateCheckWorker.schedulePeriodic(this);
        // Keep instant Web Dashboard command stream alive even while Protection is OFF
        AntiTheftConfig initCfg = AntiTheftConfig.getInstance(this);
        if (initCfg.isProtectionArmed()) {
            AntiTheftMonitorService.startProtection(this);
        } else {
            AntiTheftMonitorService.startRemoteListener(this);
        }
        if (!shouldRequireAppUnlock()) {
            renderTab(TAB_HOME);
        }
        DeviceOwnerPolicyManager.autoEnforceIfOwner(this);
        com.notrack.stealth.remote.StealthFcmService.syncTokenAsync(this);
        UpdateManager.checkForUpdateAsync(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        UpdateManager.setActivityInForeground(true);
        DeviceOwnerPolicyManager.autoEnforceIfOwner(this);
        AntiTheftMonitorService.checkAndNotifyPermissionHealth(this, false);
        lastUiHealthSig = com.notrack.stealth.core.PermissionHealthHelper.check(this).missingLabels().toString();
        liveHealthHandler.removeCallbacks(liveHealthTick);
        liveHealthHandler.postDelayed(liveHealthTick, 1500L);
        if (!liveReceiverRegistered) {
            try {
                android.content.IntentFilter f = new android.content.IntentFilter();
                f.addAction(android.location.LocationManager.PROVIDERS_CHANGED_ACTION);
                f.addAction(android.location.LocationManager.MODE_CHANGED_ACTION);
                f.addAction(com.notrack.stealth.remote.FirebaseTelemetryClient.ACTION_FAMILY_DETACHED);
                f.addAction(com.notrack.stealth.remote.FirebaseTelemetryClient.ACTION_UI_STATE_CHANGED);
                f.addAction(SirenManager.ACTION_SIREN_STATE_CHANGED);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(liveLocationReceiver, f, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(liveLocationReceiver, f);
                }
                liveReceiverRegistered = true;
            } catch (Throwable ignored) {
            }
        }
        if (awaitingExternalIntent) {
            awaitingExternalIntent = false;
            // Security hardening (NEW-01): never bypass App Lock on return from external intents.
            // Fall through to normal shouldRequireAppUnlock() timeout evaluation.
        }
        if (!awaitingAppUnlock && shouldRequireAppUnlock()) {
            promptAppUnlock();
            return;
        }
        renderTab(currentTab);
    }

    @Override
    protected void onPause() {
        UpdateManager.setActivityInForeground(false);
        liveHealthHandler.removeCallbacks(liveHealthTick);
        if (liveReceiverRegistered) {
            try {
                unregisterReceiver(liveLocationReceiver);
            } catch (Throwable ignored) {
            }
            liveReceiverRegistered = false;
        }
        if (!awaitingAppUnlock && !awaitingExternalIntent) {
            int timeoutMin = AntiTheftConfig.getInstance(this).getAppLockTimeoutMinutes();
            if (timeoutMin == 0) {
                sessionAuthenticated = false;
            }
        }
        super.onPause();
    }

    private boolean shouldRequireAppUnlock() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (!cfg.isProtectionArmed() || !isDeviceScreenLockSet()) return false;
        int timeoutMin = cfg.getAppLockTimeoutMinutes();
        if (timeoutMin > 0 && sLastUnlockedAtMs > 0L) {
            long elapsed = System.currentTimeMillis() - sLastUnlockedAtMs;
            if (elapsed < timeoutMin * 60_000L) {
                sessionAuthenticated = true;
                return false;
            }
        }
        return !sessionAuthenticated;
    }

    private void promptAppUnlock() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) return;
        Intent confirm = km.createConfirmDeviceCredentialIntent(
                "Anti-Theft",
                "Unlock to access security controls"
        );
        if (confirm != null) {
            awaitingAppUnlock = true;
            startActivityForResult(confirm, REQ_APP_UNLOCK);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_APP_UNLOCK) {
            awaitingAppUnlock = false;
            if (resultCode == RESULT_OK) {
                sessionAuthenticated = true;
                sLastUnlockedAtMs = System.currentTimeMillis();
                renderTab(currentTab);
            } else {
                finish();
            }
        } else if (requestCode == REQ_DEVICE_OWNER_UNLOCK) {
            awaitingAppUnlock = false;
            if (resultCode == RESULT_OK) {
                sessionAuthenticated = true;
                renderTab(TAB_DEVICE_OWNER);
            } else {
                Toast.makeText(this, "Unlock required to open Device Owner", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_ADMIN_ACCESS_UNLOCK) {
            awaitingAppUnlock = false;
            if (resultCode == RESULT_OK) {
                sessionAuthenticated = true;
                adminTempUnlocked = true;
                renderTab(TAB_HOME);
                Toast.makeText(this, "Manual controls unlocked", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Phone unlock required for Admin Access", Toast.LENGTH_SHORT).show();
            }
        } else {
            renderTab(currentTab);
        }
    }

    private void openDeviceOwnerPageWithLock() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) {
            Toast.makeText(this, "Set a phone Screen Lock first to protect Device Owner", Toast.LENGTH_LONG).show();
            openScreenLockSettings();
            return;
        }
        Intent confirm = km.createConfirmDeviceCredentialIntent(
                "Device Owner Locks",
                "Verify your phone lock to manage anti-reset protections"
        );
        if (confirm != null) {
            awaitingAppUnlock = true;
            startActivityForResult(confirm, REQ_DEVICE_OWNER_UNLOCK);
        } else {
            renderTab(TAB_DEVICE_OWNER);
        }
    }

    @Override
    public void onBackPressed() {
        if (currentTab == TAB_DEVICE_OWNER) {
            renderTab(TAB_SETTINGS);
            return;
        }
        super.onBackPressed();
    }

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor(C_BG));

        // Clean Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(48, 56, 48, 28);

        TextView title = new TextView(this);
        title.setText("Anti-Theft");
        title.setTextColor(Color.parseColor(C_TEXT));
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView ver = new TextView(this);
        ver.setText(getShortVersion());
        ver.setTextColor(Color.parseColor(C_DIM));
        ver.setTextSize(12);
        header.addView(ver);
        root.addView(header);

        // Scroll Content
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        contentContainer = new FrameLayout(this);
        contentContainer.setPadding(40, 0, 40, 40);
        scroll.addView(contentContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Hairline + Minimal Bottom Nav
        bottomNavHairline = hairline();
        root.addView(bottomNavHairline);
        LinearLayout nav = new LinearLayout(this);
        bottomNavBar = nav;
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(Color.parseColor(C_BG));
        nav.setPadding(8, 22, 8, 30);

        String[] labels = {"Home", "Security", "Log", "Settings"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(labels[i]);
            tv.setTextSize(13);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(0, 8, 0, 8);
            tv.setOnClickListener(v -> renderTab(idx));
            navItems[i] = tv;
            nav.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(nav);

        root.setFilterTouchesWhenObscured(true);
        setContentView(root);
    }

    private boolean isWelcomeModeActive(AntiTheftConfig cfg) {
        return forceShowWelcome || !cfg.hasChosenMode();
    }

    private void renderTab(int tab) {
        currentTab = tab;
        AntiTheftConfig modeCfg = AntiTheftConfig.getInstance(this);
        boolean showWelcome = isWelcomeModeActive(modeCfg);
        boolean showSimpleMember = !showWelcome && modeCfg.isFamilyMemberMode() && !adminTempUnlocked;
        boolean hideNav = showWelcome || showSimpleMember;

        if (bottomNavBar != null) bottomNavBar.setVisibility(hideNav ? View.GONE : View.VISIBLE);
        if (bottomNavHairline != null) bottomNavHairline.setVisibility(hideNav ? View.GONE : View.VISIBLE);

        for (int i = 0; i < 4; i++) {
            boolean active = (i == tab) || (tab == TAB_DEVICE_OWNER && i == TAB_SETTINGS);
            navItems[i].setTextColor(Color.parseColor(active ? C_TEXT : C_DIM));
            navItems[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }

        contentContainer.removeAllViews();
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // Show Stop Alarm bar ONLY while siren is actively ringing
        if (SirenManager.isRunning()) {
            Button stopBtn = solidButton("Stop Alarm", C_RED, "#FFFFFF");
            stopBtn.setOnClickListener(v -> {
                SirenManager.stopSiren(this);
                renderTab(currentTab);
            });
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.setMargins(0, 0, 0, 28);
            page.addView(stopBtn, slp);
        }

        if (showWelcome) {
            buildModeWelcomeScreen(page, modeCfg);
            contentContainer.addView(page);
            return;
        }

        if (showSimpleMember) {
            buildMemberModeScreen(page, modeCfg);
            contentContainer.addView(page);
            return;
        }

        switch (tab) {
            case TAB_HOME:
                buildHomeTab(page);
                break;
            case TAB_SECURITY:
                buildSecurityTab(page);
                break;
            case TAB_LOG:
                buildLogTab(page);
                break;
            case TAB_SETTINGS:
                buildSettingsTab(page);
                break;
            case TAB_DEVICE_OWNER:
                buildDeviceOwnerTab(page);
                break;
        }
        contentContainer.addView(page);
    }

    // -------------------------------------------------------------------------
    // HOME: Simple On/Off + Clean Checklist
    // -------------------------------------------------------------------------
    private void buildHomeTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        boolean lockOk = isDeviceScreenLockSet();
        boolean permsOk = hasCoreRuntimePermissions();
        boolean bgOk = hasBackgroundLocation();
        boolean adminOk = AntiTheftDeviceAdminReceiver.isAdminActive(this);
        boolean accOk = PowerMenuAccessibilityService.isServiceConnected();
        boolean batOk = isBatteryOptimizationIgnored();
        boolean armed = cfg.isProtectionArmed();

        // Continuous Health Alert Banner (Notifications, SMS, Location / GPS)
        com.notrack.stealth.core.PermissionHealthHelper.Status health =
                com.notrack.stealth.core.PermissionHealthHelper.check(this);
        if (!health.allOk()) {
            addSectionLabel(page, "ACTION REQUIRED");
            LinearLayout warnCard = groupCard();
            warnCard.setBackground(rounded("#1C1315", "#7F1D1D", 22, 1));
            boolean needDivider = false;
            if (!health.notificationsEnabled) {
                addNavRow(warnCard, "Notifications Off", "Allow", false, v -> requestOrOpenNotificationPermission());
                needDivider = true;
            }
            if (!health.smsGranted) {
                if (needDivider) warnCard.addView(hairline());
                addNavRow(warnCard, "SMS Permission Off", "Allow", false, v -> requestCoreRuntimePermissions());
                needDivider = true;
            }
            if (!health.locationGranted) {
                if (needDivider) warnCard.addView(hairline());
                addNavRow(warnCard, "Location Permission Off", "Allow", false, v -> requestCoreRuntimePermissions());
                needDivider = true;
            }
            if (!health.gpsEnabled) {
                if (needDivider) warnCard.addView(hairline());
                addNavRow(warnCard, "GPS / Location Switch Off", "Turn On", false, v -> {
                    awaitingExternalIntent = true;
                    try {
                        startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                    } catch (Throwable t) {
                        awaitingExternalIntent = false;
                    }
                });
            }
            page.addView(warnCard);
        }

        // Main Status Card
        LinearLayout statusCard = groupCard();
        statusCard.setPadding(40, 44, 40, 40);

        TextView dotRow = new TextView(this);
        dotRow.setText(armed ? "●  Protected" : "●  Off");
        dotRow.setTextColor(Color.parseColor(armed ? C_GREEN : C_MUTED));
        dotRow.setTextSize(13);
        dotRow.setTypeface(Typeface.DEFAULT_BOLD);
        statusCard.addView(dotRow);

        TextView bigStatus = new TextView(this);
        bigStatus.setText(armed ? "Phone is protected" : "Protection is off");
        bigStatus.setTextColor(Color.parseColor(C_TEXT));
        bigStatus.setTextSize(22);
        bigStatus.setTypeface(Typeface.DEFAULT_BOLD);
        bigStatus.setPadding(0, 14, 0, 8);
        statusCard.addView(bigStatus);

        TextView sub = new TextView(this);
        sub.setText(armed
                ? "Tracking every " + cfg.getLocationIntervalSeconds() + "s. Alerts go to your email."
                : "Turn on protection after completing the checklist below.");
        sub.setTextColor(Color.parseColor(C_MUTED));
        sub.setTextSize(13);
        sub.setPadding(0, 0, 0, 32);
        statusCard.addView(sub);

        Button toggleBtn = armed
                ? outlineButton("Turn Off Protection")
                : solidButton("Turn On Protection", "#FFFFFF", "#0D0D0F");
        toggleBtn.setOnClickListener(v -> handleArmToggle(lockOk));
        statusCard.addView(toggleBtn);
        page.addView(statusCard);

        // Simple Checklist (clean rows like Android/iOS Settings)
        addSectionLabel(page, "SETUP CHECKLIST");
        LinearLayout list = groupCard();
        addNavRow(list, "Screen Lock", lockOk ? "Done" : "Required", lockOk, v -> openScreenLockSettings());
        list.addView(hairline());
        addNavRow(list, "Notifications", health.notificationsEnabled ? "Done" : "Tap to allow",
                health.notificationsEnabled, v -> requestOrOpenNotificationPermission());
        list.addView(hairline());
        addNavRow(list, "Permissions", permsOk ? "Done" : "Tap to allow", permsOk, v -> requestCoreRuntimePermissions());
        list.addView(hairline());
        addNavRow(list, "Background Location", bgOk ? "Done" : "Allow always", bgOk, v -> requestBackgroundLocation());
        list.addView(hairline());
        addNavRow(list, "Device Admin", adminOk ? "Active" : "Tap to enable", adminOk, v -> openDeviceAdminSettings());
        list.addView(hairline());
        addNavRow(list, "Power Menu Guard", accOk ? "Active" : "Tap to enable", accOk, v -> openAccessibilitySettings());
        list.addView(hairline());
        addNavRow(list, "Battery Unrestricted", batOk ? "Done" : "Tap to set", batOk, v -> requestBatteryOptimizationExemption());
        page.addView(list);
    }

    // -------------------------------------------------------------------------
    // SECURITY: Clean Toggle Rows
    // -------------------------------------------------------------------------
    private void buildSecurityTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        addSectionLabel(page, "PROTECTION");
        LinearLayout g1 = groupCard();
        addToggleRow(g1, "Live Location", "GPS, Wi-Fi & offline auto-sync",
                cfg.isTrackingEnabled(), (b, v) -> cfg.setTrackingEnabled(v));
        g1.addView(hairline());
        addToggleRow(g1, "Fake Shutdown", "Block power off & Quick Settings when locked",
                cfg.isFakeShutdownEnabled(), (b, v) -> cfg.setFakeShutdownEnabled(v));
        g1.addView(hairline());
        addToggleRow(g1, "Intruder Camera & Audio", "4 front, 3 back photos, 2 videos & 30s audio",
                cfg.isIntruderEnabled(), (b, v) -> cfg.setIntruderEnabled(v));
        g1.addView(hairline());
        addToggleRow(g1, "SIM Change Alert", "Notify if SIM is removed or swapped",
                cfg.isSimWatchdogEnabled(), (b, v) -> cfg.setSimWatchdogEnabled(v));
        page.addView(g1);

        addSectionLabel(page, "ALARMS & ZONES");
        LinearLayout g2 = groupCard();
        addToggleRow(g2, "Snatch Alarm", "Siren if phone is snatched while locked",
                cfg.isSnatchGuardEnabled(), (b, v) -> cfg.setSnatchGuardEnabled(v));
        g2.addView(hairline());
        addToggleRow(g2, "Charger Unplug Alarm", "Siren if charger is removed while armed",
                cfg.isChargerGuardEnabled(), (b, v) -> cfg.setChargerGuardEnabled(v));
        g2.addView(hairline());
        addToggleRow(g2, "Last-Gasp Emergency Alert", "Save GPS, battery & Wi-Fi on shutdown / <5% / net drop",
                cfg.isLastGaspEnabled(), (b, v) -> cfg.setLastGaspEnabled(v));
        g2.addView(hairline());
        addToggleRow(g2, "Emergency SMS Redirect", "Stream live GPS SMS to any number (Web or SMS command)",
                com.notrack.stealth.remote.EmergencyRedirectTracker.isFeatureAllowed(this),
                (b, v) -> com.notrack.stealth.remote.EmergencyRedirectTracker.setFeatureAllowed(this, v));
        g2.addView(hairline());
        addToggleRow(g2, "Safe Zone Alert", cfg.hasSafeZone() ? "250m radius saved" : "Set your zone below",
                cfg.isGeofenceEnabled(), (b, v) -> cfg.setGeofenceEnabled(v));
        g2.addView(hairline());
        addNavRow(g2, "Save Current Place as Safe Zone", cfg.hasSafeZone() ? "Update" : "Set", cfg.hasSafeZone(), v -> {
            if (!cfg.hasLastLocation()) {
                Toast.makeText(this, "Turn on protection & wait for GPS first", Toast.LENGTH_SHORT).show();
                return;
            }
            cfg.setSafeZone(cfg.getLastLat(), cfg.getLastLng(), 250f);
            cfg.setGeofenceEnabled(true);
            cfg.appendActivityLog("Safe Zone saved (250m)");
            Toast.makeText(this, "Safe Zone saved", Toast.LENGTH_SHORT).show();
            renderTab(TAB_SECURITY);
        });
        page.addView(g2);

        addSectionLabel(page, "STEALTH");
        LinearLayout g3 = groupCard();
        boolean hidden = StealthIconManager.isIconHidden(this);
        addNavRow(g3, hidden ? "Show App Icon" : "Hide App Icon", hidden ? "Hidden" : "Visible", !hidden, v -> {
            StealthIconManager.setIconHidden(this, !hidden);
            Toast.makeText(this, !hidden ? "Icon hidden. SMS AT#<PIN>#UNHIDE to restore." : "Icon restored", Toast.LENGTH_LONG).show();
            renderTab(TAB_SECURITY);
        });
        page.addView(g3);
    }

    // -------------------------------------------------------------------------
    // LOG: Device ID, Last Location & Clean Event List
    // -------------------------------------------------------------------------
    private void buildLogTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        addSectionLabel(page, "DEVICE & WEB PAIRING");
        LinearLayout dev = groupCard();
        addNavRow(dev, "Device ID", cfg.getDeviceId(), true, v -> {
            copyToClipboard("Device ID", cfg.getDeviceId());
            Toast.makeText(this, "Device ID copied", Toast.LENGTH_SHORT).show();
        });
        dev.addView(hairline());
        addNavRow(dev, "Secret Pairing Key", cfg.getPairingKey(), true, v -> {
            copyToClipboard("Pairing Key", cfg.getPairingKey());
            Toast.makeText(this, "Pairing Key copied", Toast.LENGTH_SHORT).show();
        });
        dev.addView(hairline());
        addNavRow(dev, "Emergency Web PIN", cfg.hasEmergencyWebPin() ? "Set" : "Tap to set",
                cfg.hasEmergencyWebPin(), v -> showSetEmergencyWebPinDialog());
        dev.addView(hairline());
        addNavRow(dev, "Copy Both (For Web Login)", "Copy", true, v -> {
            copyToClipboard("Anti-Theft Pair",
                    "Device ID: " + cfg.getDeviceId() + "\nPairing Key: " + cfg.getPairingKey());
            Toast.makeText(this, "Copied Device ID + Pairing Key", Toast.LENGTH_SHORT).show();
        });
        dev.addView(hairline());
        addNavRow(dev, "Reset Pairing Key", "Rotate", false, v -> {
            String nextKey = cfg.regeneratePairingKey();
            com.notrack.stealth.core.SafeExecutor.runIo("push-new-key-hash", () ->
                    com.notrack.stealth.remote.FirebaseTelemetryClient.pushHeartbeat(this));
            Toast.makeText(this, "New key generated: " + nextKey, Toast.LENGTH_LONG).show();
            renderTab(TAB_LOG);
        });
        dev.addView(hairline());
        addInfoRow(dev, "Last Location", cfg.hasLastLocation()
                ? String.format("%.5f, %.5f", cfg.getLastLat(), cfg.getLastLng())
                : "No GPS fix yet");
        dev.addView(hairline());
        addInfoRow(dev, "Device Owner", DeviceOwnerPolicyManager.isDeviceOwner(this) ? "Active" : "Not set");
        page.addView(dev);

        addSectionLabel(page, "RECENT EVENTS");
        LinearLayout list = groupCard();
        List<String> logs = cfg.getActivityLog();
        if (logs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No events yet.");
            empty.setTextColor(Color.parseColor(C_DIM));
            empty.setTextSize(13);
            empty.setPadding(36, 36, 36, 36);
            list.addView(empty);
        } else {
            for (int i = 0; i < logs.size(); i++) {
                TextView row = new TextView(this);
                row.setText(logs.get(i));
                row.setTextColor(Color.parseColor(C_MUTED));
                row.setTextSize(12);
                row.setPadding(36, 26, 36, 26);
                list.addView(row);
                if (i < logs.size() - 1) list.addView(hairline());
            }
        }
        page.addView(list);
    }

    // -------------------------------------------------------------------------
    // SETTINGS: Direct Links, Interval & Minimal Config
    // -------------------------------------------------------------------------
    private void buildSettingsTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        // 1. Direct System Settings Links
        addSectionLabel(page, "SYSTEM ACCESS");
        LinearLayout sys = groupCard();
        addNavRow(sys, "Accessibility (Power Guard)",
                PowerMenuAccessibilityService.isServiceConnected() ? "On" : "Off",
                PowerMenuAccessibilityService.isServiceConnected(), v -> openAccessibilitySettings());
        sys.addView(hairline());
        addNavRow(sys, "Device Admin",
                AntiTheftDeviceAdminReceiver.isAdminActive(this) ? "On" : "Off",
                AntiTheftDeviceAdminReceiver.isAdminActive(this), v -> openDeviceAdminSettings());
        sys.addView(hairline());
        addNavRow(sys, "Screen Lock",
                isDeviceScreenLockSet() ? "Set" : "Required",
                isDeviceScreenLockSet(), v -> openScreenLockSettings());
        sys.addView(hairline());
        addNavRow(sys, "Battery Settings",
                isBatteryOptimizationIgnored() ? "Unrestricted" : "Optimized",
                isBatteryOptimizationIgnored(), v -> requestBatteryOptimizationExemption());
        sys.addView(hairline());
        boolean doOwner = DeviceOwnerPolicyManager.isDeviceOwner(this);
        int doActiveCount = countActiveDeviceOwnerLocks();
        addNavRow(sys, "Device Owner",
                doOwner ? (doActiveCount + "/10 Locked") : "Not Set",
                doOwner && doActiveCount > 0, v -> openDeviceOwnerPageWithLock());
        page.addView(sys);

        // 2. Location Interval
        addSectionLabel(page, "LOCATION INTERVAL");
        LinearLayout intCard = groupCard();
        intCard.setPadding(24, 24, 24, 24);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int[] options = {10, 30, 60, 120};
        for (int sec : options) {
            boolean selected = cfg.getLocationIntervalSeconds() == sec;
            Button b = new Button(this);
            b.setText(sec + "s");
            b.setAllCaps(false);
            b.setTextSize(12);
            b.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            b.setTextColor(Color.parseColor(selected ? "#0D0D0F" : C_MUTED));
            b.setBackground(rounded(selected ? "#FFFFFF" : C_BG, C_BORDER, 12, selected ? 0 : 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(6, 0, 6, 0);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                cfg.setLocationIntervalSeconds(sec);
                if (cfg.isProtectionArmed()) {
                    AntiTheftMonitorService.stopProtection(this);
                    AntiTheftMonitorService.startProtection(this);
                }
                Toast.makeText(this, "Interval set to " + sec + "s", Toast.LENGTH_SHORT).show();
                renderTab(TAB_SETTINGS);
            });
            row.addView(b);
        }
        intCard.addView(row);
        page.addView(intCard);

        // 2B. App Unlock Timeout Duration (prevents annoying password prompt on every switch)
        addSectionLabel(page, "APP LOCK TIMEOUT");
        LinearLayout lockCard = groupCard();
        lockCard.setPadding(24, 24, 24, 24);
        LinearLayout lockRow = new LinearLayout(this);
        lockRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] lockOpts = {0, 1, 5, 15, 30};
        String[] lockLabels = {"Always", "1m", "5m", "15m", "30m"};
        for (int i = 0; i < lockOpts.length; i++) {
            final int mins = lockOpts[i];
            boolean selected = cfg.getAppLockTimeoutMinutes() == mins;
            Button b = new Button(this);
            b.setText(lockLabels[i]);
            b.setAllCaps(false);
            b.setTextSize(12);
            b.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            b.setTextColor(Color.parseColor(selected ? "#0D0D0F" : C_MUTED));
            b.setBackground(rounded(selected ? "#FFFFFF" : C_BG, C_BORDER, 12, selected ? 0 : 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(4, 0, 4, 0);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                cfg.setAppLockTimeoutMinutes(mins);
                sLastUnlockedAtMs = System.currentTimeMillis();
                Toast.makeText(this, mins == 0 ? "App lock: Every open" : "App lock timeout: " + mins + " min", Toast.LENGTH_SHORT).show();
                renderTab(TAB_SETTINGS);
            });
            lockRow.addView(b);
        }
        lockCard.addView(lockRow);
        page.addView(lockCard);

        // 3. Remote Wipe Control (Alert email, phone, Apps Script URL & SMS PIN are managed from the Web Map Dashboard)
        addSectionLabel(page, "REMOTE WIPE");
        LinearLayout cfgCard = groupCard();
        cfgCard.setPadding(36, 26, 36, 26);

        Switch wipeSwitch = new Switch(this);
        wipeSwitch.setText("Allow Remote Wipe (2-Step OTP)");
        wipeSwitch.setTextColor(Color.parseColor(C_TEXT));
        wipeSwitch.setTextSize(14);
        wipeSwitch.setChecked(cfg.isRemoteWipeEnabled());
        wipeSwitch.setOnCheckedChangeListener((btn, checked) -> {
            cfg.setRemoteWipeEnabled(checked);
            cfg.appendActivityLog(checked ? "Remote wipe enabled" : "Remote wipe disabled");
            Toast.makeText(this, checked ? "Remote Wipe Enabled" : "Remote Wipe Disabled", Toast.LENGTH_SHORT).show();
        });
        cfgCard.addView(wipeSwitch);

        TextView remoteNote = new TextView(this);
        remoteNote.setText("Email, trusted phone, Apps Script URL & SMS PIN are controlled from your Web Map Dashboard.");
        remoteNote.setTextColor(Color.parseColor(C_DIM));
        remoteNote.setTextSize(12);
        remoteNote.setPadding(0, 14, 0, 10);
        cfgCard.addView(remoteNote);

        cfgCard.addView(hairline());
        addNavRow(cfgCard,
                "Email Relay Secret",
                cfg.getAppsScriptSecret().isEmpty() ? "Not Set" : "Saved",
                !cfg.getAppsScriptSecret().isEmpty(),
                v -> showRelaySecretDialog(cfg));
        page.addView(cfgCard);

        // 3B. Family Mode (link as Simple Member phone managed from Family Admin Web Dashboard)
        addSectionLabel(page, "FAMILY MODE");
        LinearLayout famCard = groupCard();
        if (cfg.isFamilyMemberMode()) {
            addNavRow(famCard, "Return to Simple Mode", cfg.getFamilyName(), true, v -> {
                adminTempUnlocked = false;
                renderTab(TAB_HOME);
            });
            famCard.addView(hairline());
            addNavRow(famCard, "Disconnect / Leave Family (" + cfg.getFamilyId() + ")", "Leave", false, v ->
                    confirmLeaveFamily(cfg));
        } else {
            addNavRow(famCard, "Join Family (Simple Mode)", "Code", false, v -> showJoinFamilyDialog());
            famCard.addView(hairline());
            addNavRow(famCard, "Switch Mode (Family / Manual)", "Change", false, v -> {
                forceShowWelcome = true;
                cfg.setModeChosen(false);
                adminTempUnlocked = false;
                renderTab(TAB_HOME);
            });
        }
        page.addView(famCard);

        // 4. Master Pause/Reset & Restore (for turning everything off at home & re-enabling before going out)
        addSectionLabel(page, "RESET & RESTORE");
        LinearLayout resetCard = groupCard();
        boolean anyActive = cfg.isProtectionArmed()
                || AntiTheftDeviceAdminReceiver.isAdminActive(this)
                || PowerMenuAccessibilityService.isServiceConnected()
                || cfg.isTrackingEnabled()
                || cfg.isIntruderEnabled()
                || cfg.isSimWatchdogEnabled()
                || cfg.isLastGaspEnabled();
        if (anyActive) {
            addNavRow(resetCard, "Deactivate & Reset All", "Zero", false, v -> showMasterResetDialog());
        } else {
            addNavRow(resetCard, "Restore & Re-Enable Setup", "Off", false, v -> startGuidedRestore());
        }
        resetCard.addView(hairline());
        addNavRow(resetCard, "App Permissions (System Info)", "", true, v -> openAppInfoSettings());
        page.addView(resetCard);

        // 5. App Updates (OTA preserved)
        addSectionLabel(page, "UPDATES");
        LinearLayout ota = groupCard();
        mUpdateStatusView = new TextView(this);
        mUpdateStatusView.setText("Version " + getShortVersion());
        mUpdateStatusView.setTextColor(Color.parseColor(C_MUTED));
        mUpdateStatusView.setTextSize(12);
        mUpdateStatusView.setPadding(36, 28, 36, 12);
        ota.addView(mUpdateStatusView);
        ota.addView(hairline());
        addNavRow(ota, "Check for Updates", "", true, v -> triggerUpdateCheck());
        page.addView(ota);
    }

    // -------------------------------------------------------------------------
    // System Actions
    // -------------------------------------------------------------------------
    private void handleArmToggle(boolean screenLockOk) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (cfg.isProtectionArmed()) {
            cfg.setProtectionArmed(false);
            DeviceOwnerPolicyManager.releaseHardeningPolicies(this);
            // Switch to lightweight remote-only stream so Web commands & SMS tracker stay live
            AntiTheftMonitorService.startRemoteListener(this);
            cfg.appendActivityLog("Protection turned off (remote standby active)");
        } else {
            if (!screenLockOk) {
                Toast.makeText(this, "Set a Screen Lock first", Toast.LENGTH_SHORT).show();
                openScreenLockSettings();
                return;
            }
            cfg.setProtectionArmed(true);
            sessionAuthenticated = true;
            DeviceOwnerPolicyManager.applyHardeningPolicies(this);
            SimMonitorManager.captureBaseline(this);
            AntiTheftWatchdogWorker.schedulePeriodic(this);
            AntiTheftMonitorService.startProtection(this);
            cfg.appendActivityLog("Protection turned on");
        }
        renderTab(TAB_HOME);
    }

    private int countActiveDeviceOwnerLocks() {
        if (!DeviceOwnerPolicyManager.isDeviceOwner(this)) return 0;
        String[] keys = {
                DeviceOwnerPolicyManager.POL_FACTORY_RESET,
                DeviceOwnerPolicyManager.POL_NETWORK_RESET,
                DeviceOwnerPolicyManager.POL_UNINSTALL,
                DeviceOwnerPolicyManager.POL_SAFE_BOOT,
                DeviceOwnerPolicyManager.POL_AIRPLANE,
                DeviceOwnerPolicyManager.POL_LOCATION,
                DeviceOwnerPolicyManager.POL_MOBILE_NET,
                DeviceOwnerPolicyManager.POL_ADD_USER,
                DeviceOwnerPolicyManager.POL_APPS_CONTROL,
                DeviceOwnerPolicyManager.POL_USB_ADB
        };
        int count = 0;
        for (String k : keys) {
            if (DeviceOwnerPolicyManager.isSystemRestrictionActive(this, k)) count++;
        }
        return count;
    }

    private void addDeviceOwnerLockRow(LinearLayout card, boolean addDivider, String pKey, String title, String subtitle) {
        if (addDivider) card.addView(hairline());
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(36, 22, 28, 22);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(Color.parseColor(C_TEXT));
        tvTitle.setTextSize(14);
        textCol.addView(tvTitle);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(this);
            tvSub.setText(subtitle);
            tvSub.setTextColor(Color.parseColor(C_DIM));
            tvSub.setTextSize(11);
            tvSub.setPadding(0, 4, 0, 0);
            textCol.addView(tvSub);
        }
        row.addView(textCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(DeviceOwnerPolicyManager.isSystemRestrictionActive(this, pKey));
        sw.setOnCheckedChangeListener((btn, checked) -> {
            DeviceOwnerPolicyManager.setPolicyEnabled(this, pKey, checked);
            Toast.makeText(this, title + (checked ? " ON" : " OFF"), Toast.LENGTH_SHORT).show();
            renderTab(TAB_DEVICE_OWNER);
        });
        row.addView(sw);
        card.addView(row);
    }

    private void buildDeviceOwnerTab(LinearLayout page) {
        // Back Navigation Bar
        TextView backBtn = new TextView(this);
        backBtn.setText("‹  Settings");
        backBtn.setTextColor(Color.parseColor(C_GREEN));
        backBtn.setTextSize(15);
        backBtn.setTypeface(Typeface.DEFAULT_BOLD);
        backBtn.setPadding(8, 0, 24, 24);
        backBtn.setOnClickListener(v -> renderTab(TAB_SETTINGS));
        page.addView(backBtn);

        boolean isOwner = DeviceOwnerPolicyManager.isDeviceOwner(this);
        int activeCount = countActiveDeviceOwnerLocks();

        // Hero Status Card
        LinearLayout hero = groupCard();
        hero.setPadding(40, 40, 40, 36);

        TextView dot = new TextView(this);
        dot.setText(isOwner
                ? ("●  Active  •  " + activeCount + "/10 Locks On")
                : "●  Not Provisioned");
        dot.setTextColor(Color.parseColor(isOwner && activeCount > 0 ? C_GREEN : C_MUTED));
        dot.setTextSize(12);
        dot.setTypeface(Typeface.DEFAULT_BOLD);
        hero.addView(dot);

        TextView heading = new TextView(this);
        heading.setText("Device Owner Hardening");
        heading.setTextColor(Color.parseColor(C_TEXT));
        heading.setTextSize(21);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setPadding(0, 10, 0, 6);
        hero.addView(heading);

        TextView desc = new TextView(this);
        desc.setText("OS-level anti-reset locks protected by your phone lock. Android, Xiaomi & Google Find My Device stay intact.");
        desc.setTextColor(Color.parseColor(C_MUTED));
        desc.setTextSize(12);
        desc.setPadding(0, 0, 0, 24);
        hero.addView(desc);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        if (isOwner) {
            Button lockAll = solidButton("Lock Core (8)", C_GREEN, "#0D0D0F");
            lockAll.setOnClickListener(v -> {
                DeviceOwnerPolicyManager.applyHardeningPolicies(this);
                Toast.makeText(this, "Core anti-reset locks ON", Toast.LENGTH_SHORT).show();
                renderTab(TAB_DEVICE_OWNER);
            });
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp1.setMargins(0, 0, 10, 0);
            btnRow.addView(lockAll, lp1);

            Button pauseAll = solidButton("Pause All", "#27272A", C_TEXT);
            pauseAll.setOnClickListener(v -> {
                DeviceOwnerPolicyManager.releaseHardeningPolicies(this);
                Toast.makeText(this, "All Device Owner locks paused", Toast.LENGTH_SHORT).show();
                renderTab(TAB_DEVICE_OWNER);
            });
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp2.setMargins(10, 0, 0, 0);
            btnRow.addView(pauseAll, lp2);
        } else {
            Button guide = solidButton("Setup Guide", C_GREEN, "#0D0D0F");
            guide.setOnClickListener(v -> showDeviceOwnerSetupDialog());
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp1.setMargins(0, 0, 10, 0);
            btnRow.addView(guide, lp1);

            Button copyCmd = solidButton("Copy ADB", "#27272A", C_TEXT);
            copyCmd.setOnClickListener(v -> {
                copyToClipboard("ADB Device Owner Command", DeviceOwnerPolicyManager.getAdbProvisionCommand(this));
                Toast.makeText(this, "ADB command copied", Toast.LENGTH_SHORT).show();
            });
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp2.setMargins(10, 0, 0, 0);
            btnRow.addView(copyCmd, lp2);
        }
        hero.addView(btnRow);
        page.addView(hero);

        if (!isOwner) return;

        // Group 1: Reset & Removal
        addSectionLabel(page, "RESET & REMOVAL");
        LinearLayout g1 = groupCard();
        addDeviceOwnerLockRow(g1, false, DeviceOwnerPolicyManager.POL_FACTORY_RESET,
                "Block Factory Reset", "Disables Erase All Data in Settings");
        addDeviceOwnerLockRow(g1, true, DeviceOwnerPolicyManager.POL_NETWORK_RESET,
                "Block Network Reset", "Protects Wi-Fi, Mobile & Bluetooth settings");
        addDeviceOwnerLockRow(g1, true, DeviceOwnerPolicyManager.POL_UNINSTALL,
                "Block App Uninstall", "Prevents removing this app");
        addDeviceOwnerLockRow(g1, true, DeviceOwnerPolicyManager.POL_SAFE_BOOT,
                "Block Safe Mode", "Stops Safe Boot security bypass");
        page.addView(g1);

        // Group 2: Network & Location
        addSectionLabel(page, "NETWORK & LOCATION");
        LinearLayout g2 = groupCard();
        addDeviceOwnerLockRow(g2, false, DeviceOwnerPolicyManager.POL_AIRPLANE,
                "Block Airplane Mode", "Keeps cellular signal active");
        addDeviceOwnerLockRow(g2, true, DeviceOwnerPolicyManager.POL_LOCATION,
                "Block Turning GPS Off", "Locks Location service ON");
        addDeviceOwnerLockRow(g2, true, DeviceOwnerPolicyManager.POL_MOBILE_NET,
                "Block Mobile Data / APN Changes", "Prevents disabling data or altering APN");
        page.addView(g2);

        // Group 3: Advanced Tamper Defense
        addSectionLabel(page, "ADVANCED TAMPER DEFENSE");
        LinearLayout g3 = groupCard();
        addDeviceOwnerLockRow(g3, false, DeviceOwnerPolicyManager.POL_ADD_USER,
                "Block Guest / New Users", "Stops creating secondary profiles");
        addDeviceOwnerLockRow(g3, true, DeviceOwnerPolicyManager.POL_APPS_CONTROL,
                "Block Force Stop / Clear Data", "Locks app management controls");
        addDeviceOwnerLockRow(g3, true, DeviceOwnerPolicyManager.POL_USB_ADB,
                "Block USB / ADB & File Transfer", "Pause to reconnect USB debugging cable");
        page.addView(g3);
    }

    private void showDeviceOwnerSetupDialog() {
        String cmd = DeviceOwnerPolicyManager.getAdbProvisionCommand(this);
        String msg = "Device Owner locks Settings Factory Reset, Uninstall, Safe Mode, Airplane Mode, GPS Off, Mobile Data/APN changes, Guest Users & USB/ADB — without removing Android, Xiaomi, or Google Find My Device.\n\n"
                + "One-time PC setup (no root):\n"
                + "1. Temporarily sign out of Google & Xiaomi accounts (nothing is deleted).\n"
                + "2. Turn on USB Debugging & connect to PC.\n"
                + "3. Run this command:\n\n"
                + cmd + "\n\n"
                + "4. Sign back into your Google & Xiaomi accounts — everything works together.\n\n"
                + "Note: Hardware button Recovery Wipe (Power + Vol Up) cannot be blocked by any non-OEM app; keep Google FRP + Xiaomi Cloud Lock ON as backup.";
        new AlertDialog.Builder(this)
                .setTitle("Device Owner (Anti-Reset) Setup")
                .setMessage(msg)
                .setPositiveButton("Copy Command", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("ADB Device Owner Command", cmd));
                    }
                    Toast.makeText(this, "ADB command copied", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showRelaySecretDialog(AntiTheftConfig cfg) {
        EditText input = new EditText(this);
        input.setHint("Paste Apps Script RELAY_SECRET");
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setText(cfg.getAppsScriptSecret());
        input.setTextColor(Color.parseColor(C_TEXT));
        input.setHintTextColor(Color.parseColor(C_DIM));
        input.setPadding(48, 32, 48, 24);
        new AlertDialog.Builder(this)
                .setTitle("Email Relay Secret (On-Device)")
                .setMessage("Stored encrypted on this phone only. Must match RELAY_SECRET in your Google Apps Script properties.")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Clear", (d, w) -> {
                    cfg.setAppsScriptSecret("");
                    Toast.makeText(this, "Relay secret cleared", Toast.LENGTH_SHORT).show();
                    renderTab(TAB_SETTINGS);
                })
                .setPositiveButton("Save", (d, w) -> {
                    String val = input.getText() != null ? input.getText().toString().trim() : "";
                    cfg.setAppsScriptSecret(val);
                    Toast.makeText(this, val.isEmpty() ? "Relay secret cleared" : "Relay secret saved securely", Toast.LENGTH_SHORT).show();
                    renderTab(TAB_SETTINGS);
                })
                .show();
    }

    private void showMasterResetDialog() {
        CheckBox revokePermsBox = new CheckBox(this);
        revokePermsBox.setText("Also revoke Camera/Mic/Location/SMS permissions (Android 13+)");
        revokePermsBox.setTextColor(Color.parseColor(C_TEXT));
        revokePermsBox.setChecked(true);
        revokePermsBox.setPadding(48, 24, 48, 8);

        new AlertDialog.Builder(this)
                .setTitle("Deactivate & Reset All?")
                .setMessage("This stops monitoring, siren, watchdog, disables all security guards & Accessibility Power Guard, and returns the app to standby.\n\nNotifications and all Device Owner locks will stay active.")
                .setView(revokePermsBox)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Deactivate All", (d, w) -> performMasterReset(revokePermsBox.isChecked()))
                .show();
    }

    private void performMasterReset(boolean revokeRuntimePerms) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        cfg.setProtectionArmed(false);
        cfg.setFakeShutdownActive(false);
        cfg.setRemoteWipeEnabled(false);
        cfg.setTrackingEnabled(false);
        cfg.setIntruderEnabled(false);
        cfg.setSimWatchdogEnabled(false);
        cfg.setRemoteControlEnabled(false);
        cfg.setSnatchGuardEnabled(false);
        cfg.setChargerGuardEnabled(false);
        cfg.setGeofenceEnabled(false);
        cfg.setLastGaspEnabled(false);

        // Preserve all Device Owner locks & settings untouched!
        SirenManager.stopSiren(this);
        AntiTheftMonitorService.startRemoteListener(this);
        AntiTheftWatchdogWorker.schedulePeriodic(this);

        // Only remove Device Admin when NOT Device Owner (preserve Device Owner strictly)
        try {
            if (!DeviceOwnerPolicyManager.isDeviceOwner(this)) {
                DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
                if (dpm != null && dpm.isAdminActive(AntiTheftDeviceAdminReceiver.getComponentName(this))) {
                    dpm.removeActiveAdmin(AntiTheftDeviceAdminReceiver.getComponentName(this));
                }
            }
        } catch (Throwable ignored) {
        }

        // Disable Accessibility Power Guard cleanly (API 24+)
        PowerMenuAccessibilityService.disableSelfIfConnected();

        cfg.appendActivityLog("Master reset: guards off (Notifications & Device Owner preserved)");
        final android.content.Context appCtxForReset = getApplicationContext();
        com.notrack.stealth.core.SafeExecutor.runIo("master-reset-fcm-alert", () -> {
            com.notrack.stealth.remote.FirebaseTelemetryClient.pushAlertEvent(
                    appCtxForReset,
                    "MASTER_RESET",
                    "All guards were deactivated & reset from app (Notifications & Device Owner kept)",
                    null
            );
            com.notrack.stealth.remote.FirebaseTelemetryClient.pushHeartbeat(appCtxForReset);
        });

        if (revokeRuntimePerms && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            List<String> perms = new ArrayList<>();
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            perms.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
            perms.add(Manifest.permission.CAMERA);
            perms.add(Manifest.permission.RECORD_AUDIO);
            perms.add(Manifest.permission.READ_PHONE_STATE);
            perms.add(Manifest.permission.READ_PHONE_NUMBERS);
            perms.add(Manifest.permission.RECEIVE_SMS);
            perms.add(Manifest.permission.SEND_SMS);
            // POST_NOTIFICATIONS intentionally preserved so alerts & notifications never stop!
            try {
                revokeSelfPermissionsOnKill(perms);
                Toast.makeText(this, "Reset done (Notifications & Device Owner kept). Reopen app.", Toast.LENGTH_LONG).show();
                finishAffinity();
                return;
            } catch (Throwable t) {
                openAppInfoSettings();
                return;
            }
        } else if (revokeRuntimePerms) {
            Toast.makeText(this, "Reset done (Notifications & Device Owner kept). Revoke other perms in App Info.", Toast.LENGTH_LONG).show();
            openAppInfoSettings();
            return;
        }

        AntiTheftMonitorService.checkAndNotifyPermissionHealth(this, false);
        Toast.makeText(this, "Guards off (Notifications & Device Owner kept)", Toast.LENGTH_SHORT).show();
        renderTab(TAB_SETTINGS);
    }

    private void startGuidedRestore() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        cfg.setTrackingEnabled(true);
        cfg.setIntruderEnabled(true);
        cfg.setSimWatchdogEnabled(true);
        cfg.setRemoteControlEnabled(true);
        cfg.appendActivityLog("Guided restore started");
        AntiTheftMonitorService.checkAndNotifyPermissionHealth(this);

        if (!hasCoreRuntimePermissions()) {
            Toast.makeText(this, "Step 1/3: Tap Allow for required permissions", Toast.LENGTH_SHORT).show();
            requestCoreRuntimePermissions();
            return;
        }
        if (!AntiTheftDeviceAdminReceiver.isAdminActive(this)) {
            Toast.makeText(this, "Step 2/3: Activate Device Admin", Toast.LENGTH_SHORT).show();
            openDeviceAdminSettings();
            return;
        }
        if (!PowerMenuAccessibilityService.isServiceConnected()) {
            Toast.makeText(this, "Step 3/3: Turn on Accessibility Power Guard", Toast.LENGTH_SHORT).show();
            openAccessibilitySettings();
            return;
        }
        handleArmToggle(isDeviceScreenLockSet());
    }

    private void openAppInfoSettings() {
        awaitingExternalIntent = true;
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            awaitingExternalIntent = false;
            Toast.makeText(this, "Open Settings → Apps → " + getString(R.string.app_name), Toast.LENGTH_SHORT).show();
        }
    }

    private void openAccessibilitySettings() {
        awaitingExternalIntent = true;
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Throwable t) {
            awaitingExternalIntent = false;
            Toast.makeText(this, "Open Settings → Accessibility", Toast.LENGTH_SHORT).show();
        }
    }

    private void openDeviceAdminSettings() {
        awaitingExternalIntent = true;
        if (!AntiTheftDeviceAdminReceiver.isAdminActive(this)) {
            try {
                Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AntiTheftDeviceAdminReceiver.getComponentName(this));
                intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.device_admin_description));
                startActivityForResult(intent, REQ_DEVICE_ADMIN);
                return;
            } catch (Throwable ignored) {
            }
        }

        // Open Android's Device Admin Apps list directly (works on Xiaomi MIUI/HyperOS & AOSP)
        Intent[] fallbacks = {
                new Intent().setComponent(new android.content.ComponentName(
                        "com.android.settings", "com.android.settings.Settings$DeviceAdminSettingsActivity")),
                new Intent().setComponent(new android.content.ComponentName(
                        "com.android.settings", "com.android.settings.DeviceAdminSettings")),
                new Intent().setComponent(new android.content.ComponentName(
                        "com.android.settings", "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminSettings")),
                new Intent(Settings.ACTION_SECURITY_SETTINGS),
                new Intent(Settings.ACTION_PRIVACY_SETTINGS),
                new Intent(Settings.ACTION_SETTINGS)
        };
        for (Intent candidate : fallbacks) {
            try {
                startActivity(candidate);
                return;
            } catch (Throwable ignored) {
            }
        }
        awaitingExternalIntent = false;
        Toast.makeText(this, "Open Settings → Privacy/Security → Device admin apps", Toast.LENGTH_LONG).show();
    }

    private void openScreenLockSettings() {
        awaitingExternalIntent = true;
        try {
            startActivity(new Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            } catch (Throwable ignored) {
                awaitingExternalIntent = false;
            }
        }
    }

    private boolean isDeviceScreenLockSet() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isDeviceSecure();
    }

    private boolean hasCoreRuntimePermissions() {
        String[] perms = {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.SEND_SMS
        };
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private boolean hasBackgroundLocation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true;
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCoreRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        String[] perms = {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.SEND_SMS
        };
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) needed.add(p);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_NUMBERS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_PHONE_NUMBERS);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            awaitingExternalIntent = true;
            requestPermissions(needed.toArray(new String[0]), REQ_CORE_PERMISSIONS);
        }
    }

    private void requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            awaitingExternalIntent = true;
            requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOCATION);
        }
    }

    @SuppressLint("BatteryLife")
    private void requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isBatteryOptimizationIgnored()) {
            awaitingExternalIntent = true;
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        }
    }

    private boolean isBatteryOptimizationIgnored() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void triggerUpdateCheck() {
        UpdateManager.checkInAppUpdate(this, new UpdateManager.UpdateCheckCallback() {
            @Override
            public void onCheckStarted() {
                if (mUpdateStatusView != null) mUpdateStatusView.setText("Checking...");
            }

            @Override
            public void onUpdateAvailable(UpdateManager.UpdateInfo info) {
                if (mUpdateStatusView != null) {
                    if (UpdateManager.canSilentInstall(MainActivity.this)) {
                        mUpdateStatusView.setText("Auto-updating to v" + info.serverVersionName + " silently...");
                    } else {
                        mUpdateStatusView.setText("Update v" + info.serverVersionName + " available (check notification).");
                    }
                }
            }

            @Override
            public void onAlreadyUpToDate(UpdateManager.UpdateInfo info) {
                if (mUpdateStatusView != null) {
                    mUpdateStatusView.setText("Up to date (v" + info.currentVersionName + ")");
                }
            }

            @Override
            public void onError(String errorMessage) {
                if (mUpdateStatusView != null) {
                    mUpdateStatusView.setText("Offline: " + errorMessage);
                }
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CORE_PERMISSIONS) {
            SimMonitorManager.captureBaseline(this);
        }
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            AntiTheftMonitorService.ensureAlertChannel(this);
            if (!granted) {
                Toast.makeText(this, "Enable Notifications in system settings", Toast.LENGTH_SHORT).show();
                openNotificationSettings();
                return;
            }
        }
        AntiTheftMonitorService.checkAndNotifyPermissionHealth(this, false);
        renderTab(currentTab);
    }

    private void buildModeWelcomeScreen(LinearLayout page, AntiTheftConfig cfg) {
        // Subtle intro header
        TextView eyebrow = new TextView(this);
        eyebrow.setText("WELCOME TO STEALTH SECURITY");
        eyebrow.setTextColor(Color.parseColor(C_GREEN));
        eyebrow.setTextSize(11);
        eyebrow.setTypeface(Typeface.DEFAULT_BOLD);
        eyebrow.setLetterSpacing(0.10f);
        eyebrow.setPadding(8, 18, 8, 8);
        page.addView(eyebrow);

        TextView heroTitle = new TextView(this);
        heroTitle.setText("Protect this phone in seconds");
        heroTitle.setTextColor(Color.parseColor(C_TEXT));
        heroTitle.setTextSize(26);
        heroTitle.setTypeface(Typeface.DEFAULT_BOLD);
        heroTitle.setPadding(8, 0, 8, 10);
        page.addView(heroTitle);

        TextView heroSub = new TextView(this);
        heroSub.setText("Choose how this phone should be managed. Every phone keeps its own private, isolated data.");
        heroSub.setTextColor(Color.parseColor(C_MUTED));
        heroSub.setTextSize(13);
        heroSub.setPadding(8, 0, 8, 28);
        page.addView(heroSub);

        // PRIMARY PROMINENT CARD: Join Family
        LinearLayout famCard = new LinearLayout(this);
        famCard.setOrientation(LinearLayout.VERTICAL);
        famCard.setBackground(rounded(C_EMERALD_BG, C_EMERALD_BORDER, 26, 2));
        famCard.setPadding(42, 42, 42, 40);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.setMargins(0, 0, 0, 22);
        famCard.setLayoutParams(flp);

        TextView famPill = new TextView(this);
        famPill.setText("RECOMMENDED  •  SIMPLE 1-SCREEN MODE");
        famPill.setTextColor(Color.parseColor(C_GREEN));
        famPill.setTextSize(10);
        famPill.setTypeface(Typeface.DEFAULT_BOLD);
        famPill.setLetterSpacing(0.08f);
        famCard.addView(famPill);

        TextView famHeading = new TextView(this);
        famHeading.setText("Join Family");
        famHeading.setTextColor(Color.parseColor(C_TEXT));
        famHeading.setTextSize(22);
        famHeading.setTypeface(Typeface.DEFAULT_BOLD);
        famHeading.setPadding(0, 12, 0, 6);
        famCard.addView(famHeading);

        TextView famDesc = new TextView(this);
        famDesc.setText("Enter your Family Join Code from the Admin Dashboard. All security guards, email alerts & SMS protection turn ON automatically.");
        famDesc.setTextColor(Color.parseColor(C_MUTED));
        famDesc.setTextSize(12);
        famDesc.setPadding(0, 0, 0, 14);
        famCard.addView(famDesc);

        EditText nameInput = addInput(famCard, "YOUR NAME / PHONE LABEL (auto-saved)", "e.g. Sister's Phone",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, cfg.getLastMemberLabel());
        EditText codeInput = addInput(famCard, "FAMILY JOIN CODE", "e.g. FAM-4829",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, "");

        TextView errText = new TextView(this);
        errText.setTextColor(Color.parseColor(C_RED));
        errText.setTextSize(12);
        errText.setPadding(0, 10, 0, 10);
        errText.setVisibility(View.GONE);
        famCard.addView(errText);

        Button joinBtn = solidButton("Connect to Family", C_GREEN, "#062118");
        joinBtn.setOnClickListener(v -> {
            String code = codeInput.getText() != null ? codeInput.getText().toString().trim() : "";
            String label = nameInput.getText() != null ? nameInput.getText().toString().trim() : "";
            if (code.isEmpty()) {
                errText.setText("Enter the Family Join Code from Admin Dashboard.");
                errText.setVisibility(View.VISIBLE);
                return;
            }
            errText.setVisibility(View.GONE);
            joinBtn.setEnabled(false);
            joinBtn.setText("Connecting...");
            com.notrack.stealth.core.SafeExecutor.runIo("welcome-join-family", () -> {
                String err = com.notrack.stealth.remote.FirebaseTelemetryClient.joinFamily(this, code, label);
                runOnUiThread(() -> {
                    joinBtn.setEnabled(true);
                    joinBtn.setText("Connect to Family");
                    if (err == null) {
                        forceShowWelcome = false;
                        adminTempUnlocked = false;
                        Toast.makeText(this, "Connected to Family! Protection active.", Toast.LENGTH_LONG).show();
                        renderTab(TAB_HOME);
                    } else {
                        errText.setText(err);
                        errText.setVisibility(View.VISIBLE);
                    }
                });
            });
        });
        LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        jlp.setMargins(0, 18, 0, 0);
        famCard.addView(joinBtn, jlp);
        page.addView(famCard);

        // SECONDARY OPTION: Manual Control
        LinearLayout manualCard = groupCard();
        manualCard.setPadding(36, 30, 36, 30);

        TextView mTitle = new TextView(this);
        mTitle.setText("Manual Control");
        mTitle.setTextColor(Color.parseColor(C_TEXT));
        mTitle.setTextSize(16);
        mTitle.setTypeface(Typeface.DEFAULT_BOLD);
        manualCard.addView(mTitle);

        TextView mDesc = new TextView(this);
        mDesc.setText("Full standalone control with all tabs (Home, Security, Log, Settings & Device Owner) for your personal phone.");
        mDesc.setTextColor(Color.parseColor(C_DIM));
        mDesc.setTextSize(12);
        mDesc.setPadding(0, 6, 0, 18);
        manualCard.addView(mDesc);

        Button manualBtn = outlineButton("Continue in Manual Mode");
        manualBtn.setOnClickListener(v -> {
            forceShowWelcome = false;
            cfg.setModeChosen(true);
            cfg.setAppMode("personal");
            adminTempUnlocked = false;
            com.notrack.stealth.core.SafeExecutor.runIo("manual-mode-hb", () ->
                    com.notrack.stealth.remote.FirebaseTelemetryClient.pushHeartbeat(this));
            renderTab(TAB_HOME);
        });
        manualCard.addView(manualBtn);
        page.addView(manualCard);

        TextView note = new TextView(this);
        note.setText("Device ID: " + cfg.getDeviceId() + "  •  You can switch modes anytime in Settings.");
        note.setTextColor(Color.parseColor(C_DIM));
        note.setTextSize(11);
        note.setGravity(Gravity.CENTER);
        note.setPadding(16, 26, 16, 16);
        page.addView(note);
    }

    private void confirmLeaveFamily(AntiTheftConfig cfg) {
        new AlertDialog.Builder(this)
                .setTitle("Disconnect from Family?")
                .setMessage("This phone will be removed immediately from " + cfg.getFamilyName()
                        + " (" + cfg.getFamilyId() + "), guards will turn OFF, and runtime permissions will be reset.\n\nNotifications and Device Owner locks stay preserved.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Disconnect & Reset", (d, w) -> {
                    final String oldFamId = cfg.getFamilyId();
                    cfg.clearFamilyMembership();
                    cfg.setModeChosen(false);
                    forceShowWelcome = true;
                    adminTempUnlocked = false;
                    resetGuardsAndPermissionsPreserveOwnerAndNotif(this, false);
                    com.notrack.stealth.core.SafeExecutor.runIo("leave-family", () ->
                            com.notrack.stealth.remote.FirebaseTelemetryClient.leaveFamily(this, oldFamId));
                    Toast.makeText(this, "Disconnected & reset (Notifications & Device Owner kept)", Toast.LENGTH_LONG).show();
                    renderTab(TAB_HOME);
                })
                .show();
    }

    /**
     * Publicly callable clean reset used when a user leaves a family OR when a family node
     * is deleted from Firebase. Always preserves Notifications & Device Owner locks.
     */
    public static void resetGuardsAndPermissionsPreserveOwnerAndNotif(Context ctx, boolean silentBackground) {
        Context app = ctx.getApplicationContext();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(app);
        cfg.setProtectionArmed(false);
        cfg.setFakeShutdownActive(false);
        cfg.setRemoteWipeEnabled(false);
        cfg.setTrackingEnabled(false);
        cfg.setIntruderEnabled(false);
        cfg.setSimWatchdogEnabled(false);
        cfg.setRemoteControlEnabled(false);
        cfg.setSnatchGuardEnabled(false);
        cfg.setChargerGuardEnabled(false);
        cfg.setGeofenceEnabled(false);
        cfg.setLastGaspEnabled(false);

        SirenManager.stopSiren(app);
        AntiTheftMonitorService.stopProtection(app);
        AntiTheftWatchdogWorker.cancel(app);

        try {
            if (!DeviceOwnerPolicyManager.isDeviceOwner(app)) {
                DevicePolicyManager dpm = (DevicePolicyManager) app.getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (dpm != null && dpm.isAdminActive(AntiTheftDeviceAdminReceiver.getComponentName(app))) {
                    dpm.removeActiveAdmin(AntiTheftDeviceAdminReceiver.getComponentName(app));
                }
            }
        } catch (Throwable ignored) {
        }

        PowerMenuAccessibilityService.disableSelfIfConnected();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                List<String> perms = new ArrayList<>();
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
                perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
                perms.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
                perms.add(Manifest.permission.CAMERA);
                perms.add(Manifest.permission.RECORD_AUDIO);
                perms.add(Manifest.permission.READ_PHONE_STATE);
                perms.add(Manifest.permission.READ_PHONE_NUMBERS);
                perms.add(Manifest.permission.RECEIVE_SMS);
                perms.add(Manifest.permission.SEND_SMS);
                // POST_NOTIFICATIONS intentionally preserved!
                app.revokeSelfPermissionsOnKill(perms);
            } catch (Throwable ignored) {
            }
        }
        // Keep lightweight listener alive after reset so health alerts & observers never die!
        AntiTheftMonitorService.startRemoteListener(app);
        AntiTheftMonitorService.resetHealthAlertStateAndRefresh(app);
        if (!silentBackground) {
            cfg.appendActivityLog("Family disconnected: guards & perms reset (Notifications & Device Owner kept)");
        }
    }

    private void openAdminAccessFromMember() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isDeviceSecure()) {
            Intent confirm = km.createConfirmDeviceCredentialIntent(
                    "Admin Access",
                    "Unlock with your phone screen lock to open manual controls"
            );
            if (confirm != null) {
                awaitingAppUnlock = true;
                startActivityForResult(confirm, REQ_ADMIN_ACCESS_UNLOCK);
                return;
            }
        }
        adminTempUnlocked = true;
        renderTab(TAB_HOME);
        Toast.makeText(this, "Manual controls unlocked", Toast.LENGTH_SHORT).show();
    }

    private void buildMemberModeScreen(LinearLayout page, AntiTheftConfig cfg) {
        com.notrack.stealth.core.PermissionHealthHelper.Status health =
                com.notrack.stealth.core.PermissionHealthHelper.check(this);
        boolean adminOk = AntiTheftDeviceAdminReceiver.isAdminActive(this);
        boolean accOk = PowerMenuAccessibilityService.isServiceConnected();
        boolean allReady = health.allOk() && cfg.isProtectionArmed();
        List<String> missingHealth = health.missingLabels();

        // Refresh family roster at most once per 30s (prevents render loops & UI jank)
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastRosterRefreshMs >= 30_000L) {
            lastRosterRefreshMs = nowMs;
            com.notrack.stealth.core.SafeExecutor.runIo("refresh-family-roster", () -> {
                org.json.JSONObject fresh = com.notrack.stealth.remote.FirebaseTelemetryClient.fetchFamilyOverview(this);
                if (fresh == null && !AntiTheftConfig.getInstance(this).isFamilyMemberMode()) {
                    runOnUiThread(() -> {
                        forceShowWelcome = true;
                        adminTempUnlocked = false;
                        renderTab(TAB_HOME);
                    });
                }
            });
        }

        // PROACTIVE TOP ALERT BANNER whenever ANY permission/switch is OFF (whole card clickable!)
        if (!health.allOk()) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.VERTICAL);
            banner.setBackground(rounded(C_WARN_BG, C_WARN_BORDER, 22, 2));
            banner.setPadding(36, 32, 36, 32);
            banner.setClickable(true);
            banner.setFocusable(true);
            banner.setOnClickListener(v -> {
                if (!health.notificationsEnabled) {
                    requestOrOpenNotificationPermission();
                } else if (!health.smsGranted || !health.locationGranted) {
                    requestCoreRuntimePermissions();
                } else if (!health.gpsEnabled) {
                    awaitingExternalIntent = true;
                    try {
                        startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                    } catch (Throwable t) {
                        awaitingExternalIntent = false;
                    }
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.setMargins(0, 0, 0, 18);
            banner.setLayoutParams(blp);

            TextView bTitle = new TextView(this);
            bTitle.setText("⚠  ACTION REQUIRED  •  " + android.text.TextUtils.join(", ", missingHealth));
            bTitle.setTextColor(Color.parseColor(C_WARN_TEXT));
            bTitle.setTextSize(12);
            bTitle.setTypeface(Typeface.DEFAULT_BOLD);
            banner.addView(bTitle);

            TextView bSub = new TextView(this);
            bSub.setText("Tap anywhere here to fix and restore protection.");
            bSub.setTextColor(Color.parseColor("#FDE68A"));
            bSub.setTextSize(12);
            bSub.setPadding(0, 6, 0, 0);
            banner.addView(bSub);
            page.addView(banner);
        }

        // MODERN HERO SHIELD CARD
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(rounded(allReady ? C_EMERALD_BG : C_SURFACE,
                allReady ? C_EMERALD_BORDER : C_BORDER, 26, 2));
        hero.setPadding(42, 44, 42, 40);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(0, 0, 0, 10);
        hero.setLayoutParams(hlp);

        TextView badge = new TextView(this);
        badge.setText("FAMILY PROTECTION  •  " + cfg.getFamilyName().toUpperCase(java.util.Locale.US));
        badge.setTextColor(Color.parseColor(allReady ? C_GREEN : C_MUTED));
        badge.setTextSize(10);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setLetterSpacing(0.08f);
        hero.addView(badge);

        TextView statusDot = new TextView(this);
        statusDot.setText(allReady ? "●  Protection ON" : "●  Setup Incomplete");
        statusDot.setTextColor(Color.parseColor(allReady ? C_GREEN : C_WARN_TEXT));
        statusDot.setTextSize(14);
        statusDot.setTypeface(Typeface.DEFAULT_BOLD);
        statusDot.setPadding(0, 18, 0, 6);
        hero.addView(statusDot);

        TextView headline = new TextView(this);
        headline.setText(allReady ? "This phone is protected" : "Tap to finish protection");
        headline.setTextColor(Color.parseColor(C_TEXT));
        headline.setTextSize(23);
        headline.setTypeface(Typeface.DEFAULT_BOLD);
        headline.setPadding(0, 0, 0, 8);
        hero.addView(headline);

        String labelText = cfg.getMemberLabel().isEmpty() ? cfg.getDeviceId() : cfg.getMemberLabel();
        TextView sub = new TextView(this);
        sub.setText(labelText + "  •  Code " + cfg.getFamilyId() + "  •  All anti-theft guards active");
        sub.setTextColor(Color.parseColor(C_MUTED));
        sub.setTextSize(12);
        sub.setPadding(0, 0, 0, 26);
        hero.addView(sub);

        if (!health.notificationsEnabled) {
            Button bNotif = solidButton("Turn On Notifications", C_WARN_TEXT, "#1C1305");
            bNotif.setOnClickListener(v -> requestOrOpenNotificationPermission());
            hero.addView(bNotif);
        } else if (!health.smsGranted || !health.locationGranted) {
            Button bPerms = solidButton("Allow SMS & Location", C_GREEN, "#062118");
            bPerms.setOnClickListener(v -> requestCoreRuntimePermissions());
            hero.addView(bPerms);
        } else if (!health.gpsEnabled) {
            Button bGps = solidButton("Turn On GPS", C_GREEN, "#062118");
            bGps.setOnClickListener(v -> {
                awaitingExternalIntent = true;
                try {
                    startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                } catch (Throwable t) {
                    awaitingExternalIntent = false;
                }
            });
            hero.addView(bGps);
        } else if (!cfg.isProtectionArmed()) {
            Button bArm = solidButton("Activate Protection", C_GREEN, "#062118");
            bArm.setOnClickListener(v -> {
                cfg.setProtectionArmed(true);
                AntiTheftMonitorService.startProtection(this);
                renderTab(TAB_HOME);
            });
            hero.addView(bArm);
        }
        page.addView(hero);

        // ONE-TAP PROTECTION HEALTH CHECKLIST
        addSectionLabel(page, "PROTECTION HEALTH");
        LinearLayout st = groupCard();
        addNavRow(st, "Notifications", health.notificationsEnabled ? "On" : "Fix",
                health.notificationsEnabled, v -> requestOrOpenNotificationPermission());
        st.addView(hairline());
        addNavRow(st, "SMS & Location", (health.smsGranted && health.locationGranted) ? "On" : "Fix",
                health.smsGranted && health.locationGranted, v -> requestCoreRuntimePermissions());
        st.addView(hairline());
        addNavRow(st, "GPS Switch", health.gpsEnabled ? "On" : "Fix", health.gpsEnabled, v -> {
            awaitingExternalIntent = true;
            try {
                startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            } catch (Throwable t) {
                awaitingExternalIntent = false;
            }
        });
        st.addView(hairline());
        addNavRow(st, "Device Admin", adminOk ? "Active" : "Optional", adminOk, v -> openDeviceAdminSettings());
        st.addView(hairline());
        addNavRow(st, "Power Menu Guard", accOk ? "Active" : "Optional", accOk, v -> openAccessibilitySettings());
        page.addView(st);

        // VISIBLE FAMILY ROSTER (shows Admin + all connected member devices)
        addSectionLabel(page, "CONNECTED FAMILY");
        LinearLayout rosterCard = groupCard();
        addInfoRow(rosterCard, "Admin", cfg.getFamilyName() + " (" + cfg.getFamilyId() + ")");
        String cachedJson = cfg.getFamilyRosterJson();
        if (!cachedJson.isEmpty()) {
            try {
                org.json.JSONObject obj = new org.json.JSONObject(cachedJson);
                org.json.JSONArray arr = obj.optJSONArray("members");
                if (arr != null && arr.length() > 0) {
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject m = arr.optJSONObject(i);
                        if (m == null) continue;
                        rosterCard.addView(hairline());
                        String id = m.optString("device_id", "");
                        String mLabel = m.optString("label", id);
                        String model = m.optString("model", "");
                        boolean isMe = id.equals(cfg.getDeviceId());
                        addInfoRow(rosterCard, isMe ? (mLabel + " (You)") : mLabel,
                                model.isEmpty() ? "Connected" : model);
                    }
                }
            } catch (Throwable ignored) {
            }
        } else {
            rosterCard.addView(hairline());
            addInfoRow(rosterCard, labelText + " (You)", "Connected");
        }
        rosterCard.addView(hairline());
        addNavRow(rosterCard, "Refresh Family List", "Sync", true, v -> {
            lastRosterRefreshMs = System.currentTimeMillis();
            Toast.makeText(this, "Refreshing family list...", Toast.LENGTH_SHORT).show();
            com.notrack.stealth.core.SafeExecutor.runIo("manual-roster-refresh", () -> {
                com.notrack.stealth.remote.FirebaseTelemetryClient.fetchFamilyOverview(this);
                runOnUiThread(() -> {
                    Toast.makeText(this, "Family list synced", Toast.LENGTH_SHORT).show();
                    renderTab(TAB_HOME);
                });
            });
        });
        page.addView(rosterCard);

        // CLEAN FOOTER ACTION — Disconnect / Leave Family (no SMS Stop button inside phone app!)
        addSectionLabel(page, "FAMILY");
        LinearLayout actions = groupCard();
        addNavRow(actions, "Disconnect / Leave Family", "Leave", false, v -> confirmLeaveFamily(cfg));
        page.addView(actions);
    }

    private void showJoinFamilyDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 28, 48, 12);

        EditText codeInput = new EditText(this);
        codeInput.setHint("Family Join Code (e.g. FAM-4829)");
        codeInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        form.addView(codeInput);

        EditText labelInput = new EditText(this);
        labelInput.setHint("Phone Name (e.g. Sister's Phone)");
        labelInput.setPadding(labelInput.getPaddingLeft(), 28, labelInput.getPaddingRight(), labelInput.getPaddingBottom());
        form.addView(labelInput);

        new AlertDialog.Builder(this)
                .setTitle("Join Family (Simple Mode)")
                .setMessage("Enter the Join Code from your Family Admin Web Dashboard. This phone will switch to a simple 1-screen mode and inherit Admin email & SMS settings automatically.")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Join Family", (d, w) -> {
                    String code = codeInput.getText() != null ? codeInput.getText().toString().trim() : "";
                    String label = labelInput.getText() != null ? labelInput.getText().toString().trim() : "";
                    Toast.makeText(this, "Connecting to family...", Toast.LENGTH_SHORT).show();
                    com.notrack.stealth.core.SafeExecutor.runIo("join-family", () -> {
                        String err = com.notrack.stealth.remote.FirebaseTelemetryClient.joinFamily(this, code, label);
                        runOnUiThread(() -> {
                            if (err == null) {
                                adminTempUnlocked = false;
                                Toast.makeText(this, "Connected to Family! Simple Mode active.", Toast.LENGTH_LONG).show();
                                renderTab(TAB_HOME);
                            } else {
                                Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                            }
                        });
                    });
                })
                .show();
    }

    private void showSetEmergencyWebPinDialog() {
        EditText input = new EditText(this);
        input.setHint("Enter memorable 4–12 digit/char PIN");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setPadding(48, 36, 48, 24);
        new AlertDialog.Builder(this)
                .setTitle("Emergency Web PIN")
                .setMessage("Use this memorable PIN to unlock your Web Map Dashboard from any borrowed phone if your phone is lost.")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save PIN", (d, w) -> {
                    String val = input.getText() != null ? input.getText().toString().trim() : "";
                    if (val.length() < 4) {
                        Toast.makeText(this, "PIN must be at least 4 characters", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
                    cfg.setEmergencyWebPin(val);
                    com.notrack.stealth.core.SafeExecutor.runIo("push-web-pin-hash", () ->
                            com.notrack.stealth.remote.FirebaseTelemetryClient.pushHeartbeat(this));
                    Toast.makeText(this, "Emergency Web PIN saved & synced", Toast.LENGTH_SHORT).show();
                    renderTab(TAB_LOG);
                })
                .show();
    }

    private void copyToClipboard(String label, String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
            }
        } catch (Throwable ignored) {
        }
    }

    private String getShortVersion() {
        try {
            PackageInfo pInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
            return "v" + pInfo.versionName;
        } catch (Exception e) {
            return "v1.0";
        }
    }

    // -------------------------------------------------------------------------
    // Minimal Monochrome UI Primitives
    // -------------------------------------------------------------------------
    private void addSectionLabel(LinearLayout page, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(C_DIM));
        tv.setTextSize(11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.08f);
        tv.setPadding(12, 30, 12, 12);
        page.addView(tv);
    }

    private LinearLayout groupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(C_SURFACE, C_BORDER, 22, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, 8);
        card.setLayoutParams(lp);
        return card;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void addNavRow(LinearLayout parent, String title, String value, boolean ok, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(42, 42, 38, 42);
        row.setMinimumHeight(140);
        row.setClickable(true);
        row.setFocusable(true);
        android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.ColorDrawable pressedBg = new android.graphics.drawable.ColorDrawable(Color.parseColor("#27272A"));
        android.graphics.drawable.ColorDrawable normalBg = new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);
        sld.addState(new int[]{android.R.attr.state_pressed}, pressedBg);
        sld.addState(new int[]{}, normalBg);
        row.setBackground(sld);
        row.setOnClickListener(onClick);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.parseColor(C_TEXT));
        t.setTextSize(14);
        row.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (!value.isEmpty()) {
            TextView v = new TextView(this);
            v.setText(value);
            v.setTextColor(Color.parseColor(ok ? C_GREEN : C_MUTED));
            v.setTextSize(13);
            v.setPadding(0, 0, 14, 0);
            row.addView(v);
        }

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextColor(Color.parseColor(C_DIM));
        chevron.setTextSize(20);
        row.addView(chevron);
        parent.addView(row);
    }

    private void addInfoRow(LinearLayout parent, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(36, 28, 36, 28);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(Color.parseColor(C_MUTED));
        l.setTextSize(13);
        row.addView(l, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(Color.parseColor(C_TEXT));
        v.setTextSize(13);
        row.addView(v);
        parent.addView(row);
    }

    private void addToggleRow(LinearLayout parent, String title, String subtitle, boolean checked,
                              android.widget.CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(36, 26, 28, 26);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.parseColor(C_TEXT));
        t.setTextSize(14);
        textCol.addView(t);

        TextView s = new TextView(this);
        s.setText(subtitle);
        s.setTextColor(Color.parseColor(C_DIM));
        s.setTextSize(12);
        s.setPadding(0, 4, 16, 0);
        textCol.addView(s);

        row.addView(textCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);
        parent.addView(row);
    }

    private EditText addInput(LinearLayout parent, String label, String hint, int type, String initial) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(Color.parseColor(C_MUTED));
        l.setTextSize(12);
        l.setPadding(0, 18, 0, 8);
        parent.addView(l);

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor(C_DIM));
        et.setTextColor(Color.parseColor(C_TEXT));
        et.setTextSize(14);
        et.setInputType(type);
        et.setText(initial);
        et.setPadding(24, 20, 24, 20);
        et.setBackground(rounded(C_BG, C_BORDER, 14, 1));
        parent.addView(et);
        return et;
    }

    private Button solidButton(String text, String bgHex, String textHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(textHex));
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(24, 26, 24, 26);
        int baseColor = Color.parseColor(bgHex);
        int pressedColor = darkenColor(baseColor, 0.78f);
        android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(pressedColor);
        pressed.setCornerRadius(16);
        GradientDrawable normal = rounded(bgHex, bgHex, 16, 0);
        sld.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sld.addState(new int[]{}, normal);
        b.setBackground(sld);
        attachTapFeedback(b);
        return b;
    }

    private Button outlineButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(C_TEXT));
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(24, 26, 24, 26);
        android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, rounded("#27272A", C_GREEN, 16, 2));
        sld.addState(new int[]{}, rounded(C_BG, C_BORDER, 16, 1));
        b.setBackground(sld);
        attachTapFeedback(b);
        return b;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachTapFeedback(Button b) {
        b.setOnTouchListener((v, event) -> {
            int act = event.getAction();
            if (act == android.view.MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.88f).setDuration(80).start();
            } else if (act == android.view.MotionEvent.ACTION_UP || act == android.view.MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start();
            }
            return false;
        });
    }

    private int darkenColor(int color, float factor) {
        int a = Color.alpha(color);
        int r = Math.max(0, Math.round(Color.red(color) * factor));
        int g = Math.max(0, Math.round(Color.green(color) * factor));
        int b = Math.max(0, Math.round(Color.blue(color) * factor));
        return Color.argb(a, r, g, b);
    }

    private View hairline() {
        View v = new View(this);
        v.setBackgroundColor(Color.parseColor(C_BORDER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(36, 0, 36, 0);
        v.setLayoutParams(lp);
        return v;
    }

    private GradientDrawable rounded(String bgHex, String strokeHex, float radius, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(bgHex));
        d.setCornerRadius(radius);
        if (strokePx > 0) d.setStroke(strokePx, Color.parseColor(strokeHex));
        return d;
    }
}
