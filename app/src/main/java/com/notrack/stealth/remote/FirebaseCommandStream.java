package com.notrack.stealth.remote;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;
import com.notrack.stealth.core.SafeExecutor;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-cost, near-instant (<300ms) Firebase RTDB HTTP Server-Sent Events (SSE) listener.
 * Eliminates the 8-20s "pending" wait when clicking Lock / Siren / Locate / Message /
 * Start SMS Tracking from the Web Dashboard.
 *
 * Uses two tiny idle TLS connections (commands + emergency_redirect) with automatic
 * reconnect backoff and zero CPU polling overhead.
 */
public final class FirebaseCommandStream {

    private static final String TAG = "FirebaseCmdStream";
    private static final String NODE_ROOT = "antitheft_devices";

    private static final AtomicBoolean sRunning = new AtomicBoolean(false);
    private static volatile Thread sCommandThread;
    private static volatile Thread sRedirectThread;
    private static volatile HttpURLConnection sCommandConn;
    private static volatile HttpURLConnection sRedirectConn;

    private FirebaseCommandStream() {
    }

    public static void start(@NonNull Context context) {
        if (!sRunning.compareAndSet(false, true)) {
            return;
        }
        final Context appCtx = context.getApplicationContext();

        sCommandThread = new Thread(() -> runStreamLoop(
                appCtx,
                "commands",
                () -> SafeExecutor.runIo("sse-exec-commands", () ->
                        RemoteCommandExecutor.pollAndExecuteRemoteCommands(appCtx))
        ), "AT-SSE-Cmd");
        sCommandThread.setDaemon(true);
        sCommandThread.start();

        sRedirectThread = new Thread(() -> runStreamLoop(
                appCtx,
                "emergency_redirect",
                () -> SafeExecutor.runIo("sse-exec-redirect", () ->
                        EmergencyRedirectTracker.syncAndTick(appCtx))
        ), "AT-SSE-Redirect");
        sRedirectThread.setDaemon(true);
        sRedirectThread.start();

        Log.i(TAG, "Real-time Firebase SSE command & redirect streams started");
    }

    public static void stop() {
        if (!sRunning.compareAndSet(true, false)) {
            return;
        }
        closeQuietly(sCommandConn);
        closeQuietly(sRedirectConn);
        sCommandConn = null;
        sRedirectConn = null;
        if (sCommandThread != null) sCommandThread.interrupt();
        if (sRedirectThread != null) sRedirectThread.interrupt();
        Log.i(TAG, "Real-time Firebase SSE streams stopped");
    }

    public static boolean isRunning() {
        return sRunning.get();
    }

    private static void runStreamLoop(
            @NonNull Context appCtx,
            @NonNull String childNode,
            @NonNull Runnable onEvent) {
        long backoffMs = 3_000L;

        while (sRunning.get()) {
            if (!NetworkUtils.isNetworkAvailable(appCtx)) {
                sleepQuietly(4_000L);
                continue;
            }

            HttpURLConnection conn = null;
            try {
                AntiTheftConfig cfg = AntiTheftConfig.getInstance(appCtx);
                String baseUrl = cfg.getRtdbBaseUrl();
                if (!baseUrl.startsWith("https://")) {
                    sleepQuietly(15_000L);
                    continue;
                }
                String token = cfg.getRtdbAuthToken();
                if (token.isEmpty()) {
                    token = FirebaseAuthClient.getValidIdToken(appCtx);
                }
                String path = NODE_ROOT + "/" + cfg.getDeviceId() + "/" + childNode + ".json";
                String fullUrl = baseUrl + "/" + path + (token.isEmpty() ? "" : "?auth=" + token);

                conn = (HttpURLConnection) new URL(fullUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setRequestProperty("Cache-Control", "no-cache");
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(90_000); // Firebase sends keep-alive every ~30s

                if ("commands".equals(childNode)) {
                    sCommandConn = conn;
                } else {
                    sRedirectConn = conn;
                }

                int code = conn.getResponseCode();
                if (code != 200) {
                    if (code == 401 || code == 403) {
                        FirebaseAuthClient.clearCachedIdToken(appCtx);
                    }
                    Log.w(TAG, "SSE HTTP " + code + " on " + childNode);
                    closeQuietly(conn);
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(backoffMs * 2, 20_000L);
                    continue;
                }

                backoffMs = 3_000L;
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                String currentEvent = "";
                String line;
                while (sRunning.get() && (line = reader.readLine()) != null) {
                    if (line.startsWith("event:")) {
                        currentEvent = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        String data = line.substring(5).trim();
                        if (("put".equals(currentEvent) || "patch".equals(currentEvent))
                                && !data.isEmpty()) {
                            boolean isNullPayload = data.equals("null") || data.contains("\"data\":null");
                            if ("emergency_redirect".equals(childNode) || !isNullPayload) {
                                onEvent.run();
                            }
                        }
                    } else if (line.isEmpty()) {
                        currentEvent = "";
                    }
                }
            } catch (Throwable t) {
                if (sRunning.get()) {
                    Log.w(TAG, "SSE reconnect (" + childNode + "): " + t.getMessage());
                }
            } finally {
                closeQuietly(conn);
                if ("commands".equals(childNode)) sCommandConn = null;
                else sRedirectConn = null;
            }

            if (sRunning.get()) {
                sleepQuietly(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 15_000L);
            }
        }
    }

    private static void closeQuietly(HttpURLConnection conn) {
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
