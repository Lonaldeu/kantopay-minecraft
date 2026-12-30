package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.HttpURLConnection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeliveryHardeningTest {

    private static final class CapturingLog implements Platform.Log {
        final List<String> warnings = new ArrayList<>();
        final List<String> severes = new ArrayList<>();

        @Override public void info(String m) {}
        @Override public void warning(String m) { warnings.add(m); }
        @Override public void warning(String m, Throwable t) { warnings.add(m); }
        @Override public void severe(String m) { severes.add(m); }
        @Override public void fine(String m) {}
    }

    private static Platform stubPlatform(final Path dataDir, final CapturingLog log) {
        final Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) {
                if ("api-key".equals(path)) return "kp_live_testkey123456";
                return def;
            }
            @Override public boolean getBoolean(String path, boolean def) { return def; }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) { return Collections.emptyList(); }
        };
        return new Platform() {
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dataDir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "3.13.0"; }
            @Override public String serverType() { return "Paper"; }
            @Override public Log log() { return log; }
            @Override public boolean hasShop() { return false; }
            @Override public void async(Runnable task) {}
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) { return () -> {}; }
            @Override public void syncLater(Runnable task, long ticks) {}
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
    }

    @Test
    void instanceIdIsValidDistinctAndSentOnAuthenticatedRequests(@TempDir Path dir) throws Exception {
        CapturingLog log = new CapturingLog();
        KantoPayCore core1 = new KantoPayCore(stubPlatform(dir, log));
        KantoPayCore core2 = new KantoPayCore(stubPlatform(dir, log));

        String id1 = core1.api.instanceId();
        String id2 = core2.api.instanceId();
        assertNotNull(id1);
        assertNotNull(id2);
        assertNotEquals(id1, id2);
        assertTrue(id1.length() <= 64 && id1.matches("[A-Za-z0-9._-]+"), id1);

        HttpURLConnection authConn = core1.api.open("/rewards/sync", "GET");
        try {
            assertEquals(id1, authConn.getRequestProperty("X-KantoPay-Instance"));
        } finally {
            authConn.disconnect();
        }

        HttpURLConnection anonConn = core1.api.openAnonymous("/servers/claim", "POST");
        try {
            assertNull(anonConn.getRequestProperty("X-KantoPay-Instance"));
        } finally {
            anonConn.disconnect();
        }
    }

    @Test
    void serverWarningThrottlesUpdatesSurfacesInStatusAndClears(@TempDir Path dir) {
        CapturingLog log = new CapturingLog();
        KantoPayCore core = new KantoPayCore(stubPlatform(dir, log));

        JsonObject warn1 = new JsonObject();
        warn1.addProperty("warning", "  Two servers\nusing the same key  ");
        warn1.addProperty("active_instances", 2);

        long t0 = 1_000_000L;
        core.recordServerWarning(warn1, t0);
        assertEquals("Two servers using the same key", core.getServerWarning());
        assertEquals(2, core.serverWarningInstances);
        assertEquals(1, log.warnings.size());
        assertTrue(log.warnings.get(0).contains("Two servers using the same key"));

        // Status includes warning for staff/sensitive callers, hides it for non-sensitive callers.
        assertTrue(core.statusLines("server", true).stream()
                .anyMatch(l -> l.contains("Two servers using the same key")));
        assertFalse(core.statusLines("server", false).stream()
                .anyMatch(l -> l.contains("Two servers using the same key")));

        // Same warning within 30 minutes is throttled.
        core.recordServerWarning(warn1, t0 + (29L * 60_000L));
        assertEquals(1, log.warnings.size());

        // At 30 minutes it logs again.
        core.recordServerWarning(warn1, t0 + (30L * 60_000L));
        assertEquals(2, log.warnings.size());

        // Different warning text logs immediately.
        JsonObject warn2 = new JsonObject();
        warn2.addProperty("warning", "Three instances detected on this key");
        warn2.addProperty("active_instances", 3);
        core.recordServerWarning(warn2, t0 + (30L * 60_000L) + 1_000L);
        assertEquals(3, log.warnings.size());
        assertEquals("Three instances detected on this key", core.getServerWarning());

        // Absent warning clears state cleanly.
        core.recordServerWarning(new JsonObject(), t0 + (31L * 60_000L));
        assertNull(core.getServerWarning());
        assertEquals(0, core.serverWarningInstances);
        assertFalse(core.statusLines("server", true).stream()
                .anyMatch(l -> l.contains("Three instances detected")));
    }

    @Test
    void instanceLockDetectsDuplicateStartupAndReleasesOnDisable(@TempDir Path dir) {
        CapturingLog log1 = new CapturingLog();
        CapturingLog log2 = new CapturingLog();
        CapturingLog log3 = new CapturingLog();

        KantoPayCore core1 = new KantoPayCore(stubPlatform(dir, log1));
        KantoPayCore core2 = new KantoPayCore(stubPlatform(dir, log2));
        KantoPayCore core3 = new KantoPayCore(stubPlatform(dir, log3));

        try {
            core1.enable(true);
            assertTrue(core1.hasInstanceLock());
            assertNull(core1.instanceLockWarning());
            assertTrue(log1.severes.isEmpty());

            // Second core on the exact same dataFolder detects lock contention immediately.
            core2.enable(true);
            assertFalse(core2.hasInstanceLock());
            assertNotNull(core2.instanceLockWarning());
            assertFalse(log2.severes.isEmpty());
            assertTrue(core2.statusLines("server", true).stream()
                    .anyMatch(l -> l.contains(".instance.lock")));

            core2.disable();
            core1.disable();
            assertFalse(core1.hasInstanceLock());

            // After release, a fresh instance acquires cleanly.
            core3.enable(true);
            assertTrue(core3.hasInstanceLock());
            assertNull(core3.instanceLockWarning());
            assertTrue(log3.severes.isEmpty());
        } finally {
            core3.disable();
            core2.disable();
            core1.disable();
        }
    }

    @Test
    void syncRoutingAndUnsupportedFallbackStatuses() {
        assertTrue(DeliveryPoller.shouldUseSync(null, true, true));
        assertTrue(DeliveryPoller.shouldUseSync("", true, true));
        assertFalse(DeliveryPoller.shouldUseSync("Steve", true, true));
        assertFalse(DeliveryPoller.shouldUseSync(null, false, true));
        assertFalse(DeliveryPoller.shouldUseSync(null, true, false));

        assertTrue(DeliveryPoller.isSyncUnsupportedStatus(404));
        assertTrue(DeliveryPoller.isSyncUnsupportedStatus(405));
        assertTrue(DeliveryPoller.isSyncUnsupportedStatus(501));
        assertFalse(DeliveryPoller.isSyncUnsupportedStatus(200));
        assertFalse(DeliveryPoller.isSyncUnsupportedStatus(401));
        assertFalse(DeliveryPoller.isSyncUnsupportedStatus(500));
    }

    @Test
    void staffJoinWarningPrefersLockWarningDedupesAndClears(@TempDir Path dir) {
        CapturingLog log = new CapturingLog();
        KantoPayCore core = new KantoPayCore(stubPlatform(dir, log));

        assertNull(core.staffWarningLine());

        JsonObject warn = new JsonObject();
        warn.addProperty("warning", "Two servers are using this API key");
        core.recordServerWarning(warn, 1_000L);

        String line1 = core.staffWarningLine();
        assertNotNull(line1);
        assertTrue(line1.contains("Two servers are using this API key"));
        assertTrue(core.firstTimeToldWarning("Steve", line1));
        assertFalse(core.firstTimeToldWarning("steve", line1));
        assertTrue(core.firstTimeToldWarning("Alex", line1));

        // Instance lock warning takes precedence over backend warning and triggers a fresh notice.
        core.instanceLockWarning = "Lock held by another JVM";
        String lockLine = core.staffWarningLine();
        assertNotNull(lockLine);
        assertTrue(lockLine.contains("Lock held by another JVM"));
        assertTrue(core.firstTimeToldWarning("Steve", lockLine));

        // Clearing both warnings resets state cleanly.
        core.instanceLockWarning = null;
        core.recordServerWarning(new JsonObject(), 2_000L);
        assertNull(core.staffWarningLine());
        // If warning returns later, staff are notified again.
        core.recordServerWarning(warn, 3_000L);
        assertTrue(core.firstTimeToldWarning("Steve", core.staffWarningLine()));
    }

    @Test
    void menusDiskCacheRoundtripsAndIgnoresCorruptFiles(@TempDir Path dir) throws Exception {
        CapturingLog log = new CapturingLog();
        KantoPayCore writer = new KantoPayCore(stubPlatform(dir, log));
        String json = "{\"buy_command\":\"shop\",\"menus\":[{\"id\":\"m1\",\"name\":\"Ranks\","
                + "\"command\":\"ranks\",\"rows\":3,\"sort_order\":0,\"is_main\":true,"
                + "\"top_command\":true,\"layout\":[]}]}";
        writer.shop.saveMenusCache(json);

        // Fresh core loads cached menus + buy command synchronously from disk with zero network calls.
        KantoPayCore reader = new KantoPayCore(stubPlatform(dir, log));
        assertTrue(reader.shop.menus().isEmpty());
        reader.shop.loadDiskCache();
        assertEquals(1, reader.shop.menus().size());
        assertEquals("ranks", reader.shop.menus().get(0).command);
        assertEquals("shop", reader.shop.activeBuyCommand());

        // Corrupt JSON cache is ignored safely without throwing.
        java.nio.file.Files.write(dir.resolve("menus-cache.json"),
                "{not valid json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        KantoPayCore resilient = new KantoPayCore(stubPlatform(dir, log));
        resilient.shop.loadDiskCache();
        assertTrue(resilient.shop.menus().isEmpty());
    }

    @Test
    void deliveryDelayMsComputesElapsedAndHandlesMissingOrClockSkew() {
        assertEquals(-1L, DeliveryPoller.computeDeliveryDelayMs(0L, 10_000L));
        assertEquals(-1L, DeliveryPoller.computeDeliveryDelayMs(-50L, 10_000L));
        assertEquals(0L, DeliveryPoller.computeDeliveryDelayMs(12_000L, 10_000L));
        assertEquals(4_250L, DeliveryPoller.computeDeliveryDelayMs(5_750L, 10_000L));
    }

    @Test
    void sseIdlePollIntervalRelaxesOnlyWhenConnectedAndIdle() {
        // SSE connected + 0 pending -> relaxes from 30s default to 120s.
        assertEquals(120_000L, DeliveryPoller.effectivePollIntervalMs(0L, true, 0));
        assertEquals(120_000L, DeliveryPoller.effectivePollIntervalMs(30_000L, true, 0));
        // Longer backend next_check is respected.
        assertEquals(300_000L, DeliveryPoller.effectivePollIntervalMs(300_000L, true, 0));
        // Held/pending deliveries keep the fast cadence even when SSE is connected.
        assertEquals(30_000L, DeliveryPoller.effectivePollIntervalMs(0L, true, 2));
        // Disconnected SSE uses the regular cadence.
        assertEquals(30_000L, DeliveryPoller.effectivePollIntervalMs(0L, false, 0));
        assertEquals(15_000L, DeliveryPoller.effectivePollIntervalMs(15_000L, false, 0));
    }

    @Test
    void checkCannotRunHonorsVerifyToggleAllowlistAndItemGive(@TempDir Path dir) {
        final java.util.Map<String, Object> opts = new java.util.HashMap<>();
        opts.put("verify-commands", Boolean.TRUE);
        final java.util.List<String> allow = new ArrayList<>();
        final boolean[] cannotRunCalled = {false};

        Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) {
                if ("api-key".equals(path)) return "kp_live_testkey123456";
                return def;
            }
            @Override public boolean getBoolean(String path, boolean def) {
                Object v = opts.get(path);
                return v instanceof Boolean ? (Boolean) v : def;
            }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) {
                if ("command-allowlist".equals(path)) return allow;
                return Collections.emptyList();
            }
        };
        CapturingLog log = new CapturingLog();
        Platform p = new Platform() {
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "3.13.0"; }
            @Override public String serverType() { return "Paper"; }
            @Override public Log log() { return log; }
            @Override public void async(Runnable task) {}
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) { return () -> {}; }
            @Override public void syncLater(Runnable task, long ticks) {}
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
            @Override public String cannotRun(String command) {
                cannotRunCalled[0] = true;
                if (CommandSafety.isItemGive(command)) return CommandSafety.NO_ITEMS_HERE;
                return CommandSafety.noSuchCommand(command.split("\\s+")[0]);
            }
            @Override public boolean dispatchConsole(String command) { return true; }
        };
        KantoPayCore core = new KantoPayCore(p);

        // Default verify-commands=true with empty allowlist calls platform.cannotRun.
        CommandSafety.Guard emptyGuard = CommandSafety.Guard.of(cfg);
        String err = core.checkCannotRun("cratekeys give Steve 1", emptyGuard);
        assertNotNull(err);
        assertTrue(cannotRunCalled[0]);
        assertTrue(err.contains("verify-commands: false"));

        // Allowlisted root bypasses CommandMap check (Skript / MyCommand support).
        allow.add("cratekeys");
        cannotRunCalled[0] = false;
        CommandSafety.Guard allowGuard = CommandSafety.Guard.of(cfg);
        assertNull(core.checkCannotRun("cratekeys give Steve 1", allowGuard));
        assertFalse(cannotRunCalled[0]);

        // Non-allowlisted root still checks platform.cannotRun.
        assertNotNull(core.checkCannotRun("othercmd Steve", allowGuard));
        assertTrue(cannotRunCalled[0]);

        // verify-commands=false bypasses regular commands, but still validates kantopay item give.
        allow.clear();
        opts.put("verify-commands", Boolean.FALSE);
        cannotRunCalled[0] = false;
        assertNull(core.checkCannotRun("cratekeys give Steve 1", CommandSafety.Guard.of(cfg)));
        assertFalse(cannotRunCalled[0]);
        assertEquals(CommandSafety.NO_ITEMS_HERE,
                core.checkCannotRun("kantopay item give sword Steve", CommandSafety.Guard.of(cfg)));
    }

    @Test
    void statsGatingAndForbiddenCooldownAndBatchPath(@TempDir Path dir) {
        final boolean[] hasShop = {false};
        final boolean[] hasPlaceholders = {false};
        final String[] apiKey = {"kp_live_validkey123456"};
        Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) {
                if ("api-key".equals(path)) return apiKey[0];
                return def;
            }
            @Override public boolean getBoolean(String path, boolean def) { return def; }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) { return Collections.emptyList(); }
        };
        CapturingLog log = new CapturingLog();
        Platform p = new Platform() {
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "3.13.0"; }
            @Override public String serverType() { return "Velocity"; }
            @Override public Log log() { return log; }
            @Override public boolean hasShop() { return hasShop[0]; }
            @Override public boolean hasPlaceholders() { return hasPlaceholders[0]; }
            @Override public void async(Runnable task) {}
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) { return () -> {}; }
            @Override public void syncLater(Runnable task, long ticks) {}
            @Override public boolean isOnline(String player) { return false; }
            @Override public int freeSlots(String player) { return -1; }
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
        KantoPayCore core = new KantoPayCore(p);

        // Velocity without shop or placeholders skips eager join player fetches.
        assertFalse(core.stats.shouldFetchOnJoin());

        // Enabling placeholders enables join fetches.
        hasPlaceholders[0] = true;
        assertTrue(core.stats.shouldFetchOnJoin());

        // 403 cooldown pauses background stats until clear() (reload).
        core.stats.recordForbidden();
        assertTrue(core.stats.isForbidden());
        assertFalse(core.stats.shouldFetchOnJoin());
        assertEquals(1, log.warnings.size());
        core.stats.recordForbidden();
        assertEquals(1, log.warnings.size()); // logged once

        core.stats.clear();
        assertFalse(core.stats.isForbidden());
        assertTrue(core.stats.shouldFetchOnJoin());

        // Shop server with loaded catalog containing only permanent non-cumulative products skips join fetch.
        hasPlaceholders[0] = false;
        hasShop[0] = true;
        assertTrue(core.stats.shouldFetchOnJoin()); // before catalog loads
        ShopData.CatalogProduct plain = new ShopData.CatalogProduct();
        plain.id = "keys";
        plain.name = "Crate Keys";
        core.shop.setCatalogForTest(Collections.singletonMap("keys", plain));
        assertFalse(core.stats.shouldFetchOnJoin());

        // Adding an expiring product re-enables join fetch for renewal reminders.
        plain.expireDays = 30;
        assertTrue(core.stats.shouldFetchOnJoin());

        // Placeholder API key blocks join stats and reportServerCommands.
        apiKey[0] = "kp_live_your_key_here";
        assertFalse(core.stats.shouldFetchOnJoin());
        core.reportServerCommands(); // must return early with no network call

        // Batch path formatting & join poll coalescing path.
        assertEquals("/server/players?names=Steve,Alex",
                StatsCache.buildBatchPlayersPath(java.util.Arrays.asList("Steve", "Alex")));
        assertEquals("/rewards/pending?player=Steve",
                DeliveryPoller.coalesceJoinPollPath(Collections.singletonList("Steve")));
        assertEquals("/rewards/pending",
                DeliveryPoller.coalesceJoinPollPath(java.util.Arrays.asList("Steve", "Alex")));
    }

    @Test
    void joinPollCoalescingSchedulesOnceAndSkipsWhenStoppedOrPlaceholderKey(@TempDir Path dir) {
        final int[] scheduledCount = {0};
        final String[] key = {"kp_live_your_key_here"};
        Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) {
                if ("api-key".equals(path)) return key[0];
                return def;
            }
            @Override public boolean getBoolean(String path, boolean def) { return def; }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) { return Collections.emptyList(); }
        };
        CapturingLog log = new CapturingLog();
        Platform p = new Platform() {
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "3.13.0"; }
            @Override public String serverType() { return "Paper"; }
            @Override public Log log() { return log; }
            @Override public void async(Runnable task) {}
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) {
                scheduledCount[0]++;
                return () -> {};
            }
            @Override public void syncLater(Runnable task, long ticks) {}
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
        KantoPayCore core = new KantoPayCore(p);

        // Before start or with placeholder key, nothing is scheduled.
        core.poller.scheduleJoinPoll("Steve");
        assertEquals(0, scheduledCount[0]);

        core.poller.start();
        int afterStart = scheduledCount[0]; // 1 for initial poll
        core.poller.scheduleJoinPoll("Steve");
        assertEquals(afterStart, scheduledCount[0]); // still blocked by placeholder key

        // With valid key, 3 players joining within the window schedule one coalesced flush task.
        key[0] = "kp_live_realkey999999";
        core.poller.scheduleJoinPoll("Steve");
        core.poller.scheduleJoinPoll("Alex");
        core.poller.scheduleJoinPoll("Notch");
        assertEquals(afterStart + 1, scheduledCount[0]);
        core.poller.stop();
    }

    @Test
    void disableDoesNotBlockMainThreadWhenAnalyticsAndAcksQueued(@TempDir Path dir) {
        CapturingLog log = new CapturingLog();
        final boolean[] enabled = {true};
        Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) {
                if ("api-key".equals(path)) return "kp_live_testkey123456";
                return def;
            }
            @Override public boolean getBoolean(String path, boolean def) { return def; }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) { return Collections.emptyList(); }
        };
        Platform p = new Platform() {
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return enabled[0]; }
            @Override public String version() { return "3.13.0"; }
            @Override public String serverType() { return "Paper"; }
            @Override public Log log() { return log; }
            @Override public void async(Runnable task) {}
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) { return () -> {}; }
            @Override public void syncLater(Runnable task, long ticks) {}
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
        KantoPayCore core = new KantoPayCore(p);
        core.enable(true);
        core.acks.record(new AckStore.Result("del-shutdown-1", true, null));
        core.analytics.trackStoreView("Steve", "cmd");
        assertTrue(core.analytics.queuedCount() > 0);

        enabled[0] = false;
        long startNs = System.nanoTime();
        core.disable();
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue(elapsedMs < 200L, "disable() stalled caller thread for " + elapsedMs + "ms");
        assertFalse(core.hasInstanceLock());
        assertEquals(0, core.analytics.queuedCount());
        assertTrue(java.nio.file.Files.isRegularFile(dir.resolve("pending-acks.json")));
    }

    @Test
    void rewardStreamStopDoesNotBlockCallerWhenPlatformDisabled(@TempDir Path dir) throws Exception {
        CapturingLog log = new CapturingLog();
        final boolean[] enabled = {false};
        Platform p = new Platform() {
            @Override public Config config() { return YamlConfig.empty(); }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return enabled[0]; }
            @Override public String version() { return "3.13.0"; }
            @Override public String serverType() { return "Paper"; }
            @Override public Log log() { return log; }
            @Override public void async(Runnable task) {
                throw new IllegalStateException("scheduler unavailable during disable");
            }
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) { return () -> {}; }
            @Override public void syncLater(Runnable task, long ticks) {}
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
        KantoPayCore core = new KantoPayCore(p);
        java.util.concurrent.CountDownLatch disconnectStarted = new java.util.concurrent.CountDownLatch(1);
        HttpURLConnection slowConn = new HttpURLConnection(new java.net.URI("https://kantopay.com/rewards/stream").toURL()) {
            @Override public void disconnect() {
                disconnectStarted.countDown();
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException ignored) {
                }
            }
            @Override public boolean usingProxy() { return false; }
            @Override public void connect() {}
        };
        core.stream.setActiveConnectionForTest(slowConn);

        long startNs = System.nanoTime();
        core.stream.stop();
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue(elapsedMs < 200L, "RewardStream.stop() blocked caller thread for " + elapsedMs + "ms");
        assertTrue(disconnectStarted.await(1, java.util.concurrent.TimeUnit.SECONDS),
                "disconnect() was not invoked asynchronously on daemon thread");
    }
}
