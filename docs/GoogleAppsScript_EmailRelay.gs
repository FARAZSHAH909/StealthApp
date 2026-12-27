/**
 * FREE PASSWORDLESS GMAIL RELAY (Google Apps Script — Hardened)
 * -------------------------------------------------------------
 * Deploy once on your personal Google account (100% free, zero App Password needed):
 *   1. Open https://script.google.com -> New project
 *   2. Paste this entire file and save
 *   3. Project Settings -> Script Properties -> add:
 *        RELAY_SECRET          = <strong random secret>
 *        ALLOWED_OWNER_EMAIL   = <your-email@gmail.com>
 *   4. Deploy -> New deployment -> Type: Web app
 *      - Execute as: Me
 *      - Who has access: Anyone
 *   5. Copy the https://script.google.com/macros/s/.../exec URL into app Settings
 *
 * Quota: 100 free emails/day on personal Gmail (attachments supported).
 */
var MAX_ATTACHMENTS = 5;
var MAX_DECODED_BYTES = 10 * 1024 * 1024;
var ALLOWED_MIMES = {
  "image/jpeg": true,
  "image/png": true,
  "video/mp4": true,
  "audio/wav": true,
  "audio/mp4": true
};

function constantTimeEquals(a, b) {
  a = String(a || "");
  b = String(b || "");
  if (a.length !== b.length) return false;
  var diff = 0;
  for (var i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function doPost(e) {
  try {
    var props = PropertiesService.getScriptProperties();
    var expectedSecret = props.getProperty("RELAY_SECRET") || "";
    var allowedEmail = (props.getProperty("ALLOWED_OWNER_EMAIL") || "").trim().toLowerCase();

    if (!expectedSecret || !allowedEmail) {
      return jsonResponse({ ok: false, error: "RELAY_SECRET and ALLOWED_OWNER_EMAIL script properties are required" });
    }

    var payload = JSON.parse(e.postData.contents);
    if (!constantTimeEquals(payload.secret, expectedSecret)) {
      return jsonResponse({ ok: false, error: "Unauthorized" });
    }

    var to = String(payload.to || "").trim().toLowerCase();
    var subject = String(payload.subject || "[Anti-Theft] Security Alert").slice(0, 160);
    var body = String(payload.body || "").slice(0, 20000);

    if (!to) {
      return jsonResponse({ ok: false, error: "Missing recipient 'to'" });
    }
    if (to !== allowedEmail) {
      return jsonResponse({ ok: false, error: "Recipient not allowlisted" });
    }

    var blobs = [];
    if (payload.attachments && payload.attachments.length > 0) {
      var count = Math.min(payload.attachments.length, MAX_ATTACHMENTS);
      var totalBytes = 0;
      for (var i = 0; i < count; i++) {
        var att = payload.attachments[i];
        if (!att || !att.base64) continue;
        var mime = String(att.mimeType || "").toLowerCase();
        if (!ALLOWED_MIMES[mime]) continue;
        var decoded = Utilities.base64Decode(att.base64);
        if (totalBytes + decoded.length > MAX_DECODED_BYTES) continue;
        totalBytes += decoded.length;
        var safeName = String(att.name || ("evidence_" + i)).replace(/[^A-Za-z0-9._-]/g, "_").slice(0, 64);
        blobs.push(Utilities.newBlob(decoded, mime, safeName));
      }
    }

    var options = {
      name: "Anti-Theft Security Guard"
    };
    if (blobs.length > 0) {
      options.attachments = blobs;
    }

    GmailApp.sendEmail(to, subject, body, options);
    return jsonResponse({ ok: true, sent_attachments: blobs.length });
  } catch (err) {
    return jsonResponse({ ok: false, error: String(err) });
  }
}

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
