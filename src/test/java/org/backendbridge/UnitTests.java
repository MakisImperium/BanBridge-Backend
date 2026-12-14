package org.backendbridge;

import org.backendbridge.adminui.AdminUiUtil;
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
        Path f = Files.createTempFile("bb", ".yml");
        Files.writeString(f, """
                web: { bind: "127.0.0.1", port: 9000 }
                db: { jdbcUrl: "jdbc:mysql://yaml/db", username: "yaml", password: "yaml-pw" }
                serverAuth: { enabled: true, token: "yaml-token" }
                """);
        AppConfig cfg = AppConfig.load(f, Map.of("BB_DB_PASSWORD", "env-pw", "BB_WEB_PORT", "8123", "BB_SERVER_TOKEN", "env-token"));
        assertEquals("127.0.0.1", cfg.web().bind());
        assertEquals(8123, cfg.web().port());
        assertEquals("yaml", cfg.db().username());
        assertEquals("env-pw", cfg.db().password());
        assertEquals("env-token", cfg.serverAuth().token());
        assertEquals("MyServer", cfg.admin().serverName());
    }

    @Test
    void configWorksWithoutFileWhenEnvIsComplete() {
        AppConfig cfg = AppConfig.load(Path.of("does-not-exist.yml"), Map.of("BB_DB_URL", "jdbc:mysql://env/db"));
        assertEquals("jdbc:mysql://env/db", cfg.db().jdbcUrl());
    }

    @Test
    void configRejectsMissingDbUrlAndBadPort() {
        assertThrows(IllegalStateException.class, () -> AppConfig.load(Path.of("does-not-exist.yml"), Map.of()));
        assertThrows(IllegalStateException.class,
                () -> AppConfig.load(Path.of("does-not-exist.yml"), Map.of("BB_DB_URL", "jdbc:x", "BB_WEB_PORT", "abc")));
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
        var norm = org.backendbridge.repo.ModerationRepository.class.getDeclaredMethod("normalizeDurations", String.class);
        var step = org.backendbridge.repo.ModerationRepository.class.getDeclaredMethod("stepHours", String.class, int.class);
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
        Map<String, String> env = Map.of("BB_DB_URL", "jdbc:x");
        AppConfig cfg = AppConfig.load(Path.of("does-not-exist.yml"), env);
        assertEquals(AppConfig.Features.DEFAULTS, cfg.features());
        assertTrue(AppConfig.load(Path.of("does-not-exist.yml"), Map.of("BB_DB_URL", "jdbc:x", "BB_REQUIRE_2FA", "false"))
                .admin().require2fa(), "2FA cannot be switched off");
        assertThrows(IllegalStateException.class, () -> AppConfig.load(Path.of("does-not-exist.yml"),
                Map.of("BB_DB_URL", "jdbc:x", "BB_DISCORD_WEBHOOK", "https://evil.example/hook")));
        assertThrows(IllegalStateException.class, () -> AppConfig.load(Path.of("does-not-exist.yml"),
                Map.of("BB_DB_URL", "jdbc:x", "BB_IP_RETENTION_DAYS", "0")));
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
