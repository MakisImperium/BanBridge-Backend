package org.helmvard.plugin.core;

import org.helmvard.plugin.api.BanChangesResponse;
import org.helmvard.plugin.api.CommandsPollResponse.ServerCommand;
import org.helmvard.plugin.api.InventoryRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class HelmvardCoreTest {

    @TempDir Path dir;
    FakePlatform platform;
    HelmvardCore core;

    @BeforeEach
    void setUp() throws Exception {
        platform = new FakePlatform(dir);
        core = new HelmvardCore(platform);
        core.start();
    }

    private static BanChangesResponse ban(String xuid, String ip) {
        var targets = ip == null ? List.<BanChangesResponse.Target>of() : List.of(new BanChangesResponse.Target("IP", ip));
        return new BanChangesResponse(Instant.now().toString(), List.of(new BanChangesResponse.BanChange(
                "BAN_UPSERT", 7, xuid, "Cheating", Instant.now().toString(), null, null, Instant.now().toString(), targets)));
    }

    @Test
    void writesDefaultConfigOnFirstStart() {
        assertTrue(Files.exists(dir.resolve("config.yml")));
        assertEquals("survival-1", core.config().serverKey());
        assertEquals(10, core.config().bansPollSeconds());
    }

    @Test
    void newBanKicksOnlineTarget() {
        platform.online.add(new PlayerRef("123", "Steve", "9.9.9.9", "dev", "world", null));
        core.applyBanChanges(ban("123", null));
        assertEquals(List.of("123"), platform.kicked);
    }

    @Test
    void ipBanHitsPlayerWithoutHwid() {
        core.applyBanChanges(ban("999", "1.2.3.4"));
        var javaPlayer = new PlayerRef("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", "Notch", "1.2.3.4", null, "world", null);
        assertTrue(core.loginDenied(javaPlayer).isPresent());
        var other = new PlayerRef("069a79f4-44e9-4726-a5be-e5b0a8bd5d8c", "Other", "5.6.7.8", null, "world", null);
        assertTrue(core.loginDenied(other).isEmpty());
    }

    @Test
    void blockedViaNamespace() {
        core.applyControls(List.of(), List.of("home"));
        assertTrue(core.commandDenied("/essentials:home x", false).isPresent());
        assertTrue(core.commandDenied("/HOME", false).isPresent());
        assertTrue(core.commandDenied("/home", true).isEmpty(), "Konsole bleibt frei");
        assertTrue(core.commandDenied("/spawn", false).isEmpty());
    }

    @Test
    void blockedViaAlias() {
        platform.aliases.put("h", "home");
        core.applyControls(List.of(), List.of("home"));
        assertTrue(core.commandDenied("/h", false).isPresent());
    }

    @Test
    void banCommandBlockedForPlayersAndConsole() {
        assertTrue(core.commandDenied("/ban Steve", false).isPresent());
        assertTrue(core.commandDenied("ban Steve", true).isPresent());
        assertTrue(core.commandDenied("/banlist", false).isEmpty());
    }

    @Test
    void namespacedBanIsBlockedToo() {
        assertTrue(core.commandDenied("/minecraft:ban Steve", false).isPresent());
        assertTrue(core.commandDenied("bukkit:ban Steve", true).isPresent());
    }

    @Test
    void defaultConfigHasItsOwnResourceName() {
        // eine config.yml im Jar-Wurzelverzeichnis des Servers (z. B. Geyser) darf nicht greifen
        assertNotNull(CoreConfig.class.getResource(CoreConfig.DEFAULT_RESOURCE));
        assertEquals("/helmvard-default-config.yml", CoreConfig.DEFAULT_RESOURCE);
    }

    @Test
    void doubleSlashCommandsCanBeBlocked() {
        core.applyControls(List.of(), List.of("/set"));
        assertTrue(core.commandDenied("//set stone", false).isPresent(), "WorldEdit //set");
        assertTrue(core.commandDenied("/set", false).isEmpty(), "anderer Befehl");
    }

    @Test
    void syncLoopsStartRightAfterEnable() {
        // Bans, Präsenz, Metriken und Panel-Befehle wie früher sofort, nicht erst nach einer Periode
        assertEquals(4, platform.repeatDelays.stream().filter(d -> d <= 20).count(), platform.repeatDelays.toString());
    }

    @Test
    void activeMuteBlocksChat() {
        core.execute(new ServerCommand(1, "s", "MUTE", "{\"xuid\":\"123\",\"reason\":\"Spam\"}", null));
        var p = new PlayerRef("123", "Steve", null, null, null, null);
        assertTrue(core.chatDenied(p).orElseThrow().contains("Spam"));
        core.execute(new ServerCommand(2, "s", "UNMUTE", "{\"xuid\":\"123\"}", null));
        assertTrue(core.chatDenied(p).isEmpty());
    }

    @Test
    void expiredMuteLetsChatThrough() {
        String past = Instant.now().minusSeconds(60).toString();
        core.execute(new ServerCommand(1, "s", "MUTE", "{\"xuid\":\"123\",\"expiresAt\":\"" + past + "\"}", null));
        var p = new PlayerRef("123", "Steve", null, null, null, null);
        assertTrue(core.chatDenied(p).isEmpty());
        assertTrue(core.chatDenied(p).isEmpty(), "Mute wurde entfernt");
    }

    @Test
    void kickCommandReachesJavaPlayer() {
        platform.online.add(new PlayerRef("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b", "Notch", null, null, null, null));
        var out = core.execute(new ServerCommand(1, "s", "KICK", "{\"xuid\":\"069a79f4-44e9-4726-a5be-e5b0a8bd5d8b\"}", null));
        assertTrue(out.acknowledge());
        assertEquals(List.of("069a79f4-44e9-4726-a5be-e5b0a8bd5d8b"), platform.kicked);
    }

    @Test
    void controlsIgnoredWhenPlatformCannotApplyThem() {
        platform.controls = false;
        core.applyControls(List.of("Foo"), List.of("home"));
        assertTrue(core.commandDenied("/home", false).isEmpty());
        assertTrue(platform.pluginStates.isEmpty());
    }

    @Test
    void pluginsDisabledFromPanelComeBackOnlyIfPanelDisabledThem() {
        platform.plugins.put("Foo", true);
        platform.plugins.put("Bar", false);
        core.applyControls(List.of("Foo"), List.of());
        assertFalse(platform.plugins.get("Foo"));
        core.applyControls(List.of(), List.of());
        assertTrue(platform.plugins.get("Foo"), "vom Panel abgeschaltet → wieder an");
        assertFalse(platform.plugins.get("Bar"), "nie vom Panel abgeschaltet → bleibt aus");
    }

    @Test
    void commandAckOrder() {
        var cmds = new ArrayList<ServerCommand>();
        cmds.add(new ServerCommand(5, "s", "BROADCAST", "{}", null));
        cmds.add(new ServerCommand(3, "s", "BROADCAST", "{}", null));
        cmds.add(new ServerCommand(2, "s", "BROADCAST", "{}", null));
        cmds.add(null);
        assertEquals(List.of(3L, 5L), HelmvardCore.pending(cmds, 2).stream().map(ServerCommand::id).toList());
    }

    @Test
    void plainStripsColorCodes() {
        assertEquals("Helmvard ok", Text.plain("§8Helmvard §aok"));
    }

    /** Plattform ohne Server: führt alles sofort aus und merkt sich die Wirkungen. */
    static final class FakePlatform implements Platform {
        final Path dir;
        final List<PlayerRef> online = new ArrayList<>();
        final List<String> kicked = new ArrayList<>();
        final List<String> messages = java.util.Collections.synchronizedList(new ArrayList<>());
        final Map<String, String> aliases = new LinkedHashMap<>();
        final Map<String, Boolean> plugins = new LinkedHashMap<>();
        final List<String> pluginStates = new ArrayList<>();
        final List<Long> repeatDelays = new ArrayList<>();
        boolean controls = true;
        final java.util.concurrent.atomic.AtomicInteger shutdowns = new java.util.concurrent.atomic.AtomicInteger();

        FakePlatform(Path dir) { this.dir = dir; }

        public Logger logger() { return Logger.getLogger("test"); }
        public boolean consoleColors() { return false; }
        public Path dataFolder() { return dir; }
        public List<PlayerRef> onlinePlayers() { return online; }
        public void kick(PlayerRef p, String reason) { kicked.add(p.id()); }
        public void message(PlayerRef p, String text) { messages.add(p.id() + ":" + text); }
        public void title(PlayerRef p, String title, String subtitle) { messages.add(p.id() + ":" + title); }
        public void runSync(Runnable r) { r.run(); }
        public void runLaterSync(Runnable r, long ticks) { }
        public void repeat(Runnable r, long delayTicks, long periodTicks, boolean async) { repeatDelays.add(delayTicks); }
        public void shutdown() { shutdowns.incrementAndGet(); }
        public int maxPlayers() { return 20; }
        public Double tps() { return 20.0; }
        public boolean isKnownCommand(String label) { return true; }
        public boolean sameCommand(String label, String other) {
            return aliases.getOrDefault(label, label).equals(aliases.getOrDefault(other, other));
        }
        public String softwareName() { return "Fake"; }
        public String softwareVersion() { return "1"; }
        public List<InventoryRequest.PluginEntry> plugins() { return List.of(); }
        public Map<String, Boolean> pluginStates() { return plugins; }
        public void setPluginEnabled(String name, boolean enabled) { pluginStates.add(name); plugins.put(name, enabled); }
        public boolean supportsControls() { return controls; }
    }
}
