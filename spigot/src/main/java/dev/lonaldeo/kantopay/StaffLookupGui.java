package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Paginated staff player-head picker opened from {@code /kp gui} to inspect a player's purchases,
 * force-redeliver pending orders, or print full {@code /kp lookup} details in chat.
 */
final class StaffLookupGui implements KantoPayGui {

    private static final int PER_PAGE = 45;

    private final int page;
    private final Map<Integer, String> slotToPlayer = new HashMap<>();
    private final int prevSlot;
    private final int offlineSlot;
    private final int backSlot;
    private final int nextSlot;
    private Inventory inventory;

    private StaffLookupGui(int page, int prevSlot, int offlineSlot, int backSlot, int nextSlot) {
        this.page = page;
        this.prevSlot = prevSlot;
        this.offlineSlot = offlineSlot;
        this.backSlot = backSlot;
        this.nextSlot = nextSlot;
    }

    static StaffLookupGui build(KantoPayPlugin plugin, Player staff, int requestedPage) {
        List<String> online = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getName() != null) online.add(p.getName());
        }
        Collections.sort(online, String.CASE_INSENSITIVE_ORDER);

        int totalPages = Math.max(1, (int) Math.ceil(online.size() / (double) PER_PAGE));
        int page = MenuGui.clamp(requestedPage, 0, totalPages - 1);
        int from = page * PER_PAGE;
        int to = Math.min(online.size(), from + PER_PAGE);
        List<String> slice = online.subList(from, to);

        int contentRows = MenuGui.clamp((int) Math.ceil(Math.max(1, slice.size()) / 9.0), 1, 5);
        int size = (contentRows + 1) * 9;

        int prevSlot = page > 0 ? size - 9 : -1;
        int offlineSlot = size - 7;
        int backSlot = size - 5;
        int nextSlot = to < online.size() ? size - 1 : -1;

        String title = "&8Inspect Player" + (totalPages > 1 ? " &7(" + (page + 1) + "/" + totalPages + ")" : "");
        StaffLookupGui gui = new StaffLookupGui(page, prevSlot, offlineSlot, backSlot, nextSlot);
        Inventory inv = Bukkit.createInventory(gui, size, KantoPayGui.fitTitle(title));
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int s = size - 9; s < size; s++) inv.setItem(s, fill);

        if (slice.isEmpty()) {
            inv.setItem(4, KantoPayGui.styled(new ItemStack(Material.PAPER), "&7No players online."));
        } else {
            for (int i = 0; i < slice.size(); i++) {
                String name = slice.get(i);
                ItemStack head = KantoPayGui.styled(MenuGui.baseItem("PLAYER_HEAD", Material.PAPER),
                        "&f" + Chat.sanitize(name),
                        "&aLeft-click: &fOpen purchases GUI",
                        "&eRight-click: &fForce-redeliver pending",
                        "&bShift-click: &fPrint full /kp lookup");
                ItemMeta hm = head.getItemMeta();
                if (hm instanceof SkullMeta) {
                    MenuGui.applyHead((SkullMeta) hm, name);
                    head.setItemMeta(hm);
                }
                inv.setItem(i, head);
                gui.slotToPlayer.put(i, name);
            }
        }

        if (prevSlot >= 0) {
            inv.setItem(prevSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Previous Page"));
        }
        inv.setItem(offlineSlot, KantoPayGui.styled(MenuGui.baseItem("NAME_TAG", Material.PAPER),
                "&eLookup Offline Player",
                "&7Type any username in chat to inspect"));
        inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Back to Admin Panel"));
        if (nextSlot >= 0) {
            inv.setItem(nextSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7Next Page →"));
        }
        return gui;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    int page() {
        return page;
    }

    String playerAt(int rawSlot) {
        return slotToPlayer.get(rawSlot);
    }

    boolean isPrev(int rawSlot) {
        return prevSlot >= 0 && rawSlot == prevSlot;
    }

    boolean isOffline(int rawSlot) {
        return rawSlot == offlineSlot;
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }

    boolean isNext(int rawSlot) {
        return nextSlot >= 0 && rawSlot == nextSlot;
    }
}
