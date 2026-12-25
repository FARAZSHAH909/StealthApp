package com.notrack.stealth.location;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.remote.FirebaseTelemetryClient;

import java.util.concurrent.TimeUnit;

/**
 * Battery-friendly WorkManager job constrained to NetworkType.CONNECTED.
 * Automatically uploads queued Last-Gasp snapshots & emails when internet returns,
 * including after a device restart.
 */
public class LastGaspSyncWorker extends Worker {

    private static final String TAG = "LastGaspSyncWorker";
    private static final String UNIQUE_WORK_NAME = "antitheft_last_gasp_sync";

    public LastGaspSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    public static void enqueue(@NonNull Context context) {
        try {
            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();

            OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(LastGaspSyncWorker.class)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .build();

            WorkManager.getInstance(context.getApplicationContext()).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
            );
        } catch (Throwable t) {
            Log.w(TAG, "enqueue failed: " + t.getMessage());
        }
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        try {
            FirebaseTelemetryClient.flushOfflineLocations(ctx);
            EmailAlertSender.flushPendingQueue(ctx);
            if (OfflineLocationQueue.hasPending(ctx)) {
                return Result.retry();
            }
            return Result.success();
        } catch (Throwable t) {
            Log.w(TAG, "doWork retry due to: " + t.getMessage());
            return Result.retry();
        }
    }
}
