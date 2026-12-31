package dev.lonaldeo.kantopay;

import org.bukkit.ChatColor;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Click-to-open store signs ({@code [KantoPay]} or {@code [Shop]} on line 1). Admins can place a
 * sign pointing to the main store, a specific menu/product, cart, gift picker, purchases, or claim.
 * Never hijacks non-admin {@code [Shop]} signs (e.g. ChestShop).
 */
final class ShopSignListener implements Listener {

    static final String HEADER_KANTOPAY = "§8[§6KantoPay§8]";
    static final String HEADER_SHOP = "§8[§6Shop§8]";
    private static final long CLICK_DEBOUNCE_MS = 500L;

    private static final int MAX_CLICK_CACHE = 256;
    private static final java.lang.reflect.Method SIGN_GET_SIDE = findMethod(SignChangeEvent.class, "getSide");
    private static final java.lang.reflect.Method SIGN_SET_WAXED = findMethod(Sign.class, "setWaxed", boolean.class);

    private static java.lang.reflect.Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private final KantoPayPlugin plugin;
    private final ConcurrentHashMap<UUID, Long> lastClickMs = new ConcurrentHashMap<>();

    ShopSignListener(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    void forgetPlayer(UUID uuid) {
        if (uuid != null) lastClickMs.remove(uuid);
    }

    void clear() {
        lastClickMs.clear();
    }

    static boolean isBackSide(SignChangeEvent event) {
        if (SIGN_GET_SIDE == null) return false;
        try {
            Object side = SIGN_GET_SIDE.invoke(event);
            return side != null && "BACK".equals(String.valueOf(side));
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void tryWaxSign(KantoPayPlugin plugin, Block block) {
        if (SIGN_SET_WAXED == null || block == null) return;
        org.bukkit.Location loc = block.getLocation();
        plugin.syncForLocation(loc, () -> {
            if (!block.getType().name().contains("SIGN")) return;
            org.bukkit.block.BlockState st = block.getState();
            if (!(st instanceof Sign)) return;
            try {
                SIGN_SET_WAXED.invoke(st, Boolean.TRUE);
                st.update(false, false);
            } catch (Throwable ignored) {
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    @SuppressWarnings("deprecation") // getLine/setLine works across 1.8..1.21.11
    public void onSignChange(SignChangeEvent event) {
        if (isBackSide(event)) return;
        String raw0 = event.getLine(0);
        if (raw0 == null) return;
        String clean0 = strip(raw0);
        boolean isKpTag = "[kantopay]".equalsIgnoreCase(clean0);
        boolean isShopTag = "[shop]".equalsIgnoreCase(clean0);
        if (!isKpTag && !isShopTag) return;

        Player player = event.getPlayer();
        if (!player.hasPermission("kantopay.admin")) {
            if (isKpTag) {
                event.setLine(0, clean0);
                plugin.send(player, "no-permission", "&cYou don't have permission.");
            }
            return;
        }

        String raw1 = event.getLine(1);
        String clean1 = strip(raw1);
        String raw2 = event.getLine(2);
        String clean2 = strip(raw2);
        String raw3 = event.getLine(3);
        String clean3 = strip(raw3);

        // Do not hijack ChestShop-style admin [Shop] signs whose line 2 does not match KantoPay
        if (isShopTag && !clean1.isEmpty() && !matchesKnownTarget(clean1)
                && (!clean2.isEmpty() || !clean3.isEmpty())) {
            return;
        }

        event.setLine(0, isKpTag ? HEADER_KANTOPAY : HEADER_SHOP);
        event.setLine(1, clean1.isEmpty() ? "§eOpen Store" : "§f" + clean1);
        if (clean2.isEmpty()) {
            List<ShopData.CatalogProduct> hits = clean1.isEmpty()
                    ? java.util.Collections.emptyList()
                    : plugin.shop.findProducts(clean1);
            if (hits.size() == 1) {
                ShopData.CatalogProduct cp = hits.get(0);
                String price = cp.effectiveAmount != null && !cp.effectiveAmount.isEmpty()
                        ? cp.effectiveAmount : cp.amount;
                event.setLine(2, price != null && !price.isEmpty() ? "§a" + price : "§7Click to open");
            } else {
                event.setLine(2, "§7Click to open");
            }
        }
        tryWaxSign(plugin, event.getBlock());
        player.sendMessage(Chat.color("&aKantoPay shop sign created! &7Players can right-click it to open the store."));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    @SuppressWarnings("deprecation") // Sign.getLine works across 1.8..1.21.11
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        try {
            if (event.getHand() != EquipmentSlot.HAND) return;
        } catch (Throwable ignored) {
            // Pre-1.9 Bukkit has no off-hand
        }
        Block block = event.getClickedBlock();
        if (block == null || !block.getType().name().contains("SIGN")) return;
        org.bukkit.block.BlockState state = block.getState();
        if (!(state instanceof Sign)) return;
        Sign sign = (Sign) state;
        String line0 = sign.getLine(0);
        if (!HEADER_KANTOPAY.equals(line0) && !HEADER_SHOP.equals(line0)) return;

        // Cancel so 1.20+ clients don't open the sign text editor
        event.setCancelled(true);

        Player player = event.getPlayer();
        long now = System.currentTimeMillis();
        UUID uuid = player.getUniqueId();
        if (lastClickMs.size() > MAX_CLICK_CACHE) {
            lastClickMs.entrySet().removeIf(e -> now - e.getValue() > 10_000L);
        }
        Long prev = lastClickMs.get(uuid);
        if (prev != null && now - prev < CLICK_DEBOUNCE_MS) return;
        lastClickMs.put(uuid, now);

        if (!plugin.core.isConnected() && plugin.shop.menus().isEmpty()) {
            player.sendMessage(Chat.color("&cThe store is currently offline."));
            return;
        }

        String target = strip(sign.getLine(1));
        String lower = target.toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || "open store".equals(lower) || "store".equals(lower)
                || "main".equals(lower) || "buy".equals(lower)) {
            if (!player.hasPermission("kantopay.buy")) {
                plugin.send(player, "no-permission", "&cYou don't have permission.");
                return;
            }
            openMainOrList(player);
            return;
        }
        if ("cart".equals(lower)) {
            if (!player.hasPermission("kantopay.cart")) {
                plugin.send(player, "no-permission", "&cYou don't have permission.");
                return;
            }
            plugin.shop.openCart(player);
            return;
        }
        if ("gift".equals(lower)) {
            if (!player.hasPermission("kantopay.gift") || !player.hasPermission("kantopay.buy")) {
                plugin.send(player, "no-permission", "&cYou don't have permission.");
                return;
            }
            plugin.shop.openGiftPicker(player, GiftPickerGui.Mode.STORE, 0);
            return;
        }
        if ("purchases".equals(lower)) {
            plugin.commands.runSelfPurchases(player);
            return;
        }
        if ("claim".equals(lower) || "redeliver".equals(lower)) {
            plugin.commands.runSelfRedeliver(player);
            return;
        }
        if ("top".equals(lower) || "leaderboard".equals(lower) || "lb".equals(lower)) {
            if (!player.hasPermission("kantopay.top")) {
                plugin.send(player, "no-permission", "&cYou don't have permission.");
                return;
            }
            plugin.shop.openTop(player);
            return;
        }

        if (!player.hasPermission("kantopay.buy")) {
            plugin.send(player, "no-permission", "&cYou don't have permission.");
            return;
        }

        ShopData.Menu menu = findMenu(target);
        if (menu != null) {
            plugin.shop.openMenu(player, menu);
            return;
        }

        List<ShopData.CatalogProduct> hits = plugin.shop.findProducts(target);
        if (hits.size() == 1) {
            ShopData.CatalogProduct cp = hits.get(0);
            if (!cp.variants.isEmpty()) {
                plugin.shop.openVariantMenu(player, cp, null);
            } else {
                plugin.shop.startPurchase(player, cp.id, null);
            }
            return;
        }
        openMainOrList(player);
    }

    private void openMainOrList(Player player) {
        ShopData.Menu main = ShopService.mainMenu(plugin.shop.menus());
        if (main != null) plugin.shop.openMenu(player, main);
        else plugin.shop.listProducts(player);
    }

    private boolean matchesKnownTarget(String target) {
        String lower = target.toLowerCase(Locale.ROOT);
        if ("open store".equals(lower) || "store".equals(lower) || "main".equals(lower)
                || "buy".equals(lower) || "cart".equals(lower) || "gift".equals(lower)
                || "purchases".equals(lower) || "claim".equals(lower) || "redeliver".equals(lower)
                || "top".equals(lower) || "leaderboard".equals(lower) || "lb".equals(lower)) {
            return true;
        }
        if (findMenu(target) != null) return true;
        return !plugin.shop.findProducts(target).isEmpty();
    }

    private ShopData.Menu findMenu(String target) {
        ShopData.Menu byCmd = plugin.shop.findByCommand(target);
        if (byCmd != null) return byCmd;
        for (ShopData.Menu m : plugin.shop.menus()) {
            if (m.name != null && m.name.equalsIgnoreCase(target)) return m;
        }
        return null;
    }

    private static String strip(String s) {
        if (s == null) return "";
        String stripped = ChatColor.stripColor(Chat.color(s));
        return stripped == null ? "" : stripped.trim();
    }
}
