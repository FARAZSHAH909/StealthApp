package com.notrack.stealth.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.SafeExecutor;

/**
 * Intercepts authenticated SMS remote commands even when internet/Wi-Fi is turned off.
 * Format: AT#<SMS_PIN>#<ACTION>
 * Supported actions: LOCK, SIREN, STOP, LOCATE, CAPTURE, SHUTDOWN, WIPE
 */
public class SmsCommandReceiver extends BroadcastReceiver {

    private static final String TAG = "SmsCommandReceiver";
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final long LOCKOUT_DURATION_MS = 15 * 60_000L;

    private static volatile int sFailedPinAttempts = 0;
    private static volatile long sLockoutUntilMs = 0L;

    public static final class ParsedCommand {
        @NonNull public final String pin;
        @NonNull public final String action;

        public ParsedCommand(@NonNull String pin, @NonNull String action) {
            this.pin = pin;
            this.action = action;
        }
    }

    @Nullable
    public static ParsedCommand parseCommandMessage(@Nullable String body) {
        if (body == null) return null;
        String trimmed = body.trim();
        if (!trimmed.regionMatches(true, 0, "AT#", 0, 3)) {
            return null;
        }
        String[] parts = trimmed.split("#", 3);
        if (parts.length != 3) return null;
        String pin = parts[1].trim();
        String action = parts[2].trim();
        if (pin.isEmpty() || action.isEmpty()) return null;
        return new ParsedCommand(pin, action);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        // Allow authenticated SMS remote commands even when Protection is OFF
        if (!cfg.hasSmsCommandPin()) return;

        SmsMessage[] messages = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (messages == null || messages.length == 0) return;

        for (SmsMessage sms : messages) {
            if (sms == null) continue;
            String sender = sms.getDisplayOriginatingAddress();
            String body = sms.getMessageBody();

            ParsedCommand parsed = parseCommandMessage(body);
            if (parsed == null) continue;

            long now = System.currentTimeMillis();
            if (now < sLockoutUntilMs) {
                Log.w(TAG, "SMS command ignored during brute-force lockout window");
                continue;
            }

            if (!cfg.verifySmsCommandPin(parsed.pin)) {
                sFailedPinAttempts++;
                Log.w(TAG, "Rejected SMS command with invalid PIN (attempt " + sFailedPinAttempts + ")");
                if (sFailedPinAttempts >= MAX_FAILED_ATTEMPTS) {
                    sLockoutUntilMs = now + LOCKOUT_DURATION_MS;
                    sFailedPinAttempts = 0;
                    cfg.appendActivityLog("SMS brute-force blocked (15m lockout)");
                    com.notrack.stealth.location.AntiTheftMonitorService.triggerIntruderCapture(
                            context, "SMS PIN Brute-Force Attempt");
                }
                continue;
            }

            sFailedPinAttempts = 0;
            Log.i(TAG, "Authenticated SMS command [" + parsed.action + "] received");
            final Context appCtx = context.getApplicationContext();
            final String replyTo = sender;
            final String action = parsed.action;
            SafeExecutor.runIo("sms-command-" + action, () ->
                    RemoteCommandExecutor.executeCommand(appCtx, action, "SMS", replyTo));
        }
    }
}
