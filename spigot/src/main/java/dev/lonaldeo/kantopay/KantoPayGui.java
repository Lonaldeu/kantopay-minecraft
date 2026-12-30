package dev.lonaldeo.kantopay;

import org.bukkit.Material;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Shared marker interface and small item/title helpers for all KantoPay chest GUIs.
 * Drag locking in {@link KantoPayPlugin#onInventoryDrag} matches this single type.
 */
interface KantoPayGui extends InventoryHolder {

    static String fitTitle(String raw) {
        String t = Text.fit(RichText.toLegacy(raw == null ? "" : raw));
        if (t.length() > 32) t = t.substring(0, 32);
        if (!t.isEmpty() && t.charAt(t.length() - 1) == Text.S) t = t.substring(0, t.length() - 1);
        return t;
    }

    static ItemStack styled(ItemStack item, String name, String... lore) {
        return styled(item, name, lore == null || lore.length == 0 ? null : Arrays.asList(lore));
    }

    static ItemStack styled(ItemStack item, String name, List<String> lore) {
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (name != null) meta.setDisplayName(Text.fit(ShopData.renderItemLine(name, "§f")));
            if (lore != null && !lore.isEmpty()) {
                List<String> lines = new ArrayList<>(lore.size());
                for (String line : lore) {
                    if (line == null) continue;
                    lines.add(Text.fit(ShopData.renderItemLine(line, "§7")));
                }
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

    static ItemStack filler() {
        ItemStack pane = MenuGui.baseItem("GRAY_STAINED_GLASS_PANE", Material.GLASS_PANE);
        ItemMeta meta = pane.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§r");
            MenuGui.tryHideTooltip(meta);
            try {
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            } catch (Throwable ignored) {
            }
            pane.setItemMeta(meta);
        }
        return pane;
    }
}
