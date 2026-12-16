package com.notrack.stealth;

import com.notrack.stealth.backup.MegaBackupEngine;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class MegaCryptoUnitTest {

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    @Test
    public void testMegaChunkMacMatchesMegaJsVectors() throws Exception {
        byte[] aesKey = new byte[16];
        byte[] nonce = new byte[8];
        Arrays.fill(aesKey, (byte) 1);
        Arrays.fill(nonce, (byte) 1);

        int[] sizes = new int[]{0, 15, 16, 131072, 131073};
        String[] expectedHex = new String[]{
                "d1f271ab4efd0f80",
                "e5c3acbb4baf415f",
                "b300706654ea712c",
                "597d8f922b8a65a0",
                "fba56b247284ce85"
        };

        for (int i = 0; i < sizes.length; i++) {
            byte[] input = new byte[sizes[i]];
            Arrays.fill(input, (byte) 7);

            MegaBackupEngine.MegaMacAccumulator acc = new MegaBackupEngine.MegaMacAccumulator(aesKey, nonce);
            if (input.length > 0) {
                acc.update(input, input.length);
            }
            byte[] mac = acc.condense();
            assertEquals("Mismatch for size " + sizes[i], expectedHex[i], toHex(mac));
        }
    }

    @Test
    public void testNullContextIsSafe() {
        assertFalse(MegaBackupEngine.isInternetConnected(null));
        assertFalse(MegaBackupEngine.hasImagePermission(null));
        assertFalse(MegaBackupEngine.hasVideoPermission(null));
        assertFalse(MegaBackupEngine.hasAudioPermission(null));
        assertEquals("", MegaBackupEngine.getLastStatus(null));
        assertEquals(0, MegaBackupEngine.runBatchSyncIfOnline(null));
    }
}
