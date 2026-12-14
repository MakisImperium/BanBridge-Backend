package org.helmvard;

import org.helmvard.adminui.AdminUiUtil;
import org.helmvard.repo.AnalyticsRepository;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests ohne Datenbank: Passwort-Hash, Tokens, Login-Sperre, Konfiguration, Eventbus, Escaping.
 */
class UnitTests {

    // ---------------------------------------------------------------- Migrationen

    /**
     * Veröffentlichte Migrationen dürfen sich nie ändern: Flyway prüft ihre Prüfsumme und startet sonst nicht
     * (so ist es bei der Umbenennung fast passiert). Änderungen gehören in eine neue Migration.
     */
    @Test
    void releasedMigrationsAreUnchanged() throws Exception {
        Map<String, String> released = Map.of(
                "V1__baseline", "0a0ed40f5125adb5040477f25547c4be0f8308b5c22ec476c06f34900658b1e4",
                "V2__sessions_and_server_tokens", "96c2fe3efa789f32d3c6caf132abd80b81d8cbb409ef1b6d30ea4ec664ac2eef",
                "V3__moderation_and_operations", "c16fd2fa980a19323c010be24d6719795590b9eb2add8d9d44b38d5294f33cb6",
                "V4__security_hardening", "ab9f4030124835f6fbd987b3e3dac75c401d3c1ea153eee4d119204511d70bf8",
                "V5__remove_public_appeals", "a18a5ef21fe34ff98292c165b5e13b9b670b9fcefde307648936c48771802b4f",
                "V6__analytics", "5a813a47ff7e82e69b774fb40cbba1d2a8bc9d4a3d673fa6f81f44a71e6910d7");
        for (var e : released.entrySet()) {
            try (var in = UnitTests.class.getResourceAsStream("/db/migration/" + e.getKey() + ".sql")) {
                assertNotNull(in, e.getKey());
                // Flyway ignoriert Zeilenenden, unter Windows liegen die Dateien mit CRLF vor
                byte[] lf = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("\r", "").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                String hex = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(lf));
                assertEquals(e.getValue(), hex, e.getKey() + " was changed after release, add a new migration instead");
            }
        }
    }

    // ---------------------------------------------------------------- Team

    @Test
    void minecraftColourCodesBecomeEscapedSpans() {
        String html = org.helmvard.adminui.McText.toHtml("§8[§b§lNet§8] §r<b>");
        assertTrue(html.contains("<span class=\"mc-8\">[</span>"));
        assertTrue(html.contains("<span class=\"mc-b mc-l\">Net</span>"), html);
        assertTrue(html.contains("&lt;b&gt;"), "player text is escaped");
        assertFalse(html.contains("style="), "CSP: no inline styles");
    }

    @Test
    void avatarsAreCroppedToSquarePngAndBombsRejected() throws Exception {
        var bos = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(300, 120, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", bos);
        var out = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(Avatars.normalize(bos.toByteArray())));
        assertEquals(256, out.getWidth());
        assertEquals(256, out.getHeight());

        var big = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(5000, 10, java.awt.image.BufferedImage.TYPE_BYTE_BINARY), "png", big);
        assertThrows(IllegalArgumentException.class, () -> Avatars.normalize(big.toByteArray()), "too many pixels");
        assertThrows(IllegalArgumentException.class, () -> Avatars.normalize("GIF89a-not-really".getBytes()));
    }

    @Test
    void starterPasswordsAreReadableAndPassThePolicy() {
        String pw = org.helmvard.repo.UsersRepository.generatePassword();
        assertTrue(pw.matches("[A-Za-z0-9]{4}(-[A-Za-z0-9]{4}){3}"), pw);
        assertFalse(pw.matches(".*[0O1lI].*"), "no ambiguous characters");
        assertDoesNotThrow(() -> PasswordUtil.checkNewPassword("someone", pw));
        assertNotEquals(pw, org.helmvard.repo.UsersRepository.generatePassword());
    }

    // ---------------------------------------------------------------- Analysen

    private static final java.time.ZoneId BERLIN = java.time.ZoneId.of("Europe/Berlin");

    private static AnalyticsRepository.Span span(String xuid, String from, String to) {
        return new AnalyticsRepository.Span(xuid, Instant.parse(from), Instant.parse(to));
    }

    @Test
    void heatmapCountsEachPlayerOncePerLocalHour() {
        Instant from = Instant.parse("2026-12-07T00:00:00Z"); // Montag
        double[][] h = AnalyticsRepository.heatmap(List.of(
                span("a", "2026-12-07T18:10:00Z", "2026-12-07T19:20:00Z"), // Berlin 19:10 bis 20:20
                span("a", "2026-12-07T19:30:00Z", "2026-12-07T19:40:00Z"), // gleiche Stunde, zählt nicht doppelt
                span("b", "2026-12-07T18:00:00Z", "2026-12-07T18:30:00Z")
        ), BERLIN, from, from.plus(Duration.ofDays(7)));
        assertEquals(2.0, h[0][19]);
        assertEquals(1.0, h[0][20]);
        assertEquals(0.0, h[0][18]);
        assertEquals(0.0, h[1][19]);
    }

    @Test
    void dailyValuesUseLocalDays() {
        java.time.LocalDate first = java.time.LocalDate.parse("2026-12-07");
        int[] active = AnalyticsRepository.dailyActive(List.of(span("a", "2026-12-07T22:30:00Z", "2026-12-07T23:30:00Z")), BERLIN, first, 3);
        assertArrayEquals(new int[]{1, 1, 0}, active, "23:30 to 00:30 local spans two days");
        int[] fresh = AnalyticsRepository.dailyCounts(List.of(Instant.parse("2026-12-07T23:30:00Z"), Instant.parse("2026-12-01T10:00:00Z")),
                BERLIN, first, 3);
        assertArrayEquals(new int[]{0, 1, 0}, fresh, "00:30 local is the next day; older entries ignored");
    }

    @Test
    void cohortsOnlyCountPlayersOldEnough() {
        Instant now = Instant.parse("2026-12-14T12:00:00Z");
        List<Instant[]> fl = List.of(
                new Instant[]{Instant.parse("2026-12-01T10:00:00Z"), Instant.parse("2026-12-09T10:00:00Z")},
                new Instant[]{Instant.parse("2026-12-02T10:00:00Z"), Instant.parse("2026-12-02T11:00:00Z")},
                new Instant[]{Instant.parse("2026-12-08T10:00:00Z"), Instant.parse("2026-12-08T11:00:00Z")});
        var c = AnalyticsRepository.cohorts(fl, BERLIN, now, java.time.LocalDate.parse("2026-11-30"), 2);
        assertEquals(java.time.LocalDate.parse("2026-12-07"), c.get(0).weekStart(), "newest week first");
        assertEquals(1, c.get(0).size());
        assertEquals(0.0, c.get(0).d1());
        assertNull(c.get(0).d7(), "too young for 7 days");
        assertEquals(2, c.get(1).size());
        assertEquals(50.0, c.get(1).d1());
        assertEquals(50.0, c.get(1).d7());
        assertNull(c.get(1).d30());
    }

    @Test
    void riskScoreExplainsItselfAndIsCapped() {
        Instant now = Instant.parse("2026-12-14T12:00:00Z");
        var r = AnalyticsRepository.risk(new AnalyticsRepository.RiskInput(1, 2, 1, 0, 2, 1, 0, 120, 20, now.minus(Duration.ofDays(30))), now);
        assertEquals(28 + 25 + 20 + 15 + 3, r.score());
        assertEquals("high", r.level());
        assertEquals(28, r.reasons().getFirst().points(), "strongest reason first");

        var evader = AnalyticsRepository.risk(new AnalyticsRepository.RiskInput(0, 0, 0, 0, 1, 1, 1, 0, 0, now.minus(Duration.ofDays(30))), now);
        assertEquals(40, evader.score(), "evasion replaces the weaker banned-alt reason");

        var worst = AnalyticsRepository.risk(new AnalyticsRepository.RiskInput(5, 9, 9, 9, 9, 0, 3, 500, 1, now), now);
        assertEquals(100, worst.score());

        var clean = AnalyticsRepository.risk(new AnalyticsRepository.RiskInput(0, 0, 0, 0, 0, 0, 0, 10, 10, now.minus(Duration.ofDays(30))), now);
        assertEquals(0, clean.score());
        assertEquals("low", clean.level());
        assertTrue(clean.reasons().isEmpty());
    }

    @Test
    void healthFindsPlayerThresholdAndDips() {
        List<AnalyticsRepository.MetricPoint> pts = new java.util.ArrayList<>();
        Instant t = Instant.parse("2026-12-10T12:00:00Z");
        for (int p = 0; p <= 40; p++) {
            for (int i = 0; i < 5; i++) {
                pts.add(new AnalyticsRepository.MetricPoint(t, p, p < 30 ? 19.8 : 14.0, 0.4, 2048, 4096));
                t = t.plusSeconds(15);
            }
        }
        var h = AnalyticsRepository.health(pts);
        assertEquals(30, h.threshold());
        assertFalse(h.lowEvenWhenEmpty());
        assertTrue(h.correlation() < -0.5, "strong negative link: " + h.correlation());
        assertEquals(1, h.dips().size());
        assertEquals("players", h.dips().getFirst().cause());

        var ram = AnalyticsRepository.health(List.of(
                new AnalyticsRepository.MetricPoint(t, 2, 12.0, 0.3, 3900, 4000),
                new AnalyticsRepository.MetricPoint(t.plusSeconds(15), 2, 11.0, 0.3, 3950, 4000),
                new AnalyticsRepository.MetricPoint(t.plusSeconds(30), 2, 12.5, 0.3, 3950, 4000)));
        assertTrue(ram.lowEvenWhenEmpty(), "low TPS with few players");
        assertEquals("ram", ram.dips().getFirst().cause());
    }

    // ---------------------------------------------------------------- Skins

    @Test
    void uppercaseUuidsAreNormalised() {
        assertEquals("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", PlayerIds.normalize("069A79F4-44E9-4726-A5BE-E5B0A8BD5D8B"));
        assertEquals("2535439361006376", PlayerIds.normalize("2535439361006376"));
        assertEquals("named-1", PlayerIds.normalize("named-1"), "anderes bleibt unverändert");
        assertNull(PlayerIds.normalize(null));
    }

    @Test
    void doubleSlashCommandsKeepOneSlash() {
        assertEquals("/set", org.helmvard.repo.ServerControlRepository.normalizeCommand("//Set"));
        assertEquals("ban", org.helmvard.repo.ServerControlRepository.normalizeCommand("/Ban "));
        assertNull(org.helmvard.repo.ServerControlRepository.normalizeCommand("///set"));
    }

    @Test
    void skinAcceptsCanonicalUuid() {
        assertTrue(SkinFetcher.isValidId("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b"));
        assertTrue(PlayerIds.isJava("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b"));
        assertFalse(PlayerIds.isJava("2535439361006376"));
        assertFalse(PlayerIds.isJava(null));
    }

    @Test
    void skinRejectsNonCanonicalUuid() {
        assertFalse(SkinFetcher.isValidId("069A79F4-44E9-4726-A5BE-E5B0A8BD5D8B"), "Großbuchstaben");
        assertFalse(SkinFetcher.isValidId("069a79f444e94726a5bee5b0a8bd5d8b"), "ohne Bindestriche");
        assertFalse(SkinFetcher.isValidId("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b/../x"));
        assertFalse(SkinFetcher.isValidId("069a79f4-44e9-4726-a5be-e5b0a8bd5d8"), "zu kurz");
    }

    @Test
    void skinFetcherOnlyAcceptsNumericXuidsAndRealPngs() {
        assertTrue(SkinFetcher.isValidId("2535439361006376"));
        assertFalse(SkinFetcher.isValidId("../uuid/x"));
        assertFalse(SkinFetcher.isValidId("123?size=1"));
        assertFalse(SkinFetcher.isValidId(""));
        assertFalse(SkinFetcher.isValidId(null));
        assertFalse(SkinFetcher.isValidId("12345678901234567890"));

        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0};
        assertTrue(SkinFetcher.isPng(png));
        assertFalse(SkinFetcher.isPng("<html>".getBytes()));
        assertFalse(SkinFetcher.isPng(new byte[1024 * 1024 + 1]));
    }

    // ---------------------------------------------------------------- Passwörter

    @Test
    void passwordHashVerifiesOnlyTheRightPassword() {
        String hash = PasswordUtil.hashPbkdf2("correct horse");
        assertTrue(hash.startsWith("pbkdf2$"));
        assertTrue(PasswordUtil.verifyPbkdf2("correct horse", hash));
        assertFalse(PasswordUtil.verifyPbkdf2("wrong", hash));
        assertFalse(PasswordUtil.verifyPbkdf2("correct horse", "garbage"));
        assertFalse(PasswordUtil.verifyPbkdf2("x", null));
        assertNotEquals(hash, PasswordUtil.hashPbkdf2("correct horse"), "salt must differ");
    }

    @Test
    void oldHashesNeedRehashNewOnesDoNot() {
        assertFalse(PasswordUtil.needsRehash(PasswordUtil.hashPbkdf2("correct horse battery")));
        assertTrue(PasswordUtil.needsRehash("pbkdf2$120000$AAAA$AAAA"));
        assertFalse(PasswordUtil.needsRehash("garbage"));
    }

    @Test
    void newPasswordRulesRejectWeakOnes() {
        assertThrows(IllegalArgumentException.class, () -> PasswordUtil.checkNewPassword("lea", "short-pw"));
        assertThrows(IllegalArgumentException.class, () -> PasswordUtil.checkNewPassword("lea.mod", "LEA.MOD-password"));
        assertThrows(IllegalArgumentException.class, () -> PasswordUtil.checkNewPassword("lea", "000000000000"));
        assertThrows(IllegalArgumentException.class, () -> PasswordUtil.checkNewPassword("lea", "abababababab"));
        assertDoesNotThrow(() -> PasswordUtil.checkNewPassword("lea", "Kaffee-Mond-Treppe-42"));
    }

    // ---------------------------------------------------------------- Verschlüsselung

    @Test
    void secretBoxEncryptsAndBindsToContext() {
        SecretBox box = SecretBox.fromBase64(java.util.Base64.getEncoder().encodeToString(new byte[32]));
        String sealed = box.seal("JBSWY3DPEHPK3PXP", "lea");
        assertTrue(sealed.startsWith(SecretBox.PREFIX));
        assertNotEquals(sealed, box.seal("JBSWY3DPEHPK3PXP", "lea"), "random IV");
        assertEquals("JBSWY3DPEHPK3PXP", box.open(sealed, "lea"));
        assertThrows(IllegalStateException.class, () -> box.open(sealed, "jonas"), "copied to another user");
        assertEquals("legacy-plain", box.open("legacy-plain", "lea"));
        assertThrows(IllegalStateException.class, () -> SecretBox.NONE.open(sealed, "lea"));
        assertThrows(IllegalStateException.class, () -> SecretBox.fromBase64("dG9vLXNob3J0"));
        assertEquals("plain", SecretBox.NONE.seal("plain", "lea"));
    }

    // ---------------------------------------------------------------- Server-Tokens

    private static ServerAuth auth(String shared) {
        return new ServerAuth(new AppConfig.ServerAuthCfg(true, shared), null);
    }

    @Test
    void sharedTokenMayActAsAnyServer() {
        ServerAuth a = auth("shared-secret");
        ServerAuth.Principal p = a.authenticateToken("shared-secret");
        assertNotNull(p);
        assertTrue(p.mayActAs("lobby"));
        assertTrue(p.mayActAs("citybuild"));
        assertNull(a.authenticateToken("shared-secret2"));
        assertNull(a.authenticateToken(""));
    }

    @Test
    void ownTokenIsBoundToItsServer() {
        ServerAuth a = auth("");
        a.setEntriesForTest(List.of(
                new String[]{"lobby", ServerAuth.HASH_PREFIX + ServerAuth.sha256Hex("tok-lobby")},
                new String[]{"legacy", "plain-token"},
                new String[]{"gone", ServerAuth.REVOKED}
        ));

        ServerAuth.Principal lobby = a.authenticateToken("tok-lobby");
        assertNotNull(lobby);
        assertTrue(lobby.mayActAs("lobby"));
        assertTrue(lobby.mayActAs(" lobby "));
        assertFalse(lobby.mayActAs("citybuild"), "a server token must not speak for another server");

        assertEquals("legacy", a.authenticateToken("plain-token").serverKey());
        assertNull(a.authenticateToken(ServerAuth.REVOKED), "revoked marker must not work as a token");
        assertNull(a.authenticateToken(ServerAuth.HASH_PREFIX + ServerAuth.sha256Hex("tok-lobby")), "the stored hash itself is no token");
    }

    @Test
    void templatePlaceholderIsNotAToken() {
        assertNull(auth("<SERVER_API_TOKEN>").authenticateToken("<SERVER_API_TOKEN>"));
    }

    // ---------------------------------------------------------------- Login-Sperre

    @Test
    void throttleBlocksAfterLimitAndForgetsAfterWindow() {
        AtomicLong now = new AtomicLong(1_000_000);
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
        LoginThrottle t = new LoginThrottle(3, Duration.ofMinutes(15), clock);

        for (int i = 0; i < 3; i++) {
            assertFalse(t.isBlocked("ip|root"));
            t.recordFailure("ip|root");
        }
        assertTrue(t.isBlocked("ip|root"));
        assertFalse(t.isBlocked("ip|other"), "keys are independent");

        now.addAndGet(Duration.ofMinutes(16).toMillis());
        assertFalse(t.isBlocked("ip|root"), "window has passed");

        t.recordFailure("ip|root");
        t.reset("ip|root");
        assertFalse(t.isBlocked("ip|root"));
        t.sweep();
    }

    // ---------------------------------------------------------------- Konfiguration

    @Test
    void environmentOverridesYaml() throws Exception {
        Path f = Files.createTempFile("hv", ".yml");
        Files.writeString(f, """
                web: { bind: "127.0.0.1", port: 9000 }
                db: { jdbcUrl: "jdbc:mysql://yaml/db", username: "yaml", password: "yaml-pw" }
                serverAuth: { enabled: true, token: "yaml-token" }
                """);
        AppConfig cfg = AppConfig.load(f, Map.of("HV_DB_PASSWORD", "env-pw", "HV_WEB_PORT", "8123", "HV_SERVER_TOKEN", "env-token"));
        assertEquals("127.0.0.1", cfg.web().bind());
        assertEquals(8123, cfg.web().port());
        assertEquals("yaml", cfg.db().username());
        assertEquals("env-pw", cfg.db().password());
        assertEquals("env-token", cfg.serverAuth().token());
        assertEquals("MyServer", cfg.admin().serverName());
    }

    @Test
    void configWorksWithoutFileWhenEnvIsComplete() {
        // alte BB_*-Variablen gelten weiter
        AppConfig cfg = AppConfig.load(Path.of("does-not-exist.yml"), Map.of("BB_DB_URL", "jdbc:mysql://env/db"));
        assertEquals("jdbc:mysql://env/db", cfg.db().jdbcUrl());
    }

    @Test
    void configRejectsMissingDbUrlAndBadPort() {
        assertThrows(IllegalStateException.class, () -> AppConfig.load(Path.of("does-not-exist.yml"), Map.of()));
        assertThrows(IllegalStateException.class,
                () -> AppConfig.load(Path.of("does-not-exist.yml"), Map.of("HV_DB_URL", "jdbc:x", "HV_WEB_PORT", "abc")));
    }

    // ---------------------------------------------------------------- Eventbus

    @Test
    void serverEventsReachOnlyTheAddressedServer() throws Exception {
        LiveBus.Subscriber lobby = LiveBus.subscribeServer("lobby");
        LiveBus.Subscriber city = LiveBus.subscribeServer("city");
        LiveBus.Subscriber admin = LiveBus.subscribe();
        try {
            LiveBus.publishToServer("lobby", "commands");
            assertEquals("commands", lobby.poll(100).event());
            assertNull(city.poll(50));
            assertNull(admin.poll(50), "admin browsers do not get server events");

            LiveBus.publishToAllServers("bans");
            assertEquals("bans", lobby.poll(100).event());
            assertEquals("bans", city.poll(100).event());

            LiveBus.publishInvalidate("players", " Bans ");
            assertEquals("{\"targets\":[\"players\",\"bans\"]}", admin.poll(100).dataJson());
            assertNull(lobby.poll(50));
            assertEquals(1, LiveBus.serverConnections("lobby"));
        } finally {
            LiveBus.unsubscribe(lobby);
            LiveBus.unsubscribe(city);
            LiveBus.unsubscribe(admin);
        }
        assertEquals(0, LiveBus.serverConnections("lobby"));
    }

    // ---------------------------------------------------------------- 2FA, Vorlagen, Discord

    @Test
    void totpMatchesRfc6238Vectors() {
        // RFC 6238 Anhang B, SHA-1, Schlüssel "12345678901234567890", letzte 6 Stellen
        byte[] key = "12345678901234567890".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertEquals("287082", Totp.code(key, 59 / 30));
        assertEquals("081804", Totp.code(key, 1111111109L / 30));
        assertEquals("005924", Totp.code(key, 1234567890L / 30));
        String b32 = Totp.base32(key);
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", b32);
        assertArrayEquals(key, Totp.unbase32(b32));
        assertTrue(Totp.verify(b32, "005924", 1234567890L));
        assertTrue(Totp.verify(b32, "005 924", 1234567890L + 30), "one step of clock drift is fine");
        assertFalse(Totp.verify(b32, "005924", 1234567890L + 120));
        assertFalse(Totp.verify(b32, "abc", 1234567890L));
        assertTrue(Totp.uri("BB Test", "root", b32).startsWith("otpauth://totp/BB%20Test:root?secret="));
    }

    @Test
    void templateDurationsAreNormalizedAndEscalate() throws Exception {
        var norm = org.helmvard.repo.ModerationRepository.class.getDeclaredMethod("normalizeDurations", String.class);
        var step = org.helmvard.repo.ModerationRepository.class.getDeclaredMethod("stepHours", String.class, int.class);
        norm.setAccessible(true);
        step.setAccessible(true);
        assertEquals("24,168,0", norm.invoke(null, " 24, 168 ,0 "));
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> norm.invoke(null, "a,b"));
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> norm.invoke(null, "-1"));
        assertEquals(24, step.invoke(null, "24,168,0", 0));
        assertEquals(168, step.invoke(null, "24,168,0", 1));
        assertNull(step.invoke(null, "24,168,0", 2), "0 = permanent");
        assertNull(step.invoke(null, "24,168,0", 9), "stays on the last step");
    }

    @Test
    void discordPayloadNeverPingsAnyone() {
        String p = Discord.payload("Bann: @everyone", "x".repeat(5000), Discord.RED);
        assertTrue(p.contains("\"allowed_mentions\":{\"parse\":[]}"));
        assertTrue(p.length() < 4400, "description is cut to Discord's limit");
    }

    @Test
    void featureConfigIsValidated() {
        Map<String, String> env = Map.of("HV_DB_URL", "jdbc:x");
        AppConfig cfg = AppConfig.load(Path.of("does-not-exist.yml"), env);
        assertEquals(AppConfig.Features.DEFAULTS, cfg.features());
        assertTrue(AppConfig.load(Path.of("does-not-exist.yml"), Map.of("HV_DB_URL", "jdbc:x", "HV_REQUIRE_2FA", "false"))
                .admin().require2fa(), "2FA cannot be switched off");
        assertThrows(IllegalStateException.class, () -> AppConfig.load(Path.of("does-not-exist.yml"),
                Map.of("HV_DB_URL", "jdbc:x", "HV_DISCORD_WEBHOOK", "https://evil.example/hook")));
        assertThrows(IllegalStateException.class, () -> AppConfig.load(Path.of("does-not-exist.yml"),
                Map.of("HV_DB_URL", "jdbc:x", "HV_IP_RETENTION_DAYS", "0")));
    }

    // ---------------------------------------------------------------- HTTP-Helfer und Escaping

    @Test
    void backParameterOnlyAllowsLocalPaths() {
        assertEquals("/admin/bans", HttpApiServer.safeBack("/admin/bans"));
        assertEquals("/admin/players", HttpApiServer.safeBack("https://evil.example"));
        assertEquals("/admin/players", HttpApiServer.safeBack("/\t/evil.example"));
        assertEquals("/admin/players", HttpApiServer.safeBack("/\n/evil.example"));
        assertEquals("/admin/players", HttpApiServer.safeBack("/x\\..\\evil.example"));
        assertEquals("/admin/players", HttpApiServer.safeBack("//evil.example"));
        assertEquals("/admin/players", HttpApiServer.safeBack("/\\evil.example"));
        assertEquals("/admin/players", HttpApiServer.safeBack(null));
    }

    @Test
    void formParsingDecodesAndKeepsFirstValue() {
        Map<String, String> f = HttpApiServer.parseForm("a=1&b=hello+world&c=%C3%A4&a=2&empty");
        assertEquals("1", f.get("a"));
        assertEquals("hello world", f.get("b"));
        assertEquals("ä", f.get("c"));
        assertEquals("", f.get("empty"));
    }

    @Test
    void forwardedForIsTrustedOnlyFromLocalProxy() throws Exception {
        var local = java.net.InetAddress.getByName("127.0.0.1");
        var remote = java.net.InetAddress.getByName("203.0.113.9");
        assertEquals("198.51.100.7", AdminAuth.clientIp(local, "1.2.3.4, 198.51.100.7"));
        assertEquals("203.0.113.9", AdminAuth.clientIp(remote, "198.51.100.7"));
        assertEquals("127.0.0.1", AdminAuth.clientIp(local, null));
        assertEquals("unknown", AdminAuth.clientIp(null, "1.2.3.4"));
    }

    @Test
    void htmlEscapingCoversAttributesAndText() {
        assertEquals("&lt;script&gt;&quot;x&quot; &#39;y&#39; &amp;", AdminUiUtil.esc("<script>\"x\" 'y' &"));
        assertEquals("", AdminUiUtil.esc(null));
        assertEquals("MS", AdminUiUtil.initials("max_steve"));
        assertEquals("R", AdminUiUtil.initials("root"));
    }
}
