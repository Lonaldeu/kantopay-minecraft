package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandSendEvent;

/**
 * Isolated listener for {@link PlayerCommandSendEvent} (Spigot 1.13+).
 *
 * Kept out of {@link KantoPayPlugin} so Bukkit 1.8-1.12 servers never see the missing event class
 * at load time. Hides {@code /kantopay} and {@code /kp} from players who lack admin/item access,
 * strips {@code kantopay:*} namespace duplicates, and hides redundant {@code /kpbuy}, {@code /cart},
 * and {@code /renew} entries when {@code /buy} (or a custom {@code buy-command}) is registered.
 */
final class SpigotCommandSendGuard {

    private SpigotCommandSendGuard() {
    }

    static void register(final KantoPayPlugin plugin) {
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onCommandSend(PlayerCommandSendEvent event) {
                Player p = event.getPlayer();
                boolean isAdmin = p.hasPermission("kantopay.admin");
                boolean isItemStaff = p.hasPermission("kantopay.item");
                boolean canBuy = p.hasPermission("kantopay.buy");
                boolean canPurchases = p.hasPermission("kantopay.purchases") || p.hasPermission("kantopay.purchases.others");
                boolean canRedeliver = p.hasPermission("kantopay.redeliver") || p.hasPermission("kantopay.redeliver.others");
                boolean primaryBuyActive = plugin.dynamicCommands.hasActiveBuyCommand();
                boolean shopConnected = plugin.core.isConnected();
                String ns = plugin.getName();
                event.getCommands().removeIf(cmd -> {
                    if (CommandHelp.shouldHideRootCommand(cmd, ns, isAdmin, isItemStaff, primaryBuyActive, shopConnected)) {
                        return true;
                    }
                    String lower = cmd.toLowerCase(java.util.Locale.ROOT);
                    return ("kpbuy".equals(lower) && !canBuy)
                            || ("purchases".equals(lower) && !canPurchases)
                            || ("redeliver".equals(lower) && !canRedeliver);
                });
            }
        }, plugin);
    }
}
