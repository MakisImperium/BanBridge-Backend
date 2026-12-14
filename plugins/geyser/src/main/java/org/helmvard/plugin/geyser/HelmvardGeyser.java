package org.helmvard.plugin.geyser;

import org.geysermc.event.subscribe.Subscribe;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.event.bedrock.SessionDisconnectEvent;
import org.geysermc.geyser.api.event.bedrock.SessionJoinEvent;
import org.geysermc.geyser.api.event.bedrock.SessionLoginEvent;
import org.geysermc.geyser.api.event.connection.ConnectionRequestEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserPostInitializeEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserShutdownEvent;
import org.geysermc.geyser.api.extension.Extension;
import org.helmvard.plugin.api.InventoryRequest;
import org.helmvard.plugin.core.HelmvardCore;
import org.helmvard.plugin.core.Logs;
import org.helmvard.plugin.core.Platform;
import org.helmvard.plugin.core.PlayerRef;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Geyser-Erweiterung: sieht nur Bedrock-Verbindungen. Sperrt gebannte Spieler beim Login (XUID) und
 * schon beim Verbindungsaufbau (IP), meldet Präsenz, Statistik und Metriken, stellt Nachrichten zu.
 * Die Geyser-API kann laufende Verbindungen nicht trennen und kennt weder Chat-Events noch Plugins:
 * Kicks, Mutes, Befehlssperren und Plugin-Steuerung übernimmt das Plugin auf dem Java-Server.
 */
public final class HelmvardGeyser implements Extension {

    private static final long TICK_MS = 50;

    private ScheduledExecutorService scheduler;
    private HelmvardCore core;
    private Logger log;
    private final Platform platform = new GeyserPlatform();

    @Subscribe
    public void onPostInitialize(GeyserPostInitializeEvent event) {
        log = Logs.bridge("Helmvard", logger()::info, logger()::warning);
        scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "Helmvard");
            t.setDaemon(true);
            return t;
        });
        core = new HelmvardCore(platform);
        try {
            core.start();
        } catch (Exception e) {
            logger().error("Helmvard could not start: " + e.getMessage());
            core = null;
        }
    }

    @Subscribe
    public void onShutdown(GeyserShutdownEvent event) {
        if (core != null) core.stop();
        if (scheduler != null) scheduler.shutdownNow();
    }

    /** IP-Banne greifen, bevor überhaupt eine Sitzung entsteht (ohne Begründung, die API kennt keine). */
    @Subscribe
    public void onConnectionRequest(ConnectionRequestEvent event) {
        if (core == null || event.inetSocketAddress() == null || event.inetSocketAddress().getAddress() == null) return;
        String ip = event.inetSocketAddress().getAddress().getHostAddress();
        if (core.loginDenied(new PlayerRef(null, null, ip, null, null, null)).isPresent()) event.setCancelled(true);
    }

    @Subscribe
    public void onLogin(SessionLoginEvent event) {
        if (core == null) return;
        core.loginDenied(ref(event.connection())).ifPresent(msg -> event.setCancelled(true, msg));
    }

    @Subscribe
    public void onJoin(SessionJoinEvent event) {
        if (core != null) core.onJoin(ref(event.connection()));
    }

    @Subscribe
    public void onDisconnect(SessionDisconnectEvent event) {
        if (core != null) core.onQuit(ref(event.connection()));
    }

    /** Plattform-Sicht für den Kern; eigene Klasse, weil Extension und Platform beide logger() haben. */
    private final class GeyserPlatform implements Platform {

        @Override public Logger logger() { return log; }
        @Override public boolean consoleColors() { return false; }
        @Override public Path dataFolder() { return HelmvardGeyser.this.dataFolder(); }

        @Override
        public List<PlayerRef> onlinePlayers() {
            List<PlayerRef> out = new ArrayList<>();
            for (GeyserConnection c : HelmvardGeyser.this.geyserApi().onlineConnections()) out.add(ref(c));
            return out;
        }

        @Override
        public void kick(PlayerRef p, String reason) {
            log.warning("Kick not supported on Geyser, the Java server plugin handles it: " + p.name());
        }

        @Override public void message(PlayerRef p, String text) { ((GeyserConnection) p.handle()).sendMessage(text); }
        @Override public void title(PlayerRef p, String title, String subtitle) { message(p, title + " " + subtitle); }
        @Override public void runSync(Runnable task) { task.run(); }
        @Override public void runLaterSync(Runnable task, long delayTicks) { scheduler.schedule(task, delayTicks * TICK_MS, TimeUnit.MILLISECONDS); }

        @Override
        public void repeat(Runnable task, long delayTicks, long periodTicks, boolean async) {
            scheduler.scheduleAtFixedRate(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    // ein Fehler darf die Wiederholung nicht beenden
                    log.warning("Task failed: " + t);
                }
            }, delayTicks * TICK_MS, periodTicks * TICK_MS, TimeUnit.MILLISECONDS);
        }

        @Override public void shutdown() { log.warning("SHUTDOWN is not supported on Geyser"); }
        @Override public int maxPlayers() { return -1; }
        @Override public Double tps() { return null; }
        @Override public boolean isKnownCommand(String label) { return false; }
        @Override public boolean sameCommand(String label, String other) { return false; }
        @Override public String softwareName() { return "Geyser"; }
        @Override public String softwareVersion() { return HelmvardGeyser.this.description().version(); }
        @Override public List<InventoryRequest.PluginEntry> plugins() { return List.of(); }
        @Override public Map<String, Boolean> pluginStates() { return Map.of(); }
        @Override public void setPluginEnabled(String name, boolean enabled) { }
        @Override public boolean supportsControls() { return false; }
    }

    private static PlayerRef ref(GeyserConnection c) {
        String xuid = c.xuid();
        return new PlayerRef(xuid == null || xuid.isBlank() ? null : xuid, c.bedrockUsername(), null, null, null, c);
    }
}
