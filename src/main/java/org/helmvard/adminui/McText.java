package org.helmvard.adminui;

import static org.helmvard.adminui.AdminUiUtil.esc;

/**
 * Zeigt Minecraft-Text mit Farbcodes (§0–§f, §l §o §n §m, §r) als HTML, z. B. für die Präfix-Vorschau.
 * Farben und Stile sind Klassen (mc-a, mc-l …), weil die CSP Inline-Styles verbietet.
 */
public final class McText {

    private McText() {}

    public static String toHtml(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder("<span class=\"mc\">");
        String color = "f";
        StringBuilder styles = new StringBuilder();
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch == '§' || ch == '&') && i + 1 < text.length()) {
                char code = Character.toLowerCase(text.charAt(i + 1));
                if ("0123456789abcdefklmnor".indexOf(code) >= 0) {
                    flush(out, run, color, styles);
                    if ("0123456789abcdef".indexOf(code) >= 0) {
                        color = String.valueOf(code);
                        styles.setLength(0); // Farbe setzt Stile zurück, wie im Spiel
                    } else if (code == 'r') {
                        color = "f";
                        styles.setLength(0);
                    } else if (code != 'k' && styles.indexOf(String.valueOf(code)) < 0) {
                        styles.append(code);
                    }
                    i++;
                    continue;
                }
            }
            run.append(ch);
        }
        flush(out, run, color, styles);
        return out.append("</span>").toString();
    }

    private static void flush(StringBuilder out, StringBuilder run, String color, StringBuilder styles) {
        if (run.isEmpty()) return;
        out.append("<span class=\"mc-").append(color);
        for (char s : styles.toString().toCharArray()) out.append(" mc-").append(s);
        out.append("\">").append(esc(run.toString())).append("</span>");
        run.setLength(0);
    }
}
