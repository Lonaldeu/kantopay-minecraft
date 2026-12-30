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
 * Paginated online player-head picker so players can gift products or their cart without typing
 * exact usernames or Bedrock prefixes. Includes an option to type an offline player's name.
 */
final class GiftPickerGui implements KantoPayGui {

    enum Mode { STORE, CART }

    private static final int PER_PAGE = 45;

    private final Mode mode;
    private final int page;
    private final boolean hasActiveRecipient;
    private Inventory inventory;
    private final Map<Integer, String> slotToPlayer = new HashMap<>();
    private final int prevSlot;
    private final int typeNameSlot;
    private final int backSlot;
    private final int nextSlot;

    private GiftPickerGui(Mode mode, int page, boolean hasActiveRecipient,
                          int prevSlot, int typeNameSlot, int backSlot, int nextSlot) {
        this.mode = mode;
        this.page = page;
        this.hasActiveRecipient = hasActiveRecipient;
        this.prevSlot = prevSlot;
        this.typeNameSlot = typeNameSlot;
        this.backSlot = backSlot;
        this.nextSlot = nextSlot;
    }

    static GiftPickerGui build(KantoPayPlugin plugin, Player viewer, Mode mode, int requestedPage) {
        List<String> online = new ArrayList<>();
        String selfName = viewer.getName();
        for (Player p : Bukkit.getOnlinePlayers()) {
            String n = p.getName();
            if (n != null && !n.equalsIgnoreCase(selfName)) {
                online.add(n);
            }
        }
        Collections.sort(online, String.CASE_INSENSITIVE_ORDER);

        int totalPages = Math.max(1, (int) Math.ceil(online.size() / (double) PER_PAGE));
        int page = MenuGui.clamp(requestedPage, 0, totalPages - 1);
        int from = page * PER_PAGE;
        int to = Math.min(online.size(), from + PER_PAGE);
        List<String> slice = online.subList(from, to);

        int contentRows = MenuGui.clamp((int) Math.ceil(Math.max(1, slice.size()) / 9.0), 1, 5);
        int size = (contentRows + 1) * 9;

        ShopEngine.BuyerSession sess = plugin.core.shop.existingSession(selfName);
        String activeRec = (sess != null && sess.giftRecipient != null && !sess.giftRecipient.isEmpty())
                ? sess.giftRecipient : null;

        String rawTitle = "&8Pick a Player to Gift" + (totalPages > 1 ? " &7(" + (page + 1) + "/" + totalPages + ")" : "");
        int prevSlot = page > 0 ? size - 9 : -1;
        int typeNameSlot = size - 7;
        int backSlot = size - 5;
        int nextSlot = to < online.size() ? size - 1 : -1;

        GiftPickerGui gui = new GiftPickerGui(mode, page, activeRec != null,
                prevSlot, typeNameSlot, backSlot, nextSlot);
        Inventory inv = Bukkit.createInventory(gui, size, KantoPayGui.fitTitle(rawTitle));
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int s = size - 9; s < size; s++) {
            inv.setItem(s, fill);
        }

        if (slice.isEmpty()) {
            inv.setItem(4, KantoPayGui.styled(new ItemStack(Material.PAPER),
                    "&7No other players online",
                    "&eClick the Name Tag below to type",
                    "&ean offline player's name."));
        } else {
            for (int i = 0; i < slice.size(); i++) {
                String targetName = slice.get(i);
                ItemStack head = MenuGui.baseItem("PLAYER_HEAD", Material.PAPER);
                head = KantoPayGui.styled(head,
                        "&f" + Chat.sanitize(targetName),
                        "&7Click to select as gift recipient",
                        "&a▶ Gift to &f" + Chat.sanitize(targetName));
                ItemMeta hm = head.getItemMeta();
                if (hm instanceof SkullMeta) {
                    MenuGui.applyHead((SkullMeta) hm, targetName);
                    head.setItemMeta(hm);
                }
                inv.setItem(i, head);
                gui.slotToPlayer.put(i, targetName);
            }
        }

        if (prevSlot >= 0) {
            inv.setItem(prevSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7← Previous Page"));
        }
        inv.setItem(typeNameSlot, KantoPayGui.styled(MenuGui.baseItem("NAME_TAG", Material.PAPER),
                "&eType Offline Player Name",
                "&7Gift someone who isn't online",
                "&aClick to type their name in chat"));
        if (activeRec != null) {
            inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.BARRIER),
                    "&cClear Gift Mode",
                    "&7Currently gifting to &f" + Chat.sanitize(activeRec),
                    "&7Click to buy for yourself"));
        } else {
            inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.ARROW),
                    plugin.text("variant-back", "&7← Back")));
        }
        if (nextSlot >= 0) {
            inv.setItem(nextSlot, KantoPayGui.styled(new ItemStack(Material.ARROW), "&7Next Page →"));
        }

        return gui;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    Mode mode() {
        return mode;
    }

    int page() {
        return page;
    }

    boolean hasActiveRecipient() {
        return hasActiveRecipient;
    }

    String playerAt(int rawSlot) {
        return slotToPlayer.get(rawSlot);
    }

    boolean isPrev(int rawSlot) {
        return prevSlot >= 0 && rawSlot == prevSlot;
    }

    boolean isTypeName(int rawSlot) {
        return rawSlot == typeNameSlot;
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }

    boolean isNext(int rawSlot) {
        return nextSlot >= 0 && rawSlot == nextSlot;
    }
}
