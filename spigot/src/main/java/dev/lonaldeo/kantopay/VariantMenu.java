package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A plugin-generated chooser shown when a product has variants. Lists each variant as a
 * clickable item; clicking buys that variant_id. A Back button returns to the menu the
 * player came from.
 */
public class VariantMenu implements KantoPayGui {

    private static final int MAX_VARIANTS = 45; // 5 content rows; last row reserved for nav

    private final String productId;
    private final String parentMenuId; // menu to return to on Back (nullable)
    private Inventory inventory;
    private final Map<Integer, String> slotToVariant = new HashMap<>();
    private int backSlot = -1;

    private VariantMenu(String productId, String parentMenuId) {
        this.productId = productId;
        this.parentMenuId = parentMenuId;
    }

    static VariantMenu build(KantoPayPlugin plugin, ShopData.CatalogProduct product, String parentMenuId) {
        VariantMenu gui = new VariantMenu(product.id, parentMenuId);

        List<ShopData.Variant> variants = product.variants;
        int shown = Math.min(variants.size(), MAX_VARIANTS);
        if (variants.size() > MAX_VARIANTS) {
            plugin.getLogger().warning("Product " + product.id + " has " + variants.size()
                    + " variants; only the first " + MAX_VARIANTS + " are shown in the chooser.");
        }
        int contentRows = MenuGui.clamp((int) Math.ceil(shown / 9.0), 1, 5);
        int size = (contentRows + 1) * 9; // +1 row for the Back button

        String title = Chat.fmt(
                plugin.text("variant-title", "&8Choose an option: &f{product}"),
                "{product}", RichText.literal(product.name == null ? "" : product.name));
        String t = Text.fit(RichText.toLegacy(title));
        if (t.length() > 32) t = t.substring(0, 32);
        if (!t.isEmpty() && t.charAt(t.length() - 1) == Text.S) t = t.substring(0, t.length() - 1);
        gui.inventory = Bukkit.createInventory(gui, size, t);

        for (int i = 0; i < shown; i++) {
            ShopData.Variant v = variants.get(i);
            gui.inventory.setItem(i, gui.variantItem(plugin, product.icon, v));
            gui.slotToVariant.put(i, v.id);
        }

        gui.backSlot = size - 5; // centre of the last row
        gui.inventory.setItem(gui.backSlot, named(new ItemStack(Material.ARROW),
                plugin.text("variant-back", "&7← Back"), null));
        return gui;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    String productId() {
        return productId;
    }

    String parentMenuId() {
        return parentMenuId;
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }

    String variantAt(int rawSlot) {
        return slotToVariant.get(rawSlot);
    }

    private ItemStack variantItem(KantoPayPlugin plugin, String iconName, ShopData.Variant v) {
        List<String> lore = new ArrayList<>();
        String eff = v.effectiveAmount != null ? v.effectiveAmount : v.amount;
        if (v.amount != null && eff != null && !v.amount.equals(eff)) {
            lore.add(Chat.fmt(plugin.text("menu-price-sale", "&aPrice: &f{price} &7(was &m{original}&7)"),
                    "{price}", eff, "{original}", v.amount));
        } else if (eff != null) {
            lore.add(Chat.fmt(plugin.text("menu-price", "&aPrice: &f{price}"), "{price}", eff));
        }
        String buy = plugin.text("menu-buy", "&aLeft-click to buy &8· &bRight-click to add to cart");
        if (buy != null && !buy.isEmpty()) lore.add(buy);
        return named(MenuGui.baseItem(iconName, Material.PAPER),
                "&a" + RichText.literal(v.name == null ? "Option" : v.name), lore);
    }

    private static ItemStack named(ItemStack item, String name, List<String> lore) {
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (name != null) meta.setDisplayName(Text.fit(ShopData.renderItemLine(name, "§f")));
            if (lore != null && !lore.isEmpty()) {
                List<String> lines = new ArrayList<>(lore.size());
                for (String line : lore) lines.add(Text.fit(ShopData.renderItemLine(line, "§7")));
                meta.setLore(lines);
            }
            try {
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            } catch (Throwable ignored) {
            }
            item.setItemMeta(meta);
        }
        return item;
    }
}
