package org.backendbridge;

import org.backendbridge.repo.*;
import org.backendbridge.repo.ModerationRepository;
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
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:9.7").withDatabaseName("banbridge");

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
                new AppConfig.AdminCfg("TestNet", PasswordUtil.hashPbkdf2(ROOT_PW), "[BB] "),
                new AppConfig.Features("", true, true, 90)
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

    static ModerationRepository moderation;
    static OperationsRepository ops;
    static UsersRepository usersRepo;

    static HttpApiServer start(AppConfig cfg, ServerAuth serverAuth, ServersRepository servers, UsersRepository users) throws Exception {
        MetricsRepository metrics = new MetricsRepository(db);
        CommandsRepository commands = new CommandsRepository(db);
        AuditRepository audit = new AuditRepository(db);
        ModerationRepository mod = new ModerationRepository(db, commands, audit);
        AdminRepository admin = new AdminRepository(db, cfg.admin().serverName(), cfg.admin().broadcastPrefix(), users, metrics, mod);
        OperationsRepository o = new OperationsRepository(db, admin, audit);
        HttpApiServer s = new HttpApiServer(cfg, db, serverAuth, new AdminAuth(db),
                new StatsRepository(db), new BansRepository(db, 500), metrics, new PresenceRepository(db),
                commands, servers, admin, mod, new AppealsRepository(db, admin, audit), o, users);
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
                "/admin/audit", "/admin/account", "/admin/servers", "/admin/player?xuid=nobody", "/admin/appeals", "/admin/broadcasts"}) {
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
                new AppConfig.ServerAuthCfg(true, SHARED), new AppConfig.AdminCfg("TestNet", "", ""), AppConfig.Features.DEFAULTS);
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

    // ================================================================ Moderation und Betrieb

    static void presence(String server, String token, String xuid, String name, String ip, String hwid) throws Exception {
        assertEquals(200, api("POST", "/api/server/presence", token,
                "{\"serverKey\":\"%s\",\"players\":[{\"xuid\":\"%s\",\"name\":\"%s\",\"online\":true,\"ip\":\"%s\",\"hwid\":\"%s\"}]}"
                        .formatted(server, xuid, name, ip, hwid)).statusCode());
    }

    static String openCommands(String server) throws Exception {
        return api("GET", "/api/server/commands/poll?serverKey=" + server + "&sinceId=0", SHARED, null).body();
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
    void appealFlowFromPublicPageToUnban() throws Exception {
        presence("lobby", lobbyToken, "appealer", "Appealer", "10.4.4.4", "dev-a");
        HttpClient admin = loggedInRoot();
        post(admin, "/admin/player/ban", "xuid=appealer&reason=Verdacht");

        HttpClient player = browser();
        HttpResponse<String> tooShort = post(player, "/appeal", "player=Appealer&message=kurz");
        assertEquals(400, tooShort.statusCode());
        HttpResponse<String> ok = post(player, "/appeal", "player=appealer&message=" + "Ich+habe+nicht+gecheatet,+das+war+ein+Lag.");
        assertEquals(200, ok.statusCode());
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4}").matcher(ok.body());
        assertTrue(m.find(), "code shown");
        String code = m.group();
        assertEquals(400, post(player, "/appeal", "player=Appealer&message=Noch+ein+zweiter+Einspruch+bitte.").statusCode(), "only one open appeal");

        String list = get(admin, "/admin/appeals").body();
        assertTrue(list.contains("das war ein Lag"));
        long id = count("SELECT a.id FROM ban_appeals a JOIN bans b ON b.ban_id=a.ban_id WHERE b.xuid='appealer'");
        post(admin, "/admin/appeals/decide", "id=" + id + "&decision=accept&note=Okay");
        assertEquals(0, count("SELECT COUNT(*) FROM bans WHERE xuid='appealer' AND revoked_at IS NULL"));

        String status = get(player, "/appeal/status?code=" + code).body();
        assertTrue(status.contains("aufgehoben") && status.contains("Okay"));
        assertEquals(404, get(player, "/appeal/status?code=AAAA-BBBB-CCCC").statusCode());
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

        HttpClient fresh = browser();
        assertEquals("/admin/login/2fa", post(fresh, "/admin/login", "username=tfa-user&password=tfa-password-1").headers().firstValue("Location").orElse(""));
        assertEquals(302, get(fresh, "/admin/players").statusCode(), "not logged in yet");
        assertEquals(400, post(fresh, "/admin/login/2fa", "code=123456").statusCode());
        HttpResponse<String> ok = post(fresh, "/admin/login/2fa", "code=" + Totp.code(Totp.unbase32(secret), java.time.Instant.now().getEpochSecond() / 30));
        assertEquals("/admin/players", ok.headers().firstValue("Location").orElse(""));
        assertEquals(200, get(fresh, "/admin/players").statusCode());
    }

    @Test
    void publicApiShowsNoPersonalIdentifiers() throws Exception {
        presence("lobby", lobbyToken, "public-1", "PublicPlayer", "10.6.6.6", "dev-p");
        HttpClient admin = loggedInRoot();
        post(admin, "/admin/player/ban", "xuid=public-1&reason=Test&withIdentifiers=1");
        HttpResponse<String> bans = get(browser(), "/api/public/bans");
        assertEquals(200, bans.statusCode());
        assertEquals("*", bans.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertTrue(bans.body().contains("PublicPlayer"));
        assertFalse(bans.body().contains("public-1") || bans.body().contains("10.6.6.6") || bans.body().contains("dev-p"));
        assertTrue(get(browser(), "/api/public/leaderboard?by=kills&limit=5").body().contains("\"by\":\"kills\""));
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
