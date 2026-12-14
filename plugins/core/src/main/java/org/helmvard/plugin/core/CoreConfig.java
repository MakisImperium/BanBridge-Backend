package org.helmvard.plugin.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Werte aus config.yml, mit denselben Mindestwerten wie bisher im Nukkit-Plugin. */
public record CoreConfig(
        String baseUrl,
        String serverKey,
        String serverToken,
        int bansPollSeconds,
        int statsFlushSeconds,
        int metricsSeconds,
        int presenceSeconds,
        int commandsPollSeconds,
        int httpMaxAttempts,
        long httpBaseBackoffMillis,
        long httpMaxBackoffMillis,
        String bansFile,
        String netInterface
) {

    /**
     * Eigener Name statt /config.yml: getResourceAsStream fragt zuerst den Eltern-Classloader,
     * und Server wie Geyser haben selbst eine config.yml im Jar.
     */
    public static final String DEFAULT_RESOURCE = "/helmvard-default-config.yml";

    /** Legt config.yml beim ersten Start an und liest sie. */
    public static CoreConfig load(Path dataFolder) throws IOException {
        Files.createDirectories(dataFolder);
        Path file = dataFolder.resolve("config.yml");
        if (!Files.exists(file)) {
            try (InputStream in = CoreConfig.class.getResourceAsStream(DEFAULT_RESOURCE)) {
                if (in == null) throw new IOException(DEFAULT_RESOURCE + " missing in jar");
                Files.copy(in, file);
            }
        }
        JsonNode root = new ObjectMapper(new YAMLFactory()).readTree(file.toFile());
        if (root == null) root = new ObjectMapper().createObjectNode();
        JsonNode api = root.path("api");
        JsonNode sync = root.path("sync");

        long base = Math.max(50L, sync.path("httpBaseBackoffMillis").asLong(250L));
        return new CoreConfig(
                text(api, "baseUrl"),
                text(api, "serverKey"),
                text(api, "serverToken"),
                Math.max(3, sync.path("bansPollSeconds").asInt(10)),
                Math.max(10, sync.path("statsFlushSeconds").asInt(60)),
                Math.max(5, sync.path("metricsSeconds").asInt(15)),
                Math.max(10, Math.min(30, sync.path("presenceSeconds").asInt(15))),
                Math.max(2, sync.path("commandsPollSeconds").asInt(3)),
                Math.max(1, sync.path("httpMaxAttempts").asInt(4)),
                base,
                Math.max(base, sync.path("httpMaxBackoffMillis").asLong(5000L)),
                root.path("cache").path("bansFile").asText("bans-cache.json"),
                text(root.path("metrics"), "netInterface"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }

    /** Ohne Leerzeichen, nie null. */
    public String key() {
        return serverKey == null ? "" : serverKey.trim();
    }
}
