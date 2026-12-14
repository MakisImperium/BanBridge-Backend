package org.helmvard.repo;

import tools.jackson.databind.JsonNode;
import org.helmvard.Db;
import org.helmvard.Json;
import org.helmvard.LiveBus;

import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ban persistence and server-to-backend ban reporting.
 *
 * <p>Features:</p>
 * <ul>
 *   <li>fetchBanChangesJson(sinceIso): for game server sync</li>
 *   <li>reportServerBan(serverKey, banNode): store + audit + targets</li>
 * </ul>
 */
public final class BansRepository {

    private final Db db;
    private final int maxRows;

    public BansRepository(Db db, int maxRows) {
        this.db = db;
        this.maxRows = Math.max(1, maxRows);
    }

    public String fetchBanChangesJson(String sinceIso) throws Exception {
        Instant since;
        try {
            since = Instant.parse(sinceIso);
        } catch (Exception e) {
            since = Instant.EPOCH;
        }

        List<Map<String, Object>> changes = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT ban_id, xuid, reason, created_at, expires_at, revoked_at, updated_at " +
                             "FROM bans " +
                             "WHERE updated_at > ? " +
                             "ORDER BY updated_at ASC " +
                             "LIMIT " + maxRows
             )) {
            ps.setTimestamp(1, Timestamp.from(since));

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> ch = new LinkedHashMap<>();
                    ch.put("type", "BAN_UPSERT");
                    ch.put("banId", rs.getLong("ban_id"));
                    ch.put("xuid", rs.getString("xuid"));
                    ch.put("reason", rs.getString("reason"));
                    ch.put("createdAt", iso(rs.getTimestamp("created_at")));
                    ch.put("expiresAt", iso(rs.getTimestamp("expires_at")));
                    ch.put("revokedAt", iso(rs.getTimestamp("revoked_at")));
                    ch.put("updatedAt", iso(rs.getTimestamp("updated_at")));
                    changes.add(ch);
                }
            }
        }

        attachTargets(changes);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverTime", Instant.now().toString());
        out.put("changes", changes);
        return Json.write(out);
    }

    /** Ergänzt je Bann seine IP- und Geräte-Ziele, damit der Spielserver auch Zweitaccounts abweisen kann. */
    private void attachTargets(List<Map<String, Object>> changes) throws Exception {
        if (changes.isEmpty()) return;
        Map<Long, List<Map<String, String>>> byBan = new LinkedHashMap<>();
        for (Map<String, Object> ch : changes) byBan.put((Long) ch.get("banId"), new ArrayList<>());
        String in = String.join(",", java.util.Collections.nCopies(byBan.size(), "?"));
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT ban_id, target_type, target_value FROM ban_targets WHERE target_type IN ('IP','HWID') AND ban_id IN (" + in + ")")) {
            int i = 1;
            for (Long id : byBan.keySet()) ps.setLong(i++, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) byBan.get(rs.getLong(1)).add(Map.of("type", rs.getString(2), "value", rs.getString(3)));
            }
        }
        for (Map<String, Object> ch : changes) ch.put("targets", byBan.get((Long) ch.get("banId")));
    }

    private static String iso(Timestamp ts) {
        return ts == null ? null : ts.toInstant().toString();
    }

    /**
     * Server reports a ban that was already enforced on the game server.
     * Writes:
     * - players stub (if missing)
     * - bans row
     * - ban_targets rows (xuid + optional ip/hwid)
     * - ban_events audit trail
     *
     * Publishes LiveBus invalidate("bans","players").
     */
    public void reportServerBan(String serverKey, JsonNode banNode) throws Exception {
        if (serverKey == null || serverKey.isBlank()) throw new IllegalArgumentException("serverKey missing");

        String xuid = org.helmvard.PlayerIds.normalize(text(banNode, "xuid"));
        if (xuid == null || xuid.isBlank()) throw new IllegalArgumentException("xuid missing");

        String reason = text(banNode, "reason");
        if (reason == null || reason.isBlank()) reason = "No reason";

        String ip = text(banNode, "ip");
        String hwid = text(banNode, "hwid");

        Timestamp expiresAt = null;
        Long durationSeconds = longOrNull(banNode, "durationSeconds");
        if (durationSeconds != null && durationSeconds > 0) {
            expiresAt = Timestamp.from(Instant.now().plusSeconds(durationSeconds));
        }

        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                // ensure player exists
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO players(xuid, last_name, first_seen_at, last_seen_at) " +
                                "VALUES(?, 'Unknown', CURRENT_TIMESTAMP(3), CURRENT_TIMESTAMP(3)) " +
                                "ON DUPLICATE KEY UPDATE last_seen_at=CURRENT_TIMESTAMP(3)"
                )) {
                    ps.setString(1, xuid);
                    ps.executeUpdate();
                }

                long banId;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO bans(xuid, reason, created_at, expires_at, revoked_at, updated_at, actor_type, actor_username, actor_server_key) " +
                                "VALUES(?, ?, CURRENT_TIMESTAMP(3), ?, NULL, CURRENT_TIMESTAMP(3), 'SERVER', NULL, ?)",
                        Statement.RETURN_GENERATED_KEYS
                )) {
                    ps.setString(1, xuid);
                    ps.setString(2, reason);
                    ps.setTimestamp(3, expiresAt);
                    ps.setString(4, serverKey);
                    ps.executeUpdate();

                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) throw new SQLException("ban_id missing");
                        banId = keys.getLong(1);
                    }
                }

                insertTarget(c, banId, "XUID", xuid);
                if (ip != null && !ip.isBlank()) insertTarget(c, banId, "IP", ip);
                if (hwid != null && !hwid.isBlank()) insertTarget(c, banId, "HWID", hwid);

                insertEvent(c, banId, "CREATED", "SERVER", null, serverKey, null);
                insertEvent(c, banId, "ENFORCED", "SERVER", null, serverKey, "enforced by game server");

                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }

        LiveBus.publishInvalidate("bans", "players");
        LiveBus.publishToAllServers("bans");
        org.helmvard.Discord.send("Bann von " + serverKey, xuid + ": " + reason
                + (durationSeconds == null || durationSeconds <= 0 ? " (permanent)" : " (" + (durationSeconds / 3600) + " h)"), org.helmvard.Discord.RED);
    }

    static void insertTarget(Connection c, long banId, String type, String value) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT IGNORE INTO ban_targets(ban_id, target_type, target_value) VALUES(?,?,?)"
        )) {
            ps.setLong(1, banId);
            ps.setString(2, type);
            ps.setString(3, value);
            ps.executeUpdate();
        }
    }

    static void insertEvent(Connection c, long banId, String eventType, String actorType, String actorUsername, String actorServerKey, String details) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ban_events(ban_id, event_type, actor_type, actor_username, actor_server_key, details) VALUES(?,?,?,?,?,?)"
        )) {
            ps.setLong(1, banId);
            ps.setString(2, eventType);
            ps.setString(3, actorType);
            ps.setString(4, actorUsername);
            ps.setString(5, actorServerKey);
            ps.setString(6, details);
            ps.executeUpdate();
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        return (v == null || v.isNull()) ? null : v.asString(null);
    }

    private static Long longOrNull(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        if (v == null || v.isNull()) return null;
        return v.asLong();
    }
}