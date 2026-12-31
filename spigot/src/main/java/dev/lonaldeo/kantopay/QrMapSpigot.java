package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Displays a temporary in-hand QR Ph map using one reusable contextual {@link MapView}.
 * Prefers a packet-only virtual main-hand override ({@link SpigotFakeHand}) on Java 1.18+ so
 * the player's real inventory is untouched, with an empty-hotbar fallback on Bedrock/Geyser and
 * legacy servers.
 */
final class QrMapSpigot {

    private static final String MARKER = "§0§k§r§8KantoPay QR";
    private static final long AUTO_DISMISS_TICKS = 90L * 20L;
    private static final Material FILLED_MAP_MAT = Material.matchMaterial("FILLED_MAP");
    private static final Method GET_ITEM_IN_MAIN_HAND = findMainHandMethod();

    private static Method findMainHandMethod() {
        try {
            return PlayerInventory.class.getMethod("getItemInMainHand");
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static ItemStack heldMainHand(Player p) {
        PlayerInventory inv = p.getInventory();
        if (GET_ITEM_IN_MAIN_HAND != null) {
            try {
                return (ItemStack) GET_ITEM_IN_MAIN_HAND.invoke(inv);
            } catch (Throwable ignored) {
            }
        }
        return inv.getItemInHand();
    }

    private final KantoPayPlugin plugin;
    private volatile MapView mapView;
    private volatile MapRenderer qrRenderer;
    private final ConcurrentHashMap<UUID, byte[]> pixelsByPlayer = new ConcurrentHashMap<>();
    private final Set<UUID> rendered = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, Integer> placedSlotByPlayer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> previousSlotByPlayer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Platform.Task> expiryByPlayer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Platform.Task> actionbarByPlayer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> expiresAtByPlayer = new ConcurrentHashMap<>();

    QrMapSpigot(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    boolean isActive(Player p) {
        return p != null && pixelsByPlayer.containsKey(p.getUniqueId());
    }

    static boolean isQrItem(ItemStack item) {
        if (item == null) return false;
        Material t = item.getType();
        if (t != Material.MAP && t != FILLED_MAP_MAT) return false;
        if (!item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.hasLore() && meta.getLore().contains(MARKER);
    }

    void show(Player player, byte[] pixels) {
        show(player, pixels, true, null);
    }

    void show(Player player, byte[] pixels, boolean directPay) {
        show(player, pixels, directPay, null);
    }

    void show(Player player, byte[] pixels, boolean directPay, String amount) {
        if (player == null || !player.isOnline() || pixels == null || pixels.length != QrMap.SIZE * QrMap.SIZE) {
            return;
        }
        final UUID uuid = player.getUniqueId();
        final String playerName = player.getName();
        if (FoliaScheduler.PRESENT && mapView == null) {
            // On Folia, Bukkit.createMap(overworld) must run on GlobalRegionScheduler.
            plugin.sync(() -> {
                MapView view = ensureMapView();
                if (view == null || !plugin.isEnabled()) return;
                Player online = Bukkit.getPlayer(uuid);
                if (online != null && online.isOnline()) {
                    showWithView(online, uuid, playerName, view, pixels, directPay, amount);
                }
            });
            return;
        }
        plugin.syncFor(player, () -> {
            if (!player.isOnline()) return;
            MapView view = ensureMapView();
            if (view == null) return;
            showWithView(player, uuid, playerName, view, pixels, directPay, amount);
        });
    }

    private void showWithView(Player player, UUID uuid, String playerName, MapView view,
                              byte[] pixels, boolean directPay, String amount) {
        cancelExpiry(uuid);
        clearPlacedSlot(player, uuid);

        pixelsByPlayer.put(uuid, pixels);
        rendered.remove(uuid);

        ItemStack mapItem = buildMapItem(view);
        boolean bedrock = plugin.core.crossplay.isBedrock(playerName, uuid.toString());
        boolean shown = false;

        if (!bedrock) {
            try {
                shown = SpigotFakeHand.send(player, mapItem);
            } catch (Throwable ignored) {
                // CraftBukkit / pre-1.18 - fall back to an empty hotbar slot below
            }
        }
        if (!shown) {
            shown = placeInEmptyHotbar(player, uuid, mapItem);
        }
        if (!shown) {
            pixelsByPlayer.remove(uuid);
            rendered.remove(uuid);
            return;
        }

        try {
            player.sendMap(view);
        } catch (Throwable ignored) {
        }

        if (directPay) {
            plugin.send(player, "qr-map-hint",
                    "&e&lScan the QR in your hand &7with GCash, Maya or any QR Ph app &8(switch slot to close)");
        } else {
            plugin.send(player, "qr-map-url-hint",
                    "&e&lScan the QR in your hand &7with your phone camera to open checkout &8(switch slot to close)");
        }

        long expiresAt = System.currentTimeMillis() + AUTO_DISMISS_TICKS * 50L;
        expiresAtByPlayer.put(uuid, expiresAt);
        sendCountdownBar(player, uuid, directPay, amount);
        scheduleActionbarTick(uuid, directPay, amount);
        expiryByPlayer.put(uuid, plugin.asyncLater(() -> dismiss(playerName), AUTO_DISMISS_TICKS));
    }

    void dismiss(String playerName) {
        if (playerName == null || playerName.isEmpty()) return;
        plugin.sync(() -> {
            Player p = Bukkit.getPlayerExact(playerName);
            if (p != null && p.isOnline()) dismiss(p);
        });
    }

    void dismissOnQuit(Player player) {
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        cancelExpiry(uuid);
        pixelsByPlayer.remove(uuid);
        rendered.remove(uuid);
        try {
            clearPlacedSlot(player, uuid);
        } catch (Throwable ignored) {
            placedSlotByPlayer.remove(uuid);
            previousSlotByPlayer.remove(uuid);
        }
    }

    void dismiss(Player player) {
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        cancelExpiry(uuid);
        boolean hadActive = pixelsByPlayer.remove(uuid) != null;
        rendered.remove(uuid);
        Integer placed = placedSlotByPlayer.get(uuid);
        if (!hadActive && placed == null) return;

        plugin.syncFor(player, () -> {
            if (!player.isOnline()) {
                placedSlotByPlayer.remove(uuid);
                previousSlotByPlayer.remove(uuid);
                return;
            }
            clearActionBar(player);
            clearPlacedSlot(player, uuid);
            try {
                SpigotFakeHand.send(player, heldMainHand(player));
            } catch (Throwable ignored) {
            }
            try {
                player.updateInventory();
            } catch (Throwable ignored) {
            }
        });
    }

    void clearAll() {
        for (Map.Entry<UUID, Platform.Task> e : actionbarByPlayer.entrySet()) {
            e.getValue().cancel();
        }
        actionbarByPlayer.clear();
        expiresAtByPlayer.clear();
        for (UUID uuid : new ArrayList<>(pixelsByPlayer.keySet())) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline() && !FoliaScheduler.PRESENT) {
                clearActionBar(p);
                if (!placedSlotByPlayer.containsKey(uuid)) {
                    try {
                        SpigotFakeHand.send(p, heldMainHand(p));
                        p.updateInventory();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        for (Map.Entry<UUID, Platform.Task> e : expiryByPlayer.entrySet()) {
            e.getValue().cancel();
        }
        expiryByPlayer.clear();
        pixelsByPlayer.clear();
        rendered.clear();
        for (UUID uuid : new ArrayList<>(placedSlotByPlayer.keySet())) {
            Player p = Bukkit.getPlayer(uuid);
            if (!FoliaScheduler.PRESENT && p != null) {
                clearPlacedSlot(p, uuid);
            } else {
                placedSlotByPlayer.remove(uuid);
            }
        }
        previousSlotByPlayer.clear();
        MapView view = this.mapView;
        MapRenderer renderer = this.qrRenderer;
        this.mapView = null;
        this.qrRenderer = null;
        if (view != null && renderer != null) {
            try {
                view.removeRenderer(renderer);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Removes any leftover fallback QR map left behind in a player's inventory after a server
     * crash or Folia plugin disable, without touching an active QR checkout.
     */
    void scrubOrphanedQrItems(Player player) {
        if (player == null) return;
        plugin.syncFor(player, () -> {
            if (!player.isOnline() || isActive(player)) return;
            PlayerInventory inv = player.getInventory();
            int limit = Math.min(36, inv.getSize());
            for (int i = 0; i < limit; i++) {
                if (isQrItem(inv.getItem(i))) {
                    inv.setItem(i, null);
                }
            }
        });
    }

    void onDeath(Player player, List<ItemStack> drops) {
        if (drops != null && !drops.isEmpty()) {
            drops.removeIf(QrMapSpigot::isQrItem);
        }
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        cancelExpiry(uuid);
        pixelsByPlayer.remove(uuid);
        rendered.remove(uuid);
        clearActionBar(player);
        clearPlacedSlot(player, uuid);
    }

    private void cancelExpiry(UUID uuid) {
        Platform.Task prev = expiryByPlayer.remove(uuid);
        if (prev != null) prev.cancel();
        Platform.Task bar = actionbarByPlayer.remove(uuid);
        if (bar != null) bar.cancel();
        expiresAtByPlayer.remove(uuid);
    }

    private void scheduleActionbarTick(UUID uuid, boolean directPay, String amount) {
        if (!plugin.isEnabled() || !pixelsByPlayer.containsKey(uuid)) return;
        Long expiresAt = expiresAtByPlayer.get(uuid);
        if (expiresAt == null || System.currentTimeMillis() >= expiresAt) return;
        Platform.Task task = plugin.asyncLater(() -> {
            if (!plugin.isEnabled() || !pixelsByPlayer.containsKey(uuid)) return;
            Long exp = expiresAtByPlayer.get(uuid);
            if (exp == null || System.currentTimeMillis() >= exp) return;
            Player online = Bukkit.getPlayer(uuid);
            if (online == null || !online.isOnline()) return;
            plugin.syncFor(online, () -> {
                if (!online.isOnline() || !pixelsByPlayer.containsKey(uuid)) return;
                sendCountdownBar(online, uuid, directPay, amount);
            });
            scheduleActionbarTick(uuid, directPay, amount);
        }, 20L);
        Platform.Task old = actionbarByPlayer.put(uuid, task);
        if (old != null) old.cancel();
    }

    private void sendCountdownBar(Player player, UUID uuid, boolean directPay, String amount) {
        Long expiresAt = expiresAtByPlayer.get(uuid);
        if (expiresAt == null) return;
        long remSec = Math.max(0L, (expiresAt - System.currentTimeMillis() + 999L) / 1000L);
        if (remSec <= 0L) return;
        String amtPart = (amount != null && !amount.trim().isEmpty())
                ? " &f(" + Chat.sanitize(amount.trim()) + ")" : "";
        String msg = (directPay ? "&e&lScan QR Ph" : "&e&lScan QR to Checkout")
                + amtPart + " &8· &f" + remSec + "s &8· &7Switch slot to close";
        sendActionBar(player, msg);
    }

    private static void sendActionBar(Player p, String legacy) {
        try {
            com.cryptomorin.xseries.messages.ActionBar.sendActionBar(p, Text.fit(Chat.color(legacy)));
        } catch (Throwable ignored) {
            // CraftBukkit / unsupported server - chat hint was already sent
        }
    }

    private static void clearActionBar(Player p) {
        try {
            com.cryptomorin.xseries.messages.ActionBar.clearActionBar(p);
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation") // getItemInHand / setDurability needed for 1.8 support
    private boolean placeInEmptyHotbar(Player player, UUID uuid, ItemStack mapItem) {
        PlayerInventory inv = player.getInventory();
        int held = inv.getHeldItemSlot();
        int target = -1;
        if (isAir(inv.getItem(held))) {
            target = held;
        } else {
            for (int i = 0; i < 9; i++) {
                if (isAir(inv.getItem(i))) {
                    target = i;
                    break;
                }
            }
        }
        if (target < 0) return false; // Never overwrite player gear when hotbar is full
        inv.setItem(target, mapItem);
        placedSlotByPlayer.put(uuid, target);
        if (target != held) {
            previousSlotByPlayer.put(uuid, held);
            inv.setHeldItemSlot(target);
        } else {
            previousSlotByPlayer.remove(uuid);
        }
        return true;
    }

    private void clearPlacedSlot(Player player, UUID uuid) {
        Integer prev = previousSlotByPlayer.remove(uuid);
        Integer slot = placedSlotByPlayer.remove(uuid);
        if (slot == null) return;
        PlayerInventory inv = player.getInventory();
        ItemStack inSlot = inv.getItem(slot);
        if (isQrItem(inSlot)) {
            inv.setItem(slot, null);
        } else {
            for (int i = 0; i < 9; i++) {
                if (isQrItem(inv.getItem(i))) inv.setItem(i, null);
            }
        }
        if (prev != null && inv.getHeldItemSlot() == slot) {
            inv.setHeldItemSlot(prev);
        }
    }

    @SuppressWarnings("deprecation") // 1.8..1.12 map durability fallback
    private static ItemStack buildMapItem(MapView view) {
        ItemStack item = MenuGui.baseItem("FILLED_MAP", Material.MAP);
        int id = mapId(view);
        ItemMeta raw = item.getItemMeta();
        if (raw instanceof MapMeta) {
            MapMeta meta = (MapMeta) raw;
            boolean bound = false;
            try {
                meta.setMapView(view);
                bound = true;
            } catch (Throwable t) {
                try {
                    meta.setMapId(id);
                    bound = true;
                } catch (Throwable ignored) {
                }
            }
            meta.setDisplayName(Text.fit(ShopData.renderItemLine("&e&lScan QR to Pay", "§e")));
            meta.setLore(Collections.singletonList(MARKER));
            try {
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            } catch (Throwable ignored) {
            }
            item.setItemMeta(meta);
            if (!bound) {
                try {
                    item.setDurability((short) id);
                } catch (Throwable ignored) {
                }
            }
        } else if (raw != null) {
            raw.setDisplayName(Text.fit(ShopData.renderItemLine("&e&lScan QR to Pay", "§e")));
            raw.setLore(Collections.singletonList(MARKER));
            item.setItemMeta(raw);
            try {
                item.setDurability((short) id);
            } catch (Throwable ignored) {
            }
        }
        return item;
    }

    private synchronized MapView ensureMapView() {
        if (mapView != null) return mapView;
        if (Bukkit.getWorlds().isEmpty()) return null;
        World world = Bukkit.getWorlds().get(0);
        File idFile = new File(plugin.getDataFolder(), ".qrmap-id");
        MapView view = null;
        if (idFile.isFile()) {
            try {
                String txt = new String(Files.readAllBytes(idFile.toPath()), StandardCharsets.UTF_8).trim();
                int saved = Integer.parseInt(txt);
                view = findExistingMap(saved);
            } catch (Throwable ignored) {
            }
        }
        if (view == null) {
            view = Bukkit.createMap(world);
            final int id = mapId(view);
            if (id >= 0) {
                plugin.async(() -> {
                    try {
                        Files.write(idFile.toPath(), String.valueOf(id).getBytes(StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {
                    }
                });
            }
        }
        for (MapRenderer r : new ArrayList<>(view.getRenderers())) {
            view.removeRenderer(r);
        }
        try {
            view.setTrackingPosition(false);
        } catch (Throwable ignored) {
        }
        try {
            view.setLocked(true);
        } catch (Throwable ignored) {
        }
        MapRenderer renderer = new MapRenderer(true) {
            @Override
            public void render(MapView v, MapCanvas canvas, Player player) {
                if (player == null) return;
                UUID uuid = player.getUniqueId();
                byte[] px = pixelsByPlayer.get(uuid);
                if (px == null || px.length != QrMap.SIZE * QrMap.SIZE) return;
                if (!rendered.add(uuid)) return;
                for (int y = 0; y < QrMap.SIZE; y++) {
                    int row = y * QrMap.SIZE;
                    for (int x = 0; x < QrMap.SIZE; x++) {
                        canvas.setPixel(x, y, px[row + x]);
                    }
                }
            }
        };
        view.addRenderer(renderer);
        this.qrRenderer = renderer;
        this.mapView = view;
        return view;
    }

    private static MapView findExistingMap(int id) {
        try {
            Method m = Bukkit.class.getMethod("getMap", int.class);
            return (MapView) m.invoke(null, id);
        } catch (NoSuchMethodException e) {
            try {
                Method m = Bukkit.class.getMethod("getMap", short.class);
                return (MapView) m.invoke(null, (short) id);
            } catch (Throwable ignored) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int mapId(MapView view) {
        try {
            Method m = MapView.class.getMethod("getId");
            Object res = m.invoke(view);
            return res instanceof Number ? ((Number) res).intValue() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean isAir(ItemStack s) {
        return s == null || s.getType() == Material.AIR;
    }
}
