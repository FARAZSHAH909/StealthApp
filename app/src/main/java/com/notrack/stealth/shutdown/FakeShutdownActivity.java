package com.notrack.stealth.shutdown;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.location.AntiTheftMonitorService;

/**
 * Realistic Fake Shutdown Screen secured by the phone's own Screen Lock
 * (PIN / Pattern / Password / Biometric via KeyguardManager.createConfirmDeviceCredentialIntent).
 * Falls back to the app's custom PIN only if the device has no system Screen Lock configured.
 *
 * Phase 1: Displays an authentic "Powering off..." animation (~2.2s) with brief vibration.
 * Phase 2: Enters pitch-black dead-screen mode while background GPS/SIM/remote tracking run.
 * Phase 3: Triple-tap anywhere on the black screen triggers the phone's Screen Lock check.
 *          Cancelled or failed unlock attempts trigger silent burst photos, video & clean audio alert.
 */
public class FakeShutdownActivity extends Activity {

    private static final int REQ_CONFIRM_DEVICE_LOCK = 901;
    private static final long SHUTDOWN_ANIMATION_MS = 2200L;
    private static final long TRIPLE_TAP_WINDOW_MS = 1400L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout rootLayout;
    private LinearLayout shuttingDownPane;
    private View deadBlackPane;
    private LinearLayout fallbackPinOverlay;
    private EditText pinInput;
    private TextView pinErrorText;

    private int tapCount = 0;
    private long firstTapTimeMs = 0L;
    private int failedAttempts = 0;
    private boolean awaitingDeviceCredential = false;

    public static void launch(@NonNull Context context) {
        Intent intent = new Intent(context.getApplicationContext(), FakeShutdownActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        context.getApplicationContext().startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        configureFullscreenWindow();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        cfg.setFakeShutdownActive(true);
        if (cfg.isProtectionArmed()) {
            AntiTheftMonitorService.startProtection(this);
        }

        buildUi();
        startFakePowerOffSequence();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!awaitingDeviceCredential) {
            hideSystemBars();
        }
    }

    @Override
    public void onBackPressed() {
        // Block back navigation while fake shutdown is active
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_APP_SWITCH) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void configureFullscreenWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        );
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            );
        }
    }

    private void buildUi() {
        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(Color.BLACK);

        // 1. Realistic Shutting Down Spinner Pane
        shuttingDownPane = new LinearLayout(this);
        shuttingDownPane.setOrientation(LinearLayout.VERTICAL);
        shuttingDownPane.setGravity(Gravity.CENTER);
        shuttingDownPane.setBackgroundColor(Color.parseColor("#0A0A0A"));

        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        shuttingDownPane.addView(spinner);

        TextView label = new TextView(this);
        label.setText("Shutting down...");
        label.setTextColor(Color.parseColor("#E5E7EB"));
        label.setTextSize(17);
        label.setPadding(0, 36, 0, 0);
        label.setGravity(Gravity.CENTER);
        shuttingDownPane.addView(label);
        rootLayout.addView(shuttingDownPane);

        // 2. Pitch-Black Dead Screen Pane
        deadBlackPane = new View(this);
        deadBlackPane.setBackgroundColor(Color.BLACK);
        deadBlackPane.setVisibility(View.GONE);
        deadBlackPane.setOnClickListener(v -> handleBlackScreenTap());
        rootLayout.addView(deadBlackPane);

        // 3. Fallback PIN Overlay (only used if phone has NO system screen lock)
        fallbackPinOverlay = new LinearLayout(this);
        fallbackPinOverlay.setOrientation(LinearLayout.VERTICAL);
        fallbackPinOverlay.setGravity(Gravity.CENTER);
        fallbackPinOverlay.setBackgroundColor(Color.parseColor("#EE050505"));
        fallbackPinOverlay.setPadding(64, 64, 64, 64);
        fallbackPinOverlay.setVisibility(View.GONE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(42, 42, 42, 42);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#111827"));
        cardBg.setCornerRadius(24);
        cardBg.setStroke(2, Color.parseColor("#374151"));
        card.setBackground(cardBg);

        TextView pinTitle = new TextView(this);
        pinTitle.setText("Unlock Device");
        pinTitle.setTextColor(Color.WHITE);
        pinTitle.setTextSize(18);
        pinTitle.setTypeface(Typeface.DEFAULT_BOLD);
        pinTitle.setGravity(Gravity.CENTER);
        card.addView(pinTitle);

        TextView pinHint = new TextView(this);
        pinHint.setText("No system Screen Lock found — enter backup PIN");
        pinHint.setTextColor(Color.parseColor("#9CA3AF"));
        pinHint.setTextSize(12);
        pinHint.setGravity(Gravity.CENTER);
        pinHint.setPadding(0, 8, 0, 28);
        card.addView(pinHint);

        pinInput = new EditText(this);
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pinInput.setHint("Enter PIN");
        pinInput.setHintTextColor(Color.parseColor("#6B7280"));
        pinInput.setTextColor(Color.WHITE);
        pinInput.setTextSize(18);
        pinInput.setGravity(Gravity.CENTER);
        pinInput.setPadding(24, 24, 24, 24);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.parseColor("#1F2937"));
        inputBg.setCornerRadius(14);
        pinInput.setBackground(inputBg);
        card.addView(pinInput);

        pinErrorText = new TextView(this);
        pinErrorText.setTextColor(Color.parseColor("#F87171"));
        pinErrorText.setTextSize(12);
        pinErrorText.setGravity(Gravity.CENTER);
        pinErrorText.setPadding(0, 14, 0, 14);
        pinErrorText.setVisibility(View.INVISIBLE);
        card.addView(pinErrorText);

        Button verifyBtn = new Button(this);
        verifyBtn.setText("Unlock");
        verifyBtn.setAllCaps(false);
        verifyBtn.setTextColor(Color.WHITE);
        verifyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor("#2563EB"));
        btnBg.setCornerRadius(16);
        verifyBtn.setBackground(btnBg);
        verifyBtn.setOnClickListener(v -> verifyFallbackPin());
        card.addView(verifyBtn);

        Button hideBtn = new Button(this);
        hideBtn.setText("Cancel");
        hideBtn.setAllCaps(false);
        hideBtn.setTextColor(Color.parseColor("#9CA3AF"));
        hideBtn.setBackgroundColor(Color.TRANSPARENT);
        hideBtn.setOnClickListener(v -> hideFallbackOverlay());
        card.addView(hideBtn);

        fallbackPinOverlay.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        rootLayout.addView(fallbackPinOverlay);

        setContentView(rootLayout);
        hideSystemBars();
    }

    private void startFakePowerOffSequence() {
        handler.postDelayed(() -> {
            if (isFinishing()) return;
            vibrateBriefly();
            shuttingDownPane.setVisibility(View.GONE);
            deadBlackPane.setVisibility(View.VISIBLE);
            dimScreenBrightness(0.01f);
            hideSystemBars();
        }, SHUTDOWN_ANIMATION_MS);
    }

    private void handleBlackScreenTap() {
        long now = System.currentTimeMillis();
        if (now - firstTapTimeMs > TRIPLE_TAP_WINDOW_MS) {
            tapCount = 1;
            firstTapTimeMs = now;
        } else {
            tapCount++;
        }
        if (tapCount >= 3) {
            tapCount = 0;
            promptOwnerUnlock();
        }
    }

    private void promptOwnerUnlock() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isDeviceSecure()) {
            Intent confirm = km.createConfirmDeviceCredentialIntent(
                    "Verify Device Owner",
                    "Confirm your phone Screen Lock to restore screen"
            );
            if (confirm != null) {
                awaitingDeviceCredential = true;
                dimScreenBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
                startActivityForResult(confirm, REQ_CONFIRM_DEVICE_LOCK);
                return;
            }
        }
        // Fallback if no system Screen Lock is set on the device
        dimScreenBrightness(0.45f);
        pinInput.setText("");
        pinErrorText.setVisibility(View.INVISIBLE);
        fallbackPinOverlay.setVisibility(View.VISIBLE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CONFIRM_DEVICE_LOCK) {
            awaitingDeviceCredential = false;
            if (resultCode == RESULT_OK) {
                exitFakeShutdown();
            } else {
                failedAttempts++;
                dimScreenBrightness(0.01f);
                hideSystemBars();
                AntiTheftConfig.getInstance(this).appendActivityLog("Fake Shutdown unlock failed (#" + failedAttempts + ")");
                AntiTheftMonitorService.triggerIntruderCapture(this, "Fake Shutdown Screen Lock Failed #" + failedAttempts);
            }
        }
    }

    private void hideFallbackOverlay() {
        fallbackPinOverlay.setVisibility(View.GONE);
        dimScreenBrightness(0.01f);
        hideSystemBars();
    }

    private void verifyFallbackPin() {
        String candidate = pinInput.getText() != null ? pinInput.getText().toString().trim() : "";
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (!cfg.hasUnlockPin()) {
            // Production hardening: never accept a hardcoded default PIN like "0000"
            pinInput.setText("");
            pinErrorText.setText("Set a phone Screen Lock to unlock");
            pinErrorText.setVisibility(View.VISIBLE);
            return;
        }
        boolean valid = cfg.verifyUnlockPin(candidate);
        if (valid) {
            exitFakeShutdown();
        } else {
            failedAttempts++;
            pinInput.setText("");
            pinErrorText.setText("Incorrect PIN (Attempt #" + failedAttempts + ")");
            pinErrorText.setVisibility(View.VISIBLE);
            AntiTheftConfig.getInstance(this).appendActivityLog("Fake Shutdown wrong PIN (#" + failedAttempts + ")");
            AntiTheftMonitorService.triggerIntruderCapture(this, "Fake Shutdown Wrong PIN #" + failedAttempts);
        }
    }

    private void exitFakeShutdown() {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        cfg.setFakeShutdownActive(false);
        cfg.appendActivityLog("Fake Shutdown unlocked by owner");
        dimScreenBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
        Toast.makeText(this, "Device restored", Toast.LENGTH_SHORT).show();
        finish();
    }

    private void dimScreenBrightness(float brightness) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = brightness;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private void vibrateBriefly() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(180);
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
