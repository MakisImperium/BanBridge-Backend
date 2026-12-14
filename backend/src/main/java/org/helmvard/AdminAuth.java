package org.helmvard;

import com.sun.net.httpserver.HttpExchange;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;

/**
 * Admin-Login, Sessions und Rechteprüfung.
 *
 * <p>Sessions liegen in der Tabelle {@code web_sessions} (nur der SHA-256 des Cookie-Werts),
 * damit ein Neustart niemanden abmeldet und ein Datenbank-Leak keine gültigen Cookies verrät.</p>
 */
public final class AdminAuth {

    public static final String COOKIE_NAME = "hv_session";
    private static final SecureRandom RNG = new SecureRandom();
    private static final Duration SESSION_TTL = Duration.ofHours(12);

    /** Ergebnis eines Login-Versuchs. */
    public enum LoginResult { OK, BAD_CREDENTIALS, THROTTLED, NEEDS_CODE }

    private static final String PENDING_COOKIE = "hv_2fa";
    private static final Duration PENDING_TTL = Duration.ofMinutes(5);

    /** Passwort war richtig, der 2FA-Code fehlt noch. Lebt nur im Speicher und nur 5 Minuten. */
    private record Pending(String username, String secret, long expiresAt, int[] attempts) {}

    private final Map<String, Pending> pending = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Cache pro Anfrage. Bewusst nicht HttpExchange.setAttribute: das schreibt im JDK-Server in den
     * gemeinsamen HttpContext und würde Benutzer zwischen Anfragen vermischen.
     */
    private final Map<HttpExchange, Map<String, Object>> perRequest = Collections.synchronizedMap(new WeakHashMap<>());

    private final Db db;
    private final SecretBox box;
    private final boolean require2fa;
    // 5 Fehlversuche je IP+Benutzer, 20 je IP, jeweils in 15 Minuten
    private final LoginThrottle perUser = new LoginThrottle(5, Duration.ofMinutes(15), Clock.systemUTC());
    private final LoginThrottle perIp = new LoginThrottle(20, Duration.ofMinutes(15), Clock.systemUTC());
    // Falsche 2FA-Codes je Konto, unabhängig von der IP: 10 in 15 Minuten, danach kein Code-Login für dieses Konto
    private final LoginThrottle codeFailures = new LoginThrottle(10, Duration.ofMinutes(15), Clock.systemUTC());

    public AdminAuth(Db db, SecretBox box, boolean require2fa) {
        this.db = db;
        this.box = box;
        this.require2fa = require2fa;
    }

    public boolean isLoggedIn(HttpExchange ex) {
        return loggedInUsername(ex) != null;
    }

    public String loggedInUsername(HttpExchange ex) {
        Map<String, Object> cache = cache(ex);
        if (cache.containsKey("user")) return (String) cache.get("user");

        lookupSession(ex, cache);
        return (String) cache.get("user");
    }

    /**
     * Mit Pflicht-2FA: angemeldet, aber noch ohne 2FA. Solche Benutzer dürfen nur ihre Kontoseite nutzen.
     */
    public boolean needsTwoFactorSetup(HttpExchange ex) {
        return require2fa && loggedInUsername(ex) != null && !Boolean.TRUE.equals(cache(ex).get("tfa"));
    }

    public boolean twoFactorRequired() {
        return require2fa;
    }

    /** Konto mit Startpasswort: erst ein eigenes Passwort setzen, vorher nur die Kontoseite. */
    public boolean needsPasswordChange(HttpExchange ex) {
        return loggedInUsername(ex) != null && Boolean.TRUE.equals(cache(ex).get("mustChange"));
    }

    /** Version des Profilbilds des angemeldeten Benutzers, 0 = keins. */
    public int avatarVersion(HttpExchange ex) {
        return loggedInUsername(ex) == null ? 0 : (Integer) cache(ex).getOrDefault("avatarV", 0);
    }

    /** Letzte Schreibzeit von last_seen_at je Benutzer, damit nicht jede Anfrage schreibt. */
    private final Map<String, Long> lastSeenWritten = new java.util.concurrent.ConcurrentHashMap<>();

    private void lookupSession(HttpExchange ex, Map<String, Object> cache) {
        cache.put("user", null);
        String token = cookie(ex, COOKIE_NAME);
        if (token == null || token.isBlank()) return;

        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT s.username, u.totp_secret IS NOT NULL AS tfa, u.must_change_password, u.avatar_version FROM web_sessions s " +
                             "JOIN web_users u ON u.username = s.username " +
                             "WHERE s.token_hash=? AND s.expires_at > CURRENT_TIMESTAMP(3) AND u.disabled_at IS NULL LIMIT 1")) {
            ps.setString(1, ServerAuth.sha256Hex(token));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    cache.put("user", rs.getString(1));
                    cache.put("tfa", rs.getBoolean(2));
                    cache.put("mustChange", rs.getBoolean(3));
                    cache.put("avatarV", rs.getInt(4));
                }
            }
            touchLastSeen(c, (String) cache.get("user"));
        } catch (Exception e) {
            System.err.println("[Helmvard] Session lookup failed: " + e.getMessage());
        }
    }

    private void touchLastSeen(Connection c, String username) throws Exception {
        if (username == null) return;
        long now = System.currentTimeMillis();
        Long last = lastSeenWritten.get(username);
        if (last != null && now - last < 60_000) return;
        lastSeenWritten.put(username, now);
        try (PreparedStatement ps = c.prepareStatement("UPDATE web_users SET last_seen_at=CURRENT_TIMESTAMP(3) WHERE username=?")) {
            ps.setString(1, username);
            ps.executeUpdate();
        }
    }

    public boolean hasPermission(HttpExchange ex, String permKey) {
        String pk = permKey == null ? "" : permKey.trim();
        return !pk.isBlank() && permissions(ex).contains(pk);
    }

    /** Alle Rechte des eingeloggten Benutzers, pro Anfrage einmal geladen. */
    @SuppressWarnings("unchecked")
    public Set<String> permissions(HttpExchange ex) {
        Map<String, Object> cache = cache(ex);
        if (cache.get("perms") instanceof Set<?> s) return (Set<String>) s;

        String u = loggedInUsername(ex);
        Set<String> out = new TreeSet<>();
        if (u != null) {
            try (Connection c = db.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT p.perm_key FROM web_users u " +
                                 "JOIN web_role_permissions rp ON rp.role_id=u.role_id " +
                                 "JOIN web_permissions p ON p.id=rp.perm_id " +
                                 "WHERE u.username=? AND u.disabled_at IS NULL")) {
                ps.setString(1, u);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(rs.getString(1));
                }
            } catch (Exception e) {
                System.err.println("[Helmvard] Permission lookup failed: " + e.getMessage());
                return Set.of();
            }
        }
        Set<String> result = Set.copyOf(out);
        cache.put("perms", result);
        return result;
    }

    private Map<String, Object> cache(HttpExchange ex) {
        return perRequest.computeIfAbsent(ex, k -> new java.util.HashMap<>());
    }

    /** Nach Login/Logout ändert sich der Benutzer innerhalb derselben Anfrage. */
    private void forget(HttpExchange ex) {
        perRequest.remove(ex);
    }

    public LoginResult login(HttpExchange ex, String username, String password) {
        String u = (username == null) ? "" : username.trim();
        if (u.isBlank()) return LoginResult.BAD_CREDENTIALS;

        String ip = clientIp(ex);
        String userKey = ip + "|" + u.toLowerCase();
        if (perIp.isBlocked(ip) || perUser.isBlocked(userKey)) return LoginResult.THROTTLED;

        try (Connection c = db.getConnection()) {
            boolean ok;
            String totp = null;
            String storedHash = null;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT password_hash, disabled_at, totp_secret FROM web_users WHERE username=? LIMIT 1")) {
                ps.setString(1, u);
                try (ResultSet rs = ps.executeQuery()) {
                    ok = rs.next()
                            && rs.getTimestamp("disabled_at") == null
                            && PasswordUtil.verifyPbkdf2(password, storedHash = rs.getString("password_hash"));
                    if (ok) totp = box.open(rs.getString("totp_secret"), u);
                }
            }

            if (!ok) {
                perIp.recordFailure(ip);
                perUser.recordFailure(userKey);
                return LoginResult.BAD_CREDENTIALS;
            }
            if (PasswordUtil.needsRehash(storedHash)) {
                // Ältere Hashes mit weniger Runden still auf den aktuellen Stand bringen
                try (PreparedStatement ps = c.prepareStatement("UPDATE web_users SET password_hash=? WHERE username=?")) {
                    ps.setString(1, PasswordUtil.hashPbkdf2(password));
                    ps.setString(2, u);
                    ps.executeUpdate();
                }
            }

            if (totp != null) {
                if (codeFailures.isBlocked(u.toLowerCase())) return LoginResult.THROTTLED;
                // Höchstens ein offener Code-Schritt je Konto, sonst ließen sich parallel Codes raten
                pending.values().removeIf(pd -> pd.username().equalsIgnoreCase(u));
                String p = newToken();
                pending.put(ServerAuth.sha256Hex(p), new Pending(u, totp, System.currentTimeMillis() + PENDING_TTL.toMillis(), new int[1]));
                setCookie(ex, PENDING_COOKIE, p, true, (int) PENDING_TTL.toSeconds());
                return LoginResult.NEEDS_CODE;
            }
            perUser.reset(userKey);
            createSession(ex, c, u);
            return LoginResult.OK;
        } catch (Exception e) {
            System.err.println("[Helmvard] Login failed with error: " + e.getMessage());
            return LoginResult.BAD_CREDENTIALS;
        }
    }

    /** Zweiter Schritt bei aktivierter 2FA. Nach 5 falschen Codes muss das Passwort erneut eingegeben werden. */
    public LoginResult verifyCode(HttpExchange ex, String code) {
        String p = cookie(ex, PENDING_COOKIE);
        Pending pd = p == null ? null : pending.get(ServerAuth.sha256Hex(p));
        if (pd == null || pd.expiresAt() < System.currentTimeMillis()) return LoginResult.THROTTLED;
        String ip = clientIp(ex);
        String account = pd.username().toLowerCase();
        String userKey = ip + "|" + account;
        if (codeFailures.isBlocked(account) || perIp.isBlocked(ip) || perUser.isBlocked(userKey)) {
            pending.remove(ServerAuth.sha256Hex(p));
            return LoginResult.THROTTLED;
        }
        if (!Totp.verify(pd.secret(), code, Instant.now().getEpochSecond())) {
            // Falsche Codes zählen wie falsche Passwörter, sonst setzt ein erneuter Passwort-Login das Raten zurück
            codeFailures.recordFailure(account);
            perIp.recordFailure(ip);
            perUser.recordFailure(userKey);
            synchronized (pd) {
                if (++pd.attempts()[0] >= 5) pending.remove(ServerAuth.sha256Hex(p));
            }
            return LoginResult.BAD_CREDENTIALS;
        }
        pending.remove(ServerAuth.sha256Hex(p));
        perUser.reset(userKey);
        setCookie(ex, PENDING_COOKIE, "", true, 0);
        try (Connection c = db.getConnection()) {
            createSession(ex, c, pd.username());
            return LoginResult.OK;
        } catch (Exception e) {
            System.err.println("[Helmvard] Session creation failed: " + e.getMessage());
            return LoginResult.BAD_CREDENTIALS;
        }
    }

    public boolean hasPendingCode(HttpExchange ex) {
        String p = cookie(ex, PENDING_COOKIE);
        Pending pd = p == null ? null : pending.get(ServerAuth.sha256Hex(p));
        return pd != null && pd.expiresAt() >= System.currentTimeMillis();
    }

    private void createSession(HttpExchange ex, Connection c, String username) throws Exception {
        String token = newToken();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO web_sessions(token_hash, username, expires_at) VALUES(?, ?, ?)")) {
            ps.setString(1, ServerAuth.sha256Hex(token));
            ps.setString(2, username);
            ps.setTimestamp(3, Timestamp.from(Instant.now().plus(SESSION_TTL)));
            ps.executeUpdate();
        }
        setCookie(ex, COOKIE_NAME, token, true, (int) SESSION_TTL.toSeconds());
        forget(ex);
        noteLoginIp(c, username, clientIp(ex));
    }

    /** Meldet per Discord, wenn sich ein Admin von einer anderen IP als beim letzten Mal anmeldet. */
    private static void noteLoginIp(Connection c, String username, String ip) throws Exception {
        String last;
        try (PreparedStatement ps = c.prepareStatement("SELECT last_login_ip FROM web_users WHERE username=?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                last = rs.next() ? rs.getString(1) : null;
            }
        }
        if (ip.equals(last)) return;
        try (PreparedStatement ps = c.prepareStatement("UPDATE web_users SET last_login_ip=? WHERE username=?")) {
            ps.setString(1, ip);
            ps.setString(2, username);
            ps.executeUpdate();
        }
        if (last != null) {
            Discord.send("Admin-Login von neuer IP", "**" + username + "** hat sich von `" + ip + "` angemeldet (zuvor `" + last + "`).", Discord.AMBER);
        }
    }

    public void logout(HttpExchange ex) {
        String token = cookie(ex, COOKIE_NAME);
        if (token != null && !token.isBlank()) {
            try (Connection c = db.getConnection();
                 PreparedStatement ps = c.prepareStatement("DELETE FROM web_sessions WHERE token_hash=?")) {
                ps.setString(1, ServerAuth.sha256Hex(token));
                ps.executeUpdate();
            } catch (Exception e) {
                System.err.println("[Helmvard] Logout cleanup failed: " + e.getMessage());
            }
        }
        setCookie(ex, COOKIE_NAME, "", true, 0);
        forget(ex);
    }

    /** Meldet einen Benutzer überall ab, z. B. nach einem Passwort-Reset. */
    public void revokeAllSessions(String username) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM web_sessions WHERE username=?")) {
            ps.setString(1, username);
            ps.executeUpdate();
        }
    }

    /** Wird vom Hintergrund-Job aufgerufen. */
    public void sweep() {
        long now = System.currentTimeMillis();
        pending.values().removeIf(pd -> pd.expiresAt() < now);
        perIp.sweep();
        perUser.sweep();
        codeFailures.sweep();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM web_sessions WHERE expires_at < CURRENT_TIMESTAMP(3)")) {
            ps.executeUpdate();
        } catch (Exception e) {
            System.err.println("[Helmvard] Session sweep failed: " + e.getMessage());
        }
    }

    private static String newToken() {
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String clientIp(HttpExchange ex) {
        var addr = ex.getRemoteAddress();
        return clientIp(addr == null ? null : addr.getAddress(), ex.getRequestHeaders().getFirst("X-Forwarded-For"));
    }

    /**
     * Direkte Gegenstelle. X-Forwarded-For zählt nur, wenn sie ein Proxy auf demselben Host ist (Loopback),
     * sonst ließe sich die Login-Sperre von außen per Header umgehen. Der letzte Eintrag stammt vom Proxy selbst.
     */
    static String clientIp(java.net.InetAddress peer, String forwardedFor) {
        if (peer == null) return "unknown";
        if (peer.isLoopbackAddress() && forwardedFor != null && !forwardedFor.isBlank()) {
            String[] parts = forwardedFor.split(",");
            String last = parts[parts.length - 1].trim();
            if (!last.isEmpty()) return last;
        }
        return peer.getHostAddress();
    }

    public static String cookie(HttpExchange ex, String name) {
        String raw = ex.getRequestHeaders().getFirst("Cookie");
        if (raw == null || raw.isBlank()) return null;
        for (String p : raw.split(";")) {
            String part = p.trim();
            int idx = part.indexOf('=');
            if (idx <= 0) continue;
            if (!name.equals(part.substring(0, idx).trim())) continue;
            String v = part.substring(idx + 1).trim();
            // RFC 6265 erlaubt Werte in Anführungszeichen
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            return v;
        }
        return null;
    }

    /**
     * Setzt ein Cookie. {@code Secure} kommt dazu, sobald die Anfrage per HTTPS ankam
     * (direkt oder laut {@code X-Forwarded-Proto} vom Reverse-Proxy).
     */
    public static void setCookie(HttpExchange ex, String name, String value, boolean httpOnly, int maxAgeSeconds) {
        StringBuilder sb = new StringBuilder(160);
        sb.append(name).append('=').append(value == null ? "" : value)
                .append("; Path=/")
                .append("; Max-Age=").append(Math.max(0, maxAgeSeconds))
                .append("; SameSite=Lax");
        if (httpOnly) sb.append("; HttpOnly");
        if (isHttps(ex)) sb.append("; Secure");
        ex.getResponseHeaders().add("Set-Cookie", sb.toString());
    }

    static boolean isHttps(HttpExchange ex) {
        if (ex instanceof com.sun.net.httpserver.HttpsExchange) return true;
        return "https".equalsIgnoreCase(ex.getRequestHeaders().getFirst("X-Forwarded-Proto"));
    }
}
