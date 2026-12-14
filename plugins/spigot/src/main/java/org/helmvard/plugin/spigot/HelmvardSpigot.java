package org.helmvard.plugin.spigot;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.helmvard.plugin.bukkit.BukkitListener;
import org.helmvard.plugin.bukkit.BukkitPlatform;
import org.helmvard.plugin.core.HelmvardCore;

/** Spigot: Bukkit-Schicht plus Spigot-Chat-Event. */
public final class HelmvardSpigot extends JavaPlugin implements Listener {

    private HelmvardCore core;
    private BukkitPlatform platform;

    @Override
    public void onEnable() {
        platform = new BukkitPlatform(this);
        core = new HelmvardCore(platform);
        try {
            core.start();
        } catch (Exception e) {
            getLogger().severe("Helmvard could not start: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(new BukkitListener(core, platform), this);
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        if (core != null) core.stop();
    }

    /** Läuft asynchron; die Mute-Liste ist threadsicher. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncPlayerChatEvent event) {
        core.chatDenied(platform.ref(event.getPlayer())).ifPresent(msg -> {
            event.setCancelled(true);
            event.getPlayer().sendMessage(msg);
        });
    }
}
