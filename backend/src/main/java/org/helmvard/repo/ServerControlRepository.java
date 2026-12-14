package org.helmvard.repo;

import org.helmvard.Db;
import org.helmvard.Json;
import org.helmvard.adminui.AdminUiUtil;
import tools.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Serververwaltung: Inventar (Plugins und Befehle) der Spielserver, gewünschter Zustand aus dem Panel
 * (deaktivierte Plugins, gesperrte Befehle) und Nutzungszahlen (Welten, Befehle) als Tagessummen.
 */
public final class ServerControlRepository {

    /** Dieses Plugin selbst darf nie abgeschaltet werden, sonst wäre der Server nicht mehr steuerbar. */
    public static final Set<String> SELF = Set.of("helmvard", "banbridge");

    /** Auch Befehle mit eigenem Schrägstrich wie WorldEdits //set (gespeichert als "/set"). */
    private static final Pattern COMMAND = Pattern.compile("[a-z0-9][a-z0-9:_\\-]{0,63}|/[a-z0-9][a-z0-9:_\\-]{0,62}");
    private static final Pattern WORLD = Pattern.compile("[\\p{L}\\p{N} _\\-.]{1,64}");

    private final Db db;
    private final CommandsRepository commands;
    private final AuditRepository audit;

    public ServerControlRepository(Db db, CommandsRepository commands, AuditRepository audit) {
        this.db = db;
        this.commands = commands;
        this.audit = audit;
    }

    // ================================================================ Typen

    public record CommandInfo(String name, String description, String usage, List<String> aliases, List<String> overrides, String shadowedBy) {}

    public record PluginInfo(String name, String version, String description, List<String> authors, String website, boolean enabled,
                             List<CommandInfo> commands) {}

    public record Inventory(String software, String version, String updatedIso, List<PluginInfo> plugins) {}

    public record Controls(List<String> disabledPlugins, List<String> blockedCommands) {}

    // ================================================================ Inventar

    public void storeInventory(String serverKey, JsonNode root) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO server_inventory(server_key, inventory_json) VALUES(?, ?) ON DUPLICATE KEY UPDATE inventory_json=VALUES(inventory_json)")) {
            ps.setString(1, serverKey);
            ps.setString(2, Json.write(root));
            ps.executeUpdate();
        }
    }

    /** Letztes gemeldetes Inventar oder null, wenn der Server (bzw. sein Plugin) noch keins geschickt hat. */
    public Inventory inventory(String serverKey) throws Exception {
        String json;
        String updated;
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT inventory_json, updated_at FROM server_inventory WHERE server_key=?")) {
            ps.setString(1, serverKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                json = rs.getString(1);
                updated = AdminUiUtil.toIso(rs.getTimestamp(2));
            }
        }
        JsonNode root = Json.OM.readTree(json);
        List<PluginInfo> plugins = new ArrayList<>();
        for (JsonNode p : root.path("plugins")) {
            List<CommandInfo> cmds = new ArrayList<>();
            for (JsonNode cm : p.path("commands")) {
                cmds.add(new CommandInfo(text(cm, "name"), text(cm, "description"), text(cm, "usage"),
                        strings(cm.path("aliases")), strings(cm.path("overrides")), text(cm, "shadowedBy")));
            }
            plugins.add(new PluginInfo(text(p, "name"), text(p, "version"), text(p, "description"), strings(p.path("authors")),
                    text(p, "website"), p.path("enabled").asBoolean(true), cmds));
        }
        plugins.sort((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(String.valueOf(a.name()), String.valueOf(b.name())));
        return new Inventory(text(root, "software"), text(root, "version"), updated, plugins);
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() ? null : v.asString(null);
    }

    private static List<String> strings(JsonNode arr) {
        List<String> out = new ArrayList<>();
        for (JsonNode v : arr) if (v != null && !v.isNull()) out.add(v.asString(""));
        return out;
    }

    // ================================================================ Gewünschter Zustand

    public Controls controls(String serverKey) throws Exception {
        List<String> plugins = new ArrayList<>(), cmds = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT kind, name FROM server_controls WHERE server_key=? ORDER BY name")) {
            ps.setString(1, serverKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ("PLUGIN".equals(rs.getString(1)) ? plugins : cmds).add(rs.getString(2));
            }
        }
        return new Controls(plugins, cmds);
    }

    public String controlsJson(String serverKey) throws Exception {
        Controls c = controls(serverKey);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("disabledPlugins", c.disabledPlugins());
        out.put("blockedCommands", c.blockedCommands());
        return Json.write(out);
    }

    public void setPluginDisabled(String actor, String serverKey, String plugin, boolean disabled) throws Exception {
        String name = plugin == null ? "" : plugin.strip();
        if (name.isEmpty() || name.length() > 128) throw new IllegalArgumentException("plugin name missing");
        if (SELF.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Helmvard selbst lässt sich nicht deaktivieren");
        }
        setControl(actor, serverKey, "PLUGIN", name, disabled);
        audit.log(actor, disabled ? "servers.plugin.disable" : "servers.plugin.enable", "serverKey=" + serverKey + ", plugin=" + name);
    }

    public void setCommandBlocked(String actor, String serverKey, String command, boolean blocked) throws Exception {
        String name = normalizeCommand(command);
        if (name == null) throw new IllegalArgumentException("invalid command");
        setControl(actor, serverKey, "COMMAND", name, blocked);
        audit.log(actor, blocked ? "servers.command.block" : "servers.command.unblock", "serverKey=" + serverKey + ", command=" + name);
    }

    /** "/Ban " → "ban", "//set" → "/set"; null wenn es kein gültiger Befehlsname ist. */
    public static String normalizeCommand(String raw) {
        if (raw == null) return null;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.startsWith("/")) s = s.substring(1);
        return COMMAND.matcher(s).matches() ? s : null;
    }

    private void setControl(String actor, String serverKey, String kind, String name, boolean on) throws Exception {
        if (serverKey == null || serverKey.isBlank()) throw new IllegalArgumentException("serverKey missing");
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(on
                     ? "INSERT IGNORE INTO server_controls(server_key, kind, name, created_by) VALUES(?,?,?,?)"
                     : "DELETE FROM server_controls WHERE server_key=? AND kind=? AND name=?")) {
            ps.setString(1, serverKey);
            ps.setString(2, kind);
            ps.setString(3, name);
            if (on) ps.setString(4, actor);
            ps.executeUpdate();
        }
        // Server bekommt den ganzen Zustand, nicht nur die Änderung: so gleichen sich verpasste Befehle von selbst aus
        commands.enqueueCommand(serverKey, "APPLY_CONTROLS", controlsJson(serverKey));
    }

    // ================================================================ Beliebtheit

    /** Addiert die gemeldeten Tagessummen; unplausible Einträge werden verworfen statt die Statistik zu verfälschen. */
    public void addUsage(String serverKey, LocalDate day, JsonNode worlds, JsonNode cmds) throws Exception {
        try (Connection c = db.getConnection()) {
            if (worlds != null && worlds.isArray()) {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO usage_worlds(server_key, world, day, seconds) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE seconds=seconds+VALUES(seconds)")) {
                    int n = 0;
                    for (JsonNode w : worlds) {
                        String world = text(w, "world");
                        long secs = w.path("seconds").asLong(0);
                        if (world == null || !WORLD.matcher(world).matches() || secs <= 0 || secs > 10_000_000 || ++n > 200) continue;
                        ps.setString(1, serverKey);
                        ps.setString(2, world);
                        ps.setDate(3, Date.valueOf(day));
                        ps.setLong(4, secs);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            if (cmds != null && cmds.isArray()) {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO usage_commands(server_key, command, day, uses) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE uses=uses+VALUES(uses)")) {
                    int n = 0;
                    for (JsonNode cm : cmds) {
                        String name = normalizeCommand(text(cm, "command"));
                        long uses = cm.path("count").asLong(0);
                        if (name == null || uses <= 0 || uses > 1_000_000 || ++n > 300) continue;
                        ps.setString(1, serverKey);
                        ps.setString(2, name);
                        ps.setDate(3, Date.valueOf(day));
                        ps.setLong(4, uses);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
        }
    }

    public void pruneUsage() throws Exception {
        try (Connection c = db.getConnection()) {
            for (String t : new String[]{"usage_worlds", "usage_commands"}) {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE day < CURRENT_DATE - INTERVAL 400 DAY LIMIT 50000")) {
                    ps.executeUpdate();
                }
            }
        }
    }
}
