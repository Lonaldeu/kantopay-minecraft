package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.Skull;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Auto-updating donor head wall and live leaderboard signs ({@code [KP Top]}, {@code [KP Recent]},
 * {@code [KP Goal]}). Persists sign locations to {@code leaderboard-signs.json} and updates sign
 * lines plus adjacent skull skins safely on Folia and Bukkit 1.8-1.21.11.
 */
final class LeaderboardSignManager implements Listener {

    enum Kind { TOP, RECENT, GOAL }

    static final class SignEntry {
        final String world;
        final int x, y, z;
        final Kind kind;
        final int rank;

        SignEntry(String world, int x, int y, int z, Kind kind, int rank) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.kind = kind;
            this.rank = rank;
        }

        boolean matches(Block b) {
            return b != null && b.getWorld() != null
                    && b.getWorld().getName().equals(world)
                    && b.getX() == x && b.getY() == y && b.getZ() == z;
        }

        boolean inChunk(Chunk c) {
            return c != null && c.getWorld() != null
                    && c.getWorld().getName().equals(world)
                    && (x >> 4) == c.getX() && (z >> 4) == c.getZ();
        }
    }

    private final KantoPayPlugin plugin;
    private final File file;
    private final CopyOnWriteArrayList<SignEntry> signs = new CopyOnWriteArrayList<>();

    LeaderboardSignManager(KantoPayPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "leaderboard-signs.json");
    }

    boolean hasSigns() {
        return !signs.isEmpty();
    }

    void load() {
        signs.clear();
        if (!file.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JsonElement root = new JsonParser().parse(raw);
            if (root == null || !root.isJsonArray()) return;
            for (JsonElement el : root.getAsJsonArray()) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                String world = KantoPayApi.optString(o, "world", null);
                String kindStr = KantoPayApi.optString(o, "kind", "top");
                int x = KantoPayApi.optInt(o, "x", 0);
                int y = KantoPayApi.optInt(o, "y", 0);
                int z = KantoPayApi.optInt(o, "z", 0);
                int rank = KantoPayApi.optInt(o, "rank", 1);
                if (world == null || world.isEmpty()) continue;
                Kind kind = parseKind(kindStr);
                if (kind == null) continue;
                signs.add(new SignEntry(world, x, y, z, kind, Math.max(0, Math.min(10, rank))));
            }
            if (!signs.isEmpty()) {
                plugin.getLogger().info("Loaded " + signs.size() + " leaderboard sign(s).");
                plugin.core.stats.fetchServerWideAsync(this::refreshAll);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Could not read leaderboard-signs.json: " + e.getMessage());
        }
    }

    private final Object ioLock = new Object();

    private void save() {
        final String json;
        synchronized (this) {
            JsonArray arr = new JsonArray();
            for (SignEntry e : signs) {
                JsonObject o = new JsonObject();
                o.addProperty("world", e.world);
                o.addProperty("x", e.x);
                o.addProperty("y", e.y);
                o.addProperty("z", e.z);
                o.addProperty("kind", e.kind.name().toLowerCase(Locale.ROOT));
                o.addProperty("rank", e.rank);
                arr.add(o);
            }
            json = plugin.core.gson().toJson(arr);
        }
        if (plugin.isEnabled()) {
            plugin.async(() -> writeJson(json));
        } else {
            writeJson(json);
        }
    }

    private void writeJson(String json) {
        synchronized (ioLock) {
            try {
                File dir = file.getParentFile();
                if (dir != null && !dir.exists()) dir.mkdirs();
                File tmp = new File(file.getAbsolutePath() + ".tmp");
                Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
                try {
                    Files.move(tmp.toPath(), file.toPath(),
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ex) {
                plugin.getLogger().warning("Could not save leaderboard-signs.json: " + ex.getMessage());
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    @SuppressWarnings("deprecation") // SignChangeEvent.getLine/setLine across 1.8..1.21.11
    public void onSignChange(SignChangeEvent event) {
        if (ShopSignListener.isBackSide(event)) return;
        String raw0 = event.getLine(0);
        if (raw0 == null) return;
        String clean0 = strip(raw0).toLowerCase(Locale.ROOT);
        Kind kind;
        if ("[kp top]".equals(clean0) || "[kantopay top]".equals(clean0)) {
            kind = Kind.TOP;
        } else if ("[kp recent]".equals(clean0) || "[kantopay recent]".equals(clean0)) {
            kind = Kind.RECENT;
        } else if ("[kp goal]".equals(clean0) || "[kantopay goal]".equals(clean0)) {
            kind = Kind.GOAL;
        } else {
            return;
        }

        Player player = event.getPlayer();
        if (!player.hasPermission("kantopay.admin")) {
            event.setLine(0, strip(raw0));
            plugin.send(player, "no-permission", "&cYou don't have permission.");
            return;
        }

        int rank = kind == Kind.GOAL ? 0 : parseRank(event.getLine(1));
        Block b = event.getBlock();
        SignEntry entry = new SignEntry(b.getWorld().getName(), b.getX(), b.getY(), b.getZ(), kind, rank);
        signs.removeIf(e -> e.matches(b));
        signs.add(entry);
        save();

        String[] lines = formatLines(entry, plugin.core.stats.top(), plugin.core.stats.recent(),
                plugin.core.stats.goal());
        for (int i = 0; i < 4; i++) {
            event.setLine(i, lines[i]);
        }
        ShopSignListener.tryWaxSign(plugin, b);
        player.sendMessage(Chat.color("&aLive leaderboard sign saved! &7Place a player head above or behind it for auto-updating skins."));
        plugin.core.stats.fetchServerWideAsync(this::refreshAll);
        plugin.syncLater(() -> refreshOne(entry), 2L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (signs.isEmpty()) return;
        Block b = event.getBlock();
        if (signs.removeIf(e -> e.matches(b))) {
            save();
            Player p = event.getPlayer();
            if (p != null && p.hasPermission("kantopay.admin")) {
                p.sendMessage(Chat.color("&7Removed KantoPay leaderboard sign."));
            }
        }
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        if (signs.isEmpty()) return;
        Chunk chunk = event.getChunk();
        for (SignEntry e : signs) {
            if (e.inChunk(chunk)) {
                refreshOne(e);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSignInteract(PlayerInteractEvent event) {
        if (signs.isEmpty() || event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        try {
            if (event.getHand() != EquipmentSlot.HAND) return;
        } catch (Throwable ignored) {
        }
        Block block = event.getClickedBlock();
        if (block == null) return;
        boolean tracked = false;
        for (SignEntry e : signs) {
            if (e.matches(block)) {
                tracked = true;
                break;
            }
        }
        if (!tracked) return;
        event.setCancelled(true);
        Player p = event.getPlayer();
        if (!p.hasPermission("kantopay.top")) {
            plugin.send(p, "no-permission", "&cYou don't have permission.");
            return;
        }
        plugin.shop.openTop(p);
    }

    void refreshAll() {
        if (signs.isEmpty()) return;
        List<StatsCache.Customer> top = plugin.core.stats.top();
        List<StatsCache.Payment> recent = plugin.core.stats.recent();
        StatsCache.Goal goal = plugin.core.stats.goal();
        for (SignEntry e : signs) {
            refreshOne(e, top, recent, goal);
        }
    }

    private void refreshOne(SignEntry e) {
        refreshOne(e, plugin.core.stats.top(), plugin.core.stats.recent(), plugin.core.stats.goal());
    }

    @SuppressWarnings("deprecation") // Sign.setLine works across 1.8..1.21.11
    private void refreshOne(SignEntry e, List<StatsCache.Customer> top,
                            List<StatsCache.Payment> recent, StatsCache.Goal goal) {
        World world = Bukkit.getWorld(e.world);
        if (world == null) return;
        Location loc = new Location(world, e.x, e.y, e.z);
        plugin.syncForLocation(loc, () -> {
            if (!world.isChunkLoaded(e.x >> 4, e.z >> 4)) return;
            Block block = world.getBlockAt(e.x, e.y, e.z);
            BlockState state = block.getState();
            if (!(state instanceof Sign)) {
                if (signs.remove(e)) save();
                return;
            }
            Sign sign = (Sign) state;
            String[] lines = formatLines(e, top, recent, goal);
            for (int i = 0; i < 4; i++) {
                sign.setLine(i, lines[i]);
            }
            sign.update(true, false);

            String headName = targetPlayerName(e, top, recent);
            if (headName != null && headName.matches("[A-Za-z0-9_]{1,16}")) {
                updateAdjacentSkull(block.getRelative(BlockFace.UP), headName);
                Block attached = findAttachedBlock(block);
                if (attached != null) {
                    updateAdjacentSkull(attached.getRelative(BlockFace.UP), headName);
                    updateAdjacentSkull(attached, headName);
                }
            }
        });
    }

    private String[] formatLines(SignEntry e, List<StatsCache.Customer> top,
                                 List<StatsCache.Payment> recent, StatsCache.Goal goal) {
        if (e.kind == Kind.TOP) {
            int idx = e.rank - 1;
            if (top != null && idx >= 0 && idx < top.size()) {
                StatsCache.Customer c = top.get(idx);
                return new String[]{
                        "§6§lTop #" + e.rank,
                        "§f" + trim15(Chat.sanitize(c.player)),
                        "§a" + trim15(plugin.core.stats.money(c.spent)),
                        "§7" + c.orders + (c.orders == 1 ? " order" : " orders")
                };
            }
            return new String[]{"§6§lTop #" + e.rank, "§7-", "§8No data", ""};
        }
        if (e.kind == Kind.RECENT) {
            int idx = e.rank - 1;
            if (recent != null && idx >= 0 && idx < recent.size()) {
                StatsCache.Payment p = recent.get(idx);
                return new String[]{
                        "§b§lRecent #" + e.rank,
                        "§f" + trim15(Chat.sanitize(p.player)),
                        "§e" + trim15(Chat.sanitize(p.product)),
                        "§a" + trim15(plugin.core.stats.money(p.amount))
                };
            }
            return new String[]{"§b§lRecent #" + e.rank, "§7-", "§8No data", ""};
        }
        // GOAL
        if (goal == null) {
            return new String[]{"§6§lStore Goal", "§7Loading...", "", ""};
        }
        String cur = currencyPrefix(goal);
        if (goal.target != null && goal.target > 0) {
            double pct = goal.progress != null ? goal.progress : Math.min(100.0, (goal.revenue * 100.0) / goal.target);
            int filled = Math.max(0, Math.min(10, (int) Math.round(pct / 10.0)));
            StringBuilder bar = new StringBuilder("§a");
            for (int i = 0; i < 10; i++) {
                if (i == filled) bar.append("§7");
                bar.append(i < filled ? "|" : ".");
            }
            return new String[]{
                    "§6§lStore Goal",
                    bar.toString(),
                    "§f" + String.format(Locale.ROOT, "%.0f%%", pct),
                    "§7" + trim15(cur + String.format(Locale.ROOT, "%.0f", goal.revenue)
                            + "/" + cur + String.format(Locale.ROOT, "%.0f", goal.target))
            };
        }
        return new String[]{
                "§6§lStore Goal",
                "§a" + trim15(cur + String.format(Locale.ROOT, "%,.0f", goal.revenue)),
                "§7" + goal.orders + " orders",
                "§8" + (goal.period == null ? "" : goal.period)
        };
    }

    private static String targetPlayerName(SignEntry e, List<StatsCache.Customer> top,
                                           List<StatsCache.Payment> recent) {
        int idx = e.rank - 1;
        if (e.kind == Kind.TOP && top != null && idx >= 0 && idx < top.size()) {
            return top.get(idx).player;
        }
        if (e.kind == Kind.RECENT && recent != null && idx >= 0 && idx < recent.size()) {
            return recent.get(idx).player;
        }
        return null;
    }

    void clearAll() {
        signs.clear();
        clearCache();
    }

    void clearCache() {
        try {
            SpigotSkullHelper.clearCache();
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation") // Fallback to setOwner on 1.8..1.17
    private void updateAdjacentSkull(Block block, String playerName) {
        if (block == null) return;
        String matName = block.getType().name();
        if (!matName.contains("SKULL") && !matName.contains("HEAD")) return;
        BlockState state = block.getState();
        if (!(state instanceof Skull)) return;
        Skull skull = (Skull) state;
        try {
            if (SpigotSkullHelper.tryApplyAsync(plugin, block, skull, playerName)) {
                return;
            }
        } catch (Throwable ignored) {
            // Pre-1.18 Bukkit lacks PlayerProfile API - fall back below.
        }
        try {
            String current = skull.getOwner();
            if (current != null && current.equalsIgnoreCase(playerName)) return;
            skull.setOwner(playerName);
        } catch (Throwable ignored) {
            return;
        }
        skull.update(true, false);
    }

    private static final Method GET_BLOCK_DATA = findGetBlockData();
    private static final Class<?> DIRECTIONAL_CLASS = findDirectionalClass();
    private static final Method DIRECTIONAL_GET_FACING = findGetFacing(DIRECTIONAL_CLASS);

    private static Method findGetBlockData() {
        try {
            return Block.class.getMethod("getBlockData");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findDirectionalClass() {
        try {
            return Class.forName("org.bukkit.block.data.Directional");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findGetFacing(Class<?> dir) {
        if (dir == null) return null;
        try {
            return dir.getMethod("getFacing");
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation") // Legacy org.bukkit.material.Sign fallback on 1.8..1.12
    private static Block findAttachedBlock(Block signBlock) {
        if (GET_BLOCK_DATA != null) {
            try {
                Object data = GET_BLOCK_DATA.invoke(signBlock);
                if (DIRECTIONAL_CLASS != null && DIRECTIONAL_GET_FACING != null && DIRECTIONAL_CLASS.isInstance(data)) {
                    BlockFace facing = (BlockFace) DIRECTIONAL_GET_FACING.invoke(data);
                    return signBlock.getRelative(facing.getOppositeFace());
                }
                return null;
            } catch (Throwable ignored) {
            }
        }
        try {
            Object matData = signBlock.getState().getData();
            if (matData instanceof org.bukkit.material.Sign) {
                org.bukkit.material.Sign ms = (org.bukkit.material.Sign) matData;
                if (ms.isWallSign()) {
                    return signBlock.getRelative(ms.getAttachedFace());
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String currencyPrefix(StatsCache.Goal g) {
        String cp = plugin.config().getString("placeholders.currency-prefix", "");
        if (cp != null && !cp.isEmpty()) return cp;
        String cur = g.currency == null ? "" : g.currency.trim();
        if ("PHP".equalsIgnoreCase(cur)) return "₱";
        return cur.isEmpty() ? "" : cur + " ";
    }

    private static Kind parseKind(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("top".equals(s)) return Kind.TOP;
        if ("recent".equals(s)) return Kind.RECENT;
        if ("goal".equals(s)) return Kind.GOAL;
        return null;
    }

    private static int parseRank(String raw) {
        if (raw == null) return 1;
        String digits = strip(raw).replace("#", "").trim();
        if (digits.isEmpty()) return 1;
        try {
            return Math.max(1, Math.min(10, Integer.parseInt(digits)));
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    private static String strip(String s) {
        if (s == null) return "";
        String stripped = ChatColor.stripColor(Chat.color(s));
        return stripped == null ? "" : stripped.trim();
    }

    private static String trim15(String s) {
        if (s == null) return "";
        return s.length() > 15 ? s.substring(0, 15) : s;
    }
}
