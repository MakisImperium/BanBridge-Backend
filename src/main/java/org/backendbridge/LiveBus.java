package org.backendbridge;

import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-Memory-Eventbus für Server-Sent Events.
 *
 * <p>Zwei getrennte Kanäle:</p>
 * <ul>
 *   <li>Admin-Oberfläche: {@link #publishInvalidate(String...)} an alle eingeloggten Browser.</li>
 *   <li>Spielserver: {@link #publishToServer(String, String)} nur an den adressierten Server,
 *       {@link #publishToAllServers(String)} an alle verbundenen Server.</li>
 * </ul>
 */
public final class LiveBus {

    private LiveBus() {}

    private static final AtomicLong SUB_IDS = new AtomicLong(1);
    private static final Map<Long, Subscriber> ADMIN_SUBS = new ConcurrentHashMap<>();
    private static final Map<Long, Subscriber> SERVER_SUBS = new ConcurrentHashMap<>();

    public static Subscriber subscribe() {
        Subscriber s = new Subscriber(SUB_IDS.getAndIncrement(), null);
        ADMIN_SUBS.put(s.id, s);
        return s;
    }

    public static Subscriber subscribeServer(String serverKey) {
        Subscriber s = new Subscriber(SUB_IDS.getAndIncrement(), serverKey);
        SERVER_SUBS.put(s.id, s);
        return s;
    }

    public static void unsubscribe(Subscriber s) {
        if (s == null) return;
        ADMIN_SUBS.remove(s.id);
        SERVER_SUBS.remove(s.id);
        s.close();
    }

    public static int serverConnections(String serverKey) {
        int n = 0;
        for (Subscriber s : SERVER_SUBS.values()) if (s.serverKey.equals(serverKey)) n++;
        return n;
    }

    public static void publishInvalidate(String... targets) {
        var list = new java.util.ArrayList<String>();
        if (targets != null) {
            for (String t : targets) if (t != null && !t.isBlank()) list.add(t.trim().toLowerCase());
        }
        SseEvent ev = new SseEvent("invalidate", Json.write(Map.of("targets", list)));
        for (Subscriber s : ADMIN_SUBS.values()) s.offer(ev);
    }

    /** Hinweis an einen Spielserver, z. B. "commands": er holt die Daten dann über die bestehenden Endpunkte. */
    public static void publishToServer(String serverKey, String event) {
        if (serverKey == null || serverKey.isBlank()) return;
        SseEvent ev = new SseEvent(event, Json.write(Map.of("serverKey", serverKey)));
        for (Subscriber s : SERVER_SUBS.values()) if (s.serverKey.equals(serverKey)) s.offer(ev);
    }

    public static void publishToAllServers(String event) {
        SseEvent ev = new SseEvent(event, "{}");
        for (Subscriber s : SERVER_SUBS.values()) s.offer(ev);
    }

    public static final class Subscriber implements AutoCloseable {
        private final long id;
        private final String serverKey;
        private final BlockingQueue<SseEvent> q = new LinkedBlockingQueue<>(500);
        private volatile boolean closed;

        private Subscriber(long id, String serverKey) {
            this.id = id;
            this.serverKey = serverKey == null ? "" : serverKey;
        }

        public long id() { return id; }

        void offer(SseEvent e) {
            if (!closed) q.offer(e);
        }

        public SseEvent poll(long timeoutMillis) throws InterruptedException {
            if (closed) return null;
            return q.poll(timeoutMillis, TimeUnit.MILLISECONDS);
        }

        @Override public void close() {
            closed = true;
            q.clear();
        }
    }

    public record SseEvent(String event, String dataJson) {}
}
