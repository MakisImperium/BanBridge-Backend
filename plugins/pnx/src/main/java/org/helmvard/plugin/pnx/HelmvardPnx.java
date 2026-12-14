package org.helmvard.plugin.pnx;

import org.powernukkitx.Player;
import org.powernukkitx.command.Command;
import org.powernukkitx.command.PluginIdentifiableCommand;
import org.powernukkitx.event.EventHandler;
import org.powernukkitx.event.EventPriority;
import org.powernukkitx.event.Listener;
import org.powernukkitx.event.player.PlayerChatEvent;
import org.powernukkitx.event.player.PlayerCommandPreprocessEvent;
import org.powernukkitx.event.player.PlayerDeathEvent;
import org.powernukkitx.event.player.PlayerJoinEvent;
import org.powernukkitx.event.player.PlayerLoginEvent;
import org.powernukkitx.event.player.PlayerQuitEvent;
import org.powernukkitx.event.server.ServerCommandEvent;
import org.powernukkitx.plugin.Plugin;
import org.powernukkitx.plugin.PluginBase;
import org.powernukkitx.plugin.PluginDescription;
import org.helmvard.plugin.api.InventoryRequest;
import org.helmvard.plugin.core.HelmvardCore;
import org.helmvard.plugin.core.Logs;
import org.helmvard.plugin.core.Platform;
import org.helmvard.plugin.core.PlayerRef;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/** PowerNukkitX: Adapter auf den gemeinsamen Kern. */
public final class HelmvardPnx extends PluginBase implements Listener, Platform {

    /** Standardbefehle (Nukkit-Erbe); ein Plugin-Befehl mit diesem Namen ersetzt den Standardbefehl. */
    private static final Set<String> VANILLA = Set.of(
            "version", "ver", "about", "plugins", "pl", "seed", "help", "?", "stop", "tell", "msg", "w", "defaultgamemode",
            "ban", "ban-ip", "banlist", "pardon", "pardon-ip", "say", "me", "list", "difficulty", "kick", "op", "deop",
            "whitelist", "save-on", "save-off", "save-all", "give", "effect", "enchant", "particle", "gamemode", "gamerule",
            "kill", "spawnpoint", "setworldspawn", "teleport", "tp", "time", "timings", "title", "reload", "weather", "xp",
            "status", "gc", "debugpaste");

    private HelmvardCore core;
    private Logger logger;

    @Override
    public void onEnable() {
        logger = Logs.bridge("Helmvard", getLogger()::info, getLogger()::warning);
        core = new HelmvardCore(this);
        try {
            core.start();
        } catch (Exception e) {
            getLogger().error("Helmvard could not start: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        if (core != null) core.stop();
    }

    // ----------------------------------------------------------------- Events

    @EventHandler
    public void onLogin(PlayerLoginEvent event) {
        core.loginDenied(ref(event.getPlayer())).ifPresent(msg -> {
            event.setKickMessage(msg);
            event.setCancelled(true);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(PlayerChatEvent event) {
        core.chatDenied(ref(event.getPlayer())).ifPresent(msg -> {
            event.setCancelled(true);
            event.getPlayer().sendMessage(msg);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        core.commandDenied(event.getMessage(), false).ifPresent(msg -> {
            event.setCancelled(true);
            event.getPlayer().sendMessage(msg);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        core.commandDenied(event.getCommand(), true).ifPresent(msg -> event.setCancelled(true));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        core.onJoin(ref(event.getPlayer()));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        core.onQuit(ref(event.getPlayer()));
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        Player killer = null;
        try {
            if (victim.getKiller() instanceof Player k) killer = k;
        } catch (Throwable ignored) {
            // ohne Killer weiter
        }
        core.onDeath(ref(victim), killer == null ? null : ref(killer));
    }

    // ----------------------------------------------------------------- Platform

    @Override public Logger logger() { return logger; }
    @Override public boolean consoleColors() { return true; }
    @Override public Path dataFolder() { return getDataFolder().toPath(); }

    @Override
    public List<PlayerRef> onlinePlayers() {
        List<PlayerRef> out = new ArrayList<>();
        for (Player p : getServer().getOnlinePlayers().values()) out.add(ref(p));
        return out;
    }

    @Override public void kick(PlayerRef p, String reason) { ((Player) p.handle()).kick(reason, false); }
    @Override public void message(PlayerRef p, String text) { ((Player) p.handle()).sendMessage(text); }
    @Override public void title(PlayerRef p, String title, String subtitle) { ((Player) p.handle()).sendTitle(title, subtitle); }
    @Override public void runSync(Runnable task) { getServer().getScheduler().scheduleTask(this, task); }
    @Override public void runLaterSync(Runnable task, long delayTicks) { getServer().getScheduler().scheduleDelayedTask(this, task, (int) delayTicks); }

    @Override
    public void repeat(Runnable task, long delayTicks, long periodTicks, boolean async) {
        getServer().getScheduler().scheduleDelayedRepeatingTask(this, task, (int) delayTicks, (int) periodTicks, async);
    }

    @Override public void shutdown() { getServer().shutdown(); }
    @Override public int maxPlayers() { return getServer().getMaxPlayers(); }
    @Override public Double tps() { return (double) getServer().getTicksPerSecond(); }
    @Override public boolean isKnownCommand(String label) { return getServer().getCommandMap().getCommand(label) != null; }

    @Override
    public boolean sameCommand(String label, String other) {
        Command a = getServer().getCommandMap().getCommand(label);
        return a != null && a == getServer().getCommandMap().getCommand(other);
    }

    @Override public String softwareName() { return getServer().getName(); }
    @Override public String softwareVersion() { return getServer().getNukkitVersion(); }

    @Override
    public List<InventoryRequest.PluginEntry> plugins() {
        var map = getServer().getCommandMap();
        List<InventoryRequest.PluginEntry> plugins = new ArrayList<>();
        for (Plugin p : getServer().getPluginManager().getPlugins().values()) {
            if (isServerItself(p)) continue;
            PluginDescription d = p.getDescription();
            List<InventoryRequest.CommandEntry> cmds = new ArrayList<>();
            Map<String, Object> declared = d.getCommands();
            if (declared != null) {
                for (Map.Entry<String, Object> e : declared.entrySet()) {
                    String name = e.getKey().toLowerCase(Locale.ROOT);
                    Map<?, ?> data = e.getValue() instanceof Map<?, ?> m ? m : Map.of();
                    List<String> aliases = aliases(data.get("aliases"));

                    Command registered = map.getCommand(name);
                    boolean owned = registered instanceof PluginIdentifiableCommand pic && pic.getPlugin() == p;
                    String shadowedBy = (registered == null || owned) ? null
                            : registered instanceof PluginIdentifiableCommand other ? other.getPlugin().getName() : "PowerNukkitX";
                    List<String> overrides = new ArrayList<>();
                    List<String> labels = new ArrayList<>(aliases);
                    labels.add(0, name);
                    for (String label : labels) {
                        Command c = map.getCommand(label);
                        if (VANILLA.contains(label) && c instanceof PluginIdentifiableCommand pic && pic.getPlugin() == p) overrides.add(label);
                    }
                    cmds.add(new InventoryRequest.CommandEntry(name, str(data.get("description")), str(data.get("usage")), aliases, overrides, shadowedBy));
                }
            }
            plugins.add(new InventoryRequest.PluginEntry(d.getName(), d.getVersion(), d.getDescription(), d.getAuthors(), d.getWebsite(),
                    p.isEnabled(), cmds));
        }
        return plugins;
    }

    @Override
    public Map<String, Boolean> pluginStates() {
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (Plugin p : getServer().getPluginManager().getPlugins().values()) {
            if (p != this && !isServerItself(p)) out.put(p.getDescription().getName(), p.isEnabled());
        }
        return out;
    }

    @Override
    public void setPluginEnabled(String name, boolean enabled) {
        var pm = getServer().getPluginManager();
        Plugin p = pm.getPlugin(name);
        if (p == null || p == this || isServerItself(p)) return;
        if (enabled) pm.enablePlugin(p);
        else pm.disablePlugin(p);
    }

    @Override public boolean supportsControls() { return true; }

    // ----------------------------------------------------------------- Hilfen

    /** PNX führt sich selbst als internes Plugin "PowerNukkitX"; das darf das Panel weder sehen noch abschalten. */
    private static boolean isServerItself(Plugin p) {
        return "PowerNukkitX".equals(p.getDescription().getName());
    }

    private static PlayerRef ref(Player p) {
        String world = null;
        try {
            if (p.getLevel() != null) world = p.getLevel().getName();
        } catch (Throwable ignored) {
            // Welt unbekannt: nur Nutzungsstatistik betroffen
        }
        var chain = p.getClientChainData();
        return new PlayerRef(blankToNull(p.getXUID()), p.getName(), blankToNull(p.getAddress()),
                blankToNull(chain == null ? null : chain.getDeviceId()), world, p);
    }

    private static List<String> aliases(Object a) {
        List<String> out = new ArrayList<>();
        if (a instanceof List<?> l) l.forEach(x -> out.add(String.valueOf(x).toLowerCase(Locale.ROOT)));
        else if (a != null) out.add(String.valueOf(a).toLowerCase(Locale.ROOT));
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
