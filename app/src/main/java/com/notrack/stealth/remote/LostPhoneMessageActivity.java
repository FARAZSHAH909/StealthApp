package com.notrack.stealth.remote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;

/**
 * High-contrast Lost Phone Emergency Banner displayed over the lockscreen
 * when triggered remotely via SMS (`AT#<PIN>#MESSAGE <text>`) or Firebase.
 */
public class LostPhoneMessageActivity extends Activity {

    public static final String EXTRA_MESSAGE = "extra_lost_message";

    public static void show(@NonNull Context context, @NonNull String message) {
        Intent intent = new Intent(context.getApplicationContext(), LostPhoneMessageActivity.class);
        intent.putExtra(EXTRA_MESSAGE, message);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        context.getApplicationContext().startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_SECURE);

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(this);
        String msg = getIntent() != null ? getIntent().getStringExtra(EXTRA_MESSAGE) : null;
        if (msg == null || msg.trim().isEmpty()) {
            String phone = cfg.getTrustedPhone();
            msg = phone.isEmpty()
                    ? "This phone belongs to its owner. Please return it immediately."
                    : "This phone is LOST. Please call the owner at: " + phone;
        }

        LinearLayout root = new LinearLayout(this);
        root.setFilterTouchesWhenObscured(true);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#7F1D1D"));
        root.setPadding(64, 80, 64, 80);

        TextView badge = new TextView(this);
        badge.setText("LOST DEVICE NOTICE");
        badge.setTextColor(Color.parseColor("#FEE2E2"));
        badge.setTextSize(14);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(28, 12, 28, 12);
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor(Color.parseColor("#991B1B"));
        bbg.setCornerRadius(40);
        badge.setBackground(bbg);
        root.addView(badge);

        TextView body = new TextView(this);
        body.setText(msg);
        body.setTextColor(Color.WHITE);
        body.setTextSize(22);
        body.setTypeface(Typeface.DEFAULT_BOLD);
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, 48, 0, 48);
        root.addView(body);

        TextView sub = new TextView(this);
        sub.setText("Live GPS tracking is active.");
        sub.setTextColor(Color.parseColor("#FECACA"));
        sub.setTextSize(13);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, 48);
        root.addView(sub);

        Button dismissBtn = new Button(this);
        dismissBtn.setText("Dismiss");
        dismissBtn.setAllCaps(false);
        dismissBtn.setTextColor(Color.parseColor("#7F1D1D"));
        dismissBtn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable dbg = new GradientDrawable();
        dbg.setColor(Color.WHITE);
        dbg.setCornerRadius(20);
        dismissBtn.setBackground(dbg);
        dismissBtn.setPadding(48, 20, 48, 20);
        dismissBtn.setOnClickListener(v -> finish());
        root.addView(dismissBtn);

        setContentView(root);
    }
}
