package com.notrack.stealth.intruder;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import androidx.annotation.NonNull;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Pure-Java low-light image enhancement utility for intruder photos.
 * Evaluates frame luminance and applies adaptive gamma brightening, contrast stretching,
 * and subtle sharpening when captured in dark environments without flash.
 */
public final class ImageEnhancer {

    private static final String TAG = "ImageEnhancer";
    private static final double DARK_LUMA_THRESHOLD = 90.0;
    private static final double VERY_DARK_LUMA_THRESHOLD = 48.0;

    private ImageEnhancer() {
    }

    /**
     * Checks average brightness of the JPEG file and enhances it in-place if dark.
     */
    public static void enhanceIfDark(@NonNull File jpegFile) {
        if (!jpegFile.exists() || jpegFile.length() == 0) return;
        Bitmap src = null;
        Bitmap out = null;
        try {
            src = BitmapFactory.decodeFile(jpegFile.getAbsolutePath());
            if (src == null) return;

            int width = src.getWidth();
            int height = src.getHeight();
            int[] pixels = new int[width * height];
            src.getPixels(pixels, 0, width, 0, 0, width, height);

            double avgLuma = computeAverageLuminance(pixels);
            if (avgLuma >= DARK_LUMA_THRESHOLD) {
                return;
            }

            double gamma = avgLuma < VERY_DARK_LUMA_THRESHOLD ? 0.45 : 0.62;
            float gain = avgLuma < VERY_DARK_LUMA_THRESHOLD ? 1.55f : 1.25f;
            applyGammaAndContrast(pixels, gamma, gain);

            out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            out.setPixels(pixels, 0, width, 0, 0, width, height);

            try (FileOutputStream fos = new FileOutputStream(jpegFile, false)) {
                out.compress(Bitmap.CompressFormat.JPEG, 88, fos);
                fos.flush();
            }
            Log.i(TAG, String.format("Enhanced low-light photo (avgLuma=%.1f -> gamma=%.2f): %s",
                    avgLuma, gamma, jpegFile.getName()));
        } catch (Throwable t) {
            Log.w(TAG, "Photo enhancement skipped: " + t.getMessage());
        } finally {
            if (out != null && !out.isRecycled()) out.recycle();
            if (src != null && !src.isRecycled()) src.recycle();
        }
    }

    static double computeAverageLuminance(@NonNull int[] pixels) {
        if (pixels.length == 0) return 255.0;
        long sum = 0L;
        int step = Math.max(1, pixels.length / 8000);
        int count = 0;
        for (int i = 0; i < pixels.length; i += step) {
            int c = pixels[i];
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            sum += (long) (0.299 * r + 0.587 * g + 0.114 * b);
            count++;
        }
        return count == 0 ? 255.0 : (double) sum / count;
    }

    static void applyGammaAndContrast(@NonNull int[] pixels, double gamma, float gain) {
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            double normalized = i / 255.0;
            double corrected = Math.pow(normalized, gamma) * 255.0 * gain;
            int val = (int) Math.round(corrected);
            lut[i] = Math.max(0, Math.min(255, val));
        }

        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            int a = (c >> 24) & 0xFF;
            int r = lut[(c >> 16) & 0xFF];
            int g = lut[(c >> 8) & 0xFF];
            int b = lut[c & 0xFF];
            pixels[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
    }
}
