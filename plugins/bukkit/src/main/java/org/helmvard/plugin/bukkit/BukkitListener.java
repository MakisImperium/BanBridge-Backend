package org.helmvard.plugin.bukkit;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.helmvard.plugin.core.HelmvardCore;
import org.helmvard.plugin.core.PlayerRef;

/** Events, die Spigot und Paper gleich liefern. Chat registriert jede Plattform selbst (Spigot und Paper unterscheiden sich). */
public final class BukkitListener implements Listener {

    private final HelmvardCore core;
    private final BukkitPlatform platform;

    public BukkitListener(HelmvardCore core, BukkitPlatform platform) {
        this.core = core;
        this.platform = platform;
    }

    /** Vor dem Betreten prüfen, läuft asynchron; der Bann-Cache ist dafür threadsicher. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        String ip = event.getAddress() == null ? null : event.getAddress().getHostAddress();
        var ref = new PlayerRef(platform.id(event.getUniqueId()), event.getName(), ip, null, null, null);
        core.loginDenied(ref).ifPresent(msg -> event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, msg));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        core.commandDenied(event.getMessage(), false).ifPresent(msg -> {
            event.setCancelled(true);
            event.getPlayer().sendMessage(msg);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        core.commandDenied(event.getCommand(), true).ifPresent(msg -> event.setCancelled(true));
    }

    /** Zweite Prüfung mit dem fertigen Spieler: beim Pre-Login kennt Floodgate die XUID evtl. noch nicht. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        PlayerRef ref = platform.ref(event.getPlayer());
        var denied = core.loginDenied(ref);
        if (denied.isPresent()) {
            platform.kick(ref, denied.get());
            return;
        }
        core.onJoin(ref);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        core.onQuit(platform.ref(event.getPlayer()));
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        Player killer = victim.getKiller();
        core.onDeath(platform.ref(victim), killer == null ? null : platform.ref(killer));
    }
}
