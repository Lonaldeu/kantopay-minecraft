package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Everything typed into chat or the console: /kantopay, /purchases, /redeliver.
 */
final class KantoPayCommands {

    // Per-player /redeliver and API-action cooldowns so they can't be used to spam the API.
    private static final long REDELIVER_COOLDOWN_MS = 10_000L;
    private static final long ACTION_COOLDOWN_MS = 3_000L;

    private final KantoPayPlugin plugin;
    private final Map<String, Long> redeliverCooldown = new ConcurrentHashMap<>();
    private final Map<String, Long> actionCooldown = new ConcurrentHashMap<>();

    KantoPayCommands(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    void forgetPlayer(String playerName) {
        if (playerName == null) return;
        String key = playerName.toLowerCase(Locale.ROOT);
        redeliverCooldown.remove(key);
        actionCooldown.remove(key);
    }

    void clearCooldowns() {
        redeliverCooldown.clear();
        actionCooldown.clear();
    }

    private boolean checkActionCooldown(CommandSender sender, String playerName) {
        if (!(sender instanceof Player) || playerName == null) return true;
        long now = System.currentTimeMillis();
        if (actionCooldown.size() > 256) {
            actionCooldown.entrySet().removeIf(e -> now - e.getValue() > ACTION_COOLDOWN_MS);
        }
        String key = playerName.toLowerCase(Locale.ROOT);
        Long last = actionCooldown.get(key);
        if (last != null && now - last < ACTION_COOLDOWN_MS) {
            plugin.send(sender, "action-cooldown", "&7Please wait {seconds}s before trying again.",
                    "{seconds}", String.valueOf((ACTION_COOLDOWN_MS - (now - last)) / 1000 + 1));
            return false;
        }
        actionCooldown.put(key, now);
        return true;
    }

    boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);

        if (name.equals("purchases")) {
            String target = resolveTarget(sender, args);
            if (target == null) {
                plugin.send(sender, "purchases-usage", "&cUsage: /purchases <player>");
                return true;
            }
            if (!allowed(sender, target, "kantopay.purchases", "kantopay.purchases.others")) return true;
            if (sender instanceof Player && target.equalsIgnoreCase(sender.getName())
                    && !checkActionCooldown(sender, sender.getName())) {
                return true;
            }
            plugin.send(sender, "purchases-looking", "&7Looking up purchases...");
            showPurchases(sender, target);
            return true;
        }

        if (name.equals("redeliver")) {
            String target = resolveTarget(sender, args);
            if (target == null) {
                plugin.send(sender, "redeliver-usage", "&cUsage: /redeliver <player>");
                return true;
            }
            if (!allowed(sender, target, "kantopay.redeliver", "kantopay.redeliver.others")) return true;
            redeliver(sender, target);
            return true;
        }

        if (name.equals("renew")) {
            if (!(sender instanceof Player)) {
                plugin.send(sender, "players-only", "&cOnly players can use this.");
                return true;
            }
            if (!sender.hasPermission("kantopay.renew")) {
                plugin.send(sender, "no-permission", "&cYou don't have permission.");
                return true;
            }
            if (!checkActionCooldown(sender, sender.getName())) return true;
            plugin.shop.renew((Player) sender, args.length > 0 ? join(args, 0) : null);
            return true;
        }

        if (name.equals("gift")) {
            if (!(sender instanceof Player)) {
                sendGiftUsage(sender);
                return true;
            }
            if (!sender.hasPermission("kantopay.gift") || !sender.hasPermission("kantopay.buy")) {
                plugin.send(sender, "no-permission", "&cYou don't have permission.");
                return true;
            }
            if (args.length == 0) {
                plugin.shop.openGiftPicker((Player) sender, GiftPickerGui.Mode.STORE, 0);
                return true;
            }
            if (isGiftClearArg(args[0])) {
                clearGiftMode((Player) sender);
                return true;
            }
            if (args.length == 1) {
                if (args[0].equalsIgnoreCase(sender.getName())) {
                    sendGiftSelf(sender);
                    return true;
                }
                plugin.shop.selectGiftRecipient((Player) sender, args[0], GiftPickerGui.Mode.STORE);
                return true;
            }
            handleGift((Player) sender, args[0], join(args, 1));
            return true;
        }

        if (name.equals("cart")) {
            return handleCartCommand(sender, args);
        }

        if (name.equals("buy") || name.equals("kpbuy")) {
            return handleBuyCommand(sender, label, args);
        }

        if (name.equals("kantopay")) {
            return kantopay(sender, args);
        }
        return false;
    }

    boolean handleBuyCommand(CommandSender sender, String label, String[] args) {
        String used = (label == null || label.trim().isEmpty())
                ? plugin.core.shop.displayBuyCommand()
                : "/" + label.trim().toLowerCase(Locale.ROOT);
        if (!(sender instanceof Player)) {
            // Console has no chat link to click - that is what sendlink is for.
            sender.sendMessage(Chat.color(plugin.core.text("buy-console",
                    "&cOnly players can use /buy. From console: /kantopay sendlink <player> <product...>")
                    .replace("/buy", used)));
            return true;
        }
        if (!sender.hasPermission("kantopay.buy")) {
            if (args.length >= 1 && "input".equalsIgnoreCase(args[0])
                    && plugin.core.inputFlow.hasActive(sender.getName())) {
                plugin.shop.handleInputReply((Player) sender, args.length > 1 ? join(args, 1) : "");
                return true;
            }
            plugin.send(sender, "no-permission", "&cYou don't have permission.");
            return true;
        }
        // On its own, opens the store rather than answering with a usage line.
        if (args.length == 0) {
            ShopData.Menu main = ShopService.mainMenu(plugin.shop.menus());
            if (main != null) plugin.shop.openMenu((Player) sender, main);
            else plugin.shop.listProducts(sender);
            return true;
        }
        String q = join(args, 0);
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("input") && (plugin.core.inputFlow.hasActive(sender.getName()) || exactProduct(q) == null)) {
            plugin.shop.handleInputReply((Player) sender, args.length > 1 ? join(args, 1) : "");
            return true;
        }
        if (args.length == 1) {
            ShopData.Menu menu = plugin.shop.findByCommand(args[0]);
            if (menu != null && exactProduct(q) == null) {
                plugin.shop.openMenu((Player) sender, menu);
                return true;
            }
        }
        if ((sub.equals("help") || sub.equals("?") || sub.equals("products") || sub.equals("list")
                || sub.equals("menu") || sub.equals("link") || sub.equals("goals")
                || sub.equals("top") || sub.equals("leaderboard") || sub.equals("lb")
                || sub.equals("purchases") || sub.equals("claim") || sub.equals("redeliver")
                || sub.equals("cart") || sub.equals("renew") || sub.equals("code")
                || sub.equals("coupon") || sub.equals("giftcard") || sub.equals("gift"))
                && exactProduct(q) == null
                && plugin.shop.findByCommand(args[0]) == null) {
            if (sub.equals("help") || sub.equals("?")) {
                sendClickableHelp(sender, CommandHelp.playerBuyHelp(used,
                        sender.hasPermission("kantopay.cart"),
                        sender.hasPermission("kantopay.renew"),
                        sender.hasPermission("kantopay.gift"),
                        sender.hasPermission("kantopay.link"),
                        sender.hasPermission("kantopay.goals"),
                        sender.hasPermission("kantopay.top"),
                        sender.hasPermission("kantopay.purchases"),
                        sender.hasPermission("kantopay.redeliver")));
                return true;
            }
            if (sub.equals("products") || sub.equals("list")) {
                plugin.shop.listProducts(sender);
                return true;
            }
            if (sub.equals("menu")) {
                if (args.length < 2) {
                    ShopData.Menu main = ShopService.mainMenu(plugin.shop.menus());
                    if (main != null) plugin.shop.openMenu((Player) sender, main);
                    else plugin.shop.listProducts(sender);
                    return true;
                }
                ShopData.Menu menu = plugin.shop.findByCommand(args[1]);
                if (menu != null) plugin.shop.openMenu((Player) sender, menu);
                else noSuchMenu(sender, args[1]);
                return true;
            }
            if (sub.equals("link")) {
                if (!sender.hasPermission("kantopay.link")) {
                    plugin.send(sender, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                if (!checkActionCooldown(sender, sender.getName())) return true;
                plugin.shop.linkDiscord((Player) sender);
                return true;
            }
            if (sub.equals("goals")) {
                if (!sender.hasPermission("kantopay.goals")) {
                    plugin.send(sender, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                if (!plugin.shop.checkActionCooldown((Player) sender)) return true;
                plugin.core.goalsLines(lines -> {
                    for (String line : lines) sender.sendMessage(Chat.color(line));
                });
                return true;
            }
            if (sub.equals("top") || sub.equals("leaderboard") || sub.equals("lb")) {
                if (!sender.hasPermission("kantopay.top")) {
                    plugin.send(sender, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                plugin.shop.openTop((Player) sender);
                return true;
            }
            if (sub.equals("purchases")) {
                runSelfPurchases((Player) sender);
                return true;
            }
            if (sub.equals("claim") || sub.equals("redeliver")) {
                runSelfRedeliver((Player) sender);
                return true;
            }
            if (sub.equals("cart")) {
                return handleCartCommand(sender, Arrays.copyOfRange(args, 1, args.length));
            }
            if (sub.equals("renew")) {
                if (!sender.hasPermission("kantopay.renew")) {
                    plugin.send(sender, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                if (!checkActionCooldown(sender, sender.getName())) return true;
                plugin.shop.renew((Player) sender, args.length > 1 ? join(args, 1) : null);
                return true;
            }
            if (sub.equals("code") || sub.equals("coupon")) {
                if (args.length < 2) {
                    String tpl = plugin.core.text("code-usage",
                            "&cUsage: /buy code <code> &7(or &f/buy code clear&7)");
                    if (tpl != null && !tpl.isEmpty()) sender.sendMessage(Chat.color(tpl.replace("/buy", used)));
                    return true;
                }
                final Player player = (Player) sender;
                if (!checkActionCooldown(sender, player.getName())) return true;
                plugin.core.shop.applyPromoCode(player.getName(), join(args, 1), (ok, err) -> {
                    if (!player.isOnline()) return;
                    String msg = ok != null ? ok : err;
                    if (msg != null && !msg.isEmpty()) player.sendMessage(Chat.color(msg));
                });
                return true;
            }
            if (sub.equals("giftcard")) {
                if (args.length < 2) {
                    String tpl = plugin.core.text("giftcard-usage",
                            "&cUsage: /buy giftcard <code> &7(or &f/buy giftcard clear&7)");
                    if (tpl != null && !tpl.isEmpty()) sender.sendMessage(Chat.color(tpl.replace("/buy", used)));
                    return true;
                }
                final Player player = (Player) sender;
                if (!checkActionCooldown(sender, player.getName())) return true;
                plugin.core.shop.applyGiftCard(player.getName(), join(args, 1), (ok, err) -> {
                    if (!player.isOnline()) return;
                    String msg = ok != null ? ok : err;
                    if (msg != null && !msg.isEmpty()) player.sendMessage(Chat.color(msg));
                });
                return true;
            }
            if (!sender.hasPermission("kantopay.gift")) {
                plugin.send(sender, "no-permission", "&cYou don't have permission.");
                return true;
            }
            if (args.length == 1) {
                plugin.shop.openGiftPicker((Player) sender, GiftPickerGui.Mode.STORE, 0);
                return true;
            }
            if (isGiftClearArg(args[1])) {
                clearGiftMode((Player) sender);
                return true;
            }
            if (args.length == 2) {
                if (args[1].equalsIgnoreCase(sender.getName())) {
                    sendGiftSelf(sender);
                    return true;
                }
                plugin.shop.selectGiftRecipient((Player) sender, args[1], GiftPickerGui.Mode.STORE);
                return true;
            }
            handleGift((Player) sender, args[1], join(args, 2));
            return true;
        }
        buy((Player) sender, (Player) sender, q);
        return true;
    }

    private static String join(String[] args, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(args[i]);
        }
        return sb.toString();
    }

    /*
     * Resolve a product by name and start a checkout for `target`.
     *
     * A product with variants opens the existing chooser GUI rather than guessing which
     * one was meant - the price differs per variant, so picking one silently would charge
     * the wrong amount.
     */
    void runSelfPurchases(Player p) {
        if (!p.hasPermission("kantopay.purchases")) {
            plugin.send(p, "no-permission", "&cYou don't have permission.");
            return;
        }
        if (!checkActionCooldown(p, p.getName())) return;
        plugin.send(p, "purchases-looking", "&7Looking up purchases...");
        showPurchases(p, p.getName());
    }

    void runSelfRedeliver(Player p) {
        if (!p.hasPermission("kantopay.redeliver")) {
            plugin.send(p, "no-permission", "&cYou don't have permission.");
            return;
        }
        redeliver(p, p.getName());
    }

    private ShopData.CatalogProduct exactProduct(String query) {
        if (query == null) return null;
        String q = query.trim().toLowerCase(Locale.ROOT);
        for (ShopData.CatalogProduct p : plugin.shop.catalog().values()) {
            if ((p.id != null && q.equals(p.id.toLowerCase(Locale.ROOT)))
                    || (p.name != null && q.equals(p.name.toLowerCase(Locale.ROOT)))) {
                return p;
            }
        }
        return null;
    }

    private void handleGift(Player buyer, String recipient, String rawQuery) {
        if (!checkActionCooldown(buyer, buyer.getName())) return;
        if (recipient.equalsIgnoreCase(buyer.getName())) {
            plugin.send(buyer, "gift-self", "&eGifting yourself? Use &f/buy <product>&e instead.");
            return;
        }
        String query = rawQuery == null ? "" : rawQuery.trim();
        boolean confirmed = false;
        if (exactProduct(query) == null && query.toLowerCase(Locale.ROOT).endsWith(" confirm") && query.length() > 8) {
            query = query.substring(0, query.length() - 8).trim();
            confirmed = true;
        }
        ShopData.CatalogProduct product = resolveOne(buyer, query);
        if (product == null) return;
        if (!product.variants.isEmpty()) {
            plugin.core.shop.setGiftRecipient(buyer.getName(), recipient);
            plugin.shop.openVariantMenu(buyer, product, null);
            return;
        }
        plugin.shop.startGiftPurchase(buyer, recipient, product.id, null, confirmed);
    }

    private void buy(CommandSender to, Player target, String query) {
        ShopData.CatalogProduct product = resolveOne(to, query);
        if (product == null) return;
        if (!product.variants.isEmpty()) {
            if (!target.isOnline()) {
                plugin.send(to, "buy-variant-offline",
                        "&c{name} has options, so {player} must pick one in-game with /buy.",
                        "{name}", Chat.sanitize(product.name), "{player}", target.getName());
                return;
            }
            plugin.syncFor(target, () -> {
                if (target.isOnline()) plugin.shop.openVariantMenu(target, product, null);
            });
            return;
        }
        plugin.shop.startPurchase(target, product.id, null);
    }

    private ShopData.CatalogProduct resolveOne(CommandSender to, String query) {
        List<ShopData.CatalogProduct> hits = plugin.shop.findProducts(query);
        if (hits.isEmpty()) {
            plugin.shop.refreshSoon();
            String msg = plugin.core.text("buy-not-found",
                    "&cNo product matches \"{query}\". Try &f/buy products&c. &7New products show here within 5 minutes, or staff can run &f/kantopay reload&7.");
            if (msg != null && !msg.isEmpty()) {
                to.sendMessage(Chat.color(Chat.fmt(msg.replace("/buy", plugin.core.shop.displayBuyCommand()), "{query}", query)));
            }
            return null;
        }
        if (hits.size() > 1) {
            plugin.send(to, "buy-ambiguous", "&e\"{query}\" matches {count} products:",
                    "{query}", query, "{count}", String.valueOf(hits.size()));
            for (ShopData.CatalogProduct p : hits) {
                plugin.send(to, "buy-ambiguous-item", "&7  - &f{name}",
                        "{name}", Chat.sanitize(p.name == null ? "?" : p.name));
            }
            return null;
        }
        return hits.get(0);
    }

    private String resolveTarget(CommandSender sender, String[] args) {
        if (args.length > 0) return args[0];
        return sender instanceof Player ? sender.getName() : null;
    }

    // Self-vs-others permission split, with the refusal message already sent.
    private boolean allowed(CommandSender sender, String target, String selfPerm, String othersPerm) {
        boolean self = sender instanceof Player && target.equalsIgnoreCase(sender.getName());
        if (sender.hasPermission(self ? selfPerm : othersPerm)) return true;
        plugin.send(sender, "no-permission", "&cYou don't have permission.");
        return false;
    }

    private boolean kantopay(CommandSender sender, String[] args) {
        boolean isAdmin = sender.hasPermission("kantopay.admin");
        boolean isItemStaff = sender.hasPermission("kantopay.item");
        if (!isAdmin && !isItemStaff) {
            plugin.send(sender, "no-permission", "&cYou don't have permission.");
            return true;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("help") || args[0].equals("?")) {
            List<String> lines;
            if (isAdmin && args.length >= 2
                    && (args[1].equalsIgnoreCase("all") || args[1].equalsIgnoreCase("advanced"))) {
                lines = CommandHelp.adminServerAdvancedHelp(plugin.version());
            } else if (isAdmin) {
                lines = CommandHelp.adminServerHelp(plugin.version(),
                        plugin.core.shop.displayBuyCommand(), isItemStaff, plugin.core.isConnected());
            } else {
                lines = CommandHelp.itemStaffHelp(plugin.version());
            }
            sendClickableHelp(sender, lines);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("gui") || sub.equals("admin") || sub.equals("panel")) {
            if (!(sender instanceof Player)) {
                plugin.send(sender, "players-only", "&cOnly players can use this.");
                return true;
            }
            Player p = (Player) sender;
            if (isAdmin) {
                plugin.syncFor(p, () -> {
                    if (p.isOnline()) p.openInventory(AdminGui.build(plugin, p).getInventory());
                });
            } else {
                plugin.syncFor(p, () -> {
                    if (p.isOnline()) p.openInventory(ItemBrowserGui.build(plugin, p, 0).getInventory());
                });
            }
            return true;
        }
        if (sub.equals("item")) {
            return plugin.items.handle(sender, args);
        }
        if (!isAdmin) {
            plugin.send(sender, "no-permission", "&cYou don't have permission.");
            return true;
        }
        if (sub.equals("status")) {
            sendStatus(sender);
            return true;
        }
        if (sub.equals("products")) {
            plugin.shop.listProducts(sender);
            return true;
        }
        if (sub.equals("goals")) {
            plugin.core.goalsLines(lines -> {
                for (String line : lines) sender.sendMessage(Chat.color(line));
            });
            return true;
        }
        if (sub.equals("goalbar")) {
            if (!plugin.bossBars.supported()) {
                sender.sendMessage(Chat.color("&cBossBars require Minecraft 1.9 or newer."));
                return true;
            }
            boolean next;
            if (args.length >= 2 && ("on".equalsIgnoreCase(args[1]) || "true".equalsIgnoreCase(args[1]) || "enable".equalsIgnoreCase(args[1]))) {
                next = plugin.bossBars.setGoalBarEnabled(true);
            } else if (args.length >= 2 && ("off".equalsIgnoreCase(args[1]) || "false".equalsIgnoreCase(args[1]) || "disable".equalsIgnoreCase(args[1]))) {
                next = plugin.bossBars.setGoalBarEnabled(false);
            } else {
                next = plugin.bossBars.toggleGoalBar();
            }
            sender.sendMessage(Chat.color("&6Store Goal BossBar: " + (next ? "&aON" : "&cOFF")));
            return true;
        }
        if (sub.equals("redeliver")) {
            if (args.length < 2) {
                plugin.send(sender, "redeliver-usage", "&cUsage: /redeliver <player>");
                return true;
            }
            redeliver(sender, args[1]);
            return true;
        }
        if (sub.equals("reload")) {
            String scope = KantoPayCore.normalizeReloadScope(args.length > 1 ? args[1] : "");
            if ("config".equals(scope)) {
                plugin.core.reloadConfigOnly(line -> sender.sendMessage(Chat.color(line)));
            } else if ("all".equals(scope)) {
                plugin.core.reload(line -> sender.sendMessage(Chat.color(line)));
                plugin.send(sender, "reload-done", "&aReloaded, checking the connection...");
            } else {
                plugin.send(sender, "reload-usage", "&cUsage: /kantopay reload [config|all]");
            }
            return true;
        }
        if (sub.equals("doctor")) {
            plugin.send(sender, "doctor-running", "&7Running KantoPay self-diagnostics...");
            plugin.core.doctorLines(lines -> {
                for (String line : lines) sender.sendMessage(Chat.color(line));
            });
            return true;
        }
        if (sub.equals("setup")) {
            if (args.length < 2 || args[1].trim().isEmpty()) {
                plugin.send(sender, "setup-usage",
                        "&cUsage: /kp setup <code> &7(get a one-time code at kantopay.com/dashboard/servers)");
                return true;
            }
            plugin.core.setupWithCode(args[1], msg -> sender.sendMessage(Chat.color(msg)));
            return true;
        }
        if (sub.equals("lock-commands")) {
            String mode = args.length > 1 ? args[1] : "";
            plugin.core.lockCommands(mode, msg -> sender.sendMessage(Chat.color(msg)));
            return true;
        }
        if (sub.equals("test-delivery")) {
            if (args.length < 3) {
                plugin.send(sender, "testdelivery-usage", "&cUsage: /kantopay test-delivery <player> <command...>");
                plugin.send(sender, "testdelivery-hint",
                        "&7Runs a command through the same pipeline (denylist + console) without the API.");
                return true;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 2; i < args.length; i++) {
                if (i > 2) sb.append(' ');
                sb.append(args[i]);
            }
            runTestDelivery(sender, args[1], sb.toString());
            return true;
        }
        // A preview of celebrations.yml on one online player; the announcement comes back to
        // the sender only. Every line the core answers is legacy text with "§x" hex.
        if (sub.equals("celebrate")) {
            if (args.length < 2) {
                plugin.send(sender, "celebrate-usage", "&cUsage: /kantopay celebrate <player> [product...]");
                return true;
            }
            String product = args.length > 2 ? join(args, 2) : null;
            plugin.core.previewCelebration(args[1], product, line -> sender.sendMessage(Text.fit(line)));
            return true;
        }
        if (sub.equals("menus")) {
            plugin.shop.listMenus(sender);
            return true;
        }
        if (sub.equals("sendlink")) {
            if (args.length < 3) {
                plugin.send(sender, "sendlink-usage", "&cUsage: /kantopay sendlink <player> <product...>");
                plugin.send(sender, "sendlink-hint",
                        "&7Sends that player a real checkout link - the console-friendly way to test a product.");
                return true;
            }
            // Product first: a typo in the name is worth reporting even if the player
            // happens to be offline too.
            if (resolveOne(sender, join(args, 2)) == null) return true;
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                plugin.send(sender, "sendlink-offline", "&c{player} is not online.", "{player}", args[1]);
                return true;
            }
            buy(sender, target, join(args, 2));
            plugin.send(sender, "sendlink-sent", "&aCheckout link sent to {player}.",
                    "{player}", target.getName());
            return true;
        }
        if (sub.equals("lookup")) {
            if (args.length < 2) {
                plugin.send(sender, "lookup-usage", "&cUsage: /kantopay lookup <player>");
                return true;
            }
            plugin.core.lookupPlayer(args[1], lines -> {
                for (String line : lines) sender.sendMessage(Chat.color(line));
            });
            return true;
        }
        if (sub.equals("replay")) {
            if (args.length < 2) {
                plugin.send(sender, "replay-usage", "&cUsage: /kantopay replay <player|all> [dry-run]");
                return true;
            }
            boolean dryRun = args.length >= 3 && (args[2].equalsIgnoreCase("dry-run")
                    || args[2].equalsIgnoreCase("--dry-run")
                    || args[2].equalsIgnoreCase("dry"));
            plugin.core.entitlements.replay(args[1], dryRun, lines -> {
                for (String line : lines) sender.sendMessage(Chat.color(line));
            });
            return true;
        }
        String usage = plugin.core.text("kantopay-usage",
                "&cUnknown command. Run &f/kantopay help &cfor admin commands, or &f/buy &cfor the store.");
        if (usage != null && !usage.isEmpty()) {
            sender.sendMessage(Chat.color(usage.replace("/buy", plugin.core.shop.displayBuyCommand())));
        }
        return true;
    }

    private boolean handleCartCommand(CommandSender sender, String[] args) {
        if (!(sender instanceof Player)) {
            plugin.send(sender, "players-only", "&cOnly players can use this.");
            return true;
        }
        if (!sender.hasPermission("kantopay.cart")) {
            plugin.send(sender, "no-permission", "&cYou don't have permission.");
            return true;
        }
        Player p = (Player) sender;
        if (args.length == 0) {
            plugin.shop.openCart(p);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("checkout") || sub.equals("buy")) {
            if (!sender.hasPermission("kantopay.buy")) {
                plugin.send(sender, "no-permission", "&cYou don't have permission.");
                return true;
            }
            if (!checkActionCooldown(sender, p.getName())) return true;
            plugin.shop.checkoutCart(p);
            return true;
        }
        if (sub.equals("clear")) {
            plugin.core.shop.clearCart(p.getName());
            plugin.send(p, "cart-cleared", "&7Cart cleared.");
            return true;
        }
        if (sub.equals("remove") && args.length >= 2) {
            try {
                int oneBased = Integer.parseInt(args[1]);
                if (plugin.core.shop.removeFromCart(p.getName(), oneBased - 1)) {
                    plugin.send(p, "cart-removed", "&aRemoved item from your cart.");
                } else {
                    plugin.send(p, "cart-invalid-index", "&cInvalid cart item number.");
                }
            } catch (NumberFormatException e) {
                plugin.send(p, "cart-invalid-index", "&cInvalid cart item number.");
            }
            return true;
        }
        if (sub.equals("add") && args.length >= 2) {
            if (!sender.hasPermission("kantopay.buy")) {
                plugin.send(sender, "no-permission", "&cYou don't have permission.");
                return true;
            }
            ShopData.CatalogProduct product = resolveOne(p, join(args, 1));
            if (product != null) {
                if (!product.variants.isEmpty()) {
                    plugin.shop.openVariantMenu(p, product, null);
                } else {
                    plugin.shop.addToCart(p, product, null);
                }
            }
            return true;
        }
        plugin.send(sender, "cart-usage", "&cUsage: /cart [checkout|clear|remove <n>|add <product...>]");
        return true;
    }

    // Explain when a typed menu name does not exist and list available menus.
    private void noSuchMenu(CommandSender sender, String word) {
        plugin.shop.refreshSoon();   // it may be a menu saved on the website a moment ago
        String buyCmd = plugin.core.shop.displayBuyCommand();
        List<String> commands = new ArrayList<>();
        for (ShopData.Menu m : plugin.shop.menus()) {
            if (m.command == null || m.command.isEmpty()) continue;
            if (m.topCommand && plugin.dynamicCommands.isRegistered(m.command)) {
                commands.add("/" + Chat.sanitize(m.command));
            } else {
                commands.add(buyCmd + " " + Chat.sanitize(m.command));
            }
        }
        if (!commands.isEmpty()) {
            plugin.send(sender, "menu-unknown", "&cNo menu called &f{name}&c. Try: &f{menus}",
                    "{name}", Chat.sanitize(word), "{menus}", String.join("&7, &f", commands));
        } else if (!plugin.shop.catalog().isEmpty()) {
            String tpl = plugin.core.text("menu-unknown-no-menus",
                    "&cNo menu called &f{name}&c. See what's for sale with &f/buy products&c, then buy with &f/buy <product>&c.");
            if (tpl != null && !tpl.isEmpty()) {
                sender.sendMessage(Chat.color(Chat.fmt(tpl.replace("/buy", buyCmd), "{name}", Chat.sanitize(word))));
            }
        } else {
            plugin.send(sender, "shop-not-loaded", "&cThe shop isn't loaded right now. Staff: see &f/kantopay status&c.");
        }
    }

    // A null return is Bukkit's own answer: the names of the players online. That is what a
    // player argument wants, and how staff reach a Bedrock name like .Cool_Guy without
    // typing it exactly.
    List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        String last = args.length == 0 ? "" : args[args.length - 1];
        List<String> none = Collections.emptyList();
        if (name.equals("renew")) {
            return sender.hasPermission("kantopay.renew") ? matching(productNames(), last) : none;
        }
        if (name.equals("gift")) {
            if (!sender.hasPermission("kantopay.gift") || !sender.hasPermission("kantopay.buy")) return none;
            if (args.length == 1) return null;
            return matching(productNames(), last);
        }
        if (name.equals("buy") || name.equals("kpbuy")) {
            return tabCompleteBuy(sender, args);
        }
        if (name.equals("cart")) {
            if (!sender.hasPermission("kantopay.cart")) return none;
            if (args.length == 1) return matching(Arrays.asList("checkout", "clear", "remove", "add"), last);
            if (args.length >= 2 && args[0].equalsIgnoreCase("add")) return matching(productNames(), last);
            return none;
        }
        if (name.equals("purchases") || name.equals("redeliver")) {
            boolean self = sender.hasPermission("kantopay." + name);
            boolean others = sender.hasPermission("kantopay." + name + ".others");
            if (!self && !others) return none;
            return args.length == 1 && others ? null : none;
        }
        if (!name.equals("kantopay") || args.length == 0) {
            return none;
        }
        boolean isAdmin = sender.hasPermission("kantopay.admin");
        boolean isItemStaff = sender.hasPermission("kantopay.item");
        if (!isAdmin && !isItemStaff) {
            return none;
        }
        if (args.length == 1) {
            return matching(CommandHelp.adminFirstArgs(isAdmin, isItemStaff), args[0]);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("item")) {
            return isItemStaff ? itemCompletions(args, last) : none;
        }
        if (!isAdmin) return none;
        if (sub.equals("help") && args.length == 2) {
            return matching(Collections.singletonList("all"), last);
        }
        if (sub.equals("lock-commands") && args.length == 2) {
            return matching(Arrays.asList("preview", "off"), last);
        }
        if (sub.equals("reload") && args.length == 2) {
            return matching(Arrays.asList("config", "all"), last);
        }
        if (sub.equals("sendlink") || sub.equals("test-delivery") || sub.equals("celebrate")
                || sub.equals("lookup") || sub.equals("redeliver")) {
            if (args.length == 2) return null;
            if (sub.equals("sendlink") || sub.equals("celebrate")) return matching(productNames(), last);
        }
        if (sub.equals("replay")) {
            if (args.length == 2) {
                List<String> targets = new ArrayList<>();
                targets.add("all");
                for (Player p : Bukkit.getOnlinePlayers()) targets.add(p.getName());
                return matching(targets, last);
            }
            if (args.length == 3) return matching(Collections.singletonList("dry-run"), last);
        }
        return none;
    }

    List<String> tabCompleteBuy(CommandSender sender, String[] args) {
        if (!sender.hasPermission("kantopay.buy")) return Collections.emptyList();
        String last = args.length == 0 ? "" : args[args.length - 1];
        if (args.length == 1) {
            List<String> opts = new ArrayList<>(CommandHelp.buyFirstArgs(
                    true,
                    sender.hasPermission("kantopay.cart"),
                    sender.hasPermission("kantopay.renew"),
                    sender.hasPermission("kantopay.gift"),
                    sender.hasPermission("kantopay.link"),
                    sender.hasPermission("kantopay.goals"),
                    sender.hasPermission("kantopay.top"),
                    sender.hasPermission("kantopay.purchases"),
                    sender.hasPermission("kantopay.redeliver")));
            for (ShopData.Menu m : plugin.shop.menus()) {
                if (m.command != null && !m.command.isEmpty()) opts.add(m.command);
            }
            opts.addAll(productNames());
            return matching(opts, last);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("gift")) {
            if (!sender.hasPermission("kantopay.gift")) return Collections.emptyList();
            if (args.length == 2) {
                List<String> opts = new ArrayList<>();
                opts.add("clear");
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (!p.getName().equalsIgnoreCase(sender.getName())) opts.add(p.getName());
                }
                return matching(opts, last);
            }
            return matching(productNames(), last);
        }
        if (sub.equals("code") || sub.equals("coupon") || sub.equals("giftcard")) {
            return args.length == 2 ? matching(Collections.singletonList("clear"), last) : Collections.emptyList();
        }
        if (sub.equals("cart")) {
            if (!sender.hasPermission("kantopay.cart")) return Collections.emptyList();
            if (args.length == 2) return matching(Arrays.asList("checkout", "clear", "remove", "add"), last);
            if (args.length >= 3 && args[1].equalsIgnoreCase("add")) return matching(productNames(), last);
            return Collections.emptyList();
        }
        if (sub.equals("menu")) {
            if (args.length == 2) {
                List<String> cmds = new ArrayList<>();
                for (ShopData.Menu m : plugin.shop.menus()) {
                    if (m.command != null && !m.command.isEmpty()) cmds.add(m.command);
                }
                return matching(cmds, last);
            }
            return Collections.emptyList();
        }
        if (sub.equals("renew")) {
            if (!sender.hasPermission("kantopay.renew")) return Collections.emptyList();
            return matching(productNames(), last);
        }
        if (sub.equals("products") || sub.equals("list") || sub.equals("link") || sub.equals("goals")
                || sub.equals("top") || sub.equals("leaderboard") || sub.equals("lb")
                || sub.equals("purchases") || sub.equals("claim") || sub.equals("redeliver")
                || sub.equals("help") || sub.equals("?") || sub.equals("input")) {
            return Collections.emptyList();
        }
        return matching(productNames(), last);
    }

    // /kantopay item <sub> <id> ...: the subcommands, then the ids already in the catalog
    // wherever one is expected (not import's, which names a new one), then give's player.
    private List<String> itemCompletions(String[] args, String last) {
        if (args.length == 2) return matching(ItemCommands.SUB, last);
        String sub = args[1].toLowerCase(Locale.ROOT);
        if (sub.equals("help") && args.length == 3) {
            return matching(Collections.singletonList("all"), last);
        }
        boolean idHere = args.length == 3 ? Arrays.asList("edit", "delete", "info", "give", "kit").contains(sub)
                : sub.equals("kit");   // a kit's parts are existing ids too
        if (idHere) {
            List<String> ids = new ArrayList<>();
            for (ItemDefinition d : plugin.core.items.all()) ids.add(d.id);
            return matching(ids, last);
        }
        if ((sub.equals("give") && args.length == 4) || (sub.equals("scan") && args.length == 3)) return null;
        return Collections.emptyList();
    }

    private List<String> productNames() {
        List<String> names = new ArrayList<>();
        for (ShopData.CatalogProduct p : plugin.shop.catalog().values()) {
            if (p.name != null) names.add(p.name);
        }
        return names;
    }

    void sendClickableHelp(CommandSender sender, List<String> lines) {
        boolean clickable = sender instanceof Player
                && !plugin.core.crossplay.isBedrock(sender.getName(), ((Player) sender).getUniqueId().toString());
        for (String line : lines) {
            if (clickable) {
                CommandHelp.ClickAction act = CommandHelp.parseClickAction(line);
                if (act != null) {
                    try {
                        if (act.runDirectly) {
                            SpigotLink.sendCommand((Player) sender, line, act.command,
                                    "&aClick to run &f" + act.command);
                        } else {
                            SpigotLink.sendSuggest((Player) sender, line, act.command,
                                    "&aClick to fill &f" + act.command);
                        }
                        continue;
                    } catch (Throwable ignored) {
                    }
                }
            }
            sender.sendMessage(Chat.color(line));
        }
    }

    private static List<String> matching(List<String> options, String prefix) {
        String p = prefix.toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String opt : options) {
            if (opt.toLowerCase(Locale.ROOT).startsWith(p)) matches.add(opt);
        }
        return matches;
    }

    // /purchases

    // GET /players/{name}/purchases (history) + GET /rewards/pending?player= (live
    // delivery status). Prints both.
    void showPurchases(CommandSender to, String playerName) {
        final boolean isPlayer = to instanceof Player;
        final String viewerUuid = isPlayer ? ((Player) to).getUniqueId().toString() : null;
        final boolean isBedrockForm = isPlayer && BedrockForms.isBedrockFormPlayer(plugin.core, viewerUuid);
        final boolean useGui = isPlayer && !plugin.core.crossplay.isBedrock(to.getName(), viewerUuid);
        plugin.async(() -> {
            KantoPayApi.Response res = plugin.core.api.request(
                    "GET", "/players/" + KantoPayApi.enc(playerName) + "/purchases", null);
            if (res.code != 200) {
                plugin.send(to, "purchases-error", "&cPurchase lookup failed ({error}).",
                        "{error}", KantoPayApi.statusText(res));
                return;
            }
            if (!useGui && !isBedrockForm) {
                try {
                    printHistory(to, playerName, res.body);
                } catch (Exception e) {
                    plugin.send(to, "purchases-read-error", "&cCould not read purchases response.");
                }
                printPending(to, playerName);
                return;
            }
            final Player viewer = (Player) to;
            final List<PurchasesGui.PurchaseEntry> history = new ArrayList<>();
            try {
                JsonObject json = plugin.core.gson().fromJson(res.body, JsonObject.class);
                JsonArray purchases = json != null && json.has("purchases") && json.get("purchases").isJsonArray()
                        ? json.getAsJsonArray("purchases") : new JsonArray();
                for (JsonElement el : purchases) {
                    if (!el.isJsonObject()) continue;
                    JsonObject p = el.getAsJsonObject();
                    history.add(new PurchasesGui.PurchaseEntry(
                            KantoPayApi.optString(p, "product", "?"),
                            KantoPayApi.optString(p, "amount", "?"),
                            KantoPayApi.optString(p, "paid_at", "")));
                }
            } catch (Exception e) {
                plugin.send(to, "purchases-read-error", "&cCould not read purchases response.");
                return;
            }
            final List<Delivery> pendList = fetchPendingList(playerName);
            StatsCache.PlayerStats ps = plugin.core.stats.player(playerName);
            if (ps == null && viewer.getName().equalsIgnoreCase(playerName)) {
                ps = plugin.core.stats.fetchPlayer(playerName);
            }
            final List<StatsCache.RenewablePackage> renewables = ps != null && ps.renewables != null
                    ? ps.renewables : Collections.emptyList();
            if (!plugin.isEnabled()) return;
            if (isBedrockForm) {
                final boolean isSelf = viewer.getName().equalsIgnoreCase(playerName);
                final boolean canClaim = isSelf
                        ? viewer.hasPermission("kantopay.redeliver")
                        : viewer.hasPermission("kantopay.redeliver.others");
                final boolean canRenew = isSelf && viewer.hasPermission("kantopay.renew");
                final List<String> renewNames = new ArrayList<>();
                if (canRenew) {
                    for (StatsCache.RenewablePackage rp : renewables) {
                        if (rp.productName != null && !rp.productName.isEmpty()) renewNames.add(rp.productName);
                    }
                }
                final List<String> histLines = new ArrayList<>(history.size());
                for (PurchasesGui.PurchaseEntry pe : history) {
                    histLines.add(pe.product + " (" + pe.amount + ")" + (pe.date.isEmpty() ? "" : " " + (pe.date.length() > 10 ? pe.date.substring(0, 10) : pe.date)));
                }
                final java.util.UUID viewerId = viewer.getUniqueId();
                final java.util.function.IntConsumer openForm = knownFree -> plugin.syncFor(viewer, () -> {
                    Player online = Bukkit.getPlayer(viewerId);
                    if (online == null || !online.isOnline()) return;
                    List<String> pendingLines = new ArrayList<>(pendList.size());
                    for (Delivery d : pendList) {
                        pendingLines.add(d.label() + " -> " + d.statusLine(plugin.core, knownFree));
                    }
                    BedrockForms.openPurchases(plugin.core, online.getName(), viewerUuid, playerName,
                            pendingLines, renewNames, histLines, canClaim, isSelf,
                            () -> plugin.syncFor(online, () -> {
                                if (!online.isOnline()) return;
                                if (isSelf) {
                                    if (online.hasPermission("kantopay.redeliver")) runSelfRedeliver(online);
                                } else if (online.hasPermission("kantopay.redeliver.others")) {
                                    redeliver(online, playerName);
                                }
                            }),
                            prod -> plugin.syncFor(online, () -> {
                                if (!online.isOnline()) return;
                                if (!online.hasPermission("kantopay.renew")) {
                                    plugin.send(online, "no-permission", "&cYou don't have permission.");
                                    return;
                                }
                                plugin.shop.renew(online, prod);
                            }));
                });
                if (plugin.requiresAsyncSlotCheck() && !pendList.isEmpty()) {
                    plugin.checkSlots(playerName, openForm);
                    return;
                }
                plugin.syncFor(viewer, () -> {
                    if (!viewer.isOnline()) return;
                    int free = pendList.isEmpty() ? -1 : plugin.freeSlots(playerName);
                    openForm.accept(free);
                });
                return;
            }
            if (plugin.requiresAsyncSlotCheck() && !pendList.isEmpty()) {
                plugin.checkSlots(playerName, knownFree -> plugin.syncFor(viewer, () -> {
                    if (!viewer.isOnline()) return;
                    viewer.openInventory(PurchasesGui.build(plugin, viewer, playerName,
                            history, pendList, renewables, knownFree, 0).getInventory());
                }));
                return;
            }
            plugin.syncFor(viewer, () -> {
                if (!viewer.isOnline()) return;
                int free = pendList.isEmpty() ? -1 : plugin.freeSlots(playerName);
                viewer.openInventory(PurchasesGui.build(plugin, viewer, playerName,
                        history, pendList, renewables, free, 0).getInventory());
            });
        });
    }

    private List<Delivery> fetchPendingList(String playerName) {
        KantoPayApi.Response pend = plugin.core.api.request(
                "GET", "/rewards/pending?player=" + KantoPayApi.enc(playerName), null);
        if (pend.code != 200) return Collections.emptyList();
        List<Delivery> pendList = new ArrayList<>();
        try {
            JsonObject pj = plugin.core.gson().fromJson(pend.body, JsonObject.class);
            if (pj != null && pj.has("deliveries") && pj.get("deliveries").isJsonArray()) {
                for (JsonElement el : pj.getAsJsonArray("deliveries")) {
                    if (!el.isJsonObject()) continue;
                    Delivery d = Delivery.parse(el.getAsJsonObject());
                    if (d != null) pendList.add(d);
                }
            }
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
        return pendList;
    }

    private void sendGiftUsage(CommandSender sender) {
        String tpl = plugin.text("gift-usage", "&cUsage: /buy gift <player> <product...>");
        if (tpl != null && !tpl.isEmpty()) {
            sender.sendMessage(Chat.color(tpl.replace("/buy", plugin.core.shop.displayBuyCommand())));
        }
    }

    private void sendGiftSelf(CommandSender sender) {
        String tpl = plugin.text("gift-self", "&eGifting yourself? Use &f/buy <product>&e instead.");
        if (tpl != null && !tpl.isEmpty()) {
            sender.sendMessage(Chat.color(tpl.replace("/buy", plugin.core.shop.displayBuyCommand())));
        }
    }

    private static boolean isGiftClearArg(String raw) {
        return "clear".equalsIgnoreCase(raw) || "cancel".equalsIgnoreCase(raw) || "off".equalsIgnoreCase(raw);
    }

    private void clearGiftMode(Player p) {
        plugin.core.shop.setGiftRecipient(p.getName(), null);
        p.sendMessage(Chat.color("&7Gift mode cleared - buying for yourself again."));
    }

    private void sendPendingTip(CommandSender to, String playerName) {
        if (!(to instanceof Player) || !to.getName().equalsIgnoreCase(playerName)) return;
        String tpl = plugin.text("pending-tip", "&7Run &f/buy claim &7to claim anything waiting.");
        if (tpl == null || tpl.isEmpty()) return;
        String line = tpl.replace("/buy", plugin.core.shop.displayBuyCommand());
        boolean bedrock = plugin.core.crossplay.isBedrock(to.getName(), ((Player) to).getUniqueId().toString());
        if (!bedrock) {
            try {
                SpigotLink.sendCommand((Player) to, line, "/kpbuy claim", "&aClick to claim pending rewards");
                return;
            } catch (Throwable ignored) {
            }
        }
        to.sendMessage(Chat.color(line));
    }

    private void printHistory(CommandSender to, String playerName, String body) {
        JsonObject json = plugin.core.gson().fromJson(body, JsonObject.class);
        JsonArray purchases = json != null && json.has("purchases") && json.get("purchases").isJsonArray()
                ? json.getAsJsonArray("purchases") : new JsonArray();
        plugin.send(to, "purchases-header", "&6=== Purchases for {player} ({count}) ===",
                "{player}", Chat.sanitize(playerName), "{count}", String.valueOf(purchases.size()));
        if (purchases.size() == 0) {
            plugin.send(to, "purchases-none", "&7No purchases found.");
            return;
        }
        int shown = 0;
        for (JsonElement el : purchases) {
            if (shown++ >= 20) {
                plugin.send(to, "purchases-more", "&7...and {count} more.",
                        "{count}", String.valueOf(purchases.size() - 20));
                break;
            }
            JsonObject p = el.getAsJsonObject();
            plugin.send(to, "purchases-item", "&e- {product} &7({amount}) &8{date}",
                    "{product}", Chat.sanitize(KantoPayApi.optString(p, "product", "?")),
                    "{amount}", Chat.sanitize(KantoPayApi.optString(p, "amount", "?")),
                    "{date}", Chat.sanitize(KantoPayApi.optString(p, "paid_at", "")));
        }
    }

    // Live delivery status of anything still queued for this player.
    private void printPending(CommandSender to, String playerName) {
        final List<Delivery> pendList = fetchPendingList(playerName);
        if (pendList.isEmpty() || !plugin.isEnabled()) return;
        if (plugin.requiresAsyncSlotCheck()) {
            plugin.checkSlots(playerName, knownFree -> plugin.sync(() -> {
                if (!plugin.isEnabled()) return;
                printStatus(to, pendList, knownFree);
                sendPendingTip(to, playerName);
            }));
            return;
        }
        // Status reads player presence/inventory -> compute on the main thread.
        plugin.sync(() -> {
            printStatus(to, pendList, -1);
            sendPendingTip(to, playerName);
        });
    }

    // One line per queued delivery and why it waits. Main thread only when knownFreeSlots < 0.
    private void printStatus(CommandSender to, List<Delivery> pendList, int knownFreeSlots) {
        plugin.send(to, "pending-header", "&6=== Pending deliveries ({count}) ===",
                "{count}", String.valueOf(pendList.size()));
        int shown = 0;
        for (Delivery d : pendList) {
            if (shown++ >= 10) {
                plugin.send(to, "pending-more", "&7...and {count} more.",
                        "{count}", String.valueOf(pendList.size() - 10));
                break;
            }
            plugin.send(to, "pending-item", "&e- {label} &7→ {status}",
                    "{label}", d.label(), "{status}", d.statusLine(plugin.core, knownFreeSlots));
        }
    }

    // /redeliver

    // Immediate player-scoped poll - the "I paid and got nothing" fix. Safe to spam
    // because delivery is exactly-once; rate-limited to protect the API.
    void redeliver(CommandSender to, String playerName) {
        long now = System.currentTimeMillis();
        if (redeliverCooldown.size() > 256) {
            redeliverCooldown.entrySet().removeIf(e -> now - e.getValue() > REDELIVER_COOLDOWN_MS);
        }
        String key = playerName.toLowerCase(Locale.ROOT);
        Long last = redeliverCooldown.get(key);
        if (last != null && now - last < REDELIVER_COOLDOWN_MS) {
            plugin.send(to, "redeliver-cooldown", "&7Please wait {seconds}s before trying again.",
                    "{seconds}", String.valueOf((REDELIVER_COOLDOWN_MS - (now - last)) / 1000 + 1));
            return;
        }
        redeliverCooldown.put(key, now);
        plugin.send(to, "redeliver-checking", "&7Checking for undelivered purchases...");
        plugin.async(() -> {
            final List<Delivery> rows = plugin.core.poller.poll(playerName);
            if (rows == null || rows.isEmpty()) {
                String reply = plugin.core.redeliverReply(rows, playerName);
                if (reply != null) plugin.sync(() -> to.sendMessage(Chat.color(reply)));
                return;
            }
            plugin.syncLater(() -> {
                List<Delivery> held = new ArrayList<>();
                for (Delivery d : rows) {
                    if (!plugin.core.acks.alreadyHandled(d.id)) held.add(d);
                }
                if (held.isEmpty()) return;
                if (plugin.requiresAsyncSlotCheck()) {
                    plugin.checkSlots(playerName, knownFree -> plugin.sync(() -> {
                        if (plugin.isEnabled()) printStatus(to, held, knownFree);
                    }));
                } else {
                    printStatus(to, held, -1);
                }
            }, (rows.size() + 9) / 10 + 2);
        });
    }

    // /kantopay test-delivery and status

    // Dispatches a command exactly like a real delivery (same gate + console dispatch) but
    // WITHOUT touching the API or the ack/dedupe state - so an operator can tell "API
    // broken" from "give command broken". {player} IS substituted here, unlike a real
    // delivery: this string is typed by an admin who can already run any console command,
    // not supplied by the API.
    private void runTestDelivery(CommandSender sender, String testPlayer, String rawCommand) {
        String run = CommandSafety.stripSlashes(rawCommand.replace("{player}", testPlayer));
        if (run.isEmpty()) {
            plugin.send(sender, "testdelivery-empty", "&cEmpty command.");
            return;
        }
        final String finalRun = run;
        // The staff member could type this at the console themselves, but the point of the
        // test is "would a real delivery run it", and a real delivery would be refused.
        CommandSafety.Guard guard = CommandSafety.Guard.of(plugin.config());
        CommandSafety.Refusal refused = guard.check(finalRun);
        if (refused != null) {
            if (refused.kind.equals("unreadable")) {
                // No real command reaches this, so it has no line of its own in messages.yml.
                sender.sendMessage(Chat.color("&c" + refused.reason + ": " + finalRun));
            } else if (refused.kind.equals("admin-perm")) {
                plugin.send(sender, "testdelivery-admin-perm",
                        "&cBlocked: hands out admin permissions ({token}): {command}",
                        "{token}", refused.token, "{command}", finalRun);
            } else if (refused.kind.equals("blocked-group")) {
                plugin.send(sender, "testdelivery-blocked-group",
                        "&cBlocked: assigns blocked permission group ({token}): {command}",
                        "{token}", refused.token, "{command}", finalRun);
            } else if (refused.kind.equals("allowlist")) {
                plugin.send(sender, "testdelivery-not-allowed",
                        "&cNot in command-allowlist ({root}): {command} &7(add it to command-allowlist in config.yml)",
                        "{root}", refused.token, "{command}", finalRun);
            } else {
                plugin.send(sender, "testdelivery-blocked", "&cBlocked by command-denylist ({root}): {command}",
                        "{root}", refused.token, "{command}", finalRun);
            }
            return;
        }
        // The same can-it-run-here checks a real delivery gets, so a staff test never reports
        // "dispatched" for a command that ran nothing.
        String cannot = plugin.core.checkCannotRun(finalRun, guard);
        if (cannot == null && CommandSafety.isItemGive(finalRun)) {
            String target = finalRun.trim().split("\\s+")[4];
            if (!plugin.isOnline(target)) cannot = target + " is offline (a real delivery waits until they join)";
        }
        if (cannot != null) {
            plugin.send(sender, "testdelivery-cannot", "&cNot run: {reason}", "{reason}", cannot);
            return;
        }
        final String actor = sender.getName();
        plugin.sync(() -> {
            boolean ok;
            try {
                ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), finalRun);
            } catch (Throwable t) {
                // Recorded as well as reported: a staff-run command that changed the world
                // should never be missing from the trail just because it threw.
                plugin.core.audit.recordStaffTest(actor, testPlayer, finalRun, false,
                        t.getClass().getSimpleName() + ": " + t.getMessage());
                plugin.send(sender, "testdelivery-threw", "&cTest command threw: {error}",
                        "{error}", String.valueOf(t.getMessage()));
                return;
            }
            plugin.core.audit.recordStaffTest(actor, testPlayer, finalRun, true, null);
            // Console too: the command's own output does not say who ran it or for whom.
            plugin.getLogger().info("[STAFF TEST] " + actor + " ran '" + finalRun + "' for " + testPlayer);
            plugin.notifyStaff(plugin.text("staff-test-delivery",
                    "&8[&6KantoPay&8] &e[STAFF TEST] &f{actor} &7ran &f{command} &7for &f{player}")
                    .replace("{actor}", actor).replace("{command}", finalRun).replace("{player}", testPlayer));
            plugin.send(sender, "testdelivery-ok", "&aTest delivery dispatched &7(returned {result}): &f{command}",
                    "{result}", String.valueOf(ok), "{command}", finalRun);
        });
    }

    // One renderer for every platform (KantoPayCore.statusLines), so the Paper, proxy and mod
    // status reports cannot drift apart.
    private void sendStatus(CommandSender sender) {
        boolean includeSensitive = sender.hasPermission("kantopay.admin");
        for (String line : plugin.core.statusLines("server", includeSensitive)) sender.sendMessage(Chat.color(line));
    }
}
