package org.helmvard.plugin.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.helmvard.plugin.bukkit.BukkitPlatform;
import org.helmvard.plugin.core.PlayerRef;

/** Paper: Texte als Adventure-Komponenten, TPS und CommandMap über die Paper-API. */
final class PaperPlatform extends BukkitPlatform {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();

    PaperPlatform(JavaPlugin plugin) {
        super(plugin);
    }

    static Component text(String legacy) {
        return LEGACY.deserialize(legacy == null ? "" : legacy);
    }

    @Override public void kick(PlayerRef p, String reason) { ((Player) p.handle()).kick(text(reason)); }
    @Override public void message(PlayerRef p, String text) { ((Player) p.handle()).sendMessage(text(text)); }
    @Override public void title(PlayerRef p, String title, String subtitle) { ((Player) p.handle()).showTitle(Title.title(text(title), text(subtitle))); }
    @Override public Double tps() { return Bukkit.getTPS()[0]; }
    @Override public boolean isKnownCommand(String label) { return Bukkit.getCommandMap().getCommand(label) != null; }

    @Override
    public boolean sameCommand(String label, String other) {
        var a = Bukkit.getCommandMap().getCommand(label);
        return a != null && a == Bukkit.getCommandMap().getCommand(other);
    }
}
