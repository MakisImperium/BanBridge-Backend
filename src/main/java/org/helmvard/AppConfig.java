package org.helmvard;

import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Konfiguration aus {@code helmvard.yml}. Jeder Wert kann per Umgebungsvariable (HV_*, alt: BB_*) überschrieben werden,
 * damit Secrets nicht in Dateien liegen müssen (siehe {@link #ENV_KEYS}).
 */
public record AppConfig(
        Web web,
        DbCfg db,
        ServerAuthCfg serverAuth,
        AdminCfg admin,
        Features features
) {

    public record Web(String bind, int port) {}
    public record DbCfg(String jdbcUrl, String username, String password) {}
    public record ServerAuthCfg(boolean enabled, String token) {}
    /**
     * @param require2fa Admins ohne 2FA kommen nur auf ihre Kontoseite. Aus der Konfiguration immer true;
     *                   false gibt es nur für Tests, die nicht jeden Benutzer mit 2FA einrichten wollen
     * @param dataKey    Base64 von 32 Zufallsbytes; verschlüsselt TOTP-Geheimnisse in der DB (leer = Klartext)
     */
    public record AdminCfg(String serverName, String rootPasswordHash, String broadcastPrefix, boolean require2fa, String dataKey) {}

    /**
     * Zusatzfunktionen.
     *
     * @param discordWebhookUrl leer = keine Discord-Meldungen
     * @param ipRetentionDays   IP und Geräte-ID inaktiver Spieler werden danach gelöscht (Datenschutz)
     * @param timeZone          Zeitzone für Tagesgrenzen und Heatmap der Analysen, z. B. Europe/Berlin
     */
    public record Features(String discordWebhookUrl, int ipRetentionDays, String timeZone) {
        public static final Features DEFAULTS = new Features("", 90, "Europe/Berlin");
    }

    /** Unterstützte Umgebungsvariablen, Reihenfolge wie in der YAML-Datei. */
    public static final String[] ENV_KEYS = {
            "BB_WEB_BIND", "BB_WEB_PORT",
            "BB_DB_URL", "BB_DB_USER", "BB_DB_PASSWORD",
            "BB_SERVER_AUTH_ENABLED", "BB_SERVER_TOKEN",
            "BB_SERVER_NAME", "BB_ROOT_PASSWORD_HASH", "BB_BROADCAST_PREFIX",
            "BB_DATA_KEY",
            "BB_DISCORD_WEBHOOK", "BB_IP_RETENTION_DAYS", "BB_TIME_ZONE"
    };

    private static final String DEFAULT_PREFIX = "§8[§bHelmvard§8] §r";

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
            # Helmvard configuration (external, user-editable)
            #
            # Start options:
            #   - no args: uses ./helmvard.yml (created automatically if missing)
            #   - 1st arg: path to config file, e.g. /opt/helmvard/helmvard.yml
            #
            # Every value can be overridden by an environment variable, so secrets
            # never have to live in this file:
            #   HV_WEB_BIND, HV_WEB_PORT, HV_DB_URL, HV_DB_USER, HV_DB_PASSWORD,
            #   HV_SERVER_AUTH_ENABLED, HV_SERVER_TOKEN, HV_SERVER_NAME,
            #   HV_ROOT_PASSWORD_HASH, HV_BROADCAST_PREFIX, HV_DATA_KEY,
            #   HV_DISCORD_WEBHOOK, HV_IP_RETENTION_DAYS, HV_TIME_ZONE
            #   (the old BB_* names still work)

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
              # Leave empty: on an empty database Helmvard opens the setup assistant (secret link in the log)
              rootPasswordHash: ""
              # Prefix added automatically to BROADCAST messages
              broadcastPrefix: "§8[§bHelmvard§8] §r"
              # Encrypts 2FA secrets in the database. Base64 of 32 random bytes,
              # e.g. `openssl rand -base64 32`. Better set via HV_DATA_KEY. Keep it safe:
              # losing it means every admin has to set up 2FA again (console: reset2fa <user>).
              dataKey: ""

            features:
              # Discord webhook for bans and server alerts (empty = off)
              discordWebhookUrl: ""
              # IP and device id of inactive players are deleted after this many days
              ipRetentionDays: 90
              # Time zone for day boundaries and the activity heatmap in Analytics
              timeZone: "Europe/Berlin"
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
        Map<String, Object> features = (Map<String, Object>) root.getOrDefault("features", Map.of());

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
                        pick(env, "BB_BROADCAST_PREFIX", admin, "broadcastPrefix", DEFAULT_PREFIX),
                        true, // 2FA ist Pflicht und nicht abschaltbar
                        pick(env, "BB_DATA_KEY", admin, "dataKey", "").trim()
                ),
                new Features(
                        pick(env, "BB_DISCORD_WEBHOOK", features, "discordWebhookUrl", "").trim(),
                        parseInt(pick(env, "BB_IP_RETENTION_DAYS", features, "ipRetentionDays", "90"), "features.ipRetentionDays", sourceLabel),
                        pick(env, "BB_TIME_ZONE", features, "timeZone", "Europe/Berlin").trim()
                )
        );

        String hook = cfg.features.discordWebhookUrl();
        if (!hook.isBlank() && !hook.startsWith("https://discord.com/api/webhooks/") && !hook.startsWith("https://discordapp.com/api/webhooks/")) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): features.discordWebhookUrl must be a Discord webhook URL.");
        }
        if (cfg.features.ipRetentionDays() < 1) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): features.ipRetentionDays must be at least 1.");
        }

        try {
            java.time.ZoneId.of(cfg.features.timeZone());
        } catch (Exception e) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): features.timeZone is not a valid time zone: " + cfg.features.timeZone());
        }

        try {
            SecretBox.fromBase64(cfg.admin.dataKey());
        } catch (IllegalStateException e) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): admin." + e.getMessage() + " (or set HV_DATA_KEY).");
        }

        if (cfg.db.jdbcUrl().isBlank()) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): db.jdbcUrl is missing/blank (or set HV_DB_URL).");
        }
        return cfg;
    }

    private static int parseInt(String raw, String key, String sourceLabel) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Config error (" + sourceLabel + "): " + key + " is not a number: " + raw);
        }
    }

    /** Umgebungsvariable vor YAML-Wert vor Standardwert. */
    private static String pick(Map<String, String> env, String envKey, Map<String, Object> section, String key, String def) {
        // HV_* ist der neue Name; BB_* aus der Zeit vor der Umbenennung gilt weiter
        String fromEnv = env.get("HV_" + envKey.substring(3));
        if (fromEnv == null || fromEnv.isBlank()) fromEnv = env.get(envKey);
        if (fromEnv != null && !fromEnv.isBlank()) return fromEnv;
        Object v = section.get(key);
        return v == null ? def : String.valueOf(v);
    }
}
