package com.notrack.stealth.remote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.util.Log;

import androidx.core.content.ContextCompat;

/**
 * Standard Android OS-compliant consent prompt activity for MediaProjection screen streaming.
 * Android 10–14 requires explicit user confirmation before capturing screen video frames.
 */
public class ScreenCastPermissionActivity extends Activity {

    private static final String TAG = "ScreenCastPerm";
    private static final int REQ_MEDIA_PROJECTION = 4091;
    public static final String EXTRA_REQUEST_ID = "extra_request_id";

    private String mRequestId = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mRequestId = getIntent() != null ? getIntent().getStringExtra(EXTRA_REQUEST_ID) : "";
        if (mRequestId == null) mRequestId = String.valueOf(System.currentTimeMillis());

        try {
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                RemoteSignalingManager.publishSessionState(this, "ERROR", "MediaProjection unavailable");
                finish();
                return;
            }
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
        } catch (Throwable t) {
            Log.e(TAG, "Failed launching screen capture dialog", t);
            RemoteSignalingManager.publishSessionState(this, "ERROR", t.getMessage());
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                Intent serviceIntent = new Intent(this, RemoteScreenService.class);
                serviceIntent.setAction(RemoteScreenService.ACTION_START_STREAM);
                serviceIntent.putExtra(RemoteScreenService.EXTRA_RESULT_CODE, resultCode);
                serviceIntent.putExtra(RemoteScreenService.EXTRA_RESULT_DATA, data);
                serviceIntent.putExtra(RemoteScreenService.EXTRA_REQUEST_ID, mRequestId);
                ContextCompat.startForegroundService(this, serviceIntent);
            } else {
                RemoteSignalingManager.publishSessionState(
                        this, "PERMISSION_DENIED", "Screen share consent declined on device");
            }
        }
        finish();
    }
}
