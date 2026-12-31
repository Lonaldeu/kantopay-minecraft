package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReloadConfigTest {

    private static Platform.Config stubConfig(final String apiKey, final boolean sse, final String readError) {
        return new Platform.Config() {
            @Override public String getString(String path, String def) {
                if ("api-key".equals(path)) return apiKey;
                return def;
            }
            @Override public boolean getBoolean(String path, boolean def) {
                if ("sse-delivery".equals(path)) return sse;
                return def;
            }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) { return Collections.emptyList(); }
            @Override public String readError() { return readError; }
        };
    }

    @Test
    void normalizeReloadScopeHandlesAliasesAndUnknowns() {
        assertEquals("config", KantoPayCore.normalizeReloadScope(null));
        assertEquals("config", KantoPayCore.normalizeReloadScope(""));
        assertEquals("config", KantoPayCore.normalizeReloadScope("  "));
        assertEquals("all", KantoPayCore.normalizeReloadScope("all"));
        assertEquals("all", KantoPayCore.normalizeReloadScope("FULL"));
        assertEquals("all", KantoPayCore.normalizeReloadScope("api"));
        assertEquals("config", KantoPayCore.normalizeReloadScope("config"));
        assertEquals("config", KantoPayCore.normalizeReloadScope("Cfg"));
        assertEquals("config", KantoPayCore.normalizeReloadScope(" configs "));
        assertEquals("config", KantoPayCore.normalizeReloadScope("YML"));
        assertNull(KantoPayCore.normalizeReloadScope("invalid"));
    }

    @Test
    void reloadConfigOnlySkipsNetworkUnlessApiSettingsChange(@TempDir Path dir) {
        AtomicInteger configReloads = new AtomicInteger();
        AtomicInteger asyncCalls = new AtomicInteger();
        AtomicBoolean activeKeyChanged = new AtomicBoolean(false);
        AtomicBoolean pendingKeyChange = new AtomicBoolean(false);
        AtomicBoolean brokenYaml = new AtomicBoolean(false);

        Platform platform = new Platform() {
            private final Log log = new Log() {
                @Override public void info(String m) {}
                @Override public void warning(String m) {}
                @Override public void warning(String m, Throwable t) {}
                @Override public void severe(String m) {}
                @Override public void fine(String m) {}
            };

            @Override public Config config() {
                return stubConfig(
                        activeKeyChanged.get() ? "kp_test_newkey" : "kp_live_oldkey",
                        true,
                        brokenYaml.get() ? "YAML error at line 2" : null);
            }
            @Override public Config messages() { return YamlConfig.empty(); }
            @Override public Config celebrations() { return YamlConfig.empty(); }
            @Override public void reloadConfigs() {
                configReloads.incrementAndGet();
                activeKeyChanged.set(pendingKeyChange.get());
            }
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "test"; }
            @Override public String serverType() { return "Test"; }
            @Override public Log log() { return log; }
            @Override public boolean hasShop() { return true; }
            @Override public void async(Runnable task) { asyncCalls.incrementAndGet(); }
            @Override public void sync(Runnable task) { task.run(); }
            @Override public Task asyncLater(Runnable task, long ticks) {
                asyncCalls.incrementAndGet();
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

        KantoPayCore core = new KantoPayCore(platform);
        try {
            core.connected = true;
            core.storeName = "Concord";

            // Normal config-only reload: no async API calls, connection state kept, single confirmation line.
            List<String> out1 = new ArrayList<>();
            core.reloadConfigOnly(out1::add);
            assertEquals(1, configReloads.get());
            assertEquals(0, asyncCalls.get());
            assertTrue(core.connected);
            assertEquals("Concord", core.storeName);
            assertFalse(core.testMode);
            assertEquals(1, out1.size());
            assertTrue(out1.get(0).contains("Config reloaded"));

            // When api-key changes on disk reload, testMode updates and auto-reconnect runs.
            pendingKeyChange.set(true);
            List<String> out2 = new ArrayList<>();
            core.reloadConfigOnly(out2::add);
            assertEquals(2, configReloads.get());
            assertTrue(asyncCalls.get() > 0);
            assertTrue(core.testMode);
            assertTrue(out2.get(0).contains("reconnecting"));

            // When YAML is invalid, config error is reported.
            brokenYaml.set(true);
            List<String> out3 = new ArrayList<>();
            core.reloadConfigOnly(out3::add);
            assertEquals(1, out3.size());
            assertTrue(out3.get(0).contains("YAML error at line 2"));
        } finally {
            core.audit.close();
        }
    }
}
