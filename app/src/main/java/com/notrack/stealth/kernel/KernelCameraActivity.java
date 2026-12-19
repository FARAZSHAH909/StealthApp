package com.notrack.stealth.kernel;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

/**
 * Simple educational Camera2 NDK C++ preview screen for the `new-kernel` branch.
 * Talks to Android's Camera HAL strictly via C++ (`camera2ndk` + `ANativeWindow`)
 * with explicit runtime CAMERA permission and clean resource cleanup.
 */
public class KernelCameraActivity extends Activity {

    private static final int REQ_CAMERA_PERMISSION = 7101;

    static {
        System.loadLibrary("kernel_camera");
    }

    private native String nativeStartCamera(Surface surface, boolean useFrontCamera);
    private native void nativeStopCamera();
    private native String nativeGetHardwareInfo();

    private SurfaceView mSurfaceView;
    private Surface mActiveSurface;
    private TextView mStatusView;
    private Button mToggleBtn;
    private Button mSwitchBtn;

    private boolean mUseFrontCamera = false;
    private boolean mCameraRunning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // Full-screen SurfaceView receiving direct frames from C++ ANativeWindow
        mSurfaceView = new SurfaceView(this);
        root.addView(mSurfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));

        // Top C++ HAL Hardware Status Bar
        mStatusView = new TextView(this);
        mStatusView.setText("C++ NDK Camera Lab Ready | " + safeHardwareInfo());
        mStatusView.setTextColor(Color.parseColor("#E2E8F0"));
        mStatusView.setTextSize(12);
        mStatusView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mStatusView.setPadding(28, 36, 28, 20);
        mStatusView.setBackgroundColor(Color.parseColor("#AA0B141A"));
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
        );
        root.addView(mStatusView, statusParams);

        // Bottom Camera Control Bar
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(24, 24, 24, 36);
        controls.setBackgroundColor(Color.parseColor("#CC0B141A"));

        Button backBtn = makePillButton("Back", "#334155");
        backBtn.setOnClickListener(v -> finish());

        mToggleBtn = makePillButton("Start Camera", "#10B981");
        mToggleBtn.setOnClickListener(v -> {
            if (mCameraRunning) {
                stopNativeCamera();
            } else {
                startNativeCameraIfReady();
            }
        });

        mSwitchBtn = makePillButton("Switch Lens", "#0EA5E9");
        mSwitchBtn.setOnClickListener(v -> {
            mUseFrontCamera = !mUseFrontCamera;
            if (mCameraRunning) {
                startNativeCameraIfReady();
            } else {
                mStatusView.setText("Next lens: " + (mUseFrontCamera ? "Front" : "Back") + " | Tap Start Camera");
            }
        });

        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
        );
        btnParams.setMargins(10, 0, 10, 0);
        controls.addView(backBtn, btnParams);
        controls.addView(mToggleBtn, btnParams);
        controls.addView(mSwitchBtn, btnParams);

        FrameLayout.LayoutParams ctrlParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
        );
        root.addView(controls, ctrlParams);

        setContentView(root);

        mSurfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(@NonNull SurfaceHolder holder) {
                mActiveSurface = holder.getSurface();
                if (hasCameraPermission()) {
                    startNativeCameraIfReady();
                } else {
                    requestCameraPermission();
                }
            }

            @Override
            public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
                mActiveSurface = holder.getSurface();
            }

            @Override
            public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
                stopNativeCamera();
                mActiveSurface = null;
            }
        });
    }

    private Button makePillButton(String text, String hexColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(16, 22, 16, 22);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexColor));
        bg.setCornerRadius(24);
        b.setBackground(bg);
        return b;
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCameraPermission() {
        ActivityCompat.requestPermissions(
                this,
                new String[]{Manifest.permission.CAMERA},
                REQ_CAMERA_PERMISSION
        );
    }

    private String safeHardwareInfo() {
        try {
            return nativeGetHardwareInfo();
        } catch (Throwable t) {
            return "NDK load error: " + t.getMessage();
        }
    }

    private void startNativeCameraIfReady() {
        if (!hasCameraPermission()) {
            requestCameraPermission();
            return;
        }
        if (mActiveSurface == null || !mActiveSurface.isValid()) {
            mStatusView.setText("Waiting for preview surface...");
            return;
        }

        String result = nativeStartCamera(mActiveSurface, mUseFrontCamera);
        mStatusView.setText(result);
        if (result != null && result.startsWith("LIVE")) {
            mCameraRunning = true;
            mToggleBtn.setText("Stop Camera");
        } else {
            mCameraRunning = false;
            mToggleBtn.setText("Start Camera");
        }
    }

    private void stopNativeCamera() {
        try {
            nativeStopCamera();
        } catch (Throwable ignored) {}
        mCameraRunning = false;
        if (mToggleBtn != null) mToggleBtn.setText("Start Camera");
        if (mStatusView != null) mStatusView.setText("Camera stopped | " + safeHardwareInfo());
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startNativeCameraIfReady();
            } else {
                Toast.makeText(this, "CAMERA permission is required for C++ preview.", Toast.LENGTH_LONG).show();
                mStatusView.setText("Permission denied — tap Start Camera to grant CAMERA.");
            }
        }
    }

    @Override
    protected void onPause() {
        stopNativeCamera();
        super.onPause();
    }
}
