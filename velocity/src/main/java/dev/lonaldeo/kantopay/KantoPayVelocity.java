package dev.lonaldeo.kantopay;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.PlayerChatEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Velocity proxy adapter running {@link KantoPayCore} for network-wide deliveries and revocations.
 * Item deliveries (with {@code slots > 0}) stay pending here and should be routed to a backend server.
 */
public final class KantoPayVelocity implements Platform {

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDir;
    private final KantoPayCore core;
    private final Log log = new Slf4jLog();

    private volatile YamlConfig config = YamlConfig.empty();
    private volatile YamlConfig messages = YamlConfig.empty();
    private volatile YamlConfig celebrations = YamlConfig.empty();
    private volatile boolean enabled = false;
    private volatile String version = "?";
    private Object miniPlaceholders;

    @Inject
    public KantoPayVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDir = dataDir;
        this.core = new KantoPayCore(this);
    }

    // Lifecycle

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        enabled = true;
        version = proxy.getPluginManager().fromInstance(this)
                .flatMap(c -> c.getDescription().getVersion()).orElse("?");
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            logger.warn("Could not create {}: {}", dataDir, e.getMessage());
        }
        writeDefault("config.yml");
        writeDefault("messages.yml");
        writeDefault("celebrations.yml");
        reloadConfigs();
        registerCommand();
        logger.info("KantoPay plugin enabled!");
        registerMiniPlaceholders();
        core.enable();
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        enabled = false;
        unregisterMiniPlaceholders();
        try {
            proxy.getCommandManager().unregister("kantopay");
            proxy.getCommandManager().unregister("kp");
        } catch (Throwable ignored) {
        }
        core.disable();
        logger.info("KantoPay plugin disabled!");
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        core.onPlayerJoin(event.getPlayer().getUsername(), event.getPlayer().getUniqueId().toString());
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        core.onPlayerQuit(event.getPlayer().getUsername());
    }

    // The GG wave, counted only. Since 1.19.1 chat is signed: a proxy that rewrites or cancels a
    // player's message gets that player disconnected by the backend, so the repainted line the
    // core returns is thrown away and the event's result is never touched. The cheer still
    // counts towards the wave's summary; a backend running KantoPay can do the repainting.
    @Subscribe
    public void onChat(PlayerChatEvent event) {
        try {
            core.onChat(event.getPlayer().getUsername(), event.getMessage());
        } catch (Throwable ignored) {
            // A celebration never gets in the way of chat.
        }
    }

    // Copy the bundled default into the data folder on first run, like Bukkit's
    // saveDefaultConfig(). Never overwrites: the file holds the operator's API key.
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
        config = YamlConfig.load(dataDir.resolve("config.yml"), log);
        messages = YamlConfig.load(dataDir.resolve("messages.yml"), log);
        celebrations = YamlConfig.load(dataDir.resolve("celebrations.yml"), log);
    }

    @Override public File dataFolder() { return dataDir.toFile(); }
    @Override public boolean isEnabled() { return enabled; }
    @Override public boolean hasPlaceholders() { return miniPlaceholders != null; }
    @Override public boolean supportsQrMaps() { return false; }
    @Override public String version() { return version; }
    @Override public String serverType() { return "Velocity"; }
    @Override public Log log() { return log; }

    @Override
    public boolean writeApiKey(String apiKey) {
        boolean ok = KantoPayCore.writeApiKeyToYaml(dataDir.resolve("config.yml").toFile(), apiKey);
        if (ok) reloadConfigs();
        return ok;
    }

    @Override
    public java.util.Collection<String> installedCommandRoots() {
        try {
            return new ArrayList<>(proxy.getCommandManager().getAliases());
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    @Override
    public boolean writeCommandAllowlist(java.util.Collection<String> roots) {
        boolean ok = KantoPayCore.writeAllowlistToYaml(dataDir.resolve("config.yml").toFile(), roots);
        if (ok) reloadConfigs();
        return ok;
    }

    // Platform - scheduling
    // Velocity has no main thread: every task is asynchronous. The core's dispatch lock
    // provides the serialization the Spigot main thread gave for free.

    @Override
    public void async(Runnable task) {
        if (!enabled) return;
        proxy.getScheduler().buildTask(this, task).schedule();
    }

    @Override
    public void sync(Runnable task) {
        async(task);
    }

    @Override
    public Task asyncLater(Runnable task, long delayTicks) {
        if (!enabled) return () -> {};
        final ScheduledTask t = proxy.getScheduler().buildTask(this, task)
                .delay(Math.max(1L, delayTicks) * 50L, TimeUnit.MILLISECONDS)
                .schedule();
        return t::cancel;
    }

    @Override
    public void syncLater(Runnable task, long delayTicks) {
        if (!enabled) return;
        asyncLater(task, delayTicks);
    }

    // Platform - players

    @Override
    public boolean isOnline(String player) {
        return player != null && proxy.getPlayer(player).isPresent();
    }

    // A proxy has no inventories. -1 tells the core "cannot know", which holds the
    // delivery and warns the operator once - see Delivery.cannotVerifyHere().
    @Override
    public int freeSlots(String player) {
        return -1;
    }

    @Override
    public String playerUuid(String player) {
        if (player == null) return null;
        return proxy.getPlayer(player).map(p -> p.getUniqueId().toString()).orElse(null);
    }

    @Override
    public List<String> onlinePlayerNames() {
        List<String> names = new ArrayList<>();
        for (Player p : proxy.getAllPlayers()) {
            names.add(p.getUsername());
        }
        return names;
    }

    @Override
    public String playerLocale(String player) {
        if (player == null) return null;
        return proxy.getPlayer(player)
                .map(p -> p.getEffectiveLocale() != null ? p.getEffectiveLocale().toString() : null)
                .orElse(null);
    }

    @Override
    public void sendMessage(String player, String text) {
        if (player == null || text == null) return;
        proxy.getPlayer(player).ifPresent(p -> p.sendMessage(render(text)));
    }

    @Override
    public void sendClickableCommand(String player, String legacyText, String command, String hover) {
        if (player == null || legacyText == null || legacyText.isEmpty()) return;
        proxy.getPlayer(player).ifPresent(p -> {
            Component comp = LEGACY.deserialize(Chat.color(legacyText));
            if (command != null && !command.isEmpty()) {
                comp = comp.clickEvent(ClickEvent.runCommand(command));
                if (hover != null && !hover.isEmpty()) {
                    comp = comp.hoverEvent(HoverEvent.showText(LEGACY.deserialize(Chat.color(hover))));
                }
            }
            p.sendMessage(comp);
        });
    }

    @Override
    public void sendClickableUrl(String player, String legacyText, String url) {
        if (player == null || legacyText == null || legacyText.isEmpty()) return;
        proxy.getPlayer(player).ifPresent(p -> {
            Component comp = LEGACY.deserialize(Chat.color(legacyText));
            if (Chat.isHttpUrl(url)) {
                comp = comp.clickEvent(ClickEvent.openUrl(url))
                        .hoverEvent(HoverEvent.showText(LEGACY.deserialize("§7Open: §f" + url)));
            }
            p.sendMessage(comp);
        });
    }

    // Legacy only, like Bukkit and the mod loaders. Every caller hands in finished legacy text
    // (config.yml's broadcast and celebration lines, both from RichText.toLegacy), and those
    // lines carry product names: a MiniMessage guess here would let a product called
    // "<click:open_url:...>" become a live tag. No Chat.color either, so a literal "&" RichText
    // kept stays an "&".
    @Override
    public void broadcast(String legacyText) {
        if (legacyText == null || legacyText.isEmpty()) return;
        proxy.sendMessage(LEGACY.deserialize(legacyText));
    }

    // The 3.3 API this compiles against declares every Player#playSound as a do-nothing default.
    // Proxies from 3.4 implement only the Emitter form (a proxy knows the player's entity, not
    // their position), for 1.19.3+ clients; hence Emitter.self(). So this plays where the proxy
    // can, and costs nothing where it cannot.
    @Override
    public void playSoundAll(String soundName) {
        Sound sound = sound(soundName);
        if (sound == null) return;
        for (Player p : proxy.getAllPlayers()) {
            try {
                p.playSound(sound, Sound.Emitter.self());
            } catch (Throwable ignored) {
                // Best effort: one player's client is no reason to skip the rest.
            }
        }
    }

    // A proxy has no world: no fireworks to launch and no particles to spawn, so those parts of
    // fx are skipped. The title and the sound are packets to the player, which a proxy can send.
    @Override
    public void celebrate(String player, Celebrations.Effects fx) {
        if (player == null || fx == null) return;
        try {
            Player p = proxy.getPlayer(player).orElse(null);
            if (p == null) return;
            if (fx.title != null) {
                p.showTitle(Title.title(LEGACY.deserialize(fx.title),
                        LEGACY.deserialize(fx.subtitle == null ? "" : fx.subtitle),
                        Title.Times.times(ticks(fx.fadeIn), ticks(fx.stay), ticks(fx.fadeOut))));
            }
            Sound sound = sound(fx.sound);
            if (sound != null) p.playSound(sound, Sound.Emitter.self()); // see playSoundAll
        } catch (Throwable t) {
            log.fine("Celebration for " + player + " skipped: " + t);
        }
    }

    private static Duration ticks(int ticks) {
        return Duration.ofMillis(Math.max(0, ticks) * 50L);
    }

    // Bukkit names whose id has an underscore INSIDE a part (ui.toast.challenge_complete): no
    // rewrite of the name can tell those "_" from the ones that mean ".", and a proxy has no
    // sound list to look it up in (the mod loaders do). So the ones KantoPay's docs suggest are
    // spelled out; any other such sound has to be written as its id.
    private static final java.util.Map<String, String> SOUND_IDS = new java.util.HashMap<>();

    static {
        SOUND_IDS.put("UI_TOAST_CHALLENGE_COMPLETE", "minecraft:ui.toast.challenge_complete");
        SOUND_IDS.put("BLOCK_NOTE_BLOCK_PLING", "minecraft:block.note_block.pling");
        SOUND_IDS.put("BLOCK_NOTE_BLOCK_BELL", "minecraft:block.note_block.bell");
        SOUND_IDS.put("BLOCK_NOTE_BLOCK_CHIME", "minecraft:block.note_block.chime");
        SOUND_IDS.put("ENTITY_EXPERIENCE_ORB_PICKUP", "minecraft:entity.experience_orb.pickup");
        SOUND_IDS.put("ENTITY_FIREWORK_ROCKET_LAUNCH", "minecraft:entity.firework_rocket.launch");
        SOUND_IDS.put("ENTITY_FIREWORK_ROCKET_BLAST", "minecraft:entity.firework_rocket.blast");
        SOUND_IDS.put("ENTITY_FIREWORK_ROCKET_LARGE_BLAST", "minecraft:entity.firework_rocket.large_blast");
        SOUND_IDS.put("ENTITY_FIREWORK_ROCKET_TWINKLE", "minecraft:entity.firework_rocket.twinkle");
        SOUND_IDS.put("ENTITY_ENDER_DRAGON_GROWL", "minecraft:entity.ender_dragon.growl");
    }

    // The config names sounds the Bukkit way (ENTITY_PLAYER_LEVELUP); the wire wants a resource
    // id: the table above, else "_" -> "." under minecraft:, and a namespaced id
    // (minecraft:block.note_block.pling) passed through untouched. Null when there is no sound
    // or the name is not a valid id.
    private static Sound sound(String name) {
        if (name == null || name.trim().isEmpty()) return null;
        String n = name.trim();
        String known = SOUND_IDS.get(n.toUpperCase(Locale.ROOT));
        String id = n.contains(":") ? n : known != null ? known : "minecraft:" + n.toLowerCase(Locale.ROOT).replace('_', '.');
        try {
            return Sound.sound(Key.key(id), Sound.Source.MASTER, 1f, 1f);
        } catch (Exception e) {
            return null;
        }
    }

    // Platform - commands

    @Override
    public void notifyStaff(String legacyText) {
        if (legacyText == null || legacyText.isEmpty()) return;
        // Legacy only, never MiniMessage or RichText: the line quotes the command that ran, and an
        // audit line must show "<red>" in a command as written, not color it.
        Component msg = LEGACY.deserialize(Chat.color(legacyText));
        for (Player p : proxy.getAllPlayers()) {
            if (p.hasPermission("kantopay.notify")) p.sendMessage(msg);
        }
    }

    @Override
    public boolean isStaff(String player) {
        return player != null && proxy.getPlayer(player).map(p -> p.hasPermission("kantopay.notify")).orElse(false);
    }

    @Override
    public boolean isAdmin(String player) {
        return player != null && proxy.getPlayer(player).map(p -> p.hasPermission("kantopay.admin")).orElse(false);
    }

    // A bare proxy has almost no commands: "give" does not exist here, and "lp" only if
    // LuckPerms is installed ON THE PROXY. Such a delivery is reported failed with the reason,
    // so the seller can route that product to a backend server's key instead.
    @Override
    public String cannotRun(String command) {
        // Catalog items are a Bukkit feature: /kantopay on the proxy has no item subcommand.
        if (CommandSafety.isItemGive(command)) return CommandSafety.NO_ITEMS_HERE;
        String root = command.trim().split("\\s+", 2)[0];
        return proxy.getCommandManager().hasCommand(root) ? null : CommandSafety.noSuchCommand(root);
    }

    // Velocity's dispatch is asynchronous by design; joining here keeps the core's
    // "dispatch then record" ordering, and there is no game thread to starve.
    @Override
    public boolean dispatchConsole(String command) {
        return proxy.getCommandManager().executeAsync(proxy.getConsoleCommandSource(), command).join();
    }

    // Chat

    // Legacy "§" text including hex the BungeeCord way ("§x§r§r§g§g§b§b"), which is how RichText
    // writes celebration colors. legacySection() alone does not promise to read that form.
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder()
            .character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build();

    // A template, rendered once: real MiniMessage for a line that is only tags, and RichText for
    // anything with "&"/"§" codes, alone or mixed with tags (it also reads "\<" in a product
    // name as a literal "<"). Text that is already finished - broadcasts, titles, a preview's
    // lines - never comes here: it goes to LEGACY directly, because a second parse would turn a
    // product name's literal "<red>" into a tag.
    private static Component render(String text) {
        if (Chat.looksLikeMiniMessage(text)) {
            try {
                return MiniMessage.miniMessage().deserialize(text);
            } catch (Exception ignored) {
                // Malformed tag - fall through to RichText, which shows what it cannot parse.
            }
        }
        return LEGACY.deserialize(RichText.toLegacy(text));
    }

    private void send(CommandSource to, String key, String def, String... pairs) {
        String t = core.text(key, def);
        if (t == null || t.isEmpty()) return;
        to.sendMessage(render(Chat.fmt(t, pairs)));
    }

    // /kantopay

    private void registerCommand() {
        CommandMeta meta = proxy.getCommandManager().metaBuilder("kantopay")
                .aliases("kp")
                .plugin(this)
                .build();
        proxy.getCommandManager().register(meta, new KantoCommand());
    }

    // status | reload | redeliver <player> | celebrate <player> [product...]. Deliberately the
    // delivery-side subset: the shop commands need a backend server, and live there.
    private final class KantoCommand implements SimpleCommand {

        @Override
        public void execute(Invocation inv) {
            CommandSource sender = inv.source();
            String[] args = inv.arguments();

            if (!sender.hasPermission("kantopay.admin")) {
                send(sender, "no-permission", "&cYou don't have permission.");
                return;
            }
            if (args.length == 0 || args[0].equalsIgnoreCase("help") || args[0].equals("?")) {
                List<String> lines = (args.length >= 2
                        && (args[1].equalsIgnoreCase("all") || args[1].equalsIgnoreCase("advanced")))
                        ? CommandHelp.adminProxyAdvancedHelp(version)
                        : CommandHelp.adminProxyHelp(version);
                for (String line : lines) {
                    sender.sendMessage(render(line));
                }
                return;
            }
            if (args[0].equalsIgnoreCase("status")) {
                sendStatus(sender);
                return;
            }
            if (args[0].equalsIgnoreCase("reload")) {
                String scope = KantoPayCore.normalizeReloadScope(args.length > 1 ? args[1] : "");
                if ("config".equals(scope)) {
                    core.reloadConfigOnly(line -> sender.sendMessage(render(line)));
                } else if ("all".equals(scope)) {
                    core.reload(line -> sender.sendMessage(render(line)));
                    send(sender, "reload-done", "&aReloaded, checking the connection...");
                } else {
                    send(sender, "reload-usage", "&cUsage: /kantopay reload [config|all]");
                }
                return;
            }
            if (args[0].equalsIgnoreCase("doctor")) {
                send(sender, "doctor-running", "&7Running KantoPay self-diagnostics...");
                core.doctorLines(lines -> {
                    for (String line : lines) sender.sendMessage(render(line));
                });
                return;
            }
            if (args[0].equalsIgnoreCase("setup")) {
                if (args.length < 2 || args[1].trim().isEmpty()) {
                    send(sender, "setup-usage",
                            "&cUsage: /kp setup <code> &7(get a one-time code at kantopay.com/dashboard/servers)");
                    return;
                }
                core.setupWithCode(args[1], msg -> sender.sendMessage(render(msg)));
                return;
            }
            if (args[0].equalsIgnoreCase("lock-commands")) {
                core.lockCommands(args.length > 1 ? args[1] : "", msg -> sender.sendMessage(render(msg)));
                return;
            }
            if (args[0].equalsIgnoreCase("test-delivery")) {
                if (args.length < 3) {
                    send(sender, "testdelivery-usage", "&cUsage: /kantopay test-delivery <player> <command...>");
                    send(sender, "testdelivery-hint",
                            "&7Runs a command through the same pipeline (denylist + console) without the API.");
                    return;
                }
                String rawCommand = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                runTestDelivery(sender, args[1], rawCommand);
                return;
            }
            if (args[0].equalsIgnoreCase("redeliver")) {
                if (args.length < 2) {
                    send(sender, "redeliver-usage", "&cUsage: /kantopay redeliver <player>");
                    return;
                }
                final String target = args[1];
                send(sender, "redeliver-checking", "&7Checking for undelivered purchases...");
                async(() -> {
                    final List<Delivery> rows = core.poller.poll(target);
                    if (rows == null || rows.isEmpty()) {
                        String reply = core.redeliverReply(rows, target);
                        if (reply != null) sender.sendMessage(render(reply));
                        return;
                    }
                    asyncLater(() -> {
                        List<Delivery> held = new ArrayList<>();
                        for (Delivery d : rows) {
                            if (!core.acks.alreadyHandled(d.id)) held.add(d);
                        }
                        if (held.isEmpty()) return;
                        send(sender, "pending-header", "&6=== Pending deliveries ({count}) ===",
                                "{count}", String.valueOf(held.size()));
                        int shown = 0;
                        for (Delivery d : held) {
                            if (shown++ >= 10) {
                                send(sender, "pending-more", "&7...and {count} more.",
                                        "{count}", String.valueOf(held.size() - 10));
                                break;
                            }
                            send(sender, "pending-item", "&e- {label} &7→ {status}",
                                    "{label}", d.label(), "{status}", d.statusLine(core));
                        }
                    }, (rows.size() + 9) / 10 + 2);
                });
                return;
            }
            if (args[0].equalsIgnoreCase("celebrate")) {
                if (args.length < 2) {
                    send(sender, "celebrate-usage", "&cUsage: /kantopay celebrate <player> [product...]");
                    return;
                }
                String product = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : null;
                // Every reply is already legacy § text, "§x" hex included: no MiniMessage guess.
                core.previewCelebration(args[1], product, line -> sender.sendMessage(LEGACY.deserialize(line)));
                return;
            }
            if (args[0].equalsIgnoreCase("goals")) {
                core.goalsLines(lines -> {
                    for (String line : lines) sender.sendMessage(render(line));
                });
                return;
            }
            if (args[0].equalsIgnoreCase("lookup")) {
                if (args.length < 2) {
                    send(sender, "lookup-usage", "&cUsage: /kantopay lookup <player>");
                    return;
                }
                core.lookupPlayer(args[1], lines -> {
                    for (String line : lines) sender.sendMessage(render(line));
                });
                return;
            }
            if (args[0].equalsIgnoreCase("replay")) {
                if (args.length < 2) {
                    send(sender, "replay-usage", "&cUsage: /kantopay replay <player|all> [dry-run]");
                    return;
                }
                boolean dryRun = args.length >= 3 && (args[2].equalsIgnoreCase("dry-run")
                        || args[2].equalsIgnoreCase("--dry-run")
                        || args[2].equalsIgnoreCase("dry"));
                core.entitlements.replay(args[1], dryRun, lines -> {
                    for (String line : lines) sender.sendMessage(render(line));
                });
                return;
            }
            send(sender, "kantopay-usage-proxy",
                    "&cUnknown command. Run &f/kantopay help &cfor proxy admin commands &7(shop commands run on the backend server).");
        }

        @Override
        public List<String> suggest(Invocation inv) {
            if (!inv.source().hasPermission("kantopay.admin")) {
                return Collections.emptyList();
            }
            String[] args = inv.arguments();
            if (args.length <= 1) {
                String prefix = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String s : CommandHelp.proxyAdminFirstArgs(true)) {
                    if (s.startsWith(prefix)) out.add(s);
                }
                return out;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("help")) {
                return "all".startsWith(args[1].toLowerCase(Locale.ROOT))
                        ? Collections.singletonList("all")
                        : Collections.emptyList();
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("lock-commands")) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String s : Arrays.asList("preview", "off")) {
                    if (s.startsWith(prefix)) out.add(s);
                }
                return out;
            }
            if (args.length == 2 && args[0].equalsIgnoreCase("reload")) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String s : Arrays.asList("config", "all")) {
                    if (s.startsWith(prefix)) out.add(s);
                }
                return out;
            }
            if (args.length == 3 && args[0].equalsIgnoreCase("replay")) {
                String prefix = args[2].toLowerCase(Locale.ROOT);
                if ("dry-run".startsWith(prefix)) return Collections.singletonList("dry-run");
                return Collections.emptyList();
            }
            if (args.length == 2 && (args[0].equalsIgnoreCase("redeliver")
                    || args[0].equalsIgnoreCase("celebrate")
                    || args[0].equalsIgnoreCase("test-delivery")
                    || args[0].equalsIgnoreCase("lookup")
                    || args[0].equalsIgnoreCase("replay"))) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String n : onlinePlayerNames()) {
                    if (n.toLowerCase(Locale.ROOT).startsWith(prefix)) out.add(n);
                }
                return out;
            }
            return Collections.emptyList();
        }

        @Override
        public boolean hasPermission(Invocation inv) {
            return inv.source().hasPermission("kantopay.admin");
        }
    }

    private void runTestDelivery(CommandSource sender, String testPlayer, String rawCommand) {
        String run = CommandSafety.stripSlashes(rawCommand.replace("{player}", testPlayer));
        if (run.isEmpty()) {
            send(sender, "testdelivery-empty", "&cEmpty command.");
            return;
        }
        CommandSafety.Guard guard = CommandSafety.Guard.of(config);
        CommandSafety.Refusal refused = guard.check(run);
        if (refused != null) {
            if (refused.kind.equals("unreadable")) {
                sender.sendMessage(render("&c" + refused.reason + ": " + run));
            } else if (refused.kind.equals("admin-perm")) {
                send(sender, "testdelivery-admin-perm",
                        "&cBlocked: hands out admin permissions ({token}): {command}",
                        "{token}", refused.token, "{command}", run);
            } else if (refused.kind.equals("blocked-group")) {
                send(sender, "testdelivery-blocked-group",
                        "&cBlocked: assigns blocked permission group ({token}): {command}",
                        "{token}", refused.token, "{command}", run);
            } else if (refused.kind.equals("allowlist")) {
                send(sender, "testdelivery-not-allowed",
                        "&cNot in command-allowlist ({root}): {command} &7(add it to command-allowlist in config.yml)",
                        "{root}", refused.token, "{command}", run);
            } else {
                send(sender, "testdelivery-blocked", "&cBlocked by command-denylist ({root}): {command}",
                        "{root}", refused.token, "{command}", run);
            }
            return;
        }
        String cannot = core.checkCannotRun(run, guard);
        if (cannot != null) {
            send(sender, "testdelivery-cannot", "&cNot run: {reason}", "{reason}", cannot);
            return;
        }
        String actor = sender instanceof Player ? ((Player) sender).getUsername() : "CONSOLE";
        async(() -> {
            boolean ok;
            try {
                ok = dispatchConsole(run);
            } catch (Throwable t) {
                core.audit.recordStaffTest(actor, testPlayer, run, false,
                        t.getClass().getSimpleName() + ": " + t.getMessage());
                send(sender, "testdelivery-threw", "&cTest command threw: {error}",
                        "{error}", String.valueOf(t.getMessage()));
                return;
            }
            core.audit.recordStaffTest(actor, testPlayer, run, ok, null);
            logger.info("[STAFF TEST] {} ran '{}' for {}", actor, run, testPlayer);
            notifyStaff(core.text("staff-test-delivery",
                    "&8[&6KantoPay&8] &e[STAFF TEST] &f{actor} &7ran &f{command} &7for &f{player}")
                    .replace("{actor}", actor).replace("{command}", run).replace("{player}", testPlayer));
            send(sender, "testdelivery-ok", "&aTest delivery dispatched &7(returned {result}): &f{command}",
                    "{result}", String.valueOf(ok), "{command}", run);
        });
    }

    private void sendStatus(CommandSource sender) {
        boolean includeSensitive = sender.hasPermission("kantopay.admin");
        for (String line : core.statusLines("proxy", includeSensitive)) sender.sendMessage(render(line));
    }

    // MiniPlaceholders (native on Velocity)

    private void registerMiniPlaceholders() {
        if (!proxy.getPluginManager().isLoaded("miniplaceholders")) return;
        try {
            miniPlaceholders = KantoPayMiniPlaceholders.register(core, version);
            logger.info("Registered MiniPlaceholders expansion (<kantopay_...>).");
        } catch (Throwable t) {
            logger.warn("MiniPlaceholders present but expansion registration failed: {}", t.getMessage());
        }
    }

    private void unregisterMiniPlaceholders() {
        if (miniPlaceholders == null) return;
        try {
            KantoPayMiniPlaceholders.unregister(miniPlaceholders);
        } catch (Throwable ignored) {
            // MiniPlaceholders may already be gone during shutdown - nothing to do.
        } finally {
            miniPlaceholders = null;
        }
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
