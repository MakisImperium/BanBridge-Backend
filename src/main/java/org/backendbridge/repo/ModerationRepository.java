package org.backendbridge.repo;

import org.backendbridge.Db;
import org.backendbridge.Json;
import org.backendbridge.LiveBus;
import org.backendbridge.adminui.AdminUiUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Moderation unterhalb des Banns: Verwarnungen, Mutes, Notizen, dazu Namensverlauf, Zweitaccounts,
 * Zeitleiste und Bann-Vorlagen.
 */
public final class ModerationRepository {

    private static final int ONLINE_STALE_SECONDS = 90;

    private final Db db;
    private final CommandsRepository commands;
    private final AuditRepository audit;

    public ModerationRepository(Db db, CommandsRepository commands, AuditRepository audit) {
        this.db = db;
        this.commands = commands;
        this.audit = audit;
    }

    // ---------------------------------------------------------------- Namensverlauf

    /** Merkt sich einen Namen; von Presence und Stats aufgerufen, sobald ein echter Name gemeldet wird. */
    public static void touchName(Connection c, String xuid, String name) throws Exception {
        if (name == null || name.isBlank() || "Unknown".equals(name)) return;
        String n = name.trim().length() > 32 ? name.trim().substring(0, 32) : name.trim();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO player_names(xuid, name) VALUES(?, ?) ON DUPLICATE KEY UPDATE last_seen_at=CURRENT_TIMESTAMP(3)")) {
            ps.setString(1, xuid);
            ps.setString(2, n);
            ps.executeUpdate();
        }
    }

    public record NameEntry(String name, String firstSeenIso, String lastSeenIso) {}

    public List<NameEntry> names(String xuid) throws Exception {
        List<NameEntry> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT name, first_seen_at, last_seen_at FROM player_names WHERE xuid=? ORDER BY last_seen_at DESC LIMIT 50")) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new NameEntry(rs.getString(1), AdminUiUtil.toIso(rs.getTimestamp(2)), AdminUiUtil.toIso(rs.getTimestamp(3))));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- Zweitaccounts

    public record Alt(String xuid, String name, boolean sameIp, boolean sameDevice, String lastSeenIso, boolean banned) {}

    /** Andere Accounts mit derselben letzten IP oder demselben Gerät. */
    public List<Alt> alts(String xuid) throws Exception {
        String sql =
                "SELECT o.xuid, o.last_name, o.last_seen_at, " +
                        "(o.last_ip IS NOT NULL AND o.last_ip = p.last_ip) AS same_ip, " +
                        "(o.last_hwid IS NOT NULL AND o.last_hwid = p.last_hwid) AS same_dev, " +
                        "EXISTS(SELECT 1 FROM bans b WHERE b.xuid=o.xuid AND b.revoked_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > CURRENT_TIMESTAMP(3))) AS banned " +
                        "FROM players p JOIN players o ON o.xuid <> p.xuid " +
                        "AND ((p.last_ip IS NOT NULL AND o.last_ip = p.last_ip) OR (p.last_hwid IS NOT NULL AND o.last_hwid = p.last_hwid)) " +
                        "WHERE p.xuid=? ORDER BY o.last_seen_at DESC LIMIT 50";
        List<Alt> out = new ArrayList<>();
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Alt(rs.getString(1), rs.getString(2), rs.getBoolean(4), rs.getBoolean(5),
                            AdminUiUtil.toIso(rs.getTimestamp(3)), rs.getBoolean(6)));
                }
            }
        }
        return out;
    }

    public record Evasion(long banId, String bannedXuid, String bannedName, String via) {}

    /** Aktive Bans eines anderen Accounts, die auf IP oder Gerät dieses Spielers zielen (Bann-Umgehung). */
    public List<Evasion> evasion(String xuid) throws Exception {
        String sql =
                "SELECT DISTINCT b.ban_id, b.xuid, bp.last_name, t.target_type " +
                        "FROM players p " +
                        "JOIN ban_targets t ON (t.target_type='IP' AND t.target_value=p.last_ip) OR (t.target_type='HWID' AND t.target_value=p.last_hwid) " +
                        "JOIN bans b ON b.ban_id=t.ban_id AND b.xuid <> p.xuid " +
                        "LEFT JOIN players bp ON bp.xuid=b.xuid " +
                        "WHERE p.xuid=? AND b.revoked_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > CURRENT_TIMESTAMP(3))";
        List<Evasion> out = new ArrayList<>();
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Evasion(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- Aktionen

    static long insertAction(Connection c, String xuid, String type, String actor, String reason, Timestamp expiresAt) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO player_actions(xuid, action_type, actor_username, reason, expires_at) VALUES(?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, xuid);
            ps.setString(2, type);
            ps.setString(3, actor);
            ps.setString(4, reason == null ? null : (reason.length() > 512 ? reason.substring(0, 512) : reason));
            ps.setTimestamp(5, expiresAt);
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) {
                return k.next() ? k.getLong(1) : -1;
            }
        }
    }

    public void warn(String actor, String xuid, String reason) throws Exception {
        String r = required(reason, "reason missing");
        String server = requirePlayerAndOnlineServer(xuid);
        try (Connection c = db.getConnection()) {
            insertAction(c, xuid, "WARN", actor, r, null);
        }
        if (server != null) commands.enqueueCommand(server, "WARN", Json.write(Map.of("xuid", xuid, "reason", r)));
        audit.log(actor, "players.warn", "xuid=" + xuid + ", reason=" + oneLine(r));
        LiveBus.publishInvalidate("players", "audit");
    }

    /** {@code minutes} null oder 0 = bis auf Weiteres. */
    public void mute(String actor, String xuid, String reason, Integer minutes) throws Exception {
        String r = required(reason, "reason missing");
        String server = requirePlayerAndOnlineServer(xuid);
        if (activeMute(xuid) != null) throw new IllegalArgumentException("player is already muted");
        Timestamp until = (minutes == null || minutes <= 0) ? null : Timestamp.from(Instant.now().plusSeconds(minutes * 60L));
        try (Connection c = db.getConnection()) {
            insertAction(c, xuid, "MUTE", actor, r, until);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("xuid", xuid);
        payload.put("reason", r);
        payload.put("expiresAt", until == null ? null : until.toInstant().toString());
        if (server != null) commands.enqueueCommand(server, "MUTE", Json.write(payload));
        audit.log(actor, "players.mute", "xuid=" + xuid + ", minutes=" + minutes + ", reason=" + oneLine(r));
        LiveBus.publishToAllServers("mutes");
        LiveBus.publishInvalidate("players", "audit");
    }

    public void unmute(String actor, String xuid) throws Exception {
        int n;
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE player_actions SET revoked_at=CURRENT_TIMESTAMP(3) WHERE xuid=? AND action_type='MUTE' AND " + ACTIVE)) {
            ps.setString(1, xuid);
            n = ps.executeUpdate();
            if (n > 0) insertAction(c, xuid, "UNMUTE", actor, null, null);
        }
        if (n == 0) throw new IllegalArgumentException("no active mute");
        String server = onlineServer(xuid);
        if (server != null) commands.enqueueCommand(server, "UNMUTE", Json.write(Map.of("xuid", xuid)));
        audit.log(actor, "players.unmute", "xuid=" + xuid);
        LiveBus.publishToAllServers("mutes");
        LiveBus.publishInvalidate("players", "audit");
    }

    public void note(String actor, String xuid, String text) throws Exception {
        String t = required(text, "note missing");
        requirePlayerAndOnlineServer(xuid);
        try (Connection c = db.getConnection()) {
            insertAction(c, xuid, "NOTE", actor, t, null);
        }
        audit.log(actor, "players.note", "xuid=" + xuid);
    }

    private static final String ACTIVE = "revoked_at IS NULL AND (expires_at IS NULL OR expires_at > CURRENT_TIMESTAMP(3))";

    public record Mute(String reason, String actor, String createdIso, String expiresIso) {}

    public Mute activeMute(String xuid) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT reason, actor_username, created_at, expires_at FROM player_actions WHERE xuid=? AND action_type='MUTE' AND "
                             + ACTIVE + " ORDER BY created_at DESC LIMIT 1")) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Mute(rs.getString(1), rs.getString(2), AdminUiUtil.toIso(rs.getTimestamp(3)), AdminUiUtil.toIsoNullable(rs.getTimestamp(4)));
            }
        }
    }

    /** Für Spielserver: alle aktiven Mutes. */
    public String activeMutesJson() throws Exception {
        List<Map<String, Object>> mutes = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT xuid, reason, created_at, expires_at FROM player_actions WHERE action_type='MUTE' AND " + ACTIVE + " ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("xuid", rs.getString(1));
                m.put("reason", rs.getString(2));
                m.put("createdAt", AdminUiUtil.toIso(rs.getTimestamp(3)));
                m.put("expiresAt", AdminUiUtil.toIsoNullable(rs.getTimestamp(4)));
                mutes.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverTime", Instant.now().toString());
        out.put("mutes", mutes);
        return Json.write(out);
    }

    /** Server, auf dem der Spieler gerade online ist, sonst null. Wirft, wenn es den Spieler nicht gibt. */
    private String requirePlayerAndOnlineServer(String xuid) throws Exception {
        if (xuid == null || xuid.isBlank()) throw new IllegalArgumentException("xuid missing");
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1 FROM players WHERE xuid=?")) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("player not found");
            }
        }
        return onlineServer(xuid);
    }

    private String onlineServer(String xuid) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT online_server_key FROM players WHERE xuid=? AND online=1 AND online_updated_at >= (CURRENT_TIMESTAMP(3) - INTERVAL "
                             + ONLINE_STALE_SECONDS + " SECOND)")) {
            ps.setString(1, xuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // ---------------------------------------------------------------- Zeitleiste

    /** {@code kind}: BAN, UNBAN, ENFORCED, WARN, MUTE, UNMUTE, KICK, MESSAGE, NOTE, NAME */
    public record TimelineEntry(String atIso, String kind, String actor, String text, String extra) {}

    public List<TimelineEntry> timeline(String xuid) throws Exception {
        List<TimelineEntry> out = new ArrayList<>();
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT action_type, actor_username, reason, created_at, expires_at FROM player_actions WHERE xuid=? ORDER BY created_at DESC LIMIT 200")) {
                ps.setString(1, xuid);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new TimelineEntry(AdminUiUtil.toIso(rs.getTimestamp(4)), rs.getString(1), rs.getString(2),
                                rs.getString(3), AdminUiUtil.toIsoNullable(rs.getTimestamp(5))));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT e.event_type, COALESCE(e.actor_username, e.actor_server_key), b.reason, e.created_at, b.expires_at, b.ban_id " +
                            "FROM ban_events e JOIN bans b ON b.ban_id=e.ban_id WHERE b.xuid=? ORDER BY e.created_at DESC LIMIT 200")) {
                ps.setString(1, xuid);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String kind = switch (rs.getString(1)) {
                            case "CREATED" -> "BAN";
                            case "REVOKED" -> "UNBAN";
                            default -> "ENFORCED";
                        };
                        out.add(new TimelineEntry(AdminUiUtil.toIso(rs.getTimestamp(4)), kind, rs.getString(2),
                                "BAN".equals(kind) ? rs.getString(3) : "#" + rs.getLong(6),
                                "BAN".equals(kind) ? AdminUiUtil.toIsoNullable(rs.getTimestamp(5)) : null));
                    }
                }
            }
            List<NameEntry> names = names(xuid);
            // Der älteste Name ist kein Namenswechsel, sondern der erste Name
            for (int i = 0; i < names.size() - 1; i++) {
                out.add(new TimelineEntry(names.get(i).firstSeenIso(), "NAME", null, names.get(i).name(), null));
            }
        }
        out.sort(Comparator.comparing((TimelineEntry e) -> Instant.parse(e.atIso())).reversed());
        return out;
    }

    // ---------------------------------------------------------------- Bann-Vorlagen

    public record Template(long id, String name, String reason, String durationsHours) {}

    public List<Template> templates() throws Exception {
        List<Template> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id, name, reason, durations_hours FROM ban_templates ORDER BY name");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new Template(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
        }
        return out;
    }

    public void createTemplate(String actor, String name, String reason, String durations) throws Exception {
        String n = required(name, "name missing");
        String r = required(reason, "reason missing");
        String d = normalizeDurations(durations);
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("INSERT INTO ban_templates(name, reason, durations_hours) VALUES(?,?,?)")) {
            ps.setString(1, n);
            ps.setString(2, r);
            ps.setString(3, d);
            ps.executeUpdate();
        } catch (java.sql.SQLIntegrityConstraintViolationException e) {
            throw new IllegalArgumentException("template name already exists");
        }
        audit.log(actor, "bans.template.create", "name=" + oneLine(n) + ", durations=" + d);
    }

    public void deleteTemplate(String actor, long id) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM ban_templates WHERE id=?")) {
            ps.setLong(1, id);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("template not found");
        }
        audit.log(actor, "bans.template.delete", "id=" + id);
    }

    /** "24, 168 ,0" -> "24,168,0". 0 heißt permanent. */
    static String normalizeDurations(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("durations missing");
        List<String> parts = new ArrayList<>();
        for (String p : raw.split(",")) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            int h;
            try {
                h = Integer.parseInt(t);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("durations: whole hours separated by commas, 0 = permanent");
            }
            if (h < 0 || h > 87_600) throw new IllegalArgumentException("durations: 0 to 87600 hours");
            parts.add(String.valueOf(h));
        }
        if (parts.isEmpty() || parts.size() > 10) throw new IllegalArgumentException("durations: 1 to 10 steps");
        return String.join(",", parts);
    }

    /** Dauer der n-ten Stufe (0-basiert); ab der letzten Stufe bleibt es bei ihr. null = permanent. */
    static Integer stepHours(String durations, int previousBans) {
        String[] steps = durations.split(",");
        int h = Integer.parseInt(steps[Math.min(previousBans, steps.length - 1)]);
        return h == 0 ? null : h;
    }

    public record ResolvedTemplate(long id, String reason, Integer hours, int step) {}

    /** Grund und Dauer für den nächsten Bann dieses Spielers mit dieser Vorlage. */
    ResolvedTemplate resolve(Connection c, long templateId, String xuid) throws Exception {
        Template t = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT id, name, reason, durations_hours FROM ban_templates WHERE id=?")) {
            ps.setLong(1, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) t = new Template(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4));
            }
        }
        if (t == null) throw new IllegalArgumentException("template not found");
        int previous;
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM bans WHERE xuid=? AND template_id=?")) {
            ps.setString(1, xuid);
            ps.setLong(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                previous = rs.getInt(1);
            }
        }
        return new ResolvedTemplate(t.id(), t.reason(), stepHours(t.durationsHours(), previous), previous + 1);
    }

    // ---------------------------------------------------------------- Helfer

    private static String required(String s, String msg) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException(msg);
        return s.trim();
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ');
    }
}
