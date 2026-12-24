/**
 * FREE PASSWORDLESS GMAIL RELAY (Google Apps Script)
 * --------------------------------------------------
 * Deploy once on your personal Google account (100% free, zero App Password needed):
 *   1. Open https://script.google.com -> New project
 *   2. Paste this entire file and save
 *   3. Click Deploy -> New deployment -> Type: Web app
 *      - Execute as: Me
 *      - Who has access: Anyone
 *   4. Authorize once when Google asks
 *   5. Copy the https://script.google.com/macros/s/.../exec URL into the app Settings
 *
 * Quota: 100 free emails/day on personal Gmail (attachments supported).
 */
function doPost(e) {
  try {
    var payload = JSON.parse(e.postData.contents);
    var to = payload.to;
    var subject = payload.subject || "[Anti-Theft] Security Alert";
    var body = payload.body || "";

    if (!to) {
      return jsonResponse({ ok: false, error: "Missing recipient 'to'" });
    }

    var blobs = [];
    if (payload.attachments && payload.attachments.length > 0) {
      for (var i = 0; i < payload.attachments.length; i++) {
        var att = payload.attachments[i];
        if (!att.base64) continue;
        var decoded = Utilities.base64Decode(att.base64);
        var blob = Utilities.newBlob(
          decoded,
          att.mimeType || "application/octet-stream",
          att.name || ("evidence_" + i)
        );
        blobs.push(blob);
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
