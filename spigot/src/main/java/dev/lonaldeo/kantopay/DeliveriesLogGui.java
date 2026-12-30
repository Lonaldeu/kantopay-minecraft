package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game admin chest view of the last 45 delivery outcomes (newest first) from
 * {@link AuditLog#recentDeliveries()}, highlighting failures with their exact reason and
 * offering 1-click force-redeliver or player lookup.
 */
final class DeliveriesLogGui implements KantoPayGui {

    private final Map<Integer, AuditLog.Entry> slotToEntry = new HashMap<>();
    private final int backSlot;
    private final int refreshSlot;
    private Inventory inventory;

    private DeliveriesLogGui(int backSlot, int refreshSlot) {
        this.backSlot = backSlot;
        this.refreshSlot = refreshSlot;
    }

    static DeliveriesLogGui build(KantoPayPlugin plugin, Player viewer) {
        List<AuditLog.Entry> entries = plugin.core.audit.recentDeliveries();
        int shown = Math.min(45, entries.size());
        int contentRows = MenuGui.clamp((int) Math.ceil(Math.max(1, shown) / 9.0), 1, 5);
        int size = (contentRows + 1) * 9;

        int backSlot = size - 5;
        int refreshSlot = size - 3;
        DeliveriesLogGui gui = new DeliveriesLogGui(backSlot, refreshSlot);
        Inventory inv = Bukkit.createInventory(gui, size, KantoPayGui.fitTitle("&8Recent Deliveries &7(" + shown + ")"));
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int s = size - 9; s < size; s++) inv.setItem(s, fill);

        if (shown == 0) {
            inv.setItem(4, KantoPayGui.styled(new ItemStack(Material.PAPER),
                    "&7No deliveries recorded since server start."));
        } else {
            for (int i = 0; i < shown; i++) {
                AuditLog.Entry e = entries.get(i);
                inv.setItem(i, render(e));
                gui.slotToEntry.put(i, e);
            }
        }

        inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Back to Admin Panel"));
        inv.setItem(refreshSlot, KantoPayGui.styled(new ItemStack(Material.COMPASS), "&aRefresh"));
        return gui;
    }

    private static ItemStack render(AuditLog.Entry e) {
        String player = e.player == null || e.player.isEmpty() ? "?" : Chat.sanitize(e.player);
        String product = e.product == null || e.product.isEmpty() ? "-" : Chat.sanitize(e.product);
        String cmd = e.command == null || e.command.isEmpty() ? "-" : trim(e.command, 48);
        String status = e.status == null ? "OK" : e.status;

        List<String> lore = new ArrayList<>();
        lore.add("&7Product: &f" + product);
        lore.add("&7Time: &f" + (e.time == null ? "" : e.time));
        if (e.failed) {
            if (e.reason != null && !e.reason.isEmpty()) {
                lore.add("&cReason: &f" + trim(Chat.sanitize(e.reason), 48));
            }
            lore.add("&7Cmd: &f" + cmd);
            lore.add("&aLeft-click: &fForce-redeliver");
            lore.add("&eRight-click: &fInspect player");
            return KantoPayGui.styled(new ItemStack(Material.REDSTONE),
                    "&c[" + status + "] &f" + player, lore);
        }
        lore.add("&7Cmd: &f" + cmd);
        lore.add("&eClick to inspect player");
        if (e.test || status.contains("REVOKE")) {
            return KantoPayGui.styled(new ItemStack(Material.GOLD_INGOT),
                    "&e[" + status + "] &f" + player, lore);
        }
        return KantoPayGui.styled(new ItemStack(Material.EMERALD),
                "&a[DELIVERED] &f" + player, lore);
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max - 1) + "..." : s;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    AuditLog.Entry entryAt(int rawSlot) {
        return slotToEntry.get(rawSlot);
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }

    boolean isRefresh(int rawSlot) {
        return rawSlot == refreshSlot;
    }
}
