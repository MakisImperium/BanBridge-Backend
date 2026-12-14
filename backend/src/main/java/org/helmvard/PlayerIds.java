package org.helmvard;

import java.util.regex.Pattern;

/**
 * Spieler-IDs: Bedrock-Spieler kommen mit ihrer XUID (positive 64-Bit-Zahl), Java-Spieler mit ihrer UUID
 * in der Form von {@code UUID.toString()}. Die Plugins senden nie etwas anderes.
 */
public final class PlayerIds {

    private static final Pattern JAVA_UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private PlayerIds() {}

    public static boolean isXuid(String id) {
        if (id == null || id.isEmpty() || id.length() > 19) return false;
        for (int i = 0; i < id.length(); i++) {
            if (id.charAt(i) < '0' || id.charAt(i) > '9') return false;
        }
        return true;
    }

    /** UUIDs in Großbuchstaben (z. B. von eigenen API-Aufrufen) auf die Schreibweise der Plugins bringen; sonst unverändert. */
    public static String normalize(String id) {
        if (id == null) return null;
        String lower = id.toLowerCase(java.util.Locale.ROOT);
        return isJava(lower) ? lower : id;
    }

    public static boolean isJava(String id) {
        return id != null && JAVA_UUID.matcher(id).matches();
    }
}
