package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Platform-independent shop cache and checkout/linking engine: fetches {@code /menus} and
 * {@code /products/catalog}, resolves product/menu queries, creates orders via
 * {@code POST /server/checkout} (falling back to {@code POST /payments/from-product}),
 * quotes coupons/gift-cards/typo-guards via {@code POST /server/quote}, decodes QR Ph maps off the
 * game thread, and issues Discord/store links via {@code POST /players/link}.
 */
public final class ShopEngine {

    private static final long BUY_DEDUPE_WINDOW_MS = 120_000L;
    private static final long SHOP_REFRESH_MS = 300_000L;
    private static final long SHOP_RETRY_MS = 30_000L;
    private static final int BUY_DEDUPE_CAP = 2000;
    private static final String MENUS_CACHE_FILE = "menus-cache.json";

    static final class CartItem {
        final String productId;
        final String variantId;
        int quantity;

        CartItem(String productId, String variantId, int quantity) {
            this.productId = productId;
            this.variantId = variantId;
            this.quantity = quantity;
        }
    }

    static final class BuyerSession {
        volatile String promoCode;
        volatile boolean promoFromLink;
        volatile String giftCardCode;
        volatile String giftRecipient;
        final List<CartItem> cart = new ArrayList<>();
    }

    private final KantoPayCore core;
    private final Map<String, Long> buyFirstSeen = new ConcurrentHashMap<>();
    private final Map<String, BuyerSession> sessions = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger epoch = new java.util.concurrent.atomic.AtomicInteger(0);
    private static final int MAX_SESSIONS = 1024;

    private static final Set<String> RESERVED_BUY_CMDS = new HashSet<>(Arrays.asList(
            "kantopay", "kp", "kpbuy", "purchases", "redeliver", "renew", "gift",
            "status", "doctor", "setup", "products", "link", "reload", "menus",
            "sendlink", "test-delivery", "item", "celebrate", "help", "stop",
            "op", "deop", "plugins", "pl", "version", "ver", "list", "say",
            "tell", "msg", "gamemode", "give", "tp"
    ));

    private volatile List<ShopData.Menu> menus = Collections.emptyList();
    private volatile Map<String, ShopData.CatalogProduct> catalog = Collections.emptyMap();
    private volatile String remoteBuyCommand = null;
    private volatile String menusEtag;
    private volatile String catalogEtag;
    private volatile long fetchedAt = 0;
    private volatile long triedAt = 0;
    private final AtomicBoolean fetching = new AtomicBoolean(false);
    private final AtomicBoolean forceRefresh = new AtomicBoolean(false);
    private volatile Set<String> lastProblems = Collections.emptySet();

    ShopEngine(KantoPayCore core) {
        this.core = core;
    }

    BuyerSession session(String playerName) {
        if (playerName == null || playerName.isEmpty()) return new BuyerSession();
        String key = playerName.toLowerCase(Locale.ROOT);
        BuyerSession existing = sessions.get(key);
        if (existing != null) return existing;
        if (sessions.size() >= MAX_SESSIONS) {
            sessions.entrySet().removeIf(e -> !core.platform.isOnline(e.getKey()));
            if (sessions.size() >= MAX_SESSIONS) {
                java.util.Iterator<String> it = sessions.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        return sessions.computeIfAbsent(key, k -> new BuyerSession());
    }

    BuyerSession existingSession(String playerName) {
        if (playerName == null || playerName.isEmpty()) return null;
        return sessions.get(playerName.toLowerCase(Locale.ROOT));
    }

    void stop() {
        epoch.incrementAndGet();
        fetching.set(false);
        forceRefresh.set(false);
        sessions.clear();
        buyFirstSeen.clear();
    }

    void forgetPlayer(String playerName) {
        if (playerName == null || playerName.isEmpty()) return;
        String lower = playerName.toLowerCase(Locale.ROOT);
        sessions.remove(lower);
        clearBuyWindow(lower);
    }

    private void clearBuyWindow(String playerName) {
        if (playerName == null || playerName.isEmpty()) return;
        String lower = playerName.toLowerCase(Locale.ROOT);
        buyFirstSeen.keySet().removeIf(k -> k.startsWith(lower + ":") || k.startsWith(lower + "|"));
    }

    String cacheStatus() {
        return menus.size() + " menu(s), " + catalog.size() + " product(s)"
                + (menusEtag != null || catalogEtag != null ? " (ETag active)" : "");
    }

    void setGiftRecipient(String playerName, String recipient) {
        BuyerSession s = session(playerName);
        if (recipient == null || recipient.trim().isEmpty()) {
            s.giftRecipient = null;
        } else {
            s.giftRecipient = recipient.trim();
        }
    }

    private static double parsePrice(ShopData.CatalogProduct p) {
        if (p == null) return 0.0;
        String raw = (p.effectiveAmount != null && !p.effectiveAmount.isEmpty()) ? p.effectiveAmount : p.amount;
        if (raw == null || raw.isEmpty()) return 0.0;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    boolean addToCart(String playerName, String productId, String variantId) {
        if (playerName == null || playerName.isEmpty() || productId == null || productId.isEmpty()) return false;
        BuyerSession s = session(playerName);
        String normVar = (variantId == null || variantId.trim().isEmpty()) ? null : variantId.trim();
        synchronized (s.cart) {
            for (CartItem item : s.cart) {
                boolean sameProd = productId.equals(item.productId);
                boolean sameVar = normVar == null ? item.variantId == null : normVar.equals(item.variantId);
                if (sameProd && sameVar) {
                    item.quantity = Math.min(99, item.quantity + 1);
                    clearBuyWindow(playerName);
                    if (core.analytics != null) {
                        ShopData.CatalogProduct prod = catalog.get(productId);
                        core.analytics.trackCartAdd(playerName, productId, prod != null ? prod.name : productId, 1, parsePrice(prod));
                    }
                    return true;
                }
            }
            if (s.cart.size() >= 18) return false;
            s.cart.add(new CartItem(productId, normVar, 1));
            clearBuyWindow(playerName);
            if (core.analytics != null) {
                ShopData.CatalogProduct prod = catalog.get(productId);
                core.analytics.trackCartAdd(playerName, productId, prod != null ? prod.name : productId, 1, parsePrice(prod));
            }
            return true;
        }
    }

    boolean adjustCartQty(String playerName, int index, int delta) {
        BuyerSession s = existingSession(playerName);
        if (s == null) return false;
        synchronized (s.cart) {
            if (index < 0 || index >= s.cart.size()) return false;
            CartItem item = s.cart.get(index);
            int next = item.quantity + delta;
            if (next <= 0) {
                s.cart.remove(index);
            } else {
                item.quantity = Math.min(99, next);
            }
            clearBuyWindow(playerName);
            return true;
        }
    }

    boolean removeFromCart(String playerName, int index) {
        BuyerSession s = existingSession(playerName);
        if (s == null) return false;
        synchronized (s.cart) {
            if (index < 0 || index >= s.cart.size()) return false;
            s.cart.remove(index);
            clearBuyWindow(playerName);
            return true;
        }
    }

    void clearCart(String playerName) {
        BuyerSession s = existingSession(playerName);
        if (s == null) return;
        synchronized (s.cart) {
            s.cart.clear();
        }
        clearBuyWindow(playerName);
    }

    List<CartItem> cartItems(String playerName) {
        BuyerSession s = existingSession(playerName);
        if (s == null) return Collections.emptyList();
        synchronized (s.cart) {
            List<CartItem> copy = new ArrayList<>(s.cart.size());
            for (CartItem ci : s.cart) {
                copy.add(new CartItem(ci.productId, ci.variantId, ci.quantity));
            }
            return copy;
        }
    }

    int cartCount(String playerName) {
        BuyerSession s = existingSession(playerName);
        if (s == null) return 0;
        synchronized (s.cart) {
            int total = 0;
            for (CartItem ci : s.cart) total += ci.quantity;
            return total;
        }
    }

    public List<ShopData.Menu> menus() {
        return menus;
    }

    /**
     * Resolves which primary shop command should be registered (e.g. {@code "buy"} or {@code "shop"}),
     * or {@code null} when disabled ({@code buy-command: "none"}). Local {@code config.yml} wins
     * over the dashboard setting unless left at {@code "auto"}.
     */
    public String activeBuyCommand() {
        String local = sanitizeBuyCmd(core.platform.config().getString("buy-command", "auto"), true);
        if ("none".equals(local) || "off".equals(local) || "disabled".equals(local)) {
            return null;
        }
        if (local != null && !"auto".equals(local) && !RESERVED_BUY_CMDS.contains(local)) {
            return local;
        }
        String remote = sanitizeBuyCmd(remoteBuyCommand, false);
        if (remote != null && !RESERVED_BUY_CMDS.contains(remote)) {
            return remote;
        }
        return core.connected ? "buy" : null;
    }

    public List<String> activeBuyAliases() {
        String primary = activeBuyCommand();
        List<String> raw = core.platform.config().getStringList("buy-aliases");
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        Set<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            String clean = sanitizeBuyCmd(s, false);
            if (clean == null) continue;
            if (RESERVED_BUY_CMDS.contains(clean) || clean.equals(primary)) continue;
            out.add(clean);
        }
        return new ArrayList<>(out);
    }

    public String displayBuyCommand() {
        String c = activeBuyCommand();
        if (c != null) return "/" + c;
        String local = sanitizeBuyCmd(core.platform.config().getString("buy-command", "auto"), true);
        if ("none".equals(local) || "off".equals(local) || "disabled".equals(local)) {
            return "/kpbuy";
        }
        return "/buy";
    }

    private static String sanitizeBuyCmd(String raw, boolean allowSpecial) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        while (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty()) return null;
        if (allowSpecial && ("auto".equals(s) || "none".equals(s) || "off".equals(s) || "disabled".equals(s))) {
            return s;
        }
        return s.matches("[a-z0-9_-]{1,32}") ? s : null;
    }

    public Map<String, ShopData.CatalogProduct> catalog() {
        return catalog;
    }

    void setCatalogForTest(Map<String, ShopData.CatalogProduct> catalog) {
        this.catalog = catalog == null ? Collections.emptyMap() : catalog;
        this.fetchedAt = System.currentTimeMillis();
    }

    boolean hasCatalogLoaded() {
        return fetchedAt > 0L;
    }

    /** True if any cached shop menu title, slot name, lore, or head uses a {@code %kantopay_...%} placeholder. */
    boolean usesStatsPlaceholders() {
        List<ShopData.Menu> ms = menus;
        if (ms == null || ms.isEmpty()) return false;
        for (ShopData.Menu m : ms) {
            if (containsKantoPlaceholder(m.name)) return true;
            if (m.layout == null) continue;
            for (ShopData.Slot s : m.layout) {
                if (containsKantoPlaceholder(s.name) || containsKantoPlaceholder(s.headOwner)) return true;
                if (s.lore != null) {
                    for (String line : s.lore) {
                        if (containsKantoPlaceholder(line)) return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * True when a shop server benefits from fetching per-player stats on join (either the catalog
     * has not loaded yet, menus embed {@code %kantopay_...%} placeholders, or the catalog has
     * expiring/renewable or cumulative rank-ladder products).
     */
    boolean needsJoinPlayerStats() {
        if (!hasCatalogLoaded() || usesStatsPlaceholders()) return true;
        Map<String, ShopData.CatalogProduct> cat = catalog;
        if (cat == null || cat.isEmpty()) return false;
        for (ShopData.CatalogProduct cp : cat.values()) {
            if (cp == null) continue;
            if (cp.expireDays > 0) return true;
            if (cp.cumulativeGroup != null && !cp.cumulativeGroup.isEmpty()) return true;
        }
        return false;
    }

    private static boolean containsKantoPlaceholder(String s) {
        return s != null && s.toLowerCase(Locale.ROOT).contains("%kantopay_");
    }

    public void refresh() {
        menusEtag = null;
        catalogEtag = null;
        lastProblems = Collections.emptySet();
        forceRefresh.set(true);
        triggerRefresh(true);
    }

    /**
     * Loads the last persisted {@code /menus} JSON from {@code menus-cache.json} if no menus are
     * loaded yet. Used at startup so custom top-level {@code /<menu>} commands register on boot
     * (especially on Minecraft 26.4+, which freezes its command tree at registration time) and
     * {@code /buy} is immediately usable before the first async refresh completes.
     */
    public void loadDiskCache() {
        if (!menus.isEmpty()) return;
        File dir = core.platform.dataFolder();
        if (dir == null) return;
        File cache = new File(dir, MENUS_CACHE_FILE);
        if (!cache.isFile()) return;
        try {
            long len = cache.length();
            if (len <= 0L || len > KantoPayApi.MAX_RESPONSE_BYTES) return;
            String raw = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
            JsonElement root = core.gson().fromJson(raw, JsonElement.class);
            if (root == null || root.isJsonNull()) return;
            List<ShopData.Menu> parsed = ShopData.parseMenus(root);
            remoteBuyCommand = ShopData.parseBuyCommand(root);
            if (!parsed.isEmpty()) {
                menus = Collections.unmodifiableList(parsed);
            }
        } catch (Exception e) {
            core.log().fine("Could not read " + MENUS_CACHE_FILE + ": " + e.getMessage());
        }
    }

    void saveMenusCache(String rawJson) {
        if (rawJson == null || rawJson.isEmpty()) return;
        File dir = core.platform.dataFolder();
        if (dir == null) return;
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File target = new File(dir, MENUS_CACHE_FILE);
            File tmp = new File(dir, MENUS_CACHE_FILE + ".tmp");
            Files.write(tmp.toPath(), rawJson.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            core.log().fine("Could not write " + MENUS_CACHE_FILE + ": " + e.getMessage());
        }
    }

    public void refreshIfStale() {
        if (System.currentTimeMillis() - fetchedAt >= SHOP_REFRESH_MS) refreshSoon();
    }

    public void refreshSoon() {
        triggerRefresh(false);
    }

    private void triggerRefresh(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - triedAt < SHOP_RETRY_MS) return;
        if (!fetching.compareAndSet(false, true)) return;
        triedAt = now;
        final int myEpoch = epoch.get();
        core.platform.async(() -> {
            try {
                do {
                    if (myEpoch != epoch.get() || !core.platform.isEnabled()) return;
                    forceRefresh.set(false);
                    triedAt = System.currentTimeMillis();
                    fetch();
                } while (forceRefresh.get() && myEpoch == epoch.get() && core.platform.isEnabled());
            } finally {
                fetching.set(false);
            }
        });
    }

    private void fetch() {
        KantoPayApi.Diagnosis keyIssue = core.api.keyDiagnosis();
        if (keyIssue != null) {
            core.report(keyIssue);
            return;
        }
        Set<String> problems = new HashSet<>();
        boolean gotMenus = false;
        Map<String, String> mHeaders = menusEtag != null
                ? Collections.singletonMap("If-None-Match", menusEtag) : null;
        KantoPayApi.Response mres = core.api.request("GET", "/menus", null, mHeaders);
        if (mres.code == 304) {
            gotMenus = true;
        } else if (mres.code == 200) {
            try {
                JsonElement menusRoot = core.gson().fromJson(mres.body, JsonElement.class);
                List<ShopData.Menu> parsed = ShopData.parseMenus(menusRoot);
                remoteBuyCommand = ShopData.parseBuyCommand(menusRoot);
                menus = Collections.unmodifiableList(parsed);
                saveMenusCache(mres.body);
                if (mres.etag != null) menusEtag = mres.etag;
                gotMenus = true;
                final List<ShopData.Menu> snap = menus;
                core.platform.sync(() -> core.platform.onMenusUpdated(snap));
            } catch (Exception e) {
                String p = "Could not parse /menus: " + e.getMessage();
                if (isNew(problems, p)) core.log().warning(p);
            }
        } else {
            KantoPayApi.Diagnosis d = mres.error != null
                    ? core.api.diagnoseError(mres.error, "GET", "/menus")
                    : core.api.diagnose(mres.code, mres.body, "GET", "/menus", mres.requestId);
            if (isNew(problems, d.symptom + " / " + d.problem)) core.report(d);
        }
        Map<String, String> cHeaders = catalogEtag != null
                ? Collections.singletonMap("If-None-Match", catalogEtag) : null;
        KantoPayApi.Response cres = core.api.request("GET", "/products/catalog", null, cHeaders);
        if (cres.code == 304) {
            if (gotMenus) fetchedAt = System.currentTimeMillis();
        } else if (cres.code == 200) {
            try {
                catalog = Collections.unmodifiableMap(
                        ShopData.parseCatalog(core.gson().fromJson(cres.body, JsonElement.class)));
                if (cres.etag != null) catalogEtag = cres.etag;
                if (gotMenus) fetchedAt = System.currentTimeMillis();
            } catch (Exception e) {
                String p = "Could not parse /products/catalog: " + e.getMessage();
                if (isNew(problems, p)) core.log().warning(p);
            }
        }
        lastProblems = problems;
        if (core.debug()) {
            core.log().info("Loaded " + menus.size() + " menu(s) and " + catalog.size() + " product(s).");
        }
    }

    private boolean isNew(Set<String> problems, String problem) {
        return problems.add(problem) && !lastProblems.contains(problem);
    }

    ShopData.Menu mainMenu() {
        return ShopData.mainMenu(menus);
    }

    ShopData.Menu findByCommand(String command) {
        if (command == null || command.isEmpty()) return null;
        for (ShopData.Menu m : menus) {
            if (command.equalsIgnoreCase(m.command)) return m;
        }
        return null;
    }

    ShopData.Menu findById(String id) {
        if (id == null) return null;
        for (ShopData.Menu m : menus) {
            if (id.equals(m.id)) return m;
        }
        return null;
    }

    List<ShopData.CatalogProduct> findProducts(String query) {
        if (query == null || query.trim().isEmpty()) return Collections.emptyList();
        String q = query.trim().toLowerCase(Locale.ROOT);
        List<ShopData.CatalogProduct> all = new ArrayList<>(catalog.values());
        for (ShopData.CatalogProduct p : all) {
            if (p.id != null && q.equals(p.id.toLowerCase(Locale.ROOT))) {
                return Collections.singletonList(p);
            }
        }
        for (ShopData.CatalogProduct p : all) {
            if (p.name != null && q.equals(p.name.toLowerCase(Locale.ROOT))) {
                return Collections.singletonList(p);
            }
        }
        List<ShopData.CatalogProduct> hits = new ArrayList<>();
        for (ShopData.CatalogProduct p : all) {
            if (p.name != null && p.name.toLowerCase(Locale.ROOT).contains(q)) hits.add(p);
        }
        return hits;
    }

    public void resolveRenewal(String playerName, String optionalQuery,
                               BiConsumer<ShopData.CatalogProduct, String> callback) {
        core.platform.async(() -> {
            StatsCache.PlayerStats ps = core.stats.fetchPlayer(playerName);
            if (ps == null) ps = core.stats.player(playerName);
            ShopData.CatalogProduct match = findRenewable(ps, catalog, optionalQuery);
            if (match == null) {
                String none = core.text("renew-none",
                        "&7You have no timed packages due for renewal right now. Browse the store with &f/buy&7.")
                        .replace("/buy", displayBuyCommand());
                core.platform.sync(() -> callback.accept(null, none));
                return;
            }
            core.platform.sync(() -> callback.accept(match, null));
        });
    }

    static ShopData.CatalogProduct findRenewable(StatsCache.PlayerStats stats,
                                                 Map<String, ShopData.CatalogProduct> catalog,
                                                 String optionalQuery) {
        if (stats == null || stats.renewables.isEmpty() || catalog == null || catalog.isEmpty()) return null;
        String q = optionalQuery == null ? "" : optionalQuery.trim().toLowerCase(Locale.ROOT);
        for (StatsCache.RenewablePackage rp : stats.renewables) {
            ShopData.CatalogProduct cp = (rp.productId != null && !rp.productId.isEmpty())
                    ? catalog.get(rp.productId) : null;
            if (cp == null && rp.productName != null && !rp.productName.isEmpty()) {
                for (ShopData.CatalogProduct cand : catalog.values()) {
                    if (cand.name != null && cand.name.equalsIgnoreCase(rp.productName)) {
                        cp = cand;
                        break;
                    }
                }
            }
            if (cp == null) continue;
            if (!q.isEmpty()) {
                boolean idHit = cp.id != null && cp.id.equalsIgnoreCase(q);
                boolean nameHit = cp.name != null && cp.name.toLowerCase(Locale.ROOT).contains(q);
                if (!idHit && !nameHit) continue;
            }
            return cp;
        }
        return null;
    }

    static String priceOf(ShopData.CatalogProduct p) {
        String eff = p.effectiveAmount != null && !p.effectiveAmount.isEmpty() ? p.effectiveAmount : p.amount;
        if (eff == null) return "?";
        return p.onSale && p.amount != null && !p.amount.equals(eff)
                ? eff + " &7(was &m" + p.amount + "&7)"
                : eff;
    }

    static String displayPrice(KantoPayCore core, String viewerName, ShopData.CatalogProduct cp) {
        if (cp == null) return "?";
        String eff = cp.effectiveAmount != null && !cp.effectiveAmount.isEmpty() ? cp.effectiveAmount : cp.amount;
        if (eff == null) return "?";
        if (viewerName != null && !viewerName.isEmpty()
                && cp.cumulativeGroup != null && !cp.cumulativeGroup.isEmpty()
                && cp.variants.isEmpty()) {
            StatsCache.PlayerStats ps = core.stats.player(viewerName);
            double effNum = ShopData.parseMoney(eff);
            if (ps != null && ps.found) {
                String gk = cp.cumulativeGroup.toLowerCase(Locale.ROOT);
                Double cr = ps.creditByGroup.get(gk);
                String ownedName = ps.ownedProduct.get(gk);
                if ((effNum > 0 && cr != null && cr >= effNum - 0.005)
                        || (cp.name != null && cp.name.equalsIgnoreCase(ownedName))) {
                    return core.text("menu-already-owned", "&aAlready owned");
                }
                if (effNum > 0 && cr != null && cr > 0 && effNum > cr) {
                    return ShopData.formatLike(eff, effNum - cr) + " &7(upgrade from " + eff + ")";
                }
            }
        }
        return priceOf(cp);
    }

    void applyPromoCode(String playerName, String code, BiConsumer<String, String> callback) {
        final boolean online = core.platform.isOnline(playerName);
        core.platform.async(() -> {
            String[] out = new String[2];
            applyPromoCodeSync(playerName, code, out, online);
            if (core.platform.isEnabled()) {
                core.platform.sync(() -> callback.accept(out[0], out[1]));
            }
        });
    }

    void applyPromoCodeSync(String playerName, String code, String[] outOkErr) {
        applyPromoCodeSync(playerName, code, outOkErr, core.platform.isOnline(playerName));
    }

    void applyPromoCodeSync(String playerName, String code, String[] outOkErr, boolean online) {
        if (code == null || code.trim().isEmpty()
                || "clear".equalsIgnoreCase(code.trim())
                || "none".equalsIgnoreCase(code.trim())) {
            BuyerSession existing = existingSession(playerName);
            if (existing != null) {
                existing.promoCode = null;
                existing.promoFromLink = false;
            }
            clearBuyWindow(playerName);
            outOkErr[0] = core.text("code-cleared", "&7Cleared promo code.");
            return;
        }
        if (core.testMode) {
            outOkErr[1] = core.text("code-test-mode", "&cPromo codes require a live API key.");
            return;
        }
        String trimmed = code.trim();
        KantoPayApi.Response check = core.api.request("GET", "/server/coupons/check?code=" + KantoPayApi.enc(trimmed), null);
        if (check.code == 200) {
            try {
                JsonObject obj = core.gson().fromJson(check.body, JsonObject.class);
                boolean valid = obj != null && KantoPayApi.optBool(obj, "valid", false);
                if (valid) {
                    String kind = KantoPayApi.optString(obj, "kind", "coupon");
                    boolean isCreator = "creator".equalsIgnoreCase(kind);
                    if (online) {
                        BuyerSession active = session(playerName);
                        active.promoCode = trimmed;
                        active.promoFromLink = isCreator;
                    }
                    clearBuyWindow(playerName);
                    String creator = KantoPayApi.optString(obj, "creator", KantoPayApi.optString(obj, "code", trimmed));
                    if (isCreator) {
                        outOkErr[0] = Chat.fmt(core.text("code-creator",
                                        "&aCreator code &f{code}&a applied! Supporting &f{creator}&a on your next purchase."),
                                "{code}", trimmed, "{creator}", creator);
                    } else {
                        String dk = KantoPayApi.optString(obj, "discount_kind", "");
                        String val = KantoPayApi.optString(obj, "value", "0");
                        String disc = "percent".equalsIgnoreCase(dk) ? val + "%" : val;
                        outOkErr[0] = Chat.fmt(core.text("code-applied",
                                        "&aCode &f{code}&a applied (-{discount})! Your next purchase will use it."),
                                "{code}", trimmed, "{discount}", disc);
                    }
                    return;
                }
                String msg = obj != null ? KantoPayApi.optString(obj, "message", KantoPayApi.optString(obj, "reason", null)) : null;
                outOkErr[1] = "&c" + (msg != null && !msg.isEmpty() ? Chat.sanitize(msg) : "Invalid or inactive code.");
                return;
            } catch (Exception ignored) {
            }
        }
        if (check.code != 404) {
            outOkErr[1] = "&cCould not verify that code right now.";
            return;
        }
        ShopData.CatalogProduct sample = firstQuotableProduct();
        if (sample == null) {
            outOkErr[1] = "&cNo products are loaded to check this code against yet.";
            return;
        }
        String vid = sample.variants.isEmpty() ? null : sample.variants.get(0).id;
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean fromLink = attempt == 1;
            JsonObject q = postQuote(playerName, sample.id, vid, trimmed, fromLink, null, null);
            if (q == null) {
                outOkErr[1] = "&cCould not verify that code right now.";
                return;
            }
            if (q.has("coupon_ok") && q.get("coupon_ok").isJsonPrimitive() && q.get("coupon_ok").getAsBoolean()) {
                if (online) {
                    BuyerSession active = session(playerName);
                    active.promoCode = trimmed;
                    active.promoFromLink = fromLink;
                }
                clearBuyWindow(playerName);
                String aff = KantoPayApi.optString(q, "affiliate_code", null);
                if (aff != null && !aff.isEmpty()) {
                    outOkErr[0] = Chat.fmt(core.text("code-creator",
                                    "&aCreator code &f{code}&a applied! Supporting &f{creator}&a on your next purchase."),
                            "{code}", trimmed, "{creator}", aff);
                } else {
                    String disc = KantoPayApi.optString(q, "discount", "0");
                    outOkErr[0] = Chat.fmt(core.text("code-applied",
                                    "&aCode &f{code}&a applied (-{discount})! Your next purchase will use it."),
                            "{code}", trimmed, "{discount}", disc);
                }
                return;
            }
            if (attempt == 1) {
                String msg = KantoPayApi.optString(q, "coupon_message", null);
                outOkErr[1] = "&c" + (msg != null && !msg.isEmpty() ? Chat.sanitize(msg) : "Invalid or inactive code.");
                return;
            }
        }
    }

    void applyGiftCard(String playerName, String code, BiConsumer<String, String> callback) {
        final boolean online = core.platform.isOnline(playerName);
        core.platform.async(() -> {
            String[] out = new String[2];
            applyGiftCardSync(playerName, code, out, online);
            if (core.platform.isEnabled()) {
                core.platform.sync(() -> callback.accept(out[0], out[1]));
            }
        });
    }

    void applyGiftCardSync(String playerName, String code, String[] outOkErr) {
        applyGiftCardSync(playerName, code, outOkErr, core.platform.isOnline(playerName));
    }

    void applyGiftCardSync(String playerName, String code, String[] outOkErr, boolean online) {
        if (code == null || code.trim().isEmpty()
                || "clear".equalsIgnoreCase(code.trim())
                || "none".equalsIgnoreCase(code.trim())) {
            BuyerSession existing = existingSession(playerName);
            if (existing != null) {
                existing.giftCardCode = null;
            }
            clearBuyWindow(playerName);
            outOkErr[0] = core.text("giftcard-cleared", "&7Cleared gift card.");
            return;
        }
        if (core.testMode) {
            outOkErr[1] = core.text("giftcard-test-mode", "&cGift cards require a live API key.");
            return;
        }
        String trimmed = code.trim();
        try {
            String enc = URLEncoder.encode(trimmed, "UTF-8");
            KantoPayApi.Response res = core.api.request("GET", "/server/giftcards/check?code=" + enc, null);
            if (res.code == 200) {
                JsonObject json = core.gson().fromJson(res.body, JsonObject.class);
                boolean valid = json != null && json.has("valid")
                        && json.get("valid").isJsonPrimitive() && json.get("valid").getAsBoolean();
                if (valid) {
                    if (online) {
                        session(playerName).giftCardCode = trimmed;
                    }
                    clearBuyWindow(playerName);
                    String rem = KantoPayApi.optString(json, "remaining", "0");
                    outOkErr[0] = Chat.fmt(core.text("giftcard-applied",
                                    "&aGift card &f{code}&a applied (balance: &f{balance}&a) for your next purchase."),
                            "{code}", trimmed, "{balance}", rem);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        outOkErr[1] = core.text("giftcard-invalid", "&cThat gift card code is invalid, empty, or expired.");
    }

    private ShopData.CatalogProduct firstQuotableProduct() {
        for (ShopData.CatalogProduct p : catalog.values()) {
            if (p != null && p.id != null) return p;
        }
        return null;
    }

    private JsonObject postQuote(String playerName, String productId, String variantId,
                                 String promoCode, boolean promoFromLink,
                                 String giftCardCode, String giftRecipient) {
        JsonObject item = new JsonObject();
        item.addProperty("product_id", productId);
        if (variantId != null && !variantId.isEmpty()) item.addProperty("variant_id", variantId);
        item.addProperty("quantity", 1);
        JsonArray items = new JsonArray();
        items.add(item);

        JsonObject payload = new JsonObject();
        payload.addProperty("player_name", playerName);
        payload.add("items", items);
        if (promoCode != null && !promoCode.isEmpty()) {
            payload.addProperty("promo_code", promoCode);
            payload.addProperty("promo_from_link", promoFromLink);
        }
        if (giftCardCode != null && !giftCardCode.isEmpty()) {
            payload.addProperty("gift_card_code", giftCardCode);
        }
        if (giftRecipient != null && !giftRecipient.isEmpty()) {
            payload.addProperty("gift_recipient", giftRecipient);
        }
        KantoPayApi.Response res = core.api.request("POST", "/server/quote", payload.toString());
        if (res.code != 200) return null;
        try {
            return core.gson().fromJson(res.body, JsonObject.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Creates a payable order off the game thread, decodes any QR Ph image into a 128x128 map
     * byte buffer when {@code qr-map} is enabled, and calls {@code callback} on the platform
     * sync thread with {@code (result, errorMessage)} - exactly one is non-null.
     */
    void startPurchase(String playerName, String productId, String variantId,
                       BiConsumer<ShopData.CheckoutResult, String> callback) {
        startPurchase(playerName, null, productId, variantId, false, null, callback);
    }

    void startPurchase(String buyerName, String explicitGiftRecipient, String productId, String variantId,
                       boolean confirmedUnknown, BiConsumer<ShopData.CheckoutResult, String> callback) {
        startPurchase(buyerName, explicitGiftRecipient, productId, variantId, confirmedUnknown, null, callback);
    }

    void startPurchase(String buyerName, String explicitGiftRecipient, String productId, String variantId,
                       boolean confirmedUnknown, Map<String, String> variables,
                       BiConsumer<ShopData.CheckoutResult, String> callback) {
        BuyerSession pre = existingSession(buyerName);
        String preGift = (explicitGiftRecipient != null && !explicitGiftRecipient.trim().isEmpty())
                ? explicitGiftRecipient.trim() : (pre != null ? pre.giftRecipient : null);
        final boolean recipientOnline = preGift != null && !preGift.isEmpty() && core.platform.isOnline(preGift);
        core.platform.async(() -> {
            BuyerSession existing = existingSession(buyerName);
            String promoCode = existing != null ? existing.promoCode : null;
            boolean promoFromLink = existing != null && existing.promoFromLink;
            String giftCardCode = existing != null ? existing.giftCardCode : null;
            String existingGift = existing != null ? existing.giftRecipient : null;
            String effectiveGift = (explicitGiftRecipient != null && !explicitGiftRecipient.trim().isEmpty())
                    ? explicitGiftRecipient.trim() : existingGift;
            if (effectiveGift != null && effectiveGift.equalsIgnoreCase(buyerName)) {
                effectiveGift = null;
            }

            if (effectiveGift != null && !confirmedUnknown && !recipientOnline) {
                JsonObject q = postQuote(buyerName, productId, variantId, promoCode, promoFromLink, giftCardCode, effectiveGift);
                if (q != null) {
                    if (q.has("blocked") && q.get("blocked").isJsonObject()) {
                        String msg = KantoPayApi.optString(q.getAsJsonObject("blocked"), "message", null);
                        if (msg != null && !msg.isEmpty()) {
                            deliverErr(callback, "&c" + msg);
                            return;
                        }
                    }
                    boolean neverJoined = q.has("never_joined")
                            && q.get("never_joined").isJsonPrimitive()
                            && q.get("never_joined").getAsBoolean();
                    if (neverJoined) {
                        ShopData.CatalogProduct prod = catalog.get(productId);
                        String pName = prod != null && prod.name != null ? prod.name : productId;
                        ShopData.CheckoutResult confirmRes = new ShopData.CheckoutResult(
                                null, null, null, null, pName, false, true, effectiveGift, productId, variantId);
                        core.platform.sync(() -> callback.accept(confirmRes, null));
                        return;
                    }
                }
            }

            JsonObject item = new JsonObject();
            item.addProperty("product_id", productId);
            if (variantId != null && !variantId.isEmpty()) item.addProperty("variant_id", variantId);
            item.addProperty("quantity", 1);
            JsonArray items = new JsonArray();
            items.add(item);

            String idemTarget = effectiveGift != null ? buyerName + ":" + effectiveGift : buyerName;
            String idemKey = idempotencyKey(idemTarget, productId, variantId, promoCode, promoFromLink, giftCardCode, variables);

            JsonObject payload = new JsonObject();
            payload.addProperty("player_name", buyerName);
            payload.add("items", items);
            if (promoCode != null && !promoCode.isEmpty()) {
                payload.addProperty("promo_code", promoCode);
                payload.addProperty("promo_from_link", promoFromLink);
            }
            if (giftCardCode != null && !giftCardCode.isEmpty()) {
                payload.addProperty("gift_card_code", giftCardCode);
            }
            if (effectiveGift != null && !effectiveGift.isEmpty()) {
                payload.addProperty("gift_recipient", effectiveGift);
            }
            if (variables != null && !variables.isEmpty()) {
                JsonObject vars = new JsonObject();
                for (Map.Entry<String, String> ve : variables.entrySet()) {
                    if (ve.getKey() != null && ve.getValue() != null) {
                        vars.addProperty(ve.getKey(), ve.getValue());
                    }
                }
                payload.add("variables", vars);
            }
            payload.addProperty("idempotency_key", idemKey);

            KantoPayApi.Response res = core.api.request("POST", "/server/checkout", payload.toString());
            if (res.code == 404 && promoCode == null && giftCardCode == null && effectiveGift == null) {
                JsonObject legacy = new JsonObject();
                legacy.addProperty("product_id", productId);
                if (variantId != null && !variantId.isEmpty()) legacy.addProperty("variant_id", variantId);
                legacy.addProperty("buyer_name", buyerName);
                legacy.addProperty("idempotency_key", idemKey);
                res = core.api.request("POST", "/payments/from-product", legacy.toString());
            }

            finishCheckoutResponse(buyerName, res, promoFromLink, false, effectiveGift, productId, variantId, callback);
        });
    }

    void checkoutCart(String buyerName, BiConsumer<ShopData.CheckoutResult, String> callback) {
        checkoutCart(buyerName, false, callback);
    }

    void checkoutCart(String buyerName, boolean confirmedUnknown, BiConsumer<ShopData.CheckoutResult, String> callback) {
        List<CartItem> snapshot = cartItems(buyerName);
        if (snapshot.isEmpty()) {
            deliverErr(callback, core.text("cart-empty", "&7Your cart is empty."));
            return;
        }
        BuyerSession pre = existingSession(buyerName);
        String preGift = pre != null ? pre.giftRecipient : null;
        final boolean giftOnline = preGift != null && !preGift.isEmpty() && core.platform.isOnline(preGift);
        core.platform.async(() -> {
            BuyerSession existing = existingSession(buyerName);
            String promoCode = existing != null ? existing.promoCode : null;
            boolean promoFromLink = existing != null && existing.promoFromLink;
            String giftCardCode = existing != null ? existing.giftCardCode : null;
            String effectiveGift = existing != null ? existing.giftRecipient : null;
            if (effectiveGift != null && effectiveGift.equalsIgnoreCase(buyerName)) {
                effectiveGift = null;
            }

            if (effectiveGift != null && !confirmedUnknown && !giftOnline) {
                CartItem first = snapshot.get(0);
                JsonObject q = postQuote(buyerName, first.productId, first.variantId,
                        promoCode, promoFromLink, giftCardCode, effectiveGift);
                if (q != null) {
                    if (q.has("blocked") && q.get("blocked").isJsonObject()) {
                        String msg = KantoPayApi.optString(q.getAsJsonObject("blocked"), "message", null);
                        if (msg != null && !msg.isEmpty()) {
                            deliverErr(callback, "&c" + Chat.sanitize(msg));
                            return;
                        }
                    }
                    boolean neverJoined = q.has("never_joined")
                            && q.get("never_joined").isJsonPrimitive()
                            && q.get("never_joined").getAsBoolean();
                    if (neverJoined) {
                        ShopData.CheckoutResult confirmRes = new ShopData.CheckoutResult(
                                null, null, null, null, "Cart (" + snapshot.size() + " items)", false, true,
                                effectiveGift, "cart", null);
                        core.platform.sync(() -> callback.accept(confirmRes, null));
                        return;
                    }
                }
            }

            JsonArray items = new JsonArray();
            StringBuilder sig = new StringBuilder();
            for (CartItem ci : snapshot) {
                JsonObject item = new JsonObject();
                item.addProperty("product_id", ci.productId);
                if (ci.variantId != null && !ci.variantId.isEmpty()) item.addProperty("variant_id", ci.variantId);
                item.addProperty("quantity", ci.quantity);
                items.add(item);
                sig.append(ci.productId).append(':').append(ci.variantId == null ? "" : ci.variantId)
                        .append('x').append(ci.quantity).append(';');
            }
            String sigHash = Integer.toHexString(sig.toString().hashCode());
            String idemTarget = effectiveGift != null ? buyerName + ":" + effectiveGift + ":cart" : buyerName + ":cart";
            String idemKey = idempotencyKey(idemTarget, sigHash, null, promoCode, promoFromLink, giftCardCode, null);

            JsonObject payload = new JsonObject();
            payload.addProperty("player_name", buyerName);
            payload.add("items", items);
            if (promoCode != null && !promoCode.isEmpty()) {
                payload.addProperty("promo_code", promoCode);
                payload.addProperty("promo_from_link", promoFromLink);
            }
            if (giftCardCode != null && !giftCardCode.isEmpty()) {
                payload.addProperty("gift_card_code", giftCardCode);
            }
            if (effectiveGift != null && !effectiveGift.isEmpty()) {
                payload.addProperty("gift_recipient", effectiveGift);
            }
            payload.addProperty("idempotency_key", idemKey);

            KantoPayApi.Response res = core.api.request("POST", "/server/checkout", payload.toString());
            if (core.analytics != null) {
                double estTotal = 0.0;
                for (CartItem ci : snapshot) {
                    estTotal += parsePrice(catalog.get(ci.productId)) * ci.quantity;
                }
                core.analytics.trackCheckoutStart(buyerName, estTotal, promoCode);
            }
            finishCheckoutResponse(buyerName, res, promoFromLink, true, effectiveGift, "cart", null, callback);
        });
    }

    private void finishCheckoutResponse(String buyerName, KantoPayApi.Response res,
                                        boolean promoFromLink, boolean clearCartOnSuccess,
                                        String effectiveGift, String productId, String variantId,
                                        BiConsumer<ShopData.CheckoutResult, String> callback) {
        if (res.code == 409 && res.body != null && res.body.contains("idempotency_in_progress")) {
            deliverErr(callback, core.text("buy-still-preparing",
                    "&7Still preparing your checkout. Your link will appear here in a moment; if it doesn't, try again in a few seconds."));
            return;
        }
        if (res.code != 200 && res.code != 201) {
            deliverErr(callback, apiErrorMessage(res));
            return;
        }
        try {
            JsonObject json = core.gson().fromJson(res.body, JsonObject.class);
            boolean freeOrder = json.has("free_order")
                    && json.get("free_order").isJsonPrimitive()
                    && json.get("free_order").getAsBoolean();
            String payUrl = KantoPayApi.optString(json, "pay_url",
                    KantoPayApi.optString(json, "redirect_url", null));
            String qrUrl = KantoPayApi.optString(json, "qr_code_url",
                    KantoPayApi.optString(json, "qr_image", null));
            String amount = KantoPayApi.optString(json, "amount", null);
            String productName = KantoPayApi.optString(json, "product_name", null);
            if (!freeOrder && !Chat.isHttpUrl(payUrl)) {
                deliverErr(callback, core.text("buy-no-link", "&cPayment created but no valid pay link was returned."));
                return;
            }
            BuyerSession active = existingSession(buyerName);
            if (active != null) {
                if (!promoFromLink) active.promoCode = null;
                active.giftCardCode = null;
                active.giftRecipient = null;
                if (clearCartOnSuccess) {
                    synchronized (active.cart) {
                        active.cart.clear();
                    }
                }
            }
            if (freeOrder) core.poller.wakeNow();
            boolean qrEnabled = !freeOrder && core.platform.supportsQrMaps()
                    && core.config().getBoolean("qr-map", true);
            byte[] pixels = null;
            boolean qrDirectPay = false;
            if (qrEnabled) {
                pixels = QrMap.decodeDataUri(qrUrl);
                if (pixels != null) {
                    qrDirectPay = true;
                } else if (Chat.isHttpUrl(payUrl)) {
                    pixels = QrMap.encodeUrl(payUrl.trim());
                }
            }
            ShopData.CheckoutResult result = new ShopData.CheckoutResult(
                    payUrl, qrUrl, pixels, qrDirectPay, amount, productName, freeOrder, false,
                    effectiveGift, productId, variantId);
            core.platform.sync(() -> callback.accept(result, null));
        } catch (Exception e) {
            deliverErr(callback, core.text("buy-read-error", "&cPayment created but the response could not be read."));
        }
    }

    private String apiErrorMessage(KantoPayApi.Response res) {
        if (res != null && res.code >= 400 && res.code < 500 && res.body != null && !res.body.isEmpty()) {
            try {
                JsonObject obj = core.gson().fromJson(res.body, JsonObject.class);
                if (obj != null) {
                    String m = null;
                    if (obj.has("error") && obj.get("error").isJsonObject()) {
                        m = KantoPayApi.optString(obj.getAsJsonObject("error"), "message", null);
                    }
                    if (m == null || m.isEmpty()) {
                        m = KantoPayApi.optString(obj, "message", null);
                    }
                    if (m != null && !m.isEmpty()) {
                        String clean = Chat.sanitize(m).replace('\r', ' ').replace('\n', ' ').trim();
                        if (clean.length() > 240) clean = clean.substring(0, 240);
                        if (!clean.isEmpty()) return "&c" + clean;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return Chat.fmt(core.text("buy-error", "&cCould not start your purchase ({error})."),
                "{error}", KantoPayApi.statusText(res));
    }

    /**
     * Generates a 24h personal Discord link + pre-filled store link for an online player.
     */
    void linkPlayer(String playerName, String uuid, BiConsumer<ShopData.LinkResult, String> callback) {
        if (core.testMode) {
            deliverErr(callback, core.text("link-test-mode", "&cAccount linking requires a live API key."));
            return;
        }
        core.platform.async(() -> {
            JsonObject payload = new JsonObject();
            payload.addProperty("player_name", playerName);
            if (core.crossplay.enabled() && uuid != null) {
                payload.addProperty("bedrock", core.crossplay.isBedrock(playerName, uuid));
            }
            KantoPayApi.Response res = core.api.request("POST", "/players/link", payload.toString());
            if (res.code != 200) {
                deliverErr(callback, Chat.fmt(core.text("link-error", "&cCould not start Discord linking ({error})."),
                        "{error}", KantoPayApi.statusText(res)));
                return;
            }
            try {
                JsonObject json = core.gson().fromJson(res.body, JsonObject.class);
                String url = KantoPayApi.optString(json, "discord_url", null);
                String storeUrl = KantoPayApi.optString(json, "url", null);
                if (!Chat.isHttpUrl(url)) url = null;
                if (!Chat.isHttpUrl(storeUrl)) storeUrl = null;
                if (url == null && storeUrl == null) {
                    deliverErr(callback, core.text("link-unsupported", "&cDiscord linking is not available on this store yet."));
                    return;
                }
                ShopData.LinkResult result = new ShopData.LinkResult(url, storeUrl);
                core.platform.sync(() -> callback.accept(result, null));
            } catch (Exception e) {
                deliverErr(callback, core.text("link-read-error", "&cThe linking response could not be read."));
            }
        });
    }

    private <T> void deliverErr(BiConsumer<T, String> cb, String err) {
        core.platform.sync(() -> cb.accept(null, err));
    }

    private String idempotencyKey(String name, String productId, String variantId,
                                  String promoCode, boolean promoFromLink, String giftCardCode,
                                  Map<String, String> variables) {
        String variantPart = (variantId == null || variantId.isEmpty()) ? "" : ":" + variantId;
        StringBuilder suffix = new StringBuilder();
        if (promoCode != null && !promoCode.isEmpty()) {
            suffix.append("|p=").append(promoCode.trim()).append(':').append(promoFromLink ? '1' : '0');
        }
        if (giftCardCode != null && !giftCardCode.isEmpty()) {
            suffix.append("|g=").append(giftCardCode.trim());
        }
        if (variables != null && !variables.isEmpty()) {
            java.util.TreeMap<String, String> sorted = new java.util.TreeMap<>(variables);
            suffix.append("|v=").append(Integer.toHexString(sorted.toString().hashCode()));
        }
        String cacheKey = name.toLowerCase(Locale.ROOT) + ":" + productId + variantPart + suffix;
        long nowMs = System.currentTimeMillis();
        if (buyFirstSeen.size() > BUY_DEDUPE_CAP) {
            buyFirstSeen.entrySet().removeIf(e -> nowMs - e.getValue() > BUY_DEDUPE_WINDOW_MS);
        }
        Long firstSeen = buyFirstSeen.compute(cacheKey, (k, existing) ->
                (existing == null || nowMs - existing > BUY_DEDUPE_WINDOW_MS) ? nowMs : existing);
        String hashPart = suffix.length() == 0 ? "" : "-" + Integer.toHexString(suffix.toString().hashCode());
        return "buy-" + name + "-" + productId + variantPart + hashPart + "-" + firstSeen;
    }
}
