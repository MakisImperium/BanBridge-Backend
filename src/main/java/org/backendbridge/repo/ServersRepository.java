package org.backendbridge.repo;

import org.backendbridge.Db;
import org.backendbridge.ServerAuth;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Spielserver und ihre eigenen API-Tokens.
 *
 * <p>Ein Token wird nur einmal im Klartext zurückgegeben (beim Anlegen oder Erneuern) und danach
 * ausschließlich als SHA-256 gespeichert.</p>
 */
public final class ServersRepository {

    private static final SecureRandom RNG = new SecureRandom();
    private static final Pattern KEY = Pattern.compile("[a-z0-9][a-z0-9_-]{1,63}");

    public enum TokenState { OWN, LEGACY_PLAIN, REVOKED }

    public record ServerRow(String serverKey, Timestamp createdAt, Timestamp lastSeenAt, TokenState tokenState, int playersOnline) {}

    private final Db db;
    private final ServerAuth serverAuth;

    public ServersRepository(Db db, ServerAuth serverAuth) {
        this.db = db;
        this.serverAuth = serverAuth;
    }

    public List<ServerRow> list() throws Exception {
        String sql =
                "SELECT s.server_key, s.server_token, s.created_at, s.last_seen_at, " +
                        "(SELECT COUNT(*) FROM players p WHERE p.online=1 AND p.online_server_key=s.server_key) AS online " +
                        "FROM servers s ORDER BY s.created_at ASC";
        List<ServerRow> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String stored = rs.getString("server_token");
                TokenState state = (stored == null || stored.isBlank() || ServerAuth.REVOKED.equals(stored)) ? TokenState.REVOKED
                        : stored.startsWith(ServerAuth.HASH_PREFIX) ? TokenState.OWN
                        : TokenState.LEGACY_PLAIN;
                out.add(new ServerRow(rs.getString("server_key"), rs.getTimestamp("created_at"),
                        rs.getTimestamp("last_seen_at"), state, rs.getInt("online")));
            }
        }
        return out;
    }

    /** Legt einen Server an und liefert sein neues Token im Klartext. */
    public String create(String serverKey) throws Exception {
        String key = normalizeKey(serverKey);
        String token = newToken();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("INSERT INTO servers(server_key, server_token) VALUES(?, ?)")) {
            ps.setString(1, key);
            ps.setString(2, ServerAuth.HASH_PREFIX + ServerAuth.sha256Hex(token));
            ps.executeUpdate();
        } catch (java.sql.SQLIntegrityConstraintViolationException e) {
            throw new IllegalArgumentException("server already exists");
        }
        serverAuth.invalidateCache();
        return token;
    }

    /** Erzeugt ein neues Token; das alte ist ab sofort ungültig. */
    public String rotate(String serverKey) throws Exception {
        String token = newToken();
        setStored(serverKey, ServerAuth.HASH_PREFIX + ServerAuth.sha256Hex(token));
        return token;
    }

    /** Sperrt das eigene Token (der Server bleibt mit seinen Daten erhalten). */
    public void revoke(String serverKey) throws Exception {
        setStored(serverKey, ServerAuth.REVOKED);
    }

    private void setStored(String serverKey, String stored) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE servers SET server_token=? WHERE server_key=?")) {
            ps.setString(1, stored);
            ps.setString(2, serverKey == null ? "" : serverKey.trim());
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("server not found");
        }
        serverAuth.invalidateCache();
    }

    static String normalizeKey(String serverKey) {
        String key = serverKey == null ? "" : serverKey.trim().toLowerCase();
        if (!KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("server key: 2-64 chars, a-z 0-9 _ -");
        }
        return key;
    }

    private static String newToken() {
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        return "bbs_" + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
