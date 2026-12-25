package com.notrack.stealth.remote;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.notrack.stealth.config.AntiTheftConfig;

import org.json.JSONObject;

/**
 * Reliable, offline-persisted WorkManager worker executed on a Relay Phone.
 * Uploads a single validated ATLOC| packet strictly under:
 *   antitheft_devices/<stolenDeviceId>/relay_locations/<timestampMs>.json
 *
 * Uses exponential backoff if the network drops temporarily, and never touches
 * the Relay Phone's own device node or local UI.
 */
public class SmsRelayUploadWorker extends Worker {

    private static final String TAG = "SmsRelayUploadWorker";

    public static final String KEY_DEVICE_ID = "device_id";
    public static final String KEY_LAT = "lat";
    public static final String KEY_LNG = "lng";
    public static final String KEY_BATTERY = "battery_pct";
    public static final String KEY_TIMESTAMP = "timestamp";
    public static final String KEY_CARRIER = "carrier";
    public static final String KEY_SIG = "relay_sig";
    public static final String KEY_SENDER_PHONE = "sender_phone";

    public SmsRelayUploadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        try {
            String deviceId = getInputData().getString(KEY_DEVICE_ID);
            String sig = getInputData().getString(KEY_SIG);
            String carrier = getInputData().getString(KEY_CARRIER);
            String senderPhone = getInputData().getString(KEY_SENDER_PHONE);
            double lat = getInputData().getDouble(KEY_LAT, Double.NaN);
            double lng = getInputData().getDouble(KEY_LNG, Double.NaN);
            int battery = getInputData().getInt(KEY_BATTERY, -1);
            long timestamp = getInputData().getLong(KEY_TIMESTAMP, 0L);

            if (deviceId == null || deviceId.isEmpty() || sig == null || sig.isEmpty()
                    || !Double.isFinite(lat) || !Double.isFinite(lng) || timestamp <= 0L) {
                return Result.failure();
            }

            Context ctx = getApplicationContext();
            String relayDeviceId = AntiTheftConfig.getInstance(ctx).getDeviceId();

            JSONObject payload = new JSONObject();
            payload.put("device_id", deviceId);
            payload.put("lat", lat);
            payload.put("lng", lng);
            payload.put("battery_pct", battery);
            payload.put("timestamp", timestamp);
            payload.put("network", carrier == null || carrier.isEmpty() ? "SMS_RELAY" : carrier);
            payload.put("provider", "sms_relay");
            payload.put("trigger", "sms_relay");
            payload.put("source", "sms_relay");
            payload.put("relay_sig", sig);
            payload.put("relayed_from", SmsRelayProtocol.maskPhone(senderPhone));
            payload.put("relayed_by_device", relayDeviceId);
            payload.put("relayed_at", System.currentTimeMillis());

            boolean ok = FirebaseTelemetryClient.pushRelayLocation(ctx, deviceId, timestamp, payload.toString());
            if (ok) {
                Log.i(TAG, "Relayed offline GPS fix for " + deviceId + " (ts=" + timestamp + ")");
                return Result.success();
            }
            return Result.retry();
        } catch (Throwable t) {
            Log.w(TAG, "Relay upload retry due to error: " + t.getMessage());
            return Result.retry();
        }
    }
}
