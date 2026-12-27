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
    private static final long SHUTDOWN_ANIMATION_MS = 1600L;
    private static final long TAP_WINDOW_MS = 2200L;
    private static final int REQUIRED_UNLOCK_TAPS = 5;

    /** Shared flag so PowerMenuAccessibilityService does not snap over the phone's own Screen Lock dialog. */
    public static volatile boolean sAwaitingUnlock = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout rootLayout;
    private LinearLayout shuttingDownPane;
    private View deadBlackPane;
    private LinearLayout deadBatteryHintPane;
    private LinearLayout fallbackPinOverlay;
    private EditText pinInput;
    private TextView pinErrorText;
    private final Runnable hideBatteryHintRunnable = () -> {
        if (deadBatteryHintPane != null && !isFinishing()) {
            deadBatteryHintPane.animate().alpha(0f).setDuration(250).withEndAction(() -> {
                if (deadBatteryHintPane != null) {
                    deadBatteryHintPane.setVisibility(View.GONE);
                    deadBatteryHintPane.setAlpha(1f);
                }
                dimScreenBrightness(0.0f);
            }).start();
        }
    };

    private int tapCount = 0;
    private long firstTapTimeMs = 0L;
    private int failedAttempts = 0;
    private boolean awaitingDeviceCredential = false;

    public static void launch(@NonNull Context context) {
        // Security hardening (AND-14): prevent self-lockout if neither system Screen Lock nor backup PIN exists
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        boolean hasDeviceLock = km != null && km.isDeviceSecure();
        if (!hasDeviceLock && !cfg.hasUnlockPin()) {
            Toast.makeText(context.getApplicationContext(),
                    "Set a phone Screen Lock or Backup PIN before enabling Fake Shutdown.",
                    Toast.LENGTH_LONG).show();
            return;
        }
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
            com.notrack.stealth.location.LastGaspHelper.recordLastGasp(this, "fake_shutdown_triggered");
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
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        reassertIfStillFakeShutdown();
    }

    @Override
    protected void onPause() {
        super.onPause();
        reassertIfStillFakeShutdown();
    }

    private void reassertIfStillFakeShutdown() {
        if (awaitingDeviceCredential || isFinishing()) return;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        if (cfg.isProtectionArmed() && cfg.isFakeShutdownActive()) {
            handler.postDelayed(() -> {
                if (!awaitingDeviceCredential && !isFinishing() && cfg.isFakeShutdownActive()) {
                    launch(getApplicationContext());
                }
            }, 80L);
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
                        | WindowManager.LayoutParams.FLAG_SECURE
        );
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(attrs);
        }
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
        rootLayout.setFilterTouchesWhenObscured(true);
        rootLayout.setBackgroundColor(Color.BLACK);

        // 1. Authentic Minimal Powering-Off Pane (pure OLED black, subtle thin white spinner)
        shuttingDownPane = new LinearLayout(this);
        shuttingDownPane.setOrientation(LinearLayout.VERTICAL);
        shuttingDownPane.setGravity(Gravity.CENTER);
        shuttingDownPane.setBackgroundColor(Color.BLACK);

        float density = getResources().getDisplayMetrics().density;
        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminate(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            spinner.setIndeterminateTintList(
                    android.content.res.ColorStateList.valueOf(Color.parseColor("#E5E7EB")));
        }
        int spinnerPx = (int) (32 * density);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(spinnerPx, spinnerPx);
        spinner.setLayoutParams(spLp);
        shuttingDownPane.addView(spinner);

        TextView label = new TextView(this);
        label.setText("Powering off...");
        label.setTextColor(Color.parseColor("#D1D5DB"));
        label.setTextSize(14);
        label.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        label.setLetterSpacing(0.02f);
        label.setPadding(0, (int) (20 * density), 0, 0);
        label.setGravity(Gravity.CENTER);
        shuttingDownPane.addView(label);
        rootLayout.addView(shuttingDownPane);

        // 2. Pitch-Black Dead Screen Pane
        deadBlackPane = new View(this);
        deadBlackPane.setBackgroundColor(Color.BLACK);
        deadBlackPane.setVisibility(View.GONE);
        deadBlackPane.setOnClickListener(v -> handleBlackScreenTap());
        rootLayout.addView(deadBlackPane);

        // 2b. Authentic Minimal 0% Empty Battery Flash (shown briefly on tap 1–2)
        deadBatteryHintPane = new LinearLayout(this);
        deadBatteryHintPane.setOrientation(LinearLayout.VERTICAL);
        deadBatteryHintPane.setGravity(Gravity.CENTER);
        deadBatteryHintPane.setBackgroundColor(Color.BLACK);
        deadBatteryHintPane.setVisibility(View.GONE);
        deadBatteryHintPane.setClickable(false);

        View batteryCap = new View(this);
        GradientDrawable capBg = new GradientDrawable();
        capBg.setColor(Color.parseColor("#6B7280"));
        capBg.setCornerRadius(4 * density);
        batteryCap.setBackground(capBg);
        deadBatteryHintPane.addView(batteryCap, new LinearLayout.LayoutParams(
                (int) (20 * density), (int) (6 * density)));

        FrameLayout batteryBody = new FrameLayout(this);
        GradientDrawable bodyBg = new GradientDrawable();
        bodyBg.setColor(Color.TRANSPARENT);
        bodyBg.setCornerRadius(8 * density);
        bodyBg.setStroke((int) (3 * density), Color.parseColor("#9CA3AF"));
        batteryBody.setBackground(bodyBg);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                (int) (56 * density), (int) (96 * density));
        bodyLp.setMargins(0, (int) (3 * density), 0, 0);

        View lowRedStrip = new View(this);
        GradientDrawable redBg = new GradientDrawable();
        redBg.setColor(Color.parseColor("#DC2626"));
        redBg.setCornerRadius(3 * density);
        lowRedStrip.setBackground(redBg);
        FrameLayout.LayoutParams stripLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, (int) (8 * density), Gravity.BOTTOM);
        int inset = (int) (8 * density);
        stripLp.setMargins(inset, inset, inset, inset);
        batteryBody.addView(lowRedStrip, stripLp);
        deadBatteryHintPane.addView(batteryBody, bodyLp);

        TextView zeroPctText = new TextView(this);
        zeroPctText.setText("0%");
        zeroPctText.setTextColor(Color.parseColor("#9CA3AF"));
        zeroPctText.setTextSize(15);
        zeroPctText.setPadding(0, (int) (18 * density), 0, 0);
        zeroPctText.setGravity(Gravity.CENTER);
        deadBatteryHintPane.addView(zeroPctText);

        rootLayout.addView(deadBatteryHintPane);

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
            shuttingDownPane.animate()
                    .alpha(0f)
                    .setDuration(220)
                    .withEndAction(() -> {
                        if (isFinishing()) return;
                        shuttingDownPane.setVisibility(View.GONE);
                        shuttingDownPane.setAlpha(1f);
                        deadBlackPane.setVisibility(View.VISIBLE);
                        dimScreenBrightness(0.0f);
                        hideSystemBars();
                    })
                    .start();
        }, SHUTDOWN_ANIMATION_MS);
    }

    private void handleBlackScreenTap() {
        long now = System.currentTimeMillis();
        if (now - firstTapTimeMs > TAP_WINDOW_MS) {
            tapCount = 1;
            firstTapTimeMs = now;
        } else {
            tapCount++;
        }

        if (tapCount == 1) {
            showDeadBatteryHint();
        } else if (tapCount >= REQUIRED_UNLOCK_TAPS) {
            tapCount = 0;
            handler.removeCallbacks(hideBatteryHintRunnable);
            if (deadBatteryHintPane != null) deadBatteryHintPane.setVisibility(View.GONE);
            promptOwnerUnlock();
        }
    }

    private void showDeadBatteryHint() {
        if (deadBatteryHintPane == null) return;
        handler.removeCallbacks(hideBatteryHintRunnable);
        dimScreenBrightness(0.28f);
        deadBatteryHintPane.setAlpha(1f);
        deadBatteryHintPane.setVisibility(View.VISIBLE);
        handler.postDelayed(hideBatteryHintRunnable, 1400L);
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
                sAwaitingUnlock = true;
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
            sAwaitingUnlock = false;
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
        awaitingDeviceCredential = false;
        sAwaitingUnlock = false;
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
                    v.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(120);
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
