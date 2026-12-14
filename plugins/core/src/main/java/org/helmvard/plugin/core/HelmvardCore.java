package org.helmvard.plugin.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.helmvard.plugin.api.BackendClient;
import org.helmvard.plugin.api.BanChangesResponse;
import org.helmvard.plugin.api.CommandsPollResponse;
import org.helmvard.plugin.api.ControlsResponse;
import org.helmvard.plugin.api.InventoryRequest;
import org.helmvard.plugin.api.PresenceRequest;
import org.helmvard.plugin.api.ServerMetricsRequest;
import org.helmvard.plugin.api.StatsBatchRequest;
import org.helmvard.plugin.bans.BanCache;
import org.helmvard.plugin.bans.BanEntry;
import org.helmvard.plugin.stats.BandwidthMeter;
import org.helmvard.plugin.stats.LinuxBandwidthMeter;
import org.helmvard.plugin.stats.OshiBandwidthMeter;
import org.helmvard.plugin.stats.StatsAccumulator;
import org.helmvard.plugin.stats.UsageCounter;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.helmvard.plugin.core.Text.*;

/**
 * Plattformneutrale Logik von Helmvard: Bann-Abgleich, Mutes, Präsenz, Statistik, Metriken,
 * Befehle aus dem Panel und Serververwaltung. Die Adapter rufen die {@code on…}/{@code …Denied}-Methoden aus ihren Events.
 */
public final class HelmvardCore {

    /** Auch Befehle mit eigenem Schrägstrich wie WorldEdits //set (Label "/set"); höchstens 64 Zeichen wie im Panel. */
    private static final Pattern COMMAND_LABEL = Pattern.compile("[a-z0-9][a-z0-9:_\\-]{0,63}|/[a-z0-9][a-z0-9:_\\-]{0,62}");
    private static final int TICKS = 20;

    private final Platform platform;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UsageCounter usage = new UsageCounter();

    /** Im Panel gesperrte Befehle (klein, ohne Schrägstrich). Gilt für Spieler, die Konsole bleibt frei. */
    private final Set<String> blockedCommands = ConcurrentHashMap.newKeySet();
    /** Plugins, die Helmvard selbst abgeschaltet hat; nur diese schaltet es auch wieder ein. */
    private final Set<String> panelDisabled = ConcurrentHashMap.newKeySet();
    /** Aktive Mutes je Spieler-ID; Quelle ist /api/server/mutes/active, dazu MUTE/UNMUTE-Befehle. */
    private final Map<String, BackendClient.Mute> mutes = new ConcurrentHashMap<>();

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean warnedMissingServerKey = new AtomicBoolean(false);
    private final AtomicBoolean commandsProcessing = new AtomicBoolean(false);
    /** Nur nach erfolgreichem ACK weiterschieben, damit kein Befehl verloren geht. */
    private final AtomicLong commandsSinceId = new AtomicLong(0);

    private CoreConfig config;
    private BackendClient backend;
    private volatile BanCache banCache;
    private Path banCachePath;
    private StatsAccumulator stats;
    private BandwidthMeter bandwidthMeter;

    public HelmvardCore(Platform platform) {
        this.platform = platform;
    }

    public CoreConfig config() {
        return config;
    }

    // ----------------------------------------------------------------- Lifecycle

    public void start() throws IOException {
        migrateOldDataFolder();
        config = CoreConfig.load(platform.dataFolder());
        String baseUrl = config.baseUrl();

        backend = new BackendClient(baseUrl, config.serverKey(), config.serverToken(), Duration.ofSeconds(10),
                config.httpMaxAttempts(), config.httpBaseBackoffMillis(), config.httpMaxBackoffMillis());
        banCachePath = platform.dataFolder().resolve(config.bansFile());
        banCache = new BanCache(banCachePath, platform.logger());
        banCache.loadFromDisk();
        stats = new StatsAccumulator(platform.logger());

        bandwidthMeter = createBandwidthMeter();
        if (bandwidthMeter == null) {
            logInfo("Metrics", "Bandwidth meter disabled. " + INFO + "rxKbps/txKbps will be " + ACCENT + "null" + INFO + ".");
        } else {
            logOk("Metrics", "Bandwidth meter enabled: " + ACCENT + bandwidthMeter.getClass().getSimpleName());
        }

        if (baseUrl != null && (baseUrl.contains("127.0.0.1") || baseUrl.contains("localhost"))) {
            logWarn("Config", "api.baseUrl points to localhost " + DIM + "(" + baseUrl + ")" + WARN + ". "
                    + INFO + "If the backend runs on another machine, set it to " + ACCENT + "http://<BACKEND_HOST>:<PORT>");
        }

        backend.healthCheckAsync(resOpt -> {
            if (resOpt.isEmpty()) {
                logErr("Backend", "Health check " + ERR + "FAILED" + INFO + ". baseUrl=" + ACCENT + inline(baseUrl));
                return;
            }
            BackendClient.HealthResponse res = resOpt.get();
            String db = (res.dbOk() == null) ? (WARN + "unknown") : (res.dbOk() ? (OK + "OK") : (ERR + "FAIL"));
            logOk("Backend", "Reachable. status=" + ACCENT + res.status()
                    + OK + " serverTime=" + ACCENT + res.serverTime() + OK + " db=" + db);
        });

        refreshMutes();

        // 0) Inventar: Plugins und Befehle melden, gewünschten Zustand übernehmen (Haupt-Thread)
        if (platform.supportsControls()) platform.repeat(this::syncInventory, 5 * TICKS, 5 * 60 * TICKS, false);
        // 1) Bann-Änderungen (+ Mutes, damit sie auch nach Serverwechsel gelten); 1, 2, 5, 6 starten sofort
        platform.repeat(this::pollBans, 1, config.bansPollSeconds() * TICKS, true);
        // 2) Präsenz
        platform.repeat(this::pushPresence, 1, config.presenceSeconds() * TICKS, true);
        // 3) Spielzeit, im Haupt-Thread wegen Welt-Zugriff
        platform.repeat(this::tickPlaytime, 60 * TICKS, 60 * TICKS, false);
        // 4) Statistik
        platform.repeat(this::flushStats, config.statsFlushSeconds() * TICKS, config.statsFlushSeconds() * TICKS, true);
        // 5) Metriken
        platform.repeat(this::pushMetrics, 1, config.metricsSeconds() * TICKS, true);
        // 6) Befehle aus dem Panel
        platform.repeat(this::pollCommands, 1, config.commandsPollSeconds() * TICKS, true);

        logOk("Startup", "Enabled. backend=" + ACCENT + inline(baseUrl) + OK + " serverKey=" + ACCENT + inline(config.serverKey()));
    }

    public void stop() {
        shuttingDown.set(true);
        try {
            if (backend != null) backend.postPresenceAsync(new PresenceRequest(config.key(), true, List.of()), ok -> { });
        } catch (Throwable ignored) {
            // beim Herunterfahren egal
        }
        try {
            if (banCache != null) banCache.saveToDiskAtomic();
        } catch (Throwable ignored) {
            // beim Herunterfahren egal
        }
        logInfo("Shutdown", "Disabled.");
    }

    // ----------------------------------------------------------------- Events der Adapter

    /** Kick-Text, wenn der Spieler gebannt ist (XUID/UUID, IP oder Gerät). */
    public Optional<String> loginDenied(PlayerRef p) {
        Optional<BanEntry> ban = banCache.findActiveBan(p.id(), p.ip(), p.hwid());
        if (ban.isEmpty()) return Optional.empty();
        logWarn("Ban", "Login blocked " + DIM + "→ " + WARN + "player=" + ACCENT + p.name() + WARN
                + ", id=" + ACCENT + p.id() + WARN + ", banId=" + ACCENT + ban.get().banId());
        return Optional.of(banCache.buildKickMessage(ban.get()));
    }

    /** Text an den Spieler, wenn er stumm geschaltet ist; abgelaufene Mutes werden dabei entfernt. */
    public Optional<String> chatDenied(PlayerRef p) {
        String id = p.id();
        BackendClient.Mute m = id == null ? null : mutes.get(id);
        if (m == null) return Optional.empty();
        if (isExpired(m.expiresAt())) {
            mutes.remove(id, m);
            return Optional.empty();
        }
        return Optional.of(PREFIX + ERR + "You are muted." + INFO + " Reason: " + ACCENT + inline(m.reason())
                + (m.expiresAt() == null ? "" : INFO + " Until: " + ACCENT + m.expiresAt()));
    }

    /**
     * Prüft eine Befehlszeile ("/home x" vom Spieler, "ban x" von der Konsole). Liefert die Antwort an den Absender,
     * wenn der Befehl blockiert ist. Bannen geht nur übers Panel; gesperrte Befehle gelten nur für Spieler.
     */
    public Optional<String> commandDenied(String line, boolean console) {
        if (line == null || line.isBlank()) return Optional.empty();
        String trimmed = line.trim();
        String withSlash = trimmed.startsWith("/") ? trimmed : "/" + trimmed;
        String label = commandLabel(withSlash);
        if (label == null) return Optional.empty();

        // auch /minecraft:ban, /bukkit:ban und Aliase, sonst landet der Bann am Panel vorbei in banned-players.json
        String base = label.substring(label.indexOf(':') + 1);
        if (base.equals("ban") || platform.sameCommand(label, "ban")) {
            logWarn("Commands", "Blocked ban " + DIM + "→ " + WARN + (console ? "console" : "player")
                    + ", cmd=" + ACCENT + inline(trimmed));
            return Optional.of(PREFIX + ERR + "Banning is disabled. " + INFO + "Please use the " + ACCENT + "website" + INFO + ".");
        }
        if (console) return Optional.empty();
        if (isBlocked(label)) return Optional.of(PREFIX + ERR + "This command is disabled on this server.");
        // nur echte Befehle zählen, keine Tippfehler oder Chat mit Schrägstrich
        if (platform.isKnownCommand(label)) usage.addCommand(label);
        return Optional.empty();
    }

    public void onJoin(PlayerRef p) {
        if (p.id() != null) stats.markOnline(p.id(), p.name());
    }

    public void onQuit(PlayerRef p) {
        if (p.id() != null) stats.markOffline(p.id());
    }

    public void onDeath(PlayerRef victim, PlayerRef killer) {
        if (victim != null && victim.id() != null) stats.addDeathDelta(victim.id(), victim.name(), 1);
        if (killer != null && killer.id() != null) stats.addKillDelta(killer.id(), killer.name(), 1);
    }

    // ----------------------------------------------------------------- Bans

    private void pollBans() {
        if (shuttingDown.get()) return;
        refreshMutes();
        backend.fetchBanChangesAsync(banCache.getSinceCursor(), result -> result.ifPresent(this::applyBanChanges));
    }

    /** Übernimmt Änderungen und kickt neu gebannte Spieler, die gerade online sind. */
    void applyBanChanges(BanChangesResponse changes) {
        BanCache.ApplyResult apply = banCache.applyChanges(changes);
        if (!apply.changed()) return;
        banCache.saveToDiskAtomic();
        if (apply.newlyBanned() == null) return;

        for (BanEntry b : apply.newlyBanned()) {
            if (b == null) continue;
            logWarn("BanSync", "NEW BAN " + DIM + "→ " + WARN + "banId=" + ACCENT + b.banId() + WARN
                    + ", id=" + ACCENT + b.xuid() + WARN + ", reason=" + ACCENT + inline(b.reason()) + WARN
                    + ", expiresAt=" + ACCENT + b.expiresAt());
            String kickMessage = banCache.buildKickMessage(b);
            platform.runSync(() -> {
                for (PlayerRef p : platform.onlinePlayers()) {
                    boolean hit = b.xuid() != null && b.xuid().equals(p.id());
                    if (hit || b.matchesTarget(p.ip(), p.hwid())) platform.kick(p, kickMessage);
                }
            });
        }
    }

    /** Ersetzt die Mute-Liste durch den Stand des Backends; bei Fehler bleibt die alte Liste. */
    private void refreshMutes() {
        backend.fetchActiveMutesAsync(res -> {
            if (res.isEmpty() || res.get().mutes() == null) return;
            Map<String, BackendClient.Mute> fresh = new HashMap<>();
            for (BackendClient.Mute m : res.get().mutes()) {
                if (m != null && m.xuid() != null) fresh.put(m.xuid(), m);
            }
            mutes.keySet().retainAll(fresh.keySet());
            mutes.putAll(fresh);
        });
    }

    private void resetBanCache() {
        try {
            Files.deleteIfExists(banCachePath);
        } catch (Throwable t) {
            logWarn("BanCache", "Failed to delete cache file: " + inline(t.getMessage()));
        }
        try {
            BanCache fresh = new BanCache(banCachePath, platform.logger());
            fresh.loadFromDisk();
            banCache = fresh;
        } catch (Throwable t) {
            logWarn("BanCache", "Failed to re-init: " + inline(t.getMessage()));
        }
    }

    // ----------------------------------------------------------------- Präsenz, Statistik, Metriken

    private void pushPresence() {
        if (shuttingDown.get()) return;
        var players = new ArrayList<PresenceRequest.PlayerPresence>();
        for (PlayerRef p : platform.onlinePlayers()) {
            if (p.id() != null) players.add(new PresenceRequest.PlayerPresence(p.id(), p.name(), true, p.ip(), p.hwid()));
        }
        backend.postPresenceAsync(new PresenceRequest(config.key(), true, players), ok -> {
            if (!ok) logWarn("Presence", "POST /api/server/presence failed " + DIM + "→ " + WARN
                    + "serverKey=" + ACCENT + inline(config.key()) + WARN + ", players=" + ACCENT + players.size());
        });
    }

    private void tickPlaytime() {
        if (shuttingDown.get()) return;
        for (PlayerRef p : platform.onlinePlayers()) {
            if (p.id() != null) stats.addPlaytimeDelta(p.id(), p.name(), 60);
            if (p.world() != null) usage.addWorld(p.world(), 60);
        }
    }

    private void flushStats() {
        if (shuttingDown.get()) return;
        var players = stats.drainBatch().players();
        String sk = config.key();
        // ohne serverKey lehnt das Backend Nutzungszahlen ab, dann nur Spielerwerte schicken
        var worlds = sk.isEmpty() ? List.<StatsBatchRequest.WorldTime>of() : usage.drainWorlds();
        var commands = sk.isEmpty() ? List.<StatsBatchRequest.CommandUse>of() : usage.drainCommands();
        if ((players == null || players.isEmpty()) && worlds.isEmpty() && commands.isEmpty()) return;

        StatsBatchRequest batch = new StatsBatchRequest(sk.isEmpty() ? null : sk, players == null ? List.of() : players, worlds, commands);
        backend.postStatsBatchAsync(batch, ok -> {
            if (!ok) {
                logWarn("Stats", "Flush failed; " + INFO + "will retry later.");
                stats.requeue(batch);
                usage.requeue(batch);
            }
        });
    }

    private void pushMetrics() {
        if (shuttingDown.get()) return;
        if (config.key().isEmpty()) {
            if (warnedMissingServerKey.compareAndSet(false, true)) {
                logErr("Metrics", "Disabled: " + ERR + "api.serverKey is missing/empty" + INFO + " (must be set and unique per instance).");
            }
            return;
        }
        ServerMetricsRequest metrics = collectMetrics();
        backend.postMetricsAsync(metrics, result -> {
            if (result != null && result.ok()) return;
            String sc = (result == null || result.statusCode() == null) ? "n/a" : result.statusCode().toString();
            logWarn("Metrics", "POST /api/server/metrics failed " + DIM + "→ " + WARN + "status=" + ACCENT + sc);
        });
    }

    private ServerMetricsRequest collectMetrics() {
        Runtime rt = Runtime.getRuntime();
        Integer ramUsedMb = mb(rt.totalMemory() - rt.freeMemory(), false);
        Integer ramMaxMb = mb(rt.maxMemory(), true);
        int max = platform.maxPlayers();

        Double cpuLoad = null;
        try {
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                cpuLoad = clampOrNull(os.getCpuLoad(), 1.2);
            }
        } catch (Throwable ignored) {
            // ohne CPU-Wert weiter
        }

        Double tps = null;
        try {
            Double t = platform.tps();
            if (t != null) tps = clampOrNull(t, 25.0);
        } catch (Throwable ignored) {
            // ohne TPS weiter
        }

        Double rx = null, tx = null;
        try {
            if (bandwidthMeter != null) {
                BandwidthMeter.Result r = bandwidthMeter.sampleKbps();
                rx = kbps(r.rxKbps());
                tx = kbps(r.txKbps());
            }
        } catch (Throwable ignored) {
            // ohne Bandbreite weiter
        }

        return new ServerMetricsRequest(config.key(), ramUsedMb, ramMaxMb, cpuLoad,
                Math.max(0, platform.playerCount()), max >= 0 ? max : null, tps, rx, tx);
    }

    private BandwidthMeter createBandwidthMeter() {
        try {
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
                return new LinuxBandwidthMeter(config.netInterface());
            }
            return new OshiBandwidthMeter();
        } catch (Throwable t) {
            logWarn("Metrics", "Bandwidth meter init failed: " + inline(t.getMessage()));
            return null;
        }
    }

    // ----------------------------------------------------------------- Befehle aus dem Panel

    void pollCommands() {
        if (shuttingDown.get()) return;
        if (!commandsProcessing.compareAndSet(false, true)) return;

        backend.pollCommandsAsync(Long.toString(commandsSinceId.get()), resOpt -> {
            List<CommandsPollResponse.ServerCommand> commands = resOpt.isEmpty() ? List.of()
                    : pending(resOpt.get().commands(), commandsSinceId.get());
            if (commands.isEmpty()) {
                commandsProcessing.set(false);
                return;
            }
            platform.runSync(() -> processSequentially(commands, 0));
        });
    }

    /** Noch nicht bestätigte Befehle in ID-Reihenfolge. */
    static List<CommandsPollResponse.ServerCommand> pending(List<CommandsPollResponse.ServerCommand> incoming, long sinceId) {
        if (incoming == null) return List.of();
        return incoming.stream()
                .filter(c -> c != null && c.id() > sinceId)
                .sorted(Comparator.comparingLong(CommandsPollResponse.ServerCommand::id))
                .toList();
    }

    private void processSequentially(List<CommandsPollResponse.ServerCommand> commands, int index) {
        if (shuttingDown.get() || index >= commands.size()) {
            commandsProcessing.set(false);
            return;
        }
        CommandsPollResponse.ServerCommand cmd = commands.get(index);
        long id = cmd.id();
        String type = normalizeType(cmd.cmdType());
        logInfo("Commands", "Received command " + DIM + "→ " + INFO + "id=" + ACCENT + id + INFO + ", type=" + ACCENT + inline(type));

        Outcome outcome = execute(cmd);
        if (!outcome.acknowledge()) {
            logWarn("Commands", "Command not acknowledged " + DIM + "→ " + WARN + "id=" + ACCENT + id + WARN
                    + ", reason=" + ACCENT + inline(outcome.logMessage()));
            commandsProcessing.set(false);
            return;
        }

        backend.ackCommandAsync(id, ok -> {
            if (!ok) {
                logWarn("Commands", "ACK failed " + DIM + "→ " + WARN + "id=" + ACCENT + id + WARN + " (" + INFO + "will retry next poll" + WARN + ")");
                commandsProcessing.set(false);
                return;
            }
            commandsSinceId.updateAndGet(prev -> Math.max(prev, id));
            logOk("Commands", "ACK successful " + DIM + "→ " + OK + "id=" + ACCENT + id + OK + ", type=" + ACCENT + inline(type));

            if (outcome.shutdownAfterAck()) {
                logWarn("Commands", "Executing shutdown after ACK " + DIM + "→ " + WARN + "id=" + ACCENT + id);
                platform.runSync(platform::shutdown);
                commandsProcessing.set(false);
                return;
            }
            platform.runSync(() -> processSequentially(commands, index + 1));
        });
    }

    /** Führt einen Panel-Befehl aus; läuft im Haupt-Thread. Fehler werden bestätigt, damit nichts hängen bleibt. */
    Outcome execute(CommandsPollResponse.ServerCommand cmd) {
        if (cmd == null) return Outcome.ack("command was null");
        String type = normalizeType(cmd.cmdType());
        long id = cmd.id();
        try {
            JsonNode payload = parsePayload(type, id, cmd.payloadJson());
            return switch (type) {
                case "SHUTDOWN" -> Outcome.ackShutdown("shutdown scheduled after ACK");
                case "REFRESH_BANS" -> {
                    resetBanCache();
                    yield Outcome.ack("ban cache reset");
                }
                case "KICK" -> withTarget(payload, t -> {
                    String reason = field(payload, "reason");
                    platform.kick(t, reason == null ? "You were kicked by the backend." : reason);
                });
                case "MESSAGE" -> {
                    String message = field(payload, "message");
                    if (message == null) yield Outcome.ack("missing message");
                    yield withTarget(payload, t -> platform.message(t, message));
                }
                case "BROADCAST" -> {
                    String message = field(payload, "message");
                    if (message == null) yield Outcome.ack("missing message");
                    platform.onlinePlayers().forEach(p -> platform.message(p, message));
                    yield Outcome.ack("broadcast executed");
                }
                case "WARN" -> withTarget(payload, t -> {
                    String reason = inline(field(payload, "reason"));
                    platform.title(t, ERR + "Warning", INFO + reason);
                    platform.message(t, PREFIX + ERR + "You have been warned. " + INFO + "Reason: " + ACCENT + reason);
                });
                case "MUTE", "UNMUTE" -> mute(payload, type.equals("MUTE"));
                case "APPLY_CONTROLS" -> {
                    if (payload == null) yield Outcome.ack("invalid APPLY_CONTROLS payload");
                    ControlsResponse c = objectMapper.treeToValue(payload, ControlsResponse.class);
                    applyControls(c.disabledPlugins(), c.blockedCommands());
                    if (platform.supportsControls()) platform.runLaterSync(this::syncInventory, TICKS);
                    yield Outcome.ack("controls applied");
                }
                default -> {
                    logWarn("Commands", "Unknown command type " + DIM + "→ " + WARN + "id=" + ACCENT + id + WARN + ", type=" + ACCENT + inline(type));
                    yield Outcome.ack("unknown command type ignored");
                }
            };
        } catch (Throwable t) {
            logErr("Commands", "Execution error " + DIM + "→ " + ERR + "id=" + ACCENT + id + ERR + ", type=" + ACCENT + inline(type)
                    + ERR + ", err=" + ACCENT + inline(t.getClass().getSimpleName() + ": " + t.getMessage()));
            return Outcome.ack("execution error handled");
        }
    }

    private Outcome withTarget(JsonNode payload, java.util.function.Consumer<PlayerRef> action) {
        String id = field(payload, "xuid");
        if (id == null) return Outcome.ack("missing xuid");
        PlayerRef target = findOnline(id);
        if (target == null) return Outcome.ack("player not online");
        action.accept(target);
        return Outcome.ack("executed for " + target.name());
    }

    private Outcome mute(JsonNode payload, boolean mute) {
        String id = field(payload, "xuid");
        if (id == null) return Outcome.ack("invalid payload");
        PlayerRef target = findOnline(id);
        if (mute) {
            String reason = field(payload, "reason");
            String expiresAt = field(payload, "expiresAt");
            mutes.put(id, new BackendClient.Mute(id, reason, Instant.now().toString(), expiresAt));
            if (target != null) platform.message(target, PREFIX + ERR + "You have been muted. " + INFO + "Reason: " + ACCENT + inline(reason)
                    + (expiresAt == null ? "" : INFO + " Until: " + ACCENT + expiresAt));
        } else {
            mutes.remove(id);
            if (target != null) platform.message(target, PREFIX + OK + "You can chat again.");
        }
        return Outcome.ack(mute ? "mute executed" : "unmute executed");
    }

    // ----------------------------------------------------------------- Serververwaltung

    /** Läuft im Haupt-Thread: Inventar schicken, Antwort anwenden. */
    private void syncInventory() {
        if (shuttingDown.get() || config.key().isEmpty()) return;
        InventoryRequest inv;
        try {
            inv = new InventoryRequest(config.key(), platform.softwareName(), platform.softwareVersion(), platform.plugins());
        } catch (Throwable t) {
            logWarn("Inventory", "Could not read plugins: " + inline(t.getMessage()));
            return;
        }
        backend.postInventoryAsync(inv, res -> res.ifPresent(c ->
                platform.runSync(() -> applyControls(c.disabledPlugins(), c.blockedCommands()))));
    }

    /** Gewünschten Zustand anwenden; läuft im Haupt-Thread. Helmvard selbst liefert die Plattform nie mit. */
    void applyControls(List<String> disabledPlugins, List<String> blocked) {
        if (!platform.supportsControls()) return;
        blockedCommands.clear();
        if (blocked != null) blocked.forEach(b -> blockedCommands.add(b.toLowerCase(Locale.ROOT)));

        Set<String> wanted = disabledPlugins == null ? Set.of() : Set.copyOf(disabledPlugins);
        for (Map.Entry<String, Boolean> e : Map.copyOf(platform.pluginStates()).entrySet()) {
            String name = e.getKey();
            boolean enabled = e.getValue();
            if (wanted.contains(name) && enabled) {
                platform.setPluginEnabled(name, false);
                panelDisabled.add(name);
                logWarn("Control", "Plugin disabled from panel " + DIM + "→ " + ACCENT + name);
            } else if (!wanted.contains(name) && panelDisabled.remove(name) && !enabled) {
                platform.setPluginEnabled(name, true);
                logOk("Control", "Plugin enabled again from panel " + DIM + "→ " + ACCENT + name);
            }
        }
    }

    /** Gesperrt auch über Aliase und die Schreibweise plugin:befehl. */
    private boolean isBlocked(String label) {
        if (blockedCommands.isEmpty()) return false;
        String base = label.contains(":") ? label.substring(label.indexOf(':') + 1) : label;
        if (blockedCommands.contains(label) || blockedCommands.contains(base)) return true;
        for (String b : blockedCommands) {
            if (platform.sameCommand(label, b)) return true;
        }
        return false;
    }

    /** Vor der Umbenennung hieß das Plugin BanBridge: Konfiguration und Bann-Cache einmalig übernehmen. */
    private void migrateOldDataFolder() {
        try {
            Path now = platform.dataFolder();
            Path old = now.resolveSibling("BanBridge");
            if (!Files.isDirectory(old) || Files.exists(now.resolve("config.yml"))) return;
            Files.createDirectories(now);
            try (var files = Files.list(old)) {
                for (Path f : files.toList()) {
                    if (Files.isRegularFile(f)) Files.copy(f, now.resolve(f.getFileName()));
                }
            }
            platform.logger().info("Took over config and ban cache from plugins/BanBridge");
        } catch (Exception e) {
            platform.logger().warning("Could not take over plugins/BanBridge: " + e.getMessage());
        }
    }

    // ----------------------------------------------------------------- Hilfen

    private PlayerRef findOnline(String id) {
        for (PlayerRef p : platform.onlinePlayers()) {
            if (id.equals(p.id())) return p;
        }
        return null;
    }

    /** "/Essentials:Home x" → "essentials:home"; null, wenn es kein Befehl ist. */
    private static String commandLabel(String message) {
        String m = message.trim();
        if (!m.startsWith("/")) return null;
        int space = m.indexOf(' ');
        String label = (space < 0 ? m.substring(1) : m.substring(1, space)).toLowerCase(Locale.ROOT);
        return COMMAND_LABEL.matcher(label).matches() ? label : null;
    }

    private JsonNode parsePayload(String type, long id, String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode node = objectMapper.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            logWarn("Commands", "Failed to parse payload " + DIM + "→ " + WARN + "id=" + ACCENT + id + WARN + ", type=" + ACCENT + type);
            return null;
        }
    }

    private static String field(JsonNode node, String name) {
        if (node == null) return null;
        JsonNode v = node.get(name);
        if (v == null || v.isNull() || !(v.isTextual() || v.isNumber() || v.isBoolean())) return null;
        String t = v.asText().trim();
        return t.isEmpty() ? null : t;
    }

    private static String normalizeType(String type) {
        return type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean isExpired(String iso) {
        if (iso == null) return false;
        try {
            return !Instant.parse(iso).isAfter(Instant.now());
        } catch (Exception e) {
            return false;
        }
    }

    private static Integer mb(long bytes, boolean positive) {
        if (positive ? bytes <= 0 : bytes < 0) return null;
        return (int) Math.min(Integer.MAX_VALUE, bytes / (1024L * 1024L));
    }

    private static Double clampOrNull(double v, double max) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) return null;
        return Math.min(v, max);
    }

    private static Double kbps(Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v) || v < 0.0) return null;
        return Math.round(Math.min(v, 100_000_000.0) * 100.0) / 100.0;
    }

    private String fmt(String color, String area, String msg) {
        String s = PREFIX + color + "[" + ACCENT + area + color + "] " + color + msg;
        return platform.consoleColors() ? s : Text.plain(s);
    }

    private void logInfo(String area, String msg) { platform.logger().info(fmt(INFO, area, msg)); }
    private void logOk(String area, String msg) { platform.logger().info(fmt(OK, area, msg)); }
    private void logWarn(String area, String msg) { platform.logger().warning(fmt(WARN, area, msg)); }
    private void logErr(String area, String msg) { platform.logger().warning(fmt(ERR, area, msg)); }

    /** Ergebnis eines Panel-Befehls. */
    public record Outcome(boolean acknowledge, boolean shutdownAfterAck, String logMessage) {
        static Outcome ack(String msg) { return new Outcome(true, false, msg); }
        static Outcome ackShutdown(String msg) { return new Outcome(true, true, msg); }
    }
}
