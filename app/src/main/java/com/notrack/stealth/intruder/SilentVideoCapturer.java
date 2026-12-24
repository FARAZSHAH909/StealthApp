package com.notrack.stealth.intruder;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Silent headless Camera2 + MediaRecorder front-camera MP4 video recorder.
 * Uses MediaRecorder's persistent surface directly with FLASH_MODE_OFF so no preview UI
 * or flash reveals recording, capturing a compact 6-second video with audio.
 */
public final class SilentVideoCapturer {

    private static final String TAG = "SilentVideoCapturer";
    private static final int VIDEO_DURATION_MS = 6_000;

    private SilentVideoCapturer() {
    }

    @SuppressLint("MissingPermission")
    @Nullable
    public static File recordFrontVideoBlocking(@NonNull Context context, @NonNull File outDir, @NonNull String prefix) {
        return recordVideoForLensBlocking(context, outDir, prefix, CameraCharacteristics.LENS_FACING_FRONT, 12_000, "front");
    }

    @SuppressLint("MissingPermission")
    @Nullable
    public static File recordVideoForLensBlocking(
            @NonNull Context context,
            @NonNull File outDir,
            @NonNull String prefix,
            int preferredLensFacing,
            int durationMs,
            @NonNull String tag) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "CAMERA permission missing; skipping video capture");
            return null;
        }
        boolean hasAudio = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        if (!outDir.exists()) {
            outDir.mkdirs();
        }
        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return null;

        String cameraId = SilentCameraCapturer.findCameraIdByFacing(cm, preferredLensFacing);
        if (cameraId == null) return null;

        File videoFile = new File(outDir, prefix + "_" + tag + "_video.mp4");
        HandlerThread thread = new HandlerThread("AT-VideoRec-" + tag);
        thread.start();
        Handler handler = new Handler(thread.getLooper());

        final CameraDevice[] cameraRef = new CameraDevice[1];
        final CameraCaptureSession[] sessionRef = new CameraCaptureSession[1];
        final MediaRecorder[] recorderRef = new MediaRecorder[1];
        final CountDownLatch finishedLatch = new CountDownLatch(1);

        try {
            CameraCharacteristics chars = cm.getCameraCharacteristics(cameraId);
            Integer sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            Range<Integer> aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);

            MediaRecorder mr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? new MediaRecorder(context)
                    : new MediaRecorder();
            recorderRef[0] = mr;

            if (hasAudio) {
                mr.setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION);
            }
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mr.setOutputFile(videoFile.getAbsolutePath());
            mr.setVideoEncodingBitRate(550_000);
            mr.setVideoFrameRate(24);
            mr.setVideoSize(640, 480);
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            if (hasAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mr.setAudioSamplingRate(16000);
                mr.setAudioEncodingBitRate(64_000);
            }
            if (sensorOrientation != null) {
                mr.setOrientationHint(sensorOrientation);
            }
            mr.prepare();

            Surface recorderSurface = mr.getSurface();
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    cameraRef[0] = camera;
                    try {
                        camera.createCaptureSession(Collections.singletonList(recorderSurface), new CameraCaptureSession.StateCallback() {
                            @Override
                            public void onConfigured(@NonNull CameraCaptureSession session) {
                                sessionRef[0] = session;
                                try {
                                    CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                    builder.addTarget(recorderSurface);
                                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                                    builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                    if (aeRange != null && aeRange.getUpper() > 0) {
                                        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Math.min(2, aeRange.getUpper()));
                                    }

                                    session.setRepeatingRequest(builder.build(), null, handler);
                                    mr.start();
                                    handler.postDelayed(finishedLatch::countDown, durationMs);
                                } catch (Throwable t) {
                                    Log.e(TAG, "Failed starting video recording: " + t.getMessage());
                                    finishedLatch.countDown();
                                }
                            }

                            @Override
                            public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                                finishedLatch.countDown();
                            }
                        }, handler);
                    } catch (Throwable t) {
                        Log.e(TAG, "Video session error: " + t.getMessage());
                        finishedLatch.countDown();
                    }
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    finishedLatch.countDown();
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    finishedLatch.countDown();
                }
            }, handler);

            finishedLatch.await(durationMs + 5_000L, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.e(TAG, "Video capture error: " + t.getMessage(), t);
        } finally {
            try {
                if (sessionRef[0] != null) {
                    sessionRef[0].stopRepeating();
                    sessionRef[0].close();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (recorderRef[0] != null) {
                    recorderRef[0].stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (recorderRef[0] != null) {
                    recorderRef[0].release();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (cameraRef[0] != null) {
                    cameraRef[0].close();
                }
            } catch (Throwable ignored) {
            }
            thread.quitSafely();
        }

        if (videoFile.exists() && videoFile.length() > 1024) {
            Log.i(TAG, "Recorded silent front video: " + videoFile.getName() + " (" + videoFile.length() + " bytes)");
            return videoFile;
        }
        if (videoFile.exists()) {
            videoFile.delete();
        }
        return null;
    }
}
