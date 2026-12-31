package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Bukkit/Spigot/Paper/Folia plugin entrypoint and {@link Platform} implementation.
 */
public class KantoPayPlugin extends JavaPlugin implements Listener, Platform {

    final KantoPayCore core = new KantoPayCore(this);
    final ShopService shop = new ShopService(this);
    final QrMapSpigot qrMap = new QrMapSpigot(this);
    final DynamicMenuCommands dynamicCommands = new DynamicMenuCommands(this);
    final KantoPayCommands commands = new KantoPayCommands(this);
    final ItemCommands items = new ItemCommands(this);
    final LeaderboardSignManager leaderboardSigns = new LeaderboardSignManager(this);
    final SpigotBossBar bossBars = new SpigotBossBar(this);

    // Cached config.yml parsed once per load/reload (with jar defaults layered underneath).
    private volatile FileConfiguration mainCfg;
    private static volatile FileConfiguration defaultMainCfg;
    private final String cachedServerType = detectServerType();
    private final java.util.Set<java.util.UUID> openGuiViewers =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private ShopSignListener shopSignListener;

    private static volatile java.lang.reflect.Method MM_INSTANCE;
    private static volatile java.lang.reflect.Method MM_DESERIALIZE;
    private static volatile java.lang.reflect.Method PLAYER_SEND_COMPONENT;
    private static volatile boolean adventureChecked;
    // messages.yml and celebrations.yml (loaded alongside config.yml; reloaded on /kantopay reload).
    private volatile FileConfiguration messagesCfg;
    private volatile FileConfiguration celebrationsCfg;
    // Why config.yml did not parse, or null; see loadMainConfig.
    private volatile String configError;
    // Config views re-read the live FileConfiguration on every call, so a reload is seen
    // immediately without anyone holding a stale reference.
    private final Config configView = new BukkitConfig(() -> mainCfg != null ? mainCfg : getConfig(), () -> configError);
    private final Config messagesView = new BukkitConfig(() -> messagesCfg, () -> null);
    private final Config celebrationsView = new BukkitConfig(() -> celebrationsCfg, () -> null);
    private final Log log = new BukkitLog();

    // Registered placeholder expansions (kept as Object so this class never names PAPI or
    // MiniPlaceholders types when they are absent); unregistered on disable.
    private Object placeholders;
    private Object miniPlaceholders;
    // Dynamic command plugins (Skript/MyCommand/CMI) intercept ServerCommandEvent without
    // registering in Bukkit's CommandMap; warn once per root (bounded at 64) when allowing them.
    private final java.util.Set<String> warnedDynamicRoots =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    // Bounded cache mapping bare Bedrock gamertags (lowercased, prefix stripped) -> exact server
    // name so deliveries resolve offline/recent Floodgate buyers without calling getOfflinePlayer.
    private final java.util.Map<String, String> recentBedrockByBareName =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_BEDROCK_CACHE = 2048;
    private static final String[] DYNAMIC_COMMAND_PLUGINS = {
            "Skript", "MyCommand", "CMI", "CommandPanels", "Denizen"
    };

    // Lifecycle

    @Override
    public void onEnable() {
        // Ensure the data folder exists before writing config/messages/ack-state. Older
        // servers (1.8) don't reliably create it under saveResource, which would
        // otherwise drop messages.yml and the durable pending-acks.json.
        if (!getDataFolder().exists()) getDataFolder().mkdirs();
        saveDefaultConfig();
        // Before anything reads it: an older config.yml moves to this version's layout first.
        upgradeFile("config.yml");
        loadMainConfig();
        loadAuxConfigs();
        Bukkit.getPluginManager().registerEvents(this, this);
        shopSignListener = new ShopSignListener(this);
        Bukkit.getPluginManager().registerEvents(shopSignListener, this);
        Bukkit.getPluginManager().registerEvents(leaderboardSigns, this);
        try {
            SpigotSwapHandGuard.register(this);
        } catch (Throwable ignored) {
            // Pre-1.9 Bukkit lacks PlayerSwapHandItemsEvent (and has no off-hand).
        }
        try {
            SpigotServerLoadGuard.register(this);
        } catch (Throwable ignored) {
            // Pre-1.13 Bukkit lacks ServerLoadEvent; sync(core::markServerReady) below still arms it.
        }
        try {
            SpigotCommandSendGuard.register(this);
        } catch (Throwable ignored) {
            // Pre-1.13 Bukkit lacks PlayerCommandSendEvent.
        }
        getLogger().info("KantoPay plugin enabled!");
        registerPlaceholders();
        // Published before core.enable(), so a plugin listening for the first delivery
        // can already find us.
        Bukkit.getServicesManager().register(dev.lonaldeo.kantopay.api.KantoPayAPI.class,
                new ApiService(this), this, org.bukkit.plugin.ServicePriority.Normal);
        core.enable(true);
        dynamicCommands.syncMenus(core.shop.menus(), true);
        async(leaderboardSigns::load);
        bossBars.load();
        asyncLater(() -> {
            try {
                com.cryptomorin.xseries.XMaterial.STONE.parseMaterial();
                com.cryptomorin.xseries.XSound.UI_BUTTON_CLICK.parseSound();
            } catch (Throwable ignored) {
            }
        }, 40L);
        sync(core::markServerReady);
    }

    @Override
    public void onDisable() {
        if (!FoliaScheduler.PRESENT) {
            for (java.util.UUID id : new ArrayList<>(openGuiViewers)) {
                Player p = Bukkit.getPlayer(id);
                if (p != null && p.isOnline()) {
                    try {
                        p.closeInventory();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        openGuiViewers.clear();
        dynamicCommands.unregisterAll();
        leaderboardSigns.clearAll();
        bossBars.clearAll();
        qrMap.clearAll();
        if (shopSignListener != null) {
            shopSignListener.clear();
            shopSignListener = null;
        }
        commands.clearCooldowns();
        shop.clearCooldowns();
        CelebrationEffects.clearTrackedFireworks();
        ItemBrowserGui.clearPreviewCache();
        unregisterPlaceholders();
        core.disable();
        try {
            Bukkit.getServicesManager().unregisterAll(this);
        } catch (Throwable ignored) {
        }
        try {
            if (FoliaScheduler.PRESENT) {
                FoliaScheduler.cancelTasks(this);
            } else {
                Bukkit.getScheduler().cancelTasks(this);
            }
        } catch (Throwable ignored) {
        }
        warnedDynamicRoots.clear();
        recentBedrockByBareName.clear();
        mainCfg = null;
        messagesCfg = null;
        celebrationsCfg = null;
        getLogger().info("KantoPay plugin disabled!");
    }

    // Listeners

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        qrMap.scrubOrphanedQrItems(p);
        bossBars.onPlayerJoin(p);
        String name = p.getName();
        String uuid = p.getUniqueId().toString();
        if (core.crossplay.isBedrock(name, uuid)) {
            cacheBedrockPlayer(name);
        }
        core.onPlayerJoin(name, uuid);
    }

    private void cacheBedrockPlayer(String serverName) {
        if (serverName == null || serverName.isEmpty()) return;
        String pfx = core.crossplay.effectivePrefix();
        if (pfx.isEmpty()) pfx = ".";
        String bare = serverName.startsWith(pfx) ? serverName.substring(pfx.length()) : serverName;
        if (bare.isEmpty()) return;
        if (recentBedrockByBareName.size() >= MAX_BEDROCK_CACHE) {
            recentBedrockByBareName.clear();
        }
        recentBedrockByBareName.put(bare.toLowerCase(java.util.Locale.ROOT), serverName);
        String spaced = bare.replace('_', ' ').toLowerCase(java.util.Locale.ROOT);
        if (!spaced.equals(bare.toLowerCase(java.util.Locale.ROOT))) {
            recentBedrockByBareName.put(spaced, serverName);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        String name = p.getName();
        openGuiViewers.remove(p.getUniqueId());
        if (shopSignListener != null) shopSignListener.forgetPlayer(p.getUniqueId());
        bossBars.onPlayerQuit(p);
        qrMap.dismissOnQuit(p);
        commands.forgetPlayer(name);
        shop.forgetPlayer(name);
        core.onPlayerQuit(name);
    }

    @EventHandler
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getInventory().getHolder() instanceof KantoPayGui && event.getPlayer() instanceof Player) {
            openGuiViewers.add(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player) {
            openGuiViewers.remove(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onItemHeld(PlayerItemHeldEvent event) {
        if (qrMap.isActive(event.getPlayer())) {
            qrMap.dismiss(event.getPlayer());
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDropItem(PlayerDropItemEvent event) {
        if (QrMapSpigot.isQrItem(event.getItemDrop().getItemStack())) {
            event.setCancelled(true);
            event.getItemDrop().remove();
            qrMap.dismiss(event.getPlayer());
        }
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        qrMap.onDeath(event.getEntity(), event.getDrops());
        if (core != null && core.analytics != null) {
            String world = event.getEntity().getWorld() != null ? event.getEntity().getWorld().getName() : "";
            core.analytics.trackDeathOrPvpLoss(event.getEntity().getName(), world);
        }
    }

    /*
     * The GG wave: a cheer typed during one comes out repainted. AsyncPlayerChatEvent because it
     * is the one chat event every server from 1.8 to the latest fires, Paper and Folia included.
     *
     * LOW, deliberately: after LOWEST, where anti-spam and mute plugins cancel a line (a cancelled
     * one never reaches us), and before NORMAL and up, where chat-format plugins and relays such
     * as DiscordSRV read the message - so they carry the painted line rather than the plain one.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onChat(AsyncPlayerChatEvent event) {
        try {
            Player p = event.getPlayer();
            if (core.inputFlow.hasActive(p.getName())) {
                event.setCancelled(true);
                final String msg = event.getMessage();
                syncFor(p, () -> {
                    if (p.isOnline()) shop.handleInputReply(p, msg);
                });
                return;
            }
            String painted = core.onChat(p.getName(), event.getMessage());
            if (painted != null) event.setMessage(Text.fit(painted));
        } catch (Throwable t) {
            // Chat is never worth losing over a color: the line goes out as typed.
        }
    }

    // Our celebration rockets are for looking at. Since 1.12 an exploding rocket hurts whoever
    // is near it, which under a roof is the buyer; see CelebrationEffects.FIREWORK_TAG.
    @EventHandler(ignoreCancelled = true)
    public void onCelebrationFireworkDamage(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Firework
                && CelebrationEffects.isTrackedFirework(event.getDamager().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (QrMapSpigot.isQrItem(event.getCurrentItem()) || QrMapSpigot.isQrItem(event.getCursor())) {
            event.setCancelled(true);
            if (event.getWhoClicked() instanceof Player) qrMap.dismiss((Player) event.getWhoClicked());
            return;
        }
        InventoryHolder holder = event.getInventory().getHolder();

        // Cart GUI: qty steppers, promo/gift-card buttons, gift recipient toggle, checkout.
        if (holder instanceof CartGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            CartGui cg = (CartGui) holder;
            int raw = event.getRawSlot();
            if (cg.isBack(raw)) {
                playClickSound(p);
                p.closeInventory();
                if (!p.hasPermission("kantopay.buy")) return;
                ShopData.Menu main = ShopService.mainMenu(shop.menus());
                if (main != null) syncFor(p, () -> { if (p.isOnline()) shop.openMenu(p, main); });
                return;
            }
            if (cg.isClear(raw)) {
                playClickSound(p);
                core.shop.clearCart(p.getName());
                syncFor(p, () -> { if (p.isOnline()) shop.openCart(p); });
                return;
            }
            if (cg.isPromo(raw)) {
                playClickSound(p);
                if (!p.hasPermission("kantopay.buy")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return;
                }
                ShopEngine.BuyerSession sess = core.shop.existingSession(p.getName());
                boolean hasPromo = sess != null && sess.promoCode != null && !sess.promoCode.isEmpty();
                if (event.isRightClick() && hasPromo) {
                    core.shop.applyPromoCode(p.getName(), "clear", (ok, err) ->
                            syncFor(p, () -> {
                                if (!p.isOnline()) return;
                                String msg = ok != null ? ok : err;
                                if (msg != null && !msg.isEmpty()) p.sendMessage(Chat.color(msg));
                                shop.openCart(p);
                            }));
                } else {
                    p.closeInventory();
                    shop.startCodePrompt(p);
                }
                return;
            }
            if (cg.isGiftCard(raw)) {
                playClickSound(p);
                if (!p.hasPermission("kantopay.buy")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return;
                }
                ShopEngine.BuyerSession sess = core.shop.existingSession(p.getName());
                boolean hasGc = sess != null && sess.giftCardCode != null && !sess.giftCardCode.isEmpty();
                if (event.isRightClick() && hasGc) {
                    core.shop.applyGiftCard(p.getName(), "clear", (ok, err) ->
                            syncFor(p, () -> {
                                if (!p.isOnline()) return;
                                String msg = ok != null ? ok : err;
                                if (msg != null && !msg.isEmpty()) p.sendMessage(Chat.color(msg));
                                shop.openCart(p);
                            }));
                } else {
                    p.closeInventory();
                    shop.startGiftCardPrompt(p);
                }
                return;
            }
            if (cg.isGiftTarget(raw)) {
                playClickSound(p);
                ShopEngine.BuyerSession sess = core.shop.existingSession(p.getName());
                boolean hasRec = sess != null && sess.giftRecipient != null && !sess.giftRecipient.isEmpty();
                if (event.isRightClick() && hasRec) {
                    core.shop.setGiftRecipient(p.getName(), null);
                    syncFor(p, () -> { if (p.isOnline()) shop.openCart(p); });
                } else if (!p.hasPermission("kantopay.gift")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                } else {
                    syncFor(p, () -> { if (p.isOnline()) shop.openGiftPicker(p, GiftPickerGui.Mode.CART, 0); });
                }
                return;
            }
            if (cg.isCheckout(raw)) {
                playClickSound(p);
                if (!canBuy(p)) return;
                p.closeInventory();
                shop.checkoutCart(p);
                return;
            }
            Integer idx = cg.cartIndexAt(raw);
            if (idx != null) {
                playClickSound(p);
                if (event.isShiftClick()) {
                    core.shop.removeFromCart(p.getName(), idx);
                } else if (event.isRightClick()) {
                    core.shop.adjustCartQty(p.getName(), idx, -1);
                } else {
                    core.shop.adjustCartQty(p.getName(), idx, 1);
                }
                syncFor(p, () -> { if (p.isOnline()) shop.openCart(p); });
            }
            return;
        }
        if (holder instanceof GiftPickerGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            GiftPickerGui gg = (GiftPickerGui) holder;
            int raw = event.getRawSlot();
            if (gg.isPrev(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) shop.openGiftPicker(p, gg.mode(), gg.page() - 1); });
                return;
            }
            if (gg.isNext(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) shop.openGiftPicker(p, gg.mode(), gg.page() + 1); });
                return;
            }
            if (gg.isTypeName(raw)) {
                playClickSound(p);
                p.closeInventory();
                shop.startGiftRecipientPrompt(p, gg.mode());
                return;
            }
            if (gg.isBack(raw)) {
                playClickSound(p);
                if (gg.hasActiveRecipient()) {
                    core.shop.setGiftRecipient(p.getName(), null);
                    p.sendMessage(Chat.color("&7Gift mode cleared - buying for yourself again."));
                }
                p.closeInventory();
                if (gg.mode() == GiftPickerGui.Mode.CART) {
                    syncFor(p, () -> { if (p.isOnline()) shop.openCart(p); });
                } else {
                    ShopData.Menu main = ShopService.mainMenu(shop.menus());
                    if (main != null) syncFor(p, () -> { if (p.isOnline()) shop.openMenu(p, main); });
                }
                return;
            }
            String target = gg.playerAt(raw);
            if (target != null) {
                playClickSound(p);
                p.closeInventory();
                shop.selectGiftRecipient(p, target, gg.mode());
            }
            return;
        }
        if (holder instanceof PurchasesGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            PurchasesGui pg = (PurchasesGui) holder;
            int raw = event.getRawSlot();
            if (pg.isPrev(raw)) {
                playClickSound(p);
                syncFor(p, () -> {
                    if (p.isOnline()) p.openInventory(PurchasesGui.build(this, p, pg.targetPlayer(),
                            pg.purchases(), pg.pending(), pg.renewables(), pg.knownFreeSlots(), pg.page() - 1).getInventory());
                });
                return;
            }
            if (pg.isNext(raw)) {
                playClickSound(p);
                syncFor(p, () -> {
                    if (p.isOnline()) p.openInventory(PurchasesGui.build(this, p, pg.targetPlayer(),
                            pg.purchases(), pg.pending(), pg.renewables(), pg.knownFreeSlots(), pg.page() + 1).getInventory());
                });
                return;
            }
            if (pg.isClaim(raw)) {
                playClickSound(p);
                p.closeInventory();
                if (pg.isSelf()) commands.runSelfRedeliver(p);
                else if (p.hasPermission("kantopay.redeliver.others")) commands.redeliver(p, pg.targetPlayer());
                return;
            }
            if (pg.isRenew(raw)) {
                playClickSound(p);
                if (!p.hasPermission("kantopay.renew")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return;
                }
                p.closeInventory();
                shop.renew(p, null);
                return;
            }
            if (pg.isBack(raw)) {
                playClickSound(p);
                p.closeInventory();
                if (pg.isSelf() && p.hasPermission("kantopay.buy")) {
                    ShopData.Menu main = ShopService.mainMenu(shop.menus());
                    if (main != null) syncFor(p, () -> { if (p.isOnline()) shop.openMenu(p, main); });
                }
                return;
            }
            PurchasesGui.Entry entry = pg.entryAt(raw);
            if (entry != null) {
                if (entry.kind == PurchasesGui.Kind.PENDING) {
                    if (pg.isSelf() || p.hasPermission("kantopay.redeliver.others")) {
                        playClickSound(p);
                        p.closeInventory();
                        if (pg.isSelf()) commands.runSelfRedeliver(p);
                        else commands.redeliver(p, pg.targetPlayer());
                    }
                } else if (entry.kind == PurchasesGui.Kind.RENEWABLE && pg.isSelf()) {
                    playClickSound(p);
                    if (!p.hasPermission("kantopay.renew")) {
                        send(p, "no-permission", "&cYou don't have permission.");
                        return;
                    }
                    p.closeInventory();
                    shop.renew(p, entry.productName);
                } else if (entry.kind == PurchasesGui.Kind.PURCHASE && pg.isSelf() && entry.productId != null) {
                    playClickSound(p);
                    if (!canBuy(p)) return;
                    ShopData.CatalogProduct cp = shop.catalog().get(entry.productId);
                    if (cp != null) {
                        if (!cp.variants.isEmpty()) {
                            syncFor(p, () -> { if (p.isOnline()) shop.openVariantMenu(p, cp, null); });
                        } else {
                            p.closeInventory();
                            shop.startPurchase(p, cp.id, null);
                        }
                    }
                }
            }
            return;
        }
        if (holder instanceof AdminGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            if (!p.hasPermission("kantopay.admin")) {
                p.closeInventory();
                send(p, "no-permission", "&cYou don't have permission.");
                return;
            }
            int raw = event.getRawSlot();
            if (raw == AdminGui.STATUS_SLOT) {
                playClickSound(p);
                p.closeInventory();
                if (core.isConnected()) {
                    for (String line : core.statusLines("server", true)) p.sendMessage(Chat.color(line));
                } else {
                    try {
                        SpigotLink.sendSuggest(p, "&eClick here to enter your pairing code: &f/kp setup <code>",
                                "/kp setup ", "&aFill /kp setup in chat");
                    } catch (Throwable ignored) {
                        p.sendMessage(Chat.color("&eRun &f/kp setup <code> &eto connect this server."));
                    }
                }
            } else if (raw == AdminGui.MENUS_SLOT) {
                playClickSound(p);
                if (event.isRightClick()) {
                    p.closeInventory();
                    shop.listMenus(p);
                } else {
                    ShopData.Menu main = ShopService.mainMenu(shop.menus());
                    if (main != null) openLater(p, main);
                    else {
                        p.closeInventory();
                        shop.listProducts(p);
                    }
                }
            } else if (raw == AdminGui.ITEMS_SLOT) {
                playClickSound(p);
                if (!p.hasPermission("kantopay.item")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return;
                }
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(ItemBrowserGui.build(this, p, 0).getInventory()); });
            } else if (raw == AdminGui.RELOAD_SLOT) {
                playClickSound(p);
                p.closeInventory();
                if (event.isRightClick()) {
                    core.reloadConfigOnly(line -> p.sendMessage(Chat.color(line)));
                } else {
                    core.reload(line -> p.sendMessage(Chat.color(line)));
                    send(p, "reload-done", "&aReloaded, checking the connection...");
                }
            } else if (raw == AdminGui.CELEBRATE_SLOT) {
                playClickSound(p);
                p.closeInventory();
                core.previewCelebration(p.getName(), null, line -> p.sendMessage(Text.fit(line)));
            } else if (raw == AdminGui.DOCTOR_SLOT) {
                playClickSound(p);
                p.closeInventory();
                send(p, "doctor-running", "&7Running KantoPay self-diagnostics...");
                core.doctorLines(lines -> {
                    for (String line : lines) p.sendMessage(Chat.color(line));
                });
            } else if (raw == AdminGui.SIGN_SLOT) {
                playClickSound(p);
                p.closeInventory();
                ItemStack sign = MenuGui.baseItem("OAK_SIGN", Material.PAPER);
                for (ItemStack rest : p.getInventory().addItem(sign).values()) {
                    p.getWorld().dropItemNaturally(p.getLocation(), rest);
                }
                p.sendMessage(Chat.color("&6=== KantoPay Signs ==="));
                p.sendMessage(Chat.color("&7Shop: &f[KantoPay] &7(or &f[Shop]&7) / line 2: blank, menu, product, cart, gift, purchases, claim, top"));
                p.sendMessage(Chat.color("&7Live wall: &f[KP Top] &7/ &f[KP Recent] &7/ &f[KP Goal] &7(line 2: rank 1-10; place a head above/behind)"));
            } else if (raw == AdminGui.DELIVERIES_SLOT) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(DeliveriesLogGui.build(this, p).getInventory()); });
            } else if (raw == AdminGui.LOOKUP_SLOT) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(StaffLookupGui.build(this, p, 0).getInventory()); });
            } else if (raw == AdminGui.GOALBAR_SLOT) {
                playClickSound(p);
                if (!bossBars.supported()) {
                    p.sendMessage(Chat.color("&cBossBars require Minecraft 1.9 or newer."));
                    return;
                }
                boolean nowOn = bossBars.toggleGoalBar();
                p.sendMessage(Chat.color("&6Store Goal BossBar: " + (nowOn ? "&aON" : "&cOFF")));
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(AdminGui.build(this, p).getInventory()); });
            }
            return;
        }
        if (holder instanceof TopGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            int raw = event.getRawSlot();
            if (raw == TopGui.REFRESH_SLOT) {
                playClickSound(p);
                if (!shop.checkActionCooldown(p)) return;
                p.sendMessage(Chat.color("&7Refreshing leaderboard..."));
                core.stats.fetchServerWideAsync(() -> syncFor(p, () -> {
                    if (p.isOnline()) p.openInventory(TopGui.build(this, p).getInventory());
                }));
            } else if (raw == TopGui.BACK_SLOT || raw == TopGui.STORE_SLOT) {
                playClickSound(p);
                if (!p.hasPermission("kantopay.buy")) {
                    p.closeInventory();
                    return;
                }
                ShopData.Menu main = ShopService.mainMenu(shop.menus());
                if (main != null) openLater(p, main);
                else {
                    p.closeInventory();
                    shop.listProducts(p);
                }
            }
            return;
        }
        if (holder instanceof DeliveriesLogGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            if (!p.hasPermission("kantopay.admin")) {
                p.closeInventory();
                send(p, "no-permission", "&cYou don't have permission.");
                return;
            }
            DeliveriesLogGui dg = (DeliveriesLogGui) holder;
            int raw = event.getRawSlot();
            if (dg.isBack(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(AdminGui.build(this, p).getInventory()); });
                return;
            }
            if (dg.isRefresh(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(DeliveriesLogGui.build(this, p).getInventory()); });
                return;
            }
            AuditLog.Entry entry = dg.entryAt(raw);
            if (entry != null && entry.player != null && !entry.player.isEmpty()) {
                playClickSound(p);
                p.closeInventory();
                if (entry.failed && !event.isRightClick()) {
                    commands.redeliver(p, entry.player);
                } else {
                    commands.showPurchases(p, entry.player);
                }
            }
            return;
        }
        if (holder instanceof StaffLookupGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            if (!p.hasPermission("kantopay.admin")) {
                p.closeInventory();
                send(p, "no-permission", "&cYou don't have permission.");
                return;
            }
            StaffLookupGui sg = (StaffLookupGui) holder;
            int raw = event.getRawSlot();
            if (sg.isPrev(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(StaffLookupGui.build(this, p, sg.page() - 1).getInventory()); });
                return;
            }
            if (sg.isNext(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(StaffLookupGui.build(this, p, sg.page() + 1).getInventory()); });
                return;
            }
            if (sg.isOffline(raw)) {
                playClickSound(p);
                p.closeInventory();
                shop.startStaffLookupPrompt(p);
                return;
            }
            if (sg.isBack(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(AdminGui.build(this, p).getInventory()); });
                return;
            }
            String target = sg.playerAt(raw);
            if (target != null) {
                playClickSound(p);
                p.closeInventory();
                if (event.isShiftClick()) {
                    core.lookupPlayer(target, lines -> {
                        for (String line : lines) p.sendMessage(Chat.color(line));
                    });
                } else if (event.isRightClick()) {
                    commands.redeliver(p, target);
                } else {
                    commands.showPurchases(p, target);
                }
            }
            return;
        }
        if (holder instanceof ItemBrowserGui) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player) || outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            if (!p.hasPermission("kantopay.item")) {
                p.closeInventory();
                send(p, "no-permission", "&cYou don't have permission.");
                return;
            }
            ItemBrowserGui ib = (ItemBrowserGui) holder;
            int raw = event.getRawSlot();
            if (ib.isPrev(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(ItemBrowserGui.build(this, p, ib.page() - 1).getInventory()); });
                return;
            }
            if (ib.isNext(raw)) {
                playClickSound(p);
                syncFor(p, () -> { if (p.isOnline()) p.openInventory(ItemBrowserGui.build(this, p, ib.page() + 1).getInventory()); });
                return;
            }
            if (ib.isBack(raw)) {
                playClickSound(p);
                if (p.hasPermission("kantopay.admin")) {
                    syncFor(p, () -> { if (p.isOnline()) p.openInventory(AdminGui.build(this, p).getInventory()); });
                } else {
                    p.closeInventory();
                }
                return;
            }
            if (ib.isImport(raw)) {
                playClickSound(p);
                p.closeInventory();
                try {
                    SpigotLink.sendSuggest(p, "&aHold the item in your hand, then run: &f/kp item import <id>",
                            "/kp item import ", "&aPrefill /kp item import");
                } catch (Throwable ignored) {
                    p.sendMessage(Chat.color("&aHold the item in your hand, then run: &f/kp item import <id>"));
                }
                return;
            }
            if (ib.isSync(raw)) {
                playClickSound(p);
                p.closeInventory();
                core.items.syncWithServer(msg -> {
                    if (msg != null && !msg.isEmpty()) p.sendMessage(Chat.color(msg));
                });
                return;
            }
            String id = ib.itemIdAt(raw);
            if (id != null) {
                playClickSound(p);
                if (event.isShiftClick() && event.isRightClick()) {
                    if (!ib.confirmDelete(id)) {
                        p.sendMessage(Chat.color("&eShift-right-click &f" + id + "&e again within 10s to confirm delete."));
                        return;
                    }
                    items.deleteItem(p, id);
                    syncFor(p, () -> { if (p.isOnline()) p.openInventory(ItemBrowserGui.build(this, p, ib.page()).getInventory()); });
                } else if (event.isRightClick()) {
                    p.closeInventory();
                    String cmd = "kantopay item give " + id + " {player}";
                    try {
                        SpigotLink.sendSuggest(p, "&eDashboard command: &f" + cmd + " &7(click to copy to chat)",
                                cmd, "&aFill command in chat bar");
                    } catch (Throwable ignored) {
                        p.sendMessage(Chat.color("&eDashboard command: &f" + cmd));
                    }
                } else {
                    items.giveTo(p, id, p.getName());
                    p.sendMessage(Chat.color("&aGave yourself a copy of &f" + id + "&a."));
                }
            }
            return;
        }
        if (holder instanceof VariantMenu) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player)) return;
            if (outsideTop(event)) return;
            Player p = (Player) event.getWhoClicked();
            VariantMenu vm = (VariantMenu) holder;
            if (vm.isBack(event.getRawSlot())) {
                playClickSound(p);
                ShopData.Menu parent = shop.findById(vm.parentMenuId());
                if (parent != null) {
                    openLater(p, parent);
                } else {
                    p.closeInventory();
                }
                return;
            }
            String variantId = vm.variantAt(event.getRawSlot());
            if (variantId != null) {
                playClickSound(p);
                if (!canBuy(p)) return;
                if (event.isRightClick()) {
                    if (!p.hasPermission("kantopay.cart")) {
                        send(p, "no-permission", "&cYou don't have permission.");
                        return;
                    }
                    ShopData.CatalogProduct cp = shop.catalog().get(vm.productId());
                    if (cp != null) {
                        p.closeInventory();
                        shop.addToCart(p, cp, variantId);
                        return;
                    }
                }
                p.closeInventory();
                shop.startPurchase(p, vm.productId(), variantId);
            }
            return;
        }

        if (!(holder instanceof MenuGui)) return;
        // Lock the menu down: cancel every click (incl. shift-click, hotbar-swap,
        // double-click collect) so nothing can be moved in or out.
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player)) return;
        if (outsideTop(event)) return;
        Player p = (Player) event.getWhoClicked();
        MenuGui gui = (MenuGui) holder;
        ShopData.Slot entry = gui.slotEntry(event.getRawSlot());
        if (entry == null) return; // empty slot / decoration

        if ("product".equals(entry.type) && entry.productId != null) {
            playClickSound(p);
            if (!canBuy(p)) return;
            ShopData.CatalogProduct cp = shop.catalog().get(entry.productId);
            if (cp != null && !cp.variants.isEmpty()) {
                // Product has options - show the chooser instead of buying immediately.
                final String parentId = gui.menu().id;
                syncFor(p, () -> {
                    if (p.isOnline()) shop.openVariantMenu(p, cp, parentId);
                });
            } else if (cp != null && event.isRightClick()) {
                if (!p.hasPermission("kantopay.cart")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return;
                }
                p.closeInventory();
                shop.addToCart(p, cp, null);
            } else {
                p.closeInventory();
                shop.startPurchase(p, entry.productId, null);
            }
        } else if ("menu".equals(entry.type) && entry.menuId != null) {
            playClickSound(p);
            if (!canBuy(p)) return;
            ShopData.Menu target = shop.findById(entry.menuId);
            if (target != null) {
                openLater(p, target);
            } else {
                send(p, "menu-not-found", "&cThat menu is unavailable.");
            }
        } else if ("item".equals(entry.type)) {
            if (entry.action != null && "close".equalsIgnoreCase(entry.action.trim())) {
                runSlotAction(p, entry.action);
                return;
            }
            boolean hasAction = entry.action != null && !entry.action.trim().isEmpty();
            boolean hasCmds = entry.commands != null && !entry.commands.isEmpty();
            if (hasCmds && !canBuy(p)) {
                return;
            }
            if (hasAction && !hasCmds && !p.hasPermission("kantopay.buy")) {
                // Allow permission-checked actions (cart, purchases, claim, top, etc.) to run.
            }
            boolean acted = runSlotAction(p, entry.action);
            if (hasCmds) {
                if (!acted) {
                    playClickSound(p);
                    p.closeInventory();
                }
                shop.runMenuCommands(p, entry.commands);
            }
        }
        // item without action or commands -> decoration, no-op.
    }

    boolean runSlotAction(Player p, String action) {
        if (action == null || action.trim().isEmpty()) return false;
        String act = action.trim().toLowerCase(java.util.Locale.ROOT);
        switch (act) {
            case "close":
                playClickSound(p);
                p.closeInventory();
                return true;
            case "discord_link":
                playClickSound(p);
                p.closeInventory();
                if (!p.hasPermission("kantopay.link")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                shop.linkDiscord(p);
                return true;
            case "store_link":
                playClickSound(p);
                p.closeInventory();
                if (!p.hasPermission("kantopay.buy")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                shop.sendStoreLinkOnly(p);
                return true;
            case "purchases":
                playClickSound(p);
                p.closeInventory();
                commands.runSelfPurchases(p);
                return true;
            case "redeliver":
                playClickSound(p);
                p.closeInventory();
                commands.runSelfRedeliver(p);
                return true;
            case "cart":
                playClickSound(p);
                p.closeInventory();
                if (!p.hasPermission("kantopay.cart")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                syncFor(p, () -> { if (p.isOnline()) shop.openCart(p); });
                return true;
            case "codes":
                playClickSound(p);
                p.closeInventory();
                if (!p.hasPermission("kantopay.buy")) {
                    send(p, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                syncFor(p, () -> { if (p.isOnline()) shop.startCodePrompt(p); });
                return true;
            default:
                return false;
        }
    }

    private static void playClickSound(Player p) {
        try {
            CelebrationEffects.sound(p, "UI_BUTTON_CLICK");
        } catch (Throwable ignored) {
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getInventory().getHolder();
        if (!(holder instanceof KantoPayGui)) return;
        // Cancel any drag that touches the menu, so a non-empty cursor can't drop items
        // into the read-only shop.
        int top = event.getInventory().getSize();
        for (int slot : event.getRawSlots()) {
            if (slot < top) {
                event.setCancelled(true);
                return;
            }
        }
    }

    // Only act on clicks inside the top (menu) inventory.
    //
    // InventoryEvent.getInventory() IS the top inventory (getClickedInventory() is the
    // other one) and has returned the plain Inventory interface since 1.8. Going through
    // getView() instead would drag in InventoryView, whose binary shape changed in the
    // 1.21 era - the one place this plugin would have needed a per-version build.
    private static boolean outsideTop(InventoryClickEvent event) {
        return event.getRawSlot() < 0 || event.getRawSlot() >= event.getInventory().getSize();
    }

    private boolean canBuy(Player p) {
        if (p.hasPermission("kantopay.buy")) return true;
        p.closeInventory();
        send(p, "no-permission", "&cYou don't have permission.");
        return false;
    }

    // Don't open a new inventory inside the click event - schedule it for next tick.
    private void openLater(Player p, ShopData.Menu menu) {
        syncFor(p, () -> {
            if (p.isOnline()) shop.openMenu(p, menu);
        });
    }

    // Commands (delegated)

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return commands.onCommand(sender, command, label, args);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return commands.onTabComplete(sender, command, alias, args);
    }

    // Platform - configuration & identity

    @Override
    public Config config() {
        return configView;
    }

    @Override
    public Config messages() {
        return messagesView;
    }

    @Override
    public Config celebrations() {
        return celebrationsView;
    }

    @Override
    public void reloadConfigs() {
        upgradeFile("config.yml");
        loadMainConfig();
        loadAuxConfigs();
        dynamicCommands.syncMenus(core.shop.menus());
        bossBars.reloadFromConfig();
    }

    // Parse config.yml exactly once per load/reload (instead of Bukkit's reloadConfig() plus a
    // second check parse). Keeping the jar's defaults cached avoids re-reading the resource too,
    // and capturing any parse error tells the seller which line broke instead of saying "no key".
    private void loadMainConfig() {
        if (defaultMainCfg == null) {
            try (InputStream in = getResource("config.yml")) {
                if (in != null) {
                    defaultMainCfg = YamlConfiguration.loadConfiguration(
                            new InputStreamReader(in, StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
            }
        }
        File file = new File(getDataFolder(), "config.yml");
        try {
            YamlConfiguration loaded = new YamlConfiguration();
            loaded.load(file);
            if (defaultMainCfg != null) loaded.setDefaults(defaultMainCfg);
            configError = null;
            mainCfg = loaded;
        } catch (Exception e) {
            configError = YamlConfig.describe(e);
            YamlConfiguration fallback = new YamlConfiguration();
            if (defaultMainCfg != null) fallback.setDefaults(defaultMainCfg);
            mainCfg = fallback;
            getLogger().warning("Could not parse config.yml: " + configError);
        }
    }

    @Override
    public File dataFolder() {
        return getDataFolder();
    }

    // isEnabled() is inherited from JavaPlugin and already satisfies Platform.

    @Override
    public String version() {
        return getDescription().getVersion();
    }

    @Override
    public String mcVersion() {
        try {
            String v = Bukkit.getBukkitVersion();
            if (v == null) return "";
            int dash = v.indexOf('-');
            return dash > 0 ? v.substring(0, dash) : v;
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public boolean writeApiKey(String apiKey) {
        boolean ok = KantoPayCore.writeApiKeyToYaml(new File(getDataFolder(), "config.yml"), apiKey);
        if (ok) {
            if (Bukkit.isPrimaryThread()) reloadConfigs();
            else sync(this::reloadConfigs);
        }
        return ok;
    }

    @Override
    @SuppressWarnings("unchecked")
    public java.util.Collection<String> installedCommandRoots() {
        List<String> out = new ArrayList<>();
        try {
            Object map = Bukkit.getServer().getClass().getMethod("getCommandMap").invoke(Bukkit.getServer());
            if (map == null) return out;
            for (Class<?> c = map.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("knownCommands");
                    f.setAccessible(true);
                    Object raw = f.get(map);
                    if (raw instanceof java.util.Map) {
                        for (Object k : ((java.util.Map<?, ?>) raw).keySet()) {
                            if (k != null) out.add(String.valueOf(k));
                        }
                        return out;
                    }
                } catch (NoSuchFieldException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    @Override
    public boolean writeCommandAllowlist(java.util.Collection<String> roots) {
        boolean ok = KantoPayCore.writeAllowlistToYaml(new File(getDataFolder(), "config.yml"), roots);
        if (ok) {
            if (Bukkit.isPrimaryThread()) reloadConfigs();
            else sync(this::reloadConfigs);
        }
        return ok;
    }

    boolean writeGoalBar(boolean enabled) {
        FileConfiguration current = mainCfg;
        if (current != null) {
            current.set("goal-bar", enabled);
        }
        final File cfgFile = new File(getDataFolder(), "config.yml");
        if (isEnabled()) {
            async(() -> KantoPayCore.writeBooleanToYaml(cfgFile, "goal-bar", enabled));
            return true;
        }
        return KantoPayCore.writeBooleanToYaml(cfgFile, "goal-bar", enabled);
    }

    @Override
    public String serverType() {
        return cachedServerType;
    }

    private static String detectServerType() {
        if (FoliaScheduler.PRESENT) return "Folia";
        if (hasClass("io.papermc.paper.configuration.Configuration") || hasClass("com.destroystokyo.paper.PaperConfig")) {
            return "Paper";
        }
        return hasClass("org.spigotmc.SpigotConfig") ? "Spigot" : "Bukkit";
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public Log log() {
        return log;
    }

    // Load messages.yml and celebrations.yml, writing the bundled default on first run. Called
    // on enable and /kantopay reload. (Menus + catalog come from the API, not a file.)
    void loadAuxConfigs() {
        messagesCfg = loadBundled("messages.yml");
        celebrationsCfg = loadBundled("celebrations.yml");
    }

    private FileConfiguration loadBundled(String name) {
        File f = new File(getDataFolder(), name);
        if (!f.exists()) saveResource(name, false);
        else upgradeFile(name);
        return YamlConfiguration.loadConfiguration(f);
    }

    // A file from an older version is rewritten in this version's layout, every setting kept
    // and the old copy saved beside it (see ConfigUpgrade). Once it is current this does nothing.
    // Only config.yml has the jar's copy behind it (reloadConfig sets it as the defaults), which
    // decides what a list the owner's file lacks reads as.
    private void upgradeFile(String name) {
        ConfigUpgrade.run(new File(getDataFolder(), name).toPath(), getResource(name), version(),
                "config.yml".equals(name), log);
    }

    // Platform - scheduling

    // Folia has no Bukkit scheduler (every call throws); see FoliaScheduler.

    @Override
    public void async(Runnable task) {
        if (!isEnabled()) return;
        if (FoliaScheduler.PRESENT) FoliaScheduler.async(this, task);
        else Bukkit.getScheduler().runTaskAsynchronously(this, task);
    }

    @Override
    public void sync(Runnable task) {
        if (!isEnabled()) return;
        if (FoliaScheduler.PRESENT) FoliaScheduler.global(this, task);
        else Bukkit.getScheduler().runTask(this, task);
    }

    @Override
    public Task asyncLater(Runnable task, long delayTicks) {
        if (!isEnabled()) return () -> {};
        if (FoliaScheduler.PRESENT) return FoliaScheduler.asyncLater(this, task, delayTicks);
        final BukkitTask t = Bukkit.getScheduler().runTaskLaterAsynchronously(this, task, Math.max(1L, delayTicks));
        return t::cancel;
    }

    @Override
    public void syncLater(Runnable task, long delayTicks) {
        if (!isEnabled()) return;
        if (FoliaScheduler.PRESENT) FoliaScheduler.globalLater(this, task, delayTicks);
        else Bukkit.getScheduler().runTaskLater(this, task, Math.max(1L, delayTicks));
    }

    void syncFor(Player player, Runnable task) {
        syncFor(player, task, null);
    }

    void syncFor(Player player, Runnable task, Runnable retired) {
        if (!isEnabled()) return;
        if (FoliaScheduler.PRESENT) FoliaScheduler.entity(this, player, task, retired);
        else Bukkit.getScheduler().runTask(this, task);
    }

    void syncForLocation(org.bukkit.Location loc, Runnable task) {
        if (!isEnabled()) return;
        if (FoliaScheduler.PRESENT) FoliaScheduler.region(this, loc, task);
        else Bukkit.getScheduler().runTask(this, task);
    }

    // Platform - players

    @Override
    public boolean isOnline(String player) {
        return player != null && Bukkit.getPlayerExact(player) != null;
    }

    // Number of empty main-inventory slots (36 storage slots; excludes armor/offhand).
    // getStorageContents() is 1.9+; on 1.8 fall back to getContents() (the 36 main slots).
    // Never returns -1 here: a server can always look, so "offline" reads as no room.
    @Override
    public int freeSlots(String player) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        if (p == null) return 0;
        ItemStack[] contents;
        try {
            contents = p.getInventory().getStorageContents();
        } catch (Throwable t) {
            contents = p.getInventory().getContents();
        }
        int free = 0;
        for (ItemStack it : contents) {
            if (it == null || it.getType() == Material.AIR) {
                free++;
            }
        }
        return free;
    }

    @Override
    public boolean requiresAsyncSlotCheck() {
        return FoliaScheduler.PRESENT;
    }

    @Override
    public void checkSlots(String playerName, IntConsumer callback) {
        if (callback == null) return;
        Player p = playerName == null ? null : Bukkit.getPlayerExact(playerName);
        if (p == null) {
            callback.accept(0);
            return;
        }
        syncFor(p, () -> callback.accept(p.isOnline() ? freeSlots(playerName) : 0), () -> callback.accept(0));
    }

    @Override
    public String playerUuid(String player) {
        if (player == null) return null;
        Player p = Bukkit.getPlayerExact(player);
        return p == null ? null : p.getUniqueId().toString();
    }

    @Override
    public List<String> onlinePlayerNames() {
        List<String> names = new ArrayList<>();
        try {
            for (Player p : Bukkit.getOnlinePlayers()) {
                names.add(p.getName());
            }
        } catch (Throwable ignored) {
            // A server whose getOnlinePlayers() has a different binary shape: the stats
            // refresh for online players is cosmetic, so an empty list is the safe answer.
            return Collections.emptyList();
        }
        return names;
    }

    @Override
    public double[] recentTps() {
        try {
            Object srv = Bukkit.getServer();
            Object res = srv.getClass().getMethod("getTPS").invoke(srv);
            if (res instanceof double[]) return (double[]) res;
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Override
    public double averageMspt() {
        try {
            Object srv = Bukkit.getServer();
            Object res = srv.getClass().getMethod("getAverageTickTime").invoke(srv);
            if (res instanceof Number) return ((Number) res).doubleValue();
        } catch (Throwable ignored) {
        }
        return Double.NaN;
    }

    @Override
    public String playerLocale(String player) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        if (p == null) return null;
        try {
            Object loc = p.getClass().getMethod("locale").invoke(p);
            if (loc != null) return loc.toString();
        } catch (Throwable ignored) {
        }
        try {
            Object loc = p.getClass().getMethod("getLocale").invoke(p);
            if (loc != null) return loc.toString();
        } catch (Throwable ignored) {
        }
        return null;
    }

    // MiniMessage via Paper's Adventure when it looks like MiniMessage and Adventure is
    // present, else RichText: '&' codes plus the MiniMessage subset it knows, so a gradient
    // still renders on Spigot and CraftBukkit (as the nearest colors before 1.16). A no-op
    // for an offline player.
    @Override
    public void sendMessage(String player, String text) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        if (p == null || text == null) return;
        if (Chat.looksLikeMiniMessage(text)) {
            if (!adventureChecked) {
                synchronized (KantoPayPlugin.class) {
                    if (!adventureChecked) {
                        try {
                            Class<?> mmCls = Class.forName("net.kyori.adventure.text.minimessage.MiniMessage");
                            Class<?> compCls = Class.forName("net.kyori.adventure.text.Component");
                            MM_INSTANCE = mmCls.getMethod("miniMessage");
                            MM_DESERIALIZE = mmCls.getMethod("deserialize", String.class);
                            PLAYER_SEND_COMPONENT = Player.class.getMethod("sendMessage", compCls);
                        } catch (Throwable ignored) {
                        }
                        adventureChecked = true;
                    }
                }
            }
            if (MM_INSTANCE != null && MM_DESERIALIZE != null && PLAYER_SEND_COMPONENT != null) {
                try {
                    Object mm = MM_INSTANCE.invoke(null);
                    Object component = MM_DESERIALIZE.invoke(mm, text);
                    PLAYER_SEND_COMPONENT.invoke(p, component);
                    return;
                } catch (Throwable ignored) {
                }
            }
        }
        p.sendMessage(Text.fit(RichText.toLegacy(text)));
    }

    @Override
    public void broadcast(String legacyText) {
        String msg = Text.fit(legacyText);
        if (!FoliaScheduler.PRESENT) {
            Bukkit.broadcastMessage(msg);
            return;
        }
        // On Folia (1.21.4, in the compat harness) Bukkit.broadcastMessage reached the console but
        // not the players, so every sale announcement vanished. Sending to each player who may
        // receive broadcasts is what broadcastMessage does elsewhere - the same permission, so a
        // player who opted out stays out - and a chat line is safe from any region thread.
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission(org.bukkit.Server.BROADCAST_CHANNEL_USERS)) p.sendMessage(msg);
        }
        getLogger().info(msg.replaceAll("§x(§[0-9a-fA-F]){6}|§[0-9a-fk-orA-FK-OR]", ""));
    }

    // The world work runs where the player lives (main thread; on Folia their region), so this
    // is safe from the dispatch thread. A player who leaves before it runs gets nothing, and
    // no failure in here reaches the caller.
    @Override
    public void celebrate(String player, Celebrations.Effects fx) {
        if (player == null || fx == null) return;
        try {
            Player p = Bukkit.getPlayerExact(player);
            if (p == null) return;
            syncFor(p, () -> {
                if (p.isOnline()) CelebrationEffects.play(this, p, fx);
            });
        } catch (Throwable t) {
            getLogger().fine("Celebration for " + player + " skipped: " + t);
        }
    }

    // The same lookup a celebration's own sound uses: a Bukkit Sound name under any of its
    // names across versions, or a namespaced id. catch Throwable, not Exception: a name this
    // version lacks must skip the sound while keeping the message that preceded it.
    @Override
    public void playSoundAll(String soundName) {
        if (soundName == null || soundName.isEmpty()) return;
        try {
            if (FoliaScheduler.PRESENT) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    syncFor(p, () -> {
                        if (p.isOnline()) {
                            try {
                                CelebrationEffects.sound(p, soundName);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
            } else {
                sync(() -> {
                    for (Player p : Bukkit.getOnlinePlayers()) {
                        try {
                            CelebrationEffects.sound(p, soundName);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
            // Unknown sound name for this server version - skip silently.
        }
    }

    @Override
    public void notifyStaff(String legacyText) {
        String msg = Chat.color(legacyText);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission("kantopay.notify")) p.sendMessage(msg);
        }
    }

    @Override
    public boolean isStaff(String player) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        return p != null && p.hasPermission("kantopay.notify");
    }

    @Override
    public boolean isAdmin(String player) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        return p != null && p.hasPermission("kantopay.admin");
    }

    @Override
    public void sendSetupNudge(String player, String legacyText) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        if (p == null) return;
        boolean bedrock = core.crossplay.isBedrock(p.getName(), p.getUniqueId().toString());
        if (!bedrock) {
            try {
                SpigotLink.sendSuggest(p, legacyText + " &e[Click]", "/kp setup ",
                        "&aClick to enter your pairing code or API key");
                return;
            } catch (Throwable ignored) {
            }
        }
        p.sendMessage(Chat.color(legacyText));
    }

    @Override
    public void sendClickableCommand(String player, String legacyText, String command, String hover) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        if (p == null || legacyText == null) return;
        boolean bedrock = core.crossplay.isBedrock(p.getName(), p.getUniqueId().toString());
        if (!bedrock && command != null && !command.isEmpty()) {
            try {
                SpigotLink.sendCommand(p, legacyText, command, hover);
                return;
            } catch (Throwable ignored) {
            }
        }
        p.sendMessage(Chat.color(legacyText));
    }

    @Override
    public void sendClickableUrl(String player, String legacyText, String url) {
        Player p = player == null ? null : Bukkit.getPlayerExact(player);
        if (p == null || legacyText == null) return;
        if (!Chat.isHttpUrl(url)) {
            p.sendMessage(Chat.color(legacyText));
            return;
        }
        boolean bedrock = core.crossplay.isBedrock(p.getName(), p.getUniqueId().toString());
        if (!bedrock) {
            try {
                SpigotLink.send(p, legacyText, url);
                return;
            } catch (Throwable ignored) {
            }
        }
        p.sendMessage(Chat.color(legacyText));
    }

    @Override
    public void onGgWaveStart(String buyer, int seconds, String targetPlayerOnly) {
        bossBars.startGgWave(buyer, seconds, targetPlayerOnly);
    }

    @Override
    public void onGgWaveCheer(int count) {
        bossBars.updateGgCheer(count);
    }

    @Override
    public void onGgWaveEnd() {
        bossBars.endGgWave();
    }

    @Override
    public boolean needsStats() {
        return leaderboardSigns.hasSigns() || bossBars.isGoalBarEnabled();
    }

    @Override
    public void onStatsUpdated() {
        leaderboardSigns.refreshAll();
        bossBars.refreshGoalBar();
    }

    @Override
    public void onDeliveryRecorded(String player, String product, String command, String transaction,
                                   boolean delivered, boolean testMode, String error) {
        try {
            Bukkit.getPluginManager().callEvent(new dev.lonaldeo.kantopay.api.KantoPayDeliveryEvent(
                    player, product, command, transaction, delivered, testMode, error));
        } catch (Throwable t) {
            // A listener's failure is theirs; the delivery is already done and recorded.
            getLogger().warning("KantoPayDeliveryEvent listener threw: " + t);
        }
    }

    @Override
    public void onRemovalRecorded(String player, String product, String command, String transaction,
                                  String reason, boolean removed, String error) {
        try {
            Bukkit.getPluginManager().callEvent(new dev.lonaldeo.kantopay.api.KantoPayRemovalEvent(
                    player, product, command, transaction, reason, removed, error));
        } catch (Throwable t) {
            getLogger().warning("KantoPayRemovalEvent listener threw: " + t);
        }
    }

    @Override
    public boolean hasShop() {
        return true;
    }

    @Override
    public boolean hasPlaceholders() {
        return placeholders != null || miniPlaceholders != null;
    }

    @Override
    public void onMenusUpdated(List<ShopData.Menu> menus) {
        dynamicCommands.syncMenus(menus);
    }

    @Override
    public void dismissQrMap(String player) {
        qrMap.dismiss(player);
    }

    String expandPapi(Player viewer, String text) {
        if (placeholders == null || viewer == null || text == null || !text.contains("%")) return text;
        try {
            return KantoPayPlaceholders.setPlaceholders(viewer, text);
        } catch (Throwable ignored) {
            return text;
        }
    }

    @Override
    public String dynamicCommandPlugin() {
        try {
            org.bukkit.plugin.PluginManager pm = Bukkit.getPluginManager();
            for (String name : DYNAMIC_COMMAND_PLUGINS) {
                if (pm.isPluginEnabled(name)) return name;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Override
    public String resolveDeliveryPlayer(String player, String floodgatePrefix) {
        if (player == null || player.isEmpty()) return player;
        if (Bukkit.getPlayerExact(player) != null) return player;
        String pfx = (floodgatePrefix != null && !floodgatePrefix.isEmpty())
                ? floodgatePrefix
                : Floodgate.prefix();
        if (pfx == null || pfx.isEmpty() || player.startsWith(pfx)) return player;
        String underscored = player.replace(' ', '_');
        Player onlinePrefixed = Bukkit.getPlayerExact(pfx + player);
        if (onlinePrefixed != null) return onlinePrefixed.getName();
        if (!underscored.equals(player)) {
            onlinePrefixed = Bukkit.getPlayerExact(pfx + underscored);
            if (onlinePrefixed != null) return onlinePrefixed.getName();
        }
        String cached = recentBedrockByBareName.get(player.toLowerCase(java.util.Locale.ROOT));
        return cached != null ? cached : player;
    }

    // Bukkit's API has no "does this command exist", but every CraftServer since 1.8 has a public
    // getCommandMap() (Paper later made it API), and that map is exactly what dispatch looks in.
    @Override
    public String cannotRun(String command) {
        String root = command.trim().split("\\s+", 2)[0];
        try {
            Object map = Bukkit.getServer().getClass().getMethod("getCommandMap").invoke(Bukkit.getServer());
            org.bukkit.command.CommandMap cm = (org.bukkit.command.CommandMap) map;
            if (cm.getCommand(root) != null
                    || cm.getCommand(root.toLowerCase(java.util.Locale.ROOT)) != null) {
                return null;
            }
        } catch (Throwable t) {
            return null; // no way to look on this server: dispatch as before
        }
        String dyn = dynamicCommandPlugin();
        if (dyn != null) {
            String key = root.toLowerCase(java.util.Locale.ROOT);
            if (warnedDynamicRoots.size() < 64 && warnedDynamicRoots.add(key)) {
                getLogger().info("/" + root + " is not in CommandMap, but " + dyn
                        + " is installed - dispatching it so custom aliases can run.");
            }
            return null;
        }
        return CommandSafety.noSuchCommand(root);
    }

    @Override
    public boolean dispatchConsole(String command) {
        return Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
    }

    @Override
    public boolean dispatchAsync(String command, java.util.function.BiConsumer<Boolean, String> onComplete) {
        if (!FoliaScheduler.PRESENT) return false;
        String clean = CommandSafety.stripSlashes(command);
        if (!CommandSafety.isItemGive(clean)) return false;
        String[] parts = clean.split("\\s+");
        if (parts.length < 5) {
            onComplete.accept(false, "Malformed item give command: " + clean);
            return true;
        }
        String id = parts[3];
        String playerName = parts[4];
        Player target = Bukkit.getPlayerExact(playerName);
        if (target == null) {
            onComplete.accept(false, "Player '" + playerName + "' is not online");
            return true;
        }
        items.giveToAsync(target, id, "delivery", onComplete);
        return true;
    }

    // Chat helpers used by the Spigot-side shells

    // Resolve a configurable message from messages.yml, else the built-in default.
    String text(String key, String def) {
        return core.text(key, def);
    }

    // Send a configurable message. An empty template ("") silences it.
    void send(CommandSender to, String key, String def, String... pairs) {
        String t = text(key, def);
        if (t == null || t.isEmpty()) return;
        to.sendMessage(Chat.color(Chat.fmt(t, pairs)));
    }

    // Send a clickable chat link (opens the URL on click) via Spigot components, so the
    // player taps it instead of copying. Falls back to plain text where bungee-chat is
    // missing (CraftBukkit) - see SpigotLink for why the component code is not inline here.
    // The label is configurable; the URL is never color-translated.
    //
    // A Bedrock player (Geyser) gets the plain form too: Bedrock chat cannot click, so a
    // label alone would leave them nothing to open and no way to pay. The address itself
    // they can at least read and type into a browser.
    void sendLink(Player p, String label, String url) {
        if (!Chat.isHttpUrl(url)) return;
        if (!core.crossplay.isBedrock(p.getName(), p.getUniqueId().toString())) {
            try {
                SpigotLink.send(p, label, url);
                return;
            } catch (Throwable t) {
                // Fall through to plain text (auto-linkified by most Java clients).
            }
        }
        p.sendMessage(Chat.color(label) + " §f" + url);
    }

    // Placeholder frontends

    /*
     * Register with whichever placeholder plugins are actually installed - both, either,
     * or neither.
     *
     * The guard is what makes MiniPlaceholders free: its classes (and Adventure) do not
     * exist on a 1.8 server, but the JVM only resolves KantoPayMiniPlaceholders when the
     * plugin is present, so the reference is never followed there. catch(Throwable) rather
     * than Exception, because the failure mode for a missing class is NoClassDefFoundError.
     */
    private void registerPlaceholders() {
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                KantoPayPlaceholders exp = new KantoPayPlaceholders(this);
                exp.register();
                placeholders = exp;
                getLogger().info("Registered PlaceholderAPI expansion (%kantopay_...%).");
            } catch (Throwable t) {
                getLogger().warning("PlaceholderAPI present but expansion registration failed: " + t.getMessage());
            }
        }
        if (Bukkit.getPluginManager().getPlugin("MiniPlaceholders") != null) {
            try {
                miniPlaceholders = KantoPayMiniPlaceholders.register(core, version());
                getLogger().info("Registered MiniPlaceholders expansion (<kantopay_...>).");
            } catch (Throwable t) {
                getLogger().warning("MiniPlaceholders present but expansion registration failed: " + t.getMessage());
            }
        }
    }

    private void unregisterPlaceholders() {
        // Each block is only reached when that registration succeeded, so the types are
        // known to be present.
        if (placeholders != null) {
            try {
                ((me.clip.placeholderapi.expansion.PlaceholderExpansion) placeholders).unregister();
            } catch (Throwable ignored) {
                // PAPI may already be gone during shutdown - nothing to do.
            } finally {
                placeholders = null;
            }
        }
        if (miniPlaceholders != null) {
            try {
                KantoPayMiniPlaceholders.unregister(miniPlaceholders);
            } catch (Throwable ignored) {
                // Likewise.
            } finally {
                miniPlaceholders = null;
            }
        }
    }

    // Adapters

    // A Platform.Config over a live Bukkit FileConfiguration. The supplier is consulted on
    // every call, so reloadConfig() is observed without re-wrapping.
    private static final class BukkitConfig implements Config {
        private final Supplier<FileConfiguration> cfg;
        private final Supplier<String> readError;

        BukkitConfig(Supplier<FileConfiguration> cfg, Supplier<String> readError) {
            this.cfg = cfg;
            this.readError = readError;
        }

        @Override public String readError() {
            return readError.get();
        }

        private FileConfiguration c() {
            return cfg.get();
        }

        @Override public String getString(String path, String def) {
            FileConfiguration c = c();
            if (c == null) return def;
            String v = c.getString(path, def);
            return v == null ? def : v;
        }

        @Override public boolean getBoolean(String path, boolean def) {
            FileConfiguration c = c();
            return c == null ? def : c.getBoolean(path, def);
        }

        @Override public int getInt(String path, int def) {
            FileConfiguration c = c();
            return c == null ? def : c.getInt(path, def);
        }

        @Override public double getDouble(String path, double def) {
            FileConfiguration c = c();
            return c == null ? def : c.getDouble(path, def);
        }

        @Override public List<String> getStringList(String path) {
            FileConfiguration c = c();
            return c == null ? Collections.<String>emptyList() : c.getStringList(path);
        }
    }

    private final class BukkitLog implements Log {
        @Override public void info(String msg) { getLogger().info(msg); }
        @Override public void warning(String msg) { getLogger().warning(msg); }
        @Override public void warning(String msg, Throwable t) { getLogger().log(Level.WARNING, msg, t); }
        @Override public void severe(String msg) { getLogger().severe(msg); }
        @Override public void fine(String msg) { getLogger().fine(msg); }
    }
}
