package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Full modded-server shop experience shared by Fabric, NeoForge and Forge: interactive chest-menu
 * GUIs, variant chooser, clickable chat product list &amp; pay links, virtual packet-only QR Ph
 * maps, {@code /purchases} and {@code /redeliver}.
 */
final class ModShop {

    private static final int MAX_VARIANTS = 45;
    private static final int QR_MAP_ID = 2_000_000_420;
    private static final long QR_TIMEOUT_TICKS = 90L * 20L;
    private static final long QR_WATCH_TICKS = 10L;
    private static final long REDELIVER_COOLDOWN_MS = 10_000L;
    private static final long ACTION_COOLDOWN_MS = 3_000L;

    private static volatile Map<String, Item> itemIndex;

    private final ServerPlatform platform;
    private final Map<String, Long> redeliverCooldown = new ConcurrentHashMap<>();
    private final Map<String, Long> actionCooldown = new ConcurrentHashMap<>();
    private final Map<String, ActiveQr> activeQr = new ConcurrentHashMap<>();

    private static final class ActiveQr {
        final int slot;
        final UUID token = UUID.randomUUID();
        Platform.Task expiry;

        ActiveQr(int slot) {
            this.slot = slot;
        }
    }

    ModShop(ServerPlatform platform) {
        this.platform = platform;
    }

    boolean checkActionCooldown(CommandSourceStack to, String playerName) {
        if (playerName == null) return true;
        long now = System.currentTimeMillis();
        String key = playerName.toLowerCase(Locale.ROOT);
        Long last = actionCooldown.get(key);
        if (last != null && now - last < ACTION_COOLDOWN_MS) {
            sendLine(to, Chat.fmt(platform.core.text("action-cooldown", "&7Please wait {seconds}s before trying again."),
                    "{seconds}", String.valueOf((ACTION_COOLDOWN_MS - (now - last)) / 1000 + 1)));
            return false;
        }
        if (actionCooldown.size() > 256) {
            actionCooldown.entrySet().removeIf(e -> now - e.getValue() >= ACTION_COOLDOWN_MS);
        }
        actionCooldown.put(key, now);
        return true;
    }

    // Menus & Variant Chooser

    void openMenu(ServerPlayer player, ShopData.Menu menu) {
        if (player == null || menu == null) return;
        KantoPayCore core = platform.core;
        String viewerName = player.getScoreboardName();
        if (core.stats.player(viewerName) == null && core.shop.needsJoinPlayerStats()) {
            core.stats.warmPlayerAsync(viewerName);
        }
        CommandSourceStack src = player.createCommandSourceStack();
        if (BedrockForms.openMenu(core, viewerName, player.getUUID().toString(),
                menu, core.shop.catalog(), menuActions(viewerName, menu),
                ModPerms.has(src, "kantopay.buy", true),
                ModPerms.has(src, "kantopay.cart", true),
                ModPerms.has(src, "kantopay.gift", true))) {
            return;
        }
        int rows = Math.max(1, Math.min(6, menu.rows));
        int size = rows * 9;
        SimpleContainer container = new SimpleContainer(size);
        Map<Integer, ShopData.Slot> bySlot = new HashMap<>();
        Map<String, ShopData.CatalogProduct> catalog = core.shop.catalog();

        for (ShopData.Slot s : menu.layout) {
            if (s.slot < 0 || s.slot >= size) continue;
            container.setItem(s.slot, buildSlotItem(s, catalog, viewerName));
            bySlot.put(s.slot, s);
        }

        String rawTitle = ShopData.expandPlaceholders(core, viewerName, menu.name, null);
        Component title = ModText.legacy(RichText.toLegacy(rawTitle == null ? "" : rawTitle));

        ModGuiCompat.openLockedChest(player, rows, title, container, (slotId, rightClick) -> {
            ShopData.Slot entry = bySlot.get(slotId);
            if (entry == null) return;
            handleMenuClick(player, menu.id, entry, rightClick);
        });
    }

    void openVariantMenu(ServerPlayer player, ShopData.CatalogProduct product, String parentMenuId) {
        if (player == null || product == null) return;
        KantoPayCore core = platform.core;
        ShopData.Menu parent = parentMenuId != null ? core.shop.findById(parentMenuId) : null;
        if (BedrockForms.openVariants(core, player.getScoreboardName(), player.getUUID().toString(),
                product, parent, menuActions(player.getScoreboardName(), parent))) {
            return;
        }
        List<ShopData.Variant> variants = product.variants;
        int shown = Math.min(variants.size(), MAX_VARIANTS);
        int contentRows = Math.max(1, Math.min(5, (int) Math.ceil(shown / 9.0)));
        int rows = contentRows + 1;
        int size = rows * 9;
        SimpleContainer container = new SimpleContainer(size);
        Map<Integer, String> slotToVariant = new HashMap<>();

        for (int i = 0; i < shown; i++) {
            ShopData.Variant v = variants.get(i);
            container.setItem(i, buildVariantItem(product.icon, v));
            slotToVariant.put(i, v.id);
        }

        int backSlot = size - 5;
        ItemStack back = new ItemStack(Items.ARROW);
        ModGuiCompat.styleItem(back,
                ModText.itemLine(core.text("variant-back", "&7← Back"), ChatFormatting.GRAY),
                false, null, null, false, true, null);
        container.setItem(backSlot, back);

        String titleStr = Chat.fmt(
                core.text("variant-title", "&8Choose an option: &f{product}"),
                "{product}", RichText.literal(product.name == null ? "" : product.name));
        Component title = ModText.legacy(RichText.toLegacy(titleStr));

        ModGuiCompat.openLockedChest(player, rows, title, container, (slotId, rightClick) -> {
            if (slotId == backSlot) {
                platform.playSound(player, "UI_BUTTON_CLICK");
                platform.sync(() -> {
                    if (parent != null) openMenu(player, parent);
                    else player.closeContainer();
                });
                return;
            }
            String variantId = slotToVariant.get(slotId);
            if (variantId != null) {
                platform.playSound(player, "UI_BUTTON_CLICK");
                platform.sync(() -> {
                    if (rightClick) {
                        if (!ModPerms.has(player.createCommandSourceStack(), "kantopay.cart", true)) {
                            player.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission.")));
                            return;
                        }
                        player.closeContainer();
                        addToCart(player, product, variantId);
                    } else {
                        if (!ModPerms.has(player.createCommandSourceStack(), "kantopay.buy", true)) {
                            player.closeContainer();
                            player.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission.")));
                            return;
                        }
                        player.closeContainer();
                        startPurchase(player, product.id, variantId);
                    }
                });
            }
        });
    }

    private BedrockForms.MenuActions menuActions(final String playerName, final ShopData.Menu currentMenu) {
        return new BedrockForms.MenuActions() {
            @Override
            public void buyProduct(ShopData.CatalogProduct cp, String variantId) {
                platform.sync(() -> {
                    ServerPlayer live = platform.player(playerName);
                    if (live == null) return;
                    if (!ModPerms.has(live.createCommandSourceStack(), "kantopay.buy", true)) {
                        live.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                        return;
                    }
                    if (variantId == null && !cp.variants.isEmpty()) {
                        openVariantMenu(live, cp, currentMenu != null ? currentMenu.id : null);
                    } else {
                        startPurchase(live, cp.id, variantId);
                    }
                });
            }

            @Override
            public void openMenu(ShopData.Menu menu) {
                platform.sync(() -> {
                    ServerPlayer live = platform.player(playerName);
                    if (live != null) ModShop.this.openMenu(live, menu);
                });
            }

            @Override
            public void runAction(String action) {
                platform.sync(() -> {
                    ServerPlayer live = platform.player(playerName);
                    if (live != null) runSlotAction(live, action);
                });
            }

            @Override
            public void runCommands(List<String> commands) {
                platform.sync(() -> {
                    ServerPlayer live = platform.player(playerName);
                    if (live == null) return;
                    if (!ModPerms.has(live.createCommandSourceStack(), "kantopay.buy", true)) {
                        live.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                        return;
                    }
                    runMenuCommands(live, commands);
                });
            }

            @Override
            public void reopenMenu(ShopData.Menu menu) {
                platform.sync(() -> {
                    ServerPlayer live = platform.player(playerName);
                    if (live != null) ModShop.this.openMenu(live, menu);
                });
            }
        };
    }

    private void handleMenuClick(ServerPlayer p, String parentMenuId, ShopData.Slot entry, boolean rightClick) {
        KantoPayCore core = platform.core;
        CommandSourceStack src = p.createCommandSourceStack();
        if ("product".equals(entry.type) && entry.productId != null) {
            platform.playSound(p, "UI_BUTTON_CLICK");
            if (rightClick) {
                if (!ModPerms.has(src, "kantopay.cart", true)) {
                    platform.sync(() -> p.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission."))));
                    return;
                }
                ShopData.CatalogProduct cp = core.shop.catalog().get(entry.productId);
                if (cp == null) return;
                if (!cp.variants.isEmpty()) {
                    platform.sync(() -> openVariantMenu(p, cp, parentMenuId));
                } else {
                    platform.sync(() -> {
                        p.closeContainer();
                        addToCart(p, cp, null);
                    });
                }
                return;
            }
            if (!ModPerms.has(src, "kantopay.buy", true)) {
                platform.sync(() -> {
                    p.closeContainer();
                    p.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission.")));
                });
                return;
            }
            ShopData.CatalogProduct cp = core.shop.catalog().get(entry.productId);
            if (cp != null && !cp.variants.isEmpty()) {
                platform.sync(() -> openVariantMenu(p, cp, parentMenuId));
            } else {
                platform.sync(() -> {
                    p.closeContainer();
                    startPurchase(p, entry.productId, null);
                });
            }
        } else if ("menu".equals(entry.type) && entry.menuId != null) {
            platform.playSound(p, "UI_BUTTON_CLICK");
            if (!ModPerms.has(src, "kantopay.buy", true)) {
                platform.sync(() -> {
                    p.closeContainer();
                    p.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission.")));
                });
                return;
            }
            ShopData.Menu target = core.shop.findById(entry.menuId);
            platform.sync(() -> {
                if (target != null) {
                    openMenu(p, target);
                } else {
                    p.closeContainer();
                    p.sendSystemMessage(ModText.of(core.text("menu-not-found", "&cThat menu is unavailable.")));
                }
            });
        } else if ("item".equals(entry.type)) {
            boolean acted = runSlotAction(p, entry.action);
            if (entry.commands != null && !entry.commands.isEmpty()) {
                if (!ModPerms.has(src, "kantopay.buy", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return;
                }
                if (!acted) {
                    platform.playSound(p, "UI_BUTTON_CLICK");
                    platform.sync(p::closeContainer);
                }
                runMenuCommands(p, entry.commands);
            }
        }
    }

    private boolean runSlotAction(ServerPlayer p, String action) {
        if (action == null || action.trim().isEmpty()) return false;
        String act = action.trim().toLowerCase(Locale.ROOT);
        CommandSourceStack src = p.createCommandSourceStack();
        switch (act) {
            case "close":
                platform.playSound(p, "UI_BUTTON_CLICK");
                platform.sync(p::closeContainer);
                return true;
            case "discord_link":
                platform.playSound(p, "UI_BUTTON_CLICK");
                if (!ModPerms.has(src, "kantopay.link", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return true;
                }
                platform.sync(() -> {
                    p.closeContainer();
                    linkDiscord(p.createCommandSourceStack(), p);
                });
                return true;
            case "store_link":
                platform.playSound(p, "UI_BUTTON_CLICK");
                if (!ModPerms.has(src, "kantopay.link", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return true;
                }
                platform.sync(() -> {
                    p.closeContainer();
                    sendStoreLinkOnly(p);
                });
                return true;
            case "purchases":
                platform.playSound(p, "UI_BUTTON_CLICK");
                if (!ModPerms.has(src, "kantopay.purchases", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return true;
                }
                platform.sync(() -> {
                    p.closeContainer();
                    CommandSourceStack s = p.createCommandSourceStack();
                    if (!checkActionCooldown(s, p.getScoreboardName())) return;
                    s.sendSuccess(() -> ModText.of(platform.core.text("purchases-looking", "&7Looking up purchases...")), false);
                    showPurchases(s, p.getScoreboardName());
                });
                return true;
            case "redeliver":
                platform.playSound(p, "UI_BUTTON_CLICK");
                if (!ModPerms.has(src, "kantopay.redeliver", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return true;
                }
                platform.sync(() -> {
                    p.closeContainer();
                    redeliver(p.createCommandSourceStack(), p.getScoreboardName());
                });
                return true;
            case "cart":
                platform.playSound(p, "UI_BUTTON_CLICK");
                if (!ModPerms.has(src, "kantopay.cart", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return true;
                }
                platform.sync(() -> {
                    p.closeContainer();
                    openCart(p);
                });
                return true;
            case "codes":
                platform.playSound(p, "UI_BUTTON_CLICK");
                if (!ModPerms.has(src, "kantopay.buy", true)) {
                    platform.sync(() -> {
                        p.closeContainer();
                        p.sendSystemMessage(ModText.of(platform.core.text("no-permission", "&cYou don't have permission.")));
                    });
                    return true;
                }
                platform.sync(() -> {
                    p.closeContainer();
                    startCodePrompt(p);
                });
                return true;
            default:
                return false;
        }
    }

    private void runMenuCommands(ServerPlayer player, List<String> commands) {
        if (player == null || !checkActionCooldown(player.createCommandSourceStack(), player.getScoreboardName())) return;
        final CommandSafety.Guard guard = CommandSafety.Guard.of(platform.core.config());
        final List<String> toRun = new ArrayList<>(commands);
        final String name = CommandSafety.cleanPlayerName(player.getScoreboardName());
        platform.sync(() -> {
            for (String raw : toRun) {
                if (raw == null) continue;
                String run = CommandSafety.stripSlashes(raw.replace("%player%", name).replace("{player}", name));
                if (run.isEmpty()) continue;
                CommandSafety.Refusal refused = guard.check(run);
                if (refused != null) {
                    platform.log().severe("BLOCKED menu-button command from " + name + ": '" + run
                            + "' (" + refused.reason + "). " + refused.fix);
                    continue;
                }
                try {
                    platform.dispatchConsole(run);
                } catch (Throwable t) {
                    platform.log().warning("Menu-button command threw: " + t.getMessage());
                }
                platform.core.audit.recordItemOp(name, "MENU-CMD", "menu", run, null);
                platform.core.ranCommand(run);
            }
        });
    }

    private ItemStack buildSlotItem(ShopData.Slot s, Map<String, ShopData.CatalogProduct> catalog, String viewerName) {
        KantoPayCore core = platform.core;
        String name = s.name;
        List<String> lore = s.lore;
        String matName;
        Item fallback;

        if ("product".equals(s.type)) {
            ShopData.CatalogProduct cp = s.productId == null ? null : catalog.get(s.productId);
            matName = s.material != null ? s.material : (cp != null ? cp.icon : null);
            fallback = Items.PAPER;
            if (name == null) name = cp != null && cp.name != null ? "&f" + RichText.literal(cp.name) : "&fItem";
            if (lore == null) lore = ShopData.defaultProductLore(core, cp, viewerName);
        } else if ("menu".equals(s.type)) {
            ShopData.Menu target = s.menuId == null ? null : core.shop.findById(s.menuId);
            matName = s.material;
            fallback = Items.ENDER_CHEST;
            if (name == null) {
                name = target != null && target.name != null
                        ? "&f" + RichText.literal(target.name)
                        : (s.command != null ? s.command : "Menu");
            }
        } else {
            matName = s.material;
            fallback = Items.BARRIER;
        }

        ItemStack stack = new ItemStack(resolveItem(matName, fallback));
        boolean blankName = ShopData.isBlankItemName(name);
        Component nameComp = null;
        if (name != null) {
            String expName = ShopData.expandPlaceholders(core, viewerName, name, null);
            nameComp = ModText.itemLine(expName, ChatFormatting.WHITE);
        }

        List<Component> loreComps = null;
        if (lore != null && !lore.isEmpty()) {
            loreComps = new ArrayList<>(lore.size());
            for (String line : lore) {
                String exp = ShopData.expandPlaceholders(core, viewerName, line, null);
                loreComps.add(ModText.itemLine(exp, ChatFormatting.GRAY));
            }
        }

        String headOwner = s.headOwner;
        if (headOwner != null && !headOwner.isEmpty()) {
            headOwner = ShopData.expandPlaceholders(core, viewerName, headOwner, null).trim();
        }
        boolean hideAttr = s.hideAttributes || "product".equals(s.type) || "menu".equals(s.type);
        boolean hideTooltip = blankName && (loreComps == null || loreComps.isEmpty());

        ModGuiCompat.styleItem(stack, nameComp, hideTooltip, loreComps, s.customModelData, s.glint, hideAttr, headOwner);
        return stack;
    }

    private ItemStack buildVariantItem(String iconName, ShopData.Variant v) {
        KantoPayCore core = platform.core;
        ItemStack stack = new ItemStack(resolveItem(iconName, Items.PAPER));
        Component nameComp = ModText.itemLine("&a" + RichText.literal(v.name == null ? "Option" : v.name), ChatFormatting.WHITE);
        List<Component> lore = new ArrayList<>();
        String eff = v.effectiveAmount != null ? v.effectiveAmount : v.amount;
        if (v.amount != null && eff != null && !v.amount.equals(eff)) {
            lore.add(ModText.itemLine(Chat.fmt(core.text("menu-price-sale", "&aPrice: &f{price} &7(was &m{original}&7)"),
                    "{price}", eff, "{original}", v.amount), ChatFormatting.GRAY));
        } else if (eff != null) {
            lore.add(ModText.itemLine(Chat.fmt(core.text("menu-price", "&aPrice: &f{price}"), "{price}", eff),
                    ChatFormatting.GRAY));
        }
        String buy = core.text("menu-buy", "&aLeft-click to buy &8· &bRight-click to add to cart");
        if (buy != null && !buy.isEmpty()) {
            lore.add(ModText.itemLine(buy, ChatFormatting.GRAY));
        }
        ModGuiCompat.styleItem(stack, nameComp, false, lore, null, false, true, null);
        return stack;
    }

    // Buy, Checkout & Virtual QR Map

    void gift(CommandSourceStack to, ServerPlayer buyer, String recipient, String rawQuery) {
        if (buyer == null) return;
        KantoPayCore core = platform.core;
        if (recipient.equalsIgnoreCase(buyer.getScoreboardName())) {
            buyer.sendSystemMessage(ModText.of(core.text("gift-self", "&eGifting yourself? Use &f/buy <product>&e instead.")
                    .replace("/buy", core.shop.displayBuyCommand())));
            return;
        }
        if (!checkActionCooldown(to, buyer.getScoreboardName())) return;
        String query = rawQuery == null ? "" : rawQuery.trim();
        boolean confirmed = false;
        if (exactProduct(query) == null && query.toLowerCase(Locale.ROOT).endsWith(" confirm") && query.length() > 8) {
            query = query.substring(0, query.length() - 8).trim();
            confirmed = true;
        }
        ShopData.CatalogProduct product = resolveOne(to, query);
        if (product == null) return;
        if (!product.variants.isEmpty()) {
            core.shop.setGiftRecipient(buyer.getScoreboardName(), recipient);
            openVariantMenu(buyer, product, null);
            return;
        }
        startGiftPurchase(buyer, recipient, product.id, null, confirmed);
    }

    void buy(CommandSourceStack to, ServerPlayer target, String query) {
        ShopData.CatalogProduct product = resolveOne(to, query);
        if (product == null) return;
        if (!product.variants.isEmpty()) {
            if (target == null) {
                String line = Chat.fmt(platform.core.text("buy-variant-offline",
                        "&c{name} has options, so {player} must pick one in-game with /buy."),
                        "{name}", Chat.sanitize(product.name), "{player}", "player");
                to.sendSuccess(() -> ModText.legacy(Chat.color(line)), false);
                return;
            }
            openVariantMenu(target, product, null);
            return;
        }
        startPurchase(target, product.id, null);
    }

    ShopData.CatalogProduct resolveOne(CommandSourceStack to, String query) {
        KantoPayCore core = platform.core;
        List<ShopData.CatalogProduct> hits = core.shop.findProducts(query);
        if (hits.isEmpty()) {
            core.shop.refreshSoon();
            String msg = Chat.fmt(core.text("buy-not-found",
                    "&cNo product matches \"{query}\". Try &f/buy products&c. &7New products show here within 5 minutes, or staff can run &f/kantopay reload&7.")
                    .replace("/buy", core.shop.displayBuyCommand()),
                    "{query}", query);
            to.sendSuccess(() -> ModText.legacy(Chat.color(msg)), false);
            return null;
        }
        if (hits.size() > 1) {
            String hdr = Chat.fmt(core.text("buy-ambiguous", "&e\"{query}\" matches {count} products:"),
                    "{query}", query, "{count}", String.valueOf(hits.size()));
            to.sendSuccess(() -> ModText.legacy(Chat.color(hdr)), false);
            for (ShopData.CatalogProduct p : hits) {
                String row = Chat.fmt(core.text("buy-ambiguous-item", "&7  - &f{name}"),
                        "{name}", Chat.sanitize(p.name == null ? "?" : p.name));
                to.sendSuccess(() -> ModText.legacy(Chat.color(row)), false);
            }
            return null;
        }
        return hits.get(0);
    }

    ShopData.CatalogProduct exactProduct(String query) {
        if (query == null) return null;
        String q = query.trim().toLowerCase(Locale.ROOT);
        for (ShopData.CatalogProduct p : platform.core.shop.catalog().values()) {
            if ((p.id != null && q.equals(p.id.toLowerCase(Locale.ROOT)))
                    || (p.name != null && q.equals(p.name.toLowerCase(Locale.ROOT)))) {
                return p;
            }
        }
        return null;
    }

    void startPurchase(ServerPlayer player, String productId, String variantId) {
        startGiftPurchase(player, null, productId, variantId, false);
    }

    void renew(CommandSourceStack to, ServerPlayer player, String optionalQuery) {
        if (player == null) {
            sendLine(to, platform.core.text("players-only", "&cOnly players can use this."));
            return;
        }
        final KantoPayCore core = platform.core;
        final String playerName = player.getScoreboardName();
        if (!checkActionCooldown(to, playerName)) return;
        core.shop.resolveRenewal(playerName, optionalQuery, (prod, err) -> {
            ServerPlayer live = platform.player(playerName);
            if (live == null) return;
            if (err != null) {
                if (!err.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(err)));
                return;
            }
            if (prod == null) return;
            String starting = Chat.fmt(core.text("renew-starting", "&7Renewing &f{product}&7..."),
                    "{product}", Chat.sanitize(prod.name == null ? "package" : prod.name));
            if (!starting.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(starting)));
            if (!prod.variants.isEmpty()) {
                openVariantMenu(live, prod, null);
            } else {
                startPurchase(live, prod.id, null);
            }
        });
    }

    void startGiftPurchase(ServerPlayer buyer, String recipient, String productId, String variantId, boolean confirmed) {
        if (buyer == null) return;
        KantoPayCore core = platform.core;
        String playerName = buyer.getScoreboardName();
        String uuid = buyer.getUUID().toString();
        ShopData.CatalogProduct cp = productId == null ? null : core.shop.catalog().get(productId);
        if (cp != null && !cp.checkoutInputs.isEmpty()) {
            if (BedrockForms.openCheckoutInputs(core, playerName, uuid, cp, variables ->
                    platform.sync(() -> {
                        ServerPlayer live = platform.player(playerName);
                        if (live != null) {
                            submitPurchase(live, recipient, productId, variantId, confirmed, variables);
                        }
                    }))) {
                return;
            }
            JavaInputFlow.Session sess = core.inputFlow.startCheckoutInputs(playerName, cp, variables ->
                    platform.sync(() -> {
                        ServerPlayer live = platform.player(playerName);
                        if (live != null) {
                            submitPurchase(live, recipient, productId, variantId, confirmed, variables);
                        }
                    }));
            if (sess != null) {
                promptJavaInput(buyer, sess);
                return;
            }
            if (cp.hasRequiredInputsWithoutDefault()) {
                String msg = Chat.fmt(core.text("buy-inputs-web",
                                "&e{product} requires extra info at checkout - complete it via &f/buy link&e.")
                                .replace("/buy", core.shop.displayBuyCommand()),
                        "{product}", Chat.sanitize(cp.name == null ? productId : cp.name));
                if (!msg.isEmpty()) buyer.sendSystemMessage(ModText.legacy(Chat.color(msg)));
                return;
            }
        }
        submitPurchase(buyer, recipient, productId, variantId, confirmed, null);
    }

    void startCodePrompt(ServerPlayer buyer) {
        if (buyer == null) return;
        final String name = buyer.getScoreboardName();
        JavaInputFlow.Session sess = platform.core.inputFlow.startCodePrompt(name, "promo", code ->
                platform.core.shop.applyPromoCode(name, code, (ok, err) -> platform.sync(() -> {
                    ServerPlayer live = platform.player(name);
                    if (live == null) return;
                    String msg = ok != null ? ok : err;
                    if (msg != null && !msg.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(msg)));
                })));
        if (sess != null) {
            buyer.sendSystemMessage(ModText.of(platform.core.text("input-code-prompt",
                    "&eType a promo or creator code in chat &7(or type &fcancel&7):")));
            buyer.sendSystemMessage(ModGuiCompat.commandComponent(
                    ModText.of(platform.core.text("input-reply-cmd",
                            "&7Answer with &f/buy input <value> &7(or &f/buy input cancel&7)")
                            .replace("/buy", platform.core.shop.displayBuyCommand())),
                    "/kpbuy input cancel",
                    ModText.of("&7Click to cancel")));
        }
    }

    void handleInputReply(ServerPlayer player, String rawAnswer) {
        if (player == null) return;
        JavaInputFlow.StepResult res = platform.core.inputFlow.submit(player.getScoreboardName(), rawAnswer);
        if (!res.handled) return;
        if (res.cancelled) {
            player.sendSystemMessage(ModText.of(platform.core.text("input-cancelled", "&7Input cancelled.")));
            return;
        }
        if (res.error != null) {
            player.sendSystemMessage(ModText.legacy(Chat.color(res.error)));
            if (res.nextSession != null) promptJavaInput(player, res.nextSession);
            return;
        }
        if (!res.completed && res.nextSession != null) {
            promptJavaInput(player, res.nextSession);
        }
    }

    private void promptJavaInput(ServerPlayer player, JavaInputFlow.Session sess) {
        ShopData.CheckoutInput ci = sess.currentInput();
        if (ci == null) return;
        KantoPayCore core = platform.core;
        String label = (ci.label != null && !ci.label.isEmpty()) ? ci.label : ci.key;
        String line = Chat.fmt(core.text("input-step-prompt",
                        "&e[{index}/{total}] &f{label}&7{req} &8(type answer or &fcancel&8):"),
                "{index}", String.valueOf(sess.index + 1),
                "{total}", String.valueOf(sess.inputs.size()),
                "{label}", Chat.sanitize(label),
                "{req}", ci.required ? " *" : " (optional, type skip)");
        player.sendSystemMessage(ModText.legacy(Chat.color(line)));
        String t = ci.type == null ? "text" : ci.type.trim().toLowerCase(Locale.ROOT);
        if ("select".equals(t) && !ci.options.isEmpty()) {
            for (String opt : ci.options) {
                if (opt == null || opt.isEmpty()) continue;
                player.sendSystemMessage(ModGuiCompat.commandComponent(
                        ModText.of("&b  [" + Chat.sanitize(opt) + "]"),
                        "/kpbuy input " + opt,
                        ModText.of("&aClick to select " + Chat.sanitize(opt))));
            }
        } else if ("boolean".equals(t) || "checkbox".equals(t) || "bool".equals(t)) {
            player.sendSystemMessage(ModGuiCompat.commandComponent(
                    ModText.of("&a  [Yes]"), "/kpbuy input true", ModText.of("&aSelect Yes")));
            player.sendSystemMessage(ModGuiCompat.commandComponent(
                    ModText.of("&c  [No]"), "/kpbuy input false", ModText.of("&cSelect No")));
        } else {
            player.sendSystemMessage(ModText.of(core.text("input-reply-cmd",
                    "&7Answer with &f/buy input <value> &7(or &f/buy input cancel&7)")
                    .replace("/buy", core.shop.displayBuyCommand())));
        }
        if (!ci.required) {
            player.sendSystemMessage(ModGuiCompat.commandComponent(
                    ModText.of("&7  [Skip]"), "/kpbuy input skip", ModText.of("&7Skip optional field")));
        }
        player.sendSystemMessage(ModGuiCompat.commandComponent(
                ModText.of("&7  [Cancel]"), "/kpbuy input cancel", ModText.of("&7Abort checkout")));
    }

    void addToCart(ServerPlayer player, ShopData.CatalogProduct cp, String variantId) {
        if (player == null || cp == null) return;
        KantoPayCore core = platform.core;
        if (cp.soldOut || !cp.openNow || cp.hasRequiredInputsWithoutDefault()) {
            startPurchase(player, cp.id, variantId);
            return;
        }
        if (core.shop.addToCart(player.getScoreboardName(), cp.id, variantId)) {
            int cnt = core.shop.cartCount(player.getScoreboardName());
            String msg = Chat.fmt(core.text("cart-added", "&aAdded &f{product}&a to cart ({count} total)."),
                    "{product}", Chat.sanitize(cp.name == null ? cp.id : cp.name),
                    "{count}", String.valueOf(cnt));
            player.sendSystemMessage(ModGuiCompat.commandComponent(
                    ModText.legacy(Chat.color(msg + " &e[Open Cart]")),
                    "/cart",
                    ModText.of("&aOpen your shopping cart")));
        }
    }

    void openCart(ServerPlayer player) {
        if (player == null) return;
        KantoPayCore core = platform.core;
        String name = player.getScoreboardName();
        List<ShopEngine.CartItem> items = core.shop.cartItems(name);
        Map<String, ShopData.CatalogProduct> catalog = core.shop.catalog();
        int shown = Math.min(items.size(), MAX_VARIANTS);
        int contentRows = Math.max(1, Math.min(5, (int) Math.ceil(Math.max(1, shown) / 9.0)));
        int rows = contentRows + 1;
        int size = rows * 9;
        SimpleContainer container = new SimpleContainer(size);

        for (int i = 0; i < shown; i++) {
            ShopEngine.CartItem ci = items.get(i);
            ShopData.CatalogProduct cp = catalog.get(ci.productId);
            String titleStr = cp != null && cp.name != null ? RichText.literal(cp.name) : ci.productId;
            String price = cp != null ? ShopEngine.priceOf(cp) : "";
            if (cp != null && ci.variantId != null) {
                for (ShopData.Variant v : cp.variants) {
                    if (ci.variantId.equals(v.id)) {
                        titleStr += " (" + RichText.literal(v.name) + ")";
                        String eff = v.effectiveAmount != null ? v.effectiveAmount : v.amount;
                        if (eff != null) price = eff;
                        break;
                    }
                }
            }
            List<Component> lore = new ArrayList<>();
            if (!price.isEmpty()) lore.add(ModText.itemLine("&aPrice: &f" + price, ChatFormatting.GRAY));
            lore.add(ModText.itemLine("&7Qty: &f" + ci.quantity, ChatFormatting.GRAY));
            lore.add(ModText.itemLine("&cClick to remove", ChatFormatting.RED));
            ItemStack icon = new ItemStack(resolveItem(cp != null ? cp.icon : null, Items.PAPER),
                    Math.max(1, Math.min(64, ci.quantity)));
            ModGuiCompat.styleItem(icon,
                    ModText.itemLine("&f" + ci.quantity + "x " + titleStr, ChatFormatting.WHITE),
                    false, lore, null, false, true, null);
            container.setItem(i, icon);
        }

        int clearSlot = size - 9;
        int backSlot = size - 5;
        int checkoutSlot = size - 1;
        if (items.isEmpty()) {
            ItemStack emptyPane = new ItemStack(Items.GLASS_PANE);
            ModGuiCompat.styleItem(emptyPane,
                    ModText.itemLine(core.text("cart-empty", "&7Your cart is empty."), ChatFormatting.GRAY),
                    false, null, null, false, true, null);
            container.setItem(4, emptyPane);
        } else {
            ItemStack clearItem = new ItemStack(Items.BARRIER);
            ModGuiCompat.styleItem(clearItem,
                    ModText.itemLine(core.text("cart-btn-clear", "&cClear Cart"), ChatFormatting.RED),
                    false, null, null, false, true, null);
            container.setItem(clearSlot, clearItem);

            ItemStack payItem = new ItemStack(Items.EMERALD);
            ModGuiCompat.styleItem(payItem,
                    ModText.itemLine(core.text("cart-btn-checkout", "&a&lCheckout Cart"), ChatFormatting.GREEN),
                    false, null, null, false, true, null);
            container.setItem(checkoutSlot, payItem);
        }
        ItemStack back = new ItemStack(Items.ARROW);
        ModGuiCompat.styleItem(back,
                ModText.itemLine(core.text("variant-back", "&7← Back"), ChatFormatting.GRAY),
                false, null, null, false, true, null);
        container.setItem(backSlot, back);

        String titleStr = core.text("cart-title", "&8Shopping Cart &7({count})")
                .replace("{count}", String.valueOf(core.shop.cartCount(name)));
        Component title = ModText.legacy(RichText.toLegacy(titleStr));

        ModGuiCompat.openLockedChest(player, rows, title, container, (slotId, rightClick) -> {
            if (slotId == backSlot) {
                platform.playSound(player, "UI_BUTTON_CLICK");
                platform.sync(() -> {
                    ShopData.Menu main = core.shop.mainMenu();
                    if (main != null) openMenu(player, main);
                    else player.closeContainer();
                });
                return;
            }
            if (!items.isEmpty() && slotId == clearSlot) {
                platform.playSound(player, "UI_BUTTON_CLICK");
                core.shop.clearCart(name);
                platform.sync(() -> openCart(player));
                return;
            }
            if (!items.isEmpty() && slotId == checkoutSlot) {
                platform.playSound(player, "UI_BUTTON_CLICK");
                platform.sync(() -> {
                    if (!ModPerms.has(player.createCommandSourceStack(), "kantopay.buy", true)) {
                        player.closeContainer();
                        player.sendSystemMessage(ModText.of(core.text("no-permission", "&cYou don't have permission.")));
                        return;
                    }
                    player.closeContainer();
                    checkoutCart(player);
                });
                return;
            }
            if (slotId >= 0 && slotId < shown) {
                platform.playSound(player, "UI_BUTTON_CLICK");
                core.shop.removeFromCart(name, slotId);
                platform.sync(() -> openCart(player));
            }
        });
    }

    void checkoutCart(ServerPlayer player) {
        if (player == null) return;
        KantoPayCore core = platform.core;
        String name = player.getScoreboardName();
        String prep = core.text("buy-preparing", "&7Preparing your checkout...");
        if (prep != null && !prep.isEmpty()) player.sendSystemMessage(ModText.of(prep));
        core.shop.checkoutCart(name, (result, err) -> platform.sync(() -> {
            ServerPlayer live = platform.player(name);
            if (live == null) return;
            if (err != null) {
                if (!err.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(err)));
                return;
            }
            showCheckout(live, result, null);
        }));
    }

    private void submitPurchase(ServerPlayer buyer, String recipient, String productId, String variantId,
                                boolean confirmed, Map<String, String> variables) {
        KantoPayCore core = platform.core;
        String prep = core.text("buy-preparing", "&7Preparing your checkout...");
        if (prep != null && !prep.isEmpty()) buyer.sendSystemMessage(ModText.of(prep));

        String playerName = buyer.getScoreboardName();
        core.shop.startPurchase(playerName, recipient, productId, variantId, confirmed, variables, (res, err) -> {
            ServerPlayer live = platform.player(playerName);
            if (live == null) return;
            if (err != null) {
                if (!err.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(err)));
                return;
            }
            showCheckout(live, res, variables);
        });
    }

    private void showCheckout(ServerPlayer player, ShopData.CheckoutResult res, Map<String, String> variables) {
        KantoPayCore core = platform.core;
        if (res.needsRecipientConfirm) {
            String rec = Chat.sanitize(res.giftRecipient == null ? "" : res.giftRecipient);
            String prodName = res.productName != null ? res.productName : res.productId;
            String prod = Chat.sanitize(prodName == null ? "product" : prodName);
            String buyerName = player.getScoreboardName();
            if (BedrockForms.openGiftConfirm(core, buyerName, player.getUUID().toString(),
                    rec, prod, () -> platform.sync(() -> {
                        ServerPlayer live = platform.player(buyerName);
                        if (live != null) {
                            submitPurchase(live, res.giftRecipient, res.productId, res.variantId, true, variables);
                        }
                    }))) {
                return;
            }
            String line = Chat.fmt(core.text("gift-never-joined",
                            "&e{player} has never joined this server before. Make sure the spelling is exact, then confirm: &f/buy gift {player} {product} confirm")
                            .replace("/buy", core.shop.displayBuyCommand()),
                    "{player}", rec, "{product}", prod);
            boolean bedrock = core.crossplay.isBedrock(player.getScoreboardName(), player.getUUID().toString());
            if (!bedrock) {
                Component hover = ModText.legacy(Chat.color("&aClick to confirm gifting to &f" + rec));
                player.sendSystemMessage(ModGuiCompat.commandComponent(
                        ModText.legacy(Chat.color(line)),
                        "/kpbuy gift " + res.giftRecipient + " " + prod + " confirm",
                        hover));
            } else {
                player.sendSystemMessage(ModText.legacy(Chat.color(line)));
            }
            return;
        }
        if (res.freeOrder) {
            platform.playSound(player, "ENTITY_EXPERIENCE_ORB_PICKUP");
            String done = core.text("pay-free-complete",
                    "&a&lOrder complete! &7Covered by your coupon/gift card - delivering now.");
            if (done != null && !done.isEmpty()) player.sendSystemMessage(ModText.of(done));
            return;
        }
        platform.playSound(player, "ENTITY_EXPERIENCE_ORB_PICKUP");

        String hdr = core.text("pay-header", "&a&lComplete your purchase:");
        if (hdr != null && !hdr.isEmpty()) player.sendSystemMessage(ModText.of(hdr));

        if (res.amount != null) {
            String amt = Chat.fmt(core.text("pay-amount", "&7Amount: &f{amount}"),
                    "{amount}", Chat.sanitize(res.amount));
            if (!amt.isEmpty()) player.sendSystemMessage(ModText.legacy(Chat.color(amt)));
        }

        String linkLabel = core.text("pay-link", "&a&l▶ Click here to pay");
        if (linkLabel != null && !linkLabel.isEmpty()) {
            sendClickableUrl(player, linkLabel, res.payUrl);
        }

        String qrTpl = core.text("pay-qr", "&7Or scan the QR: &f{url}");
        if (Chat.isHttpUrl(res.qrDataUri) && qrTpl != null && !qrTpl.isEmpty()) {
            player.sendSystemMessage(ModText.legacy(Chat.color(qrTpl).replace("{url}", res.qrDataUri)));
        }

        String ftr = core.text("pay-footer", "&7Your reward is delivered automatically once payment is confirmed.");
        if (ftr != null && !ftr.isEmpty()) player.sendSystemMessage(ModText.of(ftr));

        if (res.qrMapPixels != null) {
            showVirtualQrMap(player, res.qrMapPixels, res.qrIsDirectPay);
        }
        BedrockForms.openCheckoutSummary(core, player.getScoreboardName(), player.getUUID().toString(), res);
    }

    private void showVirtualQrMap(ServerPlayer player, byte[] pixels, boolean directPay) {
        String key = player.getScoreboardName().toLowerCase(Locale.ROOT);
        dismissQrMap(player.getScoreboardName());

        Component mapName = ModText.itemLine("&e&lScan QR to Pay", ChatFormatting.YELLOW);
        int slot = ModGuiCompat.sendVirtualQrMap(player, QR_MAP_ID, pixels, mapName);
        ActiveQr entry = new ActiveQr(slot);
        activeQr.put(key, entry);

        String hint = directPay
                ? platform.core.text("qr-map-hint",
                        "&e&lScan the QR in your hand &7with GCash, Maya or any QR Ph app &8(switch slot to close)")
                : platform.core.text("qr-map-url-hint",
                        "&e&lScan the QR in your hand &7with your phone camera to open checkout &8(switch slot to close)");
        if (hint != null && !hint.isEmpty()) {
            player.sendSystemMessage(ModText.of(hint));
        }

        final String name = player.getScoreboardName();
        entry.expiry = platform.asyncLater(() -> platform.sync(() -> dismissQrMap(name)), QR_TIMEOUT_TICKS);
        scheduleQrWatch(key, entry);
    }

    private void scheduleQrWatch(String key, ActiveQr entry) {
        if (!platform.isEnabled()) return;
        platform.asyncLater(() -> platform.sync(() -> {
            if (!platform.isEnabled()) return;
            ActiveQr current = activeQr.get(key);
            if (current != entry) return;
            ServerPlayer p = platform.player(key);
            if (p == null) {
                dismissQrMap(key);
                return;
            }
            if (ModGuiCompat.currentHotbarSlot(p) != entry.slot) {
                dismissQrMap(key);
                return;
            }
            scheduleQrWatch(key, entry);
        }), QR_WATCH_TICKS);
    }

    void dismissQrMap(String playerName) {
        if (playerName == null || playerName.isEmpty()) return;
        ActiveQr entry = activeQr.remove(playerName.toLowerCase(Locale.ROOT));
        if (entry == null) return;
        if (entry.expiry != null) entry.expiry.cancel();
        ServerPlayer p = platform.player(playerName);
        if (p != null) {
            ModGuiCompat.restoreHotbarSlot(p, entry.slot);
        }
    }

    void onQuit(String playerName) {
        if (playerName == null) return;
        String key = playerName.toLowerCase(Locale.ROOT);
        redeliverCooldown.remove(key);
        actionCooldown.remove(key);
        ActiveQr entry = activeQr.remove(key);
        if (entry != null && entry.expiry != null) entry.expiry.cancel();
    }

    void clear() {
        for (ActiveQr entry : activeQr.values()) {
            if (entry != null && entry.expiry != null) entry.expiry.cancel();
        }
        activeQr.clear();
        redeliverCooldown.clear();
        actionCooldown.clear();
    }

    // Lists & Discord Linking

    void listProducts(CommandSourceStack to) {
        KantoPayCore core = platform.core;
        Map<String, ShopData.CatalogProduct> cat = core.shop.catalog();
        sendLine(to, Chat.fmt(core.text("products-header", "&6=== Products ({count}) ==="),
                "{count}", String.valueOf(cat.size())));
        if (cat.isEmpty()) {
            if (core.connected) {
                sendLine(to, Chat.fmt(core.text("products-none",
                        "&7Connected to {store}, but it has no active products."), "{store}", core.storeName));
            } else {
                sendLine(to, core.text("products-offline",
                        "&7The store is currently offline. Please try again shortly."));
            }
            return;
        }
        ServerPlayer p = to.getEntity() instanceof ServerPlayer ? (ServerPlayer) to.getEntity() : null;
        boolean clickable = p != null && !core.crossplay.isBedrock(p.getScoreboardName(), p.getUUID().toString());
        String buyCmd = core.shop.displayBuyCommand();
        for (ShopData.CatalogProduct prod : cat.values()) {
            String rawName = prod.name == null ? "?" : prod.name;
            String tpl = core.text("products-item", "&e- {name} &7[{category}] &f{price} &8- /buy {name}")
                    .replace("/buy", buyCmd);
            if (tpl != null && !tpl.isEmpty()) {
                String line = Chat.fmt(tpl,
                        "{name}", Chat.sanitize(rawName),
                        "{category}", Chat.sanitize(prod.category == null ? "-" : prod.category),
                        "{price}", ShopEngine.priceOf(prod));
                if (clickable && prod.name != null && !prod.name.isEmpty()) {
                    Component hover = ModText.legacy(Chat.color("&aClick to buy &f" + Chat.sanitize(rawName)));
                    p.sendSystemMessage(ModGuiCompat.commandComponent(
                            ModText.legacy(Chat.color(line)), "/kpbuy " + prod.name, hover));
                } else {
                    sendLine(to, line);
                }
            }
            for (ShopData.Variant v : prod.variants) {
                sendLine(to, Chat.fmt(core.text("products-variant", "&8    · {name} &7{price}"),
                        "{name}", Chat.sanitize(v.name == null ? "?" : v.name),
                        "{price}", v.effectiveAmount != null ? v.effectiveAmount : String.valueOf(v.amount)));
            }
        }
    }

    void listMenus(CommandSourceStack to) {
        KantoPayCore core = platform.core;
        List<ShopData.Menu> ms = core.shop.menus();
        Map<String, ShopData.CatalogProduct> cat = core.shop.catalog();
        sendLine(to, Chat.fmt(core.text("menus-header", "&6=== Menus fetched: {count} &7(catalog: {products} product(s)) ==="),
                "{count}", String.valueOf(ms.size()), "{products}", String.valueOf(cat.size())));
        if (ms.isEmpty()) {
            if (core.connected) {
                sendLine(to, Chat.fmt(core.text("menus-none-built",
                        "&7Connected to {store}, but no menus are defined. Build one in the dashboard: it shows "
                                + "in-game within 5 minutes, or run /kantopay reload now."),
                        "{store}", core.storeName));
            } else {
                sendLine(to, core.text("menus-empty",
                        "&7Nothing cached - not connected to the API. See &f/kantopay status&7 for why."));
            }
            return;
        }
        String noCmd = core.text("menus-no-command", "&c(none - set a command in the dashboard)");
        String buyCmd = core.shop.displayBuyCommand();
        for (ShopData.Menu m : ms) {
            String cmd;
            if (m.isMain) {
                if (m.command != null && !m.command.isEmpty() && m.topCommand
                        && ModCommands.isDynamicRegistered(m.command)
                        && !("/" + m.command).equalsIgnoreCase(buyCmd)) {
                    cmd = "&a" + buyCmd + " &8(or /" + m.command + ")";
                } else {
                    cmd = "&a" + buyCmd;
                }
            } else if (m.command == null || m.command.isEmpty()) {
                cmd = noCmd;
            } else if (m.topCommand && ModCommands.isDynamicRegistered(m.command)) {
                cmd = "&a/" + m.command;
            } else {
                cmd = "&a" + buyCmd + " " + m.command;
            }
            String displayName = (m.isMain ? "&b[MAIN] &e" : "") + (m.name == null ? "?" : m.name);
            sendLine(to, Chat.fmt(core.text("menus-item", "&e- {name} &7| cmd: {command} &7| rows: {rows} | items: {items}"),
                    "{name}", displayName,
                    "{command}", cmd,
                    "{rows}", String.valueOf(m.rows),
                    "{items}", String.valueOf(m.layout.size())));
        }
    }

    void linkDiscord(CommandSourceStack to, ServerPlayer player) {
        KantoPayCore core = platform.core;
        if (player == null) {
            sendLine(to, core.text("link-console",
                    "&cOnly players can link a Discord account - the server has to vouch that you are online."));
            return;
        }
        String playerName = player.getScoreboardName();
        if (!checkActionCooldown(to, playerName)) return;
        String uuid = player.getUUID().toString();
        core.shop.linkPlayer(playerName, uuid, (res, err) -> {
            ServerPlayer live = platform.player(playerName);
            if (live == null) return;
            if (err != null) {
                if (!err.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(err)));
                return;
            }
            if (res.discordUrl != null && !res.discordUrl.isEmpty()) {
                sendClickableUrl(live, core.text("link-label", "&b&l▶ Click here to link your Discord"), res.discordUrl);
            }
            if (res.storeUrl != null && !res.storeUrl.isEmpty()) {
                sendClickableUrl(live, core.text("link-store-label",
                        "&a&l▶ Or open the store with your name already filled in"), res.storeUrl);
            }
            sendPlayerText(live, core.text("link-hint", "&7Personal to you and valid for 24 hours - do not share it."));
            sendPlayerText(live, core.text("link-hint2", "&7Link once; every future purchase gives your role automatically."));
        });
    }

    void sendStoreLinkOnly(ServerPlayer player) {
        KantoPayCore core = platform.core;
        String playerName = player.getScoreboardName();
        if (!checkActionCooldown(player.createCommandSourceStack(), playerName)) return;
        String uuid = player.getUUID().toString();
        core.shop.linkPlayer(playerName, uuid, (res, err) -> {
            ServerPlayer live = platform.player(playerName);
            if (live == null) return;
            if (err != null) {
                if (!err.isEmpty()) live.sendSystemMessage(ModText.legacy(Chat.color(err)));
                return;
            }
            if (res.storeUrl != null && !res.storeUrl.isEmpty()) {
                sendClickableUrl(live, core.text("link-store-label",
                        "&a&l▶ Or open the store with your name already filled in"), res.storeUrl);
                sendPlayerText(live, core.text("link-hint", "&7Personal to you and valid for 24 hours - do not share it."));
            } else {
                sendPlayerText(live, core.text("link-store-only-error", "&cStore link is not available right now."));
            }
        });
    }

    // /purchases & /redeliver

    void showPurchases(CommandSourceStack to, String playerName) {
        KantoPayCore core = platform.core;
        platform.async(() -> {
            KantoPayApi.Response res = core.api.request(
                    "GET", "/players/" + KantoPayApi.enc(playerName) + "/purchases", null);
            if (res.code != 200) {
                String err = Chat.fmt(core.text("purchases-error", "&cPurchase lookup failed ({error})."),
                        "{error}", KantoPayApi.statusText(res));
                platform.sync(() -> sendLine(to, err));
                return;
            }
            platform.sync(() -> {
                try {
                    printHistory(to, playerName, res.body);
                } catch (Exception e) {
                    sendLine(to, core.text("purchases-read-error", "&cCould not read purchases response."));
                }
            });
            printPending(to, playerName);
        });
    }

    private void printHistory(CommandSourceStack to, String playerName, String body) {
        KantoPayCore core = platform.core;
        JsonObject json = core.gson().fromJson(body, JsonObject.class);
        JsonArray purchases = json != null && json.has("purchases") && json.get("purchases").isJsonArray()
                ? json.getAsJsonArray("purchases") : new JsonArray();
        sendLine(to, Chat.fmt(core.text("purchases-header", "&6=== Purchases for {player} ({count}) ==="),
                "{player}", Chat.sanitize(playerName), "{count}", String.valueOf(purchases.size())));
        if (purchases.size() == 0) {
            sendLine(to, core.text("purchases-none", "&7No purchases found."));
            return;
        }
        int shown = 0;
        for (JsonElement el : purchases) {
            if (shown++ >= 20) {
                sendLine(to, Chat.fmt(core.text("purchases-more", "&7...and {count} more."),
                        "{count}", String.valueOf(purchases.size() - 20)));
                break;
            }
            JsonObject p = el.getAsJsonObject();
            sendLine(to, Chat.fmt(core.text("purchases-item", "&e- {product} &7({amount}) &8{date}"),
                    "{product}", Chat.sanitize(KantoPayApi.optString(p, "product", "?")),
                    "{amount}", Chat.sanitize(KantoPayApi.optString(p, "amount", "?")),
                    "{date}", Chat.sanitize(KantoPayApi.optString(p, "paid_at", ""))));
        }
    }

    private void printPending(CommandSourceStack to, String playerName) {
        KantoPayCore core = platform.core;
        KantoPayApi.Response pend = core.api.request(
                "GET", "/rewards/pending?player=" + KantoPayApi.enc(playerName), null);
        if (pend.code != 200) return;
        final List<Delivery> pendList = new ArrayList<>();
        try {
            JsonObject pj = core.gson().fromJson(pend.body, JsonObject.class);
            if (pj != null && pj.has("deliveries") && pj.get("deliveries").isJsonArray()) {
                for (JsonElement el : pj.getAsJsonArray("deliveries")) {
                    if (!el.isJsonObject()) continue;
                    Delivery d = Delivery.parse(el.getAsJsonObject());
                    if (d != null) pendList.add(d);
                }
            }
        } catch (Exception ignored) {
            return;
        }
        if (pendList.isEmpty()) return;
        platform.sync(() -> {
            printPendingStatus(to, pendList);
            ServerPlayer p = to.getEntity() instanceof ServerPlayer ? (ServerPlayer) to.getEntity() : null;
            if (p != null && p.getScoreboardName().equalsIgnoreCase(playerName)) {
                sendLine(to, core.text("pending-tip", "&7Run &f/buy claim &7to claim anything waiting.")
                        .replace("/buy", core.shop.displayBuyCommand()));
            }
        });
    }

    private void printPendingStatus(CommandSourceStack to, List<Delivery> pendList) {
        KantoPayCore core = platform.core;
        sendLine(to, Chat.fmt(core.text("pending-header", "&6=== Pending deliveries ({count}) ==="),
                "{count}", String.valueOf(pendList.size())));
        int shown = 0;
        for (Delivery d : pendList) {
            if (shown++ >= 10) {
                sendLine(to, Chat.fmt(core.text("pending-more", "&7...and {count} more."),
                        "{count}", String.valueOf(pendList.size() - 10)));
                break;
            }
            sendLine(to, Chat.fmt(core.text("pending-item", "&e- {label} &7→ {status}"),
                    "{label}", d.label(), "{status}", d.statusLine(core)));
        }
    }

    void redeliver(CommandSourceStack to, String playerName) {
        KantoPayCore core = platform.core;
        long now = System.currentTimeMillis();
        String key = playerName.toLowerCase(Locale.ROOT);
        Long last = redeliverCooldown.get(key);
        if (last != null && now - last < REDELIVER_COOLDOWN_MS) {
            sendLine(to, Chat.fmt(core.text("redeliver-cooldown", "&7Please wait {seconds}s before trying again."),
                    "{seconds}", String.valueOf((REDELIVER_COOLDOWN_MS - (now - last)) / 1000 + 1)));
            return;
        }
        if (redeliverCooldown.size() > 256) {
            redeliverCooldown.entrySet().removeIf(e -> now - e.getValue() >= REDELIVER_COOLDOWN_MS);
        }
        redeliverCooldown.put(key, now);
        sendLine(to, core.text("redeliver-checking", "&7Checking for undelivered purchases..."));
        platform.async(() -> {
            final List<Delivery> rows = core.poller.poll(playerName);
            if (rows == null || rows.isEmpty()) {
                String reply = core.redeliverReply(rows, playerName);
                if (reply != null) platform.sync(() -> sendLine(to, reply));
                return;
            }
            platform.syncLater(() -> {
                List<Delivery> held = new ArrayList<>();
                for (Delivery d : rows) {
                    if (!core.acks.alreadyHandled(d.id)) held.add(d);
                }
                if (held.isEmpty()) return;
                printPendingStatus(to, held);
            }, (rows.size() + 9) / 10 + 1);
        });
    }

    // Helpers

    private void sendClickableUrl(ServerPlayer player, String label, String url) {
        if (!Chat.isHttpUrl(url)) return;
        if (platform.core.crossplay.isBedrock(player.getScoreboardName(), player.getUUID().toString())) {
            player.sendSystemMessage(ModText.legacy(Chat.color(label) + " §f" + url));
            return;
        }
        MutableComponent comp = ModGuiCompat.linkComponent(
                ModText.legacy(Chat.color(label)),
                url,
                ModText.legacy("§7Open: §f" + url));
        player.sendSystemMessage(comp);
    }

    private static void sendPlayerText(ServerPlayer p, String text) {
        if (text != null && !text.isEmpty()) p.sendSystemMessage(ModText.of(text));
    }

    private static void sendLine(CommandSourceStack to, String legacy) {
        if (legacy == null || legacy.isEmpty()) return;
        Component c = ModText.legacy(Chat.color(legacy));
        to.sendSuccess(() -> c, false);
    }

    private static Item resolveItem(String raw, Item fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        Map<String, Item> idx = indexItems();
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        Item hit = idx.get(norm);
        if (hit != null) return hit;

        String aliased = legacyAlias(norm);
        if (aliased != null) {
            hit = idx.get(aliased);
            if (hit != null) return hit;
        }
        return fallback;
    }

    private static String legacyAlias(String norm) {
        switch (norm) {
            case "stained_glass_pane": return "gray_stained_glass_pane";
            case "thin_glass": return "glass_pane";
            case "stained_clay": return "terracotta";
            case "skull_item": return "player_head";
            case "book_and_quill": return "writable_book";
            case "exp_bottle": return "experience_bottle";
            case "empty_map": return "map";
            case "watch": return "clock";
            case "workbench": return "crafting_table";
            case "enchantment_table": return "enchanting_table";
            case "iron_fence": return "iron_bars";
            case "sulphur": return "gunpowder";
            case "command": return "command_block";
            case "redstone_torch_on": return "redstone_torch";
            case "wood_door": return "oak_door";
            case "sign": return "oak_sign";
            default: return null;
        }
    }

    private static Map<String, Item> indexItems() {
        Map<String, Item> existing = itemIndex;
        if (existing != null) return existing;
        Map<String, Item> map = new HashMap<>();
        // Iterated without naming ResourceLocation or Identifier (renamed between 1.21.10 and 1.21.11).
        for (Item item : BuiltInRegistries.ITEM) {
            Object key = BuiltInRegistries.ITEM.getKey(item);
            if (key == null) continue;
            String id = key.toString().toLowerCase(Locale.ROOT);
            map.put(id, item);
            if (id.startsWith("minecraft:")) {
                map.put(id.substring(10), item);
            }
        }
        itemIndex = map;
        return map;
    }
}
