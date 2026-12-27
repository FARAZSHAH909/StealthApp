package com.notrack.stealth;

import com.notrack.stealth.config.PasswordCrypto;
import com.notrack.stealth.core.NetworkUtils;
import com.notrack.stealth.location.LocationSnapshot;
import com.notrack.stealth.remote.SmsCommandReceiver;
import com.notrack.stealth.sim.SimSnapshot;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * Unit tests covering cryptography, SMS remote command parsing,
 * SIM snapshot diffing, location serialization, and phone number normalization.
 */
public class AntiTheftUnitTest {

    @Test
    public void passwordCryptoVerifiesCorrectly() {
        String salt1 = PasswordCrypto.generateSalt();
        String salt2 = PasswordCrypto.generateSalt();
        assertNotEquals(salt1, salt2);

        String hash = PasswordCrypto.hashSecret("4829", salt1);
        assertFalse(hash.isEmpty());
        assertTrue(PasswordCrypto.verifySecret("4829", hash, salt1));
        assertFalse(PasswordCrypto.verifySecret("0000", hash, salt1));
        assertFalse(PasswordCrypto.verifySecret("4829", hash, salt2));
    }

    @Test
    public void smsCommandParserHandlesValidAndInvalidFormats() {
        SmsCommandReceiver.ParsedCommand cmd = SmsCommandReceiver.parseCommandMessage("  at#9911#SIREN  ");
        assertNotNull(cmd);
        assertEquals("9911", cmd.pin);
        assertEquals("SIREN", cmd.action);

        assertNull(SmsCommandReceiver.parseCommandMessage("Hello there"));
        assertNull(SmsCommandReceiver.parseCommandMessage("AT##LOCK"));
        assertNull(SmsCommandReceiver.parseCommandMessage("AT#1234"));
        assertNull(SmsCommandReceiver.parseCommandMessage(null));
    }

    @Test
    public void simSnapshotDetectsReplacementAndRoundTrips() {
        SimSnapshot baseline = new SimSnapshot(5, Collections.singletonList(
                new SimSnapshot.SlotInfo(0, 12, "Jazz", "+923001112233", "410-01")
        ));
        SimSnapshot restored = SimSnapshot.fromJsonString(baseline.toJsonString());
        assertFalse(restored.differsFrom(baseline));

        SimSnapshot swapped = new SimSnapshot(5, Collections.singletonList(
                new SimSnapshot.SlotInfo(0, 27, "Zong", "+923119998877", "410-04")
        ));
        assertTrue(swapped.differsFrom(baseline));
    }

    @Test
    public void locationSnapshotFormatsMapsUrlAndSummary() {
        LocationSnapshot snap = new LocationSnapshot(24.8607, 67.0011, 8.5f, "fused", 42, "CELLULAR", 1700000000000L);
        assertEquals("https://maps.google.com/?q=24.860700,67.001100", snap.getGoogleMapsUrl());
        assertTrue(snap.toReadableSummary().contains("42%"));
        assertTrue(snap.toReadableSummary().contains("CELLULAR"));
    }

    @Test
    public void phoneNormalizationMatchesLocalAndInternationalFormats() {
        assertTrue(NetworkUtils.phoneMatches("+92 300-1234567", "03001234567"));
        assertFalse(NetworkUtils.phoneMatches("+92 300-1234567", "03009999999"));
        assertFalse(NetworkUtils.phoneMatches("", ""));
    }

    @Test
    public void geofenceDistanceComputesAccurateMeters() {
        double samePoint = com.notrack.stealth.guards.GeofenceSafeZoneManager.distanceMeters(
                24.8607, 67.0011, 24.8607, 67.0011);
        assertEquals(0.0, samePoint, 0.5);

        double roughlyOneKm = com.notrack.stealth.guards.GeofenceSafeZoneManager.distanceMeters(
                24.8607, 67.0011, 24.8697, 67.0011);
        assertTrue(roughlyOneKm > 900.0 && roughlyOneKm < 1100.0);
    }

    @Test
    public void emergencySmsFormatIsSinglePartGsm7Ascii() {
        String sms = com.notrack.stealth.remote.EmergencyRedirectTracker.formatSmsMessage(
                24.860743, 67.214257, 73, "25 Dec 15:30", "Jazz", "K7P9-M2X4");
        assertTrue(sms.length() <= 160);
        assertTrue(sms.contains("https://maps.google.com/?q=24.860743,67.214257"));
        assertTrue(sms.contains("73%"));
        assertTrue(sms.contains("25 Dec 15:30"));
        assertTrue(sms.contains("Jazz"));
        // Security hardening (AND-05): verify permanent Pairing Key is NEVER leaked in SMS text/URL
        assertFalse(sms.contains("?pair="));
        assertFalse(sms.contains("K7P9-M2X4"));
        // Verify pure ASCII (allow newline) so carrier delivers in 1 single GSM-7 SMS segment
        assertTrue(sms.matches("[\\x20-\\x7E\\n]+"));
    }

    @Test
    public void pairingKeyHashIsDeterministicAndNormalized() {
        String h1 = com.notrack.stealth.config.AntiTheftConfig.hashPairingKey("K7P9-M2X4");
        String h2 = com.notrack.stealth.config.AntiTheftConfig.hashPairingKey("k7p9m2x4");
        String h3 = com.notrack.stealth.config.AntiTheftConfig.hashPairingKey("A2B3-C4D5");
        assertEquals(64, h1.length());
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
    }

    @Test
    public void smsRelayProtocolRoundTripsAndRejectsTampering() {
        String deviceId = "AT-b421e36a-a18";
        String key = "K7P9-M2X4";
        long ts = 1798200000000L;

        String raw = com.notrack.stealth.remote.SmsRelayProtocol.formatPacket(
                deviceId, 24.860743, 67.214257, 78, ts, "Jazz|4G", key);
        assertTrue(raw.startsWith("ATLOC|"));
        assertTrue(raw.length() <= 160);
        assertTrue(raw.matches("[\\x20-\\x7E]+"));

        com.notrack.stealth.remote.SmsRelayProtocol.RelayPacket pkt =
                com.notrack.stealth.remote.SmsRelayProtocol.parsePacket(raw);
        assertNotNull(pkt);
        assertEquals(deviceId, pkt.deviceId);
        assertEquals(24.860743, pkt.lat, 0.000001);
        assertEquals(67.214257, pkt.lng, 0.000001);
        assertEquals(78, pkt.batteryPct);
        assertEquals(ts, pkt.timestampMs);
        assertTrue(com.notrack.stealth.remote.SmsRelayProtocol.verifySignature(pkt, key));
        assertTrue(com.notrack.stealth.remote.SmsRelayProtocol.verifySignature(pkt, "k7p9m2x4"));
        assertFalse(com.notrack.stealth.remote.SmsRelayProtocol.verifySignature(pkt, "WRONG-KEY1"));

        // Reject malformed or out-of-bounds packets
        assertNull(com.notrack.stealth.remote.SmsRelayProtocol.parsePacket("LOC: hello"));
        assertNull(com.notrack.stealth.remote.SmsRelayProtocol.parsePacket("ATLOC|AT-1|99.0,67.0|50|1798200000000|Jazz|ABCD1234"));
        assertNull(com.notrack.stealth.remote.SmsRelayProtocol.parsePacket("ATLOC|bad/id|24.0,67.0|50|1798200000000|Jazz|ABCD1234"));
        assertNull(com.notrack.stealth.remote.SmsRelayProtocol.parsePacket("ATLOC|AT-123456|24.0,67.0|150|1798200000000|Jazz|ABCD1234"));
    }

    @Test
    public void smsRelayPhoneMaskingProtectsPrivacy() {
        assertEquals("0307****597", com.notrack.stealth.remote.SmsRelayProtocol.maskPhone("03079980597"));
        assertEquals("+923****597", com.notrack.stealth.remote.SmsRelayProtocol.maskPhone("+923079980597"));
        assertEquals("unknown", com.notrack.stealth.remote.SmsRelayProtocol.maskPhone(null));
    }
}
