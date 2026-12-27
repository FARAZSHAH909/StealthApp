package com.notrack.stealth.intruder;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import javax.activation.DataHandler;
import javax.activation.FileDataSource;
import javax.mail.Authenticator;
import javax.mail.Message;
import javax.mail.Multipart;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;

/**
 * Free alert email dispatcher with persistent offline disk retry queue.
 *
 * Priority 1 (Passwordless, Recommended): Google Apps Script Web App HTTPS relay.
 *   Requires zero Google App Password or 2FA secrets inside the app.
 * Priority 2 (Optional fallback): Direct Gmail SMTP over TLS (port 465).
 */
public final class EmailAlertSender {

    private static final String TAG = "EmailAlertSender";
    private static final String SMTP_HOST = "smtp.gmail.com";
    private static final String SMTP_PORT = "465";
    private static final String QUEUE_DIR_NAME = "pending_alerts";
    private static final long MAX_TOTAL_ATTACHMENT_BYTES = 18L * 1024L * 1024L;

    private EmailAlertSender() {
    }

    public static void sendTextAlertOrQueue(@NonNull Context context, @NonNull String subject, @NonNull String body) {
        sendAlertOrQueue(context, subject, body, Collections.emptyList());
    }

    private static boolean isAllowedAppsScriptUrl(String url) {
        return url != null && url.trim().startsWith("https://script.google.com/macros/s/");
    }

    private static boolean isAllowedAppsScriptRedirect(String url) {
        if (url == null) return false;
        return url.trim().startsWith("https://script.googleusercontent.com/");
    }

    /**
     * Sends a plain-text alert to an emergency redirect email address
     * via the configured Google Apps Script relay (host-allowlisted per AND-08).
     */
    public static boolean sendTextToRecipient(
            @NonNull Context context,
            @NonNull String recipientEmail,
            @NonNull String subject,
            @NonNull String body) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        String webhookUrl = cfg.getAppsScriptWebhookUrl();
        String to = recipientEmail.trim();
        if (to.isEmpty() || !to.contains("@") || !isAllowedAppsScriptUrl(webhookUrl)) {
            Log.w(TAG, "Blocked invalid or unapproved Apps Script webhook URL");
            return false;
        }
        if (!NetworkUtils.isNetworkAvailable(context)) {
            return false;
        }
        HttpURLConnection conn = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("to", to);
            payload.put("subject", subject);
            payload.put("body", body);
            String relaySecret = cfg.getAppsScriptSecret();
            if (!relaySecret.isEmpty()) {
                payload.put("secret", relaySecret);
            }
            payload.put("attachments", new JSONArray());

            conn = (HttpURLConnection) new URL(webhookUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            byte[] outBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String redirectUrl = conn.getHeaderField("Location");
                conn.disconnect();
                if (isAllowedAppsScriptRedirect(redirectUrl)) {
                    conn = (HttpURLConnection) new URL(redirectUrl).openConnection();
                    conn.setRequestMethod("GET");
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(12_000);
                    conn.setReadTimeout(15_000);
                    code = conn.getResponseCode();
                } else {
                    Log.w(TAG, "Blocked unapproved Apps Script redirect host");
                    return false;
                }
            }
            boolean ok = code >= 200 && code < 300;
            Log.i(TAG, "Emergency redirect email -> " + to + " HTTP " + code);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "sendTextToRecipient failed: " + t.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void sendAlertOrQueue(
            @NonNull Context context,
            @NonNull String subject,
            @NonNull String body,
            @NonNull List<File> attachments) {

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isEmailConfigured()) {
            Log.w(TAG, "Email delivery not configured (set Apps Script URL or SMTP); skipping: " + subject);
            return;
        }

        if (!NetworkUtils.isNetworkAvailable(context) || !dispatchBestChannel(cfg, subject, body, attachments)) {
            queueToDisk(context, subject, body, attachments);
        } else {
            cleanupEvidenceFiles(context, attachments);
        }
    }

    private static void cleanupEvidenceFiles(@NonNull Context context, @NonNull List<File> files) {
        try {
            File evidenceDir = new File(context.getFilesDir(), "intruder_evidence").getCanonicalFile();
            String prefix = evidenceDir.getPath() + File.separator;
            for (File f : files) {
                if (f == null || !f.exists()) continue;
                File canonical = f.getCanonicalFile();
                if (canonical.getPath().startsWith(prefix)) {
                    if (canonical.delete()) {
                        Log.i(TAG, "Removed delivered evidence file: " + canonical.getName());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void flushPendingQueue(@NonNull Context context) {
        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isEmailConfigured() || !NetworkUtils.isNetworkAvailable(context)) {
            return;
        }
        File queueDir = new File(context.getFilesDir(), QUEUE_DIR_NAME);
        if (!queueDir.exists()) return;
        File[] files = queueDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null || files.length == 0) return;

        for (File qFile : files) {
            try {
                String raw = readFileString(qFile);
                String jsonStr = com.notrack.stealth.core.LocalCryptoBox.decryptOrPlain(raw);
                if (jsonStr == null || jsonStr.isEmpty()) continue;
                JSONObject obj = new JSONObject(jsonStr);
                String subject = obj.getString("subject");
                String body = obj.getString("body");
                JSONArray arr = obj.optJSONArray("attachments");
                List<File> attachFiles = new ArrayList<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        File f = new File(arr.getString(i));
                        if (f.exists() && f.length() > 0) {
                            attachFiles.add(f);
                        }
                    }
                }
                if (dispatchBestChannel(cfg, subject, body, attachFiles)) {
                    qFile.delete();
                    cleanupEvidenceFiles(context, attachFiles);
                    cfg.appendActivityLog("Queued alert delivered: " + subject);
                    Log.i(TAG, "Flushed queued email alert: " + subject);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed flushing queued alert " + qFile.getName() + ": " + t.getMessage());
            }
        }
    }

    private static boolean dispatchBestChannel(
            @NonNull AntiTheftConfig cfg,
            @NonNull String subject,
            @NonNull String body,
            @NonNull List<File> attachments) {
        if (cfg.isAppsScriptConfigured()) {
            if (sendViaAppsScript(cfg, subject, body, attachments)) {
                return true;
            }
        }
        if (!cfg.getSmtpAppPassword().isEmpty()) {
            return sendViaGmailSmtp(cfg, subject, body, attachments);
        }
        return false;
    }

    /**
     * Passwordless delivery through the user's free Google Apps Script Web App.
     */
    static boolean sendViaAppsScript(
            @NonNull AntiTheftConfig cfg,
            @NonNull String subject,
            @NonNull String body,
            @NonNull List<File> attachments) {
        HttpURLConnection conn = null;
        try {
            String webhookUrl = cfg.getAppsScriptWebhookUrl();
            if (!isAllowedAppsScriptUrl(webhookUrl)) {
                Log.e(TAG, "Rejected unapproved Apps Script webhook URL (must start with https://script.google.com/macros/s/)");
                return false;
            }

            JSONObject payload = new JSONObject();
            payload.put("to", cfg.getOwnerEmail());
            payload.put("subject", subject);
            payload.put("body", body);
            String relaySecret = cfg.getAppsScriptSecret();
            if (!relaySecret.isEmpty()) {
                payload.put("secret", relaySecret);
            }

            JSONArray arr = new JSONArray();
            long attachedBytes = 0L;
            for (File f : attachments) {
                if (f == null || !f.exists() || f.length() == 0) continue;
                if (attachedBytes + f.length() > MAX_TOTAL_ATTACHMENT_BYTES) {
                    Log.w(TAG, "Skipping attachment exceeding size cap: " + f.getName());
                    continue;
                }
                byte[] bytes = readFileBytes(f);
                JSONObject att = new JSONObject();
                att.put("name", f.getName());
                att.put("mimeType", guessMimeType(f.getName()));
                att.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                arr.put(att);
                attachedBytes += bytes.length;
            }
            payload.put("attachments", arr);

            conn = (HttpURLConnection) new URL(webhookUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(60_000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            byte[] outBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
                os.flush();
            }

            int code = conn.getResponseCode();
            String resp = "";
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                // Google Apps Script executes doPost() and returns 302 -> GET echo URL for JSON result
                String redirectUrl = conn.getHeaderField("Location");
                conn.disconnect();
                if (isAllowedAppsScriptRedirect(redirectUrl)) {
                    conn = (HttpURLConnection) new URL(redirectUrl).openConnection();
                    conn.setRequestMethod("GET");
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(15_000);
                    conn.setReadTimeout(20_000);
                    code = conn.getResponseCode();
                    InputStream ris = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
                    resp = ris != null ? readStream(ris) : "";
                } else {
                    Log.w(TAG, "Blocked unapproved Apps Script redirect host");
                    return false;
                }
            } else {
                InputStream is = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
                resp = is != null ? readStream(is) : "";
            }

            boolean ok = code >= 200 && code < 300 && !resp.contains("\"ok\":false");
            if (ok) {
                cfg.appendActivityLog("Email sent (" + attachments.size() + " files): " + subject);
                Log.i(TAG, "Alert delivered passwordlessly via Google Apps Script: " + subject);
            } else {
                String shortErr = resp.length() > 90 ? resp.substring(0, 90) : resp;
                cfg.appendActivityLog("Email failed (HTTP " + code + "): " + shortErr);
                Log.w(TAG, "Apps Script HTTP " + code + ": " + resp);
            }
            return ok;
        } catch (Throwable t) {
            cfg.appendActivityLog("Email error: " + t.getMessage());
            Log.e(TAG, "Apps Script relay failed: " + t.getMessage(), t);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean sendViaGmailSmtp(
            @NonNull AntiTheftConfig cfg,
            @NonNull String subject,
            @NonNull String body,
            @NonNull List<File> attachments) {
        try {
            final String smtpUser = cfg.getSmtpEmail();
            final String smtpPass = cfg.getSmtpAppPassword();
            final String ownerEmail = cfg.getOwnerEmail();

            Properties props = new Properties();
            props.put("mail.smtp.host", SMTP_HOST);
            props.put("mail.smtp.port", SMTP_PORT);
            props.put("mail.smtp.auth", "true");
            props.put("mail.smtp.ssl.enable", "true");
            props.put("mail.smtp.socketFactory.port", SMTP_PORT);
            props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
            props.put("mail.smtp.connectiontimeout", "15000");
            props.put("mail.smtp.timeout", "30000");
            props.put("mail.smtp.writetimeout", "30000");

            Session session = Session.getInstance(props, new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(smtpUser, smtpPass);
                }
            });

            MimeMessage msg = new MimeMessage(session);
            msg.setFrom(new InternetAddress(smtpUser, "Anti-Theft Security Guard"));
            msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(ownerEmail));
            msg.setSubject(subject, "UTF-8");

            Multipart multipart = new MimeMultipart();
            MimeBodyPart textPart = new MimeBodyPart();
            textPart.setText(body, "UTF-8");
            multipart.addBodyPart(textPart);

            long attachedBytes = 0L;
            for (File f : attachments) {
                if (f == null || !f.exists() || f.length() == 0) continue;
                if (attachedBytes + f.length() > MAX_TOTAL_ATTACHMENT_BYTES) {
                    continue;
                }
                MimeBodyPart attachPart = new MimeBodyPart();
                attachPart.setDataHandler(new DataHandler(new FileDataSource(f)));
                attachPart.setFileName(f.getName());
                multipart.addBodyPart(attachPart);
                attachedBytes += f.length();
            }

            msg.setContent(multipart);
            Transport.send(msg);
            Log.i(TAG, "Email alert delivered via Gmail SMTP to " + ownerEmail + ": " + subject);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Gmail SMTP delivery failed: " + t.getMessage(), t);
            return false;
        }
    }

    private static String guessMimeType(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }

    private static void queueToDisk(
            @NonNull Context context,
            @NonNull String subject,
            @NonNull String body,
            @NonNull List<File> attachments) {
        try {
            File queueDir = new File(context.getFilesDir(), QUEUE_DIR_NAME);
            if (!queueDir.exists()) queueDir.mkdirs();

            JSONObject obj = new JSONObject();
            obj.put("subject", subject);
            obj.put("body", body);
            obj.put("queued_at", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            for (File f : attachments) {
                if (f != null && f.exists()) {
                    arr.put(f.getAbsolutePath());
                }
            }
            obj.put("attachments", arr);

            File qFile = new File(queueDir, "alert_" + System.currentTimeMillis() + ".json");
            String enc = com.notrack.stealth.core.LocalCryptoBox.encrypt(obj.toString());
            if (enc == null) {
                Log.w(TAG, "Alert queue write skipped: Keystore encryption unavailable");
                return;
            }
            try (FileOutputStream fos = new FileOutputStream(qFile)) {
                fos.write(enc.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            Log.i(TAG, "Offline/failed alert queued for automatic retry: " + qFile.getName());
        } catch (Throwable t) {
            Log.e(TAG, "Failed queuing alert to disk: " + t.getMessage());
        }
    }

    private static byte[] readFileBytes(File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = fis.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            return bos.toByteArray();
        }
    }

    private static String readFileString(File file) throws Exception {
        return new String(readFileBytes(file), StandardCharsets.UTF_8);
    }

    private static String readStream(InputStream is) throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        }
    }
}
