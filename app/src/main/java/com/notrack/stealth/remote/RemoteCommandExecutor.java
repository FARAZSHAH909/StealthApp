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

        String trimmed = rawAction.trim();
        String upper = trimmed.toUpperCase(Locale.US);
        String action = upper;
        String arg = "";
        int spaceIdx = trimmed.indexOf(' ');
        if (spaceIdx > 0) {
            action = trimmed.substring(0, spaceIdx).trim().toUpperCase(Locale.US);
            arg = trimmed.substring(spaceIdx + 1).trim();
        }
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
            case "MESSAGE":
            case "LOST": {
                AntiTheftDeviceAdminReceiver.lockDevice(context);
                LostPhoneMessageActivity.show(context, arg);
                notifyReply(context, replyPhone, "ANTI-THEFT: Lost phone message displayed");
                return "Lost phone message shown";
            }
            case "HIDE": {
                com.notrack.stealth.stealth.StealthIconManager.setIconHidden(context, true);
                notifyReply(context, replyPhone, "ANTI-THEFT: App icon hidden (send UNHIDE to restore)");
                return "App icon hidden";
            }
            case "UNHIDE":
            case "SHOW": {
                com.notrack.stealth.stealth.StealthIconManager.setIconHidden(context, false);
                notifyReply(context, replyPhone, "ANTI-THEFT: App icon restored");
                return "App icon restored";
            }
            case "TRACK_SMS":
            case "REDIRECT_SMS": {
                String target = !arg.isEmpty() ? arg : (replyPhone != null ? replyPhone.trim() : "");
                if (target.isEmpty()) {
                    return "No target phone number provided";
                }
                EmergencyRedirectTracker.start(context, target, EmergencyRedirectTracker.getTargetEmail(context), 60);
                EmergencyRedirectTracker.sendLiveUpdateNow(context);
                notifyReply(context, replyPhone, "ANTI-THEFT: Live SMS tracking active (60s) -> " + target);
                return "Live SMS tracking started -> " + target;
            }
            case "STOP_SMS":
            case "STOP_TRACK": {
                EmergencyRedirectTracker.stop(context);
                notifyReply(context, replyPhone, "ANTI-THEFT: Live SMS tracking stopped");
                return "Live SMS tracking stopped";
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
                // 2-step safety gate: issue a 5-minute 6-digit OTP before wiping anything
                int code = 100000 + new java.security.SecureRandom().nextInt(900000);
                String otp = String.valueOf(code);
                cfg.setPendingWipeOtp(otp, System.currentTimeMillis() + 5 * 60_000L);
                cfg.appendActivityLog("WIPE requested — awaiting 2-step OTP confirmation");

                String promptMsg = "ANTI-THEFT WIPE CONFIRMATION REQUIRED!\n"
                        + "Your 5-minute one-time code is: " + otp + "\n"
                        + "To confirm factory reset, send:\nAT#<PIN>#CONFIRM_WIPE " + otp + "\n"
                        + "(If you did not request this, ignore this message.)";
                EmailAlertSender.sendTextAlertOrQueue(
                        context,
                        "[Anti-Theft] CONFIRM REMOTE WIPE (Code: " + otp + ")",
                        promptMsg
                );
                notifyReply(context, replyPhone, "ANTI-THEFT: Send CONFIRM_WIPE " + otp + " within 5 min to erase device.");
                String trusted = cfg.getTrustedPhone();
                if (!trusted.isEmpty() && (replyPhone == null || !trusted.equals(replyPhone))) {
                    sendSmsSafe(context, trusted, "ANTI-THEFT WIPE OTP: " + otp + " (expires in 5 min)");
                }
                return "Awaiting 2-step WIPE confirmation OTP";
            }
            case "CONFIRM_WIPE": {
                AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
                if (!cfg.isRemoteWipeEnabled()) {
                    String denied = "Remote Wipe disabled in settings";
                    notifyReply(context, replyPhone, "ANTI-THEFT: " + denied);
                    return denied;
                }
                if (arg.isEmpty() || !cfg.verifyAndConsumeWipeOtp(arg)) {
                    String denied = "Invalid or expired WIPE confirmation code";
                    cfg.appendActivityLog("Blocked WIPE attempt: " + denied);
                    notifyReply(context, replyPhone, "ANTI-THEFT: " + denied);
                    return denied;
                }
                LocationSnapshot snap = new LocationTracker(context).getCurrentOrLastKnownBlocking(3000L);
                if (snap != null) {
                    FirebaseTelemetryClient.pushLocation(context, snap, "pre_wipe");
                }
                EmailAlertSender.sendTextAlertOrQueue(
                        context,
                        "[Anti-Theft] REMOTE WIPE CONFIRMED & EXECUTING",
                        "2-step WIPE confirmation verified via " + channel + ".\n"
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

    public static boolean sendSmsSafe(@NonNull Context context, @NonNull String phoneNumber, @NonNull String text) {
        String target = phoneNumber.trim();
        if (target.isEmpty()) return false;
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "SEND_SMS permission not granted");
            return false;
        }
        // Attempt 1: default SmsManager
        try {
            SmsManager sms = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? context.getSystemService(SmsManager.class)
                    : SmsManager.getDefault();
            if (sms != null) {
                dispatchWithSmsManager(sms, target, text);
                Log.i(TAG, "SMS dispatched to " + target);
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Default SmsManager failed, trying SIM fallback: " + t.getMessage());
        }

        // Attempt 2: Dual-SIM active subscription fallback (Android 5.1+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            try {
                android.telephony.SubscriptionManager sm =
                        (android.telephony.SubscriptionManager) context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                if (sm != null && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
                        == PackageManager.PERMISSION_GRANTED) {
                    List<android.telephony.SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
                    if (subs != null) {
                        for (android.telephony.SubscriptionInfo sub : subs) {
                            try {
                                SmsManager subSms = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                        ? context.getSystemService(SmsManager.class).createForSubscriptionId(sub.getSubscriptionId())
                                        : SmsManager.getSmsManagerForSubscriptionId(sub.getSubscriptionId());
                                if (subSms != null) {
                                    dispatchWithSmsManager(subSms, target, text);
                                    Log.i(TAG, "SMS dispatched via SIM subId=" + sub.getSubscriptionId() + " to " + target);
                                    return true;
                                }
                            } catch (Throwable inner) {
                                Log.w(TAG, "SIM subId=" + sub.getSubscriptionId() + " SMS failed: " + inner.getMessage());
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "Dual-SIM fallback failed: " + t.getMessage());
            }
        }
        return false;
    }

    private static void dispatchWithSmsManager(@NonNull SmsManager sms, @NonNull String target, @NonNull String text) {
        if (text.length() > 155) {
            ArrayList<String> parts = sms.divideMessage(text);
            sms.sendMultipartTextMessage(target, null, parts, null, null);
        } else {
            sms.sendTextMessage(target, null, text, null, null);
        }
    }
}
