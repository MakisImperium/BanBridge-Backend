package org.backendbridge;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Verschlüsselt kleine Geheimnisse (z. B. TOTP) für die Datenbank mit AES-256-GCM.
 *
 * <p>Format: {@code gcm1$<base64url(iv || ciphertext+tag)>}. Der Kontext (z. B. der Benutzername) geht als
 * zusätzliche authentifizierte Daten ein, damit sich verschlüsselte Werte nicht zwischen Zeilen tauschen lassen.
 * Ohne Schlüssel bleiben Werte im Klartext; ältere Klartext-Werte werden beim Lesen weiter akzeptiert.</p>
 */
public final class SecretBox {

    public static final String PREFIX = "gcm1$";
    public static final SecretBox NONE = new SecretBox(null);

    private static final SecureRandom RNG = new SecureRandom();
    private static final int IV_BYTES = 12;

    private final SecretKeySpec key;

    private SecretBox(byte[] key) {
        this.key = key == null ? null : new SecretKeySpec(key, "AES");
    }

    /** @param base64Key 32 Byte als Base64 (Standard oder URL-Alphabet); leer = keine Verschlüsselung */
    public static SecretBox fromBase64(String base64Key) {
        if (base64Key == null || base64Key.isBlank()) return NONE;
        byte[] k;
        try {
            String s = base64Key.trim();
            k = (s.indexOf('-') >= 0 || s.indexOf('_') >= 0) ? Base64.getUrlDecoder().decode(s) : Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("dataKey is not valid Base64");
        }
        if (k.length != 32) throw new IllegalStateException("dataKey must be 32 bytes (Base64 of 32 random bytes)");
        return new SecretBox(k);
    }

    public boolean enabled() {
        return key != null;
    }

    public String seal(String plain, String context) {
        if (plain == null || key == null) return plain;
        try {
            byte[] iv = new byte[IV_BYTES];
            RNG.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            c.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("encryption failed", e);
        }
    }

    /** Entschlüsselt; Klartext-Altwerte kommen unverändert zurück. */
    public String open(String stored, String context) {
        if (stored == null || !stored.startsWith(PREFIX)) return stored;
        if (key == null) throw new IllegalStateException("encrypted value found but no dataKey configured");
        try {
            byte[] in = Base64.getUrlDecoder().decode(stored.substring(PREFIX.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, in, 0, IV_BYTES));
            c.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(in, IV_BYTES, in.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("decryption failed (wrong dataKey?)", e);
        }
    }
}
