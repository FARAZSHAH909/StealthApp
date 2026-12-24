package com.notrack.stealth.core;

import android.util.Log;

import androidx.annotation.NonNull;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared bounded thread pools with uncaught exception guards so background
 * telemetry, camera/audio capture, or SMTP failures never crash the process.
 */
public final class SafeExecutor {

    private static final String TAG = "SafeExecutor";

    private static final ExecutorService IO_POOL = Executors.newFixedThreadPool(
            4, new NamedThreadFactory("AT-IO"));
    private static final ExecutorService ALERT_POOL = Executors.newSingleThreadExecutor(
            new NamedThreadFactory("AT-Alert"));

    private SafeExecutor() {
    }

    public static void runIo(@NonNull String taskName, @NonNull Runnable task) {
        IO_POOL.execute(wrap(taskName, task));
    }

    public static void runAlertSequential(@NonNull String taskName, @NonNull Runnable task) {
        ALERT_POOL.execute(wrap(taskName, task));
    }

    private static Runnable wrap(final String taskName, final Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable t) {
                Log.e(TAG, "Isolated failure in task [" + taskName + "]: " + t.getMessage(), t);
            }
        };
    }

    private static final class NamedThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger counter = new AtomicInteger(1);

        NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(@NonNull Runnable r) {
            Thread t = new Thread(r, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, throwable) ->
                    Log.e(TAG, "Uncaught exception in " + thread.getName(), throwable));
            return t;
        }
    }
}
