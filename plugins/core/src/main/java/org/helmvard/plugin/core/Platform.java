package org.helmvard.plugin.core;

import org.helmvard.plugin.api.InventoryRequest;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Alles, was der Kern vom Server braucht. Jede Plattform (Nukkit, PNX, Spigot, Paper, Geyser) liefert einen Adapter.
 * Zeiten in Ticks (20 je Sekunde).
 */
public interface Platform {

    Logger logger();

    /** Stellt die Konsole §-Farbcodes dar? Sonst loggt der Kern ohne Farben. */
    boolean consoleColors();

    /** Datenordner des Plugins (config.yml, Bann-Cache). */
    Path dataFolder();

    List<PlayerRef> onlinePlayers();

    /** Nur die Anzahl, ohne Spielerdaten zu sammeln (läuft für Metriken außerhalb des Haupt-Threads). */
    default int playerCount() {
        return onlinePlayers().size();
    }

    void kick(PlayerRef player, String reason);

    void message(PlayerRef player, String text);

    void title(PlayerRef player, String title, String subtitle);

    void runSync(Runnable task);

    void runLaterSync(Runnable task, long delayTicks);

    void repeat(Runnable task, long delayTicks, long periodTicks, boolean async);

    void shutdown();

    int maxPlayers();

    /** Ticks pro Sekunde oder null, wenn die Plattform sie nicht kennt. */
    Double tps();

    /** Gibt es diesen Befehl (Label oder Alias)? */
    boolean isKnownCommand(String label);

    /** Führen beide Labels zum selben Befehl (Aliase)? */
    boolean sameCommand(String label, String other);

    String softwareName();

    String softwareVersion();

    /** Plugins samt Befehlen fürs Panel-Inventar. */
    List<InventoryRequest.PluginEntry> plugins();

    /** Name → eingeschaltet, ohne Helmvard selbst. */
    Map<String, Boolean> pluginStates();

    void setPluginEnabled(String name, boolean enabled);

    /** Kann die Plattform Plugins schalten und Befehle sperren? (Geyser nicht) */
    boolean supportsControls();
}
