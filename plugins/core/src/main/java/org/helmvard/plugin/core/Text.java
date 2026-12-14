package org.helmvard.plugin.core;

import java.util.regex.Pattern;

/** Farbcodes im Stil von Nukkit/Bukkit ({@code §x}); Bedrock und Bukkit verstehen sie beide. */
public final class Text {

    public static final String PREFIX = "§8[§bHelmvard§8]§r ";
    public static final String INFO = "§7";
    public static final String OK = "§a";
    public static final String WARN = "§e";
    public static final String ERR = "§c";
    public static final String ACCENT = "§b";
    public static final String DIM = "§8";

    private static final Pattern CODE = Pattern.compile("§[0-9a-fk-orA-FK-OR]");

    private Text() {}

    /** Ohne Farbcodes, für Konsolen, die sie nicht darstellen. */
    public static String plain(String s) {
        return s == null ? null : CODE.matcher(s).replaceAll("");
    }

    /** Einzeilig und nie leer, für Logs. */
    public static String inline(String s) {
        if (s == null) return "n/a";
        String t = s.replace("\n", " ").replace("\r", " ").trim();
        return t.isEmpty() ? "n/a" : t;
    }
}
