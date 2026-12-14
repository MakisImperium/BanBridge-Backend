package org.helmvard.plugin.bukkit;

import org.geysermc.floodgate.api.FloodgateApi;

import java.util.UUID;

/** Wird nur geladen, wenn Floodgate installiert ist; sonst fehlen dessen Klassen. */
final class FloodgateIds {

    private FloodgateIds() {}

    static String xuid(UUID uuid) {
        var player = FloodgateApi.getInstance().getPlayer(uuid);
        return player == null ? null : player.getXuid();
    }
}
