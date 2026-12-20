package com.chat.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Versioned PBKDF2 from the JDK provider. Old SHA-256 records are read only for login migration. */
public final class PasswordUtil {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 600_000;
    private static final String PREFIX = "pbkdf2-sha256$";
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private PasswordUtil() {}

    public static String hash(String raw) {
        if (raw == null) throw new IllegalArgumentException("missing password");
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return PREFIX + ITERATIONS + "$" + ENCODE.encodeToString(salt) + "$"
                + ENCODE.encodeToString(derive(raw, salt, ITERATIONS));
    }

    private static byte[] derive(String raw, byte[] salt, int rounds) {
        char[] chars = raw.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, salt, rounds, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 provider unavailable", e);
        } finally {
            Arrays.fill(chars, '\0');
            spec.clearPassword();
        }
    }

    public static boolean legacy(String stored) {
        return stored != null && stored.matches("[0-9A-Fa-f]{64}");
    }

    public static boolean verify(String raw, String stored) {
        if (raw == null || stored == null) return false;
        if (legacy(stored)) {
            byte[] bytes = new byte[32];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) Integer.parseInt(stored.substring(i * 2, i * 2 + 2), 16);
            }
            return MessageDigest.isEqual(bytes, digest(raw));
        }
        if (!stored.startsWith(PREFIX)) return false;
        try {
            String[] fields = stored.split("\\$", -1);
            if (fields.length != 4) return false;
            int rounds = Integer.parseInt(fields[1]);
            if (rounds != ITERATIONS) return false;
            byte[] salt = Base64.getUrlDecoder().decode(fields[2]);
            byte[] reference = Base64.getUrlDecoder().decode(fields[3]);
            return salt.length == 16 && reference.length == 32
                    && MessageDigest.isEqual(reference, derive(raw, salt, rounds));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    public static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
