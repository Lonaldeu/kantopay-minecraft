package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;

/**
 * One row of {@code GET /rewards/pending} - a paid command waiting to run - or of
 * {@code GET /rewards/revocations}, a command that takes a reward back ({@link #revoke}).
 *
 * The {@code command} string is FINAL: the backend has already substituted the
 * delivery target into it, through an allowlist. {@code player} is here to decide
 * WHETHER to run (the hold conditions below), never to build the command from.
 */
final class Delivery {

    final String id;
    final String command;
    final String player;
    final boolean requiresOnline;
    final int sortOrder;
    final int requiredFreeSlots;
    final int delaySeconds;
    final long createdAtMs;
    final String productName;
    final String price;
    final String transaction;
    final boolean testMode;
    // A removal: the order was refunded, charged back or disputed, or a timed package ran out.
    // Acknowledged like a delivery, but never announced and never a sale. reason is the feed's
    // own word for why ("refunded", "chargeback", "disputed", "expired"), null on a grant.
    final boolean revoke;
    final String reason;

    private Delivery(String id, String command, String player, boolean requiresOnline, int sortOrder,
                     int requiredFreeSlots, int delaySeconds, long createdAtMs,
                     String productName, String price, String transaction, boolean testMode,
                     boolean revoke, String reason) {
        this.id = id;
        this.command = command;
        this.player = player;
        this.requiresOnline = requiresOnline;
        this.sortOrder = sortOrder;
        this.requiredFreeSlots = requiredFreeSlots;
        this.delaySeconds = delaySeconds;
        this.createdAtMs = createdAtMs;
        this.productName = productName;
        this.price = price;
        this.transaction = transaction;
        this.testMode = testMode;
        this.revoke = revoke;
        this.reason = reason;
    }

    Delivery withPlayer(String newPlayer) {
        if (newPlayer == null || newPlayer.equals(this.player)) return this;
        return new Delivery(id, command, newPlayer, requiresOnline, sortOrder,
                requiredFreeSlots, delaySeconds, createdAtMs,
                productName, price, transaction, testMode, revoke, reason);
    }

    // Parses one delivery JSON object; null if it has no id (nothing to acknowledge).
    // Shared by the poller and the /purchases delivery-status display.
    static Delivery parse(JsonObject d) {
        return parse(d, false);
    }

    // revoke = a row of /rewards/revocations. Same shape, but that feed sends no holds: there is
    // nothing to wait for, and taking a rank from an offline player is what its commands are for.
    // So there a missing requires_online means run now; one the API does send is still honored.
    static Delivery parse(JsonObject d, boolean revoke) {
        String id = KantoPayApi.optString(d, "id", null);
        if (id == null || id.isEmpty()) return null;
        return new Delivery(
                id,
                KantoPayApi.optString(d, "command", ""),
                KantoPayApi.optString(d, "player", KantoPayApi.optString(d, "buyer_name", null)),
                // Safe default if missing/malformed: hold rather than fire blind. Our own item
                // give always waits: to an offline player it hands over nothing, and acking that
                // as delivered would put a lie in the audit trail.
                KantoPayApi.optBool(d, "requires_online", !revoke)
                        || CommandSafety.isItemGive(KantoPayApi.optString(d, "command", "")),
                KantoPayApi.optInt(d, "sort_order", 0),
                KantoPayApi.optInt(d, "slots", 0),
                KantoPayApi.optInt(d, "delay", 0),
                parseIso(KantoPayApi.optString(d, "created_at", null)),
                KantoPayApi.optString(d, "product_name", KantoPayApi.optString(d, "product", null)),
                KantoPayApi.optString(d, "price", null),
                KantoPayApi.optString(d, "transaction", KantoPayApi.optString(d, "order_id", null)),
                // test_mode is PER DELIVERY: true for a probe from the dashboard's Test button.
                // It runs like any other delivery; only the real-sale broadcast skips it.
                KantoPayApi.optBool(d, "test_mode", false),
                revoke,
                revoke ? KantoPayApi.optString(d, "reason", "removed") : null);
    }

    /*
     * The three hold conditions, in one place.
     *
     * Returns null when this delivery can run right now; otherwise a short reason it
     * is being held. Holding is a no-op - skip it, do not acknowledge it, and it comes
     * back on the next poll.
     *
     * On a server this must run on the main thread (it reads presence and inventory).
     * On a proxy there is no main thread and no inventory - see cannotVerifyHere().
     */
    String heldBeforeSlots(Platform p) {
        if (delaySeconds > 0 && createdAtMs > 0) {
            long dueAt = createdAtMs + delaySeconds * 1000L;
            long left = dueAt - System.currentTimeMillis();
            if (left > 0) {
                return "delayed, due in ~" + (left / 1000) + "s";
            }
        }
        if (requiresOnline || requiredFreeSlots > 0) {
            if (player == null || player.isEmpty()) {
                return "requires an online player but names none";
            }
            if (!p.isOnline(player)) {
                return "player '" + player + "' is offline";
            }
        }
        return null;
    }

    String heldReason(Platform p) {
        String pre = heldBeforeSlots(p);
        if (pre != null) {
            return pre;
        }
        // slots: hold an item delivery until the player has room, so the reward is not
        // voided into a full inventory. Needs them online to inspect it.
        if (requiredFreeSlots > 0) {
            int free = p.freeSlots(player);
            if (free < 0) {
                return "needs " + requiredFreeSlots + " free slot(s), which cannot be checked from here";
            }
            if (free < requiredFreeSlots) {
                return "needs " + requiredFreeSlots + " free slot(s), player has " + free;
            }
        }
        return null;
    }

    // True when room is the only thing holding this delivery: it is due, its player is online
    // here, and their inventory has fewer free slots than it needs. The one hold a buyer can
    // fix themselves, so the poller tells them (a proxy, which cannot look, never says so).
    boolean waitingForSpace(Platform p) {
        if (requiredFreeSlots <= 0 || player == null || !p.isOnline(player)) return false;
        if (delaySeconds > 0 && createdAtMs > 0
                && createdAtMs + delaySeconds * 1000L > System.currentTimeMillis()) return false;
        int free = p.freeSlots(player);
        return free >= 0 && free < requiredFreeSlots;
    }

    // True when this delivery can never run on this platform: it needs an inventory
    // check and the platform has no inventories (a proxy). The poller warns about these
    // once, because otherwise they sit "held" forever with only a debug line to say why.
    boolean cannotVerifyHere(Platform p) {
        return requiredFreeSlots > 0 && player != null && p.isOnline(player) && p.freeSlots(player) < 0;
    }

    // Human-readable status for /purchases (raw &-coded text; the caller colourizes).
    // Same threading rule as heldReason().
    String statusLine(KantoPayCore core) {
        return statusLine(core, core.platform.requiresAsyncSlotCheck() ? -1 : core.platform.freeSlots(player));
    }

    String statusLine(KantoPayCore core, int knownFreeSlots) {
        Platform p = core.platform;
        if (delaySeconds > 0 && createdAtMs > 0) {
            long left = createdAtMs + delaySeconds * 1000L - System.currentTimeMillis();
            if (left > 0) {
                return Chat.fmt(core.text("status-scheduled", "&9scheduled &7(due in {seconds}s)"),
                        "{seconds}", String.valueOf(left / 1000));
            }
        }
        boolean online = player != null && p.isOnline(player);
        if (requiresOnline && !online) {
            return core.text("status-offline", "&ewaiting &7(you're offline / join to claim)");
        }
        if (requiredFreeSlots > 0) {
            if (!online) {
                return Chat.fmt(core.text("status-need-slots-offline", "&ewaiting &7(needs {slots} free slots; offline)"),
                        "{slots}", String.valueOf(requiredFreeSlots));
            }
            if (knownFreeSlots < 0) {
                return Chat.fmt(core.text("status-need-slots-checking", "&ewaiting &7(needs {slots} free slot(s))"),
                        "{slots}", String.valueOf(requiredFreeSlots));
            }
            if (knownFreeSlots < requiredFreeSlots) {
                return Chat.fmt(core.text("status-need-slots", "&ewaiting &7(needs {slots} free slots, you have {free})"),
                        "{slots}", String.valueOf(requiredFreeSlots), "{free}", String.valueOf(knownFreeSlots));
            }
        }
        return core.text("status-ready", "&aready &7(delivering shortly)");
    }

    // Short label for chat: the product name, else the head of the id.
    String label() {
        if (productName != null && !productName.isEmpty()) {
            return Chat.sanitize(productName);
        }
        return id.substring(0, Math.min(8, id.length()));
    }

    // Parses an ISO-8601 timestamp (e.g. "2026-06-24T17:56:00Z") to epoch millis;
    // returns 0 if absent/unparseable.
    static long parseIso(String s) {
        if (s == null || s.isEmpty()) return 0L;
        try {
            return java.time.Instant.parse(s).toEpochMilli();
        } catch (Exception e) {
            try {
                return java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli();
            } catch (Exception e2) {
                return 0L;
            }
        }
    }
}
