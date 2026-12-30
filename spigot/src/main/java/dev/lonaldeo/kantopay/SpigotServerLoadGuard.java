package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;

/**
 * Isolated listener for {@link ServerLoadEvent} (Spigot 1.13+).
 *
 * Kept out of {@link KantoPayPlugin} so Bukkit 1.8-1.12 servers never see the
 * missing event class at load time. When present, calls {@link KantoPayCore#markServerReady()}
 * once plugins and worlds finish booting so deferred deliveries dispatch safely.
 */
final class SpigotServerLoadGuard {

    private SpigotServerLoadGuard() {
    }

    static void register(final KantoPayPlugin plugin) {
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onServerLoad(ServerLoadEvent event) {
                if (event.getType() == ServerLoadEvent.LoadType.STARTUP) {
                    plugin.core.markServerReady();
                }
            }
        }, plugin);
    }
}
