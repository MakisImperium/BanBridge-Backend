package org.helmvard.plugin.bukkit;

import java.util.UUID;
import java.util.function.Function;

/** Spieler-ID fürs Panel: Bedrock über Floodgate → XUID, sonst die Java-UUID. */
public final class PlayerIds {

    private PlayerIds() {}

    /** @param floodgateXuid XUID-Abfrage bei Floodgate oder null, wenn Floodgate fehlt */
    public static String id(UUID uuid, Function<UUID, String> floodgateXuid) {
        if (floodgateXuid != null) {
            String xuid = floodgateXuid.apply(uuid);
            if (xuid != null && !xuid.isBlank()) return xuid.trim();
        }
        // Floodgate-Spieler ohne verknüpften Java-Account haben die UUID new UUID(0, xuid); Java-UUIDs nie
        if (uuid.getMostSignificantBits() == 0 && uuid.getLeastSignificantBits() > 0) return Long.toString(uuid.getLeastSignificantBits());
        return uuid.toString();
    }
}
