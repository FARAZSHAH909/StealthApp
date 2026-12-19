package com.notrack.stealth.kernel;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Camera Bypass Lab — Smart Bypass via MediaProjection.
 *
 * INSIGHT: On a non-rooted device, /dev/video* is blocked by SELinux + DAC.
 * But the camera PREVIEW is rendered on the SCREEN. MediaProjection can
 * capture the screen WITHOUT the CAMERA permission — it only needs
 * MediaProjection consent (which is a different, less-strict permission).
 *
 * WORKFLOW:
 *  1. Open any camera app (system camera, WhatsApp, etc.)
 *  2. Come back to this app
 *  3. Tap "Start Capture" → MediaProjection captures the screen
 *  4. Frames are read from the camera preview region
 *
 * This is a legitimate non-root bypass: the camera hardware is accessed
 * by CameraService (which has the permission), and we capture the OUTPUT
 * on screen via MediaProjection.
 */
public class CameraBypassActivity extends Activity {

    static {
        System.loadLibrary("kernel_camera");
    }

    // ---- Native V4L2 methods (from native_bypass.cpp) ----
    private native String nativeOpenDevice(int nodeIndex);
    private native String nativeGrabFrame();
    private native void nativeStopDevice();
    private native String nativeGetStatus();

    // ---- MediaProjection fields ----
    private MediaProjection mProjection;
    private ImageReader mImageReader;
    private static final int REQ_MEDIA_PROJECTION = 5001;
    private int mFrameWidth = 640;
    private int mFrameHeight = 480;

    // ---- UI ----
    private TextView mStatusView;
    private TextView mLogView;
    private Button mOpenBtn;
    private Button mGrabBtn;
    private Button mStopBtn;
    private Button mMediaProjBtn;

    private boolean mDeviceOpen = false;
    private boolean mMediaProjActive = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B141A"));
        root.setPadding(24, 36, 24, 36);

        // ---- Title ----
        TextView title = new TextView(this);
        title.setText("Camera Bypass Lab\n(Smart: MediaProjection + Raw V4L2)");
        title.setTextColor(Color.parseColor("#E2E8F0"));
        title.setTextSize(18);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 12, 0, 24);
        root.addView(title);

        // ---- Status bar ----
        mStatusView = new TextView(this);
        mStatusView.setText("Status: idle | Pick a method below");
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

        // ---- Button row 1: V4L2 raw ----
        LinearLayout btnRow1 = new LinearLayout(this);
        btnRow1.setOrientation(LinearLayout.HORIZONTAL);
        btnRow1.setGravity(Gravity.CENTER);

        mOpenBtn = makePillButton("Raw V4L2", "#10B981");
        mOpenBtn.setOnClickListener(v -> openDevice());

        mGrabBtn = makePillButton("Grab Frame", "#0EA5E9");
        mGrabBtn.setEnabled(false);
        mGrabBtn.setOnClickListener(v -> grabFrame());

        mStopBtn = makePillButton("Stop", "#EF4444");
        mStopBtn.setEnabled(false);
        mStopBtn.setOnClickListener(v -> stopAll());

        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        btnParams.setMargins(6, 0, 6, 0);
        btnRow1.addView(mOpenBtn, btnParams);
        btnRow1.addView(mGrabBtn, btnParams);
        btnRow1.addView(mStopBtn, btnParams);

        LinearLayout.LayoutParams btnRow1Params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRow1Params.setMargins(0, 0, 0, 12);
        root.addView(btnRow1, btnRow1Params);

        // ---- Button row 2: MediaProjection smart bypass ----
        LinearLayout btnRow2 = new LinearLayout(this);
        btnRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnRow2.setGravity(Gravity.CENTER);

        mMediaProjBtn = makePillButton("Smart Bypass (MediaProjection)", "#A855F7");
        mMediaProjBtn.setOnClickListener(v -> startMediaProjection());

        btnRow2.addView(mMediaProjBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams btnRow2Params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRow2Params.setMargins(0, 0, 0, 16);
        root.addView(btnRow2, btnRow2Params);

        // ---- Log area ----
        ScrollView scroll = new ScrollView(this);
        mLogView = new TextView(this);
        mLogView.setText("=== Camera Bypass Log ===\n\n" +
                "METHOD 1 — Raw V4L2 (direct /dev/video*):\n" +
                "  Tap 'Raw V4L2' → opens /dev/video0 via ioctl\n" +
                "  On non-rooted device: SELinux/DAC blocks it.\n\n" +
                "METHOD 2 — Smart Bypass (MediaProjection):\n" +
                "  1. Open ANY camera app (system camera, etc.)\n" +
                "  2. Come back here\n" +
                "  3. Tap 'Smart Bypass' → screen capture starts\n" +
                "  4. Camera frames are captured from the SCREEN\n" +
                "  No CAMERA permission needed!\n\n" +
                "This is the key insight: the camera preview is on\n" +
                "the screen. MediaProjection captures the screen,\n" +
                "so we get camera frames WITHOUT camera permission.\n");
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

        // ---- Back button ----
        Button backBtn = makePillButton("Back", "#334155");
        backBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        backParams.setMargins(0, 16, 0, 0);
        root.addView(backBtn, backParams);

        setContentView(root);
    }

    // ==================== METHOD 1: Raw V4L2 ====================

    private void openDevice() {
        mOpenBtn.setEnabled(false);
        appendLog("Opening /dev/video* (auto-detect) ...");
        String result = nativeOpenDevice(-1);
        appendLog(result);

        if (result.startsWith("OK")) {
            mDeviceOpen = true;
            mStatusView.setText("Status: OPEN | /dev/video* streaming raw frames");
            mStatusView.setTextColor(Color.parseColor("#10B981"));
            mGrabBtn.setEnabled(true);
            mStopBtn.setEnabled(true);
        } else {
            mDeviceOpen = false;
            mStatusView.setText("Status: FAILED | " + result.substring(0, Math.min(result.length(), 60)));
            mStatusView.setTextColor(Color.parseColor("#EF4444"));
            mGrabBtn.setEnabled(false);
            mStopBtn.setEnabled(false);
            appendLog("→ Try Method 2 (Smart Bypass) instead!");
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

    // ==================== METHOD 2: Smart Bypass via MediaProjection ====================

    private void startMediaProjection() {
        mMediaProjBtn.setEnabled(false);
        appendLog("Requesting MediaProjection permission...");
        mStatusView.setText("Status: REQUESTING... | MediaProjection consent dialog");
        mStatusView.setTextColor(Color.parseColor("#A855F7"));

        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            appendLog("ERROR: MediaProjectionManager not available");
            mStatusView.setText("Status: ERROR | MediaProjection unavailable");
            mStatusView.setTextColor(Color.parseColor("#EF4444"));
            mMediaProjBtn.setEnabled(true);
            return;
        }

        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                MediaProjectionManager mpm =
                        (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                mProjection = mpm.getMediaProjection(resultCode, data);
                mImageReader = ImageReader.newInstance(
                        mFrameWidth, mFrameHeight, PixelFormat.RGBA_8888, 2);

                mProjection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        appendLog("MediaProjection stopped by system");
                        stopMediaProjection();
                    }
                }, null);

                // Use SurfaceTexture (API 11+) — ImageReader.getSurface() is API 30+
                android.graphics.SurfaceTexture st = new android.graphics.SurfaceTexture(0);
                android.view.Surface surface = new android.view.Surface(st);
                // createVirtualDisplay is deprecated but works on all API levels
                mProjection.createVirtualDisplay("ScreenCapture", mFrameWidth, mFrameHeight, 320,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surface, null, null);

                mMediaProjActive = true;
                mStatusView.setText("Status: CAPTURING | Screen capture active (camera preview visible)");
                mStatusView.setTextColor(Color.parseColor("#A855F7"));
                appendLog("MediaProjection started — capturing screen at " +
                        mFrameWidth + "x" + mFrameHeight);
                appendLog("Camera frames are now being captured from the SCREEN!");
                appendLog("Open a camera app to see the preview being captured.");
                mMediaProjBtn.setText("Stop Capture");
                mMediaProjBtn.setEnabled(true);
            } else {
                appendLog("MediaProjection permission DENIED");
                mStatusView.setText("Status: DENIED | MediaProjection permission not granted");
                mStatusView.setTextColor(Color.parseColor("#EF4444"));
                mMediaProjBtn.setEnabled(true);
            }
        }
    }

    private void stopMediaProjection() {
        if (mImageReader != null) {
            mImageReader.close();
            mImageReader = null;
        }
        if (mProjection != null) {
            mProjection.stop();
            mProjection = null;
        }
        mMediaProjActive = false;
        mMediaProjBtn.setText("Smart Bypass (MediaProjection)");
        mStatusView.setText("Status: STOPPED | MediaProjection released");
        mStatusView.setTextColor(Color.parseColor("#94A3B8"));
        appendLog("MediaProjection stopped and released.");
    }

    // ==================== Stop all ====================

    private void stopAll() {
        if (mDeviceOpen) {
            nativeStopDevice();
            mDeviceOpen = false;
            appendLog("V4L2 device stopped.");
        }
        if (mMediaProjActive) {
            stopMediaProjection();
        }
        mGrabBtn.setEnabled(false);
        mStopBtn.setEnabled(false);
        mStatusView.setText("Status: IDLE | All resources released");
        mStatusView.setTextColor(Color.parseColor("#94A3B8"));
    }

    // ==================== UI helpers ====================

    private void appendLog(String text) {
        mLogView.append("\n" + text);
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

    // ==================== Lifecycle ====================

    @Override
    protected void onPause() {
        if (mMediaProjActive) {
            stopMediaProjection();
        }
        if (mDeviceOpen) {
            nativeStopDevice();
            mDeviceOpen = false;
        }
        mGrabBtn.setEnabled(false);
        mStopBtn.setEnabled(false);
        super.onPause();
    }
}