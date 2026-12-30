package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 5-row chest GUI displaying the community store goal, top 10 supporters with player heads,
 * and the 5 most recent purchases ({@code /buy top}).
 */
final class TopGui implements KantoPayGui {

    static final int REFRESH_SLOT = 38;
    static final int BACK_SLOT = 40;
    static final int STORE_SLOT = 42;

    private static final int[] TOP_SLOTS = {11, 12, 13, 14, 15, 20, 21, 22, 23, 24};
    private static final int[] RECENT_SLOTS = {29, 30, 31, 32, 33};

    private Inventory inventory;

    private TopGui() {}

    static TopGui build(KantoPayPlugin plugin, Player viewer) {
        TopGui gui = new TopGui();
        String store = plugin.core.storeName == null || plugin.core.storeName.isEmpty()
                ? "Store" : Chat.sanitize(plugin.core.storeName);
        Inventory inv = Bukkit.createInventory(gui, 45, KantoPayGui.fitTitle("&8Top Supporters &7(" + store + ")"));
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int i = 0; i < 45; i++) inv.setItem(i, fill);

        // Slot 4: Store goal
        StatsCache.Goal goal = plugin.core.stats.goal();
        ItemStack star = new ItemStack(Material.NETHER_STAR);
        List<String> gLore = new ArrayList<>();
        if (goal == null) {
            gLore.add("&7No goal data loaded yet.");
        } else {
            String cur = currencyPrefix(plugin, goal);
            String period = goal.period == null || goal.period.isEmpty() ? "month" : goal.period;
            gLore.add("&7Period: &f" + period);
            if (goal.target != null && goal.target > 0) {
                double pct = goal.progress != null ? goal.progress : Math.min(100.0, (goal.revenue * 100.0) / goal.target);
                gLore.add(plugin.core.stats.bar(pct) + " &a" + String.format(Locale.ROOT, "%.1f%%", pct));
                gLore.add("&a" + cur + String.format(Locale.ROOT, "%,.2f", goal.revenue)
                        + " &7/ &f" + cur + String.format(Locale.ROOT, "%,.2f", goal.target));
            } else {
                gLore.add("&aRevenue: &f" + cur + String.format(Locale.ROOT, "%,.2f", goal.revenue));
            }
            gLore.add("&7Orders: &f" + goal.orders);
        }
        star = KantoPayGui.styled(star, "&6&lCommunity Store Goal", gLore);
        ItemMeta sm = star.getItemMeta();
        if (sm != null) {
            MenuGui.applyGlint(sm);
            star.setItemMeta(sm);
        }
        inv.setItem(4, star);

        // Top 10 supporters
        List<StatsCache.Customer> top = plugin.core.stats.top();
        for (int i = 0; i < TOP_SLOTS.length; i++) {
            int slot = TOP_SLOTS[i];
            if (i < top.size()) {
                StatsCache.Customer c = top.get(i);
                String name = Chat.sanitize(c.player == null || c.player.isEmpty() ? "Anonymous" : c.player);
                String prefix = i == 0 ? "&6&l#1 " : i == 1 ? "&f&l#2 " : i == 2 ? "&c&l#3 " : "&e#" + (i + 1) + " ";
                ItemStack head = KantoPayGui.styled(MenuGui.baseItem("PLAYER_HEAD", Material.PAPER),
                        prefix + "&f" + name,
                        "&aSpent: &f" + plugin.core.stats.money(c.spent),
                        "&7Orders: &f" + c.orders);
                ItemMeta hm = head.getItemMeta();
                if (hm instanceof SkullMeta && c.player != null) {
                    MenuGui.applyHead((SkullMeta) hm, c.player);
                    head.setItemMeta(hm);
                }
                inv.setItem(slot, head);
            } else {
                inv.setItem(slot, KantoPayGui.styled(MenuGui.baseItem("SKELETON_SKULL", Material.PAPER),
                        "&8#" + (i + 1) + " Empty",
                        "&7Support the store to appear here!"));
            }
        }

        // Recent 5 purchases
        List<StatsCache.Payment> recent = plugin.core.stats.recent();
        for (int i = 0; i < RECENT_SLOTS.length; i++) {
            if (i >= recent.size()) break;
            StatsCache.Payment p = recent.get(i);
            inv.setItem(RECENT_SLOTS[i], KantoPayGui.styled(new ItemStack(Material.EMERALD),
                    "&e" + Chat.sanitize(p.player == null ? "Someone" : p.player),
                    "&7Bought: &f" + Chat.sanitize(p.product == null ? "Item" : p.product),
                    "&aAmount: &f" + plugin.core.stats.money(p.amount)));
        }

        // Navigation row
        inv.setItem(REFRESH_SLOT, KantoPayGui.styled(new ItemStack(Material.COMPASS),
                "&aRefresh", "&7Fetch latest leaderboard data"));
        inv.setItem(BACK_SLOT, KantoPayGui.styled(new ItemStack(Material.ARROW),
                "&7← Back to Store"));
        inv.setItem(STORE_SLOT, KantoPayGui.styled(new ItemStack(Material.EMERALD),
                "&a&lOpen Store", "&7Browse packages and support us"));

        return gui;
    }

    static String formatBedrockSummary(KantoPayPlugin plugin) {
        StringBuilder sb = new StringBuilder();
        StatsCache.Goal g = plugin.core.stats.goal();
        if (g != null) {
            String cur = currencyPrefix(plugin, g);
            sb.append("§6Goal: ");
            if (g.target != null && g.target > 0) {
                double pct = g.progress != null ? g.progress : Math.min(100.0, (g.revenue * 100.0) / g.target);
                sb.append("§a").append(String.format(Locale.ROOT, "%.1f%%", pct))
                        .append(" §7(").append(cur).append(String.format(Locale.ROOT, "%,.0f", g.revenue))
                        .append(" / ").append(cur).append(String.format(Locale.ROOT, "%,.0f", g.target)).append(")\n\n");
            } else {
                sb.append("§a").append(cur).append(String.format(Locale.ROOT, "%,.0f", g.revenue))
                        .append(" §7(").append(g.orders).append(" orders)\n\n");
            }
        }
        List<StatsCache.Customer> top = plugin.core.stats.top();
        sb.append("§6Top Supporters:\n");
        if (top.isEmpty()) {
            sb.append("§7No supporters recorded yet.\n");
        } else {
            int max = Math.min(10, top.size());
            for (int i = 0; i < max; i++) {
                StatsCache.Customer c = top.get(i);
                sb.append("§e#").append(i + 1).append(" §f").append(Chat.sanitize(c.player))
                        .append(" §7- §a").append(plugin.core.stats.money(c.spent)).append("\n");
            }
        }
        List<StatsCache.Payment> recent = plugin.core.stats.recent();
        if (!recent.isEmpty()) {
            sb.append("\n§6Recent:\n");
            int max = Math.min(5, recent.size());
            for (int i = 0; i < max; i++) {
                StatsCache.Payment p = recent.get(i);
                sb.append("§7- §f").append(Chat.sanitize(p.player))
                        .append(" §8· §e").append(Chat.sanitize(p.product))
                        .append(" §a").append(plugin.core.stats.money(p.amount)).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private static String currencyPrefix(KantoPayPlugin plugin, StatsCache.Goal g) {
        String cp = plugin.config().getString("placeholders.currency-prefix", "");
        if (cp != null && !cp.isEmpty()) return cp;
        String cur = g.currency == null ? "" : g.currency.trim();
        if ("PHP".equalsIgnoreCase(cur)) return "₱";
        return cur.isEmpty() ? "" : cur + " ";
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
