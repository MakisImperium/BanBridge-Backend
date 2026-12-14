package org.helmvard;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holt die Ganzkörper-Ansicht eines Bedrock-Skins von mc-api.io.
 *
 * <p>Nur HTTPS mit TLS 1.3 und normaler Zertifikatsprüfung. Das Panel lädt das Bild über das eigene Backend,
 * damit der Browser des Admins nicht mit dem Fremddienst spricht und die CSP streng bleibt.
 * Ergebnisse werden einen Tag zwischengespeichert (mc-api.io erlaubt ohne Schlüssel 60 Anfragen pro Minute).</p>
 */
public final class SkinFetcher {

    private static final String BASE = "https://mc-api.io/render/FULL/";
    private static final Duration TTL = Duration.ofDays(1);
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_CACHE = 1000;
    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    private record Entry(byte[] png, Instant fetchedAt) {}

    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final HttpClient http;

    public SkinFetcher() {
        try {
            SSLParameters tls = new SSLParameters();
            tls.setProtocols(new String[]{"TLSv1.3"});
            this.http = HttpClient.newBuilder()
                    .sslContext(SSLContext.getDefault())
                    .sslParameters(tls)
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("TLS 1.3 not available", e);
        }
    }

    /** PNG des Skins oder null, wenn die XUID ungültig ist oder mc-api.io nicht sauber antwortet. */
    public byte[] fullBody(String xuid) {
        if (!isValidXuid(xuid)) return null;
        Entry e = cache.get(xuid);
        if (e != null && e.fetchedAt().plus(TTL).isAfter(Instant.now())) return e.png();

        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(BASE + xuid + "?size=512"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "image/png")
                    .GET().build();
            HttpResponse<java.io.InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (var in = resp.body()) {
                body = in.readNBytes(MAX_BYTES + 1);
            }
            if (resp.statusCode() != 200 || !isPng(body)) return e == null ? null : e.png();

            // shortcut: bei vollem Speicher wird alles verworfen; LRU erst, falls das spürbar wird
            if (cache.size() >= MAX_CACHE) cache.clear();
            cache.put(xuid, new Entry(body, Instant.now()));
            return body;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return e == null ? null : e.png();
        } catch (Exception ex) {
            return e == null ? null : e.png();
        }
    }

    /** Bedrock-XUIDs sind positive 64-Bit-Zahlen; alles andere gelangt nie in die URL. */
    static boolean isValidXuid(String xuid) {
        if (xuid == null || xuid.isEmpty() || xuid.length() > 19) return false;
        for (int i = 0; i < xuid.length(); i++) {
            if (xuid.charAt(i) < '0' || xuid.charAt(i) > '9') return false;
        }
        return true;
    }

    static boolean isPng(byte[] b) {
        return b != null && b.length > PNG_MAGIC.length && b.length <= MAX_BYTES
                && Arrays.equals(b, 0, PNG_MAGIC.length, PNG_MAGIC, 0, PNG_MAGIC.length);
    }
}
