package com.notrack.stealth.remote;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure-Java protocol helper for the Zero-Knowledge, Crash-Proof SMS-to-Cloud Relay.
 *
 * Wire format (single-part GSM-7 ASCII, always <= 160 chars = 1 SMS credit):
 *   ATLOC|<deviceId>|<lat6>,<lng6>|<bat>|<tsMs>|<carrier>|<sig8>
 *
 * Security model:
 * - Neither the plaintext Secret Pairing Key nor the Emergency Web PIN is ever sent over SMS.
 * - <sig8> is the first 8 hex chars of SHA-256(deviceId + "|" + normalizedPairingKey + "|" + tsMs + "|" + lat6 + "," + lng6).
 * - Relay phones never read or display the stolen phone's data; they only forward verified-format
 *   packets to Firebase under antitheft_devices/<deviceId>/relay_locations/<tsMs>.json.
 * - Only the owner's authenticated Web Dashboard (with matching Secret Pairing Key) verifies <sig8>
 *   and displays the relayed trail.
 */
public final class SmsRelayProtocol {

    public static final String PREFIX = "ATLOC|";
    private static final Pattern DEVICE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{6,32}$");
    private static final Pattern SIG_PATTERN = Pattern.compile("^[A-Fa-f0-9]{8}$");

    private SmsRelayProtocol() {
    }

    public static final class RelayPacket {
        @NonNull public final String deviceId;
        public final double lat;
        public final double lng;
        public final int batteryPct;
        public final long timestampMs;
        @NonNull public final String carrier;
        @NonNull public final String sig8;

        public RelayPacket(
                @NonNull String deviceId,
                double lat,
                double lng,
                int batteryPct,
                long timestampMs,
                @NonNull String carrier,
                @NonNull String sig8) {
            this.deviceId = deviceId;
            this.lat = lat;
            this.lng = lng;
            this.batteryPct = batteryPct;
            this.timestampMs = timestampMs;
            this.carrier = carrier;
            this.sig8 = sig8;
        }
    }

    @NonNull
    public static String normalizeKey(@Nullable String rawKey) {
        if (rawKey == null) return "";
        return rawKey.trim().toUpperCase(Locale.US).replaceAll("[-\\s]", "");
    }

    @NonNull
    public static String sanitizeCarrier(@Nullable String carrier) {
        if (carrier == null) return "";
        String clean = carrier.trim().replaceAll("[^A-Za-z0-9 _.-]", "").replace('|', ' ');
        return clean.length() > 12 ? clean.substring(0, 12).trim() : clean;
    }

    /** Computes 8-char uppercase hex signature bound to deviceId, Secret Pairing Key, timestamp & coords. */
    @NonNull
    public static String computeSignature(
            @NonNull String deviceId,
            @Nullable String pairingKey,
            long timestampMs,
            double lat,
            double lng) {
        String normKey = normalizeKey(pairingKey);
        if (normKey.isEmpty()) return "00000000";
        String coords = String.format(Locale.US, "%.6f,%.6f", lat, lng);
        String material = deviceId.trim() + "|" + timestampMs + "|" + coords;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(normKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format(Locale.US, "%02X", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "00000000";
        }
    }

    public static boolean verifySignature(
            @NonNull RelayPacket packet,
            @Nullable String pairingKey) {
        String normKey = normalizeKey(pairingKey);
        if (normKey.isEmpty()) return false;
        String expected = computeSignature(
                packet.deviceId, normKey, packet.timestampMs, packet.lat, packet.lng);
        byte[] a = expected.toUpperCase(Locale.US).getBytes(StandardCharsets.UTF_8);
        byte[] b = packet.sig8.toUpperCase(Locale.US).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    /** Formats a guaranteed single-part GSM-7 ASCII relay packet (<= 160 chars). */
    @NonNull
    public static String formatPacket(
            @NonNull String deviceId,
            double lat,
            double lng,
            int batteryPct,
            long timestampMs,
            @Nullable String carrier,
            @Nullable String pairingKey) {
        int clampedBat = Math.max(0, Math.min(100, batteryPct));
        String safeId = deviceId.trim().replace('|', '-');
        String coords = String.format(Locale.US, "%.6f,%.6f", lat, lng);
        String net = sanitizeCarrier(carrier);
        String sig8 = computeSignature(safeId, pairingKey, timestampMs, lat, lng);
        String msg = PREFIX + safeId + "|" + coords + "|" + clampedBat + "|" + timestampMs + "|" + net + "|" + sig8;
        return msg.length() > 160 ? msg.substring(0, 160) : msg;
    }

    /** Strictly parses and validates an incoming ATLOC| SMS body. Returns null if invalid or malformed. */
    @Nullable
    public static RelayPacket parsePacket(@Nullable String rawBody) {
        if (rawBody == null) return null;
        String trimmed = rawBody.trim();
        if (!trimmed.startsWith(PREFIX)) return null;

        String[] parts = trimmed.split("\\|", -1);
        if (parts.length != 7) return null;

        String deviceId = parts[1].trim();
        if (!DEVICE_ID_PATTERN.matcher(deviceId).matches()) return null;

        String[] coords = parts[2].trim().split(",", -1);
        if (coords.length != 2) return null;

        final double lat;
        final double lng;
        final int bat;
        final long tsMs;
        try {
            lat = Double.parseDouble(coords[0].trim());
            lng = Double.parseDouble(coords[1].trim());
            bat = Integer.parseInt(parts[3].trim());
            tsMs = Long.parseLong(parts[4].trim());
        } catch (NumberFormatException e) {
            return null;
        }

        if (!Double.isFinite(lat) || !Double.isFinite(lng)) return null;
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return null;
        if (bat < 0 || bat > 100) return null;
        // Sanity check timestamp (allow 2020 to 2100)
        if (tsMs < 1577836800000L || tsMs > 4102444800000L) return null;

        String carrier = sanitizeCarrier(parts[5]);
        String sig8 = parts[6].trim().toUpperCase(Locale.US);
        if (!SIG_PATTERN.matcher(sig8).matches()) return null;

        return new RelayPacket(deviceId, lat, lng, bat, tsMs, carrier, sig8);
    }

    /** Masks middle digits of a phone number for safe display/logging (e.g. 0300****567). */
    @NonNull
    public static String maskPhone(@Nullable String rawPhone) {
        if (rawPhone == null) return "unknown";
        String clean = rawPhone.trim();
        if (clean.length() <= 6) return clean;
        int keepStart = Math.min(4, clean.length() - 3);
        int keepEnd = 3;
        return clean.substring(0, keepStart) + "****" + clean.substring(clean.length() - keepEnd);
    }
}
