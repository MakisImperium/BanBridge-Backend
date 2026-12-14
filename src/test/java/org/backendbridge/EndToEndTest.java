package org.backendbridge;

import org.backendbridge.repo.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Ganzer Durchstich gegen eine echte MySQL (Testcontainers): Migration, Login, Rechte, Bann,
 * Server-Tokens, Push-Kanal, CSRF-Schutz. Wird übersprungen, wenn kein Docker läuft.
 */
@Testcontainers(disabledWithoutDocker = true)
class EndToEndTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4").withDatabaseName("banbridge");

    static Db db;
    static HttpApiServer http;
    static String base;
    static String lobbyToken;
    static final String ROOT_PW = "root-password-123";
    static final String SHARED = "shared-token";

    @BeforeAll
    static void boot() throws Exception {
        AppConfig cfg = new AppConfig(
                new AppConfig.Web("127.0.0.1", 0),
                new AppConfig.DbCfg(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, SHARED),
                new AppConfig.AdminCfg("TestNet", PasswordUtil.hashPbkdf2(ROOT_PW), "[BB] ")
        );
        db = new Db(cfg.db());
        db.migrate();
        db.migrate(); // zweiter Lauf darf nichts tun

        UsersRepository users = new UsersRepository(db);
        users.ensureRootExists(cfg.admin().rootPasswordHash());

        ServerAuth serverAuth = new ServerAuth(cfg.serverAuth(), db);
        ServersRepository servers = new ServersRepository(db, serverAuth);
        lobbyToken = servers.create("lobby");
        servers.create("city");

        http = start(cfg, serverAuth, servers, users);
        base = "http://127.0.0.1:" + http.port();
    }

    static HttpApiServer start(AppConfig cfg, ServerAuth serverAuth, ServersRepository servers, UsersRepository users) throws Exception {
        MetricsRepository metrics = new MetricsRepository(db);
        HttpApiServer s = new HttpApiServer(cfg, db, serverAuth, new AdminAuth(db),
                new StatsRepository(db), new BansRepository(db, 500), metrics, new PresenceRepository(db),
                new CommandsRepository(db), servers,
                new AdminRepository(db, cfg.admin().serverName(), cfg.admin().broadcastPrefix(), users, metrics));
        s.start();
        return s;
    }

    @AfterAll
    static void shutdown() {
        if (http != null) http.stop();
        if (db != null) db.close();
    }

    // ---------------------------------------------------------------- Helfer

    static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(5)).build();
    }

    static HttpResponse<String> get(HttpClient c, String path) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> post(HttpClient c, String path, String form) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Sec-Fetch-Site", "same-origin")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> api(String method, String path, String token, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Bearer " + token);
        b.method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpClient loggedInRoot() throws Exception {
        HttpClient c = browser();
        HttpResponse<String> r = post(c, "/admin/login", "username=root&password=" + ROOT_PW);
        assertEquals(302, r.statusCode());
        assertEquals("/admin/players", r.headers().firstValue("Location").orElse(""));
        return c;
    }

    static long count(String sql) throws Exception {
        try (Connection c = db.getConnection(); ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ---------------------------------------------------------------- Tests

    @Test
    void everyAdminPageRendersWithSecurityHeaders() throws Exception {
        HttpClient c = loggedInRoot();
        for (String p : new String[]{"/admin/players", "/admin/bans", "/admin/stats", "/admin/users", "/admin/roles",
                "/admin/audit", "/admin/account", "/admin/servers", "/admin/player?xuid=nobody"}) {
            HttpResponse<String> r = get(c, p);
            assertEquals(200, r.statusCode(), p);
            assertTrue(r.body().contains("/admin/assets/app.css?v="), p);
            assertFalse(r.body().contains("style=\""), "no inline styles (CSP): " + p);
            assertTrue(r.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"), p);
        }
        HttpResponse<String> css = get(c, "/admin/assets/app.css?v=1");
        assertEquals(200, css.statusCode());
        assertTrue(css.headers().firstValue("Cache-Control").orElse("").contains("immutable"));
        assertEquals(404, get(c, "/admin/assets/../backend.yml").statusCode());
    }

    @Test
    void unauthenticatedAdminIsRedirectedAndApiRejected() throws Exception {
        HttpClient c = browser();
        assertEquals(302, get(c, "/admin/players").statusCode());
        assertEquals(401, get(c, "/admin/api/live/players").statusCode());
    }

    @Test
    void loginIsThrottledAfterFailures() throws Exception {
        HttpClient c = browser();
        for (int i = 0; i < 5; i++) {
            assertEquals("/admin/login?err=bad_credentials",
                    post(c, "/admin/login", "username=throttle-me&password=nope").headers().firstValue("Location").orElse(""));
        }
        assertEquals("/admin/login?err=throttled",
                post(c, "/admin/login", "username=throttle-me&password=nope").headers().firstValue("Location").orElse(""));
    }

    @Test
    void crossSitePostIsBlocked() throws Exception {
        HttpClient c = loggedInRoot();
        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(base + "/admin/player/ban"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Sec-Fetch-Site", "cross-site")
                .POST(HttpRequest.BodyPublishers.ofString("xuid=victim&reason=csrf")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
        assertEquals(0, count("SELECT COUNT(*) FROM bans WHERE xuid='victim'"));
    }

    @Test
    void serverTokensAreBoundToTheirServer() throws Exception {
        String presence = "{\"serverKey\":\"%s\",\"players\":[{\"xuid\":\"p-1\",\"name\":\"Alex\"}]}";
        assertEquals(401, api("POST", "/api/server/presence", null, presence.formatted("lobby")).statusCode());
        assertEquals(401, api("POST", "/api/server/presence", "wrong", presence.formatted("lobby")).statusCode());
        assertEquals(200, api("POST", "/api/server/presence", lobbyToken, presence.formatted("lobby")).statusCode());
        assertEquals(403, api("POST", "/api/server/presence", lobbyToken, presence.formatted("city")).statusCode());
        assertEquals(200, api("POST", "/api/server/presence", SHARED, presence.formatted("city")).statusCode(), "shared token stays valid");
        assertEquals(400, api("POST", "/api/server/presence", lobbyToken, "{not json").statusCode());
    }

    @Test
    void presenceWithoutNameKeepsTheKnownName() throws Exception {
        api("POST", "/api/server/presence", lobbyToken, "{\"serverKey\":\"lobby\",\"players\":[{\"xuid\":\"named-1\",\"name\":\"Kaelthar\",\"online\":true}]}");
        api("POST", "/api/server/presence", lobbyToken, "{\"serverKey\":\"lobby\",\"players\":[{\"xuid\":\"named-1\",\"online\":false}]}");
        api("POST", "/api/server/stats/batch", lobbyToken, "{\"players\":[{\"xuid\":\"named-1\",\"playtimeDeltaSeconds\":60}]}");
        assertEquals(1, count("SELECT COUNT(*) FROM players WHERE xuid='named-1' AND last_name='Kaelthar'"));
    }

    @Test
    void webBanIsRecordedPushedAndRevocable() throws Exception {
        HttpClient admin = loggedInRoot();

        // Spielserver hängt am Push-Kanal
        HttpRequest sseReq = HttpRequest.newBuilder(URI.create(base + "/api/server/events?serverKey=lobby"))
                .header("Authorization", "Bearer " + lobbyToken).GET().build();
        HttpResponse<java.io.InputStream> sse = HttpClient.newHttpClient().send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, sse.statusCode());
        BufferedReader lines = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8));
        assertEquals("event: hello", lines.readLine());
        CompletableFuture<Boolean> gotBans = CompletableFuture.supplyAsync(() -> {
            try {
                String l;
                while ((l = lines.readLine()) != null) if (l.equals("event: bans")) return true;
            } catch (Exception ignored) {
            }
            return false;
        });

        HttpResponse<String> ban = post(admin, "/admin/player/ban", "xuid=griefer-1&reason=Griefing&hours=24");
        assertEquals(302, ban.statusCode());
        assertTrue(ban.headers().firstValue("Location").orElse("").contains("toastType=success"));
        assertTrue(gotBans.get(5, TimeUnit.SECONDS), "server got the push");
        sse.body().close();

        assertEquals(1, count("SELECT COUNT(*) FROM ban_events e JOIN bans b ON b.ban_id=e.ban_id WHERE b.xuid='griefer-1' AND e.event_type='CREATED'"));
        assertEquals(1, count("SELECT COUNT(*) FROM ban_targets t JOIN bans b ON b.ban_id=t.ban_id WHERE b.xuid='griefer-1'"));

        HttpResponse<String> changes = api("GET", "/api/server/bans/changes?since=1970-01-01T00:00:00Z", lobbyToken, null);
        assertEquals(200, changes.statusCode());
        assertTrue(changes.body().contains("\"xuid\":\"griefer-1\""));

        // Zweiter Bann wird abgewiesen, nicht stillschweigend übersprungen
        assertTrue(post(admin, "/admin/player/ban", "xuid=griefer-1&reason=again")
                .headers().firstValue("Location").orElse("").contains("toastType=error"));

        assertTrue(get(admin, "/admin/player?xuid=griefer-1").body().contains("Griefing"));

        assertTrue(post(admin, "/admin/player/unban", "xuid=griefer-1").headers().firstValue("Location").orElse("").contains("toastType=success"));
        assertEquals(1, count("SELECT COUNT(*) FROM ban_events e JOIN bans b ON b.ban_id=e.ban_id WHERE b.xuid='griefer-1' AND e.event_type='REVOKED'"));
    }

    @Test
    void banNeedsBanPermissionNotJustPlayersView() throws Exception {
        HttpClient root = loggedInRoot();
        // Supporter darf Spieler sehen und entbannen, aber nicht bannen
        assertEquals(302, post(root, "/admin/users/create", "username=sup1&password=supporter-pw&roleId=" + roleId("supporter")).statusCode());

        HttpClient sup = browser();
        post(sup, "/admin/login", "username=sup1&password=supporter-pw");
        assertEquals(200, get(sup, "/admin/players").statusCode());
        HttpResponse<String> r = post(sup, "/admin/player/ban", "xuid=x-2&reason=nope");
        assertTrue(r.headers().firstValue("Location").orElse("").contains("toastType=error"));
        assertEquals(0, count("SELECT COUNT(*) FROM bans WHERE xuid='x-2'"));
        assertFalse(get(sup, "/admin/players").body().contains("href=\"/admin/users\""), "nav hides pages without permission");
    }

    @Test
    void rootPasswordCannotBeResetFromThePanel() throws Exception {
        HttpClient c = loggedInRoot();
        HttpResponse<String> r = post(c, "/admin/users/reset", "username=root&password=hijacked-123");
        assertTrue(r.headers().firstValue("Location").orElse("").contains("toastType=error"));
        assertEquals(302, post(browser(), "/admin/login", "username=root&password=" + ROOT_PW).statusCode());
        loggedInRoot();
    }

    @Test
    void sessionSurvivesRestartAndLogoutEndsIt() throws Exception {
        HttpClient c = loggedInRoot();
        AppConfig cfg = new AppConfig(new AppConfig.Web("127.0.0.1", 0),
                new AppConfig.DbCfg(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, SHARED), new AppConfig.AdminCfg("TestNet", "", ""));
        ServerAuth sa = new ServerAuth(cfg.serverAuth(), db);
        HttpApiServer second = start(cfg, sa, new ServersRepository(db, sa), new UsersRepository(db));
        try {
            String oldBase = base;
            base = "http://127.0.0.1:" + second.port();
            try {
                // Cookie gilt nur für Host 127.0.0.1, Port spielt für Cookies keine Rolle
                assertEquals(200, get(c, "/admin/players").statusCode(), "session from the first instance is valid");
                assertEquals(302, post(c, "/admin/logout", "").statusCode());
                assertEquals(302, get(c, "/admin/players").statusCode(), "logged out");
            } finally {
                base = oldBase;
            }
        } finally {
            second.stop();
        }
    }

    @Test
    void existingDatabaseWithoutFlywayIsBaselinedAndUpgraded() throws Exception {
        // Altinstallation nachstellen: Schema von früher, aber keine Flyway-Historie
        String rootUrl = MYSQL.getJdbcUrl().replace("/banbridge", "/");
        try (Connection c = java.sql.DriverManager.getConnection(rootUrl, "root", MYSQL.getPassword())) {
            c.createStatement().execute("CREATE DATABASE legacy");
            c.createStatement().execute("GRANT ALL ON legacy.* TO '" + MYSQL.getUsername() + "'@'%'");
            c.setCatalog("legacy");
            String v1 = new String(EndToEndTest.class.getResourceAsStream("/db/migration/V1__baseline.sql").readAllBytes(), StandardCharsets.UTF_8);
            for (String stmt : v1.replaceAll("(?m)^--.*$", "").split(";")) {
                if (!stmt.isBlank()) c.createStatement().execute(stmt);
            }
            c.createStatement().execute("INSERT INTO servers(server_key, server_token) VALUES('old', 'plain-old-token')");
        }

        try (Db legacy = new Db(new AppConfig.DbCfg(MYSQL.getJdbcUrl().replace("/banbridge", "/legacy"), MYSQL.getUsername(), MYSQL.getPassword()))) {
            legacy.migrate();
            try (Connection c = legacy.getConnection()) {
                ResultSet rs = c.createStatement().executeQuery("SELECT version, type FROM flyway_schema_history ORDER BY installed_rank");
                assertTrue(rs.next());
                assertEquals("1", rs.getString(1));
                assertEquals("BASELINE", rs.getString(2), "existing schema is adopted, not recreated");
                assertTrue(rs.next());
                assertEquals("2", rs.getString(1));
                rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM servers WHERE server_key='old'");
                rs.next();
                assertEquals(1, rs.getInt(1), "existing data is untouched");
                c.createStatement().executeQuery("SELECT COUNT(*) FROM web_sessions").close();
            }
            ServerAuth sa = new ServerAuth(new AppConfig.ServerAuthCfg(true, ""), legacy);
            assertEquals("old", sa.authenticateToken("plain-old-token").serverKey(), "old plain tokens keep working");
        }
    }

    static long roleId(String key) throws Exception {
        return count("SELECT id FROM web_roles WHERE role_key='" + key + "'");
    }
}
