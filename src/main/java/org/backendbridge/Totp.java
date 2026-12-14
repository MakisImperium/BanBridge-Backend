package org.backendbridge;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Zeitbasierte Einmalcodes nach RFC 6238 (SHA-1, 6 Stellen, 30 s), wie sie Google Authenticator,
 * Microsoft Authenticator, 1Password usw. erzeugen.
 */
public final class Totp {

    private Totp() {}

    private static final SecureRandom RNG = new SecureRandom();
    private static final String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    /** Neues Geheimnis (160 Bit) als Base32-Text. */
    public static String newSecret() {
        byte[] b = new byte[20];
        RNG.nextBytes(b);
        return base32(b);
    }

    /** Prüft einen Code; erlaubt eine Abweichung von ±30 s für ungenaue Uhren. */
    public static boolean verify(String secretBase32, String code, long epochSeconds) {
        if (secretBase32 == null || code == null) return false;
        String c = code.replace(" ", "").trim();
        if (!c.matches("\\d{6}")) return false;
        byte[] key = unbase32(secretBase32);
        long step = epochSeconds / 30;
        boolean ok = false;
        for (long s = step - 1; s <= step + 1; s++) {
            // alle drei Fenster prüfen, damit die Laufzeit nicht verrät, welches passte
            ok |= MessageDigest.isEqual(code(key, s).getBytes(StandardCharsets.US_ASCII), c.getBytes(StandardCharsets.US_ASCII));
        }
        return ok;
    }

    /** Code für einen Zeitschritt (öffentlich für Tests mit RFC-Prüfwerten). */
    static String code(byte[] key, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
            int o = h[h.length - 1] & 0x0f;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
            return String.format("%06d", bin % 1_000_000);
        } catch (Exception e) {
            throw new IllegalStateException("TOTP failed", e);
        }
    }

    /** otpauth-URI für QR-Codes in Authenticator-Apps. */
    public static String uri(String issuer, String account, String secretBase32) {
        String i = URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20");
        String a = URLEncoder.encode(account, StandardCharsets.UTF_8).replace("+", "%20");
        return "otpauth://totp/" + i + ":" + a + "?secret=" + secretBase32 + "&issuer=" + i + "&algorithm=SHA1&digits=6&period=30";
    }

    static String base32(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int buffer = 0, bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                sb.append(B32.charAt((buffer >> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) sb.append(B32.charAt((buffer << (5 - bits)) & 31));
        return sb.toString();
    }

    static byte[] unbase32(String s) {
        String in = s.replace("=", "").replace(" ", "").toUpperCase();
        ByteBuffer out = ByteBuffer.allocate(in.length() * 5 / 8);
        int buffer = 0, bits = 0;
        for (char ch : in.toCharArray()) {
            int v = B32.indexOf(ch);
            if (v < 0) throw new IllegalArgumentException("invalid base32");
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.put((byte) (buffer >> (bits - 8)));
                bits -= 8;
            }
        }
        return java.util.Arrays.copyOf(out.array(), out.position());
    }
}
