package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * Compact 3-row admin control panel opened by {@code /kp gui}. Lets server owners check status,
 * preview menus, browse custom items, reload, test celebrations, run diagnostics, or grab a
 * pre-labeled shop sign without memorizing commands.
 */
final class AdminGui implements KantoPayGui {

    static final int STATUS_SLOT = 10;
    static final int MENUS_SLOT = 11;
    static final int ITEMS_SLOT = 12;
    static final int RELOAD_SLOT = 13;
    static final int CELEBRATE_SLOT = 14;
    static final int DOCTOR_SLOT = 15;
    static final int SIGN_SLOT = 16;
    static final int DELIVERIES_SLOT = 20;
    static final int LOOKUP_SLOT = 22;
    static final int GOALBAR_SLOT = 24;

    private Inventory inventory;

    private AdminGui() {}

    static AdminGui build(KantoPayPlugin plugin, Player viewer) {
        AdminGui gui = new AdminGui();
        String title = KantoPayGui.fitTitle("&8KantoPay Admin &7(v" + plugin.version() + ")");
        Inventory inv = Bukkit.createInventory(gui, 36, title);
        gui.inventory = inv;

        ItemStack fill = KantoPayGui.filler();
        for (int i = 0; i < 36; i++) {
            inv.setItem(i, fill);
        }

        // Slot 10: Connection status
        if (plugin.core.isConnected()) {
            String mode = plugin.core.testMode ? "TEST" : "LIVE";
            String stream = plugin.core.stream != null ? plugin.core.stream.statusSummary() : "Off";
            String store = plugin.core.storeName == null || plugin.core.storeName.isEmpty()
                    ? "?" : plugin.core.storeName;
            String server = plugin.core.serverName == null || plugin.core.serverName.isEmpty()
                    ? "?" : plugin.core.serverName;
            inv.setItem(STATUS_SLOT, KantoPayGui.styled(
                    MenuGui.baseItem("LIME_WOOL", Material.EMERALD_BLOCK),
                    "&aConnected &7(" + mode + ")",
                    "&7Store: &f" + Chat.sanitize(store),
                    "&7Server: &f" + Chat.sanitize(server),
                    "&7Stream: &f" + Chat.sanitize(stream),
                    "&7Shop cmd: &f" + plugin.core.shop.displayBuyCommand(),
                    "&eClick for /kp status"));
        } else {
            KantoPayApi.Diagnosis diag = plugin.core.poller.lastDiagnosis();
            String prob = diag != null && diag.briefProblem != null && !diag.briefProblem.isEmpty()
                    ? diag.briefProblem : "No API connection yet";
            String fix = diag != null && diag.briefFix != null && !diag.briefFix.isEmpty()
                    ? diag.briefFix : "Get a pairing code at kantopay.com/dashboard/servers";
            inv.setItem(STATUS_SLOT, KantoPayGui.styled(
                    MenuGui.baseItem("RED_WOOL", Material.REDSTONE_BLOCK),
                    "&cNot Connected",
                    "&c" + prob,
                    "&a" + fix,
                    "&eClick to enter pairing code"));
        }

        // Slot 11: Synced menus
        List<ShopData.Menu> menus = plugin.shop.menus();
        List<String> menuLore = new ArrayList<>();
        int shown = 0;
        for (ShopData.Menu m : menus) {
            if (shown++ >= 4) {
                menuLore.add("&8...and " + (menus.size() - 4) + " more");
                break;
            }
            String cmd = m.isMain ? plugin.core.shop.displayBuyCommand()
                    : (m.command != null && !m.command.isEmpty() ? "/" + m.command : "(no cmd)");
            menuLore.add("&7- &f" + Chat.sanitize(m.name == null ? "Menu" : m.name) + " &8(" + cmd + ")");
        }
        if (menus.isEmpty()) {
            menuLore.add("&7No menus synced yet.");
        }
        menuLore.add("&aLeft-click: &fOpen main store");
        menuLore.add("&eRight-click: &fList menus in chat");
        inv.setItem(MENUS_SLOT, KantoPayGui.styled(
                new ItemStack(Material.ENDER_CHEST),
                "&bStore Menus &7(" + menus.size() + ")",
                menuLore));

        // Slot 12: Custom items browser
        int itemCount = plugin.core.items.size();
        inv.setItem(ITEMS_SLOT, KantoPayGui.styled(
                new ItemStack(Material.DIAMOND_SWORD),
                "&6Custom Items &7(" + itemCount + ")",
                "&7Saved items with exact NBT and enchants",
                "&aClick to open item browser"));

        // Slot 13: Reload
        inv.setItem(RELOAD_SLOT, KantoPayGui.styled(
                new ItemStack(Material.COMPASS),
                "&aReload and Reconnect",
                "&7Reloads configs, menus and catalog",
                "&aLeft-click: &fReload all",
                "&eRight-click: &fConfig files only"));

        // Slot 14: Preview celebration
        inv.setItem(CELEBRATE_SLOT, KantoPayGui.styled(
                MenuGui.baseItem("FIREWORK_ROCKET", Material.PAPER),
                "&dPreview Celebration",
                "&7Test titles, fireworks and sounds on you",
                "&aClick to preview"));

        // Slot 15: Doctor diagnostics
        inv.setItem(DOCTOR_SLOT, KantoPayGui.styled(
                new ItemStack(Material.BOOK),
                "&eRun Diagnostics",
                "&7Full connection and config health check",
                "&aClick to run /kp doctor"));

        // Slot 16: Shop signs helper
        inv.setItem(SIGN_SLOT, KantoPayGui.styled(
                MenuGui.baseItem("OAK_SIGN", Material.PAPER),
                "&fShop and Leaderboard Signs",
                "&7Shop: &f[KantoPay] &7or &f[Shop]",
                "&7Live: &f[KP Top] / [KP Recent] / [KP Goal]",
                "&aClick for a sign and instructions"));

        // Slot 20: Recent deliveries log
        List<AuditLog.Entry> recent = plugin.core.audit.recentDeliveries();
        int failedCount = 0;
        for (AuditLog.Entry e : recent) {
            if (e.failed) failedCount++;
        }
        List<String> delivLore = new ArrayList<>();
        if (failedCount > 0) {
            delivLore.add("&c" + failedCount + " failed delivery(s)!");
        }
        delivLore.add("&7Last " + recent.size() + " deliveries since startup");
        delivLore.add("&aClick to view delivery log");
        inv.setItem(DELIVERIES_SLOT, KantoPayGui.styled(
                MenuGui.baseItem("WRITABLE_BOOK", Material.BOOK),
                "&eRecent Deliveries &7(" + recent.size() + ")",
                delivLore));

        // Slot 22: Staff player lookup
        inv.setItem(LOOKUP_SLOT, KantoPayGui.styled(
                MenuGui.baseItem("PLAYER_HEAD", Material.PAPER),
                "&bInspect Player",
                "&7View purchases and force-redeliver",
                "&aClick to pick a player"));

        // Slot 24: Goal BossBar toggle
        boolean goalOn = plugin.bossBars.isGoalBarEnabled();
        inv.setItem(GOALBAR_SLOT, KantoPayGui.styled(
                new ItemStack(Material.NETHER_STAR),
                "&6Goal BossBar: " + (goalOn ? "&aON" : "&cOFF"),
                "&7Show live store goal at top of screen",
                "&aClick to toggle"));

        return gui;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
