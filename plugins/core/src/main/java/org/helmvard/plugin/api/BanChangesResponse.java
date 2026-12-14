package org.helmvard.plugin.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record BanChangesResponse(
        String serverTime,
        List<BanChange> changes
) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BanChange(
            String type,      // BAN_UPSERT
            long banId,
            String xuid,
            String reason,
            String createdAt,
            String expiresAt,
            String revokedAt,
            String updatedAt,
            List<Target> targets
    ) {}

    /** Zusätzliches Bann-Ziel: type = IP oder HWID (Zweitaccounts). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Target(String type, String value) {}
}
