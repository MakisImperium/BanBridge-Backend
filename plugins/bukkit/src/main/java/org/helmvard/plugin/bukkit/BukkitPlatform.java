package org.helmvard.plugin.bukkit;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;
import org.helmvard.plugin.api.InventoryRequest;
import org.helmvard.plugin.core.Platform;
import org.helmvard.plugin.core.PlayerRef;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

/** Bukkit-API, wie Spigot und Paper sie gemeinsam haben. Paper überschreibt einzelne Stellen. */
public class BukkitPlatform implements Platform {

    protected final JavaPlugin plugin;
    private final Function<UUID, String> floodgateXuid;
    /** Nur gesetzt, wenn der Server selbst keine TPS liefert. */
    private final TpsMeter tpsMeter;

    public BukkitPlatform(JavaPlugin plugin) {
        this.plugin = plugin;
        boolean floodgate = Bukkit.getPluginManager().getPlugin("floodgate") != null;
        this.floodgateXuid = floodgate ? FloodgateIds::xuid : null;
        if (floodgate) plugin.getLogger().info("Floodgate found: Bedrock players are identified by their XUID");

        if (serverTps() == null) {
            tpsMeter = new TpsMeter();
            Bukkit.getScheduler().runTaskTimer(plugin, () -> tpsMeter.sample(System.nanoTime()), 20, 20);
        } else {
            tpsMeter = null;
        }
    }

    /** Spieler-ID für einen Login, bevor es ein Player-Objekt gibt. */
    public String id(UUID uuid) {
        try {
            return PlayerIds.id(uuid, floodgateXuid);
        } catch (Throwable t) {
            // Floodgate antwortet nicht: lieber die UUID als gar keine ID
            return uuid.toString();
        }
    }

    public PlayerRef ref(Player p) {
        InetSocketAddress addr = p.getAddress();
        String ip = addr == null || addr.getAddress() == null ? null : addr.getAddress().getHostAddress();
        return new PlayerRef(id(p.getUniqueId()), p.getName(), ip, null, p.getWorld().getName(), p);
    }

    @Override public Logger logger() { return plugin.getLogger(); }
    @Override public boolean consoleColors() { return false; }
    @Override public Path dataFolder() { return plugin.getDataFolder().toPath(); }

    @Override
    public List<PlayerRef> onlinePlayers() {
        List<PlayerRef> out = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) out.add(ref(p));
        return out;
    }

    @Override public int playerCount() { return Bukkit.getOnlinePlayers().size(); }

    @Override public void kick(PlayerRef p, String reason) { ((Player) p.handle()).kickPlayer(reason); }
    @Override public void message(PlayerRef p, String text) { ((Player) p.handle()).sendMessage(text); }
    @Override public void title(PlayerRef p, String title, String subtitle) { ((Player) p.handle()).sendTitle(title, subtitle, 10, 70, 20); }
    @Override public void runSync(Runnable task) { Bukkit.getScheduler().runTask(plugin, task); }
    @Override public void runLaterSync(Runnable task, long delayTicks) { Bukkit.getScheduler().runTaskLater(plugin, task, delayTicks); }

    @Override
    public void repeat(Runnable task, long delayTicks, long periodTicks, boolean async) {
        if (async) Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, task, delayTicks, periodTicks);
        else Bukkit.getScheduler().runTaskTimer(plugin, task, delayTicks, periodTicks);
    }

    @Override public void shutdown() { Bukkit.shutdown(); }
    @Override public int maxPlayers() { return Bukkit.getMaxPlayers(); }

    /** Paper und Forks liefern Server#getTPS(); Spigot nicht, dort misst das Plugin selbst. */
    @Override
    public Double tps() {
        return tpsMeter != null ? tpsMeter.tps() : serverTps();
    }

    private static Double serverTps() {
        try {
            Object v = Bukkit.getServer().getClass().getMethod("getTPS").invoke(Bukkit.getServer());
            return v instanceof double[] d && d.length > 0 ? d[0] : null;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override public boolean isKnownCommand(String label) { return commandMap() != null && commandMap().getCommand(label) != null; }

    @Override
    public boolean sameCommand(String label, String other) {
        CommandMap map = commandMap();
        if (map == null) return false;
        Command a = map.getCommand(label);
        return a != null && a == map.getCommand(other);
    }

    @Override public String softwareName() { return Bukkit.getName(); }
    @Override public String softwareVersion() { return Bukkit.getVersion(); }

    @Override
    public List<InventoryRequest.PluginEntry> plugins() {
        CommandMap map = commandMap();
        List<InventoryRequest.PluginEntry> out = new ArrayList<>();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            PluginDescriptionFile d = p.getDescription();
            List<InventoryRequest.CommandEntry> cmds = new ArrayList<>();
            Map<String, Map<String, Object>> declared = d.getCommands();
            if (declared != null) {
                for (Map.Entry<String, Map<String, Object>> e : declared.entrySet()) {
                    String name = e.getKey().toLowerCase(Locale.ROOT);
                    Map<String, Object> data = e.getValue() == null ? Map.of() : e.getValue();
                    List<String> aliases = aliases(data.get("aliases"));

                    Command registered = map == null ? null : map.getCommand(name);
                    boolean owned = registered instanceof PluginIdentifiableCommand pic && pic.getPlugin() == p;
                    String shadowedBy = (registered == null || owned) ? null
                            : registered instanceof PluginIdentifiableCommand other ? other.getPlugin().getName() : Bukkit.getName();
                    List<String> overrides = new ArrayList<>();
                    List<String> labels = new ArrayList<>(aliases);
                    labels.add(0, name);
                    for (String label : labels) {
                        if (map == null) break;
                        Command c = map.getCommand(label);
                        boolean vanilla = map.getCommand("minecraft:" + label) != null || map.getCommand("bukkit:" + label) != null;
                        if (vanilla && c instanceof PluginIdentifiableCommand pic && pic.getPlugin() == p) overrides.add(label);
                    }
                    cmds.add(new InventoryRequest.CommandEntry(name, str(data.get("description")), str(data.get("usage")), aliases, overrides, shadowedBy));
                }
            }
            out.add(new InventoryRequest.PluginEntry(d.getName(), d.getVersion(), d.getDescription(), d.getAuthors(), d.getWebsite(),
                    p.isEnabled(), cmds));
        }
        return out;
    }

    @Override
    public Map<String, Boolean> pluginStates() {
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            if (p != plugin) out.put(p.getName(), p.isEnabled());
        }
        return out;
    }

    @Override
    public void setPluginEnabled(String name, boolean enabled) {
        var pm = Bukkit.getPluginManager();
        Plugin p = pm.getPlugin(name);
        if (p == null || p == plugin) return;
        if (enabled) pm.enablePlugin(p);
        else pm.disablePlugin(p);
    }

    @Override public boolean supportsControls() { return true; }

    /** Die CommandMap ist in der Spigot-API nicht öffentlich, CraftServer hat aber getCommandMap(). */
    private CommandMap commandMap() {
        try {
            return (CommandMap) Bukkit.getServer().getClass().getMethod("getCommandMap").invoke(Bukkit.getServer());
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<String> aliases(Object a) {
        List<String> out = new ArrayList<>();
        if (a instanceof List<?> l) l.forEach(x -> out.add(String.valueOf(x).toLowerCase(Locale.ROOT)));
        else if (a != null) out.add(String.valueOf(a).toLowerCase(Locale.ROOT));
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
