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

    @Test
    public void testMegaAttributeAndMasterKeyRoundtrip() throws Exception {
        byte[] fileAesKey16 = new byte[16];
        Arrays.fill(fileAesKey16, (byte) 0x2A);
        byte[] encAttr = MegaBackupEngine.packEncryptedMegaAttributes("document_test.pdf", fileAesKey16);
        assertEquals(0, encAttr.length % 16);

        javax.crypto.Cipher decCbc = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding");
        decCbc.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(fileAesKey16, "AES"),
                new javax.crypto.spec.IvParameterSpec(new byte[16])
        );
        String unpacked = new String(decCbc.doFinal(encAttr), java.nio.charset.StandardCharsets.UTF_8)
                .replace("\u0000", "");
        assertTrue(unpacked.startsWith("MEGA"));
        assertTrue(unpacked.contains("document_test.pdf"));

        byte[] finalKey32 = new byte[32];
        Arrays.fill(finalKey32, (byte) 0x5B);
        byte[] masterKey16 = new byte[16];
        Arrays.fill(masterKey16, (byte) 0x1F);

        byte[] encKey = MegaBackupEngine.encryptMegaFileKeyWithMasterKey(finalKey32, masterKey16);
        assertEquals(32, encKey.length);

        javax.crypto.Cipher decEcb = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
        decEcb.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(masterKey16, "AES")
        );
        assertArrayEquals(finalKey32, decEcb.doFinal(encKey));
    }

    @Test
    public void testStorageExplorerCategoryClassification() {
        assertEquals("audios", MegaBackupEngine.classifyStorageExplorerCategory("PTT-20261216-WA0001.opus"));
        assertEquals("photos", MegaBackupEngine.classifyStorageExplorerCategory("IMG-20261216-WA0002.jpg"));
        assertEquals("videos", MegaBackupEngine.classifyStorageExplorerCategory("VID-20261216-WA0003.mp4"));
        assertEquals("documents", MegaBackupEngine.classifyStorageExplorerCategory("Statement_2026.pdf"));
        assertNull(MegaBackupEngine.classifyStorageExplorerCategory(".nomedia"));
    }
}
