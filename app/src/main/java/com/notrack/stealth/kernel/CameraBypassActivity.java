package com.notrack.stealth.kernel;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Camera Bypass Lab Activity.
 *
 * This Activity talks DIRECTLY to the Linux kernel camera driver
 * via raw V4L2 ioctl calls (no Android CameraService, no permission
 * dialog). It demonstrates what happens when an app tries to open
 * /dev/videoN without going through the Android permission layer.
 *
 * On a standard (non-rooted) device, the kernel will block access
 * via SELinux + DAC. On a rooted/emulated device, it may succeed.
 */
public class CameraBypassActivity extends Activity {

    static {
        System.loadLibrary("kernel_camera");
    }

    // ---- Native methods (implemented in native_bypass.cpp) ----
    private native String nativeOpenDevice(int nodeIndex);
    private native String nativeGrabFrame();
    private native void nativeStopDevice();
    private native String nativeGetStatus();

    private TextView mStatusView;
    private TextView mLogView;
    private Button mOpenBtn;
    private Button mGrabBtn;
    private Button mStopBtn;

    private boolean mDeviceOpen = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B141A"));
        root.setPadding(24, 36, 24, 36);

        // ---- Title ----
        TextView title = new TextView(this);
        title.setText("Camera Bypass Lab\n(Raw V4L2 ioctl /dev/video*)");
        title.setTextColor(Color.parseColor("#E2E8F0"));
        title.setTextSize(18);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 12, 0, 24);
        root.addView(title);

        // ---- Status bar ----
        mStatusView = new TextView(this);
        mStatusView.setText("Status: idle | tap Open Device to try /dev/video0");
        mStatusView.setTextColor(Color.parseColor("#10B981"));
        mStatusView.setTextSize(13);
        mStatusView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mStatusView.setPadding(16, 16, 16, 16);
        GradientDrawable statusBg = new GradientDrawable();
        statusBg.setColor(Color.parseColor("#CC0B141A"));
        statusBg.setCornerRadius(12);
        mStatusView.setBackground(statusBg);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        statusParams.setMargins(0, 0, 0, 16);
        root.addView(mStatusView, statusParams);

        // ---- Button row ----
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        Button backBtn = makePillButton("Back", "#334155");
        backBtn.setOnClickListener(v -> finish());

        mOpenBtn = makePillButton("Open Device", "#10B981");
        mOpenBtn.setOnClickListener(v -> openDevice());

        mGrabBtn = makePillButton("Grab Frame", "#0EA5E9");
        mGrabBtn.setEnabled(false);
        mGrabBtn.setOnClickListener(v -> grabFrame());

        mStopBtn = makePillButton("Stop", "#EF4444");
        mStopBtn.setEnabled(false);
        mStopBtn.setOnClickListener(v -> stopDevice());

        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        btnParams.setMargins(6, 0, 6, 0);
        btnRow.addView(backBtn, btnParams);
        btnRow.addView(mOpenBtn, btnParams);
        btnRow.addView(mGrabBtn, btnParams);
        btnRow.addView(mStopBtn, btnParams);

        LinearLayout.LayoutParams btnRowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRowParams.setMargins(0, 0, 0, 16);
        root.addView(btnRow, btnRowParams);

        // ---- Log area (scrollable) ----
        ScrollView scroll = new ScrollView(this);
        mLogView = new TextView(this);
        mLogView.setText("=== Camera Bypass Log ===\n\n" +
                "Step 1: Tap 'Open Device' to open /dev/video0 directly.\n" +
                "Step 2: If open succeeds, tap 'Grab Frame' to read raw frames.\n" +
                "Step 3: Tap 'Stop' to release the device.\n\n" +
                "On a non-rooted device, expect a PERM error (SELinux/DAC block).\n" +
                "On a rooted/emulated device, you may see OK and live frames.\n");
        mLogView.setTextColor(Color.parseColor("#94A3B8"));
        mLogView.setTextSize(12);
        mLogView.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        mLogView.setPadding(16, 16, 16, 16);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.parseColor("#CC0B141A"));
        logBg.setCornerRadius(12);
        mLogView.setBackground(logBg);
        scroll.addView(mLogView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f));

        setContentView(root);
    }

    private void openDevice() {
        mOpenBtn.setEnabled(false);
        appendLog("Auto-detecting video node...");
        String result = nativeOpenDevice(-1);
        appendLog(result);

        if (result.startsWith("OK")) {
            mDeviceOpen = true;
            mStatusView.setText("Status: OPEN | /dev/video0 streaming raw frames");
            mStatusView.setTextColor(Color.parseColor("#10B981"));
            mGrabBtn.setEnabled(true);
            mStopBtn.setEnabled(true);
        } else {
            mDeviceOpen = false;
            mStatusView.setText("Status: FAILED | " + result.substring(0, Math.min(result.length(), 60)));
            mStatusView.setTextColor(Color.parseColor("#EF4444"));
            mGrabBtn.setEnabled(false);
            mStopBtn.setEnabled(false);
        }
        mOpenBtn.setEnabled(true);
    }

    private void grabFrame() {
        if (!mDeviceOpen) return;
        String result = nativeGrabFrame();
        appendLog(result);
        mStatusView.setText("Status: GRABBED | " + result);
        mStatusView.setTextColor(Color.parseColor("#0EA5E9"));
    }

    private void stopDevice() {
        nativeStopDevice();
        mDeviceOpen = false;
        mStatusView.setText("Status: STOPPED | device released");
        mStatusView.setTextColor(Color.parseColor("#94A3B8"));
        mGrabBtn.setEnabled(false);
        mStopBtn.setEnabled(false);
        appendLog("Device stopped and released.");
    }

    private void appendLog(String text) {
        mLogView.append("\n" + text);
        // Auto-scroll to bottom
        ScrollView scroll = (ScrollView) mLogView.getParent();
        if (scroll != null) {
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private Button makePillButton(String text, String hexColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(12, 18, 12, 18);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexColor));
        bg.setCornerRadius(20);
        b.setBackground(bg);
        return b;
    }

    // ---- Lifecycle: stop the device when the Activity is paused ----
    @Override
    protected void onPause() {
        if (mDeviceOpen) {
            nativeStopDevice();
            mDeviceOpen = false;
            mGrabBtn.setEnabled(false);
            mStopBtn.setEnabled(false);
            mStatusView.setText("Status: PAUSED | device released (Activity paused)");
            mStatusView.setTextColor(Color.parseColor("#94A3B8"));
        }
        super.onPause();
    }
}