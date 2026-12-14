package org.backendbridge;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bremst Passwort-Raten am Admin-Login.
 *
 * <p>Gezählt werden Fehlversuche je Schlüssel (IP sowie IP+Benutzername) in einem gleitenden Fenster.
 * Ist das Limit erreicht, ist der Schlüssel bis zum Ende des Fensters gesperrt. Ein erfolgreicher Login
 * setzt den IP+Benutzer-Zähler zurück.</p>
 *
 * <p>shortcut: nur im Speicher eines Prozesses; bei mehreren Backend-Instanzen hinter einem Loadbalancer
 * in die Datenbank oder Redis verlagern.</p>
 */
public final class LoginThrottle {

    private final int maxFailures;
    private final Duration window;
    private final Clock clock;
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    public LoginThrottle(int maxFailures, Duration window, Clock clock) {
        this.maxFailures = maxFailures;
        this.window = window;
        this.clock = clock;
    }

    public boolean isBlocked(String key) {
        Deque<Long> d = failures.get(key);
        if (d == null) return false;
        synchronized (d) {
            prune(d);
            return d.size() >= maxFailures;
        }
    }

    public void recordFailure(String key) {
        Deque<Long> d = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (d) {
            prune(d);
            d.addLast(clock.millis());
        }
    }

    public void reset(String key) {
        failures.remove(key);
    }

    /** Entfernt leere Einträge, damit die Map nicht unbegrenzt wächst. */
    public void sweep() {
        failures.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                prune(e.getValue());
                return e.getValue().isEmpty();
            }
        });
    }

    private void prune(Deque<Long> d) {
        long cutoff = clock.millis() - window.toMillis();
        while (!d.isEmpty() && d.peekFirst() < cutoff) d.removeFirst();
    }
}
