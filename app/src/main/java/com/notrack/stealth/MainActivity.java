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
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.remote.AntiTheftDeviceAdminReceiver;
import com.notrack.stealth.remote.DeviceOwnerPolicyManager;
import com.notrack.stealth.remote.SirenManager;
import com.notrack.stealth.shutdown.FakeShutdownActivity;
import com.notrack.stealth.shutdown.PowerMenuAccessibilityService;
import com.notrack.stealth.sim.SimMonitorManager;
import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Clean 4-Tab Security Console for `anti-theft-base`:
 *  - Shield (Home): Status shield, Arm/Disarm switch, mandatory Screen Lock check,
 *                   and single guided next-step card (zero cluttered forms).
 *  - Features: Clean feature toggles (Tracking, Fake Shutdown, Intruder, SIM, Remote).
 *  - Activity: Device ID, last location summary, and recent security timeline.
 *  - Settings: Passwordless Apps Script email relay, trusted phone, Screen Lock shortcut,
 *              remote wipe toggle, and preserved OTA Update channel.
 */
public class MainActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 201;
    private static final int REQ_CORE_PERMISSIONS = 301;
    private static final int REQ_BG_LOCATION = 302;
    private static final int REQ_DEVICE_ADMIN = 303;

    private static final int TAB_SHIELD = 0;
    private static final int TAB_FEATURES = 1;
    private static final int TAB_ACTIVITY = 2;
    private static final int TAB_SETTINGS = 3;

    private int currentTab = TAB_SHIELD;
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
        checkOtaSilently();
    }

    @Override
    protected void onResume() {
        super.onResume();
        UpdateManager.setActivityInForeground(true);
        renderTab(currentTab);
    }

    @Override
    protected void onPause() {
        UpdateManager.setActivityInForeground(false);
        super.onPause();
    }

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B1120"));

        // Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(44, 52, 44, 24);

        TextView brand = new TextView(this);
        brand.setText("Anti-Theft Shield");
        brand.setTextColor(Color.WHITE);
        brand.setTextSize(20);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        topBar.addView(brand, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView versionBadge = new TextView(this);
        versionBadge.setText(getShortVersion());
        versionBadge.setTextColor(Color.parseColor("#38BDF8"));
        versionBadge.setTextSize(11);
        versionBadge.setPadding(20, 8, 20, 8);
        versionBadge.setBackground(rounded("#172554", "#1D4ED8", 30, 1));
        topBar.addView(versionBadge);
        root.addView(topBar);

        // Scrollable Tab Content Area
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        contentContainer = new FrameLayout(this);
        contentContainer.setPadding(40, 10, 40, 40);
        scroll.addView(contentContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom Navigation Bar
        LinearLayout bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(Color.parseColor("#0F172A"));
        bottomNav.setPadding(12, 18, 12, 26);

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
            navButtons[i].setBackground(active ? rounded("#1E293B", "#334155", 20, 1) : null);
        }

        contentContainer.removeAllViews();
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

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
    // TAB 1: SHIELD (Clean Home + Mandatory Screen Lock + Single Guided Card)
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

        boolean ready = screenLockOk && corePermsOk && adminOk;
        String shieldColor = (armed && ready) ? "#10B981" : (ready ? "#38BDF8" : "#F59E0B");
        String statusHeadline = (armed && ready) ? "PROTECTED" : (ready ? "READY TO ARM" : "SETUP REQUIRED");
        String statusSub = (armed && ready)
                ? "Background tracking, Fake Shutdown & intruder alerts are active."
                : (!screenLockOk
                ? "Mandatory: Set your phone Screen Lock first to protect this device."
                : "Complete the next step below to activate full anti-theft protection.");

        // Hero Shield Card
        LinearLayout hero = makeCard("#111827", shieldColor, 2);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(40, 52, 40, 44);

        TextView badge = new TextView(this);
        badge.setText(armed && ready ? "● ACTIVE" : "● STANDBY");
        badge.setTextColor(Color.parseColor(shieldColor));
        badge.setTextSize(12);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(24, 8, 24, 8);
        badge.setBackground(rounded("#0B1120", shieldColor, 40, 1));
        hero.addView(badge);

        TextView headline = new TextView(this);
        headline.setText(statusHeadline);
        headline.setTextColor(Color.WHITE);
        headline.setTextSize(26);
        headline.setTypeface(Typeface.DEFAULT_BOLD);
        headline.setGravity(Gravity.CENTER);
        headline.setPadding(0, 26, 0, 12);
        hero.addView(headline);

        TextView desc = new TextView(this);
        desc.setText(statusSub);
        desc.setTextColor(Color.parseColor("#94A3B8"));
        desc.setTextSize(13);
        desc.setGravity(Gravity.CENTER);
        desc.setPadding(0, 0, 0, 32);
        hero.addView(desc);

        Button armBtn = makeButton(
                armed ? "Disarm Protection" : "Arm Anti-Theft Protection",
                armed ? "#DC2626" : (screenLockOk ? "#10B981" : "#D97706")
        );
        armBtn.setOnClickListener(v -> handleArmToggle(screenLockOk));
        hero.addView(armBtn);
        page.addView(hero);

        // Single Smart Guided Setup Card (Shows ONLY the next incomplete step)
        if (!screenLockOk) {
            page.addView(makeGuidedStepCard(
                    "Step 1 of 6 • Screen Lock Required",
                    "Your phone must have a Screen Lock (PIN, Pattern, or Password). Fake Shutdown and wrong-password intruder capture rely on it.",
                    "Open Screen Lock Settings",
                    "#D97706",
                    v -> openScreenLockSettings()
            ));
        } else if (!corePermsOk) {
            page.addView(makeGuidedStepCard(
                    "Step 2 of 6 • Core Security Permissions",
                    "Allow Location, Camera, Microphone, Phone/SIM, and SMS so alerts work silently in emergencies.",
                    "Allow Core Permissions",
                    "#0F766E",
                    v -> requestCoreRuntimePermissions()
            ));
        } else if (!bgLocOk) {
            page.addView(makeGuidedStepCard(
                    "Step 3 of 6 • Always-On Location",
                    "Select 'Allow all the time' so tracking continues even when the screen is off or locked.",
                    "Allow Background Location",
                    "#0F766E",
                    v -> requestBackgroundLocation()
            ));
        } else if (!adminOk) {
            page.addView(makeGuidedStepCard(
                    "Step 4 of 6 • Enable Device Admin",
                    "Required for remote Lock, remote Wipe, and catching wrong lockscreen passwords.",
                    "Enable Device Admin",
                    "#2563EB",
                    v -> requestDeviceAdmin()
            ));
        } else if (!powerGuardOk) {
            page.addView(makeGuidedStepCard(
                    "Step 5 of 6 • Enable Power-Menu Guard",
                    "Turn ON 'Anti-Theft Power Guard' in Accessibility so pressing Power triggers Fake Shutdown instead of real Power Off.",
                    "Open Accessibility Settings",
                    "#4338CA",
                    v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            ));
        } else if (!batteryOk) {
            page.addView(makeGuidedStepCard(
                    "Step 6 of 6 • Unrestricted Battery",
                    "Keep protection running 24/7 even when the phone sits idle for weeks.",
                    "Disable Battery Optimization",
                    "#4338CA",
                    v -> requestBatteryOptimizationExemption()
            ));
        } else {
            LinearLayout doneCard = makeCard("#064E3B", "#10B981", 1);
            addCardTitle(doneCard, "All Security Shields Ready", "#6EE7B7");
            addBodyText(doneCard, "Screen Lock, Permissions, Device Admin, Power-Menu Guard, and Unrestricted Battery are active. You can close this app safely.");
            page.addView(doneCard);
        }

        // Compact Status Summary Strip
        LinearLayout quickCard = makeCard("#1E293B", "#334155", 1);
        addCardTitle(quickCard, "Quick Status", "#CBD5E1");
        StringBuilder sb = new StringBuilder();
        sb.append("Device Lock: ").append(screenLockOk ? "SET" : "MISSING").append("\n");
        sb.append("Device Owner (Anti-Reset): ").append(DeviceOwnerPolicyManager.isDeviceOwner(this) ? "ACTIVE" : "OPTIONAL (ADB)").append("\n");
        sb.append("Power-Menu Guard: ").append(powerGuardOk ? "ON" : "OFF").append("\n");
        sb.append("Email Alerts: ").append(cfg.isEmailConfigured() ? "READY" : "SETUP IN SETTINGS").append("\n");
        sb.append("Tracking Service: ").append(AntiTheftMonitorService.isRunning() ? "ACTIVE" : "STANDBY");
        addBodyText(quickCard, sb.toString());

        Button fakeBtn = makeButton("Preview Fake Shutdown Screen", "#334155");
        fakeBtn.setOnClickListener(v -> FakeShutdownActivity.launch(this));
        quickCard.addView(fakeBtn);
        page.addView(quickCard);
    }

    // -------------------------------------------------------------------------
    // TAB 2: FEATURES (Clean Toggle Cards)
    // -------------------------------------------------------------------------
    private void buildFeaturesTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        addToggleCard(page, "Continuous Location & Low Battery",
                "Tracks GPS, Wi-Fi & Cell location in background and dispatches last location when battery <= 15%.",
                cfg.isTrackingEnabled(),
                (btn, checked) -> cfg.setTrackingEnabled(checked));

        addToggleCard(page, "Fake Shutdown Power Guard",
                "Shows a realistic black shutdown screen when Power menu is triggered; unlocks with your phone Screen Lock.",
                cfg.isFakeShutdownEnabled(),
                (btn, checked) -> cfg.setFakeShutdownEnabled(checked));

        addToggleCard(page, "Intruder Burst + Video + Clean Audio",
                "Captures 5 flash-free enhanced photos, 6s front video & noise-suppressed voice clip on failed unlock.",
                cfg.isIntruderEnabled(),
                (btn, checked) -> cfg.setIntruderEnabled(checked));

        addToggleCard(page, "SIM Card Removal / Swap Alert",
                "Detects SIM removal or replacement and alerts your email & trusted number with new carrier/location.",
                cfg.isSimWatchdogEnabled(),
                (btn, checked) -> cfg.setSimWatchdogEnabled(checked));

        addToggleCard(page, "Remote Controls (Firebase & SMS)",
                "Supports LOCK, SIREN, STOP, LOCATE, CAPTURE, SHUTDOWN, MESSAGE, HIDE, UNHIDE & 2-step WIPE.",
                cfg.isRemoteControlEnabled(),
                (btn, checked) -> cfg.setRemoteControlEnabled(checked));

        addToggleCard(page, "Pocket / Snatch Alarm",
                "Triggers loud siren, locks phone & captures intruder if violently snatched while locked.",
                cfg.isSnatchGuardEnabled(),
                (btn, checked) -> cfg.setSnatchGuardEnabled(checked));

        addToggleCard(page, "Charger Unplug Alarm",
                "Sounds loud siren and locks device immediately if unplugged from charging cable while armed.",
                cfg.isChargerGuardEnabled(),
                (btn, checked) -> cfg.setChargerGuardEnabled(checked));

        addToggleCard(page, "Home / Office Safe Zone (Geofence)",
                cfg.hasSafeZone()
                        ? "Alerts if device leaves " + (int) cfg.getSafeZoneRadiusMeters() + "m safe radius."
                        : "Set your current location below as your Safe Zone (250m radius).",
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
            Toast.makeText(this, "Safe Zone saved!", Toast.LENGTH_SHORT).show();
            renderTab(TAB_FEATURES);
        });
        page.addView(saveZoneBtn);

        boolean isHidden = com.notrack.stealth.stealth.StealthIconManager.isIconHidden(this);
        Button stealthBtn = makeButton(
                isHidden ? "Restore App Icon on Home Screen" : "Hide App Icon (Stealth Mode)",
                isHidden ? "#2563EB" : "#475569"
        );
        stealthBtn.setOnClickListener(v -> {
            com.notrack.stealth.stealth.StealthIconManager.setIconHidden(this, !isHidden);
            Toast.makeText(this,
                    !isHidden ? "Icon hidden! Send AT#<PIN>#UNHIDE to restore." : "App icon restored!",
                    Toast.LENGTH_LONG).show();
            renderTab(TAB_FEATURES);
        });
        page.addView(stealthBtn);

        if (SirenManager.isRunning()) {
            Button stopSiren = makeButton("Stop Active Emergency Siren", "#DC2626");
            stopSiren.setOnClickListener(v -> {
                SirenManager.stopSiren(this);
                renderTab(TAB_FEATURES);
            });
            page.addView(stopSiren);
        }
    }

    // -------------------------------------------------------------------------
    // TAB 3: ACTIVITY (Timeline + Device ID)
    // -------------------------------------------------------------------------
    private void buildActivityTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        LinearLayout infoCard = makeCard("#1E293B", "#334155", 1);
        addCardTitle(infoCard, "Device Identity", "#38BDF8");
        String loc = cfg.hasLastLocation()
                ? String.format("%.5f, %.5f (%s)", cfg.getLastLat(), cfg.getLastLng(), cfg.getLastProvider())
                : "Waiting for first GPS fix";
        addBodyText(infoCard, "Device ID: " + cfg.getDeviceId() + "\nLast Location: " + loc);
        page.addView(infoCard);

        LinearLayout logCard = makeCard("#1E293B", "#334155", 1);
        addCardTitle(logCard, "Recent Security Events", "#34D399");
        List<String> logs = cfg.getActivityLog();
        if (logs.isEmpty()) {
            addBodyText(logCard, "No alerts recorded yet. Arm protection from the Shield tab to start monitoring.");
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
    // TAB 4: SETTINGS (Minimal Passwordless Config + Screen Lock + OTA Update)
    // -------------------------------------------------------------------------
    private void buildSettingsTab(LinearLayout page) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        // Mandatory Screen Lock Shortcut Card
        LinearLayout lockCard = makeCard("#1E293B", isDeviceScreenLockSet() ? "#10B981" : "#F59E0B", 1);
        addCardTitle(lockCard, "Phone Screen Lock (Mandatory)", isDeviceScreenLockSet() ? "#6EE7B7" : "#FCD34D");
        addBodyText(lockCard, isDeviceScreenLockSet()
                ? "Screen Lock is active. Fake Shutdown uses your phone's own lockscreen credentials."
                : "No Screen Lock detected! Tap below to open Screen Lock settings and set a PIN, Pattern, or Password.");
        Button lockBtn = makeButton("Open Screen Lock Settings", isDeviceScreenLockSet() ? "#334155" : "#D97706");
        lockBtn.setOnClickListener(v -> openScreenLockSettings());
        lockCard.addView(lockBtn);
        page.addView(lockCard);

        // Passwordless Alert Delivery Card
        LinearLayout cfgCard = makeCard("#1E293B", "#334155", 1);
        addCardTitle(cfgCard, "Free Email Alerts (No Password Needed)", "#38BDF8");
        addBodyText(cfgCard, "Paste your free Google Apps Script Web App URL (from docs/GoogleAppsScript_EmailRelay.gs) to send photo/video/audio alerts without entering any Google password.");

        EditText emailInput = addInput(cfgCard, "Owner Email Address", "yourname@gmail.com",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, cfg.getOwnerEmail());

        EditText scriptInput = addInput(cfgCard, "Google Apps Script Relay URL (Free, Passwordless)",
                "https://script.google.com/macros/s/.../exec",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, cfg.getAppsScriptWebhookUrl());

        EditText trustedInput = addInput(cfgCard, "Trusted Emergency Phone (Optional SMS)",
                "+923001234567", InputType.TYPE_CLASS_PHONE, cfg.getTrustedPhone());

        EditText smsPinInput = addInput(cfgCard, "SMS Remote PIN (Optional: AT#<PIN>#LOCK)",
                cfg.hasSmsCommandPin() ? "PIN saved (enter new to change)" : "e.g. 9911",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, "");

        Switch wipeSwitch = new Switch(this);
        wipeSwitch.setText("Allow Remote Factory Wipe");
        wipeSwitch.setTextColor(Color.parseColor("#FCA5A5"));
        wipeSwitch.setChecked(cfg.isRemoteWipeEnabled());
        wipeSwitch.setPadding(0, 20, 0, 18);
        cfgCard.addView(wipeSwitch);

        Button saveBtn = makeButton("Save Settings", "#2563EB");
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
            cfg.appendActivityLog("Security settings saved");
            Toast.makeText(this, "Settings saved securely", Toast.LENGTH_SHORT).show();
            renderTab(TAB_SETTINGS);
        });
        cfgCard.addView(saveBtn);
        page.addView(cfgCard);

        // Device Owner (No-Root Anti-Reset / Anti-Uninstall) Card
        boolean isOwner = DeviceOwnerPolicyManager.isDeviceOwner(this);
        LinearLayout ownerCard = makeCard("#1E293B", isOwner ? "#10B981" : "#334155", 1);
        addCardTitle(ownerCard, "Device Owner Protection (No-Root)", isOwner ? "#6EE7B7" : "#38BDF8");
        addBodyText(ownerCard, isOwner
                ? "Active! Settings Factory Reset, Safe Mode, USB Debugging, and App Uninstall are locked while armed."
                : "Optional one-time PC setup (free, no root). Run:\n" + DeviceOwnerPolicyManager.getAdbProvisionCommand(this));
        page.addView(ownerCard);

        // Preserved OTA Update Card
        LinearLayout otaCard = makeCard("#1E293B", "#334155", 1);
        addCardTitle(otaCard, "App Updates (OTA Channel)", "#38BDF8");
        mUpdateStatusView = addBodyText(otaCard, "Tap below to check for the latest Anti-Theft build.");

        Button checkBtn = makeButton("Check for Updates Now", "#2563EB");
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
    // Actions & System Helpers
    // -------------------------------------------------------------------------
    private void handleArmToggle(boolean screenLockOk) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (cfg.isProtectionArmed()) {
            cfg.setProtectionArmed(false);
            DeviceOwnerPolicyManager.releaseHardeningPolicies(this);
            AntiTheftMonitorService.stopProtection(this);
            cfg.appendActivityLog("Protection disarmed");
            Toast.makeText(this, "Protection Disarmed", Toast.LENGTH_SHORT).show();
        } else {
            if (!screenLockOk) {
                Toast.makeText(this, "Set a Phone Screen Lock first!", Toast.LENGTH_LONG).show();
                openScreenLockSettings();
                return;
            }
            cfg.setProtectionArmed(true);
            DeviceOwnerPolicyManager.applyHardeningPolicies(this);
            SimMonitorManager.captureBaseline(this);
            AntiTheftWatchdogWorker.schedulePeriodic(this);
            AntiTheftMonitorService.startProtection(this);
            cfg.appendActivityLog("Protection armed & tracking started");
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
            Intent intent = new Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD);
            startActivity(intent);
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

    private void requestDeviceAdmin() {
        Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AntiTheftDeviceAdminReceiver.getComponentName(this));
        intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.device_admin_description));
        startActivityForResult(intent, REQ_DEVICE_ADMIN);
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
        }
    }

    private boolean isBatteryOptimizationIgnored() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void checkOtaSilently() {
        UpdateManager.checkForUpdateAsync(this);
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
    // UI Component Helpers
    // -------------------------------------------------------------------------
    private LinearLayout makeGuidedStepCard(String title, String body, String cta, String colorHex, View.OnClickListener onClick) {
        LinearLayout card = makeCard("#1E293B", colorHex, 2);
        addCardTitle(card, title, colorHex);
        addBodyText(card, body);
        Button btn = makeButton(cta, colorHex);
        btn.setOnClickListener(onClick);
        card.addView(btn);
        return card;
    }

    private void addToggleCard(LinearLayout page, String title, String desc, boolean checked,
                               android.widget.CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout card = makeCard("#1E293B", "#334155", 1);
        Switch sw = new Switch(this);
        sw.setText(title);
        sw.setTextColor(Color.WHITE);
        sw.setTextSize(15);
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
        card.setPadding(34, 30, 34, 30);
        card.setBackground(rounded(bgHex, strokeHex, 26, strokePx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, 24);
        card.setLayoutParams(lp);
        return card;
    }

    private void addCardTitle(LinearLayout parent, String text, String colorHex) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(colorHex));
        tv.setTextSize(15);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        parent.addView(tv);
    }

    private TextView addBodyText(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#CBD5E1"));
        tv.setTextSize(13);
        tv.setPadding(0, 10, 0, 18);
        parent.addView(tv);
        return tv;
    }

    private EditText addInput(LinearLayout parent, String label, String hint, int type, String initialValue) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(12);
        tv.setPadding(0, 12, 0, 6);
        parent.addView(tv);

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setTextColor(Color.WHITE);
        et.setTextSize(13);
        et.setInputType(type);
        et.setText(initialValue);
        et.setPadding(24, 20, 24, 20);
        et.setBackground(rounded("#0B1120", "#334155", 14, 1));
        parent.addView(et);
        return et;
    }

    private Button makeButton(String text, String colorHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(24, 24, 24, 24);
        b.setBackground(rounded(colorHex, colorHex, 18, 0));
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
