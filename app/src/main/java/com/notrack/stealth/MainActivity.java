package com.notrack.stealth;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.admin.DevicePolicyManager;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.AntiTheftWatchdogWorker;
import com.notrack.stealth.core.SafeExecutor;
import com.notrack.stealth.intruder.IntruderAlertManager;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.location.LocationTracker;
import com.notrack.stealth.remote.AntiTheftDeviceAdminReceiver;
import com.notrack.stealth.remote.FirebaseTelemetryClient;
import com.notrack.stealth.remote.SirenManager;
import com.notrack.stealth.shutdown.FakeShutdownActivity;
import com.notrack.stealth.shutdown.PowerMenuAccessibilityService;
import com.notrack.stealth.sim.SimMonitorManager;
import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Security Console & Configuration Activity for `anti-theft-base`.
 * Preserves the isolated 1-tap OTA update channel while providing full setup,
 * diagnostics, and test controls for all Anti-Theft Guard modules.
 */
public class MainActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 201;
    private static final int REQ_CORE_PERMISSIONS = 301;
    private static final int REQ_BG_LOCATION = 302;
    private static final int REQ_DEVICE_ADMIN = 303;

    private TextView mStatusView;
    private TextView mGuardStatusView;
    private Button mNotifPermBtn;
    private Button mInstallPermBtn;
    private Button mArmBtn;
    private Button mSirenBtn;

    private EditText mUnlockPinInput;
    private EditText mSmsPinInput;
    private EditText mOwnerEmailInput;
    private EditText mSmtpPassInput;
    private EditText mTrustedPhoneInput;
    private EditText mRtdbTokenInput;
    private Switch mRemoteWipeSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0F172A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(42, 64, 42, 64);

        TextView title = new TextView(this);
        title.setText("Anti-Theft Security Guard");
        title.setTextSize(22);
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Device ID: " + cfg.getDeviceId() + "\n" + getInstalledVersionLabel());
        sub.setTextSize(12);
        sub.setTextColor(Color.parseColor("#94A3B8"));
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 10, 0, 28);
        root.addView(sub);

        // 1. Live Guard Telemetry Card
        LinearLayout guardCard = makeCard();
        addCardHeader(guardCard, "Protection & Readiness Status", "#34D399");
        mGuardStatusView = new TextView(this);
        mGuardStatusView.setTextSize(13);
        mGuardStatusView.setTextColor(Color.parseColor("#E2E8F0"));
        mGuardStatusView.setPadding(0, 10, 0, 0);
        guardCard.addView(mGuardStatusView);
        root.addView(guardCard);

        // 2. Quick Protection Controls
        mArmBtn = makeButton("Arm Anti-Theft Protection", "#10B981");
        mArmBtn.setOnClickListener(v -> toggleProtection());
        root.addView(mArmBtn);

        Button fakeShutdownBtn = makeButton("Activate Fake Shutdown Screen", "#1E293B");
        fakeShutdownBtn.setOnClickListener(v -> {
            if (!cfg.hasUnlockPin()) {
                Toast.makeText(this, "Set a Custom Fake Shutdown PIN first (default 0000)", Toast.LENGTH_LONG).show();
            }
            FakeShutdownActivity.launch(this);
        });
        root.addView(fakeShutdownBtn);

        Button intruderTestBtn = makeButton("Test Intruder Capture (5 Photos + Video + Audio)", "#7C3AED");
        intruderTestBtn.setOnClickListener(v -> {
            Toast.makeText(this, "Silent burst, video & noise-reduced audio capture started...", Toast.LENGTH_SHORT).show();
            IntruderAlertManager.captureAndAlertAsync(this, "Manual Security Self-Test");
        });
        root.addView(intruderTestBtn);

        mSirenBtn = makeButton("Test Loud Emergency Siren", "#DC2626");
        mSirenBtn.setOnClickListener(v -> toggleSiren());
        root.addView(mSirenBtn);

        Button syncLocBtn = makeButton("Sync Current Location to Firebase Now", "#0284C7");
        syncLocBtn.setOnClickListener(v -> syncLocationNow());
        root.addView(syncLocBtn);

        // 3. Security & Alert Configuration Card
        LinearLayout configCard = makeCard();
        addCardHeader(configCard, "Free Alert & Remote Control Setup", "#38BDF8");

        mUnlockPinInput = addLabeledInput(configCard, "Fake Shutdown Unlock PIN",
                cfg.hasUnlockPin() ? "PIN configured (enter new to change)" : "e.g. 2580",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);

        mSmsPinInput = addLabeledInput(configCard, "SMS Command PIN (Format: AT#<PIN>#LOCK)",
                cfg.hasSmsCommandPin() ? "SMS PIN configured (enter new to change)" : "e.g. 9911",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);

        mOwnerEmailInput = addLabeledInput(configCard, "Owner Gmail Address (Receives Alerts & Evidence)",
                "yourname@gmail.com", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        mOwnerEmailInput.setText(cfg.getOwnerEmail());

        mSmtpPassInput = addLabeledInput(configCard, "Gmail 16-Char App Password (Free SMTP)",
                cfg.getSmtpAppPassword().isEmpty() ? "xxxx xxxx xxxx xxxx" : "App password saved (enter new to change)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        mTrustedPhoneInput = addLabeledInput(configCard, "Trusted Emergency Phone (SIM & Low-Battery SMS)",
                "+923001234567", InputType.TYPE_CLASS_PHONE);
        mTrustedPhoneInput.setText(cfg.getTrustedPhone());

        mRtdbTokenInput = addLabeledInput(configCard, "Firebase RTDB Auth Token (Optional)",
                "Optional DB secret if rules require ?auth=", InputType.TYPE_CLASS_TEXT);
        mRtdbTokenInput.setText(cfg.getRtdbAuthToken());

        mRemoteWipeSwitch = new Switch(this);
        mRemoteWipeSwitch.setText("Allow Remote Factory Wipe (via SMS / Firebase)");
        mRemoteWipeSwitch.setTextColor(Color.parseColor("#FCA5A5"));
        mRemoteWipeSwitch.setChecked(cfg.isRemoteWipeEnabled());
        mRemoteWipeSwitch.setPadding(0, 18, 0, 18);
        configCard.addView(mRemoteWipeSwitch);

        Button saveConfigBtn = makeButton("Save Configuration & SIM Baseline", "#2563EB");
        saveConfigBtn.setOnClickListener(v -> saveConfiguration());
        configCard.addView(saveConfigBtn);
        root.addView(configCard);

        // 4. Permissions & Survival Hardening Card
        LinearLayout permCard = makeCard();
        addCardHeader(permCard, "Permissions & Theft Survival Setup", "#FBBF24");

        Button corePermsBtn = makeButton("1. Grant Location, Camera, Mic, SIM & SMS", "#0F766E");
        corePermsBtn.setOnClickListener(v -> requestCoreRuntimePermissions());
        permCard.addView(corePermsBtn);

        Button bgLocBtn = makeButton("2. Allow Background Location (Always)", "#0F766E");
        bgLocBtn.setOnClickListener(v -> requestBackgroundLocation());
        permCard.addView(bgLocBtn);

        Button adminBtn = makeButton("3. Enable Device Admin (Lock / Wipe / Wrong PIN)", "#B45309");
        adminBtn.setOnClickListener(v -> requestDeviceAdmin());
        permCard.addView(adminBtn);

        Button overlayBtn = makeButton("4. Allow Overlay (Fake Shutdown Lock)", "#B45309");
        overlayBtn.setOnClickListener(v -> openOverlaySettings());
        permCard.addView(overlayBtn);

        Button accessBtn = makeButton("5. Enable Accessibility Power-Menu Guard", "#4338CA");
        accessBtn.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        permCard.addView(accessBtn);

        Button batteryBtn = makeButton("6. Disable Battery Optimization (24/7 Run)", "#4338CA");
        batteryBtn.setOnClickListener(v -> requestBatteryOptimizationExemption());
        permCard.addView(batteryBtn);
        root.addView(permCard);

        // 5. Existing OTA Update Channel Card (Preserved)
        LinearLayout card = makeCard();
        addCardHeader(card, "OTA Update Channel", "#38BDF8");

        mStatusView = new TextView(this);
        mStatusView.setText("Ready. Tap below to check for new builds.");
        mStatusView.setTextSize(13);
        mStatusView.setTextColor(Color.parseColor("#E2E8F0"));
        mStatusView.setPadding(0, 10, 0, 16);
        card.addView(mStatusView);

        Button checkBtn = makeButton("Check for Updates Now", "#2563EB");
        checkBtn.setOnClickListener(v -> triggerUpdateCheck());
        card.addView(checkBtn);

        mNotifPermBtn = makeButton("Allow Update Notifications", "#0F766E");
        mNotifPermBtn.setOnClickListener(v -> requestNotificationPermission());
        card.addView(mNotifPermBtn);

        mInstallPermBtn = makeButton("Allow Install from This Source", "#D97706");
        mInstallPermBtn.setOnClickListener(v -> openInstallPermissionSettings());
        card.addView(mInstallPermBtn);
        root.addView(card);

        scroll.addView(root);
        setContentView(scroll);

        UpdateCheckWorker.schedulePeriodic(this);
        refreshUiStatus();
        triggerUpdateCheck();
    }

    @Override
    protected void onResume() {
        super.onResume();
        UpdateManager.setActivityInForeground(true);
        refreshUiStatus();
    }

    @Override
    protected void onPause() {
        UpdateManager.setActivityInForeground(false);
        super.onPause();
    }

    private void toggleProtection() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (cfg.isProtectionArmed()) {
            cfg.setProtectionArmed(false);
            AntiTheftMonitorService.stopProtection(this);
            Toast.makeText(this, "Anti-Theft Protection Disarmed", Toast.LENGTH_SHORT).show();
        } else {
            cfg.setProtectionArmed(true);
            SimMonitorManager.captureBaseline(this);
            AntiTheftWatchdogWorker.schedulePeriodic(this);
            AntiTheftMonitorService.startProtection(this);
            Toast.makeText(this, "Anti-Theft Protection Armed & Running", Toast.LENGTH_SHORT).show();
        }
        refreshUiStatus();
    }

    private void toggleSiren() {
        if (SirenManager.isRunning()) {
            SirenManager.stopSiren(this);
            Toast.makeText(this, "Siren Stopped", Toast.LENGTH_SHORT).show();
        } else {
            SirenManager.startSiren(this);
            Toast.makeText(this, "Emergency Siren Active", Toast.LENGTH_SHORT).show();
        }
        refreshUiStatus();
    }

    private void syncLocationNow() {
        Toast.makeText(this, "Resolving GPS/Wi-Fi/Cell location...", Toast.LENGTH_SHORT).show();
        SafeExecutor.runIo("manual-location-sync", () -> {
            LocationTracker tracker = new LocationTracker(this);
            LocationSnapshot snap = tracker.getCurrentOrLastKnownBlocking(6000L);
            if (snap != null) {
                FirebaseTelemetryClient.pushLocation(this, snap, "manual_test");
                runOnUiThread(() -> {
                    Toast.makeText(this, "Synced: " + snap.latitude + ", " + snap.longitude, Toast.LENGTH_LONG).show();
                    refreshUiStatus();
                });
            } else {
                runOnUiThread(() -> Toast.makeText(this, "Grant Location permission first", Toast.LENGTH_LONG).show());
            }
        });
    }

    private void saveConfiguration() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        String unlockPin = mUnlockPinInput.getText().toString().trim();
        String smsPin = mSmsPinInput.getText().toString().trim();
        String email = mOwnerEmailInput.getText().toString().trim();
        String smtpPass = mSmtpPassInput.getText().toString().trim();
        String phone = mTrustedPhoneInput.getText().toString().trim();
        String rtdbToken = mRtdbTokenInput.getText().toString().trim();

        if (!unlockPin.isEmpty()) {
            cfg.setUnlockPin(unlockPin);
            mUnlockPinInput.setText("");
            mUnlockPinInput.setHint("PIN configured (enter new to change)");
        }
        if (!smsPin.isEmpty()) {
            cfg.setSmsCommandPin(smsPin);
            mSmsPinInput.setText("");
            mSmsPinInput.setHint("SMS PIN configured (enter new to change)");
        }
        cfg.setOwnerEmail(email);
        cfg.setSmtpEmail(email);
        if (!smtpPass.isEmpty()) {
            cfg.setSmtpAppPassword(smtpPass);
            mSmtpPassInput.setText("");
            mSmtpPassInput.setHint("App password saved (enter new to change)");
        }
        cfg.setTrustedPhone(phone);
        cfg.setRtdbAuthToken(rtdbToken);
        cfg.setRemoteWipeEnabled(mRemoteWipeSwitch.isChecked());

        SimMonitorManager.captureBaseline(this);
        Toast.makeText(this, "Configuration & SIM baseline saved securely", Toast.LENGTH_LONG).show();
        refreshUiStatus();
    }

    private void refreshUiStatus() {
        refreshPermissionButtons();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        boolean armed = cfg.isProtectionArmed();
        boolean serviceRunning = AntiTheftMonitorService.isRunning();
        boolean adminActive = AntiTheftDeviceAdminReceiver.isAdminActive(this);
        boolean accessActive = PowerMenuAccessibilityService.isServiceConnected();
        boolean overlayOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this);
        boolean batteryExempt = isBatteryOptimizationIgnored();

        mArmBtn.setText(armed ? "Disarm Anti-Theft Protection" : "Arm Anti-Theft Protection");
        updateButtonColor(mArmBtn, armed ? "#DC2626" : "#10B981");

        mSirenBtn.setText(SirenManager.isRunning() ? "Stop Emergency Siren" : "Test Loud Emergency Siren");

        String locLabel = cfg.hasLastLocation()
                ? String.format("%.5f, %.5f (%s)", cfg.getLastLat(), cfg.getLastLng(), cfg.getLastProvider())
                : "Not captured yet";

        StringBuilder sb = new StringBuilder();
        sb.append("Guard Mode: ").append(armed ? "ARMED" : "DISARMED").append("\n");
        sb.append("Tracking Service: ").append(serviceRunning ? "ACTIVE" : "STOPPED").append("\n");
        sb.append("Gmail SMTP Alerts: ").append(cfg.isEmailConfigured() ? "READY" : "NEEDS EMAIL + APP PASSWORD").append("\n");
        sb.append("Device Admin (Lock/Wipe): ").append(adminActive ? "ENABLED" : "NOT ENABLED").append("\n");
        sb.append("Accessibility Power-Guard: ").append(accessActive ? "ENABLED" : "OPTIONAL / OFF").append("\n");
        sb.append("Overlay & Battery Exempt: ").append((overlayOk ? "Overlay OK" : "Overlay OFF"))
                .append(" | ").append(batteryExempt ? "Unrestricted" : "Optimized").append("\n");
        sb.append("Last Location: ").append(locLabel);
        mGuardStatusView.setText(sb.toString());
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

        if (needed.isEmpty()) {
            Toast.makeText(this, "All core runtime permissions already granted!", Toast.LENGTH_SHORT).show();
            SimMonitorManager.captureBaseline(this);
        } else {
            requestPermissions(needed.toArray(new String[0]), REQ_CORE_PERMISSIONS);
        }
    }

    private void requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOCATION);
            } else {
                Toast.makeText(this, "Background Location already granted", Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(this, "Granted automatically on this Android version", Toast.LENGTH_SHORT).show();
        }
    }

    private void requestDeviceAdmin() {
        if (AntiTheftDeviceAdminReceiver.isAdminActive(this)) {
            Toast.makeText(this, "Device Admin already active", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AntiTheftDeviceAdminReceiver.getComponentName(this));
        intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.device_admin_description));
        startActivityForResult(intent, REQ_DEVICE_ADMIN);
    }

    private void openOverlaySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } else {
            Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show();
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
            Toast.makeText(this, "Already exempt from battery optimization", Toast.LENGTH_SHORT).show();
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
                mStatusView.setText("Checking update feed...");
            }

            @Override
            public void onUpdateAvailable(UpdateManager.UpdateInfo info) {
                mStatusView.setText("Update available: v" + info.serverVersionName + " (build " + info.serverVersionCode + "). Notification sent.");
            }

            @Override
            public void onAlreadyUpToDate(UpdateManager.UpdateInfo info) {
                mStatusView.setText("Up to date: v" + info.currentVersionName + " (build " + info.currentVersionCode + ")");
            }

            @Override
            public void onError(String errorMessage) {
                mStatusView.setText("Update check skipped/offline: " + errorMessage);
            }
        });
    }

    private void refreshPermissionButtons() {
        boolean needNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED;
        mNotifPermBtn.setVisibility(needNotif ? View.VISIBLE : View.GONE);

        boolean needInstall = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls();
        mInstallPermBtn.setVisibility(needInstall ? View.VISIBLE : View.GONE);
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
                Toast.makeText(this, "Open App Info -> Install unknown apps", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CORE_PERMISSIONS) {
            SimMonitorManager.captureBaseline(this);
        }
        refreshUiStatus();
    }

    private String getInstalledVersionLabel() {
        try {
            PackageInfo pInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
            return "v" + pInfo.versionName + " (code " + pInfo.versionCode + ") • " + getPackageName();
        } catch (Exception e) {
            return getPackageName();
        }
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(32, 26, 32, 26);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#1E293B"));
        cardBg.setCornerRadius(24);
        cardBg.setStroke(2, Color.parseColor("#334155"));
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        cardLp.setMargins(0, 0, 0, 24);
        card.setLayoutParams(cardLp);
        return card;
    }

    private void addCardHeader(LinearLayout card, String text, String colorHex) {
        TextView cardTitle = new TextView(this);
        cardTitle.setText(text);
        cardTitle.setTextSize(15);
        cardTitle.setTextColor(Color.parseColor(colorHex));
        cardTitle.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(cardTitle);
    }

    private EditText addLabeledInput(LinearLayout parent, String label, String hint, int inputType) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#CBD5E1"));
        tv.setTextSize(12);
        tv.setPadding(0, 16, 0, 6);
        parent.addView(tv);

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setTextColor(Color.WHITE);
        et.setTextSize(14);
        et.setInputType(inputType);
        et.setPadding(24, 20, 24, 20);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#0F172A"));
        bg.setCornerRadius(14);
        bg.setStroke(1, Color.parseColor("#334155"));
        et.setBackground(bg);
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
        b.setPadding(24, 26, 24, 26);
        updateButtonColor(b, colorHex);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(0, 0, 0, 16);
        b.setLayoutParams(lp);
        return b;
    }

    private void updateButtonColor(Button b, String colorHex) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(colorHex));
        bg.setCornerRadius(18);
        b.setBackground(bg);
    }
}
