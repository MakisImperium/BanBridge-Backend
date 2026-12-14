package org.backendbridge;

import com.sun.net.httpserver.HttpExchange;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.List;

/**
 * Authentifizierung der Spielserver ({@code Authorization: Bearer <token>}).
 *
 * <p>Zwei Arten von Tokens:</p>
 * <ul>
 *   <li>Eigenes Token pro Server (Spalte {@code servers.server_token}, gespeichert als {@code sha256$<hex>}).
 *       Der Server darf dann nur in seinem eigenen Namen ({@code serverKey}) handeln.</li>
 *   <li>Gemeinsames Alt-Token aus der Konfiguration: darf weiterhin jeden {@code serverKey} nutzen.</li>
 * </ul>
 */
public final class ServerAuth {

    public static final String HASH_PREFIX = "sha256$";
    /** Markiert ein gesperrtes Token. Wird übersprungen, damit der Marker selbst nie als Klartext-Token gilt. */
    public static final String REVOKED = "!revoked";
    private static final long CACHE_MILLIS = 30_000;

    /** Ergebnis einer erfolgreichen Anmeldung; {@code serverKey == null} heißt gemeinsames Token. */
    public record Principal(String serverKey) {
        public static final Principal ANY = new Principal(null);

        public boolean mayActAs(String requestedServerKey) {
            return serverKey == null || serverKey.equals(requestedServerKey == null ? null : requestedServerKey.trim());
        }
    }

    private record Entry(String serverKey, String stored) {}

    private final boolean enabled;
    private final byte[] sharedToken;
    private final Db db;

    private volatile List<Entry> cache = List.of();
    private volatile long cacheLoadedAt;

    public ServerAuth(AppConfig.ServerAuthCfg cfg, Db db) {
        this.enabled = cfg.enabled();
        String t = cfg.token() == null ? "" : cfg.token().trim();
        // Platzhalter aus der Vorlage gilt nicht als Token
        this.sharedToken = (t.isBlank() || t.startsWith("<")) ? null : t.getBytes(StandardCharsets.UTF_8);
        this.db = db;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Liefert den angemeldeten Server oder {@code null}, wenn das Token fehlt oder falsch ist. */
    public Principal authenticate(HttpExchange ex) {
        if (!enabled) return Principal.ANY;
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ")) return null;
        return authenticateToken(h.substring("Bearer ".length()).trim());
    }

    Principal authenticateToken(String token) {
        if (token == null || token.isBlank()) return null;
        byte[] given = token.getBytes(StandardCharsets.UTF_8);

        if (sharedToken != null && MessageDigest.isEqual(sharedToken, given)) return Principal.ANY;

        String givenHash = HASH_PREFIX + sha256Hex(token);
        for (Entry e : entries()) {
            String stored = e.stored();
            if (stored == null || stored.isBlank() || REVOKED.equals(stored)) continue;
            // Alte Einträge können das Token noch im Klartext enthalten
            String expected = stored.startsWith(HASH_PREFIX) ? givenHash : token;
            if (MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
                return new Principal(e.serverKey());
            }
        }
        return null;
    }

    /** Nach Änderungen an Tokens aufrufen, damit sie sofort gelten. */
    public void invalidateCache() {
        cacheLoadedAt = 0;
    }

    private List<Entry> entries() {
        if (db == null) return cache;
        long now = System.currentTimeMillis();
        if (now - cacheLoadedAt < CACHE_MILLIS) return cache;

        var out = new java.util.ArrayList<Entry>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT server_key, server_token FROM servers");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new Entry(rs.getString(1), rs.getString(2)));
            cache = List.copyOf(out);
            cacheLoadedAt = now;
        } catch (Exception e) {
            System.err.println("[BackendBridgeService] Could not load server tokens: " + e.getMessage());
        }
        return cache;
    }

    /** Für Tests ohne Datenbank. */
    void setEntriesForTest(List<String[]> keyAndStored) {
        cache = keyAndStored.stream().map(a -> new Entry(a[0], a[1])).toList();
        cacheLoadedAt = Long.MAX_VALUE / 2;
    }

    public static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
