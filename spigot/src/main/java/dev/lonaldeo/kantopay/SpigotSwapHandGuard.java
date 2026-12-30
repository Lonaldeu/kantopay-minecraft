package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;

/**
 * Isolated listener for {@link PlayerSwapHandItemsEvent} (Spigot 1.9+).
 *
 * Prevents swapping a KantoPay QR map into the off-hand slot and dismisses it instead.
 */
final class SpigotSwapHandGuard {

    private SpigotSwapHandGuard() {
    }

    static void register(final KantoPayPlugin plugin) {
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler(ignoreCancelled = true)
            public void onSwapHand(PlayerSwapHandItemsEvent event) {
                if (QrMapSpigot.isQrItem(event.getMainHandItem())
                        || QrMapSpigot.isQrItem(event.getOffHandItem())) {
                    event.setCancelled(true);
                    Player p = event.getPlayer();
                    plugin.qrMap.dismiss(p);
                }
            }
        }, plugin);
    }
}
