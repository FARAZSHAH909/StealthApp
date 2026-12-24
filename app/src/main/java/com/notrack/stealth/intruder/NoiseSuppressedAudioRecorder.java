package com.notrack.stealth.intruder;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Records a clean, noise-reduced voice clip using Android's VOICE_COMMUNICATION source,
 * hardware NoiseSuppressor + AutomaticGainControl, and a software high-pass + adaptive noise gate
 * to strip ambient street/fan background noise before writing a universal 16kHz WAV file.
 */
public final class NoiseSuppressedAudioRecorder {

    private static final String TAG = "NoiseAudioRecorder";
    private static final int SAMPLE_RATE = 16000;
    private static final int RECORD_SECONDS = 30;

    private NoiseSuppressedAudioRecorder() {
    }

    @SuppressLint("MissingPermission")
    @Nullable
    public static File recordCleanClipBlocking(@NonNull Context context, @NonNull File outDir, @NonNull String prefix) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission not granted");
            return null;
        }
        if (!outDir.exists()) {
            outDir.mkdirs();
        }

        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, 4096);

        AudioRecord recorder = null;
        NoiseSuppressor ns = null;
        AutomaticGainControl agc = null;
        try {
            recorder = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
            );
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                recorder.release();
                recorder = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                );
            }
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize");
                return null;
            }

            int sessionId = recorder.getAudioSessionId();
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) ns.setEnabled(true);
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId);
                if (agc != null) agc.setEnabled(true);
            }

            recorder.startRecording();
            short[] frameBuf = new short[bufSize / 2];
            ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(SAMPLE_RATE * 2 * RECORD_SECONDS);
            long deadline = System.currentTimeMillis() + (RECORD_SECONDS * 1000L);

            // Simple 1st-order high-pass filter state to suppress low-frequency rumble (<130Hz)
            double prevX = 0.0;
            double prevY = 0.0;
            final double alpha = 0.95;

            while (System.currentTimeMillis() < deadline) {
                int read = recorder.read(frameBuf, 0, frameBuf.length);
                if (read > 0) {
                    prevY = filterAndGateFrame(frameBuf, read, prevX, prevY, alpha);
                    prevX = frameBuf[read - 1];
                    for (int i = 0; i < read; i++) {
                        short s = frameBuf[i];
                        pcmOut.write(s & 0xFF);
                        pcmOut.write((s >> 8) & 0xFF);
                    }
                }
            }

            byte[] pcmBytes = pcmOut.toByteArray();
            if (pcmBytes.length < 3200) {
                return null;
            }
            File wavFile = new File(outDir, prefix + "_audio_clean.wav");
            writeWavFile(wavFile, pcmBytes, SAMPLE_RATE, 1, 16);
            Log.i(TAG, "Recorded noise-suppressed audio clip: " + wavFile.getName() + " (" + wavFile.length() + " bytes)");
            return wavFile;
        } catch (Throwable t) {
            Log.e(TAG, "Audio capture error: " + t.getMessage(), t);
            return null;
        } finally {
            try {
                if (ns != null) ns.release();
            } catch (Throwable ignored) {
            }
            try {
                if (agc != null) agc.release();
            } catch (Throwable ignored) {
            }
            if (recorder != null) {
                try {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    recorder.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Applies high-pass filtering and soft spectral noise gating to reduce background noise
     * while preserving clear human speech.
     */
    static double filterAndGateFrame(@NonNull short[] samples, int length, double prevX, double prevY, double alpha) {
        double sumSq = 0.0;
        for (int i = 0; i < length; i++) {
            double x = samples[i];
            double y = alpha * (prevY + x - prevX);
            prevX = x;
            prevY = y;
            int clamped = (int) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, y));
            samples[i] = (short) clamped;
            sumSq += (double) clamped * clamped;
        }
        double rms = Math.sqrt(sumSq / Math.max(1, length));
        // Soft noise gate: attenuate very quiet background hiss below speech floor
        if (rms < 220.0) {
            for (int i = 0; i < length; i++) {
                samples[i] = (short) (samples[i] / 4);
            }
        }
        return prevY;
    }

    private static void writeWavFile(File file, byte[] pcmData, int sampleRate, int channels, int bitsPerSample) throws IOException {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int totalDataLen = pcmData.length + 36;
        try (FileOutputStream out = new FileOutputStream(file)) {
            byte[] header = new byte[44];
            header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
            header[4] = (byte) (totalDataLen & 0xff);
            header[5] = (byte) ((totalDataLen >> 8) & 0xff);
            header[6] = (byte) ((totalDataLen >> 16) & 0xff);
            header[7] = (byte) ((totalDataLen >> 24) & 0xff);
            header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
            header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
            header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0;
            header[20] = 1; header[21] = 0; // PCM
            header[22] = (byte) channels; header[23] = 0;
            header[24] = (byte) (sampleRate & 0xff);
            header[25] = (byte) ((sampleRate >> 8) & 0xff);
            header[26] = (byte) ((sampleRate >> 16) & 0xff);
            header[27] = (byte) ((sampleRate >> 24) & 0xff);
            header[28] = (byte) (byteRate & 0xff);
            header[29] = (byte) ((byteRate >> 8) & 0xff);
            header[30] = (byte) ((byteRate >> 16) & 0xff);
            header[31] = (byte) ((byteRate >> 24) & 0xff);
            header[32] = (byte) (channels * bitsPerSample / 8); header[33] = 0;
            header[34] = (byte) bitsPerSample; header[35] = 0;
            header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
            header[40] = (byte) (pcmData.length & 0xff);
            header[41] = (byte) ((pcmData.length >> 8) & 0xff);
            header[42] = (byte) ((pcmData.length >> 16) & 0xff);
            header[43] = (byte) ((pcmData.length >> 24) & 0xff);
            out.write(header, 0, 44);
            out.write(pcmData);
            out.flush();
        }
    }
}
