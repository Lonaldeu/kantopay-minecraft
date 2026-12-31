package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bukkit adapter over {@link ShopEngine}: opens chest GUIs ({@link MenuGui}, {@link VariantMenu}),
 * renders clickable product lists and payment links, shows virtual QR Ph maps ({@link QrMapSpigot}),
 * and dispatches menu-button console commands safely.
 */
final class ShopService {

    private static final long ACTION_COOLDOWN_MS = 3_000L;

    private final KantoPayPlugin plugin;
    private final Map<String, Long> actionCooldown = new ConcurrentHashMap<>();

    ShopService(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    void forgetPlayer(String playerName) {
        if (playerName != null) {
            actionCooldown.remove(playerName.toLowerCase(Locale.ROOT));
        }
    }

    void clearCooldowns() {
        actionCooldown.clear();
    }

    boolean checkActionCooldown(Player player) {
        if (player == null) return true;
        long now = System.currentTimeMillis();
        if (actionCooldown.size() > 256) {
            actionCooldown.entrySet().removeIf(e -> now - e.getValue() > ACTION_COOLDOWN_MS);
        }
        String key = player.getName().toLowerCase(Locale.ROOT);
        Long last = actionCooldown.get(key);
        if (last != null && now - last < ACTION_COOLDOWN_MS) {
            plugin.send(player, "action-cooldown", "&7Please wait {seconds}s before trying again.",
                    "{seconds}", String.valueOf((ACTION_COOLDOWN_MS - (now - last)) / 1000 + 1));
            return false;
        }
        actionCooldown.put(key, now);
        return true;
    }

    List<ShopData.Menu> menus() {
        return plugin.core.shop.menus();
    }

    Map<String, ShopData.CatalogProduct> catalog() {
        return plugin.core.shop.catalog();
    }

    void refresh() {
        plugin.core.shop.refresh();
    }

    void refreshSoon() {
        plugin.core.shop.refreshSoon();
    }

    ShopData.Menu findByCommand(String command) {
        return plugin.core.shop.findByCommand(command);
    }

    static ShopData.Menu mainMenu(List<ShopData.Menu> menus) {
        return ShopData.mainMenu(menus);
    }

    ShopData.Menu findById(String id) {
        return plugin.core.shop.findById(id);
    }

    List<ShopData.CatalogProduct> findProducts(String query) {
        return plugin.core.shop.findProducts(query);
    }

    static String priceOf(ShopData.CatalogProduct p) {
        return ShopEngine.priceOf(p);
    }

    void listProducts(CommandSender to) {
        Map<String, ShopData.CatalogProduct> cat = catalog();
        plugin.send(to, "products-header", "&6=== Products ({count}) ===",
                "{count}", String.valueOf(cat.size()));
        if (cat.isEmpty()) {
            if (plugin.core.connected) {
                plugin.send(to, "products-none",
                        "&7Connected to {store}, but it has no active products.", "{store}", plugin.core.storeName);
            } else {
                plugin.send(to, "products-offline",
                        "&7The store is currently offline. Please try again shortly.");
            }
            return;
        }
        boolean clickable = to instanceof Player
                && !plugin.core.crossplay.isBedrock(to.getName(), ((Player) to).getUniqueId().toString());
        String buyCmd = plugin.core.shop.displayBuyCommand();
        for (ShopData.CatalogProduct p : cat.values()) {
            String rawName = p.name == null ? "?" : p.name;
            String itemTpl = plugin.text("products-item", "&e- {name} &7[{category}] &f{price} &8- /buy {name}")
                    .replace("/buy", buyCmd);
            if (itemTpl != null && !itemTpl.isEmpty()) {
                String line = Chat.fmt(itemTpl,
                        "{name}", Chat.sanitize(rawName),
                        "{category}", Chat.sanitize(p.category == null ? "-" : p.category),
                        "{price}", priceOf(p));
                if (clickable && p.name != null && !p.name.isEmpty()) {
                    try {
                        SpigotLink.sendCommand((Player) to, line, buyCmd + " " + p.name,
                                "&aClick to buy &f" + Chat.sanitize(rawName));
                    } catch (Throwable ignored) {
                        to.sendMessage(Chat.color(line));
                    }
                } else {
                    to.sendMessage(Chat.color(line));
                }
            }
            for (ShopData.Variant v : p.variants) {
                plugin.send(to, "products-variant", "&8    · {name} &7{price}",
                        "{name}", Chat.sanitize(v.name == null ? "?" : v.name),
                        "{price}", v.effectiveAmount != null ? v.effectiveAmount : String.valueOf(v.amount));
            }
        }
    }

    void openMenu(Player player, ShopData.Menu menu) {
        if (plugin.core.stats.player(player.getName()) == null && plugin.core.shop.needsJoinPlayerStats()) {
            plugin.core.stats.warmPlayerAsync(player.getName());
        }
        if (BedrockForms.openMenu(plugin.core, player.getName(), player.getUniqueId().toString(),
                menu, catalog(), menuActions(player, menu),
                player.hasPermission("kantopay.buy"),
                player.hasPermission("kantopay.cart"),
                player.hasPermission("kantopay.gift"))) {
            return;
        }
        MenuGui gui = MenuGui.build(plugin, menu, catalog(), player);
        player.openInventory(gui.getInventory());
    }

    void openVariantMenu(Player player, ShopData.CatalogProduct product, String parentMenuId) {
        ShopData.Menu parent = parentMenuId != null ? findById(parentMenuId) : null;
        if (BedrockForms.openVariants(plugin.core, player.getName(), player.getUniqueId().toString(),
                product, parent, menuActions(player, parent))) {
            return;
        }
        VariantMenu gui = VariantMenu.build(plugin, product, parentMenuId);
        player.openInventory(gui.getInventory());
    }

    private BedrockForms.MenuActions menuActions(final Player player, final ShopData.Menu currentMenu) {
        final java.util.UUID playerId = player.getUniqueId();
        final String parentId = currentMenu != null ? currentMenu.id : null;
        return new BedrockForms.MenuActions() {
            @Override
            public void buyProduct(ShopData.CatalogProduct cp, String variantId) {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) return;
                plugin.syncFor(online, () -> {
                    if (!online.isOnline()) return;
                    if (!online.hasPermission("kantopay.buy")) {
                        plugin.send(online, "no-permission", "&cYou don't have permission.");
                        return;
                    }
                    if (variantId == null && !cp.variants.isEmpty()) {
                        openVariantMenu(online, cp, parentId);
                    } else {
                        startPurchase(online, cp.id, variantId);
                    }
                });
            }

            @Override
            public void openMenu(ShopData.Menu menu) {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) return;
                plugin.syncFor(online, () -> {
                    if (!online.isOnline()) return;
                    if (!online.hasPermission("kantopay.buy")) {
                        plugin.send(online, "no-permission", "&cYou don't have permission.");
                        return;
                    }
                    ShopService.this.openMenu(online, menu);
                });
            }

            @Override
            public void runAction(String action) {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) return;
                plugin.syncFor(online, () -> {
                    if (online.isOnline()) plugin.runSlotAction(online, action);
                });
            }

            @Override
            public void runCommands(List<String> commands) {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) return;
                if (!online.hasPermission("kantopay.buy")) {
                    plugin.send(online, "no-permission", "&cYou don't have permission.");
                    return;
                }
                runMenuCommands(online, commands);
            }

            @Override
            public void reopenMenu(ShopData.Menu menu) {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) return;
                plugin.syncFor(online, () -> {
                    if (online.isOnline()) ShopService.this.openMenu(online, menu);
                });
            }
        };
    }

    void listMenus(CommandSender sender) {
        List<ShopData.Menu> ms = menus();
        Map<String, ShopData.CatalogProduct> cat = catalog();
        plugin.send(sender, "menus-header", "&6=== Menus fetched: {count} &7(catalog: {products} product(s)) ===",
                "{count}", String.valueOf(ms.size()), "{products}", String.valueOf(cat.size()));
        if (ms.isEmpty()) {
            if (plugin.core.connected) {
                plugin.send(sender, "menus-none-built",
                        "&7Connected to {store}, but no menus are defined. Build one in the dashboard: it shows "
                                + "in-game within 5 minutes, or run /kantopay reload now.",
                        "{store}", plugin.core.storeName);
            } else {
                plugin.send(sender, "menus-empty",
                        "&7Nothing cached - not connected to the API. See &f/kantopay status&7 for why.");
            }
            return;
        }
        String noCmd = plugin.text("menus-no-command", "&c(none - set a command in the dashboard)");
        String buyCmd = plugin.core.shop.displayBuyCommand();
        boolean clickable = sender instanceof Player
                && !plugin.core.crossplay.isBedrock(sender.getName(), ((Player) sender).getUniqueId().toString());
        for (ShopData.Menu m : ms) {
            String cmd;
            if (m.isMain) {
                if (m.command != null && !m.command.isEmpty() && m.topCommand
                        && plugin.dynamicCommands.isRegistered(m.command)
                        && !("/" + m.command).equalsIgnoreCase(buyCmd)) {
                    cmd = "&a" + buyCmd + " &8(or /" + m.command + ")";
                } else {
                    cmd = "&a" + buyCmd;
                }
            } else if (m.command == null || m.command.isEmpty()) {
                cmd = noCmd;
            } else if (m.topCommand && plugin.dynamicCommands.isRegistered(m.command)) {
                cmd = "&a/" + m.command;
            } else {
                cmd = "&a" + buyCmd + " " + m.command;
            }
            String displayName = (m.isMain ? "&b[MAIN] &e" : "") + (m.name == null ? "?" : m.name);
            String tpl = plugin.text("menus-item", "&e- {name} &7| cmd: {command} &7| rows: {rows} | items: {items}");
            if (tpl == null || tpl.isEmpty()) continue;
            String line = Chat.fmt(tpl,
                    "{name}", displayName,
                    "{command}", cmd,
                    "{rows}", String.valueOf(m.rows),
                    "{items}", String.valueOf(m.layout.size()));
            if (clickable && (m.isMain || (m.command != null && !m.command.isEmpty()))) {
                String previewCmd = m.isMain ? "/kpbuy" : "/kpbuy menu " + m.command;
                try {
                    SpigotLink.sendCommand((Player) sender, line, previewCmd, "&aClick to preview this menu");
                    continue;
                } catch (Throwable ignored) {
                }
            }
            sender.sendMessage(Chat.color(line));
        }
    }

    void runMenuCommands(Player player, List<String> commands) {
        if (!checkActionCooldown(player)) return;
        final CommandSafety.Guard guard = CommandSafety.Guard.of(plugin.config());
        final List<String> toRun = new ArrayList<>(commands);
        final String name = CommandSafety.cleanPlayerName(player.getName());
        plugin.sync(() -> {
            for (String raw : toRun) {
                if (raw == null) continue;
                String substituted = raw.replace("%player%", name).replace("{player}", name);
                String run = CommandSafety.stripSlashes(substituted);
                if (run.isEmpty()) continue;
                CommandSafety.Refusal refused = guard.check(run);
                if (refused != null) {
                    plugin.getLogger().severe("BLOCKED menu-button command from " + name + ": '" + run
                            + "' (" + refused.reason + "). " + refused.fix);
                    continue;
                }
                try {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), run);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Menu-button command threw: " + t.getMessage());
                }
                plugin.core.audit.recordItemOp(name, "MENU-CMD", "menu", run, null);
                plugin.core.ranCommand(run);
            }
        });
    }

    // Buy: POST /payments/from-product

    void startPurchase(Player player, String productId, String variantId) {
        startGiftPurchase(player, null, productId, variantId, false);
    }

    void startGiftPurchase(Player buyer, String recipient, String productId) {
        startGiftPurchase(buyer, recipient, productId, null, false);
    }

    void renew(Player player, String optionalQuery) {
        plugin.core.shop.resolveRenewal(player.getName(), optionalQuery, (prod, err) ->
                plugin.syncFor(player, () -> {
                    if (!player.isOnline()) return;
                    if (err != null) {
                        if (!err.isEmpty()) player.sendMessage(Chat.color(err));
                        return;
                    }
                    if (prod == null) return;
                    plugin.send(player, "renew-starting", "&7Renewing &f{product}&7...",
                            "{product}", Chat.sanitize(prod.name == null ? "package" : prod.name));
                    if (!prod.variants.isEmpty()) {
                        openVariantMenu(player, prod, null);
                    } else {
                        startPurchase(player, prod.id, null);
                    }
                }));
    }

    void startGiftPurchase(Player buyer, String recipient, String productId, String variantId, boolean confirmed) {
        final String name = buyer.getName();
        final String uuid = buyer.getUniqueId().toString();
        ShopData.CatalogProduct cp = productId == null ? null : catalog().get(productId);
        if (cp != null && !cp.checkoutInputs.isEmpty()) {
            if (BedrockForms.openCheckoutInputs(plugin.core, name, uuid, cp, variables ->
                    plugin.syncFor(buyer, () -> {
                        if (buyer.isOnline()) {
                            submitPurchase(buyer, recipient, productId, variantId, confirmed, variables);
                        }
                    }))) {
                return;
            }
            JavaInputFlow.Session sess = plugin.core.inputFlow.startCheckoutInputs(name, cp, variables ->
                    plugin.syncFor(buyer, () -> {
                        if (buyer.isOnline()) {
                            submitPurchase(buyer, recipient, productId, variantId, confirmed, variables);
                        }
                    }));
            if (sess != null) {
                sendInputPrompt(buyer, sess);
                return;
            }
        }
        submitPurchase(buyer, recipient, productId, variantId, confirmed, null);
    }

    void startCodePrompt(Player buyer) {
        if (buyer == null) return;
        final String name = buyer.getName();
        JavaInputFlow.Session sess = plugin.core.inputFlow.startCodePrompt(name, "promo", code ->
                plugin.core.shop.applyPromoCode(name, code, (ok, err) ->
                        plugin.syncFor(buyer, () -> {
                            if (!buyer.isOnline()) return;
                            String msg = ok != null ? ok : err;
                            if (msg != null && !msg.isEmpty()) buyer.sendMessage(Chat.color(msg));
                            sendReturnToCartIfNonEmpty(buyer);
                        })));
        if (sess != null) {
            plugin.send(buyer, "input-code-prompt", "&eType a promo or creator code in chat &7(or type &fcancel&7):");
            try {
                SpigotLink.sendCommand(buyer, "&c[Cancel]", "/kpbuy input cancel", "&7Cancel code entry");
            } catch (Throwable ignored) {
            }
        }
    }

    void startGiftCardPrompt(Player buyer) {
        if (buyer == null) return;
        final String name = buyer.getName();
        JavaInputFlow.Session sess = plugin.core.inputFlow.startCodePrompt(name, "giftcard", code ->
                plugin.core.shop.applyGiftCard(name, code, (ok, err) ->
                        plugin.syncFor(buyer, () -> {
                            if (!buyer.isOnline()) return;
                            String msg = ok != null ? ok : err;
                            if (msg != null && !msg.isEmpty()) buyer.sendMessage(Chat.color(msg));
                            sendReturnToCartIfNonEmpty(buyer);
                        })));
        if (sess != null) {
            buyer.sendMessage(Chat.color("&bType a gift card code in chat &7(or type &fcancel&7):"));
            try {
                SpigotLink.sendCommand(buyer, "&c[Cancel]", "/kpbuy input cancel", "&7Cancel gift card entry");
            } catch (Throwable ignored) {
            }
        }
    }

    void startGiftRecipientPrompt(Player buyer, GiftPickerGui.Mode mode) {
        if (buyer == null) return;
        final String name = buyer.getName();
        JavaInputFlow.Session sess = plugin.core.inputFlow.startCodePrompt(name, "gift_recipient", target ->
                plugin.syncFor(buyer, () -> {
                    if (!buyer.isOnline()) return;
                    String clean = target == null ? "" : target.trim();
                    if (clean.isEmpty()) {
                        buyer.sendMessage(Chat.color("&cPlayer name cannot be empty."));
                        return;
                    }
                    if (clean.equalsIgnoreCase(name)) {
                        String selfMsg = plugin.text("gift-self", "&eGifting yourself? Use &f/buy <product>&e instead.")
                                .replace("/buy", plugin.core.shop.displayBuyCommand());
                        buyer.sendMessage(Chat.color(selfMsg));
                        return;
                    }
                    selectGiftRecipient(buyer, clean, mode);
                }));
        if (sess != null) {
            buyer.sendMessage(Chat.color("&dType the player's exact username to gift &7(or type &fcancel&7):"));
            try {
                SpigotLink.sendCommand(buyer, "&c[Cancel]", "/kpbuy input cancel", "&7Cancel gift target entry");
            } catch (Throwable ignored) {
            }
        }
    }

    void openGiftPicker(Player player, GiftPickerGui.Mode mode, int page) {
        if (player == null) return;
        String uuid = player.getUniqueId().toString();
        if (BedrockForms.isBedrockFormPlayer(plugin.core, uuid)) {
            List<String> onlineOthers = new ArrayList<>();
            for (Player other : Bukkit.getOnlinePlayers()) {
                if (!other.getName().equalsIgnoreCase(player.getName())) {
                    onlineOthers.add(other.getName());
                }
            }
            java.util.Collections.sort(onlineOthers, String.CASE_INSENSITIVE_ORDER);
            boolean opened = BedrockForms.openGiftPicker(plugin.core, player.getName(), uuid, onlineOthers,
                    target -> plugin.syncFor(player, () -> {
                        if (player.isOnline()) selectGiftRecipient(player, target, mode);
                    }),
                    () -> plugin.syncFor(player, () -> {
                        if (!player.isOnline()) return;
                        plugin.core.shop.setGiftRecipient(player.getName(), null);
                        player.sendMessage(Chat.color("&7Gift mode cleared - buying for yourself again."));
                        if (mode == GiftPickerGui.Mode.CART) openCart(player);
                        else {
                            ShopData.Menu main = mainMenu(menus());
                            if (main != null) openMenu(player, main);
                        }
                    }),
                    () -> plugin.syncFor(player, () -> {
                        if (!player.isOnline()) return;
                        if (mode == GiftPickerGui.Mode.CART) openCart(player);
                        else {
                            ShopData.Menu main = mainMenu(menus());
                            if (main != null) openMenu(player, main);
                        }
                    }));
            if (opened) return;
        }
        GiftPickerGui gui = GiftPickerGui.build(plugin, player, mode, page);
        player.openInventory(gui.getInventory());
    }

    void startStaffLookupPrompt(Player staff) {
        if (staff == null) return;
        final String name = staff.getName();
        JavaInputFlow.Session sess = plugin.core.inputFlow.startCodePrompt(name, "staff_lookup", target ->
                plugin.syncFor(staff, () -> {
                    if (!staff.isOnline()) return;
                    String clean = target == null ? "" : target.trim();
                    if (clean.isEmpty()) {
                        staff.sendMessage(Chat.color("&cPlayer name cannot be empty."));
                        return;
                    }
                    plugin.commands.showPurchases(staff, clean);
                }));
        if (sess != null) {
            staff.sendMessage(Chat.color("&bType a player's username to inspect &7(or type &fcancel&7):"));
            try {
                SpigotLink.sendCommand(staff, "&c[Cancel]", "/kpbuy input cancel", "&7Cancel player lookup");
            } catch (Throwable ignored) {
            }
        }
    }

    void openTop(Player player) {
        if (player == null) return;
        if (!checkActionCooldown(player)) return;
        boolean stale = plugin.core.stats.top().isEmpty()
                || System.currentTimeMillis() - plugin.core.stats.serverFetchedAt() > 60_000L;
        if (stale && plugin.core.isConnected() && !plugin.core.testMode) {
            player.sendMessage(Chat.color("&7Loading leaderboard..."));
            plugin.core.stats.fetchServerWideAsync(() -> plugin.syncFor(player, () -> {
                if (player.isOnline()) showTopNow(player);
            }));
            return;
        }
        showTopNow(player);
    }

    void showTopNow(Player player) {
        String uuid = player.getUniqueId().toString();
        if (BedrockForms.openTop(plugin.core, player.getName(), uuid, TopGui.formatBedrockSummary(plugin),
                () -> plugin.syncFor(player, () -> {
                    if (!player.isOnline()) return;
                    ShopData.Menu main = mainMenu(menus());
                    if (main != null) openMenu(player, main);
                    else listProducts(player);
                }))) {
            return;
        }
        player.openInventory(TopGui.build(plugin, player).getInventory());
    }

    void selectGiftRecipient(Player buyer, String recipient, GiftPickerGui.Mode mode) {
        if (buyer == null || recipient == null || recipient.trim().isEmpty()) return;
        String clean = recipient.trim();
        plugin.core.shop.setGiftRecipient(buyer.getName(), clean);
        boolean bedrock = plugin.core.crossplay.isBedrock(buyer.getName(), buyer.getUniqueId().toString());
        String notice = "&dGift mode: &7Buying for &f" + Chat.sanitize(clean) + "&7.";
        if (!bedrock) {
            try {
                SpigotLink.sendCommand(buyer, notice + " &c[Cancel]", "/kpbuy gift clear",
                        "&7Switch back to buying for yourself");
            } catch (Throwable ignored) {
                buyer.sendMessage(Chat.color(notice));
            }
        } else {
            buyer.sendMessage(Chat.color(notice));
        }
        if (mode == GiftPickerGui.Mode.CART) {
            openCart(buyer);
        } else {
            ShopData.Menu main = mainMenu(menus());
            if (main != null) openMenu(buyer, main);
            else listProducts(buyer);
        }
    }

    private void sendReturnToCartIfNonEmpty(Player buyer) {
        if (plugin.core.shop.cartCount(buyer.getName()) <= 0) return;
        if (plugin.core.crossplay.isBedrock(buyer.getName(), buyer.getUniqueId().toString())) return;
        try {
            SpigotLink.sendCommand(buyer, "&e▶ [Open Cart]", "/kpbuy cart", "&aReturn to your shopping cart");
        } catch (Throwable ignored) {
        }
    }

    void handleInputReply(Player player, String rawAnswer) {
        if (player == null) return;
        JavaInputFlow.StepResult res = plugin.core.inputFlow.submit(player.getName(), rawAnswer);
        if (!res.handled) return;
        if (res.cancelled) {
            plugin.send(player, "input-cancelled", "&7Input cancelled.");
            return;
        }
        if (res.error != null) {
            player.sendMessage(Chat.color(res.error));
            if (res.nextSession != null) sendInputPrompt(player, res.nextSession);
            return;
        }
        if (!res.completed && res.nextSession != null) {
            sendInputPrompt(player, res.nextSession);
        }
    }

    private void sendInputPrompt(Player player, JavaInputFlow.Session sess) {
        ShopData.CheckoutInput ci = sess.currentInput();
        if (ci == null) return;
        String label = (ci.label != null && !ci.label.isEmpty()) ? ci.label : ci.key;
        String t = ci.type == null ? "text" : ci.type.trim().toLowerCase(Locale.ROOT);
        plugin.send(player, "input-step-prompt",
                "&e[{index}/{total}] &f{label}&7{req} &8(type answer or &fcancel&8):",
                "{index}", String.valueOf(sess.index + 1),
                "{total}", String.valueOf(sess.inputs.size()),
                "{label}", Chat.sanitize(label),
                "{req}", ci.required ? " *" : " (optional, type skip)");

        if ("select".equals(t) && !ci.options.isEmpty()) {
            for (String opt : ci.options) {
                if (opt == null || opt.isEmpty()) continue;
                try {
                    SpigotLink.sendCommand(player, "&b  [" + Chat.sanitize(opt) + "]",
                            "/kpbuy input " + opt, "&aClick to select " + Chat.sanitize(opt));
                } catch (Throwable ignored) {
                    player.sendMessage(Chat.color("&b  - " + Chat.sanitize(opt)));
                }
            }
        } else if ("boolean".equals(t) || "checkbox".equals(t) || "bool".equals(t)) {
            try {
                SpigotLink.sendCommand(player, "&a  [Yes]", "/kpbuy input true", "&aSelect Yes");
                SpigotLink.sendCommand(player, "&c  [No]", "/kpbuy input false", "&cSelect No");
            } catch (Throwable ignored) {
            }
        }
        try {
            SpigotLink.sendCommand(player, "&7  [Cancel]", "/kpbuy input cancel", "&7Abort checkout");
        } catch (Throwable ignored) {
        }
    }

    void addToCart(Player player, ShopData.CatalogProduct cp, String variantId) {
        if (player == null || cp == null) return;
        if (cp.soldOut || !cp.openNow || cp.hasRequiredInputsWithoutDefault()) {
            startPurchase(player, cp.id, variantId);
            return;
        }
        if (plugin.core.shop.addToCart(player.getName(), cp.id, variantId)) {
            int cnt = plugin.core.shop.cartCount(player.getName());
            String msg = Chat.fmt(plugin.text("cart-added", "&aAdded &f{product}&a to cart ({count} total)."),
                    "{product}", Chat.sanitize(cp.name == null ? cp.id : cp.name),
                    "{count}", String.valueOf(cnt));
            try {
                SpigotLink.sendCommand(player, msg + " &e[Open Cart]", "/kpbuy cart", "&aOpen your shopping cart");
            } catch (Throwable ignored) {
                player.sendMessage(Chat.color(msg));
            }
        }
    }

    void openCart(Player player) {
        if (player == null) return;
        final java.util.UUID playerId = player.getUniqueId();
        String uuid = playerId.toString();
        boolean opened = BedrockForms.openCart(plugin.core, player.getName(), uuid,
                () -> {
                    Player online = Bukkit.getPlayer(playerId);
                    if (online == null || !online.isOnline()) return;
                    plugin.syncFor(online, () -> {
                        if (!online.isOnline()) return;
                        if (!online.hasPermission("kantopay.buy")) {
                            plugin.send(online, "no-permission", "&cYou don't have permission.");
                            return;
                        }
                        checkoutCart(online);
                    });
                },
                () -> {
                    Player online = Bukkit.getPlayer(playerId);
                    if (online == null || !online.isOnline()) return;
                    plugin.syncFor(online, () -> {
                        if (!online.isOnline() || !online.hasPermission("kantopay.buy")) return;
                        ShopData.Menu main = mainMenu(menus());
                        if (main != null) openMenu(online, main);
                        else listProducts(online);
                    });
                },
                () -> {
                    Player online = Bukkit.getPlayer(playerId);
                    if (online == null || !online.isOnline()) return;
                    plugin.syncFor(online, () -> {
                        if (!online.isOnline()) return;
                        if (!online.hasPermission("kantopay.gift")) {
                            plugin.send(online, "no-permission", "&cYou don't have permission.");
                            return;
                        }
                        openGiftPicker(online, GiftPickerGui.Mode.CART, 0);
                    });
                },
                player.hasPermission("kantopay.buy"),
                player.hasPermission("kantopay.gift"));
        if (opened) return;
        CartGui gui = CartGui.build(plugin, player);
        player.openInventory(gui.getInventory());
    }

    void checkoutCart(Player player) {
        if (player == null) return;
        final String name = player.getName();
        plugin.send(player, "buy-preparing", "&7Preparing your checkout...");
        plugin.core.shop.checkoutCart(name, (result, err) ->
                plugin.syncFor(player, () -> {
                    if (!player.isOnline()) return;
                    if (err != null) {
                        if (!err.isEmpty()) player.sendMessage(Chat.color(err));
                        return;
                    }
                    showCheckout(player, result, null);
                }));
    }

    private void submitPurchase(Player buyer, String recipient, String productId, String variantId,
                                boolean confirmed, Map<String, String> variables) {
        final String name = buyer.getName();
        plugin.send(buyer, "buy-preparing", "&7Preparing your checkout...");
        plugin.core.shop.startPurchase(name, recipient, productId, variantId, confirmed, variables, (result, err) ->
                plugin.syncFor(buyer, () -> {
                    if (!buyer.isOnline()) return;
                    if (err != null) {
                        if (!err.isEmpty()) buyer.sendMessage(Chat.color(err));
                        return;
                    }
                    showCheckout(buyer, result, variables);
                }));
    }

    private void showCheckout(Player player, ShopData.CheckoutResult res, Map<String, String> variables) {
        if (res.needsRecipientConfirm) {
            String rec = Chat.sanitize(res.giftRecipient == null ? "" : res.giftRecipient);
            String prodName = res.productName != null ? res.productName : res.productId;
            String prod = Chat.sanitize(prodName == null ? "product" : prodName);
            if (BedrockForms.openGiftConfirm(plugin.core, player.getName(), player.getUniqueId().toString(),
                    rec, prod, () -> plugin.syncFor(player, () -> {
                        if (player.isOnline()) {
                            submitPurchase(player, res.giftRecipient, res.productId, res.variantId, true, variables);
                        }
                    }))) {
                return;
            }
            String buyCmd = plugin.core.shop.displayBuyCommand();
            String line = Chat.fmt(plugin.text("gift-never-joined",
                            "&e{player} has never joined this server before. Make sure the spelling is exact, then confirm: &f/buy gift {player} {product} confirm")
                            .replace("/buy", buyCmd),
                    "{player}", rec, "{product}", prod);
            boolean bedrock = plugin.core.crossplay.isBedrock(player.getName(), player.getUniqueId().toString());
            if (!bedrock) {
                try {
                    SpigotLink.sendCommand(player, line,
                            "/kpbuy gift " + res.giftRecipient + " " + prod + " confirm",
                            "&aClick to confirm gifting to &f" + rec);
                    return;
                } catch (Throwable ignored) {
                }
            }
            player.sendMessage(Chat.color(line));
            return;
        }
        if (res.freeOrder) {
            try {
                CelebrationEffects.sound(player, "ENTITY_EXPERIENCE_ORB_PICKUP");
            } catch (Throwable ignored) {
            }
            plugin.send(player, "pay-free-complete",
                    "&a&lOrder complete! &7Covered by your coupon/gift card - delivering now.");
            return;
        }
        try {
            CelebrationEffects.sound(player, "ENTITY_EXPERIENCE_ORB_PICKUP");
        } catch (Throwable ignored) {
        }
        plugin.send(player, "pay-header", "&a&lComplete your purchase:");
        if (res.amount != null) {
            plugin.send(player, "pay-amount", "&7Amount: &f{amount}", "{amount}", Chat.sanitize(res.amount));
        }
        String linkLabel = plugin.text("pay-link", "&a&l▶ Click here to pay");
        if (linkLabel != null && !linkLabel.isEmpty()) {
            plugin.sendLink(player, linkLabel, res.payUrl);
        }
        String qrTemplate = plugin.text("pay-qr", "&7Or scan the QR: &f{url}");
        if (Chat.isHttpUrl(res.qrDataUri) && qrTemplate != null && !qrTemplate.isEmpty()) {
            player.sendMessage(Chat.color(qrTemplate).replace("{url}", res.qrDataUri));
        }
        plugin.send(player, "pay-footer", "&7Your reward is delivered automatically once payment is confirmed.");
        if (res.qrMapPixels != null) {
            plugin.qrMap.show(player, res.qrMapPixels, res.qrIsDirectPay, res.amount);
        }
        BedrockForms.openCheckoutSummary(plugin.core, player.getName(), player.getUniqueId().toString(), res);
    }

    void linkDiscord(Player player) {
        if (!checkActionCooldown(player)) return;
        final String name = player.getName();
        final String uuid = player.getUniqueId().toString();
        plugin.core.shop.linkPlayer(name, uuid, (res, err) -> {
            if (!player.isOnline()) return;
            if (err != null) {
                if (!err.isEmpty()) player.sendMessage(Chat.color(err));
                return;
            }
            if (res.discordUrl != null && !res.discordUrl.isEmpty()) {
                plugin.sendLink(player, plugin.text("link-label", "&b&l▶ Click here to link your Discord"), res.discordUrl);
            }
            if (res.storeUrl != null && !res.storeUrl.isEmpty()) {
                plugin.sendLink(player, plugin.text("link-store-label",
                        "&a&l▶ Or open the store with your name already filled in"), res.storeUrl);
            }
            plugin.send(player, "link-hint", "&7Personal to you and valid for 24 hours - do not share it.");
            plugin.send(player, "link-hint2", "&7Link once; every future purchase gives your role automatically.");
        });
    }

    void sendStoreLinkOnly(Player player) {
        if (!checkActionCooldown(player)) return;
        final String name = player.getName();
        final String uuid = player.getUniqueId().toString();
        plugin.core.shop.linkPlayer(name, uuid, (res, err) -> {
            if (!player.isOnline()) return;
            if (err != null) {
                if (!err.isEmpty()) player.sendMessage(Chat.color(err));
                return;
            }
            if (res.storeUrl != null && !res.storeUrl.isEmpty()) {
                plugin.sendLink(player, plugin.text("link-store-label",
                        "&a&l▶ Or open the store with your name already filled in"), res.storeUrl);
                plugin.send(player, "link-hint", "&7Personal to you and valid for 24 hours - do not share it.");
            } else {
                plugin.send(player, "link-store-only-error", "&cStore link is not available right now.");
            }
        });
    }
}
