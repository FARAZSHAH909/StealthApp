package com.notrack.stealth.kernel;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

/**
 * Educational read-only C++ NDK Security & Sandbox Diagnostic Lab for `new-kernel`.
 *
 * Covers three OS architecture layers safely for research/thesis documentation:
 *  1. Direct device node access probes (`/dev/video*`, `/dev/binder`, etc.)
 *  2. Kernel-verified Binder IPC identity & CameraService boundary inspection
 *  3. SELinux context, capabilities, seccomp-bpf, and namespace isolation audit
 *
 * Does NOT perform hooking, privilege escalation, or permission bypassing.
 */
public class KernelSecurityLabActivity extends Activity {

    static {
        System.loadLibrary("kernel_camera");
    }

    private native String nativeRunDeviceAccessAudit();
    private native String nativeRunBinderBoundaryAudit(boolean hasCameraPermission);
    private native String nativeRunSelinuxNamespaceAudit();
    private native String nativeRunFullAudit(boolean hasCameraPermission);

    private TextView mReportView;
    private String mLastReport = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B1117"));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(32, 42, 32, 20);
        header.setBackgroundColor(Color.parseColor("#111827"));

        TextView title = new TextView(this);
        title.setText("C++ NDK Security & Sandbox Lab");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Read-only audit | Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ") | " + Build.SUPPORTED_ABIS[0]);
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(11);
        subtitle.setPadding(0, 6, 0, 0);
        header.addView(subtitle);

        root.addView(header);

        // Probe Button Row 1
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setPadding(20, 16, 20, 8);
        row1.setGravity(Gravity.CENTER);

        Button btnDev = makeButton("1. /dev Probe", "#0284C7");
        btnDev.setOnClickListener(v -> runAudit(() -> nativeRunDeviceAccessAudit()));

        Button btnBinder = makeButton("2. Binder IPC", "#7C3AED");
        btnBinder.setOnClickListener(v -> runAudit(() -> nativeRunBinderBoundaryAudit(hasCameraPermission())));

        Button btnSelinux = makeButton("3. SELinux/NS", "#0D9488");
        btnSelinux.setOnClickListener(v -> runAudit(() -> nativeRunSelinuxNamespaceAudit()));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(6, 0, 6, 0);
        row1.addView(btnDev, lp);
        row1.addView(btnBinder, lp);
        row1.addView(btnSelinux, lp);
        root.addView(row1);

        // Probe Button Row 2
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(20, 4, 20, 14);
        row2.setGravity(Gravity.CENTER);

        Button btnAll = makeButton("Run Full Audit", "#16A34A");
        btnAll.setOnClickListener(v -> runAudit(() -> nativeRunFullAudit(hasCameraPermission())));

        Button btnCopy = makeButton("Copy Report", "#D97706");
        btnCopy.setOnClickListener(v -> copyReportToClipboard());

        Button btnBack = makeButton("Back", "#475569");
        btnBack.setOnClickListener(v -> finish());

        row2.addView(btnAll, lp);
        row2.addView(btnCopy, lp);
        row2.addView(btnBack, lp);
        root.addView(row2);

        // Scrollable monospace report output
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0B1117"));

        mReportView = new TextView(this);
        mReportView.setTextColor(Color.parseColor("#E2E8F0"));
        mReportView.setTextSize(11);
        mReportView.setTypeface(Typeface.MONOSPACE);
        mReportView.setTextIsSelectable(true);
        mReportView.setPadding(28, 20, 28, 48);
        scroll.addView(mReportView);

        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
        );
        root.addView(scroll, scrollParams);

        setContentView(root);

        // Automatically run full read-only audit on launch
        runAudit(() -> nativeRunFullAudit(hasCameraPermission()));
    }

    private interface ReportSupplier {
        String get();
    }

    private void runAudit(ReportSupplier supplier) {
        try {
            mLastReport = supplier.get();
            mReportView.setText(mLastReport);
        } catch (Throwable t) {
            mLastReport = "Audit error: " + t.getMessage();
            mReportView.setText(mLastReport);
        }
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void copyReportToClipboard() {
        if (mLastReport == null || mLastReport.isEmpty()) {
            Toast.makeText(this, "Run an audit first.", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("NDK Security Audit", mLastReport));
            Toast.makeText(this, "Audit report copied to clipboard.", Toast.LENGTH_SHORT).show();
        }
    }

    private Button makeButton(String text, String hexColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(11);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(10, 18, 10, 18);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexColor));
        bg.setCornerRadius(18);
        b.setBackground(bg);
        return b;
    }
}
