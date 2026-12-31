package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds one chest-GUI Bukkit {@link Inventory} from a dashboard-defined {@link ShopData.Menu}.
 * Kept as a standalone {@link InventoryHolder} so click handlers can recognize shop GUIs without
 * tracking open-window maps or touching version-specific {@code InventoryView} types.
 */
public class MenuGui implements KantoPayGui {

    private static final Method HIDE_TOOLTIP_METHOD = findHideTooltipMethod();

    private final ShopData.Menu menu;
    private Inventory inventory;
    private final Map<Integer, ShopData.Slot> bySlot = new HashMap<>();

    private MenuGui(ShopData.Menu menu) {
        this.menu = menu;
    }

    static MenuGui build(KantoPayPlugin plugin, ShopData.Menu menu,
                         Map<String, ShopData.CatalogProduct> catalog, Player viewer) {
        MenuGui gui = new MenuGui(menu);
        int size = clamp(menu.rows, 1, 6) * 9;
        String viewerName = viewer != null ? viewer.getName() : null;
        String rawTitle = ShopData.expandPlaceholders(plugin.core, viewerName, menu.name,
                s -> plugin.expandPapi(viewer, s));
        ShopEngine.BuyerSession sess = plugin.core.shop.existingSession(viewerName);
        if (sess != null && sess.giftRecipient != null && !sess.giftRecipient.isEmpty()) {
            rawTitle = "&d[Gift -> " + Chat.sanitize(sess.giftRecipient) + "] " + (rawTitle == null ? "" : rawTitle);
        }
        gui.inventory = Bukkit.createInventory(gui, size, title(rawTitle));
        for (ShopData.Slot s : menu.layout) {
            if (s.slot < 0 || s.slot >= size) continue;
            gui.inventory.setItem(s.slot, gui.itemFor(plugin, s, catalog, viewer, viewerName));
            gui.bySlot.put(s.slot, s);
        }
        return gui;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    ShopData.Menu menu() {
        return menu;
    }

    ShopData.Slot slotEntry(int rawSlot) {
        return bySlot.get(rawSlot);
    }

    private ItemStack itemFor(KantoPayPlugin plugin, ShopData.Slot s,
                              Map<String, ShopData.CatalogProduct> catalog,
                              Player viewer, String viewerName) {
        String name = s.name;
        List<String> lore = s.lore;
        String matName;
        Material fallback;

        if ("product".equals(s.type)) {
            ShopData.CatalogProduct cp = s.productId == null ? null : catalog.get(s.productId);
            matName = s.material != null ? s.material : (cp != null ? cp.icon : null);
            fallback = Material.PAPER;
            if (name == null) name = cp != null && cp.name != null ? "&f" + RichText.literal(cp.name) : "&fItem";
            if (lore == null) lore = ShopData.defaultProductLore(plugin.core, cp, viewerName);
        } else if ("menu".equals(s.type)) {
            ShopData.Menu target = s.menuId == null ? null : plugin.core.shop.findById(s.menuId);
            matName = s.material;
            fallback = Material.ENDER_CHEST;
            if (name == null) {
                name = target != null && target.name != null
                        ? "&f" + RichText.literal(target.name)
                        : (s.command != null ? s.command : "Menu");
            }
        } else {
            matName = s.material;
            fallback = Material.BARRIER;
        }

        ItemStack item = baseItem(matName, fallback);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            boolean blankName = ShopData.isBlankItemName(name);
            if (name != null) {
                String expandedName = ShopData.expandPlaceholders(plugin.core, viewerName, name,
                        x -> plugin.expandPapi(viewer, x));
                meta.setDisplayName(Text.fit(ShopData.renderItemLine(expandedName, "§f")));
            }
            if (blankName && (lore == null || lore.isEmpty())) {
                tryHideTooltip(meta);
            }
            if (lore != null && !lore.isEmpty()) {
                List<String> lines = new ArrayList<>(lore.size());
                for (String line : lore) {
                    String expanded = ShopData.expandPlaceholders(plugin.core, viewerName, line,
                            x -> plugin.expandPapi(viewer, x));
                    lines.add(Text.fit(ShopData.renderItemLine(expanded, "§7")));
                }
                meta.setLore(lines);
            }
            if (s.customModelData != null) {
                try {
                    meta.setCustomModelData(s.customModelData); // 1.14+
                } catch (Throwable ignored) {
                    // older servers / unsupported - skip
                }
            }
            if (s.glint) applyGlint(meta);
            if (s.hideAttributes || "product".equals(s.type) || "menu".equals(s.type)) {
                try {
                    meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
                } catch (Throwable ignored) {
                    // very old / unsupported - skip
                }
            }
            if (s.headOwner != null && !s.headOwner.isEmpty() && meta instanceof SkullMeta) {
                String owner = ShopData.expandPlaceholders(plugin.core, viewerName, s.headOwner,
                        x -> plugin.expandPapi(viewer, x));
                applyHead((SkullMeta) meta, owner);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    // Enchantment glint across versions: a hidden enchant + HIDE_ENCHANTS (works 1.8+),
    // rather than 1.20.5's setEnchantmentGlintOverride.
    @SuppressWarnings("deprecation")
    static void applyGlint(ItemMeta meta) {   // package-private: ItemCodec reuses it
        try {
            org.bukkit.enchantments.Enchantment ench = ItemCodec.resolveEnchantment("unbreaking");
            if (ench == null) ench = org.bukkit.enchantments.Enchantment.getByName("DURABILITY");
            if (ench == null) return;
            meta.addEnchant(ench, 1, true);
            meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
        } catch (Throwable ignored) {
            // enchant/flag unavailable on this version - skip the glint
        }
    }

    static void applyHead(SkullMeta meta, String owner) {
        String name = owner == null ? null : owner.trim();
        if (name == null || !name.matches("[A-Za-z0-9_]{1,16}")) return; // valid MC name only
        try {
            if (SpigotSkullHelper.applyToMeta(meta, name)) {
                return;
            }
        } catch (Throwable ignored) {
            // Pre-1.18 servers lack PlayerProfile API.
        }
        try {
            org.bukkit.entity.Player online = Bukkit.getPlayerExact(name);
            if (online != null) {
                legacySetOwner(meta, online.getName());
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static void legacySetOwner(SkullMeta meta, String onlineName) {
        meta.setOwner(onlineName);
    }

    private static Method findHideTooltipMethod() {
        try {
            return ItemMeta.class.getMethod("setHideTooltip", boolean.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void tryHideTooltip(ItemMeta meta) {
        if (HIDE_TOOLTIP_METHOD == null) return;
        try {
            HIDE_TOOLTIP_METHOD.invoke(meta, Boolean.TRUE);
        } catch (Throwable ignored) {
        }
    }

    // Legacy-colored inventory title, capped at 32 chars (pre-1.13 servers throw above that);
    // drop a dangling lone § so we never cut a color code in half.
    private static String title(String name) {
        String t = Text.fit(RichText.toLegacy(name == null ? "" : name));
        if (t.length() > 32) t = t.substring(0, 32);
        if (!t.isEmpty() && t.charAt(t.length() - 1) == Text.S) t = t.substring(0, t.length() - 1);
        return t;
    }

    static ItemStack baseItem(String name, Material fallback) {
        if (name != null && !name.trim().isEmpty()) {
            try {
                java.util.Optional<com.cryptomorin.xseries.XMaterial> xm =
                        com.cryptomorin.xseries.XMaterial.matchXMaterial(name.trim());
                if (xm.isPresent()) {
                    ItemStack it = xm.get().parseItem();
                    if (it != null) return it;
                }
            } catch (Throwable ignored) {
                // XSeries miss / odd name - fall back below
            }
        }
        return new ItemStack(fallback);
    }

    static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    static String color(String s) {
        return s == null ? "" : s.replace('&', '§');
    }
}
