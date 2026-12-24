package com.notrack.stealth;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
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
import com.notrack.stealth.core.IntegrityGuard;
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
 * Production-grade Anti-Theft Security Console (`anti-theft-base`).
 *
 * Industrial hardening:
 *  - App-Open Screen Lock gate when armed (prevents unauthorized disarm/tampering).
 *  - Zero test/demo clutter on the primary Shield screen.
 *  - Prominent 1-tap Stop Emergency Alarm banner whenever the siren is active.
 *  - Direct 1-click links in Settings to Accessibility, Device Admin, Screen Lock & Battery.
 *  - Configurable live location interval (10s / 30s / 60s / 120s).
 *  - Runtime root/debugger integrity indicator.
 */
public class MainActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 201;
    private static final int REQ_CORE_PERMISSIONS = 301;
    private static final int REQ_BG_LOCATION = 302;
    private static final int REQ_DEVICE_ADMIN = 303;
    private static final int REQ_APP_UNLOCK = 401;

    private static final int TAB_SHIELD = 0;
    private static final int TAB_FEATURES = 1;
    private static final int TAB_ACTIVITY = 2;
    private static final int TAB_SETTINGS = 3;

    private int currentTab = TAB_SHIELD;
    private boolean sessionAuthenticated = false;
    private boolean awaitingAppUnlock = false;

    private FrameLayout contentContainer;
    private final TextView[] navButtons = new TextView[4];
    private TextView mUpdateStatusView;
    private Button mNotifPermBtn;
    private Button mInstallPermBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        buildShell();
        UpdateCheckWorker.schedulePeriodic(this);
        renderTab(TAB_SHIELD);
        UpdateManager.checkForUpdateAsync(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        UpdateManager.setActivityInForeground(true);

        if (!awaitingAppUnlock && shouldRequireAppUnlock()) {
            promptAppUnlock();
            return;
        }
        renderTab(currentTab);
    }

    @Override
    protected void onPause() {
        UpdateManager.setActivityInForeground(false);
        if (!awaitingAppUnlock) {
            sessionAuthenticated = false;
        }
        super.onPause();
    }

    private boolean shouldRequireAppUnlock() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        return cfg.isProtectionArmed() && isDeviceScreenLockSet() && !sessionAuthenticated;
    }

    private void promptAppUnlock() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) return;
        Intent confirm = km.createConfirmDeviceCredentialIntent(
                "Anti-Theft Security",
                "Verify your Screen Lock to access security controls"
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
                renderTab(currentTab);
            } else {
                // Close app if caller fails/cancels device authentication
                finish();
            }
        } else {
            renderTab(currentTab);
        }
    }

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#060B16"));

        // Minimalist Industrial Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(44, 52, 44, 24);
        topBar.setBackgroundColor(Color.parseColor("#0B1120"));

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("AEGIS SHIELD");
        brand.setTextColor(Color.WHITE);
        brand.setTextSize(19);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setLetterSpacing(0.08f);
        titleWrap.addView(brand);

        TextView sub = new TextView(this);
        sub.setText("Enterprise Anti-Theft Guard");
        sub.setTextColor(Color.parseColor("#64748B"));
        sub.setTextSize(11);
        titleWrap.addView(sub);
        topBar.addView(titleWrap, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView versionBadge = new TextView(this);
        versionBadge.setText(getShortVersion());
        versionBadge.setTextColor(Color.parseColor("#38BDF8"));
        versionBadge.setTextSize(11);
        versionBadge.setTypeface(Typeface.DEFAULT_BOLD);
        versionBadge.setPadding(22, 9, 22, 9);
        versionBadge.setBackground(rounded("#0C4A6E", "#0284C7", 30, 1));
        topBar.addView(versionBadge);
        root.addView(topBar);

        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#1E293B"));
        root.addView(divider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1));

        // Scrollable Tab Content Area
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        contentContainer = new FrameLayout(this);
        contentContainer.setPadding(38, 22, 38, 42);
        scroll.addView(contentContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom Navigation Bar
        View navDivider = new View(this);
        navDivider.setBackgroundColor(Color.parseColor("#1E293B"));
        root.addView(navDivider, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1));

        LinearLayout bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(Color.parseColor("#0B1120"));
        bottomNav.setPadding(16, 16, 16, 26);

        String[] labels = {"Shield", "Features", "Activity", "Settings"};
        for (int i = 0; i < 4; i++) {
            final int tabIdx = i;
            TextView tv = new TextView(this);
            tv.setText(labels[i]);
            tv.setTextSize(13);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(0, 16, 0, 16);
            tv.setOnClickListener(v -> renderTab(tabIdx));
            navButtons[i] = tv;
            bottomNav.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(bottomNav);

        setContentView(root);
    }

    private void renderTab(int tab) {
        currentTab = tab;
        for (int i = 0; i < 4; i++) {
            boolean active = (i == tab);
            navButtons[i].setTextColor(active ? Color.parseColor("#38BDF8") : Color.parseColor("#64748B"));
            navButtons[i].setBackground(active ? rounded("#111C32", "#1E3A5F", 20, 1) : null);
        }

        contentContainer.removeAllViews();
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // Prominent global STOP ALARM banner whenever emergency siren is active
        if (SirenManager.isRunning()) {
            LinearLayout alarmBanner = makeCard("#450A0A", "#EF4444", 2);
            addCardTitle(alarmBanner, "EMERGENCY SIREN ACTIVE", "#FCA5A5");
            addBodyText(alarmBanner, "High-volume alarm is currently sounding. Tap below to silence immediately.");
            Button stopBtn = makeButton("STOP ALARM NOW", "#DC2626");
            stopBtn.setOnClickListener(v -> {
                SirenManager.stopSiren(this);
                Toast.makeText(this, "Emergency siren silenced", Toast.LENGTH_SHORT).show();
                renderTab(currentTab);
            });
            alarmBanner.addView(stopBtn);
            page.addView(alarmBanner);
        }

        switch (tab) {
            case TAB_SHIELD:
                buildShieldTab(page);
                break;
            case TAB_FEATURES:
                buildFeaturesTab(page);
                break;
            case TAB_ACTIVITY:
                buildActivityTab(page);
                break;
            case TAB_SETTINGS:
                buildSettingsTab(page);
                break;
        }
        contentContainer.addView(page);
    }

    // -------------------------------------------------------------------------
    // TAB 1: SHIELD (Clean Industrial Status + Guided Setup)
    // -------------------------------------------------------------------------
    private void buildShieldTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        boolean screenLockOk = isDeviceScreenLockSet();
        boolean corePermsOk = hasCoreRuntimePermissions();
        boolean bgLocOk = hasBackgroundLocation();
        boolean adminOk = AntiTheftDeviceAdminReceiver.isAdminActive(this);
        boolean powerGuardOk = PowerMenuAccessibilityService.isServiceConnected();
        boolean batteryOk = isBatteryOptimizationIgnored();
        boolean armed = cfg.isProtectionArmed();

        boolean coreReady = screenLockOk && corePermsOk && adminOk;
        String shieldColor = (armed && coreReady) ? "#10B981" : (coreReady ? "#38BDF8" : "#F59E0B");
        String statusHeadline = (armed && coreReady) ? "DEVICE PROTECTED" : (coreReady ? "READY TO ARM" : "ACTION REQUIRED");
        String statusSub = (armed && coreReady)
                ? "Real-time location (" + cfg.getLocationIntervalSeconds() + "s), power guard & tamper defense active."
                : (!screenLockOk
                ? "Set a phone Screen Lock before enabling Anti-Theft Guard."
                : "Complete the security checklist step below.");

        // Hero Shield Card
        LinearLayout hero = makeCard("#0F172A", shieldColor, 2);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(40, 48, 40, 40);

        TextView badge = new TextView(this);
        badge.setText(armed && coreReady ? "● ACTIVE PROTECTION" : "● STANDBY");
        badge.setTextColor(Color.parseColor(shieldColor));
        badge.setTextSize(11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(24, 9, 24, 9);
        badge.setBackground(rounded("#060B16", shieldColor, 40, 1));
        hero.addView(badge);

        TextView headline = new TextView(this);
        headline.setText(statusHeadline);
        headline.setTextColor(Color.WHITE);
        headline.setTextSize(23);
        headline.setTypeface(Typeface.DEFAULT_BOLD);
        headline.setGravity(Gravity.CENTER);
        headline.setPadding(0, 26, 0, 10);
        hero.addView(headline);

        TextView desc = new TextView(this);
        desc.setText(statusSub);
        desc.setTextColor(Color.parseColor("#94A3B8"));
        desc.setTextSize(13);
        desc.setGravity(Gravity.CENTER);
        desc.setPadding(0, 0, 0, 28);
        hero.addView(desc);

        Button armBtn = makeButton(
                armed ? "Disarm Protection" : "Enable Full Protection",
                armed ? "#DC2626" : (screenLockOk ? "#10B981" : "#D97706")
        );
        armBtn.setOnClickListener(v -> handleArmToggle(screenLockOk));
        hero.addView(armBtn);
        page.addView(hero);

        // Single Next-Step Guided Card
        if (!screenLockOk) {
            page.addView(makeGuidedStepCard(
                    "Step 1 of 6 • Screen Lock Mandatory",
                    "Protect this phone with a PIN, Pattern, or Password before arming.",
                    "Open Screen Lock Settings", "#D97706", v -> openScreenLockSettings()));
        } else if (!corePermsOk) {
            page.addView(makeGuidedStepCard(
                    "Step 2 of 6 • Core Security Permissions",
                    "Grant Location, Camera, Microphone, Phone/SIM & SMS permissions.",
                    "Grant Permissions", "#0F766E", v -> requestCoreRuntimePermissions()));
        } else if (!bgLocOk) {
            page.addView(makeGuidedStepCard(
                    "Step 3 of 6 • Background Location",
                    "Select 'Allow all the time' for continuous tracking when locked.",
                    "Allow Always-On Location", "#0F766E", v -> requestBackgroundLocation()));
        } else if (!adminOk) {
            page.addView(makeGuidedStepCard(
                    "Step 4 of 6 • Device Admin Control",
                    "Enable Device Admin for remote Lock, 2-step Wipe & wrong-PIN capture.",
                    "Open Device Admin Settings", "#2563EB", v -> openDeviceAdminSettings()));
        } else if (!powerGuardOk) {
            page.addView(makeGuidedStepCard(
                    "Step 5 of 6 • Accessibility Power Guard",
                    "Enable 'Anti-Theft Power Guard' in Accessibility to block power-off & Quick Settings.",
                    "Open Accessibility Settings", "#4338CA", v -> openAccessibilitySettings()));
        } else if (!batteryOk) {
            page.addView(makeGuidedStepCard(
                    "Step 6 of 6 • Unrestricted Battery",
                    "Keep background tracking running 24/7 without OEM interruption.",
                    "Disable Battery Optimization", "#4338CA", v -> requestBatteryOptimizationExemption()));
        }

        // Clean Production Diagnostics Grid
        LinearLayout metrics = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(metrics, "Security Posture", "#CBD5E1");
        StringBuilder sb = new StringBuilder();
        sb.append("Device Integrity: ").append(IntegrityGuard.getIntegritySummary(this)).append("\n");
        sb.append("Screen Lock: ").append(screenLockOk ? "SECURED" : "MISSING").append("\n");
        sb.append("Device Admin: ").append(adminOk ? "ACTIVE" : "INACTIVE").append("\n");
        sb.append("Power-Menu Guard: ").append(powerGuardOk ? "ACTIVE" : "OFF").append("\n");
        sb.append("Device Owner (Anti-Reset): ").append(DeviceOwnerPolicyManager.isDeviceOwner(this) ? "ACTIVE" : "NOT PROVISIONED").append("\n");
        sb.append("Location Interval: ").append(cfg.getLocationIntervalSeconds()).append("s (Auto-Sync)\n");
        sb.append("Email Alert Relay: ").append(cfg.isEmailConfigured() ? "CONFIGURED" : "PENDING SETUP");
        addBodyText(metrics, sb.toString());
        page.addView(metrics);
    }

    // -------------------------------------------------------------------------
    // TAB 2: FEATURES
    // -------------------------------------------------------------------------
    private void buildFeaturesTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        addToggleCard(page, "Continuous Location & Low Battery",
                "Automatically pushes GPS/Wi-Fi/Cell updates every " + cfg.getLocationIntervalSeconds()
                        + "s to cloud & caches offline when disconnected.",
                cfg.isTrackingEnabled(),
                (btn, checked) -> cfg.setTrackingEnabled(checked));

        addToggleCard(page, "Fake Shutdown & Quick Settings Guard",
                "Intercepts power menu when armed and blocks lockscreen Quick Settings.",
                cfg.isFakeShutdownEnabled(),
                (btn, checked) -> cfg.setFakeShutdownEnabled(checked));

        addToggleCard(page, "Dual-Camera & Audio Intruder Capture",
                "Silently captures 4 Front + 3 Back photos, 2x12s videos & 30s noise-suppressed audio.",
                cfg.isIntruderEnabled(),
                (btn, checked) -> cfg.setIntruderEnabled(checked));

        addToggleCard(page, "SIM Card Watchdog",
                "Alerts email, SMS & cloud immediately if SIM is removed or replaced.",
                cfg.isSimWatchdogEnabled(),
                (btn, checked) -> cfg.setSimWatchdogEnabled(checked));

        addToggleCard(page, "Pocket / Snatch Alarm",
                "Sounds siren, locks screen & captures evidence on violent snatch while locked.",
                cfg.isSnatchGuardEnabled(),
                (btn, checked) -> cfg.setSnatchGuardEnabled(checked));

        addToggleCard(page, "Charger Unplug Alarm",
                "Triggers alarm and locks device immediately if unplugged while armed.",
                cfg.isChargerGuardEnabled(),
                (btn, checked) -> cfg.setChargerGuardEnabled(checked));

        addToggleCard(page, "Safe Zone Geofence",
                cfg.hasSafeZone()
                        ? "Alerts when device exits " + (int) cfg.getSafeZoneRadiusMeters() + "m safe radius."
                        : "Save current GPS location below as your 250m safe zone.",
                cfg.isGeofenceEnabled(),
                (btn, checked) -> cfg.setGeofenceEnabled(checked));

        Button saveZoneBtn = makeButton("Set Current Location as Safe Zone", "#0F766E");
        saveZoneBtn.setOnClickListener(v -> {
            if (!cfg.hasLastLocation()) {
                Toast.makeText(this, "Arm protection & wait for a GPS fix first", Toast.LENGTH_SHORT).show();
                return;
            }
            cfg.setSafeZone(cfg.getLastLat(), cfg.getLastLng(), 250f);
            cfg.setGeofenceEnabled(true);
            cfg.appendActivityLog("Safe Zone saved (250m radius)");
            Toast.makeText(this, "Safe Zone saved", Toast.LENGTH_SHORT).show();
            renderTab(TAB_FEATURES);
        });
        page.addView(saveZoneBtn);

        boolean isHidden = StealthIconManager.isIconHidden(this);
        Button stealthBtn = makeButton(
                isHidden ? "Restore App Icon" : "Hide App Icon (Stealth Mode)",
                isHidden ? "#2563EB" : "#334155"
        );
        stealthBtn.setOnClickListener(v -> {
            StealthIconManager.setIconHidden(this, !isHidden);
            Toast.makeText(this,
                    !isHidden ? "Icon hidden. Restore via AT#<PIN>#UNHIDE" : "App icon restored",
                    Toast.LENGTH_LONG).show();
            renderTab(TAB_FEATURES);
        });
        page.addView(stealthBtn);
    }

    // -------------------------------------------------------------------------
    // TAB 3: ACTIVITY
    // -------------------------------------------------------------------------
    private void buildActivityTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        LinearLayout infoCard = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(infoCard, "Device Telemetry", "#38BDF8");
        String loc = cfg.hasLastLocation()
                ? String.format("%.5f, %.5f (%s)", cfg.getLastLat(), cfg.getLastLng(), cfg.getLastProvider())
                : "Waiting for GPS fix";
        addBodyText(infoCard, "Device ID: " + cfg.getDeviceId()
                + "\nIntegrity: " + IntegrityGuard.getIntegritySummary(this)
                + "\nLast Location: " + loc);
        page.addView(infoCard);

        LinearLayout logCard = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(logCard, "Security Event Log", "#34D399");
        List<String> logs = cfg.getActivityLog();
        if (logs.isEmpty()) {
            addBodyText(logCard, "No events logged yet.");
        } else {
            StringBuilder sb = new StringBuilder();
            for (String item : logs) {
                sb.append(item).append("\n\n");
            }
            addBodyText(logCard, sb.toString().trim());
        }
        page.addView(logCard);
    }

    // -------------------------------------------------------------------------
    // TAB 4: SETTINGS (Direct System Links + Location Duration + Alert Config)
    // -------------------------------------------------------------------------
    private void buildSettingsTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        // 1. Direct System Controls Card (Accessibility, Admin, Screen Lock, Battery)
        LinearLayout sysCard = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(sysCard, "System Security Controls", "#38BDF8");
        addBodyText(sysCard, "Open system settings directly in one tap.");

        boolean accOn = PowerMenuAccessibilityService.isServiceConnected();
        Button accBtn = makeButton(
                "Accessibility (Power Guard): " + (accOn ? "ON" : "OFF") + "  →",
                accOn ? "#065F46" : "#4338CA"
        );
        accBtn.setOnClickListener(v -> openAccessibilitySettings());
        sysCard.addView(accBtn);

        boolean adminOn = AntiTheftDeviceAdminReceiver.isAdminActive(this);
        Button adminBtn = makeButton(
                "Device Admin Control: " + (adminOn ? "ACTIVE" : "INACTIVE") + "  →",
                adminOn ? "#065F46" : "#2563EB"
        );
        adminBtn.setOnClickListener(v -> openDeviceAdminSettings());
        sysCard.addView(adminBtn);

        boolean lockOn = isDeviceScreenLockSet();
        Button lockBtn = makeButton(
                "Phone Screen Lock: " + (lockOn ? "SET" : "REQUIRED") + "  →",
                lockOn ? "#334155" : "#D97706"
        );
        lockBtn.setOnClickListener(v -> openScreenLockSettings());
        sysCard.addView(lockBtn);

        boolean batOk = isBatteryOptimizationIgnored();
        Button batBtn = makeButton(
                "Battery Optimization: " + (batOk ? "UNRESTRICTED" : "OPTIMIZED") + "  →",
                batOk ? "#334155" : "#475569"
        );
        batBtn.setOnClickListener(v -> requestBatteryOptimizationExemption());
        sysCard.addView(batBtn);
        page.addView(sysCard);

        // 2. Location Tracking Interval Selector Card
        LinearLayout locCard = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(locCard, "Location Tracking Interval", "#34D399");
        addBodyText(locCard, "Current interval: Every " + cfg.getLocationIntervalSeconds() + " seconds (applies immediately on next tracking restart).");

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] intervals = {10, 30, 60, 120};
        for (int sec : intervals) {
            boolean selected = cfg.getLocationIntervalSeconds() == sec;
            Button chip = new Button(this);
            chip.setText(sec + "s");
            chip.setAllCaps(false);
            chip.setTextSize(12);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            chip.setTextColor(selected ? Color.parseColor("#060B16") : Color.WHITE);
            chip.setBackground(rounded(selected ? "#38BDF8" : "#1E293B", "#334155", 12, 1));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(4, 0, 4, 0);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                cfg.setLocationIntervalSeconds(sec);
                if (cfg.isProtectionArmed()) {
                    AntiTheftMonitorService.stopProtection(this);
                    AntiTheftMonitorService.startProtection(this);
                }
                Toast.makeText(this, "Location interval set to " + sec + "s", Toast.LENGTH_SHORT).show();
                renderTab(TAB_SETTINGS);
            });
            chipRow.addView(chip);
        }
        locCard.addView(chipRow);
        page.addView(locCard);

        // 3. Alert & Remote Security Config Card
        LinearLayout cfgCard = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(cfgCard, "Alerts & Remote Auth", "#38BDF8");

        EditText emailInput = addInput(cfgCard, "Owner Email Address", "yourname@gmail.com",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, cfg.getOwnerEmail());

        EditText scriptInput = addInput(cfgCard, "Google Apps Script Relay URL (Passwordless)",
                "https://script.google.com/macros/s/.../exec",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, cfg.getAppsScriptWebhookUrl());

        EditText trustedInput = addInput(cfgCard, "Trusted Emergency Phone (SIM & Drop Alerts)",
                "+923001234567", InputType.TYPE_CLASS_PHONE, cfg.getTrustedPhone());

        EditText smsPinInput = addInput(cfgCard, "SMS Remote PIN (5-Attempt Lockout Active)",
                cfg.hasSmsCommandPin() ? "PIN configured (enter new to change)" : "Set 4–8 digit PIN",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, "");

        Switch wipeSwitch = new Switch(this);
        wipeSwitch.setText("Allow Remote Wipe (2-Step OTP Required)");
        wipeSwitch.setTextColor(Color.parseColor("#FCA5A5"));
        wipeSwitch.setChecked(cfg.isRemoteWipeEnabled());
        wipeSwitch.setPadding(0, 20, 0, 18);
        cfgCard.addView(wipeSwitch);

        Button saveBtn = makeButton("Save Security Settings", "#2563EB");
        saveBtn.setOnClickListener(v -> {
            cfg.setOwnerEmail(emailInput.getText().toString().trim());
            cfg.setSmtpEmail(emailInput.getText().toString().trim());
            cfg.setAppsScriptWebhookUrl(scriptInput.getText().toString().trim());
            cfg.setTrustedPhone(trustedInput.getText().toString().trim());
            String newSmsPin = smsPinInput.getText().toString().trim();
            if (!newSmsPin.isEmpty()) {
                cfg.setSmsCommandPin(newSmsPin);
            }
            cfg.setRemoteWipeEnabled(wipeSwitch.isChecked());
            SimMonitorManager.captureBaseline(this);
            cfg.appendActivityLog("Security settings updated");
            Toast.makeText(this, "Settings saved securely", Toast.LENGTH_SHORT).show();
            renderTab(TAB_SETTINGS);
        });
        cfgCard.addView(saveBtn);
        page.addView(cfgCard);

        // 4. Device Owner Provisioning Info
        boolean isOwner = DeviceOwnerPolicyManager.isDeviceOwner(this);
        LinearLayout ownerCard = makeCard("#0F172A", isOwner ? "#10B981" : "#1E293B", 1);
        addCardTitle(ownerCard, "Device Owner (Enterprise Anti-Reset)", isOwner ? "#6EE7B7" : "#94A3B8");
        addBodyText(ownerCard, isOwner
                ? "ACTIVE: Settings Factory Reset, Safe Mode, USB Debugging & App Uninstall are blocked."
                : "Not provisioned. Run once on a clean device with no accounts:\n" + DeviceOwnerPolicyManager.getAdbProvisionCommand(this));
        page.addView(ownerCard);

        // 5. Preserved OTA Update Card
        LinearLayout otaCard = makeCard("#0F172A", "#1E293B", 1);
        addCardTitle(otaCard, "Application Updates (OTA)", "#38BDF8");
        mUpdateStatusView = addBodyText(otaCard, "Check for the latest verified Anti-Theft release.");

        Button checkBtn = makeButton("Check for Updates", "#1E3A8A");
        checkBtn.setOnClickListener(v -> triggerUpdateCheck());
        otaCard.addView(checkBtn);

        mNotifPermBtn = makeButton("Allow Update Notifications", "#0F766E");
        mNotifPermBtn.setOnClickListener(v -> requestNotificationPermission());
        otaCard.addView(mNotifPermBtn);

        mInstallPermBtn = makeButton("Allow Install from This Source", "#D97706");
        mInstallPermBtn.setOnClickListener(v -> openInstallPermissionSettings());
        otaCard.addView(mInstallPermBtn);
        refreshOtaButtons();
        page.addView(otaCard);
    }

    // -------------------------------------------------------------------------
    // Direct Navigation & System Actions
    // -------------------------------------------------------------------------
    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Throwable t) {
            Toast.makeText(this, "Open Settings → Accessibility", Toast.LENGTH_LONG).show();
        }
    }

    private void openDeviceAdminSettings() {
        if (!AntiTheftDeviceAdminReceiver.isAdminActive(this)) {
            Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AntiTheftDeviceAdminReceiver.getComponentName(this));
            intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.device_admin_description));
            startActivityForResult(intent, REQ_DEVICE_ADMIN);
        } else {
            try {
                startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            } catch (Throwable t) {
                Toast.makeText(this, "Device Admin is already active", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void handleArmToggle(boolean screenLockOk) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (cfg.isProtectionArmed()) {
            cfg.setProtectionArmed(false);
            DeviceOwnerPolicyManager.releaseHardeningPolicies(this);
            AntiTheftMonitorService.stopProtection(this);
            cfg.appendActivityLog("Protection disarmed by owner");
            Toast.makeText(this, "Protection Disarmed", Toast.LENGTH_SHORT).show();
        } else {
            if (!screenLockOk) {
                Toast.makeText(this, "Set a phone Screen Lock first", Toast.LENGTH_LONG).show();
                openScreenLockSettings();
                return;
            }
            cfg.setProtectionArmed(true);
            sessionAuthenticated = true;
            DeviceOwnerPolicyManager.applyHardeningPolicies(this);
            SimMonitorManager.captureBaseline(this);
            AntiTheftWatchdogWorker.schedulePeriodic(this);
            AntiTheftMonitorService.startProtection(this);
            cfg.appendActivityLog("Protection armed (interval " + cfg.getLocationIntervalSeconds() + "s)");
            Toast.makeText(this, "Anti-Theft Protection Armed", Toast.LENGTH_SHORT).show();
        }
        renderTab(TAB_SHIELD);
    }

    private boolean isDeviceScreenLockSet() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isDeviceSecure();
    }

    private void openScreenLockSettings() {
        try {
            startActivity(new Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            } catch (Throwable ignored) {
                Toast.makeText(this, "Open Settings → Security → Screen Lock", Toast.LENGTH_LONG).show();
            }
        }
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
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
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
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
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
            requestPermissions(needed.toArray(new String[0]), REQ_CORE_PERMISSIONS);
        }
    }

    private void requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOCATION);
        }
    }

    @SuppressLint("BatteryLife")
    private void requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isBatteryOptimizationIgnored()) {
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        } else {
            Toast.makeText(this, "Battery optimization already disabled", Toast.LENGTH_SHORT).show();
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
                if (mUpdateStatusView != null) mUpdateStatusView.setText("Checking update feed...");
            }

            @Override
            public void onUpdateAvailable(UpdateManager.UpdateInfo info) {
                if (mUpdateStatusView != null) {
                    mUpdateStatusView.setText("Update available: v" + info.serverVersionName + " (build " + info.serverVersionCode + "). Notification sent.");
                }
            }

            @Override
            public void onAlreadyUpToDate(UpdateManager.UpdateInfo info) {
                if (mUpdateStatusView != null) {
                    mUpdateStatusView.setText("Up to date: v" + info.currentVersionName + " (build " + info.currentVersionCode + ")");
                }
            }

            @Override
            public void onError(String errorMessage) {
                if (mUpdateStatusView != null) {
                    mUpdateStatusView.setText("Update check offline: " + errorMessage);
                }
            }
        });
    }

    private void refreshOtaButtons() {
        if (mNotifPermBtn != null) {
            boolean needNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED;
            mNotifPermBtn.setVisibility(needNotif ? View.VISIBLE : View.GONE);
        }
        if (mInstallPermBtn != null) {
            boolean needInstall = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !getPackageManager().canRequestPackageInstalls();
            mInstallPermBtn.setVisibility(needInstall ? View.VISIBLE : View.GONE);
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
        }
    }

    private void openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                Toast.makeText(this, "Open App Info → Install unknown apps", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CORE_PERMISSIONS) {
            SimMonitorManager.captureBaseline(this);
        }
        renderTab(currentTab);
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
    // UI Design System Helpers
    // -------------------------------------------------------------------------
    private LinearLayout makeGuidedStepCard(String title, String body, String cta, String colorHex, View.OnClickListener onClick) {
        LinearLayout card = makeCard("#0F172A", colorHex, 2);
        addCardTitle(card, title, colorHex);
        addBodyText(card, body);
        Button btn = makeButton(cta, colorHex);
        btn.setOnClickListener(onClick);
        card.addView(btn);
        return card;
    }

    private void addToggleCard(LinearLayout page, String title, String desc, boolean checked,
                               android.widget.CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout card = makeCard("#0F172A", "#1E293B", 1);
        Switch sw = new Switch(this);
        sw.setText(title);
        sw.setTextColor(Color.WHITE);
        sw.setTextSize(14);
        sw.setTypeface(Typeface.DEFAULT_BOLD);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> listener.onCheckedChanged(btn, isChecked));
        card.addView(sw);
        addBodyText(card, desc);
        page.addView(card);
    }

    private LinearLayout makeCard(String bgHex, String strokeHex, int strokePx) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(34, 28, 34, 28);
        card.setBackground(rounded(bgHex, strokeHex, 24, strokePx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, 22);
        card.setLayoutParams(lp);
        return card;
    }

    private void addCardTitle(LinearLayout parent, String text, String colorHex) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(colorHex));
        tv.setTextSize(14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        parent.addView(tv);
    }

    private TextView addBodyText(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#CBD5E1"));
        tv.setTextSize(12);
        tv.setLineSpacing(4f, 1.15f);
        tv.setPadding(0, 8, 0, 14);
        parent.addView(tv);
        return tv;
    }

    private EditText addInput(LinearLayout parent, String label, String hint, int type, String initialValue) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(11);
        tv.setPadding(0, 12, 0, 6);
        parent.addView(tv);

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#475569"));
        et.setTextColor(Color.WHITE);
        et.setTextSize(13);
        et.setInputType(type);
        et.setText(initialValue);
        et.setPadding(24, 20, 24, 20);
        et.setBackground(rounded("#060B16", "#334155", 14, 1));
        parent.addView(et);
        return et;
    }

    private Button makeButton(String text, String colorHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(24, 22, 24, 22);
        b.setBackground(rounded(colorHex, colorHex, 16, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 8, 0, 8);
        b.setLayoutParams(lp);
        return b;
    }

    private GradientDrawable rounded(String bgHex, String strokeHex, float radius, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(bgHex));
        d.setCornerRadius(radius);
        if (strokePx > 0) {
            d.setStroke(strokePx, Color.parseColor(strokeHex));
        }
        return d;
    }
}
