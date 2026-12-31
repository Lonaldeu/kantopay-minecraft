package dev.lonaldeo.kantopay;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The {@link Platform} for a vanilla dedicated server reached through a mod loader.
 *
 * Fabric, NeoForge and Forge all expose the same {@link MinecraftServer} under Mojang
 * mappings, so this class is compiled into each of them from mod-common; the
 * loader-specific class is only the few lines that wire its events into here.
 *
 * Like Paper/Spigot/Folia, this exposes the full delivery &amp; shop feature set: deliveries,
 * chest-menu GUIs, /buy + virtual QR Ph maps, /purchases, /redeliver, stats and celebrations.
 */
public final class ServerPlatform implements Platform {

    final KantoPayCore core;
    final ModShop shop;
    private final Path dataDir;
    private final Logger logger;
    private final Log log = new Slf4jLog();
    private final String version;
    // Bounded daemon pool for async I/O (SSE, polling, stats, shop) so slow HTTP calls do not
    // stall heartbeats or wakes. The core's dispatch lock serializes deliveries.
    private final AtomicInteger threadSeq = new AtomicInteger();
    private volatile ScheduledExecutorService exec;
    private final Set<String> onlinePlayers = ConcurrentHashMap.newKeySet();

    private volatile MinecraftServer server;
    private volatile YamlConfig config = YamlConfig.empty();
    private volatile YamlConfig messages = YamlConfig.empty();
    private volatile YamlConfig celebrations = YamlConfig.empty();
    private volatile boolean enabled = false;
    private volatile boolean configLoadedAtCtor = false;
    private volatile long configMtimeAtCtor = -1L;
    private volatile long configSizeAtCtor = -1L;
    private volatile Method msptMethod;
    private volatile int msptKind = 0; // 0=unknown, 1=ms double/float, 2=nanos long, -1=none

    public ServerPlatform(Path dataDir, Logger logger, String version) {
        this.dataDir = dataDir;
        this.logger = logger;
        this.version = version;
        Path cfgFile = dataDir.resolve("config.yml");
        if (Files.exists(cfgFile)) {
            this.config = YamlConfig.load(cfgFile, log);
            this.configLoadedAtCtor = true;
            try {
                this.configMtimeAtCtor = Files.getLastModifiedTime(cfgFile).toMillis();
                this.configSizeAtCtor = Files.size(cfgFile);
            } catch (IOException ignored) {
                this.configLoadedAtCtor = false;
            }
        }
        this.core = new KantoPayCore(this);
        this.core.shop.loadDiskCache();
        this.shop = new ModShop(this);
    }

    private synchronized ScheduledExecutorService ensureExec() {
        ScheduledExecutorService cur = exec;
        if (cur == null || cur.isShutdown()) {
            cur = Executors.newScheduledThreadPool(4, r -> {
                Thread t = new Thread(r, "KantoPay-" + threadSeq.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
            exec = cur;
        }
        return cur;
    }

    // Lifecycle (called by the loader-specific class)

    public void onServerStarted(MinecraftServer server) {
        this.server = server;
        onlinePlayers.clear();
        enabled = true;
        ensureExec();
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            logger.warn("Could not create {}: {}", dataDir, e.getMessage());
        }
        writeDefault("config.yml");
        writeDefault("messages.yml");
        writeDefault("celebrations.yml");
        reloadConfigs();
        logger.info("KantoPay mod enabled!");
        core.enable();
    }

    public void onServerStopping() {
        enabled = false;
        shop.clear();
        core.disable();
        ScheduledExecutorService cur;
        synchronized (this) {
            cur = exec;
            exec = null;
        }
        if (cur != null) cur.shutdownNow();
        onlinePlayers.clear();
        soundIds.clear();
        this.server = null;
        logger.info("KantoPay mod disabled!");
    }

    // The UUID comes from the loader's own event object, not from a lookup by name: at the
    // moment a player logs in they are not in the player list yet, so a lookup answers null
    // and a Bedrock player behind a Floodgate proxy would go unrecognised (see Crossplay).
    public void onJoin(String playerName, String uuid) {
        if (playerName != null) onlinePlayers.add(playerName.toLowerCase(Locale.ROOT));
        core.onPlayerJoin(playerName, uuid);
    }

    public void onQuit(String playerName) {
        if (playerName != null) onlinePlayers.remove(playerName.toLowerCase(Locale.ROOT));
        shop.onQuit(playerName);
        core.onPlayerQuit(playerName);
    }

    @Override
    public boolean hasShop() {
        return true;
    }

    @Override
    public void onMenusUpdated(List<ShopData.Menu> menus) {
        ModCommands.syncDynamicMenus(server, this, menus);
    }

    @Override
    public void dismissQrMap(String player) {
        shop.dismissQrMap(player);
    }

    void playSound(ServerPlayer p, String soundName) {
        if (p == null || soundName == null || soundName.isEmpty()) return;
        attempt("sound", () -> quietly("execute as " + p.getUUID() + " at @s run playsound " + soundId(soundName) + " master @s"));
    }

    // Copy the bundled default into the config folder on first run. Never overwrites: the
    // file holds the operator's API key.
    private void writeDefault(String name) {
        Path target = dataDir.resolve(name);
        if (Files.exists(target)) return;
        try (InputStream in = getClass().getResourceAsStream("/" + name)) {
            if (in == null) {
                logger.warn("Bundled {} is missing from the jar.", name);
                return;
            }
            Files.copy(in, target);
        } catch (IOException e) {
            logger.warn("Could not write default {}: {}", name, e.getMessage());
        }
    }

    // Platform - configuration & identity

    @Override public Config config() { return config; }
    @Override public Config messages() { return messages; }
    @Override public Config celebrations() { return celebrations; }

    @Override
    public void reloadConfigs() {
        // An older file moves to this version's layout before it is read, every setting kept
        // (see ConfigUpgrade); once it is current this does nothing.
        for (String name : new String[]{"config.yml", "messages.yml", "celebrations.yml"}) {
            ConfigUpgrade.run(dataDir.resolve(name), getClass().getResourceAsStream("/" + name), version, false, log);
        }
        Path cfgFile = dataDir.resolve("config.yml");
        boolean skipCfg = false;
        if (configLoadedAtCtor) {
            configLoadedAtCtor = false;
            try {
                if (Files.exists(cfgFile)
                        && Files.getLastModifiedTime(cfgFile).toMillis() == configMtimeAtCtor
                        && Files.size(cfgFile) == configSizeAtCtor) {
                    skipCfg = true;
                }
            } catch (IOException ignored) {
            }
        }
        if (!skipCfg) {
            config = YamlConfig.load(cfgFile, log);
        }
        messages = YamlConfig.load(dataDir.resolve("messages.yml"), log);
        celebrations = YamlConfig.load(dataDir.resolve("celebrations.yml"), log);
        if (server != null) {
            final MinecraftServer s = server;
            sync(() -> ModCommands.syncDynamicMenus(s, this, core.shop.menus()));
        }
    }

    @Override public File dataFolder() { return dataDir.toFile(); }
    @Override public boolean isEnabled() { return enabled; }
    @Override public String version() { return version; }
    @Override public Log log() { return log; }

    @Override
    public String mcVersion() {
        MinecraftServer s = server;
        if (s == null) return "";
        String v = s.getServerVersion();
        return v == null ? "" : v;
    }

    @Override
    public double averageMspt() {
        MinecraftServer s = server;
        if (s == null) return Double.NaN;
        int kind = msptKind;
        Method m = msptMethod;
        if (kind == 0) {
            try {
                m = s.getClass().getMethod("getCurrentSmoothedTickTime");
                kind = 1;
            } catch (Throwable ignored) {
                try {
                    m = s.getClass().getMethod("getAverageTickTimeNanos");
                    kind = 2;
                } catch (Throwable ignored2) {
                    try {
                        m = s.getClass().getMethod("getAverageTickTime");
                        kind = 1;
                    } catch (Throwable ignored3) {
                        kind = -1;
                    }
                }
            }
            msptMethod = m;
            msptKind = kind;
        }
        if (kind < 0 || m == null) return Double.NaN;
        try {
            Object v = m.invoke(s);
            if (v instanceof Number) {
                double n = ((Number) v).doubleValue();
                return kind == 2 ? n / 1_000_000.0 : n;
            }
        } catch (Throwable ignored) {
        }
        return Double.NaN;
    }

    @Override
    public boolean writeApiKey(String apiKey) {
        boolean ok = KantoPayCore.writeApiKeyToYaml(dataDir.resolve("config.yml").toFile(), apiKey);
        if (ok) reloadConfigs();
        return ok;
    }

    @Override
    public java.util.Collection<String> installedCommandRoots() {
        MinecraftServer s = server;
        if (s == null) return new ArrayList<>();
        return ModPerms.installedCommandRoots(s);
    }

    @Override
    public boolean writeCommandAllowlist(java.util.Collection<String> roots) {
        boolean ok = KantoPayCore.writeAllowlistToYaml(dataDir.resolve("config.yml").toFile(), roots);
        if (ok) reloadConfigs();
        return ok;
    }

    // This class is compiled into all three loaders, so ask which one loaded it. NeoForge
    // first: a Fabric-on-NeoForge bridge has both, and the server is NeoForge.
    @Override
    public String serverType() {
        if (hasClass("net.neoforged.fml.ModList")) return "NeoForge";
        if (hasClass("net.minecraftforge.fml.ModList")) return "Forge";
        return "Fabric";
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // Platform - scheduling
    // "sync" is the server thread (MinecraftServer.execute runs the task on the next
    // tick); "async" is our own executor. Ticks are converted at the vanilla 50 ms.

    @Override
    public void async(Runnable task) {
        ScheduledExecutorService cur = exec;
        if (!enabled || cur == null || cur.isShutdown()) return;
        try {
            cur.execute(() -> run(task));
        } catch (RejectedExecutionException ignored) {
        }
    }

    @Override
    public void sync(Runnable task) {
        MinecraftServer s = server;
        if (!enabled || s == null) return;
        s.execute(() -> run(task));
    }

    @Override
    public Task asyncLater(Runnable task, long delayTicks) {
        ScheduledExecutorService cur = exec;
        if (!enabled || cur == null || cur.isShutdown()) return () -> {};
        try {
            final ScheduledFuture<?> f = cur.schedule(() -> run(task), Math.max(1L, delayTicks) * 50L, TimeUnit.MILLISECONDS);
            return () -> f.cancel(false);
        } catch (RejectedExecutionException ignored) {
            return () -> {};
        }
    }

    @Override
    public void syncLater(Runnable task, long delayTicks) {
        ScheduledExecutorService cur = exec;
        if (!enabled || cur == null || cur.isShutdown()) return;
        try {
            cur.schedule(() -> sync(task), Math.max(1L, delayTicks) * 50L, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    // An executor swallows exceptions silently; the server thread would kill the server.
    private void run(Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            logger.warn("KantoPay task failed: {}", t.toString(), t);
        }
    }

    // Platform - players

    ServerPlayer player(String name) {
        MinecraftServer s = server;
        return s == null || name == null ? null : s.getPlayerList().getPlayerByName(name);
    }

    @Override
    public boolean isOnline(String player) {
        return player != null && onlinePlayers.contains(player.toLowerCase(Locale.ROOT));
    }

    // Empty slots in the 36-slot main inventory (hotbar + storage), matching what the
    // Spigot platform counts. Armour and off-hand are not delivery targets.
    @Override
    public int freeSlots(String player) {
        ServerPlayer p = player(player);
        if (p == null) return 0;
        Inventory inv = p.getInventory();
        int free = 0;
        int n = Math.min(36, inv.getContainerSize());
        for (int i = 0; i < n; i++) {
            if (inv.getItem(i).isEmpty()) free++;
        }
        return free;
    }

    @Override
    public String playerUuid(String player) {
        ServerPlayer p = player(player);
        return p == null ? null : p.getUUID().toString();
    }

    @Override
    public List<String> onlinePlayerNames() {
        List<String> out = new ArrayList<>();
        MinecraftServer s = server;
        if (s == null) return out;
        for (ServerPlayer p : s.getPlayerList().getPlayers()) out.add(p.getScoreboardName());
        return out;
    }

    // Raw template text (messages.yml, config.yml): rendered here. broadcast and notifyStaff get
    // finished text instead, which must not be rendered again (see ModText.of).
    @Override
    public void sendMessage(String player, String text) {
        ServerPlayer p = player(player);
        if (p == null || text == null || text.isEmpty()) return;
        p.sendSystemMessage(ModText.of(text));
    }

    @Override
    public void sendClickableCommand(String player, String legacyText, String command, String hover) {
        ServerPlayer p = player(player);
        if (p == null || legacyText == null || legacyText.isEmpty()) return;
        if (command == null || command.isEmpty() || core.crossplay.isBedrock(p.getScoreboardName(), p.getUUID().toString())) {
            p.sendSystemMessage(ModText.legacy(Chat.color(legacyText)));
            return;
        }
        Component hoverComp = (hover != null && !hover.isEmpty()) ? ModText.legacy(Chat.color(hover)) : null;
        p.sendSystemMessage(ModGuiCompat.commandComponent(ModText.legacy(Chat.color(legacyText)), command, hoverComp));
    }

    @Override
    public void sendClickableUrl(String player, String legacyText, String url) {
        ServerPlayer p = player(player);
        if (p == null || legacyText == null || legacyText.isEmpty()) return;
        if (!Chat.isHttpUrl(url) || core.crossplay.isBedrock(p.getScoreboardName(), p.getUUID().toString())) {
            p.sendSystemMessage(ModText.legacy(Chat.color(legacyText) + (Chat.isHttpUrl(url) ? " §f" + url : "")));
            return;
        }
        p.sendSystemMessage(ModGuiCompat.linkComponent(
                ModText.legacy(Chat.color(legacyText)),
                url,
                ModText.legacy("§7Open: §f" + url)));
    }

    @Override
    public void broadcast(String legacyText) {
        MinecraftServer s = server;
        if (s == null || legacyText == null || legacyText.isEmpty()) return;
        s.getPlayerList().broadcastSystemMessage(ModText.legacy(legacyText), false);
    }

    // The config names the sound the Bukkit way (ENTITY_PLAYER_LEVELUP). Vanilla wants a
    // resource id, and /playsound already knows every sound, so translate and delegate.
    @Override
    public void playSoundAll(String soundName) {
        if (soundName == null || soundName.isEmpty()) return;
        // Quietly: /playsound reports each player it played to, and a console source would echo
        // "[Server: Played sound ... to X]" into every op's chat, once per player, on every sale.
        quietly("execute as @a at @s run playsound " + soundId(soundName) + " master @s");
    }

    private final Map<String, String> soundIds = new ConcurrentHashMap<>();

    /*
     * A Bukkit Sound name to its vanilla id. Bukkit spells the id's dots and underscores as "_"
     * (UI_TOAST_CHALLENGE_COMPLETE is ui.toast.challenge_complete), so no rewrite of the name can
     * tell which was which: the name is matched against the sound registry, with both mapped to
     * "_". A namespaced id passes through untouched. /playsound accepts any id and the client
     * silently drops one it does not know, so a name that matches nothing is logged, once.
     */
    private String soundId(String soundName) {
        if (soundName.contains(":")) return soundName;
        return soundIds.computeIfAbsent(soundName.toLowerCase(Locale.ROOT), name -> {
            // Iterated as Object: the key class is ResourceLocation up to 1.21.10, Identifier after.
            for (Object key : BuiltInRegistries.SOUND_EVENT.keySet()) {
                String id = key.toString();
                if (id.startsWith("minecraft:") && id.substring(10).replace('.', '_').equals(name)) return id;
            }
            logger.warn("KantoPay: no sound called {} on this version; check the name in the config.", soundName);
            return "minecraft:" + name.replace('_', '.');
        });
    }

    // Platform - celebrations

    // All of it is world work, so it moves to the server thread; a player who left by then is a
    // no-op. Each effect is tried on its own, so one that fails (a particle id this version does
    // not know, say) never costs the player the others.
    @Override
    public void celebrate(String player, Celebrations.Effects fx) {
        if (fx == null) return;
        sync(() -> {
            ServerPlayer p = player(player);
            if (p == null) return;
            // Commands name the player by UUID: a Floodgate (Bedrock) name starts with a dot,
            // which no entity selector accepts.
            String who = p.getUUID().toString();
            if (fx.title != null) attempt("title", () -> {
                p.connection.send(new ClientboundSetTitlesAnimationPacket(fx.fadeIn, fx.stay, fx.fadeOut));
                if (fx.subtitle != null && !fx.subtitle.isEmpty()) {
                    p.connection.send(new ClientboundSetSubtitleTextPacket(ModText.legacy(fx.subtitle)));
                }
                // Sent even when empty: the client shows a subtitle only alongside a title.
                p.connection.send(new ClientboundSetTitleTextPacket(ModText.legacy(fx.title)));
            });
            if (fx.fireworks > 0) attempt("fireworks", () -> fireworks(p, who, fx));
            // Shown to this player only: /particle's viewers must be players, and a UUID reads as
            // "could be any entity" and is refused, so the player runs it and is named as @s.
            if (fx.particle != null) attempt("particles", () -> quietly("execute as " + who
                    + " at @s run particle minecraft:" + fx.particle + " ~ ~1 ~ 0.6 0.8 0.6 0.1 "
                    + fx.particleCount + " force @s"));
            if (fx.sound != null) attempt("sound", () -> quietly("execute as " + who
                    + " at @s run playsound " + soundId(fx.sound) + " master @s"));
        });
    }

    // Summon fireworks with both pre-1.20.5 NBT and 1.20.5+ data component keys.
    // Launches 6 blocks above the player and skips when under a roof or near entities above.
    private void fireworks(ServerPlayer p, String who, Celebrations.Effects fx) {
        Level level = p.level();
        BlockPos at = p.blockPosition();
        // The top solid block (or fluid) in the player's column: the one they stand on, or a slab
        // or path block they stand in (hence +1). Anything higher is a roof.
        if (level.getHeight(Heightmap.Types.MOTION_BLOCKING, at.getX(), at.getZ()) > at.getY() + 1) {
            log.fine("Celebration fireworks skipped for " + p.getScoreboardName() + ": something is above them");
            return;
        }
        // Bursts land within 2 blocks of the player's column, 7.5 to 14.5 blocks up (spawned 6 up,
        // LifeTime 8-19, climbing 0.05 + 0.04/tick). Skip only when something's feet or head is
        // within 5.5 blocks of that column segment: the 5 blocks a burst reaches, plus margin.
        double x = p.getX(), y = p.getY(), z = p.getZ();
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, new AABB(x - 8, y, z - 8, x + 8, y + 20.5, z + 8))) {
            if (e == p) continue;
            double side = Math.max(0, Math.hypot(e.getX() - x, e.getZ() - z) - 2.0);
            double up = Math.min(below(e.getY() - y), below(e.getY() + e.getBbHeight() - y));
            if (side * side + up * up < 5.5 * 5.5) {
                log.fine("Celebration fireworks skipped for " + p.getScoreboardName() + ": "
                        + e.getName().getString() + " is within reach of a burst");
                return;
            }
        }
        String shape;
        int type;
        switch (fx.shape == null ? "" : fx.shape) {
            case "ball": shape = "small_ball"; type = 0; break;
            case "star": shape = "star"; type = 2; break;
            case "creeper": shape = "creeper"; type = 3; break;
            case "burst": shape = "burst"; type = 4; break;
            default: shape = "large_ball"; type = 1; break;
        }
        int[] rgb = fx.colors == null || fx.colors.length == 0 ? new int[]{0xFFFFFF} : fx.colors;
        StringBuilder colors = new StringBuilder("[I;");
        for (int i = 0; i < rgb.length; i++) colors.append(i == 0 ? "" : ",").append(rgb[i] & 0xFFFFFF);
        colors.append(']');
        String item = "{id:\"minecraft:firework_rocket\",Count:1b,count:1"
                + ",tag:{Fireworks:{Flight:1b,Explosions:[{Type:" + type + "b,Colors:" + colors
                + ",Trail:" + (fx.trail ? 1 : 0) + "b,Flicker:" + (fx.flicker ? 1 : 0) + "b}]}}"
                + ",components:{\"minecraft:fireworks\":{flight_duration:1,explosions:[{shape:\"" + shape
                + "\",colors:" + colors + ",has_trail:" + fx.trail + ",has_twinkle:" + fx.flicker + "}]}}}";
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < fx.fireworks; i++) {
            // Spread out and staggered, so several read as a volley rather than one burst.
            quietly(String.format(Locale.ROOT,
                    "execute at %s run summon minecraft:firework_rocket ~%.2f ~6 ~%.2f {LifeTime:%d,FireworksItem:%s}",
                    who, r.nextDouble(-1.5, 1.5), r.nextDouble(-1.5, 1.5), 8 + r.nextInt(12), item));
        }
    }

    // How far a height (relative to the player's feet) is from the band the rockets burst in.
    private static double below(double relative) {
        if (relative < 7.5) return 7.5 - relative;
        if (relative > 14.5) return relative - 14.5;
        return 0;
    }

    // Celebration commands run with their output suppressed: /summon and /playsound report every
    // success, and a console source would echo each one into every op's chat. One that cannot run
    // is logged with the reason instead, since the ids in it come from celebrations.yml.
    private void quietly(String command) {
        MinecraftServer s = server;
        if (s == null) return;
        String why = cannotRun(command);
        if (why != null) {
            logger.warn("KantoPay celebration skipped ({}): {}", why, command);
            return;
        }
        s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private void attempt(String what, Runnable effect) {
        try {
            effect.run();
        } catch (Throwable t) {
            logger.warn("KantoPay celebration {} failed: {}", what, t.toString());
        }
    }

    /**
     * A chat line, from the loader's chat hook, on whatever thread that fires. The GG wave's
     * repainted line, ready to replace the message's content; null leaves the line alone, and is
     * the answer for nearly every line. Never throws into the chat pipeline.
     */
    public Component onChat(String player, String message) {
        try {
            String gg = core.onChat(player, message);
            return gg == null ? null : ModText.legacy(gg);
        } catch (Throwable t) {
            logger.debug("KantoPay chat hook failed: {}", t.toString());
            return null;
        }
    }

    // Staff = whoever could run /kantopay reload: op level 2, via the same per-version
    // predicate ModCommands uses (permissions are the one API that differs by version).
    private final java.util.function.Predicate<net.minecraft.commands.CommandSourceStack> staff = ModPerms.node("kantopay.notify", false);

    @Override
    public void notifyStaff(String legacyText) {
        MinecraftServer s = server;
        if (s == null || legacyText == null || legacyText.isEmpty()) return;
        Component msg = ModText.legacy(Chat.color(legacyText));
        for (ServerPlayer p : s.getPlayerList().getPlayers()) {
            if (staff.test(p.createCommandSourceStack())) p.sendSystemMessage(msg);
        }
    }

    @Override
    public boolean isStaff(String player) {
        ServerPlayer p = player(player);
        return p != null && staff.test(p.createCommandSourceStack());
    }

    @Override
    public boolean isAdmin(String player) {
        ServerPlayer p = player(player);
        return p != null && ModPerms.has(p.createCommandSourceStack(), "kantopay.admin", false);
    }

    // Parsed exactly as dispatch will parse it (same dispatcher, same console source), so this
    // catches everything vanilla answers with "Unknown or incomplete command" or "Incorrect
    // argument": a command no mod provides, a subcommand that is not there, a misspelt item.
    @Override
    public String cannotRun(String command) {
        // Catalog items are a Bukkit feature; say so, rather than Brigadier's "Incorrect argument".
        if (CommandSafety.isItemGive(command)) return CommandSafety.NO_ITEMS_HERE;
        MinecraftServer s = server;
        if (s == null) return null;
        return ModPerms.cannotRun(s, command);
    }

    @Override
    public boolean dispatchConsole(String command) {
        MinecraftServer s = server;
        if (s == null) return false;
        s.getCommands().performPrefixedCommand(s.createCommandSourceStack(), command);
        return true;
    }

    // Adapters

    private final class Slf4jLog implements Log {
        @Override public void info(String msg) { logger.info(msg); }
        @Override public void warning(String msg) { logger.warn(msg); }
        @Override public void warning(String msg, Throwable t) { logger.warn(msg, t); }
        @Override public void severe(String msg) { logger.error(msg); }
        @Override public void fine(String msg) { logger.debug(msg); }
    }
}
