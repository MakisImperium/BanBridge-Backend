package org.helmvard;

import org.helmvard.repo.*;
import org.helmvard.repo.ModerationRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;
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
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:9.7").withDatabaseName("helmvard");

    static Db db;
    static HttpApiServer http;
    static String base;
    static String lobbyToken;
    static final String ROOT_PW = "root-password-123";
    static final String SHARED = "shared-token";
    static final String DATA_KEY = java.util.Base64.getEncoder().encodeToString(new byte[32]);

    @BeforeAll
    static void boot() throws Exception {
        AppConfig cfg = new AppConfig(
                new AppConfig.Web("127.0.0.1", 0),
                new AppConfig.DbCfg(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, SHARED),
                new AppConfig.AdminCfg("TestNet", PasswordUtil.hashPbkdf2(ROOT_PW), "[BB] ", false, DATA_KEY),
                new AppConfig.Features("", 90, "Europe/Berlin")
        );
        db = new Db(cfg.db());
        db.migrate();
        db.migrate(); // zweiter Lauf darf nichts tun

        UsersRepository users = new UsersRepository(db, SecretBox.fromBase64(DATA_KEY));
        users.ensureRootExists(cfg.admin().rootPasswordHash());

        ServerAuth serverAuth = new ServerAuth(cfg.serverAuth(), db);
        ServersRepository servers = new ServersRepository(db, serverAuth);
        lobbyToken = servers.create("lobby");
        servers.create("city");

        http = start(cfg, serverAuth, servers, users);
        base = "http://127.0.0.1:" + http.port();
    }

    static ModerationRepository moderation;
    static OperationsRepository ops;
    static UsersRepository usersRepo;

    static HttpApiServer start(AppConfig cfg, ServerAuth serverAuth, ServersRepository servers, UsersRepository users) throws Exception {
        return start(db, cfg, serverAuth, servers, users);
    }

    static HttpApiServer start(Db db, AppConfig cfg, ServerAuth serverAuth, ServersRepository servers, UsersRepository users) throws Exception {
        MetricsRepository metrics = new MetricsRepository(db);
        CommandsRepository commands = new CommandsRepository(db);
        AuditRepository audit = new AuditRepository(db);
        ModerationRepository mod = new ModerationRepository(db, commands, audit);
        AdminRepository admin = new AdminRepository(db, cfg.admin().serverName(), cfg.admin().broadcastPrefix(), users, metrics, mod);
        OperationsRepository o = new OperationsRepository(db, admin, audit);
        HttpApiServer s = new HttpApiServer(cfg, db, serverAuth, new AdminAuth(db, SecretBox.fromBase64(cfg.admin().dataKey()), cfg.admin().require2fa()),
                new StatsRepository(db), new BansRepository(db, 500), metrics, new PresenceRepository(db),
                commands, servers, admin, mod, o, users);
        if (moderation == null) {
            moderation = mod;
            ops = o;
            usersRepo = users;
        }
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
                "/admin/audit", "/admin/account", "/admin/servers", "/admin/player?xuid=nobody", "/admin/broadcasts",
                "/admin/analytics", "/admin/analytics?server=lobby", "/admin/team", "/admin/team?days=90", "/admin/settings", "/admin/profile?u=root", "/admin/servers/detail?key=lobby", "/admin/chat"}) {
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
                new AppConfig.ServerAuthCfg(true, SHARED), new AppConfig.AdminCfg("TestNet", "", "", false, DATA_KEY), AppConfig.Features.DEFAULTS);
        ServerAuth sa = new ServerAuth(cfg.serverAuth(), db);
        HttpApiServer second = start(cfg, sa, new ServersRepository(db, sa), usersRepo);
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
        String rootUrl = MYSQL.getJdbcUrl().replace("/helmvard", "/");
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

        try (Db legacy = new Db(new AppConfig.DbCfg(MYSQL.getJdbcUrl().replace("/helmvard", "/legacy"), MYSQL.getUsername(), MYSQL.getPassword()))) {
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

    // ================================================================ Moderation und Betrieb

    static void presence(String server, String token, String xuid, String name, String ip, String hwid) throws Exception {
        assertEquals(200, api("POST", "/api/server/presence", token,
                "{\"serverKey\":\"%s\",\"players\":[{\"xuid\":\"%s\",\"name\":\"%s\",\"online\":true,\"ip\":\"%s\",\"hwid\":\"%s\"}]}"
                        .formatted(server, xuid, name, ip, hwid)).statusCode());
    }

    static String openCommands(String server) throws Exception {
        return api("GET", "/api/server/commands/poll?serverKey=" + server + "&sinceId=0", SHARED, null).body();
    }

    // ================================================================ Team, Profile, Einstellungen

    @Test
    void prefixAndNetworkNameAreEditableInThePanel() throws Exception {
        HttpClient root = loggedInRoot();
        assertEquals(302, post(root, "/admin/settings", "serverName=Zernyth+Net&broadcastPrefix=%5BTEST%5D+").statusCode());
        assertTrue(get(root, "/admin/players").body().contains("Zernyth Net"), "name in sidebar");
        post(root, "/admin/players/broadcast", "serverKey=lobby&message=Hallo+Welt");
        assertTrue(openCommands("lobby").contains("[TEST] Hallo Welt"), "prefix applied without restart");
        post(root, "/admin/settings", "serverName=TestNet&broadcastPrefix=%5BBB%5D+");
    }

    static String starterPassword(String html) {
        var m = java.util.regex.Pattern.compile("<code class=\"mono\">([A-Za-z0-9-]{19})</code>").matcher(html);
        assertTrue(m.find(), "starter password shown once");
        return m.group(1);
    }

    @Test
    void invitedMemberMustReplaceStarterPassword() throws Exception {
        HttpClient root = loggedInRoot();
        HttpResponse<String> created = post(root, "/admin/users/create", "username=neu.mod&displayName=Neu+Mod&roleId=" + roleId("supporter"));
        assertEquals(200, created.statusCode());
        String pw = starterPassword(created.body());

        HttpClient u = browser();
        assertEquals(302, post(u, "/admin/login", "username=neu.mod&password=" + pw).statusCode());
        String loc = get(u, "/admin/players").headers().firstValue("Location").orElse("");
        assertTrue(loc.startsWith("/admin/account") && loc.contains("Passwort"), loc);
        assertEquals(302, post(u, "/admin/account/password", "currentPassword=" + pw + "&newPassword=Nebel-Fluss-Laterne-7&newPassword2=Nebel-Fluss-Laterne-7").statusCode());
        assertEquals(200, get(u, "/admin/players").statusCode(), "free after own password");
        assertEquals(0, count("SELECT must_change_password FROM web_users WHERE username='neu.mod'"));
        assertTrue(get(root, "/admin/team").body().contains("Neu Mod"), "listed in team directory");
    }

    @Test
    void disabledAccountLosesAccessImmediately() throws Exception {
        HttpClient root = loggedInRoot();
        post(root, "/admin/users/create", "username=leaver&password=Kaffee-Mond-Treppe-42&roleId=" + roleId("supporter"));
        HttpClient u = browser();
        post(u, "/admin/login", "username=leaver&password=Kaffee-Mond-Treppe-42");
        assertEquals(200, get(u, "/admin/players").statusCode());
        post(root, "/admin/users/disable", "username=leaver");
        assertEquals(302, get(u, "/admin/players").statusCode(), "session ends with the account");
        assertTrue(post(root, "/admin/users/disable", "username=root").headers().firstValue("Location").orElse("").contains("error"), "root stays");
    }

    @Test
    void avatarsAreReencodedAndServed() throws Exception {
        HttpClient root = loggedInRoot();
        var img = new java.awt.image.BufferedImage(640, 480, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bos = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "jpg", bos);
        HttpResponse<String> up = root.send(HttpRequest.newBuilder(URI.create(base + "/admin/account/avatar"))
                .header("Content-Type", "image/jpeg").header("Sec-Fetch-Site", "same-origin")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bos.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        HttpResponse<byte[]> av = root.send(HttpRequest.newBuilder(URI.create(base + "/admin/avatar?u=root&v=1")).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, av.statusCode());
        var stored = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(av.body()));
        assertEquals(256, stored.getWidth(), "re-encoded to 256 px");
        assertTrue(get(root, "/admin/profile?u=root").body().contains("/admin/avatar?u=root"));

        HttpResponse<String> bad = root.send(HttpRequest.newBuilder(URI.create(base + "/admin/account/avatar"))
                .header("Content-Type", "image/png").header("Sec-Fetch-Site", "same-origin")
                .POST(HttpRequest.BodyPublishers.ofString("<svg onload=alert(1)>")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, bad.statusCode());
        assertEquals(401, browser().send(HttpRequest.newBuilder(URI.create(base + "/admin/avatar?u=root")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(), "team only");
    }

    // ================================================================ Einrichtung

    @Test
    void setupAssistantRunsOnceOnAnEmptyDatabase() throws Exception {
        try (Connection c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            c.createStatement().execute("CREATE DATABASE IF NOT EXISTS helmvard_setup");
        }
        String url = MYSQL.getJdbcUrl().replace("/helmvard", "/helmvard_setup");
        AppConfig cfg = new AppConfig(new AppConfig.Web("127.0.0.1", 0), new AppConfig.DbCfg(url, "root", MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, ""), new AppConfig.AdminCfg("Fresh", "", "", false, DATA_KEY), new AppConfig.Features("", 90, "Europe/Berlin"));
        Db fresh = new Db(cfg.db());
        fresh.migrate();
        UsersRepository users = new UsersRepository(fresh, SecretBox.fromBase64(DATA_KEY));
        assertFalse(users.hasUsers());
        ServerAuth auth = new ServerAuth(cfg.serverAuth(), fresh);
        HttpApiServer s = start(fresh, cfg, auth, new ServersRepository(fresh, auth), users);
        String token = "setup-token-0123456789";
        s.setSetupToken(token);
        String b = "http://127.0.0.1:" + s.port();
        try {
            HttpClient c = browser();
            HttpResponse<String> login = c.send(HttpRequest.newBuilder(URI.create(b + "/admin/login")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(login.body().contains("start.sh setup-link"), "panel waits for setup");
            assertEquals(403, c.send(HttpRequest.newBuilder(URI.create(b + "/setup?token=wrong")).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(200, c.send(HttpRequest.newBuilder(URI.create(b + "/setup?token=" + token)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());

            String form = "token=" + token + "&serverName=Zernyth&broadcastPrefix=%5BZ%5D+&rootPassword=Morgen-Nebel-Turm-81&rootPassword2=Morgen-Nebel-Turm-81"
                    + "&username=maki&displayName=Maki&password=Abend-Sonne-Hafen-27&password2=Abend-Sonne-Hafen-27&serverKey=lobby";
            HttpResponse<String> mismatch = c.send(HttpRequest.newBuilder(URI.create(b + "/setup")).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Sec-Fetch-Site", "same-origin").POST(HttpRequest.BodyPublishers.ofString(form.replace("rootPassword2=Morgen", "rootPassword2=Abend"))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, mismatch.statusCode());
            assertFalse(users.hasUsers(), "nothing created on error");

            HttpResponse<String> done = c.send(HttpRequest.newBuilder(URI.create(b + "/setup")).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Sec-Fetch-Site", "same-origin").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, done.statusCode(), done.body());
            assertTrue(done.body().contains("serverKey: &quot;lobby&quot;") && done.body().contains("serverToken"), "plugin config with token shown once");
            assertNotNull(users.member("root"));
            assertEquals("admin", users.member("maki").roleKey());

            assertEquals(302, c.send(HttpRequest.newBuilder(URI.create(b + "/setup?token=" + token)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode(), "locked after setup");
            HttpClient m = browser();
            HttpResponse<String> r = m.send(HttpRequest.newBuilder(URI.create(b + "/admin/login")).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Sec-Fetch-Site", "same-origin").POST(HttpRequest.BodyPublishers.ofString("username=maki&password=Abend-Sonne-Hafen-27")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("/admin/players", r.headers().firstValue("Location").orElse(""));
            assertTrue(m.send(HttpRequest.newBuilder(URI.create(b + "/admin/players")).GET().build(), HttpResponse.BodyHandlers.ofString()).body().contains("Zernyth"));
        } finally {
            s.stop();
            fresh.close();
        }
    }

    // ================================================================ Teamchat

    static String text(String sql) throws Exception {
        try (Connection c = db.getConnection(); ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    static HttpResponse<String> postJson(HttpClient c, String path, String json) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json").header("Sec-Fetch-Site", "same-origin")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static String newPublicKey() throws Exception {
        var g = java.security.KeyPairGenerator.getInstance("EC");
        g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        return java.util.Base64.getEncoder().encodeToString(g.generateKeyPair().getPublic().getEncoded());
    }

    static HttpClient chatUser(HttpClient root, String name) throws Exception {
        post(root, "/admin/users/create", "username=" + name + "&password=Kaffee-Mond-Treppe-42&roleId=" + roleId("supporter"));
        HttpClient c = browser();
        post(c, "/admin/login", "username=" + name + "&password=Kaffee-Mond-Treppe-42");
        return c;
    }

    static String identity(String pub) {
        return "{\"publicKey\":\"" + pub + "\",\"wrappedPrivate\":\"d3JhcHBlZA==\",\"iv\":\"aXZpdml2aXZpdml2\",\"salt\":\"c2FsdHNhbHRzYWx0c2FsdA==\",\"iterations\":600000}";
    }

    static long jsonId(String body) {
        var m = java.util.regex.Pattern.compile("\"id\":([0-9]+)").matcher(body);
        assertTrue(m.find(), body);
        return Long.parseLong(m.group(1));
    }

    @Test
    void chatServerEnforcesMembershipKeysAndVersions() throws Exception {
        HttpClient root = loggedInRoot();
        HttpClient alice = chatUser(root, "alice.chat"), bob = chatUser(root, "bob.chat"), carol = chatUser(root, "carol.chat");

        assertEquals(400, postJson(alice, "/admin/api/chat/identity", identity("bm90LWEta2V5")).statusCode(), "only real P-256 keys");
        assertEquals(200, postJson(alice, "/admin/api/chat/identity", identity(newPublicKey())).statusCode());
        assertEquals(403, browser().send(HttpRequest.newBuilder(URI.create(base + "/admin/api/chat/identity"))
                .header("Content-Type", "application/json").header("Sec-Fetch-Site", "cross-site")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "CSRF blocked");

        long dm = jsonId(postJson(alice, "/admin/api/chat/dm", "{\"username\":\"bob.chat\"}").body());
        assertEquals(dm, jsonId(postJson(bob, "/admin/api/chat/dm", "{\"username\":\"alice.chat\"}").body()), "one DM per pair");

        String keys = get(alice, "/admin/api/chat/keys?channelId=" + dm).body();
        assertTrue(keys.contains("\"needsInit\":true"), keys);
        String aliceFp = text("SELECT fingerprint FROM chat_identities WHERE username='alice.chat'");
        String init = "{\"channelId\":" + dm + ",\"version\":1,\"wraps\":[{\"recipient\":\"alice.chat\",\"recipientFp\":\"" + aliceFp + "\",\"wrapped\":\"a2V5LWZvci1hbGljZQ==\"}]}";
        assertEquals(200, postJson(alice, "/admin/api/chat/keys/init", init).statusCode());
        assertEquals(409, postJson(alice, "/admin/api/chat/keys/init", init).statusCode(), "a version is created once");

        // Bob richtet sich ein: Alice sieht, dass ihm Version 1 fehlt, und gibt sie weiter
        postJson(bob, "/admin/api/chat/identity", identity(newPublicKey()));
        String missing = get(alice, "/admin/api/chat/keys?channelId=" + dm).body();
        assertTrue(missing.contains("\"username\":\"bob.chat\"") && missing.contains("\"versions\":[1]"), missing);
        String bobFp = text("SELECT fingerprint FROM chat_identities WHERE username='bob.chat'");
        postJson(alice, "/admin/api/chat/keys/share", "{\"channelId\":" + dm + ",\"wraps\":[{\"recipient\":\"bob.chat\",\"recipientFp\":\"" + bobFp
                + "\",\"version\":1,\"wrapped\":\"a2V5LWZvci1ib2I=\"}]}");
        assertTrue(get(bob, "/admin/api/chat/keys?channelId=" + dm).body().contains("a2V5LWZvci1ib2I="), "bob got his wrapped key");

        String msg = "{\"channelId\":" + dm + ",\"keyVersion\":1,\"iv\":\"aXZpdml2aXZpdml2\",\"ciphertext\":\"c2VjcmV0LWNpcGhlcnRleHQ=\"}";
        assertEquals(200, postJson(alice, "/admin/api/chat/messages", msg).statusCode());
        assertEquals(409, postJson(alice, "/admin/api/chat/messages", msg.replace("\"keyVersion\":1", "\"keyVersion\":2")).statusCode(), "stale version");
        assertTrue(get(bob, "/admin/api/chat/messages?channelId=" + dm).body().contains("c2VjcmV0LWNpcGhlcnRleHQ="));
        assertEquals(400, get(carol, "/admin/api/chat/messages?channelId=" + dm).statusCode(), "outsiders read nothing");
        assertTrue(get(bob, "/admin/players").body().contains("href=\"/admin/chat\""), "chat in navigation");

        // Kanäle: nur mit chat.channels; Entfernen erzeugt eine neue Schlüsselversion
        assertEquals(403, postJson(alice, "/admin/api/chat/channels", "{\"name\":\"mods\",\"members\":[]}").statusCode());
        long ch = jsonId(postJson(root, "/admin/api/chat/channels", "{\"name\":\"mods\",\"members\":[\"alice.chat\",\"bob.chat\"]}").body());
        assertEquals(200, postJson(root, "/admin/api/chat/members", "{\"channelId\":" + ch + ",\"remove\":[\"bob.chat\"]}").statusCode());
        assertEquals(2, count("SELECT key_version FROM chat_channels WHERE id=" + ch));
        assertEquals(200, get(alice, "/admin/chat").statusCode());
        assertEquals(0, count("SELECT COUNT(*) FROM chat_messages WHERE ciphertext LIKE '%secret%'"), "server never stores plaintext");
    }

    // ================================================================ Serververwaltung und Beliebtheit

    @Test
    void serverInventoryControlsAndUsageFlowEndToEnd() throws Exception {
        String inv = """
            {"serverKey":"lobby","software":"Nukkit","version":"1.0","plugins":[
              {"name":"Helmvard","version":"2.0","enabled":true,"commands":[]},
              {"name":"Essentials","version":"1.2","description":"Basics","authors":["Ann"],"enabled":true,"commands":[
                {"name":"ban","description":"Bans a player","aliases":["eban"],"overrides":["ban"]},
                {"name":"home","description":"Go home","aliases":[]}]}]}""";
        HttpResponse<String> r = api("POST", "/api/server/inventory", lobbyToken, inv);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"disabledPlugins\":[]"), r.body());
        assertEquals(403, api("POST", "/api/server/inventory", lobbyToken, inv.replace("\"lobby\"", "\"city\"")).statusCode());

        HttpClient root = loggedInRoot();
        String page = get(root, "/admin/servers/detail?key=lobby").body();
        assertTrue(page.contains("Essentials") && page.contains("überschreibt") && page.contains("Bans a player"), "inventory shown");

        post(root, "/admin/servers/plugin", "serverKey=lobby&plugin=Essentials&action=disable");
        assertTrue(post(root, "/admin/servers/plugin", "serverKey=lobby&plugin=Helmvard&action=disable")
                .headers().firstValue("Location").orElse("").contains("toastType=error"), "cannot disable itself");
        post(root, "/admin/servers/command-block", "serverKey=lobby&command=%2FHome&action=block");
        String cmds = openCommands("lobby");
        assertTrue(cmds.contains("APPLY_CONTROLS") && cmds.contains("Essentials") && cmds.contains("home"), cmds);
        String controls = api("POST", "/api/server/inventory", lobbyToken, inv).body();
        assertTrue(controls.contains("\"disabledPlugins\":[\"Essentials\"]") && controls.contains("\"blockedCommands\":[\"home\"]"),
                "state survives restarts: " + controls);

        assertEquals(200, api("POST", "/api/server/stats/batch", lobbyToken, """
            {"serverKey":"lobby","players":[],"worlds":[{"world":"spawn","seconds":120}],
             "commands":[{"command":"home","count":3},{"command":"<script>","count":1}]}""").statusCode());
        assertEquals(3, count("SELECT COALESCE(SUM(uses),0) FROM usage_commands WHERE server_key='lobby' AND command='home'"));
        assertEquals(0, count("SELECT COUNT(*) FROM usage_commands WHERE command LIKE '%script%'"), "junk dropped");
        String analytics = get(root, "/admin/analytics").body();
        assertTrue(analytics.contains(">spawn") && analytics.contains("/home"), "popularity shown");
        post(root, "/admin/servers/plugin", "serverKey=lobby&plugin=Essentials&action=enable");
        post(root, "/admin/servers/command-block", "serverKey=lobby&command=home&action=unblock");
    }

    @Test
    void sessionsFollowPresenceAndFeedAnalytics() throws Exception {
        presence("lobby", lobbyToken, "sess-1", "Wanderer", "10.4.4.4", "dev-w");
        presence("lobby", lobbyToken, "sess-1", "Wanderer", "10.4.4.4", "dev-w");
        assertEquals(1, count("SELECT COUNT(*) FROM player_sessions WHERE xuid='sess-1' AND server_key='lobby' AND ended_at IS NULL"),
                "repeated presence extends the same session");

        assertEquals(200, api("POST", "/api/server/presence", SHARED,
                "{\"serverKey\":\"city\",\"players\":[{\"xuid\":\"sess-1\",\"online\":true}]}").statusCode());
        assertEquals(1, count("SELECT COUNT(*) FROM player_sessions WHERE xuid='sess-1' AND server_key='lobby' AND ended_at IS NOT NULL"),
                "switching servers closes the old session");
        assertEquals(1, count("SELECT COUNT(*) FROM player_sessions WHERE xuid='sess-1' AND server_key='city' AND ended_at IS NULL"));

        assertEquals(200, api("POST", "/api/server/presence", SHARED,
                "{\"serverKey\":\"city\",\"players\":[{\"xuid\":\"sess-1\",\"online\":false}]}").statusCode());
        assertEquals(0, count("SELECT COUNT(*) FROM player_sessions WHERE xuid='sess-1' AND ended_at IS NULL"), "leaving closes it");

        HttpClient admin = loggedInRoot();
        String analytics = get(admin, "/admin/analytics").body();
        assertTrue(analytics.contains("Wann gespielt wird") && analytics.contains("heat-cell lv"), "heatmap rendered");
        String player = get(admin, "/admin/player?xuid=sess-1").body();
        assertTrue(player.contains("Risiko") && player.contains("Letzte Sitzungen") && player.contains(">city<"), "player cards rendered");
        assertTrue(get(admin, "/admin/team").body().contains("Nach Teammitglied"));
    }

    @Test
    void javaAndBedrockPlayersAreToldApart() throws Exception {
        presence("lobby", lobbyToken, "069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", "Notch", "10.9.9.1", "dev-j");
        presence("lobby", lobbyToken, "2535439361006376", "Brick", "10.9.9.2", "dev-b");

        HttpClient admin = loggedInRoot();
        String java = get(admin, "/admin/player?xuid=069a79f4-44e9-4726-a5be-e5b0a8bd5d8b").body();
        assertTrue(java.contains("Java Edition") && java.contains("UUID kopieren"), "Java-Spieler mit UUID");
        String bedrock = get(admin, "/admin/player?xuid=2535439361006376").body();
        assertTrue(bedrock.contains("Bedrock Edition") && bedrock.contains("XUID kopieren"), "Bedrock-Spieler mit XUID");

        presence("lobby", lobbyToken, "069A79F4-44E9-4726-A5BE-E5B0A8BD5D8B", "Notch", "10.9.9.1", "dev-j");
        assertEquals(0, count("SELECT COUNT(*) FROM players WHERE xuid='069A79F4-44E9-4726-A5BE-E5B0A8BD5D8B' COLLATE utf8mb4_bin"),
                "Großbuchstaben-UUID landet beim selben Spieler");
    }

    @Test
    void altAccountsAreDetectedAndBannedTogetherWithIpAndDevice() throws Exception {
        presence("lobby", lobbyToken, "main-1", "MainAcc", "10.0.0.7", "dev-77");
        presence("lobby", lobbyToken, "alt-1", "AltAcc", "10.0.0.7", "dev-other");
        presence("lobby", lobbyToken, "alt-2", "AltTwo", "10.9.9.9", "dev-77");
        presence("lobby", lobbyToken, "stranger", "Stranger", "10.1.1.1", "dev-1");

        HttpClient admin = loggedInRoot();
        String page = get(admin, "/admin/player?xuid=main-1").body();
        assertTrue(page.contains("AltAcc") && page.contains("AltTwo"), "alts listed");
        assertFalse(page.contains("Stranger"));

        assertTrue(post(admin, "/admin/player/ban", "xuid=main-1&reason=Hacking&withIdentifiers=1&withAlts=1")
                .headers().firstValue("Location").orElse("").contains("toastType=success"));
        assertEquals(3, count("SELECT COUNT(*) FROM bans WHERE xuid IN ('main-1','alt-1','alt-2') AND revoked_at IS NULL"));
        assertEquals(0, count("SELECT COUNT(*) FROM bans WHERE xuid='stranger'"));

        String changes = api("GET", "/api/server/bans/changes?since=1970-01-01T00:00:00Z", lobbyToken, null).body();
        assertTrue(changes.contains("\"type\":\"IP\",\"value\":\"10.0.0.7\"") || changes.contains("\"value\":\"10.0.0.7\",\"type\":\"IP\""), "IP target synced");

        // Neuer Account auf dem gebannten Gerät: Hinweis auf Bann-Umgehung
        presence("lobby", lobbyToken, "evader", "Evader", "10.5.5.5", "dev-77");
        assertTrue(get(admin, "/admin/player?xuid=evader").body().contains("Bann-Umgehung"));
    }

    @Test
    void banTemplatesEscalate() throws Exception {
        HttpClient admin = loggedInRoot();
        post(admin, "/admin/bans/templates/create", "name=Spam&reason=Spam+im+Chat&durations=24%2C+168%2C+0");
        long tpl = count("SELECT id FROM ban_templates WHERE name='Spam'");
        presence("lobby", lobbyToken, "spammer", "Spammer", "10.2.2.2", "dev-s");

        post(admin, "/admin/player/ban", "xuid=spammer&templateId=" + tpl);
        // Toleranz 1 min: Java rechnet ein paar Millisekunden vor der Datenbank
        assertEquals(0, count("SELECT ABS(TIMESTAMPDIFF(SECOND, created_at, expires_at) - 24*3600) DIV 60 FROM bans WHERE xuid='spammer'"),
                "expiry is 24 h after creation, no time zone shift");
        post(admin, "/admin/player/unban", "xuid=spammer");
        post(admin, "/admin/player/ban", "xuid=spammer&templateId=" + tpl + "&reason=wieder");
        assertEquals(0, count("SELECT ABS(TIMESTAMPDIFF(SECOND, created_at, expires_at) - 168*3600) DIV 60 FROM bans WHERE xuid='spammer' AND revoked_at IS NULL"));
        assertEquals(1, count("SELECT COUNT(*) FROM bans WHERE xuid='spammer' AND revoked_at IS NULL AND reason='Spam im Chat – wieder'"));
        post(admin, "/admin/player/unban", "xuid=spammer");
        post(admin, "/admin/player/ban", "xuid=spammer&templateId=" + tpl);
        assertEquals(1, count("SELECT COUNT(*) FROM bans WHERE xuid='spammer' AND revoked_at IS NULL AND expires_at IS NULL"), "third step is permanent");
        assertTrue(get(admin, "/admin/bans").body().contains("1 d → 7 d → permanent"));
    }

    @Test
    void warnMuteNoteReachServerAndTimeline() throws Exception {
        presence("lobby", lobbyToken, "chatty", "Chatty", "10.3.3.3", "dev-c");
        HttpClient admin = loggedInRoot();
        post(admin, "/admin/player/warn", "xuid=chatty&reason=Caps+Lock");
        post(admin, "/admin/player/mute", "xuid=chatty&reason=Spam&minutes=30");
        post(admin, "/admin/player/note", "xuid=chatty&note=Kennt+die+Regeln");

        String cmds = openCommands("lobby");
        assertTrue(cmds.contains("\"cmdType\":\"WARN\"") && cmds.contains("\"cmdType\":\"MUTE\""), cmds);
        assertTrue(api("GET", "/api/server/mutes/active", lobbyToken, null).body().contains("\"xuid\":\"chatty\""));

        String page = get(admin, "/admin/player?xuid=chatty").body();
        assertTrue(page.contains("Verwarnt") && page.contains("Caps Lock") && page.contains("Kennt die Regeln") && page.contains("Stummgeschaltet"));

        post(admin, "/admin/player/unmute", "xuid=chatty");
        assertFalse(api("GET", "/api/server/mutes/active", lobbyToken, null).body().contains("chatty"));
        assertTrue(openCommands("lobby").contains("\"cmdType\":\"UNMUTE\""));
    }

    @Test
    void scheduledBroadcastsRunAndRepeat() throws Exception {
        HttpClient admin = loggedInRoot();
        post(admin, "/admin/broadcasts/create", "target=city&message=Event+um+20+Uhr&startIso=2020-01-01T00:00:00Z&interval=60");
        post(admin, "/admin/broadcasts/create", "target=city&message=Einmalig&startIso=2020-01-01T00:00:00Z");
        assertTrue(ops.runDue() >= 2);
        String cmds = api("GET", "/api/server/commands/poll?serverKey=city&sinceId=0", SHARED, null).body();
        assertTrue(cmds.contains("Event um 20 Uhr") && cmds.contains("Einmalig"));
        assertEquals(1, count("SELECT COUNT(*) FROM scheduled_broadcasts WHERE message='Event um 20 Uhr' AND next_run_at > CURRENT_TIMESTAMP(3)"), "repeats in the future");
        assertEquals(0, count("SELECT COUNT(*) FROM scheduled_broadcasts WHERE message='Einmalig'"), "one-shot removed");
    }

    @Test
    void serverAlertsOpenAndResolve() throws Exception {
        try (Connection c = db.getConnection()) {
            c.createStatement().executeUpdate("INSERT INTO servers(server_key, server_token, last_seen_at) VALUES('quiet', '!revoked', CURRENT_TIMESTAMP(3) - INTERVAL 10 MINUTE)");
        }
        ops.checkAlerts();
        assertEquals(1, count("SELECT COUNT(*) FROM server_alerts WHERE server_key='quiet' AND kind='OFFLINE' AND resolved_at IS NULL"));
        assertTrue(get(loggedInRoot(), "/admin/servers").body().contains("meldet sich nicht"));
        try (Connection c = db.getConnection()) {
            c.createStatement().executeUpdate("UPDATE servers SET last_seen_at=CURRENT_TIMESTAMP(3) WHERE server_key='quiet'");
        }
        ops.checkAlerts();
        assertEquals(0, count("SELECT COUNT(*) FROM server_alerts WHERE server_key='quiet' AND resolved_at IS NULL"));
    }

    @Test
    void restartAndRefreshCommandsAreQueued() throws Exception {
        HttpClient admin = loggedInRoot();
        post(admin, "/admin/servers/command", "serverKey=city&cmd=SHUTDOWN");
        post(admin, "/admin/servers/command", "serverKey=city&cmd=REFRESH_BANS");
        assertTrue(post(admin, "/admin/servers/command", "serverKey=city&cmd=DROP").headers().firstValue("Location").orElse("").contains("toastType=error"));
        String cmds = api("GET", "/api/server/commands/poll?serverKey=city&sinceId=0", SHARED, null).body();
        assertTrue(cmds.contains("SHUTDOWN") && cmds.contains("REFRESH_BANS"));
    }

    @Test
    void twoFactorLoginRequiresCode() throws Exception {
        HttpClient root = loggedInRoot();
        post(root, "/admin/users/create", "username=tfa-user&password=tfa-password-1&roleId=" + roleId("admin"));
        HttpClient u = browser();
        post(u, "/admin/login", "username=tfa-user&password=tfa-password-1");
        assertEquals(200, post(u, "/admin/account/2fa/start", "").statusCode());
        String secret = usersRepo.totpPending("tfa-user");
        assertEquals(400, post(u, "/admin/account/2fa/confirm", "code=000000").statusCode());
        post(u, "/admin/account/2fa/confirm", "code=" + Totp.code(Totp.unbase32(secret), java.time.Instant.now().getEpochSecond() / 30));
        assertNotNull(usersRepo.totpSecret("tfa-user"));
        assertEquals(1, count("SELECT COUNT(*) FROM web_users WHERE username='tfa-user' AND totp_secret LIKE 'gcm1$%'"), "secret is encrypted at rest");

        HttpClient fresh = browser();
        assertEquals("/admin/login/2fa", post(fresh, "/admin/login", "username=tfa-user&password=tfa-password-1").headers().firstValue("Location").orElse(""));
        assertEquals(302, get(fresh, "/admin/players").statusCode(), "not logged in yet");
        assertEquals(400, post(fresh, "/admin/login/2fa", "code=123456").statusCode());
        HttpResponse<String> ok = post(fresh, "/admin/login/2fa", "code=" + Totp.code(Totp.unbase32(secret), java.time.Instant.now().getEpochSecond() / 30));
        assertEquals("/admin/players", ok.headers().firstValue("Location").orElse(""));
        assertEquals(200, get(fresh, "/admin/players").statusCode());
    }

    @Test
    void mandatoryTwoFactorLocksPanelUntilSetUp() throws Exception {
        HttpClient root = loggedInRoot();
        assertEquals(302, post(root, "/admin/users/create", "username=must-tfa&password=Kaffee-Mond-Treppe-42&roleId=" + roleId("admin")).statusCode());
        AppConfig cfg = new AppConfig(new AppConfig.Web("127.0.0.1", 0),
                new AppConfig.DbCfg(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, SHARED), new AppConfig.AdminCfg("TestNet", "", "", true, DATA_KEY), AppConfig.Features.DEFAULTS);
        ServerAuth sa = new ServerAuth(cfg.serverAuth(), db);
        HttpApiServer strict = start(cfg, sa, new ServersRepository(db, sa), usersRepo);
        String oldBase = base;
        base = "http://127.0.0.1:" + strict.port();
        try {
            HttpClient u = browser();
            assertEquals("/admin/players", post(u, "/admin/login", "username=must-tfa&password=Kaffee-Mond-Treppe-42").headers().firstValue("Location").orElse(""));
            HttpResponse<String> blocked = get(u, "/admin/players");
            assertEquals(302, blocked.statusCode());
            assertTrue(blocked.headers().firstValue("Location").orElse("").startsWith("/admin/account"));
            assertEquals(403, get(u, "/admin/api/live/players").statusCode());
            assertEquals(200, get(u, "/admin/account").statusCode());

            assertEquals(200, post(u, "/admin/account/2fa/start", "").statusCode());
            String secret = usersRepo.totpPending("must-tfa");
            post(u, "/admin/account/2fa/confirm", "code=" + Totp.code(Totp.unbase32(secret), java.time.Instant.now().getEpochSecond() / 30));
            assertEquals(200, get(u, "/admin/players").statusCode());
            assertEquals(400, post(u, "/admin/account/2fa/disable", "code=000000").statusCode(), "cannot be turned off");
        } finally {
            base = oldBase;
            strict.stop();
        }
    }

    @Test
    void wrongTwoFactorCodesLockTheAccountAcrossLogins() throws Exception {
        HttpClient root = loggedInRoot();
        post(root, "/admin/users/create", "username=guess-me&password=Kaffee-Mond-Treppe-42&roleId=" + roleId("admin"));
        HttpClient u = browser();
        post(u, "/admin/login", "username=guess-me&password=Kaffee-Mond-Treppe-42");
        post(u, "/admin/account/2fa/start", "");
        String secret = usersRepo.totpPending("guess-me");
        post(u, "/admin/account/2fa/confirm", "code=" + Totp.code(Totp.unbase32(secret), java.time.Instant.now().getEpochSecond() / 30));

        // Eigene Instanz: Fehlversuche zählen auch je IP und würden sonst andere Tests sperren
        AppConfig cfg = new AppConfig(new AppConfig.Web("127.0.0.1", 0),
                new AppConfig.DbCfg(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, SHARED), new AppConfig.AdminCfg("TestNet", "", "", false, DATA_KEY), AppConfig.Features.DEFAULTS);
        ServerAuth sa = new ServerAuth(cfg.serverAuth(), db);
        HttpApiServer other = start(cfg, sa, new ServersRepository(db, sa), usersRepo);
        String oldBase = base;
        base = "http://127.0.0.1:" + other.port();
        try {
            HttpClient a = browser();
            String loc = "";
            for (int round = 0; round < 3 && !loc.contains("throttled"); round++) {
                loc = post(a, "/admin/login", "username=guess-me&password=Kaffee-Mond-Treppe-42").headers().firstValue("Location").orElse("");
                for (int i = 0; i < 5 && loc.equals("/admin/login/2fa"); i++) post(a, "/admin/login/2fa", "code=000000");
            }
            assertEquals("/admin/login?err=throttled", loc, "re-entering the password does not reset code guessing");

            HttpClient legit = browser();
            assertEquals("/admin/login?err=throttled",
                    post(legit, "/admin/login", "username=guess-me&password=Kaffee-Mond-Treppe-42").headers().firstValue("Location").orElse(""));
        } finally {
            base = oldBase;
            other.stop();
        }
    }

    @Test
    void weakPasswordsAreRejected() throws Exception {
        HttpClient root = loggedInRoot();
        post(root, "/admin/users/create", "username=weak1&password=short-pw&roleId=" + roleId("supporter"));
        post(root, "/admin/users/create", "username=weak2&password=weak2-is-my-name&roleId=" + roleId("supporter"));
        assertEquals(0, count("SELECT COUNT(*) FROM web_users WHERE username IN ('weak1','weak2')"));
    }

    @Test
    void invalidServerTokensAreThrottled() throws Exception {
        // Eigene Instanz: die Sperre gilt je IP und würde sonst die anderen Tests treffen
        AppConfig cfg = new AppConfig(new AppConfig.Web("127.0.0.1", 0),
                new AppConfig.DbCfg(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()),
                new AppConfig.ServerAuthCfg(true, SHARED), new AppConfig.AdminCfg("TestNet", "", "", false, DATA_KEY), AppConfig.Features.DEFAULTS);
        ServerAuth sa = new ServerAuth(cfg.serverAuth(), db);
        HttpApiServer other = start(cfg, sa, new ServersRepository(db, sa), usersRepo);
        String oldBase = base;
        base = "http://127.0.0.1:" + other.port();
        try {
            int last = 0;
            for (int i = 0; i < 31; i++) last = api("GET", "/api/server/bans/changes?serverKey=lobby&since=0", "wrong-token-" + i, null).statusCode();
            assertEquals(429, last);
            assertEquals(429, api("GET", "/api/server/bans/changes?serverKey=lobby&since=0", lobbyToken, null).statusCode(), "blocked per IP");
        } finally {
            base = oldBase;
            other.stop();
        }
    }

    @Test
    void noPublicPagesExist() throws Exception {
        // Nur fürs Team: frühere öffentliche Pfade landen ohne Login beim Panel-Login
        for (String path : new String[]{"/appeal", "/appeal/status?code=AAAA-BBBB-CCCC", "/api/public/bans", "/api/public/leaderboard"}) {
            HttpResponse<String> r = get(browser(), path);
            assertEquals(302, r.statusCode(), path);
            assertEquals("/admin/players", r.headers().firstValue("Location").orElse(""), path);
        }
        assertEquals(0, count("SELECT COUNT(*) FROM web_permissions WHERE perm_key='bans.appeals'"));
    }

    @Test
    void identifiersOfInactivePlayersArePurged() throws Exception {
        presence("lobby", lobbyToken, "old-1", "Oldie", "10.7.7.7", "dev-o");
        try (Connection c = db.getConnection()) {
            c.createStatement().executeUpdate("UPDATE players SET last_seen_at=CURRENT_TIMESTAMP(3) - INTERVAL 200 DAY WHERE xuid='old-1'");
        }
        ops.purgeIdentifiers(90);
        assertEquals(1, count("SELECT COUNT(*) FROM players WHERE xuid='old-1' AND last_ip IS NULL AND last_hwid IS NULL"));
    }

    @Test
    void nameHistoryIsKept() throws Exception {
        presence("lobby", lobbyToken, "renamer", "FirstName", "10.8.8.8", "dev-r");
        presence("lobby", lobbyToken, "renamer", "SecondName", "10.8.8.8", "dev-r");
        String page = get(loggedInRoot(), "/admin/player?xuid=renamer").body();
        assertTrue(page.contains("Frühere Namen") && page.contains("FirstName"));
    }

    static long roleId(String key) throws Exception {
        return count("SELECT id FROM web_roles WHERE role_key='" + key + "'");
    }
}
