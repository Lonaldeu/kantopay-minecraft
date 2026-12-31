package dev.lonaldeo.kantopay;

import java.util.List;
import java.util.Locale;

/**
 * The one place a placeholder key is turned into a value.
 *
 * Two frontends share it - {@link KantoPayPlaceholders} (PlaceholderAPI) and
 * {@link KantoPayMiniPlaceholders} (MiniPlaceholders) - so the two can never drift into
 * reporting different numbers for the same thing.
 *
 * Every branch is a plain read from {@link StatsCache}. Both frontends resolve on the main
 * thread, and scoreboard plugins ask many times per second, so nothing here may block or
 * make a request.
 */
final class Placeholders {

    private Placeholders() {
    }

    /**
     * @param playerName the viewer, or null for a global/console context
     * @param key        the placeholder minus the {@code kantopay_} prefix
     * @return the value, or null if the key is unknown (frontends leave unknown text alone)
     */
    static String resolve(KantoPayCore core, String playerName, String key) {
        if (key == null) return null;
        String p = key.toLowerCase(Locale.ROOT);
        StatsCache stats = core.stats;

        // Plugin health & session: always available, needs no stats fetch
        switch (p) {
            case "connected":            return String.valueOf(core.isConnected());
            case "suspended":            return String.valueOf(core.isSuspended());
            case "store":                return core.getStoreName();
            case "server":               return core.getServerName();
            case "status":               return core.getLastPollStatus();
            case "pending_acks":         return String.valueOf(core.getPendingAckCount());
            case "consecutive_failures": return String.valueOf(core.getConsecutiveFailures());
            case "mode":                 return core.testMode ? "test" : "live";
            case "sse":                  return core.stream.placeholderState();
            case "session_promo":        return sessionVal(core, playerName, 0);
            case "session_giftcard":     return sessionVal(core, playerName, 1);
            case "session_gift":         return sessionVal(core, playerName, 2);
            default:
                break;
        }

        if (!stats.enabled()) return null;

        if (p.startsWith("goal_")) return goal(stats, p.substring(5));
        if (p.equals("recent_count")) return String.valueOf(stats.recent().size());
        if (p.startsWith("top_")) return top(stats, p.substring(4));
        if (p.startsWith("recent_")) return recent(stats, p.substring(7));
        if (p.startsWith("player_")) return player(stats, playerName, p.substring(7));
        return null;
    }

    private static String goal(StatsCache stats, String field) {
        StatsCache.Goal g = stats.goal();
        if (g == null) return stats.loading();
        switch (field) {
            case "revenue":  return g.formattedRevenue != null ? g.formattedRevenue : stats.money(g.revenue);
            case "orders":   return String.valueOf(g.orders);
            case "period":   return g.period;
            case "target":   return g.target == null ? stats.none()
                    : (g.formattedTarget != null ? g.formattedTarget : stats.money(g.target));
            case "progress": return g.progress == null ? stats.none()
                    : (g.formattedProgress != null ? g.formattedProgress
                            : String.format(Locale.ROOT, "%.1f", g.progress));
            case "remaining":
                if (g.target == null) return stats.none();
                return g.formattedRemaining != null ? g.formattedRemaining
                        : stats.money(Math.max(0, g.target - g.revenue));
            case "bar":
                return g.progress == null ? stats.none()
                        : (g.formattedBar != null ? g.formattedBar : stats.bar(g.progress));
            default:
                return null;
        }
    }

    // "1_name" / "1_spent" / "1_orders" - 1-based, so index 1 is the leader.
    private static String top(StatsCache stats, String rest) {
        int sep = rest.indexOf('_');
        if (sep <= 0 || sep + 1 >= rest.length()) return null;
        int idx = parseIndex(rest.substring(0, sep));
        String field = rest.substring(sep + 1);
        List<StatsCache.Customer> list = stats.top();
        if (idx < 1) return null;
        if (idx > list.size()) return stats.none();
        StatsCache.Customer c = list.get(idx - 1);
        switch (field) {
            case "name":   return c.player.isEmpty() ? stats.none() : c.player;
            case "spent":  return c.formattedSpent != null ? c.formattedSpent : stats.money(c.spent);
            case "orders": return String.valueOf(c.orders);
            default:       return null;
        }
    }

    private static String recent(StatsCache stats, String rest) {
        int sep = rest.indexOf('_');
        if (sep <= 0 || sep + 1 >= rest.length()) return null;
        int idx = parseIndex(rest.substring(0, sep));
        String field = rest.substring(sep + 1);
        List<StatsCache.Payment> list = stats.recent();
        if (idx < 1) return null;
        if (idx > list.size()) return stats.none();
        StatsCache.Payment pay = list.get(idx - 1);
        switch (field) {
            case "player":  return pay.player.isEmpty() ? stats.none() : pay.player;
            case "product": return pay.product.isEmpty() ? stats.none() : pay.product;
            case "amount":  return pay.formattedAmount != null ? pay.formattedAmount : stats.money(pay.amount);
            case "method":  return pay.method.isEmpty() ? stats.none() : pay.method;
            default:        return null;
        }
    }

    private static String player(StatsCache stats, String playerName, String field) {
        if (playerName == null || playerName.isEmpty()) return stats.none();
        StatsCache.PlayerStats s = stats.player(playerName);
        // Not fetched yet (just joined) - "..." rather than a wrong zero, so a scoreboard
        // never claims someone has spent nothing when it simply does not know.
        if (s == null) return stats.loading();

        // Rank ladders: `owned` is keyed by cumulative_group and holds only the HIGHEST
        // rank on that ladder, so this is the player's rank NOW, not everything they bought.
        if (field.startsWith("rank_order_")) {
            Integer order = s.ownedOrder.get(field.substring(11));
            return order == null ? stats.none() : String.valueOf(order);
        }
        if (field.startsWith("rank_")) {
            String name = s.ownedProduct.get(field.substring(5));
            return name == null || name.isEmpty() ? stats.none() : name;
        }
        switch (field) {
            case "found":      return String.valueOf(s.found);
            case "orders":     return String.valueOf(s.orders);
            case "spent":      return s.formattedSpent != null ? s.formattedSpent : stats.money(s.spent);
            case "first_paid": return s.firstPaidAt.isEmpty() ? stats.none() : s.firstPaidAt;
            case "last_paid":  return s.lastPaidAt.isEmpty() ? stats.none() : s.lastPaidAt;
            default:           return null;
        }
    }

    private static String sessionVal(KantoPayCore core, String playerName, int which) {
        if (playerName == null || playerName.isEmpty() || core.shop == null) return "";
        ShopEngine.BuyerSession s = core.shop.existingSession(playerName);
        if (s == null) return "";
        String v = which == 0 ? s.promoCode : which == 1 ? s.giftCardCode : s.giftRecipient;
        return v == null ? "" : v;
    }

    private static int parseIndex(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
