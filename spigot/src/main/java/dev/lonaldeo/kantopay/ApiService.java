package dev.lonaldeo.kantopay;

import dev.lonaldeo.kantopay.api.KantoPayAPI;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@link KantoPayAPI} another plugin gets from the Bukkit services manager.
 *
 * A thin, deliberate surface: it delegates to the same code the plugin's own commands
 * use, so a consumer can never reach a path the plugin does not already support, and
 * nothing internal leaks into the published interface.
 */
final class ApiService implements KantoPayAPI {

    private final KantoPayPlugin plugin;

    ApiService(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    @Override public boolean isConnected() { return plugin.core.isConnected(); }
    @Override public boolean isTestMode() { return plugin.core.isTestMode(); }
    @Override public String storeName() { return plugin.core.getStoreName(); }
    @Override public String serverName() { return plugin.core.getServerName(); }
    @Override public String version() { return plugin.version(); }

    // The placeholder resolver itself, so the API and %kantopay_...% can never disagree.
    @Override public String value(String name) { return Placeholders.resolve(plugin.core, null, name); }

    @Override
    public String value(Player player, String name) {
        return Placeholders.resolve(plugin.core, player == null ? null : player.getName(), name);
    }

    @Override
    public List<ItemDefinition> items() {
        return new ArrayList<>(plugin.core.items.all());
    }

    @Override
    public ItemDefinition item(String id) {
        return plugin.core.items.get(id);
    }

    @Override
    public int giveItem(Player player, String itemId) {
        if (player == null || itemId == null) return 0;
        return plugin.items.giveTo(player, itemId, "api:" + player.getName());
    }

    @Override
    public void startPurchase(Player player, String productId) {
        if (player == null || productId == null) return;
        plugin.shop.startPurchase(player, productId, null);
    }

    @Override
    public void startGiftPurchase(Player buyer, String recipientName, String productId) {
        if (buyer == null || recipientName == null || productId == null) return;
        plugin.shop.startGiftPurchase(buyer, recipientName, productId);
    }
}
