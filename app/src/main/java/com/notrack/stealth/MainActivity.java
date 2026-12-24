package com.notrack.stealth;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.update.UpdateCheckWorker;
import com.notrack.stealth.update.UpdateManager;

/**
 * Clean empty shell UI for the `anti-theft-base` branch.
 * Contains ONLY app version info and the 1-tap OTA update notification engine.
 */
public class MainActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 201;

    private TextView mStatusView;
    private Button mNotifPermBtn;
    private Button mInstallPermBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0F172A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 80, 48, 60);

        TextView title = new TextView(this);
        title.setText("Anti-Theft Base");
        title.setTextSize(22);
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Clean Base Shell • Auto-Update & 1-Tap Install Active\n" + getInstalledVersionLabel());
        sub.setTextSize(13);
        sub.setTextColor(Color.parseColor("#94A3B8"));
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 12, 0, 36);
        root.addView(sub);

        // Status Card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(32, 28, 32, 28);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#1E293B"));
        cardBg.setCornerRadius(24);
        cardBg.setStroke(2, Color.parseColor("#334155"));
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        cardLp.setMargins(0, 0, 0, 28);
        card.setLayoutParams(cardLp);

        TextView cardTitle = new TextView(this);
        cardTitle.setText("OTA Update Channel");
        cardTitle.setTextSize(15);
        cardTitle.setTextColor(Color.parseColor("#38BDF8"));
        cardTitle.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(cardTitle);

        mStatusView = new TextView(this);
        mStatusView.setText("Ready. Tap below to check for new builds.");
        mStatusView.setTextSize(13);
        mStatusView.setTextColor(Color.parseColor("#E2E8F0"));
        mStatusView.setPadding(0, 10, 0, 0);
        card.addView(mStatusView);

        root.addView(card);

        Button checkBtn = makeButton("Check for Updates Now", "#2563EB");
        checkBtn.setOnClickListener(v -> triggerUpdateCheck());
        root.addView(checkBtn);

        mNotifPermBtn = makeButton("Allow Update Notifications", "#0F766E");
        mNotifPermBtn.setOnClickListener(v -> requestNotificationPermission());
        root.addView(mNotifPermBtn);

        mInstallPermBtn = makeButton("Allow Install from This Source", "#D97706");
        mInstallPermBtn.setOnClickListener(v -> openInstallPermissionSettings());
        root.addView(mInstallPermBtn);

        scroll.addView(root);
        setContentView(scroll);

        UpdateCheckWorker.schedulePeriodic(this);
        refreshPermissionButtons();
        triggerUpdateCheck();
    }

    @Override
    protected void onResume() {
        super.onResume();
        UpdateManager.setActivityInForeground(true);
        refreshPermissionButtons();
    }

    @Override
    protected void onPause() {
        UpdateManager.setActivityInForeground(false);
        super.onPause();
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
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            refreshPermissionButtons();
        }
    }

    private String getInstalledVersionLabel() {
        try {
            PackageInfo pInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
            return "v" + pInfo.versionName + " (code " + pInfo.versionCode + ") • " + getPackageName();
        } catch (Exception e) {
            return getPackageName();
        }
    }

    private Button makeButton(String text, String colorHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(24, 28, 24, 28);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(colorHex));
        bg.setCornerRadius(20);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(0, 0, 0, 18);
        b.setLayoutParams(lp);
        return b;
    }
}
