package org.backendbridge.repo;

import org.backendbridge.Db;
import org.backendbridge.Discord;
import org.backendbridge.LiveBus;
import org.backendbridge.ServerAuth;
import org.backendbridge.adminui.AdminUiUtil;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Einsprüche gegen Bans. Spieler reichen sie ohne Konto ein und bekommen einen Code, mit dem sie den
 * Stand abrufen. Gespeichert wird nur der SHA-256 des Codes.
 */
public final class AppealsRepository {

    private static final SecureRandom RNG = new SecureRandom();
    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final Db db;
    private final AdminRepository admin;
    private final AuditRepository audit;

    public AppealsRepository(Db db, AdminRepository admin, AuditRepository audit) {
        this.db = db;
        this.admin = admin;
        this.audit = audit;
    }

    /**
     * Legt einen Einspruch an.
     *
     * @param player Gamertag (aktueller oder früherer Name) oder XUID
     * @return Abrufcode für den Spieler
     */
    public String submit(String player, String message) throws Exception {
        String p = player == null ? "" : player.trim();
        String m = message == null ? "" : message.trim();
        if (p.isBlank()) throw new IllegalArgumentException("player missing");
        if (m.length() < 20) throw new IllegalArgumentException("message too short (min 20)");
        if (m.length() > 2000) m = m.substring(0, 2000);

        String code = newCode();
        long banId;
        String name;
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT b.ban_id, pl.last_name FROM bans b JOIN players pl ON pl.xuid=b.xuid " +
                            "WHERE (b.xuid=? OR LOWER(pl.last_name)=LOWER(?) OR b.xuid IN (SELECT n.xuid FROM player_names n WHERE LOWER(n.name)=LOWER(?))) " +
                            "AND b.revoked_at IS NULL AND (b.expires_at IS NULL OR b.expires_at > CURRENT_TIMESTAMP(3)) " +
                            "ORDER BY b.created_at DESC LIMIT 1")) {
                ps.setString(1, p);
                ps.setString(2, p);
                ps.setString(3, p);
                try (ResultSet rs = ps.executeQuery()) {
                    // Gleiche Meldung wie bei fehlendem Spieler: verrät nicht, wer existiert
                    if (!rs.next()) throw new IllegalArgumentException("no active ban found for this player");
                    banId = rs.getLong(1);
                    name = rs.getString(2);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM ban_appeals WHERE ban_id=? AND status='OPEN'")) {
                ps.setLong(1, banId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) throw new IllegalArgumentException("an appeal for this ban is already open");
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO ban_appeals(ban_id, lookup_hash, message) VALUES(?,?,?)")) {
                ps.setLong(1, banId);
                ps.setString(2, ServerAuth.sha256Hex(code));
                ps.setString(3, m);
                ps.executeUpdate();
            }
        }
        LiveBus.publishInvalidate("appeals");
        Discord.send("Neuer Einspruch: " + name, "Bann #" + banId + "\n\n" + m, Discord.AMBER);
        return code;
    }

    public record Status(String status, String playerName, String createdIso, String decidedIso, String note) {}

    public Status status(String code) throws Exception {
        if (code == null || code.isBlank()) return null;
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT a.status, p.last_name, a.created_at, a.decided_at, a.decision_note FROM ban_appeals a " +
                             "JOIN bans b ON b.ban_id=a.ban_id JOIN players p ON p.xuid=b.xuid WHERE a.lookup_hash=?")) {
            ps.setString(1, ServerAuth.sha256Hex(code.trim().toUpperCase()));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Status(rs.getString(1), rs.getString(2), AdminUiUtil.toIso(rs.getTimestamp(3)),
                        AdminUiUtil.toIsoNullable(rs.getTimestamp(4)), rs.getString(5));
            }
        }
    }

    public record Row(long id, long banId, String xuid, String name, String banReason, String banCreatedIso, String banExpiresIso,
                      String message, String status, String createdIso, String decidedBy, String decidedIso, String note) {}

    public List<Row> list() throws Exception {
        List<Row> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT a.id, a.ban_id, b.xuid, p.last_name, b.reason, b.created_at, b.expires_at, a.message, a.status, a.created_at, " +
                             "a.decided_by, a.decided_at, a.decision_note FROM ban_appeals a JOIN bans b ON b.ban_id=a.ban_id " +
                             "JOIN players p ON p.xuid=b.xuid ORDER BY (a.status='OPEN') DESC, a.created_at DESC LIMIT 300");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        AdminUiUtil.toIso(rs.getTimestamp(6)), AdminUiUtil.toIsoNullable(rs.getTimestamp(7)), rs.getString(8),
                        rs.getString(9), AdminUiUtil.toIso(rs.getTimestamp(10)), rs.getString(11),
                        AdminUiUtil.toIsoNullable(rs.getTimestamp(12)), rs.getString(13)));
            }
        }
        return out;
    }

    public int openCount() throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM ban_appeals WHERE status='OPEN'");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** Entscheidet einen offenen Einspruch; bei Annahme wird der Bann aufgehoben. */
    public void decide(String actor, long id, boolean accept, String note) throws Exception {
        String xuid;
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT b.xuid FROM ban_appeals a JOIN bans b ON b.ban_id=a.ban_id WHERE a.id=? AND a.status='OPEN'")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("appeal not found or already decided");
                xuid = rs.getString(1);
            }
        }
        if (accept) {
            try {
                admin.unbanPlayerByXuid(actor, xuid);
            } catch (IllegalArgumentException alreadyGone) {
                // Bann ist inzwischen abgelaufen oder aufgehoben; der Einspruch wird trotzdem entschieden
            }
        }
        String n = note == null || note.isBlank() ? null : (note.trim().length() > 1000 ? note.trim().substring(0, 1000) : note.trim());
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE ban_appeals SET status=?, decided_by=?, decided_at=CURRENT_TIMESTAMP(3), decision_note=? WHERE id=? AND status='OPEN'")) {
            ps.setString(1, accept ? "ACCEPTED" : "REJECTED");
            ps.setString(2, actor);
            ps.setString(3, n);
            ps.setLong(4, id);
            ps.executeUpdate();
        }
        audit.log(actor, accept ? "appeals.accept" : "appeals.reject", "id=" + id + ", xuid=" + xuid);
        LiveBus.publishInvalidate("appeals", "audit");
        Discord.send("Einspruch " + (accept ? "angenommen" : "abgelehnt"), "#" + id + " von " + actor + (n == null ? "" : "\n\n" + n),
                accept ? Discord.GREEN : Discord.GREY);
    }

    private static String newCode() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i > 0 && i % 4 == 0) sb.append('-');
            sb.append(CODE_CHARS.charAt(RNG.nextInt(CODE_CHARS.length())));
        }
        return sb.toString();
    }
}
