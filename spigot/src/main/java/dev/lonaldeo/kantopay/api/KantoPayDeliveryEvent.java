package dev.lonaldeo.kantopay.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired once for every delivery KantoPay records - delivered, failed, or blocked - at the
 * moment it is written to the audit trail and acknowledged to the API.
 *
 * It is a notification, not a hook: the command has already run and the acknowledgment
 * is on its way, so the event cannot be cancelled and changing its fields changes
 * nothing. Use it to say thank you, update a scoreboard, or write your own records.
 *
 * Fired on whichever thread dispatched the delivery (the main thread on Spigot/Paper, a
 * region thread on Folia), so treat it like any other synchronous event: do not block.
 */
public final class KantoPayDeliveryEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final String player;
    private final String product;
    private final String command;
    private final String transaction;
    private final boolean delivered;
    private final boolean testMode;
    private final String error;

    public KantoPayDeliveryEvent(String player, String product, String command, String transaction,
                                 boolean delivered, boolean testMode, String error) {
        this.player = player;
        this.product = product;
        this.command = command;
        this.transaction = transaction;
        this.delivered = delivered;
        this.testMode = testMode;
        this.error = error;
    }

    /** The buyer's name as the API gave it. May be null on a malformed delivery. */
    public String getPlayerName() {
        return player;
    }

    /** The product name, or the delivery's short id when the product had no name. */
    public String getProduct() {
        return product;
    }

    /** The console command that ran, after variable substitution. */
    public String getCommand() {
        return command;
    }

    /** The store transaction/order id, or null. */
    public String getTransaction() {
        return transaction;
    }

    /** False when the command threw, was empty, or was blocked by the denylist. */
    public boolean isDelivered() {
        return delivered;
    }

    /** True for a probe from the dashboard's Test button: the command ran, but nobody paid. */
    public boolean isTestMode() {
        return testMode;
    }

    /** Why it failed, or null when it succeeded. */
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
