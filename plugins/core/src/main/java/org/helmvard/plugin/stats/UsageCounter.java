package org.helmvard.plugin.stats;

import org.helmvard.plugin.api.StatsBatchRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Zählt Aufenthalt pro Welt und Aufrufe pro Befehl, nur als Summen ohne Spielerbezug.
 * Wird mit dem Stats-Batch verschickt und bei Fehlern wieder aufgefüllt.
 */
public final class UsageCounter {

    private final Map<String, LongAdder> worlds = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> commands = new ConcurrentHashMap<>();

    public void addWorld(String world, long seconds) {
        if (world == null || world.isBlank() || seconds <= 0) return;
        worlds.computeIfAbsent(world, k -> new LongAdder()).add(seconds);
    }

    /** Nur der Befehlsname, nie Argumente (könnten Nachrichten oder Namen enthalten). */
    public void addCommand(String label) {
        if (label == null || label.isBlank()) return;
        commands.computeIfAbsent(label, k -> new LongAdder()).increment();
    }

    public List<StatsBatchRequest.WorldTime> drainWorlds() {
        List<StatsBatchRequest.WorldTime> out = new ArrayList<>();
        worlds.forEach((k, v) -> {
            long s = v.sumThenReset();
            if (s > 0) out.add(new StatsBatchRequest.WorldTime(k, s));
        });
        return out;
    }

    public List<StatsBatchRequest.CommandUse> drainCommands() {
        List<StatsBatchRequest.CommandUse> out = new ArrayList<>();
        commands.forEach((k, v) -> {
            long n = v.sumThenReset();
            if (n > 0) out.add(new StatsBatchRequest.CommandUse(k, n));
        });
        return out;
    }

    public void requeue(StatsBatchRequest batch) {
        if (batch == null) return;
        if (batch.worlds() != null) batch.worlds().forEach(w -> addWorld(w.world(), w.seconds()));
        if (batch.commands() != null) {
            batch.commands().forEach(c -> commands.computeIfAbsent(c.command(), k -> new LongAdder()).add(c.count()));
        }
    }
}
