package org.helmvard.plugin.bukkit;

import java.util.ArrayDeque;

/**
 * Eigene TPS-Messung für Server ohne getTPS() (Spigot): {@link #sample} läuft alle 20 Ticks im Haupt-Thread,
 * aus der echten Dauer ergibt sich die Tickrate. Mittel über die letzte Minute, wie Papers 1-Minuten-Wert.
 */
final class TpsMeter {

    private static final int WINDOW = 60;
    private static final double TICKS_PER_SAMPLE = 20.0;

    private final ArrayDeque<Long> intervals = new ArrayDeque<>();
    private long last = Long.MIN_VALUE;
    private long sum;

    synchronized void sample(long nanoTime) {
        if (last != Long.MIN_VALUE) {
            long d = nanoTime - last;
            intervals.addLast(d);
            sum += d;
            if (intervals.size() > WINDOW) sum -= intervals.removeFirst();
        }
        last = nanoTime;
    }

    /** Ticks pro Sekunde, höchstens 20; null, solange noch kein Intervall gemessen ist. */
    synchronized Double tps() {
        if (intervals.isEmpty() || sum <= 0) return null;
        double seconds = sum / 1e9;
        return Math.min(20.0, TICKS_PER_SAMPLE * intervals.size() / seconds);
    }
}
