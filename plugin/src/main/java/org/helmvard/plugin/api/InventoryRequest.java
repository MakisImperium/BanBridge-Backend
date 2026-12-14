package org.helmvard.plugin.api;

import java.util.List;

/**
 * POST /api/server/inventory: was auf diesem Server läuft. Antwort ist {@link ControlsResponse}.
 */
public record InventoryRequest(String serverKey, String software, String version, List<PluginEntry> plugins) {

    public record PluginEntry(String name, String version, String description, List<String> authors, String website,
                              boolean enabled, List<CommandEntry> commands) {}

    /**
     * @param overrides  Standardbefehle, die dieser Befehl ersetzt (z. B. "ban")
     * @param shadowedBy wer den Befehl stattdessen ausführt (anderes Plugin oder Nukkit), sonst null
     */
    public record CommandEntry(String name, String description, String usage, List<String> aliases,
                               List<String> overrides, String shadowedBy) {}
}
