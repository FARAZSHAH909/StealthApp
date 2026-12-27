package com.notrack.stealth.guards;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.SafeExecutor;
import com.notrack.stealth.intruder.EmailAlertSender;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.location.LocationTracker;
import com.notrack.stealth.location.OfflineLocationQueue;
import com.notrack.stealth.remote.FirebaseTelemetryClient;
import com.notrack.stealth.remote.RemoteCommandExecutor;

/**
 * Connectivity / Airplane-Mode Drop Trap.
 * Immediately caches last known GPS snapshot when connectivity drops and flushes
 * pending offline locations & queued emails automatically the instant network returns.
 */
public final class ConnectivityDropTrap {

    private static final String TAG = "ConnectivityDropTrap";
    private final Context appContext;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver airplaneReceiver;
    private boolean started = false;
    private long lastDropAlertMs = 0L;

    public ConnectivityDropTrap(@NonNull Context context) {
        this.appContext = context.getApplicationContext();
        this.cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    public synchronized void start() {
        if (started) return;
        started = true;

        if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    SafeExecutor.runIo("drop-trap-flush", () -> {
                        FirebaseTelemetryClient.flushOfflineLocations(appContext);
                        EmailAlertSender.flushPendingQueue(appContext);
                    });
                }

                @Override
                public void onLost(@NonNull Network network) {
                    handleConnectivityLost("Network lost");
                }
            };
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                cm.registerNetworkCallback(req, networkCallback);
            } catch (Throwable t) {
                Log.w(TAG, "registerNetworkCallback error: " + t.getMessage());
            }
        }

        airplaneReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !Intent.ACTION_AIRPLANE_MODE_CHANGED.equals(intent.getAction())) return;
                boolean turnedOn = intent.getBooleanExtra("state", false);
                if (turnedOn) {
                    handleConnectivityLost("Airplane mode toggled ON");
                }
            }
        };
        androidx.core.content.ContextCompat.registerReceiver(
                appContext,
                airplaneReceiver,
                new IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    public synchronized void stop() {
        if (!started) return;
        started = false;
        if (cm != null && networkCallback != null) {
            try {
                cm.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {
            }
            networkCallback = null;
        }
        if (airplaneReceiver != null) {
            try {
                appContext.unregisterReceiver(airplaneReceiver);
            } catch (Throwable ignored) {
            }
            airplaneReceiver = null;
        }
    }

    private void handleConnectivityLost(@NonNull String reason) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(appContext);
        if (!cfg.isProtectionArmed()) return;

        long now = System.currentTimeMillis();
        if (now - lastDropAlertMs < 45_000L) return;
        lastDropAlertMs = now;

        SafeExecutor.runIo("connectivity-drop-trap", () -> {
            com.notrack.stealth.location.LastGaspHelper.recordLastGasp(appContext, "connectivity_drop");
            LocationSnapshot snap = new LocationTracker(appContext).getCachedSnapshot();
            cfg.appendActivityLog("Signal drop trap: " + reason);
            String trusted = cfg.getTrustedPhone();
            if (!trusted.isEmpty() && snap != null) {
                RemoteCommandExecutor.sendSmsSafe(
                        appContext,
                        trusted,
                        "ANTI-THEFT SIGNAL DROP (" + reason + ") Last Loc: " + snap.getGoogleMapsUrl()
                );
            }
        });
    }
}
