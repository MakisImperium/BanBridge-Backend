package org.backendbridge;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Meldungen an einen Discord-Webhook. Läuft im Hintergrund und darf nie eine Admin-Aktion blockieren
 * oder scheitern lassen.
 */
public final class Discord {

    public static final int RED = 0xE5484D;
    public static final int GREEN = 0x4CC38A;
    public static final int AMBER = 0xE8A33D;
    public static final int GREY = 0x85858B;

    private static volatile String webhookUrl = "";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private Discord() {}

    public static void configure(String url) {
        webhookUrl = url == null ? "" : url.trim();
    }

    public static boolean enabled() {
        return !webhookUrl.isBlank();
    }

    /** Schickt eine Meldung, wenn ein Webhook eingerichtet ist. Fehler landen nur im Log. */
    public static void send(String title, String description, int color) {
        String url = webhookUrl;
        if (url.isBlank()) return;
        String body = payload(title, description, color);
        Thread.ofVirtual().name("bb-discord").start(() -> {
            try {
                HttpResponse<Void> r = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
                if (r.statusCode() >= 300) System.err.println("[BackendBridgeService] Discord webhook answered " + r.statusCode());
            } catch (Exception e) {
                System.err.println("[BackendBridgeService] Discord webhook failed: " + e.getMessage());
            }
        });
    }

    static String payload(String title, String description, int color) {
        // Discord-Grenzen: Titel 256, Beschreibung 4096 Zeichen; Erwähnungen werden nie ausgelöst
        return Json.write(Map.of(
                "allowed_mentions", Map.of("parse", List.of()),
                "embeds", List.of(Map.of(
                        "title", cut(title, 256),
                        "description", cut(description, 4096),
                        "color", color,
                        "timestamp", Instant.now().toString()
                ))
        ));
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
