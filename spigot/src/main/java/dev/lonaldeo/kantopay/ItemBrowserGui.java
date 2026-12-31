package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Paginated visual browser for saved custom items and kits ({@code /kp item gui}). Renders each
 * entry with its actual NBT, display name, lore, and enchantments via {@link ItemCodec#build}.
 */
final class ItemBrowserGui implements KantoPayGui {

    private static final int PER_PAGE = 45;
    private static final long DELETE_ARM_MS = 10_000L;
    private static final int MAX_PREVIEW_CACHE = 128;
    private static final Map<String, ItemStack> PREVIEW_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    static void clearPreviewCache() {
        PREVIEW_CACHE.clear();
    }

    private final int page;
    private final Map<Integer, String> slotToItemId = new HashMap<>();
    private final int prevSlot;
    private final int importSlot;
    private final int backSlot;
    private final int syncSlot;
    private final int nextSlot;
    private Inventory inventory;

    // Two-click delete safety guard
    private String armedDeleteId;
    private long armedDeleteAt;

    private ItemBrowserGui(int page, int prevSlot, int importSlot, int backSlot, int syncSlot, int nextSlot) {
        this.page = page;
        this.prevSlot = prevSlot;
        this.importSlot = importSlot;
        this.backSlot = backSlot;
        this.syncSlot = syncSlot;
        this.nextSlot = nextSlot;
    }

    static ItemBrowserGui build(KantoPayPlugin plugin, Player viewer, int requestedPage) {
        List<ItemDefinition> all = new ArrayList<>(plugin.core.items.all());
        int totalPages = Math.max(1, (int) Math.ceil(all.size() / (double) PER_PAGE));
        int page = MenuGui.clamp(requestedPage, 0, totalPages - 1);
        int from = page * PER_PAGE;
        int to = Math.min(all.size(), from + PER_PAGE);
        List<ItemDefinition> slice = all.subList(from, to);

        int contentRows = MenuGui.clamp((int) Math.ceil(Math.max(1, slice.size()) / 9.0), 1, 5);
        int size = (contentRows + 1) * 9;

        int prevSlot = page > 0 ? size - 9 : -1;
        int importSlot = size - 7;
        int backSlot = size - 5;
        int syncSlot = size - 3;
        int nextSlot = to < all.size() ? size - 1 : -1;

        String title = "&8Custom Items &7(" + all.size() + ")"
                + (totalPages > 1 ? " " + (page + 1) + "/" + totalPages : "");
        ItemBrowserGui gui = new ItemBrowserGui(page, prevSlot, importSlot, backSlot, syncSlot, nextSlot);
        Inventory inv = Bukkit.createInventory(gui, size, KantoPayGui.fitTitle(title));
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int s = size - 9; s < size; s++) {
            inv.setItem(s, fill);
        }

        if (slice.isEmpty()) {
            inv.setItem(4, KantoPayGui.styled(new ItemStack(Material.PAPER),
                    "&7No custom items saved yet",
                    "&7Hold an item and run &f/kp item import <id>",
                    "&7or click the Anvil below!"));
        } else {
            for (int i = 0; i < slice.size(); i++) {
                ItemDefinition d = slice.get(i);
                inv.setItem(i, renderEntry(d));
                gui.slotToItemId.put(i, d.id);
            }
        }

        if (prevSlot >= 0) {
            inv.setItem(prevSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Previous Page"));
        }
        inv.setItem(importSlot, KantoPayGui.styled(new ItemStack(Material.ANVIL),
                "&aImport Held Item",
                "&7Hold any custom item in your main hand",
                "&aClick to prefill /kp item import"));
        if (viewer.hasPermission("kantopay.admin")) {
            inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Back to Admin Panel"));
        } else {
            inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.BARRIER), "&cClose"));
        }
        inv.setItem(syncSlot, KantoPayGui.styled(new ItemStack(Material.COMPASS),
                "&bSync with Dashboard",
                "&7Upload and pull items with KantoPay",
                "&aClick to sync now"));
        if (nextSlot >= 0) {
            inv.setItem(nextSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7Next Page →"));
        }

        return gui;
    }

    private static ItemStack renderEntry(ItemDefinition d) {
        String cacheKey = d.id + "|" + (d.updatedAt == null ? "" : d.updatedAt) + "|"
                + (d.data == null ? 0 : d.data.hashCode()) + "|" + (d.isKit() ? d.kit.hashCode() : 0);
        ItemStack cached = PREVIEW_CACHE.get(cacheKey);
        if (cached != null) return cached.clone();
        ItemStack built = buildEntry(d);
        if (PREVIEW_CACHE.size() >= MAX_PREVIEW_CACHE) PREVIEW_CACHE.clear();
        PREVIEW_CACHE.put(cacheKey, built.clone());
        return built;
    }

    private static ItemStack buildEntry(ItemDefinition d) {
        if (d.isKit()) {
            ItemStack chest = KantoPayGui.styled(new ItemStack(Material.CHEST),
                    "&6[Kit] &f" + Chat.sanitize(d.label()),
                    "&7ID: &f" + d.id,
                    "&7Contains: &f" + (d.kit.isEmpty() ? "(empty)" : String.join(", ", d.kit)),
                    "&8----------------",
                    "&aLeft-click: &fGive kit to yourself",
                    "&eRight-click: &fCopy dashboard command",
                    "&cShift-Right-click: &fDelete kit");
            ItemMeta meta = chest.getItemMeta();
            if (meta != null) {
                MenuGui.applyGlint(meta);
                chest.setItemMeta(meta);
            }
            return chest;
        }
        ItemStack stack = ItemCodec.build(d, null);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            List<String> lore = meta.hasLore() && meta.getLore() != null
                    ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
            lore.add(Text.fit(ShopData.renderItemLine("&8----------------", "§8")));
            lore.add(Text.fit(ShopData.renderItemLine("&7ID: &f" + d.id, "§7")));
            lore.add(Text.fit(ShopData.renderItemLine("&aLeft-click: &fGive copy to yourself", "§7")));
            lore.add(Text.fit(ShopData.renderItemLine("&eRight-click: &fCopy dashboard command", "§7")));
            lore.add(Text.fit(ShopData.renderItemLine("&cShift-Right-click: &fDelete item", "§7")));
            meta.setLore(lore);
            try {
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            } catch (Throwable ignored) {
            }
            stack.setItemMeta(meta);
        }
        return stack;
    }

    boolean confirmDelete(String id) {
        long now = System.currentTimeMillis();
        if (id != null && id.equals(armedDeleteId) && now - armedDeleteAt <= DELETE_ARM_MS) {
            armedDeleteId = null;
            armedDeleteAt = 0L;
            return true;
        }
        armedDeleteId = id;
        armedDeleteAt = now;
        return false;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    int page() {
        return page;
    }

    String itemIdAt(int rawSlot) {
        return slotToItemId.get(rawSlot);
    }

    boolean isPrev(int rawSlot) {
        return prevSlot >= 0 && rawSlot == prevSlot;
    }

    boolean isImport(int rawSlot) {
        return rawSlot == importSlot;
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }

    boolean isSync(int rawSlot) {
        return rawSlot == syncSlot;
    }

    boolean isNext(int rawSlot) {
        return nextSlot >= 0 && rawSlot == nextSlot;
    }
}
