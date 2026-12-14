package org.backendbridge.adminui;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.text.NumberFormat;
import java.util.Locale;

/**
 * Helfer für die Admin-Oberfläche: Escaping, Formatierung, Übersetzung.
 */
public final class AdminUiUtil {

    private AdminUiUtil() {}

    public static String toIso(Timestamp ts) {
        return ts == null ? "" : ts.toInstant().toString();
    }

    public static String toIsoNullable(Timestamp ts) {
        return ts == null ? null : ts.toInstant().toString();
    }

    public static String urlEncode(String s) {
        return s == null ? "" : URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Text je nach Sprache. */
    public static String t(Lang lang, String de, String en) {
        return lang == Lang.EN ? en : de;
    }

    public static String num(Lang lang, long n) {
        return NumberFormat.getIntegerInstance(lang == Lang.EN ? Locale.US : Locale.GERMANY).format(n);
    }

    public static String formatSeconds(long seconds) {
        if (seconds <= 0) return "0 m";
        long d = seconds / 86400;
        long h = (seconds % 86400) / 3600;
        long m = (seconds % 3600) / 60;
        if (d > 0) return d + " d " + h + " h";
        if (h > 0) return h + " h " + m + " m";
        return Math.max(m, 1) + " m";
    }

    public static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    /** Attribute werden genauso maskiert wie Text; eigener Name zur Lesbarkeit. */
    public static String escAttr(String s) {
        return esc(s);
    }

    /** Ein bis zwei Buchstaben für das Monogramm eines Namens. */
    public static String initials(String name) {
        if (name == null || name.isBlank()) return "?";
        String[] parts = name.trim().split("[\s._-]+");
        String a = parts[0].substring(0, 1);
        String b = parts.length > 1 && !parts[1].isEmpty() ? parts[1].substring(0, 1) : "";
        return (a + b).toUpperCase(Locale.ROOT);
    }
}
