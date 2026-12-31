package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandHelpTest {

    @Test
    void adminFirstArgsAreStrictlyPermissionFiltered() {
        assertEquals(Collections.emptyList(), CommandHelp.adminFirstArgs(false, false));

        List<String> itemOnly = CommandHelp.adminFirstArgs(false, true);
        assertEquals(Arrays.asList("help", "gui", "item"), itemOnly);
        assertFalse(itemOnly.contains("reload"));
        assertFalse(itemOnly.contains("setup"));
        assertFalse(itemOnly.contains("status"));
        assertFalse(itemOnly.contains("doctor"));
        assertFalse(itemOnly.contains("test-delivery"));

        List<String> adminOnly = CommandHelp.adminFirstArgs(true, false);
        assertTrue(adminOnly.containsAll(Arrays.asList(
                "help", "gui", "status", "setup", "reload", "doctor",
                "lookup", "sendlink", "replay", "redeliver", "menus",
                "test-delivery", "celebrate", "lock-commands")));
        assertFalse(adminOnly.contains("item"));
        assertFalse(adminOnly.contains("cart"));
        assertFalse(adminOnly.contains("link"));
        assertFalse(adminOnly.contains("input"));

        List<String> both = CommandHelp.adminFirstArgs(true, true);
        assertTrue(both.contains("item"));
        assertTrue(both.contains("reload"));
    }

    @Test
    void proxyAdminFirstArgsRequireAdmin() {
        assertEquals(Collections.emptyList(), CommandHelp.proxyAdminFirstArgs(false));
        List<String> admin = CommandHelp.proxyAdminFirstArgs(true);
        assertTrue(admin.contains("help"));
        assertTrue(admin.contains("status"));
        assertTrue(admin.contains("reload"));
        assertTrue(admin.contains("redeliver"));
        assertFalse(admin.contains("item"));
    }

    @Test
    void buyFirstArgsRespectPlayerPermissionsAndNeverLeakInternalCommands() {
        assertEquals(Collections.emptyList(), CommandHelp.buyFirstArgs(false, true, true, true));

        List<String> basic = CommandHelp.buyFirstArgs(true, false, false, false);
        assertTrue(basic.containsAll(Arrays.asList(
                "products", "cart", "top", "renew", "link", "goals", "code", "giftcard", "help")));
        assertFalse(basic.contains("gift"));
        assertFalse(basic.contains("purchases"));
        assertFalse(basic.contains("claim"));
        assertFalse(basic.contains("input"));
        assertFalse(basic.contains("reload"));
        assertFalse(basic.contains("setup"));

        List<String> full = CommandHelp.buyFirstArgs(true, true, true, true);
        assertTrue(full.containsAll(Arrays.asList("gift", "purchases", "claim")));
        assertFalse(full.contains("input"));
        assertFalse(full.contains("status"));
        assertFalse(full.contains("test-delivery"));
    }

    @Test
    void granularBuyPermissionsHideIndividualSubcommands() {
        List<String> minimalArgs = CommandHelp.buyFirstArgs(true, false, false, false, false, false, false, false, false);
        assertTrue(minimalArgs.containsAll(Arrays.asList("products", "code", "giftcard", "help")));
        for (String opt : Arrays.asList("cart", "top", "renew", "link", "goals", "gift", "purchases", "claim")) {
            assertFalse(minimalArgs.contains(opt), "Unexpected subcommand: " + opt);
        }

        String minimalHelp = String.join("\n", CommandHelp.playerBuyHelp(
                "/buy", false, false, false, false, false, false, false, false));
        assertTrue(minimalHelp.contains("/buy products"));
        assertTrue(minimalHelp.contains("/buy code <code>"));
        for (String opt : Arrays.asList("/buy cart", "/buy gift ", "/buy top", "/buy renew",
                "/buy link", "/buy goals", "/buy purchases", "/buy claim")) {
            assertFalse(minimalHelp.contains(opt), "Unexpected help line: " + opt);
        }
        assertFalse(minimalHelp.contains(" & "));

        List<String> linkOnlyArgs = CommandHelp.buyFirstArgs(true, false, false, false, true, false, false, false, false);
        assertTrue(linkOnlyArgs.contains("link"));
        for (String opt : Arrays.asList("cart", "top", "renew", "goals", "gift", "purchases", "claim")) {
            assertFalse(linkOnlyArgs.contains(opt), "Unexpected subcommand with link only: " + opt);
        }

        String linkOnlyHelp = String.join("\n", CommandHelp.playerBuyHelp(
                "/buy", false, false, false, true, false, false, false, false));
        assertTrue(linkOnlyHelp.contains("/buy link"));
        for (String opt : Arrays.asList("/buy cart", "/buy gift ", "/buy top", "/buy renew",
                "/buy goals", "/buy purchases", "/buy claim")) {
            assertFalse(linkOnlyHelp.contains(opt), "Unexpected help line with link only: " + opt);
        }
        assertFalse(linkOnlyHelp.contains(" & "));
    }

    @Test
    void rootCommandHidingSeparatesPlayersFromAdminsAndStripsClutter() {
        // Regular player with /buy active
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay", "KantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("kp", "KantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay:kantopay", "KantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay:buy", "KantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("localhostkantopay:kp", "localhostKantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("kpbuy", "KantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("cart", "KantoPay", false, false, true));
        assertTrue(CommandHelp.shouldHideRootCommand("renew", "KantoPay", false, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("buy", "KantoPay", false, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("gift", "KantoPay", false, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("purchases", "KantoPay", false, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("redeliver", "KantoPay", false, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("vip", "KantoPay", false, false, true));

        // Regular player when /buy is not registered (e.g. Tebex owns /buy)
        assertFalse(CommandHelp.shouldHideRootCommand("kpbuy", "KantoPay", false, false, false));
        assertFalse(CommandHelp.shouldHideRootCommand("cart", "KantoPay", false, false, false));
        assertFalse(CommandHelp.shouldHideRootCommand("renew", "KantoPay", false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay", "KantoPay", false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("kp", "KantoPay", false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay:kpbuy", "KantoPay", false, false, false));

        // Admin and item-only staff still see /kantopay & /kp, without namespace duplicates
        assertFalse(CommandHelp.shouldHideRootCommand("kantopay", "KantoPay", true, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("kp", "KantoPay", true, false, true));
        assertFalse(CommandHelp.shouldHideRootCommand("kantopay", "KantoPay", false, true, true));
        assertFalse(CommandHelp.shouldHideRootCommand("kp", "KantoPay", false, true, true));
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay:kantopay", "KantoPay", true, true, true));
        assertTrue(CommandHelp.shouldHideRootCommand("kpbuy", "KantoPay", true, false, true));

        // While disconnected, player store commands are hidden from autocomplete
        assertTrue(CommandHelp.shouldHideRootCommand("buy", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("kpbuy", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("cart", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("renew", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("gift", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("purchases", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("redeliver", "KantoPay", false, false, false, false));
        assertTrue(CommandHelp.shouldHideRootCommand("kantopay", "KantoPay", false, false, false, false));
        assertFalse(CommandHelp.shouldHideRootCommand("kp", "KantoPay", true, false, false, false));
    }

    @Test
    void helpCardsFormatCustomCommandAndRespectRoleBoundaries() {
        String playerBasic = String.join("\n", CommandHelp.playerBuyHelp("/shop", false, false, false));
        assertTrue(playerBasic.contains("/shop products"));
        assertFalse(playerBasic.contains("/shop gift "));
        assertFalse(playerBasic.contains("/shop purchases"));
        assertFalse(playerBasic.contains("/shop claim"));
        assertFalse(playerBasic.contains("/kantopay"));
        assertFalse(playerBasic.contains("/kp "));

        String playerFull = String.join("\n", CommandHelp.playerBuyHelp("shop", true, true, true));
        assertTrue(playerFull.contains("/shop gift [player] [product]"));
        assertTrue(playerFull.contains("/shop top"));
        assertTrue(playerFull.contains("/shop purchases"));
        assertTrue(playerFull.contains("/shop claim"));

        String adminNoItems = String.join("\n", CommandHelp.adminServerHelp("3.13.0", "/shop", false, true));
        assertTrue(adminNoItems.contains("KantoPay Admin &7(v3.13.0)"));
        assertTrue(adminNoItems.contains("/kp gui"));
        assertTrue(adminNoItems.contains("/kp setup"));
        assertTrue(adminNoItems.contains("/kp status"));
        assertTrue(adminNoItems.contains("Shop: &7/shop"));
        assertTrue(adminNoItems.contains("More tools: &7/kp help all"));
        assertFalse(adminNoItems.contains("/kp item"));
        assertFalse(adminNoItems.contains("/kp replay"));
        assertFalse(adminNoItems.contains("/kp lock-commands"));
        assertFalse(adminNoItems.contains("/kp celebrate"));
        assertFalse(adminNoItems.contains("/kp test-delivery"));

        String adminOffline = String.join("\n", CommandHelp.adminServerHelp("3.13.0", "/buy", true, false));
        assertTrue(adminOffline.contains("/kp item"));
        assertTrue(adminOffline.contains("Store offline"));

        String adminAdv = String.join("\n", CommandHelp.adminServerAdvancedHelp("3.13.0"));
        assertTrue(adminAdv.contains("/kp test-delivery"));
        assertTrue(adminAdv.contains("/kp celebrate"));
        assertTrue(adminAdv.contains("/kp lock-commands"));
        assertTrue(adminAdv.contains("/kp replay"));
        assertTrue(adminAdv.contains("/kp redeliver"));

        String itemStaff = String.join("\n", CommandHelp.itemStaffHelp("3.13.0"));
        assertTrue(itemStaff.contains("/kp item gui"));
        assertTrue(itemStaff.contains("/kp item import"));
        assertTrue(itemStaff.contains("/kp item list"));
        assertTrue(itemStaff.contains("/kp item kit"));
        assertTrue(itemStaff.contains("/kp item give"));
        assertTrue(itemStaff.contains("/kp item sync"));
        assertTrue(itemStaff.contains("/kp item help all"));
        assertFalse(itemStaff.contains("/kp item scan"));
        assertFalse(itemStaff.contains("/kp setup"));
        assertFalse(itemStaff.contains("/kp reload"));

        String itemAdv = String.join("\n", CommandHelp.itemAdvancedHelp("3.13.0"));
        assertTrue(itemAdv.contains("/kp item edit"));
        assertTrue(itemAdv.contains("/kp item info"));
        assertTrue(itemAdv.contains("/kp item delete"));
        assertTrue(itemAdv.contains("/kp item scan"));
        assertTrue(itemAdv.contains("/kp item pull"));

        String proxy = String.join("\n", CommandHelp.adminProxyHelp("3.13.0"));
        assertTrue(proxy.contains("KantoPay Proxy Admin &7(v3.13.0)"));
        assertTrue(proxy.contains("/kp redeliver"));
        assertTrue(proxy.contains("/kp help all"));
        assertFalse(proxy.contains("/kp item"));
        assertFalse(proxy.contains("/kp replay"));

        String proxyAdv = String.join("\n", CommandHelp.adminProxyAdvancedHelp("3.13.0"));
        assertTrue(proxyAdv.contains("/kp test-delivery"));
        assertTrue(proxyAdv.contains("/kp replay"));

        for (String card : Arrays.asList(playerBasic, playerFull, adminNoItems, adminOffline, adminAdv, itemStaff, itemAdv, proxy, proxyAdv)) {
            assertFalse(card.contains(" & "), "Help card must not contain bare ' & ' (Chat.color turns '&' into '§'):\n" + card);
        }
    }

    @Test
    void parseClickActionDistinguishesRunVsSuggestAndFooters() {
        CommandHelp.ClickAction runStatus = CommandHelp.parseClickAction("&f/kp status &7- Quick status");
        assertEquals("/kp status", runStatus.command);
        assertTrue(runStatus.runDirectly);

        CommandHelp.ClickAction fillSetup = CommandHelp.parseClickAction("&f/kp setup <code> &7- Connect");
        assertEquals("/kp setup ", fillSetup.command);
        assertFalse(fillSetup.runDirectly);

        CommandHelp.ClickAction fillReload = CommandHelp.parseClickAction("&f/kp reload [config|all] &7- Reload");
        assertEquals("/kp reload ", fillReload.command);
        assertFalse(fillReload.runDirectly);

        CommandHelp.ClickAction moreTools = CommandHelp.parseClickAction("&8More tools: &7/kp help all &8· Shop: &7/buy");
        assertEquals("/kp help all", moreTools.command);
        assertTrue(moreTools.runDirectly);

        CommandHelp.ClickAction backHelp = CommandHelp.parseClickAction("&8Everyday commands: &7/kp help");
        assertEquals("/kp help", backHelp.command);
        assertTrue(backHelp.runDirectly);

        assertEquals(null, CommandHelp.parseClickAction("&6=== KantoPay Admin ==="));
    }

    @Test
    void runtimeKeyOverrideAndBriefDiagnosisWork() {
        Platform.Config cfg = (Platform.Config) java.lang.reflect.Proxy.newProxyInstance(
                Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class},
                (p, m, a) -> {
                    if ("getString".equals(m.getName())) return "api-key".equals(a[0]) ? "kp_live_from_config" : a[1];
                    if ("getStringList".equals(m.getName())) return Collections.emptyList();
                    return a != null && a.length > 1 ? a[1] : null;
                });
        Platform.Log log = (Platform.Log) java.lang.reflect.Proxy.newProxyInstance(
                Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Log.class}, (p, m, a) -> null);
        Platform plat = (Platform) java.lang.reflect.Proxy.newProxyInstance(
                Platform.class.getClassLoader(),
                new Class<?>[]{Platform.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "config": case "messages": case "celebrations": return cfg;
                        case "log": return log;
                        case "dataFolder": return new java.io.File("plugins/KantoPay");
                        case "version": return "3.13.0";
                        case "serverType": return "Paper";
                        default: return null;
                    }
                });
        KantoPayCore core = new KantoPayCore(plat);
        core.api.setRuntimeKeyOverride("kp_live_runtime_override");
        assertEquals("kp_live_runtime_override", core.api.apiKey());
        assertFalse(core.api.usingEnvKey());
        assertTrue(core.api.keySource().contains("runtime key"));

        KantoPayApi.Diagnosis d = core.api.diagnose(401, "{\"message\":\"Invalid or expired API key\"}", "GET", "/rewards/info", "");
        assertTrue(d.briefProblem.length() < 120, d.briefProblem);
        assertTrue(d.briefFix.length() < 120, d.briefFix);
        assertFalse(d.briefProblem.contains("deliberately cannot tell"), d.briefProblem);

        KantoPayApi.Diagnosis dMenus = core.api.diagnose(401, "{\"message\":\"Invalid or expired API key\"}", "GET", "/menus", "");
        assertTrue(d.sameAuthFailureAs(dMenus));
        KantoPayApi.Diagnosis d503a = core.api.diagnose(503, "", "GET", "/rewards/info", "");
        KantoPayApi.Diagnosis d503b = core.api.diagnose(503, "", "GET", "/menus", "");
        assertFalse(d503a.sameAuthFailureAs(d503b));
    }

    @Test
    void auditLogKeepsCappedNewestFirstRecentDeliveries() {
        AuditLog log = new AuditLog(null);
        for (int i = 1; i <= 50; i++) {
            log.recordStaffTest("admin", "Player" + i, "say hi " + i, i % 5 != 0, i % 5 == 0 ? "boom" : null);
        }
        List<AuditLog.Entry> entries = log.recentDeliveries();
        assertEquals(45, entries.size());
        assertEquals("Player50", entries.get(0).player);
        assertTrue(entries.get(0).failed);
        assertEquals("boom", entries.get(0).reason);
        assertEquals("Player6", entries.get(44).player);
    }
}
