package com.notrack.stealth.intruder;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.notrack.stealth.config.AntiTheftConfig;
import com.notrack.stealth.core.NetworkUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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
 * Free Gmail SMTP alert dispatcher with persistent disk retry queue.
 * Sends intruder photos, MP4 video, noise-suppressed audio clips, SIM alerts,
 * and low-battery location warnings using a free Gmail App Password over TLS (port 465).
 */
public final class EmailAlertSender {

    private static final String TAG = "EmailAlertSender";
    private static final String SMTP_HOST = "smtp.gmail.com";
    private static final String SMTP_PORT = "465";
    private static final String QUEUE_DIR_NAME = "pending_alerts";
    private static final long MAX_TOTAL_ATTACHMENT_BYTES = 20L * 1024L * 1024L;

    private EmailAlertSender() {
    }

    public static void sendTextAlertOrQueue(@NonNull Context context, @NonNull String subject, @NonNull String body) {
        sendAlertOrQueue(context, subject, body, Collections.emptyList());
    }

    public static void sendAlertOrQueue(
            @NonNull Context context,
            @NonNull String subject,
            @NonNull String body,
            @NonNull List<File> attachments) {

        AntiTheftConfig cfg = AntiTheftConfig.getInstance(context);
        if (!cfg.isEmailConfigured()) {
            Log.w(TAG, "Gmail SMTP not configured; alert skipped: " + subject);
            return;
        }

        if (!NetworkUtils.isNetworkAvailable(context) || !sendViaGmailSmtp(cfg, subject, body, attachments)) {
            queueToDisk(context, subject, body, attachments);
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
                String jsonStr = readFileString(qFile);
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
                if (sendViaGmailSmtp(cfg, subject, body, attachFiles)) {
                    qFile.delete();
                    Log.i(TAG, "Flushed queued email alert: " + subject);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed flushing queued alert " + qFile.getName() + ": " + t.getMessage());
            }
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
                    Log.w(TAG, "Skipping attachment due to 20MB safety cap: " + f.getName());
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
            try (FileOutputStream fos = new FileOutputStream(qFile)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            Log.i(TAG, "Offline/failed alert queued for automatic retry: " + qFile.getName());
        } catch (Throwable t) {
            Log.e(TAG, "Failed queuing alert to disk: " + t.getMessage());
        }
    }

    private static String readFileString(File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int len;
            while ((len = fis.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
