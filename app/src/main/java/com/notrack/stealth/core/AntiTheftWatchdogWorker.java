package com.notrack.stealth.core;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.location.AntiTheftMonitorService;
import com.notrack.stealth.sim.SimMonitorManager;

import java.util.concurrent.TimeUnit;

/**
 * Self-healing 15-minute WorkManager watchdog that revives AntiTheftMonitorService
 * if aggressive OEM battery savers terminate it, flushes pending offline alerts,
 * and performs SIM integrity verification.
 */
public class AntiTheftWatchdogWorker extends Worker {

    private static final String TAG = "AntiTheftWatchdog";
    private static final String WORK_NAME = "antitheft_self_healing_watchdog";

    public AntiTheftWatchdogWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(ctx);
        try {
            if (!AntiTheftMonitorService.isRunning()) {
                if (cfg.isProtectionArmed()) {
                    Log.w(TAG, "Watchdog detected AntiTheftMonitorService stopped — restarting armed mode");
                    AntiTheftMonitorService.startProtection(ctx);
                } else {
                    Log.w(TAG, "Watchdog keeping remote command stream alive in standby");
                    AntiTheftMonitorService.startRemoteListener(ctx);
                }
            }
            if (cfg.isProtectionArmed()) {
                SimMonitorManager.checkAndAlertIfChanged(ctx);
            }
            AntiTheftMonitorService.checkAndNotifyPermissionHealth(ctx, false);
            if (NetworkUtils.isNetworkAvailable(ctx)) {
                EmailAlertSender.flushPendingQueue(ctx);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Watchdog error: " + t.getMessage(), t);
        }
        return Result.success();
    }

    public static void schedulePeriodic(@NonNull Context context) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                .build();

        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                AntiTheftWatchdogWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build();

        WorkManager.getInstance(context.getApplicationContext()).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
        );
    }

    public static void cancel(@NonNull Context context) {
        try {
            WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(WORK_NAME);
        } catch (Throwable ignored) {
        }
    }
}
