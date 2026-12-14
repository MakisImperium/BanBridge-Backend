package org.backendbridge;

import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Konfiguration aus {@code backend.yml}. Jeder Wert kann per Umgebungsvariable überschrieben werden,
 * damit Secrets nicht in Dateien liegen müssen (siehe {@link #ENV_KEYS}).
 */
public record AppConfig(
        Web web,
        DbCfg db,
        ServerAuthCfg serverAuth,
        AdminCfg admin
) {

    public record Web(String bind, int port) {}
    public record DbCfg(String jdbcUrl, String username, String password) {}
    public record ServerAuthCfg(boolean enabled, String token) {}
    public record AdminCfg(String serverName, String rootPasswordHash, String broadcastPrefix) {}

    /** Unterstützte Umgebungsvariablen, Reihenfolge wie in der YAML-Datei. */
    public static final String[] ENV_KEYS = {
            "BB_WEB_BIND", "BB_WEB_PORT",
            "BB_DB_URL", "BB_DB_USER", "BB_DB_PASSWORD",
            "BB_SERVER_AUTH_ENABLED", "BB_SERVER_TOKEN",
            "BB_SERVER_NAME", "BB_ROOT_PASSWORD_HASH", "BB_BROADCAST_PREFIX"
    };

    private static final String DEFAULT_PREFIX = "§8[§bBackendBridge§8] §r";

    public static AppConfig load(Path path) {
        return load(path, System.getenv());
    }

    public static AppConfig load(Path path, Map<String, String> env) {
        if (path == null) throw new IllegalArgumentException("path is null");
        try {
            Map<String, Object> root = Files.exists(path)
                    ? new Yaml().load(Files.readString(path, StandardCharsets.UTF_8))
                    : Map.of();
            return fromRootMap(root, env, path.toAbsolutePath().toString());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load config file: " + path.toAbsolutePath(), e);
        }
    }

    public static void ensureConfigFileExists(Path path) {
        if (path == null) throw new IllegalArgumentException("path is null");
        try {
            if (Files.exists(path)) return;
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(path, defaultYamlTemplate(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create config file: " + path.toAbsolutePath(), e);
        }
    }

    public static String defaultYamlTemplate() {
        return """
            # BackendBridge configuration (external, user-editable)
            #
            # Start options:
            #   - no args: uses ./backend.yml (created automatically if missing)
            #   - 1st arg: path to config file, e.g. C:\\path\\to\\backend.yml
            #
            # Every value can be overridden by an environment variable, so secrets
            # never have to live in this file:
            #   BB_WEB_BIND, BB_WEB_PORT, BB_DB_URL, BB_DB_USER, BB_DB_PASSWORD,
            #   BB_SERVER_AUTH_ENABLED, BB_SERVER_TOKEN, BB_SERVER_NAME,
            #   BB_ROOT_PASSWORD_HASH, BB_BROADCAST_PREFIX

            web:
              bind: "0.0.0.0"
              port: 8080

            db:
              jdbcUrl: "jdbc:mysql://localhost:3306/banbridge?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true"
              username: "<DB_USER>"
              password: "<DB_PASSWORD>"

            serverAuth:
              enabled: true
              # Shared legacy token. Prefer per-server tokens (Admin UI -> Servers).
              token: "<SERVER_API_TOKEN>"

            admin:
              serverName: "MyServer"
              # Leave empty to auto-generate a root password on first start (printed to console once)
              rootPasswordHash: ""
              # Prefix added automatically to BROADCAST messages
              broadcastPrefix: "§8[§bBackendBridge§8] §r"
            """;
    }

    @SuppressWarnings("unchecked")
    static AppConfig fromRootMap(Map<String, Object> root, Map<String, String> env, String sourceLabel) {
        if (root == null) root = Map.of();
        if (env == null) env = Map.of();

        Map<String, Object> web = (Map<String, Object>) root.getOrDefault("web", Map.of());
        Map<String, Object> db = (Map<String, Object>) root.getOrDefault("db", Map.of());
        Map<String, Object> serverAuth = (Map<String, Object>) root.getOrDefault("serverAuth", Map.of());
        Map<String, Object> admin = (Map<String, Object>) root.getOrDefault("admin", Map.of());

        String portRaw = pick(env, "BB_WEB_PORT", web, "port", "8080");
        int port;
        try {
            port = Integer.parseInt(portRaw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): web.port is not a number: " + portRaw);
        }

        AppConfig cfg = new AppConfig(
                new Web(pick(env, "BB_WEB_BIND", web, "bind", "0.0.0.0"), port),
                new DbCfg(
                        pick(env, "BB_DB_URL", db, "jdbcUrl", ""),
                        pick(env, "BB_DB_USER", db, "username", ""),
                        pick(env, "BB_DB_PASSWORD", db, "password", "")
                ),
                new ServerAuthCfg(
                        Boolean.parseBoolean(pick(env, "BB_SERVER_AUTH_ENABLED", serverAuth, "enabled", "true").trim()),
                        pick(env, "BB_SERVER_TOKEN", serverAuth, "token", "")
                ),
                new AdminCfg(
                        pick(env, "BB_SERVER_NAME", admin, "serverName", "MyServer"),
                        pick(env, "BB_ROOT_PASSWORD_HASH", admin, "rootPasswordHash", ""),
                        pick(env, "BB_BROADCAST_PREFIX", admin, "broadcastPrefix", DEFAULT_PREFIX)
                )
        );

        if (cfg.db.jdbcUrl().isBlank()) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): db.jdbcUrl is missing/blank (or set BB_DB_URL).");
        }
        return cfg;
    }

    /** Umgebungsvariable vor YAML-Wert vor Standardwert. */
    private static String pick(Map<String, String> env, String envKey, Map<String, Object> section, String key, String def) {
        String fromEnv = env.get(envKey);
        if (fromEnv != null && !fromEnv.isBlank()) return fromEnv;
        Object v = section.get(key);
        return v == null ? def : String.valueOf(v);
    }
}
