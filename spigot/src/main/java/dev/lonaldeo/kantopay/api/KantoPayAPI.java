package dev.lonaldeo.kantopay.api;

import dev.lonaldeo.kantopay.ItemDefinition;
import org.bukkit.entity.Player;

import java.util.List;

/**
 * Public service API registered via Bukkit's ServicesManager.
 * Only types in {@code dev.lonaldeo.kantopay.api} and {@link ItemDefinition} are stable.
 * Add KantoPay as a compileOnly/provided dependency with {@code softdepend: [KantoPay]}.
 */
public interface KantoPayAPI {

    /** Installed KantoPay plugin version. Added in 3.7.2. */
    String version();

    /**
     * Cached server placeholder value (without the {@code %kantopay_} prefix), or null if
     * unknown or disabled. Safe on the main thread; for display only. Added in 3.7.2.
     */
    String value(String name);

    /**
     * Cached per-player placeholder value (e.g. {@code player_spent}, {@code player_rank_<group>}).
     * Added in 3.7.2.
     */
    String value(Player player, String name);

    /** True once the handshake with the KantoPay API has succeeded. */
    boolean isConnected();

    /** True when KantoPay is connected in website Test Mode (no real charges, dev test orders). */
    boolean isTestMode();

    /** The store this server is selling for, or "?" before the handshake. */
    String storeName();

    /** The server's name in the dashboard, or "?" before the handshake. */
    String serverName();

    /** Every item in the server's catalog, kits included. Never null; a copy, safe to keep. */
    List<ItemDefinition> items();

    /** One catalog entry by id, or null. */
    ItemDefinition item(String id);

    /**
     * Gives a catalog item (or every item of a kit) to a player, stamped as delivered so
     * {@code /kantopay item scan} can find it. What does not fit drops at their feet.
     *
     * @return the number of items given, or 0 if the id is unknown
     */
    int giveItem(Player player, String itemId);

    /**
     * Starts a purchase for a product from the dashboard catalog and sends the player
     * their checkout link, the same flow as {@code /buy}. Asynchronous: the link arrives
     * in chat when the API answers.
     */
    void startPurchase(Player player, String productId);

    /**
     * Starts a gift purchase where {@code buyer} pays for a product delivered to
     * {@code recipientName}, sending {@code buyer} their checkout link asynchronously.
     */
    void startGiftPurchase(Player buyer, String recipientName, String productId);
}
