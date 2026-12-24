package com.notrack.stealth.intruder;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Silent headless Camera2 front-facing burst capturer.
 * Captures 5 high-clarity JPEG frames with flash strictly OFF, boosted exposure in low light,
 * and automatic ImageEnhancer post-processing if the environment is dark.
 */
public final class SilentCameraCapturer {

    private static final String TAG = "SilentCameraCapturer";
    private static final int DEFAULT_BURST_COUNT = 5;
    private static final long CAPTURE_TIMEOUT_MS = 14_000L;

    private SilentCameraCapturer() {
    }

    @NonNull
    public static List<File> captureBurstBlocking(@NonNull Context context, @NonNull File outDir, @NonNull String prefix) {
        return captureBurstBlockingForLens(context, outDir, prefix, CameraCharacteristics.LENS_FACING_FRONT, DEFAULT_BURST_COUNT, "front");
    }

    @NonNull
    public static List<File> captureBurstBlockingForLens(
            @NonNull Context context,
            @NonNull File outDir,
            @NonNull String prefix,
            int preferredLensFacing,
            int burstCount,
            @NonNull String tag) {
        List<File> captured = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "CAMERA permission not granted; skipping photo burst");
            return captured;
        }
        if (!outDir.exists()) {
            outDir.mkdirs();
        }

        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return captured;

        String cameraId = findCameraIdByFacing(cm, preferredLensFacing);
        if (cameraId == null) {
            Log.w(TAG, "No camera found for lensFacing=" + preferredLensFacing);
            return captured;
        }

        HandlerThread thread = new HandlerThread("AT-CameraBurst-" + tag);
        thread.start();
        Handler handler = new Handler(thread.getLooper());

        final CountDownLatch doneLatch = new CountDownLatch(1);
        final CameraDevice[] cameraRef = new CameraDevice[1];
        final ImageReader[] readerRef = new ImageReader[1];
        final CameraCaptureSession[] sessionRef = new CameraCaptureSession[1];

        try {
            CameraCharacteristics chars = cm.getCameraCharacteristics(cameraId);
            Size captureSize = pickBestSize(chars);
            int sensorOrientation = getSensorOrientation(chars);
            Range<Integer> aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);

            ImageReader reader = ImageReader.newInstance(captureSize.getWidth(), captureSize.getHeight(), ImageFormat.JPEG, burstCount + 2);
            readerRef[0] = reader;

            final AtomicInteger savedCount = new AtomicInteger(0);
            reader.setOnImageAvailableListener(r -> {
                try (Image img = r.acquireLatestImage()) {
                    if (img == null) return;
                    int idx = savedCount.incrementAndGet();
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);

                    File outFile = new File(outDir, prefix + "_" + tag + "_photo_" + idx + ".jpg");
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }
                    ImageEnhancer.enhanceIfDark(outFile);
                    synchronized (captured) {
                        captured.add(outFile);
                    }
                    if (idx >= burstCount) {
                        doneLatch.countDown();
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Error saving burst frame: " + t.getMessage());
                }
            }, handler);

            openCameraAndShootBurst(cm, cameraId, reader, sensorOrientation, aeRange, burstCount, handler, cameraRef, sessionRef, doneLatch);
            doneLatch.await(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.e(TAG, "Burst capture error (" + tag + "): " + t.getMessage(), t);
        } finally {
            closeQuietly(sessionRef[0]);
            closeQuietly(cameraRef[0]);
            closeQuietly(readerRef[0]);
            thread.quitSafely();
        }
        return captured;
    }

    @SuppressLint("MissingPermission")
    private static void openCameraAndShootBurst(
            CameraManager cm,
            String cameraId,
            ImageReader reader,
            int sensorOrientation,
            @Nullable Range<Integer> aeRange,
            int burstCount,
            Handler handler,
            CameraDevice[] cameraRef,
            CameraCaptureSession[] sessionRef,
            CountDownLatch doneLatch) throws CameraAccessException {

        cm.openCamera(cameraId, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(@NonNull CameraDevice camera) {
                cameraRef[0] = camera;
                try {
                    Surface surface = reader.getSurface();
                    camera.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            sessionRef[0] = session;
                            try {
                                CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                                builder.addTarget(surface);
                                // Strictly keep flash OFF so the intruder never notices
                                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                builder.set(CaptureRequest.JPEG_QUALITY, (byte) 88);
                                builder.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation);
                                if (aeRange != null && aeRange.getUpper() > 0) {
                                    // Boost exposure slightly for clearer faces in dim light
                                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Math.min(2, aeRange.getUpper()));
                                }

                                // Fire staggered shots (350ms apart) for multiple sharp angles
                                for (int i = 0; i < burstCount; i++) {
                                    final int shotIndex = i;
                                    handler.postDelayed(() -> {
                                        try {
                                            if (cameraRef[0] != null && sessionRef[0] != null) {
                                                session.capture(builder.build(), new CameraCaptureSession.CaptureCallback() {
                                                    @Override
                                                    public void onCaptureCompleted(@NonNull CameraCaptureSession s,
                                                                                   @NonNull CaptureRequest req,
                                                                                   @NonNull TotalCaptureResult res) {
                                                        Log.d(TAG, "Captured silent burst photo #" + (shotIndex + 1));
                                                    }
                                                }, handler);
                                            }
                                        } catch (Throwable t) {
                                            Log.w(TAG, "Shot #" + (shotIndex + 1) + " failed: " + t.getMessage());
                                        }
                                    }, 350L * (i + 1));
                                }
                            } catch (Throwable t) {
                                Log.e(TAG, "Capture request build failed: " + t.getMessage());
                                doneLatch.countDown();
                            }
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                            Log.e(TAG, "Camera session configuration failed");
                            doneLatch.countDown();
                        }
                    }, handler);
                } catch (Throwable t) {
                    Log.e(TAG, "Failed creating capture session: " + t.getMessage());
                    doneLatch.countDown();
                }
            }

            @Override
            public void onDisconnected(@NonNull CameraDevice camera) {
                doneLatch.countDown();
            }

            @Override
            public void onError(@NonNull CameraDevice camera, int error) {
                Log.e(TAG, "Camera error code: " + error);
                doneLatch.countDown();
            }
        }, handler);
    }

    @Nullable
    static String findFrontCameraId(@NonNull CameraManager cm) {
        return findCameraIdByFacing(cm, CameraCharacteristics.LENS_FACING_FRONT);
    }

    @Nullable
    static String findCameraIdByFacing(@NonNull CameraManager cm, int targetFacing) {
        try {
            String fallback = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == targetFacing) {
                    return id;
                }
                if (fallback == null) {
                    fallback = id;
                }
            }
            return fallback;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Size pickBestSize(CameraCharacteristics chars) {
        try {
            android.hardware.camera2.params.StreamConfigurationMap map =
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
                if (sizes != null && sizes.length > 0) {
                    Size best = sizes[0];
                    for (Size s : sizes) {
                        // Target crisp 720p-1080p range to keep email attachments fast and clear
                        if (s.getWidth() <= 1280 && s.getHeight() <= 960
                                && (s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight() || best.getWidth() > 1280)) {
                            best = s;
                        }
                    }
                    return best;
                }
            }
        } catch (Throwable ignored) {
        }
        return new Size(640, 480);
    }

    private static int getSensorOrientation(CameraCharacteristics chars) {
        Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        return orientation != null ? orientation : 270;
    }

    private static void closeQuietly(@Nullable AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
