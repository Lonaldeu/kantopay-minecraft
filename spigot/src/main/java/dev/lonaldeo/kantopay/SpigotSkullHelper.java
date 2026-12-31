package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Skull;
import org.bukkit.entity.Player;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.profile.PlayerProfile;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Isolated 1.18+ {@link PlayerProfile} helper so pre-1.18 servers never resolve missing
 * profile types when loading {@link LeaderboardSignManager}. Resolves skull textures off the
 * main thread with a bounded TTL cache and in-flight deduplication.
 */
final class SpigotSkullHelper {

    private static final long CACHE_TTL_MS = 30L * 60_000L;
    private static final long NEGATIVE_CACHE_TTL_MS = 5L * 60_000L;
    private static final int MAX_CACHE_ENTRIES = 64;

    private static final class CachedProfile {
        final PlayerProfile profile;
        final long expiresAtMs;

        CachedProfile(PlayerProfile profile, long expiresAtMs) {
            this.profile = profile;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final ConcurrentHashMap<String, CachedProfile> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<BlockPos>> IN_FLIGHT = new ConcurrentHashMap<>();

    private static final class BlockPos {
        final String world;
        final int x, y, z;

        BlockPos(String world, int x, int y, int z) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private SpigotSkullHelper() {
    }

    static boolean applyToMeta(SkullMeta meta, String playerName) {
        String key = playerName.toLowerCase(Locale.ROOT);
        Player online = Bukkit.getPlayerExact(playerName);
        if (online != null) {
            PlayerProfile prof = online.getPlayerProfile();
            if (prof != null) {
                putCache(key, prof, CACHE_TTL_MS);
                meta.setOwnerProfile(prof);
                return true;
            }
        }
        long now = System.currentTimeMillis();
        CachedProfile cached = CACHE.get(key);
        if (cached != null && now < cached.expiresAtMs) {
            if (cached.profile != null) {
                meta.setOwnerProfile(cached.profile);
            }
            return true;
        }
        // Trigger background resolution so subsequent opens show the resolved skin without blocking.
        if (IN_FLIGHT.putIfAbsent(key, java.util.Collections.emptyList()) == null) {
            Bukkit.createPlayerProfile(playerName).update().whenComplete((resolved, err) -> {
                IN_FLIGHT.remove(key);
                if (err != null || resolved == null) {
                    putCache(key, null, NEGATIVE_CACHE_TTL_MS);
                } else {
                    putCache(key, resolved, CACHE_TTL_MS);
                }
            });
        }
        return true;
    }

    static boolean tryApplyAsync(KantoPayPlugin plugin, Block block, String playerName) {
        BlockState state = block.getState();
        if (!(state instanceof Skull)) return true;
        return tryApplyAsync(plugin, block, (Skull) state, playerName);
    }

    static boolean tryApplyAsync(KantoPayPlugin plugin, Block block, Skull skull, String playerName) {
        PlayerProfile current = skull.getOwnerProfile();
        if (current != null && playerName.equalsIgnoreCase(current.getName()) && current.isComplete()) {
            return true;
        }

        String key = playerName.toLowerCase(Locale.ROOT);
        Player online = Bukkit.getPlayerExact(playerName);
        if (online != null) {
            PlayerProfile prof = online.getPlayerProfile();
            if (prof != null) {
                putCache(key, prof, CACHE_TTL_MS);
                skull.setOwnerProfile(prof);
                skull.update(true, false);
                return true;
            }
        }

        long now = System.currentTimeMillis();
        CachedProfile cached = CACHE.get(key);
        if (cached != null && now < cached.expiresAtMs) {
            if (cached.profile != null) {
                skull.setOwnerProfile(cached.profile);
                skull.update(true, false);
            }
            return true;
        }

        BlockPos pos = new BlockPos(block.getWorld().getName(), block.getX(), block.getY(), block.getZ());
        boolean startLookup = false;
        synchronized (IN_FLIGHT) {
            List<BlockPos> waiters = IN_FLIGHT.get(key);
            if (waiters == null || waiters.isEmpty()) {
                waiters = new ArrayList<>(2);
                waiters.add(pos);
                IN_FLIGHT.put(key, waiters);
                startLookup = true;
            } else if (waiters.size() < 16) {
                waiters.add(pos);
            }
        }
        if (!startLookup) return true;

        Bukkit.createPlayerProfile(playerName).update().whenComplete((resolved, err) -> {
            List<BlockPos> targets;
            synchronized (IN_FLIGHT) {
                targets = IN_FLIGHT.remove(key);
            }
            if (err != null || resolved == null) {
                putCache(key, null, NEGATIVE_CACHE_TTL_MS);
                return;
            }
            if (targets == null || !plugin.isEnabled()) return;
            putCache(key, resolved, CACHE_TTL_MS);
            for (BlockPos bp : targets) {
                World world = Bukkit.getWorld(bp.world);
                if (world == null) continue;
                Location loc = new Location(world, bp.x, bp.y, bp.z);
                plugin.syncForLocation(loc, () -> {
                    if (!plugin.isEnabled() || !world.isChunkLoaded(bp.x >> 4, bp.z >> 4)) return;
                    BlockState st = world.getBlockAt(bp.x, bp.y, bp.z).getState();
                    if (st instanceof Skull) {
                        Skull sk = (Skull) st;
                        sk.setOwnerProfile(resolved);
                        sk.update(true, false);
                    }
                });
            }
        });
        return true;
    }

    private static void putCache(String key, PlayerProfile profile, long ttlMs) {
        long now = System.currentTimeMillis();
        if (CACHE.size() >= MAX_CACHE_ENTRIES) {
            CACHE.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs);
            if (CACHE.size() >= MAX_CACHE_ENTRIES) {
                CACHE.clear();
            }
        }
        CACHE.put(key, new CachedProfile(profile, now + ttlMs));
    }

    static void clearCache() {
        CACHE.clear();
        synchronized (IN_FLIGHT) {
            IN_FLIGHT.clear();
        }
    }
}
