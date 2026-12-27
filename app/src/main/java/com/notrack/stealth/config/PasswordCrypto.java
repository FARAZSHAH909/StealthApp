package com.notrack.stealth.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Cryptographic password hashing and constant-time verification utility.
 * New hashes use PBKDF2WithHmacSHA256 with a 16-byte CSPRNG salt and 210,000 iterations ("v2:210000:<hex>").
 * Legacy 60,000-iteration hashes remain verifiable for zero-breakage upgrades.
 */
public final class PasswordCrypto {

    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int SALT_BYTES = 16;
    private static final int HASH_BITS = 256;
    private static final int LEGACY_ITERATIONS = 60_000;
    private static final int ITERATIONS = 210_000;
    private static final String V2_PREFIX = "v2:" + ITERATIONS + ":";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private PasswordCrypto() {
    }

    /**
     * Generates a random 16-byte salt encoded as lowercase hex.
     */
    public static String generateSalt() {
        byte[] salt = new byte[SALT_BYTES];
        SECURE_RANDOM.nextBytes(salt);
        return toHex(salt);
    }

    /**
     * Computes a PBKDF2-HMAC-SHA256 digest (v2 / 210,000 iterations) for the given secret and hex salt.
     */
    public static String hashSecret(String secret, String hexSalt) {
        if (secret == null || hexSalt == null) {
            return "";
        }
        return V2_PREFIX + pbkdf2(secret, hexSalt, ITERATIONS);
    }

    /**
     * Verifies a candidate secret against a stored v2 or legacy hash using constant-time comparison.
     */
    public static boolean verifySecret(String candidate, String storedHash, String hexSalt) {
        if (candidate == null || storedHash == null || hexSalt == null
                || storedHash.isEmpty() || hexSalt.isEmpty()) {
            return false;
        }
        int iterations = LEGACY_ITERATIONS;
        String expectedHex = storedHash;
        if (storedHash.startsWith("v2:")) {
            String[] parts = storedHash.split(":", 3);
            if (parts.length != 3) return false;
            try {
                iterations = Integer.parseInt(parts[1]);
                if (iterations < 10_000 || iterations > 2_000_000) return false;
            } catch (NumberFormatException e) {
                return false;
            }
            expectedHex = parts[2];
        }
        String computedHex = pbkdf2(candidate, hexSalt, iterations);
        byte[] a = computedHex.getBytes(StandardCharsets.UTF_8);
        byte[] b = expectedHex.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    private static String pbkdf2(String secret, String hexSalt, int iterations) {
        try {
            byte[] salt = fromHex(hexSalt);
            PBEKeySpec spec = new PBEKeySpec(secret.toCharArray(), salt, iterations, HASH_BITS);
            SecretKeyFactory factory = SecretKeyFactory.getInstance(ALGORITHM);
            byte[] hash = factory.generateSecret(spec).getEncoded();
            spec.clearPassword();
            return toHex(hash);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            // Security hardening (AND-10): fail closed rather than downgrading to single-pass SHA-256
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] fromHex(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len - 1; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            out[i / 2] = (byte) ((Math.max(0, hi) << 4) | Math.max(0, lo));
        }
        return out;
    }
}
