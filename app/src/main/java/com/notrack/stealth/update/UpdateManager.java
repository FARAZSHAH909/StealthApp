package com.notrack.stealth.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;
import androidx.core.content.FileProvider;

import com.notrack.stealth.MainActivity;
import com.notrack.stealth.R;
import com.notrack.stealth.SessionInstallerHelper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * PRODUCTION-GRADE OVER-THE-AIR (OTA) AUTO-UPDATE & IN-APP UPDATE MANAGER
 *
 * Designed to industry standards (Instagram / Muse AI architecture):
 *  1. Foreground Activity Update Flow: In-App Dialog with live download progress.
 *  2. Background Worker OTA Flow: Intelligent Notification Throttling (0 spam).
 *  3. Dynamic Version Comparison: Evaluates PackageInfo versionCode vs Firebase payload.
 *  4. Dual-Engine Package Installer: PackageInstaller Session API + FileProvider fallback.
 */
public class UpdateManager {

    private static final String TAG = "SafetyUpdateManager";
    public static final String FIREBASE_UPDATE_URL = com.notrack.stealth.BuildConfig.UPDATE_FEED_URL;
    public static final String NOTIFICATION_CHANNEL_ID = "safety_core_updates_v2";
    public static final int NOTIFICATION_ID = 9001;
    public static final int NOTIFICATION_ID_WATCHDOG = 9005;

    private static final String PREFS_NAME = "stealth_update_prefs";
    private static final String KEY_LAST_NOTIFIED_VERSION = "last_notified_version";
    private static final String KEY_LAST_NOTIFIED_TIME = "last_notified_time";
    private static final String KEY_LAST_AUTO_DL_VERSION = "last_auto_dl_version";
    private static final String KEY_LAST_AUTO_DL_TIME = "last_auto_dl_time";
    private static final String KEY_LAST_VERIFIED_APK_SHA256 = "last_verified_apk_sha256";
    private static final long AUTO_DL_RETRY_COOLDOWN_MS = 10 * 60 * 1000L; // 10 min retry window

    public static void recordVerifiedApkSha256(Context context, String sha256) {
        if (context == null || sha256 == null || sha256.trim().isEmpty()) return;
        context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_VERIFIED_APK_SHA256, sha256.trim())
                .apply();
    }

    public static String getLastVerifiedApkSha256(Context context) {
        if (context == null) return "";
        String val = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_VERIFIED_APK_SHA256, "");
        return val == null ? "" : val.trim();
    }

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile boolean sIsForeground = false;

    public static void setActivityInForeground(boolean inForeground) {
        sIsForeground = inForeground;
        Log.d(TAG, "UpdateManager foreground status: " + sIsForeground);
    }

    public static boolean isActivityInForeground() {
        return sIsForeground;
    }

    public interface DownloadProgressListener {
        void onProgress(int percent, long downloadedBytes, long totalBytes);
        void onComplete(File apkFile);
        void onError(String errorMessage);
    }

    public interface UpdateCheckCallback {
        void onCheckStarted();
        void onUpdateAvailable(UpdateInfo info);
        void onAlreadyUpToDate(UpdateInfo info);
        void onError(String errorMessage);
    }

    public static class UpdateInfo {
        public int currentVersionCode = 1;
        public String currentVersionName = "1.0";
        public int serverVersionCode = 1;
        public String serverVersionName = "1.0";
        public String title = "Android System Safety Core";
        public String message = "New System Security Update Available";
        public String apkUrl = "";
        public String sha256 = "";
        public String patchUrl = "";
        public int patchFromVersionCode = -1;
        public String patchSha256 = "";
        public boolean forceUpdate = false;
        public boolean isUpdateAvailable = false;
    }

    /**
     * Returns true when this device supports zero-tap silent PackageInstaller self-updates
     * (Device Owner or Android 12+ same-signer update).
     */
    public static boolean canSilentInstall(Context context) {
        if (context == null) return false;
        return com.notrack.stealth.remote.DeviceOwnerPolicyManager.isDeviceOwner(context)
                || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
    }

    /**
     * Checks for updates with UI callback. On silent-install-capable devices (Device Owner / Android 12+),
     * immediately starts background delta-patch download + zero-tap silent installation without waiting
     * for the user to tap a notification.
     */
    public static void checkInAppUpdate(final Activity activity, final UpdateCheckCallback callback) {
        if (activity == null || activity.isFinishing()) return;

        if (callback != null) {
            MAIN_HANDLER.post(callback::onCheckStarted);
        }

        EXECUTOR.execute(() -> {
            final UpdateInfo info = fetchUpdateInfo(activity);
            MAIN_HANDLER.post(() -> {
                if (activity.isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed())) {
                    return;
                }

                if (info == null) {
                    if (callback != null) callback.onError("Unable to connect to update server.");
                    return;
                }

                if (info.isUpdateAvailable) {
                    if (callback != null) callback.onUpdateAvailable(info);
                    if (canSilentInstall(activity) && autoStartSilentUpdate(activity, info, true)) {
                        return;
                    }
                    // Fallback for older non-Device-Owner devices (< Android 12)
                    showUpdateAvailableNotification(activity, info);
                } else {
                    if (callback != null) callback.onAlreadyUpToDate(info);
                }
            });
        });
    }

    /**
     * Default in-app update check (convenience method).
     */
    public static void checkInAppUpdate(final Activity activity) {
        checkInAppUpdate(activity, null);
    }

    /**
     * Background asynchronous check (used by BootReceiver & SyncWorker).
     */
    public static void checkForUpdateAsync(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        EXECUTOR.execute(() -> checkForUpdateSync(appCtx));
    }

    /**
     * Background synchronous check. On silent-install-capable devices, immediately triggers
     * zero-tap auto-download (delta patch preferred) and silent PackageInstaller commit.
     */
    public static void checkForUpdateSync(Context context) {
        if (context == null) return;

        try {
            UpdateInfo info = fetchUpdateInfo(context);
            if (info == null || !info.isUpdateAvailable) {
                Log.d(TAG, "Sync check: App is already up to date.");
                return;
            }

            if (canSilentInstall(context) && autoStartSilentUpdate(context, info, false)) {
                return;
            }

            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            int lastNotifiedVersion = prefs.getInt(KEY_LAST_NOTIFIED_VERSION, -1);
            long lastNotifiedTime = prefs.getLong(KEY_LAST_NOTIFIED_TIME, 0);
            long now = System.currentTimeMillis();

            // Debounce: 3 minutes if exact same version
            if (lastNotifiedVersion == info.serverVersionCode && (now - lastNotifiedTime) < 3 * 60 * 1000) {
                Log.d(TAG, "Notification throttled: User already notified for version " + info.serverVersionCode + " recently.");
                return;
            }

            Log.i(TAG, "New build detected (v" + info.serverVersionName + " / " + info.serverVersionCode + "). Showing top notification...");

            // Post system tray notification directly at the top with 1-tap download trigger
            showUpdateAvailableNotification(context, info);

            prefs.edit()
                    .putInt(KEY_LAST_NOTIFIED_VERSION, info.serverVersionCode)
                    .putLong(KEY_LAST_NOTIFIED_TIME, now)
                    .apply();

        } catch (Exception e) {
            Log.e(TAG, "Error in checkForUpdateSync: " + e.getMessage(), e);
        }
    }

    /**
     * Immediately triggers zero-tap background download (BSDIFF40 delta patch first, full APK fallback)
     * and silent PackageInstaller session commit without any user click.
     * Falls back to an in-process background download if Android 14+ restricts background FGS start.
     */
    public static boolean autoStartSilentUpdate(Context context, UpdateInfo info, boolean force) {
        if (context == null || info == null || info.apkUrl == null || info.apkUrl.isEmpty()) {
            return false;
        }
        final Context appCtx = context.getApplicationContext();
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int lastAutoVer = prefs.getInt(KEY_LAST_AUTO_DL_VERSION, -1);
        long lastAutoTime = prefs.getLong(KEY_LAST_AUTO_DL_TIME, 0L);
        long now = System.currentTimeMillis();

        if (!force && lastAutoVer == info.serverVersionCode && (now - lastAutoTime) < AUTO_DL_RETRY_COOLDOWN_MS) {
            Log.d(TAG, "Silent auto-update already started recently for v" + info.serverVersionName + " (" + info.serverVersionCode + ")");
            return true;
        }

        prefs.edit()
                .putInt(KEY_LAST_AUTO_DL_VERSION, info.serverVersionCode)
                .putLong(KEY_LAST_AUTO_DL_TIME, now)
                .apply();

        // Remove any stale "Update Available" tap-prompt notification so user knows it is automatic
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {}

        // If exact verified APK is already cached locally, commit silent session immediately
        File dir = getUpdateDirectory(appCtx);
        File cachedApk = new File(dir, "update.apk");
        if (isVerifiedApk(appCtx, cachedApk, info.serverVersionCode, info.sha256)) {
            Log.i(TAG, "Cached APK verified for v" + info.serverVersionName + " — committing silent install immediately");
            EXECUTOR.execute(() -> {
                try {
                    com.notrack.stealth.config.AntiTheftConfig.getInstance(appCtx)
                            .appendActivityLog("Auto-installing cached update v" + info.serverVersionName);
                } catch (Throwable ignored) {}
                SessionInstallerHelper.installApkViaSession(appCtx, cachedApk);
            });
            return true;
        }

        Log.i(TAG, "Starting zero-tap silent auto-update for v" + info.serverVersionName + " (" + info.serverVersionCode + ")");
        try {
            com.notrack.stealth.config.AntiTheftConfig.getInstance(appCtx)
                    .appendActivityLog("Auto-downloading update v" + info.serverVersionName + "...");
        } catch (Throwable ignored) {}

        boolean startedService = UpdateDownloadService.startDownload(
                appCtx,
                info.apkUrl,
                info.serverVersionName,
                info.serverVersionCode,
                info.title,
                info.sha256,
                info.patchUrl,
                info.patchFromVersionCode,
                info.patchSha256
        );

        if (!startedService) {
            Log.w(TAG, "Foreground service start blocked; running headless in-process silent update fallback");
            EXECUTOR.execute(() -> runHeadlessSilentUpdate(appCtx, info));
        }
        return true;
    }

    private static void runHeadlessSilentUpdate(Context appCtx, UpdateInfo info) {
        try {
            File dir = getUpdateDirectory(appCtx);
            File finalApk = new File(dir, "update.apk");

            // 1. Attempt tiny BSDIFF40 delta patch first
            if (info.patchUrl != null && info.patchUrl.startsWith("https://")
                    && info.patchFromVersionCode > 0
                    && info.currentVersionCode == info.patchFromVersionCode) {
                File patchFile = new File(dir, "update.patch");
                File oldApk = new File(appCtx.getApplicationInfo().sourceDir);
                if (oldApk.exists() && downloadFileSimple(info.patchUrl, patchFile)) {
                    boolean patchHashOk = info.patchSha256 != null && !info.patchSha256.trim().isEmpty()
                            && info.patchSha256.trim().equalsIgnoreCase(UpdateDownloadService.calculateSha256(patchFile));
                    if (patchHashOk) {
                        if (finalApk.exists()) finalApk.delete();
                        if (BsPatchHelper.applyPatch(oldApk, patchFile, finalApk)
                                && isVerifiedApk(appCtx, finalApk, info.serverVersionCode, info.sha256)) {
                            patchFile.delete();
                            recordVerifiedApkSha256(appCtx, info.sha256);
                            try {
                                com.notrack.stealth.config.AntiTheftConfig.getInstance(appCtx)
                                        .appendActivityLog("Delta patch applied silently (v" + info.serverVersionName + ")");
                            } catch (Throwable ignored) {}
                            SessionInstallerHelper.installApkViaSession(appCtx, finalApk);
                            return;
                        }
                    }
                    if (patchFile.exists()) patchFile.delete();
                }
            }

            // 2. Fallback to full APK download
            File downloaded = downloadApkInternal(appCtx, info.apkUrl, null);
            if (downloaded != null && isVerifiedApk(appCtx, downloaded, info.serverVersionCode, info.sha256)) {
                recordVerifiedApkSha256(appCtx, info.sha256);
                SessionInstallerHelper.installApkViaSession(appCtx, downloaded);
            } else {
                Log.w(TAG, "Headless silent update failed verification; falling back to tap notification");
                showUpdateAvailableNotification(appCtx, info);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Headless silent update error: " + t.getMessage(), t);
            showUpdateAvailableNotification(appCtx, info);
        }
    }

    /** Strict allowlist for initial OTA release URLs (AND-06). */
    public static boolean isAllowedDownloadUrl(String rawUrl) {
        if (rawUrl == null) return false;
        return rawUrl.trim().startsWith("https://github.com/FARAZSHAH909/StealthApp/releases/download/");
    }

    /** Allowlist for OTA HTTP redirect hops (GitHub release asset CDNs only). */
    public static boolean isAllowedRedirectUrl(String rawUrl) {
        if (rawUrl == null) return false;
        String u = rawUrl.trim();
        return u.startsWith("https://github.com/FARAZSHAH909/StealthApp/releases/download/")
                || u.startsWith("https://objects.githubusercontent.com/")
                || u.startsWith("https://release-assets.githubusercontent.com/");
    }

    private static boolean downloadFileSimple(String fileUrl, File dest) {
        if (!isAllowedDownloadUrl(fileUrl)) {
            Log.w(TAG, "Blocked unapproved delta patch host: " + fileUrl);
            return false;
        }
        HttpURLConnection conn = null;
        try {
            if (dest.exists()) dest.delete();
            URL url = new URL(fileUrl);
            int hops = 0;
            while (hops < 8) {
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile)");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc != null && isAllowedRedirectUrl(loc)) {
                        url = new URL(loc);
                        conn.disconnect();
                        hops++;
                        continue;
                    }
                    Log.w(TAG, "Blocked unapproved redirect host");
                    return false;
                }
                if (code != 200) return false;
                break;
            }
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            return dest.exists() && dest.length() > 100;
        } catch (Throwable t) {
            Log.w(TAG, "downloadFileSimple failed: " + t.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean isVerifiedApk(Context context, File apkFile, int expectedVersionCode, String expectedSha256) {
        if (apkFile == null || !apkFile.exists() || apkFile.length() < 50000) return false;
        // Security hardening (AND-06): fail closed when SHA-256 digest is missing
        if (expectedSha256 == null || expectedSha256.trim().isEmpty()) {
            Log.w(TAG, "Rejected APK: missing expected SHA-256 digest");
            return false;
        }
        try {
            PackageInfo pInfo = context.getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), PackageManager.GET_ACTIVITIES);
            if (pInfo == null || !context.getPackageName().equals(pInfo.packageName)) return false;
            if (expectedVersionCode > 0 && pInfo.versionCode != expectedVersionCode) return false;
            String actual = UpdateDownloadService.calculateSha256(apkFile);
            return actual != null && actual.equalsIgnoreCase(expectedSha256.trim());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Dynamically queries the current installed version and compares with Firebase Realtime Database.
     */
    public static UpdateInfo fetchUpdateInfo(Context context) {
        HttpURLConnection conn = null;
        try {
            Log.i(TAG, "Connecting to Firebase for update definitions...");
            URL url = new URL(FIREBASE_UPDATE_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);

            UpdateInfo info = new UpdateInfo();

            // Dynamically query installed app version
            try {
                PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                info.currentVersionCode = pInfo.versionCode;
                info.currentVersionName = pInfo.versionName != null ? pInfo.versionName : "1.0";
            } catch (Exception ignored) {
                info.currentVersionCode = 1;
                info.currentVersionName = "1.0";
            }

            int code = conn.getResponseCode();
            if (code == 200) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                reader.close();

                String jsonStr = sb.toString().trim();
                if (!jsonStr.isEmpty() && !"null".equalsIgnoreCase(jsonStr)) {
                    JSONObject json = new JSONObject(jsonStr);
                    info.serverVersionCode = json.optInt("version_code", info.currentVersionCode);
                    info.serverVersionName = json.optString("version_name", "2.0");
                    info.forceUpdate = json.optBoolean("force_update", false);
                    String rawApkUrl = json.optString("apk_url", "");
                    // Enforce strict HTTPS GitHub allowlist (AND-06 / CWE-494)
                    if (isAllowedDownloadUrl(rawApkUrl)) {
                        info.apkUrl = rawApkUrl.trim();
                    } else {
                        info.apkUrl = "";
                        Log.w(TAG, "Rejected unapproved APK URL: " + rawApkUrl);
                    }
                    info.sha256 = json.optString("sha256_hash", json.optString("sha256", ""));
                    String rawPatchUrl = json.optString("patch_url", "");
                    if (isAllowedDownloadUrl(rawPatchUrl)) {
                        info.patchUrl = rawPatchUrl.trim();
                        info.patchFromVersionCode = json.optInt("patch_from_version_code", -1);
                        info.patchSha256 = json.optString("patch_sha256", "");
                    }
                    info.title = json.optString("title", info.title);
                    info.message = json.optString("message", info.message);
                }
            }

            // Version comparison: Server version strictly greater than current version
            info.isUpdateAvailable = (info.serverVersionCode > info.currentVersionCode) || info.forceUpdate;
            Log.i(TAG, String.format(Locale.US, "Update Check Result: Installed=v%s (%d) | Server=v%s (%d) | UpdateAvailable=%b",
                    info.currentVersionName, info.currentVersionCode, info.serverVersionName, info.serverVersionCode, info.isUpdateAvailable));
            return info;

        } catch (Exception e) {
            Log.w(TAG, "fetchUpdateInfo failed: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Renders update notification directly in system tray (no modal dialogs in the activity UI).
     */
    public static void showInAppUpdateDialog(final Activity activity, final UpdateInfo info) {
        showUpdateAvailableNotification(activity, info);
    }

    public static void startDownload(final Context context, final String apkUrl, final DownloadProgressListener listener) {
        EXECUTOR.execute(() -> downloadApkInternal(context, apkUrl, listener));
    }

    private static File downloadApkInternal(Context context, String apkUrl, DownloadProgressListener listener) {
        HttpURLConnection conn = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            File dir = new File(context.getCacheDir(), "updates");
            if (!dir.exists()) dir.mkdirs();
            File apkFile = new File(dir, "update.apk");

            if (apkUrl == null || apkUrl.isEmpty() || apkUrl.contains("placeholder")) {
                throw new SecurityException("Missing or invalid APK download URL");
            }

            if (apkUrl.contains("github.com") && apkUrl.contains("/blob/")) {
                apkUrl = apkUrl.replace("/blob/", "/raw/");
                Log.i(TAG, "Converted GitHub blob URL to raw URL: " + apkUrl);
            }

            if (!isAllowedDownloadUrl(apkUrl)) {
                throw new SecurityException("Blocked unapproved APK download host");
            }
            URL url = new URL(apkUrl);
            int redirectHops = 0;
            while (redirectHops < 8) {
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile)");
                conn.setRequestProperty("Accept", "*/*");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(40000);

                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String redirectUrl = conn.getHeaderField("Location");
                    if (redirectUrl != null && isAllowedRedirectUrl(redirectUrl)) {
                        conn.disconnect();
                        url = new URL(redirectUrl);
                        redirectHops++;
                        continue;
                    }
                    throw new SecurityException("Blocked unapproved redirect host");
                }
                if (code == 404) {
                    throw new java.io.IOException("File not found (HTTP 404). If using GitHub, please ensure the repository is Public!");
                } else if (code == 403) {
                    throw new java.io.IOException("Access denied (HTTP 403). Repository must be Public to allow in-app downloads.");
                } else if (code != 200 && code != 206) {
                    throw new java.io.IOException("Server returned HTTP " + code + ": " + conn.getResponseMessage());
                }
                break;
            }

            long totalBytes = conn.getContentLengthLong();
            in = conn.getInputStream();
            out = new FileOutputStream(apkFile);

            byte[] buffer = new byte[32768];
            int read;
            long downloadedBytes = 0;
            long lastProgressUpdate = 0;

            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                downloadedBytes += read;

                long now = System.currentTimeMillis();
                if (listener != null && (now - lastProgressUpdate > 100 || downloadedBytes == totalBytes)) {
                    lastProgressUpdate = now;
                    int percent = totalBytes > 0 ? (int) ((downloadedBytes * 100) / totalBytes) : -1;
                    listener.onProgress(percent, downloadedBytes, totalBytes);
                }
            }
            out.flush();

            if (listener != null) {
                listener.onProgress(100, downloadedBytes, downloadedBytes);
                listener.onComplete(apkFile);
            }
            return apkFile;

        } catch (Exception e) {
            Log.e(TAG, "Download APK failed: " + e.getMessage(), e);
            if (listener != null) {
                listener.onError(e.getLocalizedMessage() != null ? e.getLocalizedMessage() : "Network error");
            }
            return null;
        } finally {
            try {
                if (out != null) out.close();
                if (in != null) in.close();
                if (conn != null) conn.disconnect();
            } catch (Exception ignored) {}
        }
    }

    public static File getUpdateDirectory(Context context) {
        // Security hardening (NEW-02): keep OTA APKs and patches strictly in internal private storage
        File dir = new File(context.getFilesDir(), "updates");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static Intent getInstallIntent(Context context, File apkFile) {
        if (context == null || apkFile == null || !apkFile.exists()) return null;
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    context,
                    context.getPackageName() + ".fileprovider",
                    apkFile
            );

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.setClipData(ClipData.newRawUri("update", apkUri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);

            List<ResolveInfo> resInfoList = context.getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
            for (ResolveInfo resolveInfo : resInfoList) {
                String pkg = resolveInfo.activityInfo.packageName;
                context.grantUriPermission(pkg, apkUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            return intent;
        } catch (Exception e) {
            Log.e(TAG, "Failed to create install intent: " + e.getMessage(), e);
            return null;
        }
    }

    /**
     * Executes installation using PackageInstaller Session API with FileProvider fallback.
     */
    public static void installApk(Context context, File apkFile) {
        if (context == null || apkFile == null || !apkFile.exists()) {
            Log.e(TAG, "installApk: Invalid context or APK does not exist");
            return;
        }

        // Pre-installation Validation: Ensure the APK matches this package and is uncorrupted
        PackageManager pm = context.getPackageManager();
        PackageInfo pkgInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), PackageManager.GET_ACTIVITIES);
        if (pkgInfo == null || !context.getPackageName().equals(pkgInfo.packageName)) {
            Log.e(TAG, "installApk failed: APK file appears corrupted or mismatched package: " + apkFile.getAbsolutePath());
            final Context toastCtx = context.getApplicationContext();
            MAIN_HANDLER.post(() -> Toast.makeText(toastCtx, "Update package is invalid. Deleting file.", Toast.LENGTH_LONG).show());
            apkFile.delete();
            return;
        }
        String expectedSha = getLastVerifiedApkSha256(context);
        if (expectedSha.isEmpty()) {
            Log.e(TAG, "installApk blocked: no verified SHA-256 recorded for update APK");
            apkFile.delete();
            return;
        }
        String actualSha = UpdateDownloadService.calculateSha256(apkFile);
        if (actualSha == null || !actualSha.equalsIgnoreCase(expectedSha)) {
            Log.e(TAG, "installApk blocked: SHA-256 mismatch on APK file");
            apkFile.delete();
            return;
        }

        // On Android 8.0+ (API 26+), verify unknown app sources permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!context.getPackageManager().canRequestPackageInstalls()) {
                try {
                    Intent grantIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                    grantIntent.setData(Uri.parse("package:" + context.getPackageName()));
                    grantIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(grantIntent);
                    final Context toastCtx = context.getApplicationContext();
                    MAIN_HANDLER.post(() -> Toast.makeText(toastCtx, "Please enable 'Allow from this source' to update Anti-Theft Base", Toast.LENGTH_LONG).show());
                    return;
                } catch (Exception e) {
                    Log.w(TAG, "Cannot launch MANAGE_UNKNOWN_APP_SOURCES: " + e.getMessage());
                }
            }
        }

        // Attempt 1: Standard Android FileProvider Package Installer Intent (Presents system install prompt directly)
        boolean launchedFileProvider = false;
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    context,
                    context.getPackageName() + ".fileprovider",
                    apkFile
            );

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.setClipData(ClipData.newRawUri("update", apkUri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);

            List<ResolveInfo> resInfoList = context.getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
            for (ResolveInfo resolveInfo : resInfoList) {
                String pkg = resolveInfo.activityInfo.packageName;
                context.grantUriPermission(pkg, apkUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }

            context.startActivity(intent);
            launchedFileProvider = true;
            Log.i(TAG, "Launched standard Android Package Installer via FileProvider successfully.");

        } catch (Exception e) {
            Log.e(TAG, "FileProvider package installation failed, falling back to SessionInstaller: " + e.getMessage());
        }

        // Attempt 2: Session-Based Installer (PackageInstaller.Session fallback)
        if (!launchedFileProvider) {
            try {
                SessionInstallerHelper.installApkViaSession(context, apkFile);
            } catch (Exception e) {
                Log.w(TAG, "Session installer attempt exception: " + e.getMessage());
                final Context toastCtx = context.getApplicationContext();
                final String errMsg = e.getMessage();
                MAIN_HANDLER.post(() -> Toast.makeText(toastCtx, "Failed to launch installer: " + errMsg, Toast.LENGTH_LONG).show());
            }
        }
    }

    /**
     * Dispatches high-priority heads-up notification to top system tray with 1-tap download trigger.
     */
    public static void showUpdateAvailableNotification(Context context, UpdateInfo info) {
        if (context == null || info == null) return;
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        NOTIFICATION_CHANNEL_ID,
                        "System Security & Updates",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("Critical system updates and security definitions");
                channel.enableVibration(true);
                channel.setShowBadge(true);
                channel.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(channel);
            }

            // Check if APK is already downloaded in local cache and passes full integrity verification
            File dir = getUpdateDirectory(context);
            File apkFile = new File(dir, "update.apk");
            boolean alreadyDownloaded = isVerifiedApk(context, apkFile, info.serverVersionCode, info.sha256);
            if (apkFile.exists() && !alreadyDownloaded) {
                apkFile.delete();
            }

            PendingIntent pi;
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            if (alreadyDownloaded) {
                // Route through UpdateActionReceiver so packageName & SHA-256 are re-verified at tap time (NEW-05)
                Intent installAction = new Intent(context, UpdateActionReceiver.class);
                installAction.setAction(UpdateActionReceiver.ACTION_INSTALL_VERIFIED);
                installAction.putExtra(UpdateDownloadService.EXTRA_VERSION_CODE, info.serverVersionCode);
                installAction.putExtra(UpdateDownloadService.EXTRA_SHA256_HASH, info.sha256);
                pi = PendingIntent.getBroadcast(context, 9002, installAction, piFlags);
            } else {
                // 1-tap broadcast starts high-speed foreground download service
                Intent actionIntent = new Intent(context, UpdateActionReceiver.class);
                actionIntent.setAction(UpdateActionReceiver.ACTION_TRIGGER_DOWNLOAD);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_APK_URL, info.apkUrl);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_VERSION_NAME, info.serverVersionName);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_VERSION_CODE, info.serverVersionCode);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_SHA256_HASH, info.sha256);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_PATCH_URL, info.patchUrl);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_PATCH_FROM_VC, info.patchFromVersionCode);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_PATCH_SHA256, info.patchSha256);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_RELEASE_TITLE, info.title);
                pi = PendingIntent.getBroadcast(context, 9002, actionIntent, piFlags);
            }

            String title = "Update Available (v" + info.serverVersionName + ")";
            String text = alreadyDownloaded
                    ? "Version " + info.serverVersionName + " is downloaded and ready to install."
                    : "Version " + info.serverVersionName + " is available to download and install.";
            String buttonLabel = alreadyDownloaded ? "Install" : "Update";

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_shield)
                    .setLargeIcon(getAppIconBitmap(context))
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(
                            text + "\n\n" + (info.message != null && !info.message.isEmpty() ? info.message : "Security and stability improvements.")
                    ))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .addAction(R.mipmap.ic_launcher, buttonLabel, pi);

            nm.notify(NOTIFICATION_ID, builder.build());
            Log.i(TAG, "Dispatched top system update notification: " + title);

        } catch (Exception e) {
            Log.e(TAG, "Error posting update notification", e);
        }
    }

    public static void showUpdateNotification(Context context, File apkFile, String title, String message, String apkUrl) {
        UpdateInfo info = new UpdateInfo();
        info.title = title;
        info.message = message;
        info.apkUrl = apkUrl;
        showUpdateAvailableNotification(context, info);
    }

    /**
     * Watchdog specific background check executed from isolated process :watchdog.
     * In Staging: posts distinct watchdog backup alert so user can verify both engines.
     * In Production (main): operates in silent standby failsafe mode. It only alerts if primary
     * notification hasn't been posted or if the main service is inactive/failed.
     */
    public static void checkForWatchdogBackupUpdateAsync(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            try {
                UpdateInfo info = fetchUpdateInfo(appCtx);
                if (info == null || !info.isUpdateAvailable) {
                    Log.d(TAG, "Watchdog isolated check: App is up to date.");
                    return;
                }

                if (canSilentInstall(appCtx) && autoStartSilentUpdate(appCtx, info, false)) {
                    return;
                }

                boolean isStaging = "Staging".equalsIgnoreCase(com.notrack.stealth.BuildConfig.ENVIRONMENT_NAME);
                if (!isStaging) {
                    // Production Failsafe Standby Mode:
                    // 1. Check if primary notification is already active in the status bar
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
                        if (nm != null) {
                            StatusBarNotification[] active = nm.getActiveNotifications();
                            if (active != null) {
                                for (StatusBarNotification sbn : active) {
                                    if (sbn.getId() == NOTIFICATION_ID) {
                                        Log.d(TAG, "Watchdog Standby: Primary notification (ID " + NOTIFICATION_ID + ") already active. Silent standby.");
                                        return;
                                    }
                                }
                            }
                        }
                    }

                    // 2. Check if primary update check recently notified this version
                    SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    int lastNotified = prefs.getInt(KEY_LAST_NOTIFIED_VERSION, -1);
                    long lastTime = prefs.getLong(KEY_LAST_NOTIFIED_TIME, 0);
                    long now = System.currentTimeMillis();
                    if (lastNotified >= info.serverVersionCode && (now - lastTime) < 15 * 60 * 1000) {
                        Log.d(TAG, "Watchdog Standby: Primary update recently notified version " + lastNotified + ". Silent standby.");
                        return;
                    }
                }

                Log.i(TAG, "Watchdog isolated process detected update! Posting backup failsafe notification...");
                showWatchdogBackupNotification(appCtx, info);
            } catch (Exception e) {
                Log.e(TAG, "Error in checkForWatchdogBackupUpdateAsync: " + e.getMessage(), e);
            }
        });
    }

    public static void showWatchdogBackupNotification(Context context, UpdateInfo info) {
        if (context == null || info == null) return;
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        NOTIFICATION_CHANNEL_ID,
                        "System Security & Updates",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("Critical system updates and security definitions");
                channel.enableVibration(true);
                channel.setShowBadge(true);
                channel.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(channel);
            }

            File dir = getUpdateDirectory(context);
            File apkFile = new File(dir, "update.apk");
            boolean alreadyDownloaded = isVerifiedApk(context, apkFile, info.serverVersionCode, info.sha256);

            PendingIntent pi;
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            if (alreadyDownloaded) {
                Intent installAction = new Intent(context, UpdateActionReceiver.class);
                installAction.setAction(UpdateActionReceiver.ACTION_INSTALL_VERIFIED);
                installAction.putExtra(UpdateDownloadService.EXTRA_VERSION_CODE, info.serverVersionCode);
                installAction.putExtra(UpdateDownloadService.EXTRA_SHA256_HASH, info.sha256);
                pi = PendingIntent.getBroadcast(context, 9005, installAction, piFlags);
            } else {
                Intent actionIntent = new Intent(context, UpdateActionReceiver.class);
                actionIntent.setAction(UpdateActionReceiver.ACTION_TRIGGER_DOWNLOAD);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_APK_URL, info.apkUrl);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_VERSION_NAME, info.serverVersionName);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_VERSION_CODE, info.serverVersionCode);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_SHA256_HASH, info.sha256);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_PATCH_URL, info.patchUrl);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_PATCH_FROM_VC, info.patchFromVersionCode);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_PATCH_SHA256, info.patchSha256);
                actionIntent.putExtra(UpdateDownloadService.EXTRA_RELEASE_TITLE, info.title);
                pi = PendingIntent.getBroadcast(context, 9005, actionIntent, piFlags);
            }

            boolean isStaging = "Staging".equalsIgnoreCase(com.notrack.stealth.BuildConfig.ENVIRONMENT_NAME);
            String title = isStaging
                    ? "Update Available — Backup (v" + info.serverVersionName + ")"
                    : "Security Update Available (v" + info.serverVersionName + ")";
            String text = isStaging
                    ? "Backup check verified update v" + info.serverVersionName + " is ready to install."
                    : "Security update v" + info.serverVersionName + " is ready to install.";
            String buttonLabel = alreadyDownloaded ? "Install" : "Update";

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_shield)
                    .setLargeIcon(getAppIconBitmap(context))
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(
                            isStaging
                                    ? text + "\n\nVerified independently in background."
                                    : text + "\n\nTap to download and apply the latest update."
                    ))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .addAction(R.mipmap.ic_launcher, buttonLabel, pi);

            nm.notify(NOTIFICATION_ID_WATCHDOG, builder.build());
            Log.i(TAG, "Dispatched Watchdog notification: " + title);
        } catch (Exception e) {
            Log.e(TAG, "Error posting watchdog notification", e);
        }
    }

    public static android.graphics.Bitmap getAppIconBitmap(Context context) {
        try {
            android.graphics.drawable.Drawable d = context.getPackageManager().getApplicationIcon(context.getPackageName());
            int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 128;
            int h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 128;
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
            d.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
            d.draw(canvas);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
