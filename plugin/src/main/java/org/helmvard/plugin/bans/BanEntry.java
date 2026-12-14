package org.helmvard.plugin.bans;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.helmvard.plugin.api.BanChangesResponse;

import java.time.Instant;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record BanEntry(
        long banId,
        String xuid,
        String reason,
        Instant createdAt,
        Instant expiresAt,
        Instant revokedAt,
        Instant updatedAt,
        List<BanChangesResponse.Target> targets
) {
    public boolean isActiveAt(Instant now) {
        if (revokedAt != null) return false;
        if (expiresAt == null) return true;
        return expiresAt.isAfter(now);
    }

    /** Trifft der Bann über IP oder Gerät (HWID) zu? */
    public boolean matchesTarget(String ip, String hwid) {
        if (targets == null) return false;
        for (BanChangesResponse.Target t : targets) {
            if (t == null || t.value() == null) continue;
            if ("IP".equalsIgnoreCase(t.type()) && t.value().equals(ip)) return true;
            if ("HWID".equalsIgnoreCase(t.type()) && t.value().equals(hwid)) return true;
        }
        return false;
    }
}
