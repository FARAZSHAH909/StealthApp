package com.notrack.stealth.guards;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.remote.AntiTheftDeviceAdminReceiver;
import com.notrack.stealth.remote.SirenManager;

/**
 * Pocket/Snatch & Charger-Unplug alarm guard.
 *  - Detects violent snatch acceleration spikes (> 26 m/s^2) while the phone is locked.
 *  - Detects charger cable removal (ACTION_POWER_DISCONNECTED) when Charger Guard is enabled.
 */
public final class SnatchAndChargerGuard implements SensorEventListener {

    private static final String TAG = "SnatchChargerGuard";
    private static final float SNATCH_ACCEL_THRESHOLD = 26.0f;
    private static final long TRIGGER_COOLDOWN_MS = 20_000L;

    private final Context appContext;
    private final SensorManager sensorManager;
    private final Sensor accelerometer;
    private BroadcastReceiver powerReceiver;
    private boolean started = false;
    private long lastTriggerMs = 0L;

    public SnatchAndChargerGuard(@NonNull Context context) {
        this.appContext = context.getApplicationContext();
        this.sensorManager = (SensorManager) appContext.getSystemService(Context.SENSOR_SERVICE);
        this.accelerometer = sensorManager != null
                ? sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                : null;
    }

    public synchronized void start() {
        if (started) return;
        started = true;

        if (sensorManager != null && accelerometer != null) {
            sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_NORMAL);
        }

        powerReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) return;
                AntiTheftConfig cfg = AntiTheftConfig.getInstance(appContext);
                if (!cfg.isProtectionArmed() || !cfg.isChargerGuardEnabled()) return;
                triggerAlarm("Charger unplugged unexpectedly");
            }
        };
        androidx.core.content.ContextCompat.registerReceiver(
                appContext,
                powerReceiver,
                new IntentFilter(Intent.ACTION_POWER_DISCONNECTED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        Log.i(TAG, "Snatch & Charger guard started");
    }

    public synchronized void stop() {
        if (!started) return;
        started = false;
        if (sensorManager != null) {
            try {
                sensorManager.unregisterListener(this);
            } catch (Throwable ignored) {
            }
        }
        if (powerReceiver != null) {
            try {
                appContext.unregisterReceiver(powerReceiver);
            } catch (Throwable ignored) {
            }
            powerReceiver = null;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) return;
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(appContext);
        if (!cfg.isProtectionArmed() || !cfg.isSnatchGuardEnabled()) return;

        // Only trigger snatch alarm when screen is locked (avoids false alarms during normal use)
        KeyguardManager km = (KeyguardManager) appContext.getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isKeyguardLocked()) return;

        float x = event.values[0];
        float y = event.values[1];
        float z = event.values[2];
        double magnitude = Math.sqrt(x * x + y * y + z * z);

        if (magnitude > SNATCH_ACCEL_THRESHOLD) {
            triggerAlarm(String.format("Violent snatch detected (%.1f m/s²)", magnitude));
        }
    }

    private void triggerAlarm(@NonNull String reason) {
        long now = System.currentTimeMillis();
        if (now - lastTriggerMs < TRIGGER_COOLDOWN_MS) return;
        lastTriggerMs = now;

        Log.w(TAG, "Alarm triggered: " + reason);
        AntiTheftConfig.getInstance(appContext).appendActivityLog("Snatch/Power Alert: " + reason);
        AntiTheftDeviceAdminReceiver.lockDevice(appContext);
        SirenManager.startSiren(appContext);
        AntiTheftMonitorService.triggerIntruderCapture(appContext, reason);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
