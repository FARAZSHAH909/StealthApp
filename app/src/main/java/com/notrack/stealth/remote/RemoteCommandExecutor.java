package com.notrack.stealth.remote;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.telephony.SmsManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.intruder.IntruderAlertManager;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.location.LocationTracker;
import com.notrack.stealth.shutdown.FakeShutdownActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Unified, idempotent remote command dispatcher for both Firebase RTDB (internet) and SMS.
 * Supported actions: LOCK, SIREN, STOP_SIREN, LOCATE, CAPTURE, SHUTDOWN, WIPE.
 */
public final class RemoteCommandExecutor {

    private static final String TAG = "RemoteCommandExec";

    private RemoteCommandExecutor() {
    }

    public static void pollAndExecuteRemoteCommands(@NonNull Context context) {
        List<FirebaseTelemetryClient.RemoteCommand> pending = FirebaseTelemetryClient.fetchPendingCommands(context);
        for (FirebaseTelemetryClient.RemoteCommand cmd : pending) {
            String result = executeCommand(context, cmd.action, "Firebase", null);
            FirebaseTelemetryClient.markCommandExecuted(context, cmd.id, result);
        }
    }

    @NonNull
    public static String executeCommand(
            @NonNull Context context,
            @NonNull String rawAction,
            @NonNull String channel,
            @Nullable String replyPhone) {

        String action = rawAction.trim().toUpperCase(Locale.US);
        Log.i(TAG, "Executing remote command [" + action + "] via " + channel);

        switch (action) {
            case "LOCK": {
                boolean ok = AntiTheftDeviceAdminReceiver.lockDevice(context);
                String msg = ok ? "Device locked" : "Device Admin inactive; cannot lock";
                notifyReply(context, replyPhone, "ANTI-THEFT: " + msg);
                return msg;
            }
            case "SIREN":
            case "ALARM": {
                SirenManager.startSiren(context);
                notifyReply(context, replyPhone, "ANTI-THEFT: Emergency siren activated");
                return "Siren started";
            }
            case "STOP":
            case "STOP_SIREN": {
                SirenManager.stopSiren(context);
                notifyReply(context, replyPhone, "ANTI-THEFT: Siren stopped");
                return "Siren stopped";
            }
            case "LOCATE":
            case "LOCATION": {
                LocationTracker tracker = new LocationTracker(context);
                LocationSnapshot snap = tracker.getCurrentOrLastKnownBlocking(6000L);
                if (snap == null) snap = tracker.getCachedSnapshot();
                if (snap != null) {
                    FirebaseTelemetryClient.pushLocation(context, snap, "remote_locate_" + channel);
                    EmailAlertSender.sendTextAlertOrQueue(
                            context,
                            "[Anti-Theft] Live Location Report (" + channel + ")",
                            snap.toReadableSummary()
                    );
                    notifyReply(context, replyPhone, "ANTI-THEFT LOC: " + snap.getGoogleMapsUrl()
                            + " (Bat " + snap.batteryPercent + "%)");
                    return "Location dispatched: " + snap.getGoogleMapsUrl();
                }
                notifyReply(context, replyPhone, "ANTI-THEFT: Location currently unavailable");
                return "Location unavailable";
            }
            case "CAPTURE":
            case "INTRUDER": {
                IntruderAlertManager.captureAndAlertAsync(context, "Remote Capture (" + channel + ")");
                notifyReply(context, replyPhone, "ANTI-THEFT: Intruder photo/video/audio capture started");
                return "Intruder capture triggered";
            }
            case "SHUTDOWN":
            case "FAKE_SHUTDOWN": {
                FakeShutdownActivity.launch(context);
                notifyReply(context, replyPhone, "ANTI-THEFT: Fake Shutdown screen activated");
                return "Fake Shutdown launched";
            }
            case "WIPE": {
                AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
                if (!cfg.isRemoteWipeEnabled()) {
                    String denied = "Remote Wipe rejected (disabled in app settings)";
                    notifyReply(context, replyPhone, "ANTI-THEFT: " + denied);
                    return denied;
                }
                if (!AntiTheftDeviceAdminReceiver.isAdminActive(context)) {
                    String denied = "Remote Wipe failed (Device Admin not enabled)";
                    notifyReply(context, replyPhone, "ANTI-THEFT: " + denied);
                    return denied;
                }
                LocationSnapshot snap = new LocationTracker(context).getCurrentOrLastKnownBlocking(3000L);
                if (snap != null) {
                    FirebaseTelemetryClient.pushLocation(context, snap, "pre_wipe");
                }
                EmailAlertSender.sendTextAlertOrQueue(
                        context,
                        "[Anti-Theft] REMOTE WIPE EXECUTING",
                        "Remote WIPE command received via " + channel + ".\n"
                                + (snap != null ? snap.toReadableSummary() : "Location unavailable")
                );
                boolean wiped = AntiTheftDeviceAdminReceiver.wipeDeviceIfAuthorized(context);
                return wiped ? "Wipe initiated" : "Wipe failed";
            }
            default:
                return "Unknown command: " + action;
        }
    }

    private static void notifyReply(@NonNull Context context, @Nullable String replyPhone, @NonNull String msg) {
        if (replyPhone != null && !replyPhone.trim().isEmpty()) {
            sendSmsSafe(context, replyPhone.trim(), msg);
        }
    }

    public static void sendSmsSafe(@NonNull Context context, @NonNull String phoneNumber, @NonNull String text) {
        if (phoneNumber.trim().isEmpty()) return;
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "SEND_SMS permission not granted");
            return;
        }
        try {
            SmsManager sms = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? context.getSystemService(SmsManager.class)
                    : SmsManager.getDefault();
            if (sms == null) return;

            if (text.length() > 155) {
                ArrayList<String> parts = sms.divideMessage(text);
                sms.sendMultipartTextMessage(phoneNumber, null, parts, null, null);
            } else {
                sms.sendTextMessage(phoneNumber, null, text, null, null);
            }
            Log.i(TAG, "SMS dispatched to " + phoneNumber);
        } catch (Throwable t) {
            Log.e(TAG, "Failed sending SMS: " + t.getMessage());
        }
    }
}
