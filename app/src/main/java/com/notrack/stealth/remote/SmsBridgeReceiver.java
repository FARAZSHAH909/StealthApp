package com.notrack.stealth.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import android.util.Log;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

/**
 * Silent, zero-hang SMS-to-Cloud Relay Receiver.
 * Runs in <0.2ms on the main thread: ignores non-ATLOC messages immediately, strictly
 * validates ATLOC| packets, and hands upload work to WorkManager (persisted across
 * reboots with exponential backoff and duplicate suppression by deviceId+timestamp).
 *
 * Displays ZERO UI and ZERO notifications on the Relay Phone, and never exposes the
 * stolen phone's location to the Relay Phone user.
 */
public class SmsBridgeReceiver extends BroadcastReceiver {

    private static final String TAG = "SmsBridgeReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;

        SmsMessage[] messages;
        try {
            messages = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to extract SMS intent: " + t.getMessage());
            return;
        }
        if (messages == null || messages.length == 0) return;

        for (SmsMessage sms : messages) {
            if (sms == null) continue;
            String body = sms.getMessageBody();
            if (body == null || !body.trim().startsWith(SmsRelayProtocol.PREFIX)) continue;

            SmsRelayProtocol.RelayPacket packet = SmsRelayProtocol.parsePacket(body);
            if (packet == null) {
                Log.w(TAG, "Ignored malformed ATLOC packet");
                continue;
            }

            String sender = sms.getDisplayOriginatingAddress();
            enqueueRelayUpload(context.getApplicationContext(), packet, sender);
        }
    }

    private void enqueueRelayUpload(
            Context appCtx,
            SmsRelayProtocol.RelayPacket packet,
            String senderPhone) {
        try {
            Data input = new Data.Builder()
                    .putString(SmsRelayUploadWorker.KEY_DEVICE_ID, packet.deviceId)
                    .putDouble(SmsRelayUploadWorker.KEY_LAT, packet.lat)
                    .putDouble(SmsRelayUploadWorker.KEY_LNG, packet.lng)
                    .putInt(SmsRelayUploadWorker.KEY_BATTERY, packet.batteryPct)
                    .putLong(SmsRelayUploadWorker.KEY_TIMESTAMP, packet.timestampMs)
                    .putString(SmsRelayUploadWorker.KEY_CARRIER, packet.carrier)
                    .putString(SmsRelayUploadWorker.KEY_SIG, packet.sig8)
                    .putString(SmsRelayUploadWorker.KEY_SENDER_PHONE, senderPhone == null ? "" : senderPhone)
                    .build();

            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();

            OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(SmsRelayUploadWorker.class)
                    .setInputData(input)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .addTag("sms_relay_upload")
                    .build();

            // Deduplicate carrier duplicate SMS deliveries cleanly by deviceId + timestamp
            String uniqueWorkName = "at_relay_" + packet.deviceId + "_" + packet.timestampMs;
            WorkManager.getInstance(appCtx)
                    .enqueueUniqueWork(uniqueWorkName, ExistingWorkPolicy.KEEP, req);
            Log.i(TAG, "Queued relay upload for " + packet.deviceId + " ts=" + packet.timestampMs);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to enqueue relay upload: " + t.getMessage());
        }
    }
}
