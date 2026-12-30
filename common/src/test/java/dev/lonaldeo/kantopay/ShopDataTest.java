package dev.lonaldeo.kantopay;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class ShopDataTest {

    private static final Gson GSON = new Gson();

    private static KantoPayCore stubCore(Path dir) {
        Platform p = new Platform() {
            private final Log log = new Log() {
                @Override public void info(String m) {}
                @Override public void warning(String m) {}
                @Override public void warning(String m, Throwable t) {}
                @Override public void severe(String m) {}
                @Override public void fine(String m) {}
            };
            @Override public Config config() { return YamlConfig.empty(); }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "test"; }
            @Override public String serverType() { return "Test"; }
            @Override public Log log() { return log; }
            @Override public void async(Runnable task) { task.run(); }
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) { return () -> {}; }
            @Override public void syncLater(Runnable task, long ticks) { task.run(); }
            @Override public boolean isOnline(String player) { return false; }
            @Override public int freeSlots(String player) { return 36; }
            @Override public String playerUuid(String player) { return null; }
            @Override public List<String> onlinePlayerNames() { return Collections.emptyList(); }
            @Override public void sendMessage(String player, String legacy) {}
            @Override public void broadcast(String legacy) {}
            @Override public void playSoundAll(String soundName) {}
            @Override public void celebrate(String player, Celebrations.Effects fx) {}
            @Override public void notifyStaff(String legacy) {}
            @Override public boolean isStaff(String player) { return false; }
            @Override public String cannotRun(String command) { return null; }
            @Override public boolean dispatchConsole(String command) { return false; }
        };
        return new KantoPayCore(p);
    }

    @Test
    void parsesMainMenuAndBlankPaneTitle() {
        String json = "{\"menus\":["
                + "{\"id\":\"m-ranks\",\"name\":\"Ranks\",\"title\":\"Ranks\",\"command\":\"ranks\",\"is_main\":false,\"top_command\":true,\"rows\":3,\"layout\":[]},"
                + "{\"id\":\"m-home\",\"name\":\"Home\",\"title\":\"&6&lShop\",\"command\":\"shop\",\"is_main\":true,\"top_command\":true,\"rows\":3,\"layout\":["
                + "  {\"slot\":0,\"type\":\"item\",\"material\":\"BLACK_STAINED_GLASS_PANE\",\"name\":\" \"},"
                + "  {\"slot\":1,\"type\":\"item\",\"material\":\"NETHER_STAR\",\"name\":\"Discord\",\"action\":\"discord_link\"}"
                + "]}"
                + "]}";
        List<ShopData.Menu> menus = ShopData.parseMenus(GSON.fromJson(json, JsonElement.class));
        assertEquals(2, menus.size());
        ShopData.Menu main = ShopData.mainMenu(menus);
        assertNotNull(main);
        assertEquals("m-home", main.id);
        assertEquals(" ", main.layout.get(0).name);
        assertTrue(ShopData.isBlankItemName(main.layout.get(0).name));
        assertEquals("discord_link", main.layout.get(1).action);
    }

    @Test
    void parsesCatalogWithVariantsAndRendersDefaultLore(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        String json = "{\"products\":[{"
                + "\"id\":\"p1\",\"name\":\"Rank Bundle\",\"description\":\"Unlock perks across every realm!\",\"category\":\"Ranks\","
                + "\"amount\":\"300.00\",\"effective_amount\":\"250.00\",\"on_sale\":true,\"sale_percent\":17,\"icon\":\"DIAMOND\","
                + "\"variants\":[{\"id\":\"v1\",\"name\":\"30 Days\",\"amount\":\"250.00\",\"effective_amount\":\"250.00\"},"
                + "{\"id\":\"v2\",\"name\":\"Lifetime\",\"amount\":\"500.00\",\"effective_amount\":\"500.00\"}]"
                + "}]}";
        Map<String, ShopData.CatalogProduct> cat = ShopData.parseCatalog(GSON.fromJson(json, JsonElement.class));
        ShopData.CatalogProduct p = cat.get("p1");
        assertNotNull(p);
        assertEquals(2, p.variants.size());
        assertEquals(Integer.valueOf(17), p.salePercent);

        List<String> lore = ShopData.defaultProductLore(core, p);
        assertNotNull(lore);
        assertTrue(lore.stream().anyMatch(l -> l.contains("Unlock perks")));
        assertTrue(lore.stream().anyMatch(l -> l.contains("250.00") && l.contains("2 options")));
        assertTrue(lore.stream().anyMatch(l -> l.contains("-17%")));
        assertTrue(lore.stream().anyMatch(l -> l.contains("choose option")));

        String singleJson = "{\"products\":[{\"id\":\"p2\",\"name\":\"Diamond Kit\",\"amount\":\"50.00\",\"effective_amount\":\"50.00\"}]}";
        ShopData.CatalogProduct single = ShopData.parseCatalog(GSON.fromJson(singleJson, JsonElement.class)).get("p2");
        List<String> singleLore = ShopData.defaultProductLore(core, single);
        assertTrue(singleLore.stream().anyMatch(l -> l.contains("Left-click to buy") && l.contains("Right-click")));
    }

    @Test
    void expandsPlaceholdersAndRendersRichGradientLines(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        core.storeName = "MySMP";
        String expanded = ShopData.expandPlaceholders(
                core,
                "Steve",
                "Hi %player%, store=%kantopay_store%, extra=%foo%",
                s -> s.replace("%foo%", "bar"));
        assertEquals("Hi Steve, store=MySMP, extra=bar", expanded);

        assertEquals("§r", ShopData.renderItemLine(" ", "§f"));
        String rendered = ShopData.renderItemLine("<gradient:#ff0000:#00ff00>VIP</gradient>", "§f");
        assertTrue(rendered.startsWith("§r§f"));
        assertTrue(rendered.contains("§x") || rendered.contains("V"));
        assertEquals("§r§f&fRank".replace("&", "§"), ShopData.renderItemLine("&fRank", "§f"));
    }

    @Test
    void parsesMetadataAndRendersUpgradeOwnedDurationAndLimitLore(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        String json = "{\"products\":["
                + "{\"id\":\"vip\",\"name\":\"VIP\",\"cumulative_group\":\"ranks\",\"rank_order\":1,"
                + "\"expire_days\":30,\"player_limit\":1,\"player_limit_period\":\"month\",\"schedule_days\":7,"
                + "\"amount\":\"100.00\",\"effective_amount\":\"100.00\",\"on_sale\":false},"
                + "{\"id\":\"mvp\",\"name\":\"MVP\",\"cumulative_group\":\"ranks\",\"rank_order\":2,"
                + "\"expire_days\":30,\"player_limit\":2,\"player_limit_period\":\"lifetime\","
                + "\"amount\":\"250.00\",\"effective_amount\":\"250.00\",\"on_sale\":false}"
                + "]}";
        Map<String, ShopData.CatalogProduct> cat = ShopData.parseCatalog(GSON.fromJson(json, JsonElement.class));
        ShopData.CatalogProduct vip = cat.get("vip");
        ShopData.CatalogProduct mvp = cat.get("mvp");
        assertNotNull(vip);
        assertEquals("ranks", vip.cumulativeGroup);
        assertEquals(1, vip.rankOrder);
        assertEquals(30, vip.expireDays);
        assertEquals(1, vip.playerLimit);
        assertEquals("month", vip.playerLimitPeriod);
        assertEquals(7, vip.scheduleDays);

        StatsCache.PlayerStats ps = new StatsCache.PlayerStats();
        ps.found = true;
        ps.ownedProduct.put("ranks", "VIP");
        ps.ownedOrder.put("ranks", 1);
        ps.creditByGroup.put("ranks", 100.0);
        core.stats.cachePlayer("Alex", ps);

        List<String> ownedLore = ShopData.defaultProductLore(core, vip, "Alex");
        assertNotNull(ownedLore);
        assertTrue(ownedLore.stream().anyMatch(l -> l.contains("30 days")));
        assertTrue(ownedLore.stream().anyMatch(l -> l.contains("1 per month")));
        assertTrue(ownedLore.stream().anyMatch(l -> l.contains("Already owned")));
        assertFalse(ownedLore.stream().anyMatch(l -> l.contains("Click to buy")));

        List<String> upgradeLore = ShopData.defaultProductLore(core, mvp, "Alex");
        assertNotNull(upgradeLore);
        assertTrue(upgradeLore.stream().anyMatch(l -> l.contains("Upgrade:") && l.contains("150.00") && l.contains("250.00")));
        assertEquals("150.00 &7(upgrade from 250.00)", ShopEngine.displayPrice(core, "Alex", mvp));

        assertFalse(BedrockForms.isBedrockFormPlayer(core, "00000000-0000-0000-0000-000000000001"));
    }

    @Test
    void parsesRenewablesAndPicksSoonestExpiring(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        long now = System.currentTimeMillis();
        String in5h = java.time.Instant.ofEpochMilli(now + 5L * 3600_000L).toString();
        String in2d = java.time.Instant.ofEpochMilli(now + 48L * 3600_000L).toString();
        String exp3dAgo = java.time.Instant.ofEpochMilli(now - 72L * 3600_000L).toString();
        String in10d = java.time.Instant.ofEpochMilli(now + 10L * 86400_000L).toString();
        String playerJson = "{\"found\":true,\"orders\":4,\"spent\":500.0,\"purchases\":["
                + "{\"product_id\":\"p-later\",\"product\":\"MVP\",\"active\":true,\"expires_at\":\"" + in2d + "\"},"
                + "{\"product_id\":\"p-soon\",\"product\":\"VIP\",\"active\":true,\"expires_at\":\"" + in5h + "\"},"
                + "{\"product_id\":\"p-expired\",\"product\":\"Elite\",\"active\":false,\"expires_at\":\"" + exp3dAgo + "\"},"
                + "{\"product_id\":\"p-far\",\"product\":\"Legend\",\"active\":true,\"expires_at\":\"" + in10d + "\"}"
                + "]}";
        StatsCache.PlayerStats ps = StatsCache.parsePlayerStats(GSON.fromJson(playerJson, com.google.gson.JsonObject.class), now);
        assertEquals(3, ps.renewables.size());
        assertEquals("p-soon", ps.renewables.get(0).productId);
        assertEquals("p-later", ps.renewables.get(1).productId);
        assertEquals("p-expired", ps.renewables.get(2).productId);

        String catJson = "{\"products\":["
                + "{\"id\":\"p-soon\",\"name\":\"VIP\",\"amount\":\"100.00\"},"
                + "{\"id\":\"p-later\",\"name\":\"MVP\",\"amount\":\"200.00\"},"
                + "{\"id\":\"p-expired\",\"name\":\"Elite\",\"amount\":\"300.00\"}"
                + "]}";
        Map<String, ShopData.CatalogProduct> cat = ShopData.parseCatalog(GSON.fromJson(catJson, JsonElement.class));
        assertEquals("p-soon", ShopEngine.findRenewable(ps, cat, null).id);
        assertEquals("p-later", ShopEngine.findRenewable(ps, cat, "mvp").id);
        assertEquals("p-expired", ShopEngine.findRenewable(ps, cat, "elite").id);
        assertEquals("2d 4h", KantoPayCore.formatRemaining((48L + 4L) * 3600_000L + 10_000L));
        assertEquals("<1h", KantoPayCore.formatRemaining(20L * 60_000L));
        assertNotNull(core);
    }

    @Test
    void parsesImageUrlAndCheckoutInputs(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        String json = "{\"products\":[{\"id\":\"p-custom\",\"name\":\"GuildRename\",\"amount\":\"150.00\","
                + "\"image_url\":\"https://cdn.kantopay.com/icons/guild.png\","
                + "\"checkout_inputs\":[{\"key\":\"guild_tag\",\"label\":\"Guild Tag\",\"type\":\"text\",\"required\":true,\"default\":\"\"}]}]}";
        Map<String, ShopData.CatalogProduct> cat = ShopData.parseCatalog(GSON.fromJson(json, JsonElement.class));
        ShopData.CatalogProduct cp = cat.get("p-custom");
        assertNotNull(cp);
        assertEquals("https://cdn.kantopay.com/icons/guild.png", cp.imageUrl);
        assertEquals(1, cp.checkoutInputs.size());
        assertEquals("guild_tag", cp.checkoutInputs.get(0).key);
        assertTrue(cp.hasRequiredInputsWithoutDefault());
        List<String> lore = ShopData.defaultProductLore(core, cp);
        assertTrue(lore.stream().anyMatch(l -> l.contains("extra info")));
    }

    @Test
    void customizableBuyCommandPrecedenceAndValidation(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        assertEquals("buy", ShopData.parseBuyCommand(GSON.fromJson("{}", JsonElement.class)));
        assertEquals("shop", ShopData.parseBuyCommand(GSON.fromJson("{\"buy_command\":\" /Shop \"}", JsonElement.class)));
        assertEquals("buy", ShopData.parseBuyCommand(GSON.fromJson("{\"buy_command\":\"bad cmd!\"}", JsonElement.class)));
        assertNull(core.shop.activeBuyCommand());
        core.connected = true;
        assertEquals("buy", core.shop.activeBuyCommand());
        assertEquals("/buy", core.shop.displayBuyCommand());
    }

    @Test
    void parsesSoldOutAndScheduledProducts(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        String json = "{\"products\":["
                + "{\"id\":\"xmas\",\"name\":\"Christmas Crate\",\"amount\":\"199.00\",\"effective_amount\":\"199.00\","
                + "\"schedule_repeat\":\"year\",\"schedule_months\":2048,\"schedule_month_days\":16777216,"
                + "\"open_now\":false,\"sold_out\":false,\"limit_text\":\"Opens on 25 December\"},"
                + "{\"id\":\"oct18\",\"name\":\"Anniv Bundle\",\"amount\":\"299.00\",\"effective_amount\":\"299.00\","
                + "\"schedule_repeat\":\"year\",\"schedule_months\":512,\"schedule_month_days\":131072,"
                + "\"global_limit\":20,\"global_limit_period\":\"year\",\"open_now\":true,\"sold_out\":true,"
                + "\"global_remaining\":0,\"limit_text\":\"Open today · Sold out for this year\"}"
                + "]}";
        Map<String, ShopData.CatalogProduct> cat = ShopData.parseCatalog(GSON.fromJson(json, JsonElement.class));

        ShopData.CatalogProduct xmas = cat.get("xmas");
        assertNotNull(xmas);
        assertEquals("year", xmas.scheduleRepeat);
        assertEquals(2048, xmas.scheduleMonths);
        assertFalse(xmas.openNow);
        assertFalse(xmas.soldOut);
        assertNull(xmas.globalRemaining);
        List<String> xmasLore = ShopData.defaultProductLore(core, xmas);
        assertTrue(xmasLore.stream().anyMatch(l -> l.contains("Opens on 25 December")));
        assertTrue(xmasLore.stream().anyMatch(l -> l.contains("Currently unavailable")));
        assertFalse(xmasLore.stream().anyMatch(l -> l.contains("Click to buy")));

        ShopData.CatalogProduct oct18 = cat.get("oct18");
        assertNotNull(oct18);
        assertTrue(oct18.openNow);
        assertTrue(oct18.soldOut);
        assertEquals(Integer.valueOf(0), oct18.globalRemaining);
        List<String> octLore = ShopData.defaultProductLore(core, oct18);
        assertTrue(octLore.stream().anyMatch(l -> l.contains("Sold out for this year")));
        assertTrue(octLore.stream().anyMatch(l -> l.contains("Sold out")));
        assertFalse(octLore.stream().anyMatch(l -> l.contains("Click to buy")));
    }

    @Test
    void parsesBundleProductIdsAndRendersIncludedItems(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        String json = "{\"products\":["
                + "{\"id\":\"vip\",\"name\":\"VIP Rank\",\"amount\":\"100.00\",\"effective_amount\":\"100.00\"},"
                + "{\"id\":\"keys\",\"name\":\"5x Keys\",\"amount\":\"50.00\",\"effective_amount\":\"50.00\"},"
                + "{\"id\":\"starter\",\"name\":\"Holiday Bundle\",\"amount\":\"120.00\",\"effective_amount\":\"120.00\","
                + "\"bundle_product_ids\":[\"vip\",\"keys\"]}"
                + "]}";
        Map<String, ShopData.CatalogProduct> cat = ShopData.parseCatalog(GSON.fromJson(json, JsonElement.class));
        core.shop.setCatalogForTest(cat);
        ShopData.CatalogProduct bun = cat.get("starter");
        assertNotNull(bun);
        assertEquals(2, bun.bundleProductIds.size());
        List<String> lore = ShopData.defaultProductLore(core, bun);
        assertTrue(lore.stream().anyMatch(l -> l.contains("Includes:") && l.contains("VIP Rank") && l.contains("5x Keys")));
    }
}
