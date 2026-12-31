package dev.lonaldeo.kantopay;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Brigadier command registrations shared across Fabric, NeoForge and Forge:
 * {@code /kantopay} (alias {@code /kp}), {@code /kpbuy}, the configurable shop command
 * (default {@code /buy}), {@code /purchases}, {@code /redeliver}, plus dynamic top-level
 * {@code /<menu>} commands for menus with {@code top_command: true}.
 */
final class ModCommands {

    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "kantopay", "kp", "kpbuy", "cart", "renew", "gift", "purchases", "redeliver",
            "status", "doctor", "setup", "lock-commands", "test-delivery", "products", "link",
            "reload", "menus", "sendlink", "celebrate", "input", "goals", "lookup", "replay",
            "help", "stop", "op", "deop", "list", "say", "tell", "msg", "gamemode", "give", "tp"
    ));

    private static final Map<CommandDispatcher<CommandSourceStack>, Set<String>> DYNAMIC_BY_DISPATCHER =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<CommandDispatcher<CommandSourceStack>, Set<String>> DYNAMIC_BUY_BY_DISPATCHER =
            Collections.synchronizedMap(new WeakHashMap<>());

    private ModCommands() {
    }

    static boolean isDynamicRegistered(String command) {
        if (command == null || command.isEmpty()) return false;
        String lower = command.toLowerCase(Locale.ROOT);
        synchronized (DYNAMIC_BY_DISPATCHER) {
            for (Set<String> set : DYNAMIC_BY_DISPATCHER.values()) {
                if (set.contains(lower)) return true;
            }
        }
        return false;
    }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher, ServerPlatform platform) {
        final KantoPayCore core = platform.core;

        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("kantopay")
                .requires(ModPerms.node("kantopay.admin", false))
                .executes(ctx -> sendAdminHelp(ctx.getSource(), platform))
                .then(Commands.literal("help")
                        .executes(ctx -> sendAdminHelp(ctx.getSource(), platform))
                        .then(Commands.literal("all")
                                .executes(ctx -> {
                                    for (String line : CommandHelp.adminServerAdvancedHelp(platform.version())) {
                                        reply(ctx.getSource(), line);
                                    }
                                    return 1;
                                })))
                .then(Commands.literal("status")
                        .executes(ctx -> status(ctx.getSource(), core)))
                .then(Commands.literal("products")
                        .executes(ctx -> {
                            platform.shop.listProducts(ctx.getSource());
                            return 1;
                        }))
                .then(Commands.literal("purchases")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> {
                                    reply(ctx.getSource(), core.text("purchases-looking", "&7Looking up purchases..."));
                                    platform.shop.showPurchases(ctx.getSource(), StringArgumentType.getString(ctx, "player"));
                                    return 1;
                                })))
                .then(Commands.literal("reload")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            final CommandSourceStack src = ctx.getSource();
                            core.reloadConfigOnly(line -> reply(src, line));
                            return 1;
                        })
                        .then(Commands.literal("config")
                                .executes(ctx -> {
                                    final CommandSourceStack src = ctx.getSource();
                                    core.reloadConfigOnly(line -> reply(src, line));
                                    return 1;
                                }))
                        .then(Commands.literal("all")
                                .executes(ctx -> {
                                    final CommandSourceStack src = ctx.getSource();
                                    core.reload(line -> reply(src, line));
                                    reply(src, core.text("reload-done", "&aReloaded, checking the connection..."));
                                    return 1;
                                })))
                .then(Commands.literal("doctor")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            final CommandSourceStack src = ctx.getSource();
                            reply(src, core.text("doctor-running", "&7Running KantoPay self-diagnostics..."));
                            core.doctorLines(lines -> {
                                for (String line : lines) reply(src, line);
                            });
                            return 1;
                        }))
                .then(Commands.literal("setup")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("setup-usage",
                                    "&cUsage: /kp setup <code> &7(get a one-time code at kantopay.com/dashboard/servers)"));
                            return 1;
                        })
                        .then(Commands.argument("code", StringArgumentType.word())
                                .executes(ctx -> {
                                    final CommandSourceStack src = ctx.getSource();
                                    core.setupWithCode(StringArgumentType.getString(ctx, "code"),
                                            msg -> reply(src, msg));
                                    return 1;
                                })))
                .then(Commands.literal("lock-commands")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            final CommandSourceStack src = ctx.getSource();
                            core.lockCommands("", msg -> reply(src, msg));
                            return 1;
                        })
                        .then(Commands.argument("mode", StringArgumentType.word())
                                .suggests((ctx, sb) -> suggestStrings(Arrays.asList("preview", "off"), sb))
                                .executes(ctx -> {
                                    final CommandSourceStack src = ctx.getSource();
                                    core.lockCommands(StringArgumentType.getString(ctx, "mode"), msg -> reply(src, msg));
                                    return 1;
                                })))
                .then(Commands.literal("test-delivery")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("testdelivery-usage", "&cUsage: /kantopay test-delivery <player> <command...>"));
                            reply(ctx.getSource(), core.text("testdelivery-hint",
                                    "&7Runs a command through the same pipeline (denylist + console) without the API."));
                            return 1;
                        })
                        .then(Commands.argument("player", StringArgumentType.word())
                                .then(Commands.argument("command", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            runTestDelivery(ctx.getSource(), platform,
                                                    StringArgumentType.getString(ctx, "player"),
                                                    StringArgumentType.getString(ctx, "command"));
                                            return 1;
                                        }))))
                .then(Commands.literal("menus")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            platform.shop.listMenus(ctx.getSource());
                            return 1;
                        }))
                .then(Commands.literal("sendlink")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("sendlink-usage", "&cUsage: /kantopay sendlink <player> <product...>"));
                            reply(ctx.getSource(), core.text("sendlink-hint",
                                    "&7Sends that player a real checkout link - the console-friendly way to test a product."));
                            return 1;
                        })
                        .then(Commands.argument("player", StringArgumentType.word())
                                .then(Commands.argument("product", StringArgumentType.greedyString())
                                        .suggests((ctx, sb) -> suggestProducts(ctx.getSource(), platform, sb, false))
                                        .executes(ctx -> {
                                            CommandSourceStack src = ctx.getSource();
                                            String targetName = StringArgumentType.getString(ctx, "player");
                                            String query = StringArgumentType.getString(ctx, "product");
                                            if (platform.shop.resolveOne(src, query) == null) return 1;
                                            ServerPlayer target = platform.player(targetName);
                                            if (target == null) {
                                                reply(src, Chat.fmt(core.text("sendlink-offline", "&c{player} is not online."),
                                                        "{player}", targetName));
                                                return 1;
                                            }
                                            platform.shop.buy(src, target, query);
                                            reply(src, Chat.fmt(core.text("sendlink-sent", "&aCheckout link sent to {player}."),
                                                    "{player}", target.getScoreboardName()));
                                            return 1;
                                        }))))
                .then(Commands.literal("redeliver")
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("redeliver-usage", "&cUsage: /redeliver <player>"));
                            return 1;
                        })
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> {
                                    platform.shop.redeliver(ctx.getSource(), StringArgumentType.getString(ctx, "player"));
                                    return 1;
                                })))
                .then(Commands.literal("celebrate")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("celebrate-usage", "&cUsage: /kantopay celebrate <player> [product...]"));
                            return 1;
                        })
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> celebrate(ctx.getSource(), core,
                                        StringArgumentType.getString(ctx, "player"), null))
                                .then(Commands.argument("product", StringArgumentType.greedyString())
                                        .executes(ctx -> celebrate(ctx.getSource(), core,
                                                StringArgumentType.getString(ctx, "player"),
                                                StringArgumentType.getString(ctx, "product"))))))
                .then(Commands.literal("goals")
                        .executes(ctx -> {
                            core.goalsLines(lines -> {
                                for (String l : lines) reply(ctx.getSource(), l);
                            });
                            return 1;
                        }))
                .then(Commands.literal("lookup")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("lookup-usage", "&cUsage: /kantopay lookup <player>"));
                            return 1;
                        })
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> {
                                    core.lookupPlayer(StringArgumentType.getString(ctx, "player"), lines -> {
                                        for (String l : lines) reply(ctx.getSource(), l);
                                    });
                                    return 1;
                                })))
                .then(Commands.literal("replay")
                        .requires(ModPerms.node("kantopay.admin", false))
                        .executes(ctx -> {
                            reply(ctx.getSource(), core.text("replay-usage", "&cUsage: /kantopay replay <player|all> [dry-run]"));
                            return 1;
                        })
                        .then(Commands.argument("target", StringArgumentType.word())
                                .executes(ctx -> {
                                    core.entitlements.replay(StringArgumentType.getString(ctx, "target"), false, lines -> {
                                        for (String l : lines) reply(ctx.getSource(), l);
                                    });
                                    return 1;
                                })
                                .then(Commands.argument("mode", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String mode = StringArgumentType.getString(ctx, "mode");
                                            boolean dryRun = mode.equalsIgnoreCase("dry-run")
                                                    || mode.equalsIgnoreCase("--dry-run")
                                                    || mode.equalsIgnoreCase("dry");
                                            core.entitlements.replay(StringArgumentType.getString(ctx, "target"), dryRun, lines -> {
                                                for (String l : lines) reply(ctx.getSource(), l);
                                            });
                                            return 1;
                                        }))));

        LiteralCommandNode<CommandSourceStack> kpNode = dispatcher.register(root);
        dispatcher.register(Commands.literal("kp")
                .requires(ModPerms.node("kantopay.admin", false))
                .executes(kpNode.getCommand())
                .redirect(kpNode));

        LiteralArgumentBuilder<CommandSourceStack> buyCmd = buyBuilder(platform, "kpbuy");
        dispatcher.register(buyCmd);

        if (dispatcher.getRoot().getChild("cart") == null) {
            dispatcher.register(cartBuilder(platform, "cart"));
        }

        if (dispatcher.getRoot().getChild("purchases") == null) {
            dispatcher.register(Commands.literal("purchases")
                    .requires(src -> ModPerms.has(src, "kantopay.purchases", true)
                            || ModPerms.has(src, "kantopay.purchases.others", false))
                    .executes(ctx -> {
                        if (!ModPerms.has(ctx.getSource(), "kantopay.purchases", true)) {
                            reply(ctx.getSource(), core.text("no-permission", "&cYou don't have permission."));
                            return 1;
                        }
                        ServerPlayer p = playerOrNull(ctx.getSource());
                        if (p == null) {
                            reply(ctx.getSource(), core.text("purchases-usage", "&cUsage: /purchases <player>"));
                            return 1;
                        }
                        if (!platform.shop.checkActionCooldown(ctx.getSource(), p.getScoreboardName())) return 1;
                        reply(ctx.getSource(), core.text("purchases-looking", "&7Looking up purchases..."));
                        platform.shop.showPurchases(ctx.getSource(), p.getScoreboardName());
                        return 1;
                    })
                    .then(Commands.argument("player", StringArgumentType.word())
                            .requires(ModPerms.node("kantopay.purchases.others", false))
                            .executes(ctx -> {
                                reply(ctx.getSource(), core.text("purchases-looking", "&7Looking up purchases..."));
                                platform.shop.showPurchases(ctx.getSource(), StringArgumentType.getString(ctx, "player"));
                                return 1;
                            })));
        }

        if (dispatcher.getRoot().getChild("redeliver") == null) {
            dispatcher.register(Commands.literal("redeliver")
                    .requires(src -> ModPerms.has(src, "kantopay.redeliver", true)
                            || ModPerms.has(src, "kantopay.redeliver.others", false))
                    .executes(ctx -> {
                        if (!ModPerms.has(ctx.getSource(), "kantopay.redeliver", true)) {
                            reply(ctx.getSource(), core.text("no-permission", "&cYou don't have permission."));
                            return 1;
                        }
                        ServerPlayer p = playerOrNull(ctx.getSource());
                        if (p == null) {
                            reply(ctx.getSource(), core.text("redeliver-usage", "&cUsage: /redeliver <player>"));
                            return 1;
                        }
                        platform.shop.redeliver(ctx.getSource(), p.getScoreboardName());
                        return 1;
                    })
                    .then(Commands.argument("player", StringArgumentType.word())
                            .requires(ModPerms.node("kantopay.redeliver.others", false))
                            .executes(ctx -> {
                                platform.shop.redeliver(ctx.getSource(), StringArgumentType.getString(ctx, "player"));
                                return 1;
                            })));
        }

        if (dispatcher.getRoot().getChild("renew") == null) {
            dispatcher.register(Commands.literal("renew")
                    .requires(ModPerms.playerNode("kantopay.renew"))
                    .executes(ctx -> {
                        platform.shop.renew(ctx.getSource(), playerOrNull(ctx.getSource()), null);
                        return 1;
                    })
                    .then(Commands.argument("product", StringArgumentType.greedyString())
                            .suggests((ctx, sb) -> suggestProducts(ctx.getSource(), platform, sb, false))
                            .executes(ctx -> {
                                platform.shop.renew(ctx.getSource(), playerOrNull(ctx.getSource()),
                                        StringArgumentType.getString(ctx, "product"));
                                return 1;
                            })));
        }

        if (dispatcher.getRoot().getChild("gift") == null) {
            dispatcher.register(Commands.literal("gift")
                    .requires(ModPerms.playerNode("kantopay.gift"))
                    .executes(ctx -> {
                        reply(ctx.getSource(), core.text("gift-usage", "&cUsage: /buy gift <player> <product...>")
                                .replace("/buy", core.shop.displayBuyCommand()));
                        return 1;
                    })
                    .then(Commands.argument("player", StringArgumentType.word())
                            .executes(ctx -> {
                                reply(ctx.getSource(), core.text("gift-usage", "&cUsage: /buy gift <player> <product...>")
                                        .replace("/buy", core.shop.displayBuyCommand()));
                                return 1;
                            })
                            .then(Commands.argument("product", StringArgumentType.greedyString())
                                    .suggests((ctx, sb) -> suggestProducts(ctx.getSource(), platform, sb, false))
                                    .executes(ctx -> {
                                        ServerPlayer p = playerOrNull(ctx.getSource());
                                        if (p == null) {
                                            reply(ctx.getSource(), core.text("players-only", "&cOnly players can use this."));
                                            return 1;
                                        }
                                        platform.shop.gift(ctx.getSource(), p,
                                                StringArgumentType.getString(ctx, "player"),
                                                StringArgumentType.getString(ctx, "product"));
                                        return 1;
                                    }))));
        }

        // Apply any cached menus if a datapack /reload re-ran command registration.
        applyDynamicMenus(dispatcher, platform, core.shop.menus());
    }

    static void syncDynamicMenus(MinecraftServer server, ServerPlatform platform, List<ShopData.Menu> menus) {
        if (server == null || menus == null) return;
        CommandDispatcher<CommandSourceStack> dispatcher = ModPerms.dispatcherOrNull(server);
        if (applyDynamicMenus(dispatcher, platform, menus)) {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                server.getCommands().sendCommands(p);
            }
        }
    }

    private static boolean applyDynamicMenus(CommandDispatcher<CommandSourceStack> dispatcher,
                                             ServerPlatform platform, List<ShopData.Menu> menus) {
        if (dispatcher == null) return false;
        Set<String> ours;
        Set<String> oursBuy;
        synchronized (DYNAMIC_BY_DISPATCHER) {
            ours = DYNAMIC_BY_DISPATCHER.computeIfAbsent(dispatcher, d -> ConcurrentHashMap.newKeySet());
            oursBuy = DYNAMIC_BUY_BY_DISPATCHER.computeIfAbsent(dispatcher, d -> ConcurrentHashMap.newKeySet());
        }
        // Register at startup whenever an API key is configured so MC 26.4+ (frozen tree)
        // still gets /buy, aliases, and cached top_command menus before handshake completes.
        boolean ready = platform.core.isConnected() || platform.core.api.hasKey();
        Set<String> desiredBuy = new LinkedHashSet<>();
        if (ready) {
            String primaryBuy = platform.core.shop.activeBuyCommand();
            if (primaryBuy == null) {
                String local = platform.core.config().getString("buy-command", "auto");
                if (local == null || local.trim().isEmpty() || "auto".equalsIgnoreCase(local.trim())) {
                    primaryBuy = "buy";
                }
            }
            if (primaryBuy != null && !RESERVED.contains(primaryBuy)) {
                desiredBuy.add(primaryBuy);
            }
            for (String alias : platform.core.shop.activeBuyAliases()) {
                if (!RESERVED.contains(alias)) desiredBuy.add(alias);
            }
        }

        boolean changed = false;

        Iterator<String> bit = oursBuy.iterator();
        while (bit.hasNext()) {
            String prev = bit.next();
            if (desiredBuy.contains(prev)) continue;
            if (removeRootChild(dispatcher, prev)) {
                bit.remove();
                changed = true;
            }
        }
        for (String cmd : desiredBuy) {
            if (oursBuy.contains(cmd) || dispatcher.getRoot().getChild(cmd) != null) continue;
            dispatcher.register(buyBuilder(platform, cmd));
            oursBuy.add(cmd);
            changed = true;
        }

        Set<String> desiredMenus = new LinkedHashSet<>();
        if (ready && menus != null) {
            for (ShopData.Menu m : menus) {
                if (!m.topCommand || m.command == null) continue;
                String cmd = m.command.trim().toLowerCase(Locale.ROOT);
                if (cmd.matches("[a-z0-9_-]{1,32}") && !RESERVED.contains(cmd) && !desiredBuy.contains(cmd)) {
                    desiredMenus.add(cmd);
                }
            }
        }
        Iterator<String> mit = ours.iterator();
        while (mit.hasNext()) {
            String prev = mit.next();
            if (desiredMenus.contains(prev)) continue;
            if (removeRootChild(dispatcher, prev)) {
                mit.remove();
                changed = true;
            }
        }
        for (final String cmd : desiredMenus) {
            if (ours.contains(cmd) || dispatcher.getRoot().getChild(cmd) != null) continue;
            dispatcher.register(Commands.literal(cmd)
                    .requires(ModPerms.playerNode("kantopay.buy"))
                    .executes(ctx -> openDynamicMenu(ctx.getSource(), platform, cmd)));
            ours.add(cmd);
            changed = true;
        }
        return changed;
    }

    @SuppressWarnings("unchecked")
    private static boolean removeRootChild(CommandDispatcher<CommandSourceStack> dispatcher, String name) {
        try {
            Object root = dispatcher.getRoot();
            for (String fieldName : new String[]{"children", "literals"}) {
                Field f = CommandNode.class.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object map = f.get(root);
                if (map instanceof Map) ((Map<String, ?>) map).remove(name);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buyBuilder(ServerPlatform platform, String literal) {
        final String slash = "/" + literal;
        return Commands.literal(literal)
                .requires(ModPerms.playerNode("kantopay.buy"))
                .executes(ctx -> {
                    ServerPlayer p = playerOrNull(ctx.getSource());
                    if (p == null) {
                        reply(ctx.getSource(), platform.core.text("buy-console",
                                "&cOnly players can use /buy. From console: /kantopay sendlink <player> <product...>")
                                .replace("/buy", slash));
                        return 1;
                    }
                    ShopData.Menu main = platform.core.shop.mainMenu();
                    if (main != null) platform.shop.openMenu(p, main);
                    else platform.shop.listProducts(ctx.getSource());
                    return 1;
                })
                .then(Commands.argument("query", StringArgumentType.greedyString())
                        .suggests((ctx, sb) -> suggestProducts(ctx.getSource(), platform, sb, true))
                        .executes(ctx -> {
                            ServerPlayer p = playerOrNull(ctx.getSource());
                            if (p == null) {
                                reply(ctx.getSource(), platform.core.text("buy-console",
                                        "&cOnly players can use /buy. From console: /kantopay sendlink <player> <product...>")
                                        .replace("/buy", slash));
                                return 1;
                            }
                            String q = StringArgumentType.getString(ctx, "query").trim();
                            String[] parts = q.split("\\s+");
                            String first = parts.length > 0 ? parts[0] : "";
                            String sub = first.toLowerCase(Locale.ROOT);
                            String rest = q.length() > first.length() ? q.substring(first.length()).trim() : "";
                            if (sub.equals("input") && (platform.core.inputFlow.hasActive(p.getScoreboardName())
                                    || platform.shop.exactProduct(q) == null)) {
                                platform.shop.handleInputReply(p, rest);
                                return 1;
                            }
                            if (parts.length == 1) {
                                ShopData.Menu m = platform.core.shop.findByCommand(first);
                                if (m != null && platform.shop.exactProduct(q) == null) {
                                    platform.shop.openMenu(p, m);
                                    return 1;
                                }
                            }
                            if ((sub.equals("help") || sub.equals("?") || sub.equals("products") || sub.equals("list")
                                    || sub.equals("menu") || sub.equals("link") || sub.equals("goals")
                                    || sub.equals("purchases") || sub.equals("claim") || sub.equals("redeliver")
                                    || sub.equals("cart") || sub.equals("renew") || sub.equals("code")
                                    || sub.equals("coupon") || sub.equals("giftcard") || sub.equals("gift"))
                                    && platform.shop.exactProduct(q) == null
                                    && platform.core.shop.findByCommand(first) == null) {
                                if (sub.equals("help") || sub.equals("?")) {
                                    CommandSourceStack src = ctx.getSource();
                                    for (String line : CommandHelp.playerBuyHelp(slash,
                                            ModPerms.has(src, "kantopay.cart", true),
                                            ModPerms.has(src, "kantopay.renew", true),
                                            ModPerms.has(src, "kantopay.gift", true),
                                            ModPerms.has(src, "kantopay.link", true),
                                            ModPerms.has(src, "kantopay.goals", true),
                                            false,
                                            ModPerms.has(src, "kantopay.purchases", true),
                                            ModPerms.has(src, "kantopay.redeliver", true))) {
                                        reply(src, line);
                                    }
                                    return 1;
                                }
                                if (sub.equals("products") || sub.equals("list")) {
                                    platform.shop.listProducts(ctx.getSource());
                                    return 1;
                                }
                                if (sub.equals("menu")) {
                                    if (rest.isEmpty()) {
                                        ShopData.Menu main = platform.core.shop.mainMenu();
                                        if (main != null) platform.shop.openMenu(p, main);
                                        else platform.shop.listProducts(ctx.getSource());
                                        return 1;
                                    }
                                    return openNamedMenuOrWarn(ctx.getSource(), platform, rest);
                                }
                                if (sub.equals("link")) {
                                    if (!ModPerms.has(ctx.getSource(), "kantopay.link", true)) {
                                        reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                        return 1;
                                    }
                                    platform.shop.linkDiscord(ctx.getSource(), p);
                                    return 1;
                                }
                                if (sub.equals("goals")) {
                                    if (!ModPerms.has(ctx.getSource(), "kantopay.goals", true)) {
                                        reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                        return 1;
                                    }
                                    if (!platform.shop.checkActionCooldown(ctx.getSource(), p.getScoreboardName())) {
                                        return 1;
                                    }
                                    platform.core.goalsLines(lines -> {
                                        for (String l : lines) reply(ctx.getSource(), l);
                                    });
                                    return 1;
                                }
                                if (sub.equals("purchases")) {
                                    if (!ModPerms.has(ctx.getSource(), "kantopay.purchases", true)) {
                                        reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                        return 1;
                                    }
                                    if (!platform.shop.checkActionCooldown(ctx.getSource(), p.getScoreboardName())) {
                                        return 1;
                                    }
                                    reply(ctx.getSource(), platform.core.text("purchases-looking", "&7Looking up purchases..."));
                                    platform.shop.showPurchases(ctx.getSource(), p.getScoreboardName());
                                    return 1;
                                }
                                if (sub.equals("claim") || sub.equals("redeliver")) {
                                    if (!ModPerms.has(ctx.getSource(), "kantopay.redeliver", true)) {
                                        reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                        return 1;
                                    }
                                    platform.shop.redeliver(ctx.getSource(), p.getScoreboardName());
                                    return 1;
                                }
                                if (sub.equals("cart")) {
                                    if (!ModPerms.has(ctx.getSource(), "kantopay.cart", true)) {
                                        reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                        return 1;
                                    }
                                    handleCartText(ctx.getSource(), platform, p, rest);
                                    return 1;
                                }
                                if (sub.equals("renew")) {
                                    if (!ModPerms.has(ctx.getSource(), "kantopay.renew", true)) {
                                        reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                        return 1;
                                    }
                                    platform.shop.renew(ctx.getSource(), p, rest.isEmpty() ? null : rest);
                                    return 1;
                                }
                                if (sub.equals("code") || sub.equals("coupon")) {
                                    if (rest.isEmpty()) {
                                        reply(ctx.getSource(), platform.core.text("code-usage",
                                                "&cUsage: /buy code <code> &7(or &f/buy code clear&7)")
                                                .replace("/buy", slash));
                                        return 1;
                                    }
                                    final String pName = p.getScoreboardName();
                                    if (!platform.shop.checkActionCooldown(ctx.getSource(), pName)) return 1;
                                    platform.core.shop.applyPromoCode(pName, rest, (ok, err) -> {
                                        ServerPlayer live = platform.player(pName);
                                        if (live == null) return;
                                        String msg = ok != null ? ok : err;
                                        if (msg != null && !msg.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(msg)));
                                    });
                                    return 1;
                                }
                                if (sub.equals("giftcard")) {
                                    if (rest.isEmpty()) {
                                        reply(ctx.getSource(), platform.core.text("giftcard-usage",
                                                "&cUsage: /buy giftcard <code> &7(or &f/buy giftcard clear&7)")
                                                .replace("/buy", slash));
                                        return 1;
                                    }
                                    final String pName = p.getScoreboardName();
                                    if (!platform.shop.checkActionCooldown(ctx.getSource(), pName)) return 1;
                                    platform.core.shop.applyGiftCard(pName, rest, (ok, err) -> {
                                        ServerPlayer live = platform.player(pName);
                                        if (live == null) return;
                                        String msg = ok != null ? ok : err;
                                        if (msg != null && !msg.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(msg)));
                                    });
                                    return 1;
                                }
                                if (!ModPerms.has(ctx.getSource(), "kantopay.gift", true)) {
                                    reply(ctx.getSource(), platform.core.text("no-permission", "&cYou don't have permission."));
                                    return 1;
                                }
                                String[] giftParts = rest.split("\\s+", 2);
                                if (giftParts.length < 2 || giftParts[1].trim().isEmpty()) {
                                    reply(ctx.getSource(), platform.core.text("gift-usage", "&cUsage: /buy gift <player> <product...>")
                                            .replace("/buy", platform.core.shop.displayBuyCommand()));
                                    return 1;
                                }
                                platform.shop.gift(ctx.getSource(), p, giftParts[0], giftParts[1]);
                                return 1;
                            }
                            platform.shop.buy(ctx.getSource(), p, q);
                            return 1;
                        }));
    }

    private static int openDynamicMenu(CommandSourceStack src, ServerPlatform platform, String cmd) {
        ServerPlayer p = playerOrNull(src);
        if (p == null) {
            reply(src, platform.core.text("players-only", "&cOnly players can use this."));
            return 1;
        }
        ShopData.Menu m = platform.core.shop.findByCommand(cmd);
        if (m == null || !m.topCommand) {
            reply(src, platform.core.text("menu-not-found", "&cThat menu is unavailable."));
            return 1;
        }
        platform.shop.openMenu(p, m);
        return 1;
    }

    private static int openNamedMenuOrWarn(CommandSourceStack src, ServerPlatform platform, String word) {
        KantoPayCore core = platform.core;
        ShopData.Menu m = core.shop.findByCommand(word);
        if (m != null) {
            ServerPlayer p = playerOrNull(src);
            if (p == null) {
                reply(src, core.text("players-only", "&cOnly players can use this."));
                return 1;
            }
            platform.shop.openMenu(p, m);
            return 1;
        }
        // Admin subcommand typed by a non-op -> show no-permission instead of "no menu called reload".
        String lower = word.toLowerCase(Locale.ROOT);
        if (("reload".equals(lower) || "menus".equals(lower) || "sendlink".equals(lower) || "celebrate".equals(lower)
                || "doctor".equals(lower) || "setup".equals(lower)
                || "lock-commands".equals(lower) || "test-delivery".equals(lower)
                || "lookup".equals(lower) || "replay".equals(lower))
                && !ModPerms.has(src, "kantopay.admin", false)) {
            reply(src, core.text("no-permission", "&cYou don't have permission."));
            return 1;
        }
        core.shop.refreshSoon();
        String buyCmd = core.shop.displayBuyCommand();
        List<String> commands = new ArrayList<>();
        for (ShopData.Menu menu : core.shop.menus()) {
            if (menu.command == null || menu.command.isEmpty()) continue;
            if (menu.topCommand && isDynamicRegistered(menu.command)) {
                commands.add("/" + Chat.sanitize(menu.command));
            } else {
                commands.add(buyCmd + " " + Chat.sanitize(menu.command));
            }
        }
        if (!commands.isEmpty()) {
            reply(src, Chat.fmt(core.text("menu-unknown", "&cNo menu called &f{name}&c. Try: &f{menus}"),
                    "{name}", Chat.sanitize(word), "{menus}", String.join("&7, &f", commands)));
        } else if (!core.shop.catalog().isEmpty()) {
            reply(src, Chat.fmt(core.text("menu-unknown-no-menus",
                    "&cNo menu called &f{name}&c. See what's for sale with &f/buy products&c, then buy with &f/buy <product>&c.")
                    .replace("/buy", buyCmd),
                    "{name}", Chat.sanitize(word)));
        } else {
            reply(src, core.text("shop-not-loaded", "&cThe shop isn't loaded right now. Staff: see &f/kantopay status&c."));
        }
        return 1;
    }

    private static CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestProducts(
            CommandSourceStack src, ServerPlatform platform, SuggestionsBuilder sb, boolean includeMenus) {
        List<String> opts = new ArrayList<>();
        if (includeMenus) {
            opts.addAll(CommandHelp.buyFirstArgs(
                    ModPerms.has(src, "kantopay.buy", true),
                    ModPerms.has(src, "kantopay.cart", true),
                    ModPerms.has(src, "kantopay.renew", true),
                    ModPerms.has(src, "kantopay.gift", true),
                    ModPerms.has(src, "kantopay.link", true),
                    ModPerms.has(src, "kantopay.goals", true),
                    false,
                    ModPerms.has(src, "kantopay.purchases", true),
                    ModPerms.has(src, "kantopay.redeliver", true)));
            for (ShopData.Menu m : platform.core.shop.menus()) {
                if (m.command != null && !m.command.isEmpty()) opts.add(m.command);
            }
        }
        for (ShopData.CatalogProduct p : platform.core.shop.catalog().values()) {
            if (p.name != null && !p.name.isEmpty()) opts.add(p.name);
        }
        return suggestStrings(opts, sb);
    }

    private static int sendAdminHelp(CommandSourceStack src, ServerPlatform platform) {
        for (String line : CommandHelp.adminServerHelp(platform.version(),
                platform.core.shop.displayBuyCommand(), false, platform.core.isConnected())) {
            reply(src, line);
        }
        return 1;
    }

    private static CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestMenuCommands(
            ServerPlatform platform, SuggestionsBuilder sb) {
        List<String> opts = new ArrayList<>();
        for (ShopData.Menu m : platform.core.shop.menus()) {
            if (m.command != null && !m.command.isEmpty()) opts.add(m.command);
        }
        return suggestStrings(opts, sb);
    }

    private static CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestStrings(
            Iterable<String> candidates, SuggestionsBuilder sb) {
        String rem = sb.getRemaining().toLowerCase(Locale.ROOT);
        for (String s : candidates) {
            if (s != null && s.toLowerCase(Locale.ROOT).startsWith(rem)) {
                sb.suggest(s);
            }
        }
        return sb.buildFuture();
    }

    private static LiteralArgumentBuilder<CommandSourceStack> cartBuilder(ServerPlatform platform, String literal) {
        KantoPayCore core = platform.core;
        return Commands.literal(literal)
                .requires(ModPerms.playerNode("kantopay.cart"))
                .executes(ctx -> {
                    ServerPlayer p = playerOrNull(ctx.getSource());
                    if (p == null) {
                        reply(ctx.getSource(), core.text("players-only", "&cOnly players can use this."));
                        return 1;
                    }
                    platform.shop.openCart(p);
                    return 1;
                })
                .then(Commands.literal("checkout")
                        .executes(ctx -> {
                            ServerPlayer p = playerOrNull(ctx.getSource());
                            if (p == null) {
                                reply(ctx.getSource(), core.text("players-only", "&cOnly players can use this."));
                                return 1;
                            }
                            if (platform.shop.checkActionCooldown(ctx.getSource(), p.getScoreboardName())) {
                                platform.shop.checkoutCart(p);
                            }
                            return 1;
                        }))
                .then(Commands.literal("clear")
                        .executes(ctx -> {
                            ServerPlayer p = playerOrNull(ctx.getSource());
                            if (p == null) {
                                reply(ctx.getSource(), core.text("players-only", "&cOnly players can use this."));
                                return 1;
                            }
                            core.shop.clearCart(p.getScoreboardName());
                            reply(ctx.getSource(), core.text("cart-cleared", "&7Cart cleared."));
                            return 1;
                        }))
                .then(Commands.literal("remove")
                        .then(Commands.argument("index", StringArgumentType.word())
                                .executes(ctx -> {
                                    ServerPlayer p = playerOrNull(ctx.getSource());
                                    if (p == null) {
                                        reply(ctx.getSource(), core.text("players-only", "&cOnly players can use this."));
                                        return 1;
                                    }
                                    handleCartText(ctx.getSource(), platform, p, "remove " + StringArgumentType.getString(ctx, "index"));
                                    return 1;
                                })))
                .then(Commands.literal("add")
                        .then(Commands.argument("product", StringArgumentType.greedyString())
                                .suggests((ctx, sb) -> suggestProducts(ctx.getSource(), platform, sb, false))
                                .executes(ctx -> {
                                    ServerPlayer p = playerOrNull(ctx.getSource());
                                    if (p == null) {
                                        reply(ctx.getSource(), core.text("players-only", "&cOnly players can use this."));
                                        return 1;
                                    }
                                    handleCartText(ctx.getSource(), platform, p, "add " + StringArgumentType.getString(ctx, "product"));
                                    return 1;
                                })));
    }

    private static void handleCartText(CommandSourceStack src, ServerPlatform platform, ServerPlayer p, String rest) {
        KantoPayCore core = platform.core;
        String trimmed = rest == null ? "" : rest.trim();
        if (trimmed.isEmpty()) {
            platform.shop.openCart(p);
            return;
        }
        String[] parts = trimmed.split("\\s+", 2);
        String sub = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].trim() : "";
        if (sub.equals("checkout") || sub.equals("buy")) {
            if (platform.shop.checkActionCooldown(src, p.getScoreboardName())) platform.shop.checkoutCart(p);
            return;
        }
        if (sub.equals("clear")) {
            core.shop.clearCart(p.getScoreboardName());
            reply(src, core.text("cart-cleared", "&7Cart cleared."));
            return;
        }
        if (sub.equals("remove") && !arg.isEmpty()) {
            try {
                int oneBased = Integer.parseInt(arg);
                if (core.shop.removeFromCart(p.getScoreboardName(), oneBased - 1)) {
                    reply(src, core.text("cart-removed", "&aRemoved item from your cart."));
                } else {
                    reply(src, core.text("cart-invalid-index", "&cInvalid cart item number."));
                }
            } catch (NumberFormatException e) {
                reply(src, core.text("cart-invalid-index", "&cInvalid cart item number."));
            }
            return;
        }
        if (sub.equals("add") && !arg.isEmpty()) {
            ShopData.CatalogProduct prod = platform.shop.resolveOne(src, arg);
            if (prod != null) {
                if (!prod.variants.isEmpty()) platform.shop.openVariantMenu(p, prod, null);
                else platform.shop.addToCart(p, prod, null);
            }
            return;
        }
        reply(src, core.text("cart-usage", "&cUsage: /cart [checkout|clear|remove <n>|add <product...>]"));
    }

    private static ServerPlayer playerOrNull(CommandSourceStack src) {
        return src.getEntity() instanceof ServerPlayer ? (ServerPlayer) src.getEntity() : null;
    }

    private static int status(CommandSourceStack src, KantoPayCore core) {
        boolean includeSensitive = ModPerms.has(src, "kantopay.admin", false);
        for (String line : core.statusLines("mod", includeSensitive)) reply(src, line);
        return 1;
    }

    private static void runTestDelivery(CommandSourceStack sender, ServerPlatform platform,
                                        String testPlayer, String rawCommand) {
        KantoPayCore core = platform.core;
        String run = CommandSafety.stripSlashes(rawCommand.replace("{player}", testPlayer));
        if (run.isEmpty()) {
            reply(sender, core.text("testdelivery-empty", "&cEmpty command."));
            return;
        }
        CommandSafety.Guard guard = CommandSafety.Guard.of(core.config());
        CommandSafety.Refusal refused = guard.check(run);
        if (refused != null) {
            if (refused.kind.equals("unreadable")) {
                reply(sender, "&c" + refused.reason + ": " + run);
            } else if (refused.kind.equals("admin-perm")) {
                reply(sender, Chat.fmt(core.text("testdelivery-admin-perm",
                                "&cBlocked: hands out admin permissions ({token}): {command}"),
                        "{token}", refused.token, "{command}", run));
            } else if (refused.kind.equals("blocked-group")) {
                reply(sender, Chat.fmt(core.text("testdelivery-blocked-group",
                                "&cBlocked: assigns blocked permission group ({token}): {command}"),
                        "{token}", refused.token, "{command}", run));
            } else if (refused.kind.equals("allowlist")) {
                reply(sender, Chat.fmt(core.text("testdelivery-not-allowed",
                                "&cNot in command-allowlist ({root}): {command} &7(add it to command-allowlist in config.yml)"),
                        "{root}", refused.token, "{command}", run));
            } else {
                reply(sender, Chat.fmt(core.text("testdelivery-blocked",
                                "&cBlocked by command-denylist ({root}): {command}"),
                        "{root}", refused.token, "{command}", run));
            }
            return;
        }
        String cannot = core.checkCannotRun(run, guard);
        if (cannot != null) {
            reply(sender, Chat.fmt(core.text("testdelivery-cannot", "&cNot run: {reason}"), "{reason}", cannot));
            return;
        }
        ServerPlayer actorPlayer = playerOrNull(sender);
        final String actor = actorPlayer != null ? actorPlayer.getScoreboardName() : "CONSOLE";
        platform.sync(() -> {
            boolean ok;
            try {
                ok = platform.dispatchConsole(run);
            } catch (Throwable t) {
                core.audit.recordStaffTest(actor, testPlayer, run, false,
                        t.getClass().getSimpleName() + ": " + t.getMessage());
                reply(sender, Chat.fmt(core.text("testdelivery-threw", "&cTest command threw: {error}"),
                        "{error}", String.valueOf(t.getMessage())));
                return;
            }
            core.audit.recordStaffTest(actor, testPlayer, run, ok, null);
            platform.log().info("[STAFF TEST] " + actor + " ran '" + run + "' for " + testPlayer);
            platform.notifyStaff(core.text("staff-test-delivery",
                    "&8[&6KantoPay&8] &e[STAFF TEST] &f{actor} &7ran &f{command} &7for &f{player}")
                    .replace("{actor}", actor).replace("{command}", run).replace("{player}", testPlayer));
            reply(sender, Chat.fmt(core.text("testdelivery-ok",
                            "&aTest delivery dispatched &7(returned {result}): &f{command}"),
                    "{result}", String.valueOf(ok), "{command}", run));
        });
    }

    private static int celebrate(CommandSourceStack src, KantoPayCore core, String player, String product) {
        core.previewCelebration(player, product, line -> src.sendSuccess(() -> ModText.legacy(line), false));
        return 1;
    }

    private static void reply(CommandSourceStack src, String legacy) {
        if (legacy == null || legacy.isEmpty()) return;
        final Component c = ModText.legacy(Chat.color(legacy));
        src.sendSuccess(() -> c, false);
    }
}
