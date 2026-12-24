package com.notrack.stealth.sim;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.location.LocationTracker;
import com.notrack.stealth.remote.FirebaseTelemetryClient;
import com.notrack.stealth.remote.RemoteCommandExecutor;

import java.util.ArrayList;
import java.util.List;

/**
 * Monitors SIM slot subscriptions and detects SIM removal or replacement.
 * Dispatches immediate Gmail SMTP, SMS, and Firebase RTDB alerts with new SIM details and location.
 */
public final class SimMonitorManager {

    private static final String TAG = "SimMonitorManager";
    private static volatile long sLastAlertSentMs = 0L;
    private static final long ALERT_DEBOUNCE_MS = 30_000L;

    private SimMonitorManager() {
    }

    public static void captureBaseline(@NonNull Context context) {
        SimSnapshot current = readCurrentSnapshot(context);
        AntiTheftConfig.getInstance(context).setSimBaselineJson(current.toJsonString());
        Log.i(TAG, "SIM baseline captured: " + current.toReadableSummary());
    }

    @NonNull
    public static String getCurrentSimSummary(@NonNull Context context) {
        return readCurrentSnapshot(context).toReadableSummary();
    }

    public static synchronized void checkAndAlertIfChanged(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isProtectionArmed()) return;

        String baselineJson = cfg.getSimBaselineJson();
        SimSnapshot current = readCurrentSnapshot(context);
        if (baselineJson.isEmpty()) {
            cfg.setSimBaselineJson(current.toJsonString());
            return;
        }

        SimSnapshot baseline = SimSnapshot.fromJsonString(baselineJson);
        boolean simAbsent = current.simState == TelephonyManager.SIM_STATE_ABSENT || current.slots.isEmpty();
        boolean changed = current.differsFrom(baseline);

        if (!simAbsent && !changed) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - sLastAlertSentMs < ALERT_DEBOUNCE_MS) {
            return;
        }
        sLastAlertSentMs = now;

        String alertType = simAbsent ? "SIM_REMOVED" : "SIM_REPLACED";
        LocationSnapshot loc = new LocationTracker(context).getCurrentOrLastKnownBlocking(5000L);

        StringBuilder msg = new StringBuilder();
        msg.append("ANTI-THEFT SIM CARD ALERT: ").append(alertType).append("\n\n");
        msg.append("Current SIM Status:\n").append(current.toReadableSummary()).append("\n\n");
        msg.append("Previous Baseline:\n").append(baseline.toReadableSummary()).append("\n\n");
        if (loc != null) {
            msg.append(loc.toReadableSummary());
            FirebaseTelemetryClient.pushLocation(context, loc, "sim_change");
        } else {
            msg.append("Location: Unavailable");
        }

        FirebaseTelemetryClient.pushAlertEvent(context, alertType, current.toReadableSummary(), loc);
        EmailAlertSender.sendTextAlertOrQueue(
                context,
                "[Anti-Theft] URGENT SIM ALERT (" + alertType + ")",
                msg.toString()
        );

        String trusted = cfg.getTrustedPhone();
        if (!trusted.isEmpty() && !simAbsent) {
            String maps = loc != null ? loc.getGoogleMapsUrl() : "No GPS";
            RemoteCommandExecutor.sendSmsSafe(
                    context,
                    trusted,
                    "ANTI-THEFT SIM CHANGED! " + current.toReadableSummary() + " | Loc: " + maps
            );
        }

        // Update baseline only after replacement settles so repeated broadcasts don't loop infinitely
        if (!simAbsent && !current.slots.isEmpty()) {
            cfg.setSimBaselineJson(current.toJsonString());
        }
    }

    @SuppressLint({"MissingPermission", "HardwareIds"})
    @NonNull
    public static SimSnapshot readCurrentSnapshot(@NonNull Context context) {
        TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
        int simState = tm != null ? tm.getSimState() : TelephonyManager.SIM_STATE_UNKNOWN;
        List<SimSnapshot.SlotInfo> slots = new ArrayList<>();

        boolean hasPhoneState = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasPhoneNumbers = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_NUMBERS)
                == PackageManager.PERMISSION_GRANTED;

        if (hasPhoneState) {
            try {
                SubscriptionManager sm = (SubscriptionManager) context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                if (sm != null) {
                    List<SubscriptionInfo> active = sm.getActiveSubscriptionInfoList();
                    if (active != null) {
                        for (SubscriptionInfo info : active) {
                            String number = "";
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasPhoneNumbers) {
                                try {
                                    number = sm.getPhoneNumber(info.getSubscriptionId());
                                } catch (Throwable ignored) {
                                }
                            } else if (info.getNumber() != null) {
                                number = info.getNumber();
                            }
                            String carrier = info.getCarrierName() != null ? info.getCarrierName().toString() : "";
                            String mccMnc = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                                    ? (safeStr(info.getMccString()) + "-" + safeStr(info.getMncString()))
                                    : (info.getMcc() + "-" + info.getMnc());
                            slots.add(new SimSnapshot.SlotInfo(
                                    info.getSimSlotIndex(),
                                    info.getSubscriptionId(),
                                    carrier,
                                    safeStr(number),
                                    mccMnc
                            ));
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "SubscriptionManager query error: " + t.getMessage());
            }

            if (slots.isEmpty() && tm != null && simState == TelephonyManager.SIM_STATE_READY) {
                String line1 = "";
                if (hasPhoneNumbers) {
                    try {
                        line1 = safeStr(tm.getLine1Number());
                    } catch (Throwable ignored) {
                    }
                }
                slots.add(new SimSnapshot.SlotInfo(
                        0,
                        0,
                        safeStr(tm.getSimOperatorName()),
                        line1,
                        safeStr(tm.getSimOperator())
                ));
            }
        }
        return new SimSnapshot(simState, slots);
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}
