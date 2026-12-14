package org.backendbridge;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Password hashing utility (PBKDF2).
 *
 * <p>Format:</p>
 * pbkdf2$<iterations>$<saltB64>$<hashB64>
 *
 * <p>This makes hashes self-describing and easy to rotate later.</p>
 */
public final class PasswordUtil {

    private PasswordUtil() {}

    private static final SecureRandom RNG = new SecureRandom();

    /** OWASP-Empfehlung für PBKDF2-HMAC-SHA256. Ältere Hashes werden beim nächsten Login umgestellt. */
    private static final int DEFAULT_ITERATIONS = 600_000;
    public static final int MIN_LENGTH = 12;
    private static final int MAX_LENGTH = 256;
    private static final java.util.Set<String> COMMON = loadCommon();
    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;

    public static String hashPbkdf2(String rawPassword) {
        if (rawPassword == null) rawPassword = "";
        byte[] salt = new byte[SALT_BYTES];
        RNG.nextBytes(salt);

        byte[] hash = pbkdf2(rawPassword.toCharArray(), salt, DEFAULT_ITERATIONS, HASH_BYTES);
        return "pbkdf2$" + DEFAULT_ITERATIONS + "$" +
                Base64.getUrlEncoder().withoutPadding().encodeToString(salt) + "$" +
                Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }

    public static boolean verifyPbkdf2(String rawPassword, String stored) {
        if (stored == null || stored.isBlank()) return false;
        if (rawPassword == null) rawPassword = "";

        try {
            String[] parts = stored.split("\\$");
            if (parts.length != 4) return false;
            if (!"pbkdf2".equals(parts[0])) return false;

            int it = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getUrlDecoder().decode(parts[2]);
            byte[] expected = Base64.getUrlDecoder().decode(parts[3]);

            byte[] actual = pbkdf2(rawPassword.toCharArray(), salt, it, expected.length);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    /** true, wenn der Hash mit weniger Runden als heute üblich erzeugt wurde. */
    public static boolean needsRehash(String stored) {
        if (stored == null) return false;
        String[] parts = stored.split("\\$");
        try {
            return parts.length == 4 && Integer.parseInt(parts[1]) < DEFAULT_ITERATIONS;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Regeln für neue Passwörter: mindestens 12 Zeichen, nicht der Benutzername, nicht in der Liste häufiger Passwörter.
     *
     * @throws IllegalArgumentException mit einer Meldung für das Panel
     */
    public static void checkNewPassword(String username, String raw) {
        String p = raw == null ? "" : raw.trim();
        if (p.length() < MIN_LENGTH) throw new IllegalArgumentException("password too short (min " + MIN_LENGTH + ")");
        if (p.length() > MAX_LENGTH) throw new IllegalArgumentException("password too long (max " + MAX_LENGTH + ")");
        String lower = p.toLowerCase(java.util.Locale.ROOT);
        if (username != null && !username.isBlank() && lower.contains(username.trim().toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException("password must not contain the username");
        }
        if (COMMON.contains(lower) || p.chars().distinct().count() < 4) {
            throw new IllegalArgumentException("password is too common, choose another one");
        }
    }

    private static java.util.Set<String> loadCommon() {
        try (var in = PasswordUtil.class.getResourceAsStream("/security/common-passwords.txt")) {
            if (in == null) return java.util.Set.of();
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
                    .filter(l -> !l.isBlank() && !l.startsWith("#"))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("common password list unreadable", e);
        }
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations, int outBytes) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, outBytes * 8);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 failed", e);
        }
    }
}