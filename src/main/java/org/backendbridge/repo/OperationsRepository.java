package org.backendbridge.repo;

import org.backendbridge.Db;
import org.backendbridge.Discord;
import org.backendbridge.Json;
import org.backendbridge.LiveBus;
import org.backendbridge.adminui.AdminUiUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Betrieb: Server-Warnungen, geplante Ankündigungen, Löschfristen und die öffentliche API.
 */
public final class OperationsRepository {

    /** Unter diesem TPS-Schnitt der letzten drei Messwerte gilt ein Server als überlastet. */
    static final double LOW_TPS = 15.0;
    /** So lange darf ein Server schweigen, bevor er als nicht erreichbar gilt. */
    static final int OFFLINE_AFTER_SECONDS = 120;

    private final Db db;
    private final AdminRepository admin;
    private final AuditRepository audit;

    public OperationsRepository(Db db, AdminRepository admin, AuditRepository audit) {
        this.db = db;
        this.admin = admin;
        this.audit = audit;
    }

    // ---------------------------------------------------------------- Warnungen

    public record Alert(long id, String serverKey, String kind, String detail, String startedIso) {}

    public List<Alert> openAlerts() throws Exception {
        List<Alert> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, server_key, kind, detail, started_at FROM server_alerts WHERE resolved_at IS NULL ORDER BY started_at DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new Alert(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), AdminUiUtil.toIso(rs.getTimestamp(5))));
        }
        return out;
    }

    /** Öffnet und schließt Warnungen anhand der aktuellen Lage. Läuft alle 30 s im Hintergrund. */
    public void checkAlerts() throws Exception {
        boolean changed = false;
        try (Connection c = db.getConnection()) {
            // Nur Server, die in den letzten 24 h aktiv waren: ein abgeschalteter Testserver soll nicht dauerhaft warnen
            List<String[]> servers = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT server_key, last_seen_at < (CURRENT_TIMESTAMP(3) - INTERVAL " + OFFLINE_AFTER_SECONDS + " SECOND) " +
                            "FROM servers WHERE last_seen_at > (CURRENT_TIMESTAMP(3) - INTERVAL 1 DAY)");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) servers.add(new String[]{rs.getString(1), rs.getBoolean(2) ? "1" : "0"});
            }
            for (String[] s : servers) {
                String key = s[0];
                boolean offline = "1".equals(s[1]);
                changed |= setAlert(c, key, "OFFLINE", offline, "Keine Meldung seit über " + OFFLINE_AFTER_SECONDS + " s");

                Double avgTps = null;
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT AVG(tps), COUNT(tps) FROM (SELECT tps FROM server_metrics WHERE server_key=? " +
                                "AND created_at > (CURRENT_TIMESTAMP(3) - INTERVAL 5 MINUTE) ORDER BY created_at DESC LIMIT 3) t")) {
                    ps.setString(1, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getInt(2) >= 3) avgTps = rs.getDouble(1);
                    }
                }
                boolean lowTps = !offline && avgTps != null && avgTps < LOW_TPS;
                changed |= setAlert(c, key, "LOW_TPS", lowTps, avgTps == null ? null : String.format(java.util.Locale.ROOT, "TPS %.1f", avgTps));
            }
        }
        if (changed) LiveBus.publishInvalidate("alerts");
    }

    private boolean setAlert(Connection c, String serverKey, String kind, boolean active, String detail) throws Exception {
        boolean open;
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM server_alerts WHERE server_key=? AND kind=? AND resolved_at IS NULL")) {
            ps.setString(1, serverKey);
            ps.setString(2, kind);
            try (ResultSet rs = ps.executeQuery()) {
                open = rs.next();
            }
        }
        String label = "OFFLINE".equals(kind) ? "nicht erreichbar" : "TPS zu niedrig";
        if (active && !open) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO server_alerts(server_key, kind, detail) VALUES(?,?,?)")) {
                ps.setString(1, serverKey);
                ps.setString(2, kind);
                ps.setString(3, detail);
                ps.executeUpdate();
            }
            Discord.send(serverKey + ": " + label, detail == null ? "" : detail, Discord.RED);
            return true;
        }
        if (!active && open) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE server_alerts SET resolved_at=CURRENT_TIMESTAMP(3) WHERE server_key=? AND kind=? AND resolved_at IS NULL")) {
                ps.setString(1, serverKey);
                ps.setString(2, kind);
                ps.executeUpdate();
            }
            Discord.send(serverKey + ": wieder normal", label + " ist behoben", Discord.GREEN);
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- Ankündigungen

    public record Scheduled(long id, String target, String message, String nextRunIso, Integer intervalMinutes, String createdBy) {}

    public List<Scheduled> scheduled() throws Exception {
        List<Scheduled> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, target, message, next_run_at, interval_minutes, created_by FROM scheduled_broadcasts ORDER BY next_run_at");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Scheduled(rs.getLong(1), rs.getString(2), rs.getString(3), AdminUiUtil.toIso(rs.getTimestamp(4)),
                        (Integer) rs.getObject(5), rs.getString(6)));
            }
        }
        return out;
    }

    /** {@code intervalMinutes} null = einmalig; sonst mindestens 5 Minuten. */
    public void schedule(String actor, String target, String message, Instant firstRun, Integer intervalMinutes) throws Exception {
        if (message == null || message.isBlank()) throw new IllegalArgumentException("message missing");
        if (message.trim().length() > 256) throw new IllegalArgumentException("message too long (max 256)");
        if (firstRun == null) throw new IllegalArgumentException("start time missing");
        if (intervalMinutes != null && intervalMinutes < 5) throw new IllegalArgumentException("interval: at least 5 minutes");
        String t = target == null || target.isBlank() ? "__all__" : target.trim();
        if (!"__all__".equals(t) && !admin.loadServerKeys().contains(t)) throw new IllegalArgumentException("server not found");
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO scheduled_broadcasts(target, message, next_run_at, interval_minutes, created_by) VALUES(?,?,?,?,?)")) {
            ps.setString(1, t);
            ps.setString(2, message.trim());
            ps.setTimestamp(3, Timestamp.from(firstRun));
            ps.setObject(4, intervalMinutes);
            ps.setString(5, actor);
            ps.executeUpdate();
        }
        audit.log(actor, "broadcasts.schedule", "target=" + t + ", interval=" + intervalMinutes);
    }

    public void unschedule(String actor, long id) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM scheduled_broadcasts WHERE id=?")) {
            ps.setLong(1, id);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("broadcast not found");
        }
        audit.log(actor, "broadcasts.delete", "id=" + id);
    }

    /** Verschickt fällige Ankündigungen. Wiederkehrende springen zum nächsten Termin in der Zukunft. */
    public int runDue() throws Exception {
        List<Scheduled> due = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, target, message, next_run_at, interval_minutes, created_by FROM scheduled_broadcasts WHERE next_run_at <= CURRENT_TIMESTAMP(3)");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                due.add(new Scheduled(rs.getLong(1), rs.getString(2), rs.getString(3), AdminUiUtil.toIso(rs.getTimestamp(4)),
                        (Integer) rs.getObject(5), rs.getString(6)));
            }
        }
        for (Scheduled s : due) {
            try {
                admin.broadcastMessage("scheduler (" + s.createdBy() + ")", s.target(), s.message());
            } catch (Exception e) {
                System.err.println("[BackendBridgeService] Scheduled broadcast " + s.id() + " failed: " + e.getMessage());
            }
            try (Connection c = db.getConnection()) {
                if (s.intervalMinutes() == null) {
                    try (PreparedStatement ps = c.prepareStatement("DELETE FROM scheduled_broadcasts WHERE id=?")) {
                        ps.setLong(1, s.id());
                        ps.executeUpdate();
                    }
                } else {
                    // Nach einer Ausfallzeit nicht alle verpassten Termine nachholen
                    long step = s.intervalMinutes() * 60L;
                    long next = Instant.parse(s.nextRunIso()).getEpochSecond();
                    long now = Instant.now().getEpochSecond();
                    next += ((now - next) / step + 1) * step;
                    try (PreparedStatement ps = c.prepareStatement("UPDATE scheduled_broadcasts SET next_run_at=? WHERE id=?")) {
                        ps.setTimestamp(1, Timestamp.from(Instant.ofEpochSecond(next)));
                        ps.setLong(2, s.id());
                        ps.executeUpdate();
                    }
                }
            }
        }
        return due.size();
    }

    // ---------------------------------------------------------------- Datenschutz

    /** Löscht IP und Geräte-ID von Spielern, die länger als {@code days} Tage nicht da waren, samt Zielen alter Bans. */
    public void purgeIdentifiers(int days) throws Exception {
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE players SET last_ip=NULL, last_hwid=NULL WHERE (last_ip IS NOT NULL OR last_hwid IS NOT NULL) " +
                            "AND last_seen_at < (CURRENT_TIMESTAMP(3) - INTERVAL ? DAY)")) {
                ps.setInt(1, days);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE t FROM ban_targets t JOIN bans b ON b.ban_id=t.ban_id WHERE t.target_type IN ('IP','HWID') " +
                            "AND (b.revoked_at < (CURRENT_TIMESTAMP(3) - INTERVAL ? DAY) OR b.expires_at < (CURRENT_TIMESTAMP(3) - INTERVAL ? DAY))")) {
                ps.setInt(1, days);
                ps.setInt(2, days);
                ps.executeUpdate();
            }
        }
    }

    // ---------------------------------------------------------------- Öffentliche API

    /** Aktive Bans ohne XUID, IP oder Gerät: nur was auf einer Webseite stehen darf. */
    public String publicBansJson() throws Exception {
        List<Map<String, Object>> bans = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT p.last_name, b.reason, b.created_at, b.expires_at FROM bans b JOIN players p ON p.xuid=b.xuid " +
                             "WHERE b.revoked_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > CURRENT_TIMESTAMP(3)) " +
                             "ORDER BY b.created_at DESC LIMIT 200");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("player", rs.getString(1));
                m.put("reason", rs.getString(2));
                m.put("since", AdminUiUtil.toIso(rs.getTimestamp(3)));
                m.put("until", AdminUiUtil.toIsoNullable(rs.getTimestamp(4)));
                bans.add(m);
            }
        }
        return Json.write(Map.of("bans", bans));
    }

    /** {@code by}: playtime, kills oder deaths. */
    public String leaderboardJson(String by, int limit) throws Exception {
        String col = switch (by == null ? "" : by) {
            case "kills" -> "kills";
            case "deaths" -> "deaths";
            default -> "playtime_seconds";
        };
        int lim = Math.max(1, Math.min(limit, 100));
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT p.last_name, s." + col + " FROM player_stats s JOIN players p ON p.xuid=s.xuid " +
                             "WHERE p.last_name IS NOT NULL AND p.last_name <> 'Unknown' ORDER BY s." + col + " DESC LIMIT " + lim);
             ResultSet rs = ps.executeQuery()) {
            int rank = 1;
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("rank", rank++);
                m.put("player", rs.getString(1));
                m.put("value", rs.getLong(2));
                rows.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("by", "playtime_seconds".equals(col) ? "playtime" : col);
        out.put("entries", rows);
        return Json.write(out);
    }
}
