package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Visual paginated chest GUI for {@code /buy purchases} and {@code /purchases <player>}:
 * shows pending deliveries (1-click claim), renewable timed packages (1-click renew),
 * and past purchases (1-click re-buy when viewing your own history).
 */
final class PurchasesGui implements KantoPayGui {

    private static final int PER_PAGE = 45;

    static final class PurchaseEntry {
        final String product;
        final String amount;
        final String date;

        PurchaseEntry(String product, String amount, String date) {
            this.product = product == null ? "?" : product;
            this.amount = amount == null ? "?" : amount;
            this.date = date == null ? "" : date;
        }
    }

    enum Kind { PENDING, RENEWABLE, PURCHASE }

    static final class Entry {
        final Kind kind;
        final String productName;
        final String productId;
        final ItemStack icon;

        Entry(Kind kind, String productName, String productId, ItemStack icon) {
            this.kind = kind;
            this.productName = productName;
            this.productId = productId;
            this.icon = icon;
        }
    }

    private final String targetPlayer;
    private final boolean isSelf;
    private final int page;
    private final List<PurchaseEntry> purchases;
    private final List<Delivery> pending;
    private final List<StatsCache.RenewablePackage> renewables;
    private final int knownFreeSlots;
    private final Map<Integer, Entry> slotToEntry = new HashMap<>();
    private final int prevSlot;
    private final int claimSlot;
    private final int backSlot;
    private final int renewSlot;
    private final int nextSlot;
    private Inventory inventory;

    private PurchasesGui(String targetPlayer, boolean isSelf, int page,
                         List<PurchaseEntry> purchases, List<Delivery> pending,
                         List<StatsCache.RenewablePackage> renewables, int knownFreeSlots,
                         int prevSlot, int claimSlot, int backSlot, int renewSlot, int nextSlot) {
        this.targetPlayer = targetPlayer;
        this.isSelf = isSelf;
        this.page = page;
        this.purchases = purchases;
        this.pending = pending;
        this.renewables = renewables;
        this.knownFreeSlots = knownFreeSlots;
        this.prevSlot = prevSlot;
        this.claimSlot = claimSlot;
        this.backSlot = backSlot;
        this.renewSlot = renewSlot;
        this.nextSlot = nextSlot;
    }

    static PurchasesGui build(KantoPayPlugin plugin, Player viewer, String targetPlayer,
                              List<PurchaseEntry> purchases, List<Delivery> pending,
                              List<StatsCache.RenewablePackage> renewables,
                              int knownFreeSlots, int requestedPage) {
        boolean isSelf = viewer.getName().equalsIgnoreCase(targetPlayer);
        boolean canRedeliver = isSelf ? viewer.hasPermission("kantopay.redeliver")
                : viewer.hasPermission("kantopay.redeliver.others");
        boolean canRenew = isSelf && viewer.hasPermission("kantopay.renew");
        List<PurchaseEntry> safePurchases = purchases == null ? Collections.emptyList() : purchases;
        List<Delivery> safePending = pending == null ? Collections.emptyList() : pending;
        List<StatsCache.RenewablePackage> safeRenew = renewables == null ? Collections.emptyList() : renewables;
        Map<String, ShopData.CatalogProduct> catalog = plugin.core.shop.catalog();

        List<Entry> entries = new ArrayList<>(safePending.size() + safeRenew.size() + safePurchases.size());

        // Pending deliveries first so waiting rewards are immediately clickable
        for (Delivery d : safePending) {
            ItemStack item = new ItemStack(Material.ENDER_CHEST);
            List<String> lore = new ArrayList<>();
            lore.add("&7Status: " + d.statusLine(plugin.core, knownFreeSlots));
            lore.add(canRedeliver ? "&a▶ Click to claim now" : "&7Waiting for delivery");
            item = KantoPayGui.styled(item, "&e[Pending] &f" + Chat.sanitize(d.label()), lore);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                MenuGui.applyGlint(meta);
                item.setItemMeta(meta);
            }
            entries.add(new Entry(Kind.PENDING, d.label(), null, item));
        }

        // Renewable timed packages
        long now = System.currentTimeMillis();
        for (StatsCache.RenewablePackage rp : safeRenew) {
            String prodName = rp.productName != null && !rp.productName.isEmpty()
                    ? rp.productName : (rp.productId != null && !rp.productId.isEmpty() ? rp.productId : "Package");
            ItemStack item = MenuGui.baseItem("CLOCK", Material.PAPER);
            List<String> lore = new ArrayList<>();
            if (rp.active && rp.expiresEpochMs > now) {
                lore.add("&7Expires in: &f" + formatDuration(rp.expiresEpochMs - now));
            } else if (!rp.active) {
                lore.add("&cExpired - renew to restore access");
            } else {
                lore.add("&7Timed package");
            }
            if (canRenew) {
                lore.add("&a▶ Click to renew");
            }
            String prefix = rp.active ? "&b[Active] &f" : "&c[Expired] &f";
            item = KantoPayGui.styled(item, prefix + Chat.sanitize(prodName), lore);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                MenuGui.applyGlint(meta);
                item.setItemMeta(meta);
            }
            entries.add(new Entry(Kind.RENEWABLE, prodName, rp.productId, item));
        }

        // Past purchase history
        for (PurchaseEntry pe : safePurchases) {
            ShopData.CatalogProduct match = findProductByName(catalog, pe.product);
            ItemStack base = MenuGui.baseItem(match != null ? match.icon : null, Material.EMERALD);
            List<String> lore = new ArrayList<>();
            lore.add("&aPaid: &f" + Chat.sanitize(pe.amount));
            if (!pe.date.isEmpty()) {
                lore.add("&7Date: &f" + Chat.sanitize(shortDate(pe.date)));
            }
            if (isSelf && match != null) {
                lore.add("&e▶ Click to buy again");
            }
            ItemStack item = KantoPayGui.styled(base, "&f" + Chat.sanitize(pe.product), lore);
            entries.add(new Entry(Kind.PURCHASE, pe.product, match != null ? match.id : null, item));
        }

        int totalPages = Math.max(1, (int) Math.ceil(entries.size() / (double) PER_PAGE));
        int page = MenuGui.clamp(requestedPage, 0, totalPages - 1);
        int from = page * PER_PAGE;
        int to = Math.min(entries.size(), from + PER_PAGE);
        int sliceLen = to - from;

        int contentRows = MenuGui.clamp((int) Math.ceil(Math.max(1, sliceLen) / 9.0), 1, 5);
        int size = (contentRows + 1) * 9;

        String rawTitle = (isSelf ? "&8Your Purchases" : "&8Purchases: " + Chat.sanitize(targetPlayer))
                + (totalPages > 1 ? " &7(" + (page + 1) + "/" + totalPages + ")" : "");
        int prevSlot = page > 0 ? size - 9 : -1;
        int claimSlot = canRedeliver ? size - 7 : -1;
        int backSlot = size - 5;
        int renewSlot = (canRenew && !safeRenew.isEmpty()) ? size - 3 : -1;
        int nextSlot = to < entries.size() ? size - 1 : -1;

        PurchasesGui gui = new PurchasesGui(targetPlayer, isSelf, page, safePurchases, safePending,
                safeRenew, knownFreeSlots, prevSlot, claimSlot, backSlot, renewSlot, nextSlot);
        Inventory inv = Bukkit.createInventory(gui, size, KantoPayGui.fitTitle(rawTitle));
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int s = size - 9; s < size; s++) {
            inv.setItem(s, fill);
        }

        if (sliceLen == 0) {
            inv.setItem(4, KantoPayGui.styled(new ItemStack(Material.PAPER),
                    "&7No purchases found yet.",
                    isSelf ? "&7Visit the store to browse packages" : "&7Nothing recorded for this player"));
        } else {
            for (int i = 0; i < sliceLen; i++) {
                Entry e = entries.get(from + i);
                inv.setItem(i, e.icon);
                gui.slotToEntry.put(i, e);
            }
        }

        if (prevSlot >= 0) {
            inv.setItem(prevSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Previous Page"));
        }
        if (claimSlot >= 0) {
            String hint = safePending.isEmpty()
                    ? "&7Force-check for undelivered purchases"
                    : "&e" + safePending.size() + " waiting - click to claim";
            inv.setItem(claimSlot, KantoPayGui.styled(new ItemStack(Material.HOPPER),
                    "&aClaim Pending Rewards", hint));
        }
        if (isSelf) {
            inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Back to Store"));
        } else {
            inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.BARRIER), "&cClose"));
        }
        if (renewSlot >= 0) {
            inv.setItem(renewSlot, KantoPayGui.styled(MenuGui.baseItem("CLOCK", Material.PAPER),
                    "&eRenew Package",
                    "&7Extend an expiring timed package",
                    "&aClick to renew"));
        }
        if (nextSlot >= 0) {
            inv.setItem(nextSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7Next Page →"));
        }

        return gui;
    }

    private static ShopData.CatalogProduct findProductByName(Map<String, ShopData.CatalogProduct> catalog, String name) {
        if (catalog == null || name == null || name.isEmpty()) return null;
        for (ShopData.CatalogProduct cp : catalog.values()) {
            if (cp != null && cp.name != null && cp.name.equalsIgnoreCase(name)) return cp;
        }
        return null;
    }

    private static String shortDate(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int t = s.indexOf('T');
        if (t > 0) return s.substring(0, t);
        return s.length() > 19 ? s.substring(0, 19) : s;
    }

    private static String formatDuration(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        long days = sec / 86400L;
        long hours = (sec % 86400L) / 3600L;
        long mins = (sec % 3600L) / 60L;
        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + mins + "m";
        return Math.max(1L, mins) + "m";
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    String targetPlayer() {
        return targetPlayer;
    }

    boolean isSelf() {
        return isSelf;
    }

    int page() {
        return page;
    }

    List<PurchaseEntry> purchases() {
        return purchases;
    }

    List<Delivery> pending() {
        return pending;
    }

    List<StatsCache.RenewablePackage> renewables() {
        return renewables;
    }

    int knownFreeSlots() {
        return knownFreeSlots;
    }

    Entry entryAt(int rawSlot) {
        return slotToEntry.get(rawSlot);
    }

    boolean isPrev(int rawSlot) {
        return prevSlot >= 0 && rawSlot == prevSlot;
    }

    boolean isClaim(int rawSlot) {
        return claimSlot >= 0 && rawSlot == claimSlot;
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }

    boolean isRenew(int rawSlot) {
        return renewSlot >= 0 && rawSlot == renewSlot;
    }

    boolean isNext(int rawSlot) {
        return nextSlot >= 0 && rawSlot == nextSlot;
    }
}
