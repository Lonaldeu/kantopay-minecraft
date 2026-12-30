package dev.lonaldeo.kantopay.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Notification event fired after a refund, chargeback, dispute, or expiry removal runs.
 * Cannot be cancelled; the player may be offline. Added in 3.7.2.
 */
public final class KantoPayRemovalEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final String player;
    private final String product;
    private final String command;
    private final String transaction;
    private final String reason;
    private final boolean removed;
    private final String error;

    public KantoPayRemovalEvent(String player, String product, String command, String transaction,
                                String reason, boolean removed, String error) {
        this.player = player;
        this.product = product;
        this.command = command;
        this.transaction = transaction;
        this.reason = reason;
        this.removed = removed;
        this.error = error;
    }

    /** The player the reward is taken from, as the API gave the name. They may be offline. */
    public String getPlayerName() {
        return player;
    }

    /** The product name, or the removal's short id when the product had no name. */
    public String getProduct() {
        return product;
    }

    /** The removal command that ran, after variable substitution. */
    public String getCommand() {
        return command;
    }

    /** The store order the reward came from, or null. The same id its delivery event carried. */
    public String getTransaction() {
        return transaction;
    }

    /** Why, in KantoPay's own word: "refunded", "chargeback", "disputed", "expired" or "removed". */
    public String getReason() {
        return reason;
    }

    /** False when the removal command threw or was blocked; the reward may still be in place. */
    public boolean isRemoved() {
        return removed;
    }

    /** Why the removal failed, or null when it ran. */
    public String getError() {
        return error;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
