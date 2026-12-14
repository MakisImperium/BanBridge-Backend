package org.helmvard.plugin.api;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * POST /api/server/stats/batch
 * Body: { "serverKey": "...", "players": [ ... ], "worlds": [ ... ], "commands": [ ... ] }
 *
 * worlds und commands sind Tagessummen ohne Spielerbezug; leere Listen werden weggelassen,
 * damit ältere Backends die Anfrage weiter annehmen.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record StatsBatchRequest(
        String serverKey,
        @JsonInclude(JsonInclude.Include.ALWAYS) List<PlayerDelta> players, // Backend verlangt das Feld, auch leer
        List<WorldTime> worlds,
        List<CommandUse> commands
) {
    public StatsBatchRequest(List<PlayerDelta> players) {
        this(null, players, List.of(), List.of());
    }

    public record PlayerDelta(
            String xuid,
            String name,
            long playtimeDeltaSeconds,
            long killsDelta,
            long deathsDelta
    ) {}

    public record WorldTime(String world, long seconds) {}

    public record CommandUse(String command, long count) {}
}
