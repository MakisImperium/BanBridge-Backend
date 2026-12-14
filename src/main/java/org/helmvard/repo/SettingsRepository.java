package org.helmvard.repo;

import org.helmvard.Db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Im Panel änderbare Einstellungen. Ein gespeicherter Wert überschreibt den Standard aus der Konfiguration.
 * Werte liegen im Speicher, gelesen wird pro Seitenaufruf mehrfach.
 */
public final class SettingsRepository {

    public static final String SERVER_NAME = "serverName";
    public static final String BROADCAST_PREFIX = "broadcastPrefix";

    private final Db db;
    private final Map<String, String> defaults;
    private final Map<String, String> values = new ConcurrentHashMap<>();

    public SettingsRepository(Db db, Map<String, String> defaults) {
        this.db = db;
        this.defaults = Map.copyOf(defaults);
    }

    public void load() throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT setting_key, setting_value FROM app_settings");
             ResultSet rs = ps.executeQuery()) {
            values.clear();
            while (rs.next()) values.put(rs.getString(1), rs.getString(2));
        }
    }

    public String get(String key) {
        String v = values.get(key);
        return v != null ? v : defaults.getOrDefault(key, "");
    }

    public void set(String key, String value, String actor) throws Exception {
        if (!defaults.containsKey(key)) throw new IllegalArgumentException("unknown setting");
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO app_settings(setting_key, setting_value, updated_by) VALUES(?,?,?) " +
                             "ON DUPLICATE KEY UPDATE setting_value=VALUES(setting_value), updated_by=VALUES(updated_by)")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.setString(3, actor);
            ps.executeUpdate();
        }
        values.put(key, value);
    }
}
