package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java data model, parser, and formatting helpers for website-designed chest menus and the
 * product catalog. Shared by the Spigot plugin and the Fabric/NeoForge/Forge mods.
 */
final class ShopData {

    private static final Pattern KP_PLACEHOLDER = Pattern.compile("(?i)%kantopay_([a-z0-9_]+)%");

    private ShopData() {
    }

    static final class Menu {
        String id;
        String name;
        String command;
        int rows;
        int sortOrder;
        boolean isMain;
        boolean topCommand = true;
        final List<Slot> layout = new ArrayList<>();
    }

    static final class Slot {
        int slot;
        String type;            // "product" | "item" | "menu"
        String action;          // optional built-in action for "item": close | discord_link | store_link | purchases | redeliver
        String productId;       // product
        String menuId;          // menu
        String material;        // item (required) / optional override for product+menu
        String name;            // optional display-name override (" " = blank border pane)
        List<String> lore;      // optional lore override
        Integer customModelData;
        List<String> commands;  // item: console commands to run on click
        String command;         // menu: advisory open-command hint
        boolean glint;          // enchant-glint override
        boolean hideAttributes; // hide vanilla attribute lines
        String headOwner;       // PLAYER_HEAD only: player name, %player%, or %kantopay_...%
    }

    static final class CatalogProduct {
        String id;
        String name;
        String amount;
        String effectiveAmount;
        boolean onSale;
        Integer salePercent;
        String description;
        String icon;
        String imageUrl;
        String thumbnailPngUrl;
        String category;
        String cumulativeGroup;
        int rankOrder;
        int expireDays;
        int playerLimit;
        String playerLimitPeriod;
        int globalLimit;
        String globalLimitPeriod;
        int scheduleDays;
        String scheduleRepeat;
        long scheduleMonthDays;
        int scheduleMonths;
        boolean openNow = true;
        boolean soldOut = false;
        Integer globalRemaining;
        String limitText;
        final List<String> bundleProductIds = new ArrayList<>();
        final List<Variant> variants = new ArrayList<>();
        final List<CheckoutInput> checkoutInputs = new ArrayList<>();

        boolean hasRequiredInputsWithoutDefault() {
            for (CheckoutInput in : checkoutInputs) {
                if (in.required && (in.defaultValue == null || in.defaultValue.isEmpty())) {
                    return true;
                }
            }
            return false;
        }
    }

    static final class CheckoutInput {
        String key;
        String label;
        String type;
        boolean required;
        String defaultValue;
        final List<String> options = new ArrayList<>();
    }

    static final class Variant {
        String id;
        String name;
        String amount;
        String effectiveAmount;
    }

    static final class CheckoutResult {
        final String payUrl;
        final String qrDataUri;
        final byte[] qrMapPixels;
        final boolean qrIsDirectPay;
        final String amount;
        final String productName;
        final boolean freeOrder;
        final boolean needsRecipientConfirm;
        final String giftRecipient;
        final String productId;
        final String variantId;

        CheckoutResult(String payUrl, String qrDataUri, byte[] qrMapPixels, String amount, String productName) {
            this(payUrl, qrDataUri, qrMapPixels, qrMapPixels != null, amount, productName, false, false, null, null, null);
        }

        CheckoutResult(String payUrl, String qrDataUri, byte[] qrMapPixels, String amount, String productName,
                       boolean freeOrder, boolean needsRecipientConfirm, String giftRecipient,
                       String productId, String variantId) {
            this(payUrl, qrDataUri, qrMapPixels, qrMapPixels != null, amount, productName,
                    freeOrder, needsRecipientConfirm, giftRecipient, productId, variantId);
        }

        CheckoutResult(String payUrl, String qrDataUri, byte[] qrMapPixels, boolean qrIsDirectPay,
                       String amount, String productName, boolean freeOrder, boolean needsRecipientConfirm,
                       String giftRecipient, String productId, String variantId) {
            this.payUrl = payUrl;
            this.qrDataUri = qrDataUri;
            this.qrMapPixels = qrMapPixels;
            this.qrIsDirectPay = qrIsDirectPay;
            this.amount = amount;
            this.productName = productName;
            this.freeOrder = freeOrder;
            this.needsRecipientConfirm = needsRecipientConfirm;
            this.giftRecipient = giftRecipient;
            this.productId = productId;
            this.variantId = variantId;
        }
    }

    static final class LinkResult {
        final String discordUrl;
        final String storeUrl;

        LinkResult(String discordUrl, String storeUrl) {
            this.discordUrl = discordUrl;
            this.storeUrl = storeUrl;
        }
    }

    // Parsing

    static List<Menu> parseMenus(JsonElement root) {
        List<Menu> out = new ArrayList<>();
        JsonArray arr = asArray(root, "menus");
        if (arr == null) return out;
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            try { // isolate per-menu: one malformed menu must not discard the rest
                JsonObject m = el.getAsJsonObject();
                Menu menu = new Menu();
                menu.id = optString(m, "id", null);
                menu.name = optString(m, "name", "Menu");
                menu.command = optString(m, "command", null);
                menu.rows = clamp(optInt(m, "rows", 6), 1, 6);
                menu.sortOrder = optInt(m, "sort_order", 0);
                menu.isMain = optBool(m, "is_main", false);
                menu.topCommand = optBool(m, "top_command", true);
                if (m.has("layout") && m.get("layout").isJsonArray()) {
                    for (JsonElement se : m.getAsJsonArray("layout")) {
                        if (!se.isJsonObject()) continue;
                        try { // isolate per-slot too
                            JsonObject s = se.getAsJsonObject();
                            Slot slot = new Slot();
                            slot.slot = optInt(s, "slot", -1);
                            slot.type = optString(s, "type", "item");
                            slot.action = optString(s, "action", null);
                            slot.productId = optString(s, "product_id", null);
                            slot.menuId = optString(s, "menu_id", null);
                            slot.material = optString(s, "material", null);
                            slot.name = optString(s, "name", null);
                            slot.command = optString(s, "command", null);
                            slot.lore = optStringList(s, "lore");
                            slot.commands = optStringList(s, "commands");
                            slot.glint = optBool(s, "glint", false);
                            slot.hideAttributes = optBool(s, "hide_attributes", false);
                            slot.headOwner = optString(s, "head_owner", null);
                            if (s.has("custom_model_data") && s.get("custom_model_data").isJsonPrimitive()
                                    && s.get("custom_model_data").getAsJsonPrimitive().isNumber()) {
                                try {
                                    slot.customModelData = s.get("custom_model_data").getAsInt();
                                } catch (NumberFormatException ignored) {
                                    // out-of-range model data - skip the field
                                }
                            }
                            if (slot.slot >= 0) menu.layout.add(slot);
                        } catch (Exception ignored) {
                            // skip just this slot
                        }
                    }
                }
                if (menu.id != null) out.add(menu);
            } catch (Exception ignored) {
                // skip just this menu
            }
        }
        return out;
    }

    static String parseBuyCommand(JsonElement root) {
        if (root == null || !root.isJsonObject()) return "buy";
        String raw = optString(root.getAsJsonObject(), "buy_command", null);
        if (raw == null) return "buy";
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        while (clean.startsWith("/")) clean = clean.substring(1).trim();
        if (clean.isEmpty() || !clean.matches("[a-z0-9_-]{1,32}")) return "buy";
        return clean;
    }

    static Map<String, CatalogProduct> parseCatalog(JsonElement root) {
        LinkedHashMap<String, CatalogProduct> out = new LinkedHashMap<>();
        JsonArray arr = asArray(root, "products");
        if (arr == null) return out;
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            try { // isolate per-product: one malformed row must not discard the catalog
                JsonObject p = el.getAsJsonObject();
                CatalogProduct cp = new CatalogProduct();
                cp.id = optString(p, "id", null);
                if (cp.id == null || cp.id.isEmpty()) continue;
                cp.name = optString(p, "name", "Item");
                cp.amount = optString(p, "amount", optString(p, "price", null));
                cp.effectiveAmount = optString(p, "effective_amount", cp.amount);
                cp.onSale = optBool(p, "on_sale", false);
                if (p.has("sale_percent") && p.get("sale_percent").isJsonPrimitive()
                        && p.get("sale_percent").getAsJsonPrimitive().isNumber()) {
                    try {
                        cp.salePercent = p.get("sale_percent").getAsInt();
                    } catch (NumberFormatException ignored) {
                    }
                }
                cp.description = optString(p, "description", null);
                cp.icon = optString(p, "icon", null);
                cp.imageUrl = optString(p, "image_url", null);
                cp.thumbnailPngUrl = optString(p, "thumbnail_png_url", null);
                cp.category = optString(p, "category", null);
                cp.cumulativeGroup = optString(p, "cumulative_group", null);
                cp.rankOrder = optInt(p, "rank_order", 0);
                cp.expireDays = optInt(p, "expire_days", 0);
                cp.playerLimit = optInt(p, "player_limit", 0);
                cp.playerLimitPeriod = optString(p, "player_limit_period", null);
                cp.globalLimit = optInt(p, "global_limit", 0);
                cp.globalLimitPeriod = optString(p, "global_limit_period", null);
                cp.scheduleDays = optInt(p, "schedule_days", 0);
                cp.scheduleRepeat = optString(p, "schedule_repeat", null);
                cp.scheduleMonthDays = optLong(p, "schedule_month_days", 0L);
                cp.scheduleMonths = optInt(p, "schedule_months", 0);
                cp.openNow = optBool(p, "open_now", true);
                cp.soldOut = optBool(p, "sold_out", false);
                if (p.has("global_remaining") && p.get("global_remaining").isJsonPrimitive()
                        && p.get("global_remaining").getAsJsonPrimitive().isNumber()) {
                    try {
                        cp.globalRemaining = p.get("global_remaining").getAsInt();
                    } catch (NumberFormatException ignored) {
                    }
                }
                cp.limitText = optString(p, "limit_text", null);
                List<String> bIds = optStringList(p, "bundle_product_ids");
                if (bIds != null) cp.bundleProductIds.addAll(bIds);
                if (p.has("variants") && p.get("variants").isJsonArray()) {
                    for (JsonElement ve : p.getAsJsonArray("variants")) {
                        if (!ve.isJsonObject()) continue;
                        try {
                            JsonObject v = ve.getAsJsonObject();
                            String vid = optString(v, "id", null);
                            if (vid == null || vid.isEmpty()) continue;
                            Variant variant = new Variant();
                            variant.id = vid;
                            variant.name = optString(v, "name", "Option");
                            variant.amount = optString(v, "amount", optString(v, "price", null));
                            variant.effectiveAmount = optString(v, "effective_amount", variant.amount);
                            cp.variants.add(variant);
                        } catch (Exception ignored) {
                            // skip just this variant
                        }
                    }
                }
                if (p.has("checkout_inputs") && p.get("checkout_inputs").isJsonArray()) {
                    for (JsonElement ie : p.getAsJsonArray("checkout_inputs")) {
                        if (!ie.isJsonObject()) continue;
                        try {
                            JsonObject io = ie.getAsJsonObject();
                            String key = optString(io, "key", optString(io, "name", null));
                            if (key == null || key.trim().isEmpty()) continue;
                            CheckoutInput input = new CheckoutInput();
                            input.key = key.trim();
                            input.label = optString(io, "label", key.trim());
                            input.type = optString(io, "type", "text");
                            input.required = optBool(io, "required", false);
                            input.defaultValue = optString(io, "default", optString(io, "default_value", null));
                            List<String> opts = optStringList(io, "options");
                            if (opts != null) input.options.addAll(opts);
                            cp.checkoutInputs.add(input);
                        } catch (Exception ignored) {
                        }
                    }
                }
                out.put(cp.id, cp);
            } catch (Exception ignored) {
                // skip just this product
            }
        }
        return out;
    }

    /**
     * Resolves which menu /buy opens on its own:
     * 1. Explicit is_main=true menu set in the dashboard.
     * 2. First top-level menu (not linked to by another menu) with an open command.
     * 3. First menu with an open command.
     * 4. First menu at all (even command-less), or null when no menus are defined.
     */
    static Menu mainMenu(List<Menu> menus) {
        if (menus == null || menus.isEmpty()) return null;
        for (Menu m : menus) {
            if (m.isMain) return m;
        }
        Set<String> linked = new HashSet<>();
        for (Menu m : menus) {
            for (Slot s : m.layout) {
                if ("menu".equals(s.type) && s.menuId != null && !s.menuId.equals(m.id)) {
                    linked.add(s.menuId);
                }
            }
        }
        Menu firstCmd = null;
        for (Menu m : menus) {
            if (m.command == null || m.command.isEmpty()) continue;
            if (!linked.contains(m.id)) return m;
            if (firstCmd == null) firstCmd = m;
        }
        return firstCmd != null ? firstCmd : menus.get(0);
    }

    // Rendering & placeholders

    static boolean isBlankItemName(String s) {
        return s != null && !s.isEmpty() && s.trim().isEmpty();
    }

    static String expandPlaceholders(KantoPayCore core, String viewerName, String text,
                                     UnaryOperator<String> extra) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        if (viewerName != null && !viewerName.isEmpty()) {
            String safeViewer = RichText.literal(viewerName);
            out = out.replace("%player%", safeViewer).replace("{player}", safeViewer);
        }
        if (core != null && out.toLowerCase(Locale.ROOT).contains("%kantopay_")) {
            Matcher m = KP_PLACEHOLDER.matcher(out);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String resolved = Placeholders.resolve(core, viewerName, m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement(resolved != null ? resolved : m.group(0)));
            }
            m.appendTail(sb);
            out = sb.toString();
        }
        if (extra != null) {
            String after = extra.apply(out);
            if (after != null) out = after;
        }
        return out;
    }

    /**
     * Converts seller menu item text (legacy &amp; + MiniMessage &lt;gradient&gt;/&lt;rainbow&gt;/&lt;#hex&gt;)
     * into legacy § text prefixed with §r + default color so Minecraft never forces default italic.
     */
    static String renderItemLine(String raw, String defaultLegacyColor) {
        if (isBlankItemName(raw)) return "§r";
        String legacy = RichText.toLegacy(raw);
        String prefix = "§r" + (defaultLegacyColor == null ? "" : defaultLegacyColor);
        return prefix + legacy;
    }

    static List<String> defaultProductLore(KantoPayCore core, CatalogProduct cp) {
        return defaultProductLore(core, cp, null);
    }

    static List<String> defaultProductLore(KantoPayCore core, CatalogProduct cp, String viewerName) {
        if (cp == null) return null;
        List<String> lore = new ArrayList<>();
        if (cp.description != null && !cp.description.trim().isEmpty()) {
            for (String line : wrapWords(RichText.literal(cp.description.trim()), 38, 4)) {
                lore.add("&7" + line);
            }
            lore.add("");
        }
        if (cp.onSale && cp.salePercent != null && cp.salePercent > 0) {
            lore.add(Chat.fmt(core.text("menu-sale-badge", "&d&lSALE &f-{percent}%"),
                    "{percent}", String.valueOf(cp.salePercent)));
        }
        if (!cp.bundleProductIds.isEmpty()) {
            Map<String, CatalogProduct> cat = core.shop.catalog();
            List<String> names = new ArrayList<>();
            for (String bid : cp.bundleProductIds) {
                CatalogProduct child = cat.get(bid);
                if (child != null && child.name != null && !child.name.trim().isEmpty()) {
                    names.add(Chat.sanitize(child.name.trim()));
                }
            }
            String summary;
            if (!names.isEmpty()) {
                int extra = Math.max(0, cp.bundleProductIds.size() - Math.min(3, names.size()));
                List<String> head = names.subList(0, Math.min(3, names.size()));
                summary = String.join(", ", head) + (extra > 0 ? " +" + extra + " more" : "");
            } else {
                summary = cp.bundleProductIds.size() + (cp.bundleProductIds.size() == 1 ? " item" : " items");
            }
            lore.add(Chat.fmt(core.text("menu-bundle-includes", "&bIncludes: &f{items}"),
                    "{items}", summary));
        }
        if (cp.expireDays > 0) {
            lore.add(Chat.fmt(core.text("menu-duration", "&7Duration: &f{days} days"),
                    "{days}", String.valueOf(cp.expireDays)));
        }
        if (cp.limitText != null && !cp.limitText.isEmpty()) {
            String prefix = cp.soldOut ? "&c" : (!cp.openNow ? "&6" : "&e");
            lore.add(prefix + Chat.sanitize(cp.limitText));
        } else {
            if (cp.playerLimit > 0) {
                String period = (cp.playerLimitPeriod != null && !cp.playerLimitPeriod.isEmpty())
                        ? cp.playerLimitPeriod : "total";
                lore.add(Chat.fmt(core.text("menu-limit", "&7Limit: &f{count} per {period}"),
                        "{count}", String.valueOf(cp.playerLimit), "{period}", period));
            }
            if (cp.globalLimit > 0) {
                String gPeriod = (cp.globalLimitPeriod != null && !cp.globalLimitPeriod.isEmpty()
                        && !"ever".equalsIgnoreCase(cp.globalLimitPeriod))
                        ? " per " + cp.globalLimitPeriod : " total";
                lore.add(Chat.fmt(core.text("menu-global-limit", "&7Stock: &f{count}{period}"),
                        "{count}", String.valueOf(cp.globalLimit), "{period}", gPeriod));
            }
        }
        if (!cp.variants.isEmpty()) {
            String minPrice = lowestVariantPrice(cp.variants);
            if (minPrice != null) {
                lore.add(Chat.fmt(core.text("menu-price-variants", "&aFrom: &f{price} &7({count} options)"),
                        "{price}", minPrice, "{count}", String.valueOf(cp.variants.size())));
            }
            String choose = cp.soldOut
                    ? core.text("menu-sold-out", "&cSold out")
                    : (!cp.openNow
                        ? core.text("menu-closed", "&6Currently unavailable")
                        : core.text("menu-choose", "&e▶ Click to choose option"));
            if (choose != null && !choose.isEmpty()) lore.add(choose);
            return lore;
        }
        String eff = cp.effectiveAmount != null ? cp.effectiveAmount : cp.amount;
        double effNum = parseMoney(eff);
        double groupCredit = 0.0;
        boolean alreadyOwned = false;
        if (viewerName != null && !viewerName.isEmpty()
                && cp.cumulativeGroup != null && !cp.cumulativeGroup.isEmpty()) {
            StatsCache.PlayerStats ps = core.stats.player(viewerName);
            if (ps != null && ps.found) {
                String gk = cp.cumulativeGroup.toLowerCase(Locale.ROOT);
                Double cr = ps.creditByGroup.get(gk);
                if (cr != null && cr > 0) groupCredit = cr;
                String ownedName = ps.ownedProduct.get(gk);
                alreadyOwned = (effNum > 0 && groupCredit >= effNum - 0.005)
                        || (cp.name != null && cp.name.equalsIgnoreCase(ownedName));
            }
        }
        if (alreadyOwned) {
            lore.add(core.text("menu-already-owned", "&aAlready owned"));
            return lore;
        }
        if (effNum > 0 && groupCredit > 0 && effNum > groupCredit) {
            lore.add(Chat.fmt(core.text("menu-price-upgrade", "&aUpgrade: &f{price} &7(was &m{original}&7)"),
                    "{price}", formatLike(eff, effNum - groupCredit), "{original}", eff));
        } else if (cp.onSale && cp.amount != null && eff != null && !cp.amount.equals(eff)) {
            lore.add(Chat.fmt(core.text("menu-price-sale", "&aPrice: &f{price} &7(was &m{original}&7)"),
                    "{price}", eff, "{original}", cp.amount));
        } else if (eff != null) {
            lore.add(Chat.fmt(core.text("menu-price", "&aPrice: &f{price}"), "{price}", eff));
        }
        if (cp.hasRequiredInputsWithoutDefault()) {
            String hint = core.text("menu-inputs-hint", "&7Requires extra info at checkout");
            if (hint != null && !hint.isEmpty()) lore.add(hint);
        }
        String buy = cp.soldOut
                ? core.text("menu-sold-out", "&cSold out")
                : (!cp.openNow
                    ? core.text("menu-closed", "&6Currently unavailable")
                    : core.text("menu-buy", "&aLeft-click to buy &8· &bRight-click to add to cart"));
        if (buy != null && !buy.isEmpty()) lore.add(buy);
        return lore;
    }

    static double parseMoney(String s) {
        if (s == null || s.isEmpty()) return -1.0;
        StringBuilder cleaned = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') {
                cleaned.append(c);
            }
        }
        if (cleaned.length() == 0) return -1.0;
        try {
            return Double.parseDouble(cleaned.toString());
        } catch (NumberFormatException ignored) {
            return -1.0;
        }
    }

    static String formatLike(String sample, double val) {
        String num = String.format(Locale.ROOT, "%.2f", Math.max(0.0, val));
        if (sample == null || sample.isEmpty()) return num;
        int firstDigit = -1;
        for (int i = 0; i < sample.length(); i++) {
            char c = sample.charAt(i);
            if (c >= '0' && c <= '9') {
                firstDigit = i;
                break;
            }
        }
        return firstDigit > 0 ? sample.substring(0, firstDigit) + num : num;
    }

    static String lowestVariantPrice(List<Variant> variants) {
        String bestStr = null;
        BigDecimal bestVal = null;
        for (Variant v : variants) {
            String p = v.effectiveAmount != null ? v.effectiveAmount : v.amount;
            if (p == null || p.isEmpty()) continue;
            try {
                BigDecimal bd = new BigDecimal(p.replaceAll("[^0-9.-]", ""));
                if (bestVal == null || bd.compareTo(bestVal) < 0) {
                    bestVal = bd;
                    bestStr = p;
                }
            } catch (Exception ignored) {
                if (bestStr == null) bestStr = p;
            }
        }
        return bestStr;
    }

    static List<String> wrapWords(String text, int width, int maxLines) {
        List<String> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) return out;
        String[] words = text.trim().split("\\s+");
        StringBuilder cur = new StringBuilder();
        int i = 0;
        while (i < words.length) {
            String w = words[i];
            if (cur.length() == 0) {
                if (w.length() > width) {
                    cur.append(w, 0, Math.max(1, width - 1)).append("...");
                    out.add(cur.toString());
                    cur.setLength(0);
                    i++;
                } else {
                    cur.append(w);
                    i++;
                }
            } else if (cur.length() + 1 + w.length() <= width) {
                cur.append(' ').append(w);
                i++;
            } else {
                out.add(cur.toString());
                cur.setLength(0);
            }
            if (out.size() >= maxLines) break;
        }
        if (cur.length() > 0 && out.size() < maxLines) out.add(cur.toString());
        if (i < words.length && !out.isEmpty()) {
            String last = out.get(out.size() - 1);
            if (!last.endsWith("...")) {
                if (last.length() >= width) last = last.substring(0, width - 1);
                out.set(out.size() - 1, last + "...");
            }
        }
        return out;
    }

    // Helpers

    private static JsonArray asArray(JsonElement root, String key) {
        if (root == null) return null;
        if (root.isJsonArray()) return root.getAsJsonArray();
        if (root.isJsonObject() && root.getAsJsonObject().has(key)
                && root.getAsJsonObject().get(key).isJsonArray()) {
            return root.getAsJsonObject().getAsJsonArray(key);
        }
        return null;
    }

    private static String optString(JsonObject o, String key, String def) {
        if (!o.has(key)) return def;
        JsonElement el = o.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : def;
    }

    private static int optInt(JsonObject o, String key, int def) {
        if (o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isNumber()) {
            try {
                return o.get(key).getAsInt();
            } catch (Exception ignored) {
                return def;
            }
        }
        return def;
    }

    private static long optLong(JsonObject o, String key, long def) {
        if (o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isNumber()) {
            try {
                return o.get(key).getAsLong();
            } catch (Exception ignored) {
                return def;
            }
        }
        return def;
    }

    private static List<String> optStringList(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonArray()) return null;
        List<String> list = new ArrayList<>();
        for (JsonElement e : o.getAsJsonArray(key)) {
            if (e.isJsonPrimitive()) list.add(e.getAsString());
        }
        return list;
    }

    private static boolean optBool(JsonObject o, String key, boolean def) {
        if (o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isBoolean()) {
            return o.get(key).getAsBoolean();
        }
        return def;
    }

    static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
