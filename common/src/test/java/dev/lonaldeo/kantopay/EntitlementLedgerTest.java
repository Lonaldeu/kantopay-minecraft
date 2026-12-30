package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

final class EntitlementLedgerTest {

    @Test
    void recordsPrunesAndReplaysGrantsAcrossSaveReload(@TempDir Path dir) {
        AtomicBoolean trackingOn = new AtomicBoolean(true);
        List<String> dispatched = new ArrayList<>();

        Platform.Config cfg = new Platform.Config() {
            @Override public String getString(String path, String def) { return def; }
            @Override public boolean getBoolean(String path, boolean def) {
                return "track-entitlements".equals(path) ? trackingOn.get() : def;
            }
            @Override public int getInt(String path, int def) { return def; }
            @Override public double getDouble(String path, double def) { return def; }
            @Override public List<String> getStringList(String path) {
                return "custom-entitlement-commands".equals(path)
                        ? Collections.singletonList("givekit|removekit")
                        : Collections.emptyList();
            }
        };
        Platform plat = new Platform() {
            private final Log log = new Log() {
                @Override public void info(String m) {}
                @Override public void warning(String m) {}
                @Override public void warning(String m, Throwable t) {}
                @Override public void severe(String m) {}
                @Override public void fine(String m) {}
            };
            @Override public Config config() { return cfg; }
            @Override public Config messages() { return cfg; }
            @Override public Config celebrations() { return cfg; }
            @Override public void reloadConfigs() {}
            @Override public File dataFolder() { return dir.toFile(); }
            @Override public boolean isEnabled() { return true; }
            @Override public String version() { return "test"; }
            @Override public String serverType() { return "Test"; }
            @Override public Log log() { return log; }
            @Override public boolean isOnline(String p) { return true; }
            @Override public int freeSlots(String p) { return 36; }
            @Override public String playerUuid(String p) { return null; }
            @Override public List<String> onlinePlayerNames() { return Collections.emptyList(); }
            @Override public void sendMessage(String p, String l) {}
            @Override public void broadcast(String l) {}
            @Override public void playSoundAll(String s) {}
            @Override public void celebrate(String p, Celebrations.Effects fx) {}
            @Override public void notifyStaff(String l) {}
            @Override public boolean isStaff(String p) { return false; }
            @Override public String cannotRun(String c) { return null; }
            @Override public boolean dispatchConsole(String cmd) { dispatched.add(cmd); return true; }
            @Override public void async(Runnable r) { r.run(); }
            @Override public Task asyncLater(Runnable r, long t) { return () -> {}; }
            @Override public void sync(Runnable r) { r.run(); }
            @Override public void syncLater(Runnable r, long t) {}
        };

        KantoPayCore core1 = new KantoPayCore(plat);
        try {
            core1.entitlements.recordGrant("Steve", "lp user Steve parent add vip", "VIP", "tx_1");
            core1.entitlements.recordGrant("Steve", "lp user Steve permission set essentials.fly true", "Fly", "tx_2");
            core1.entitlements.recordGrant("Steve", "givekit Steve diamond", "Kit", "tx_3");
            core1.entitlements.recordGrant("Steve", "give Steve diamond 1", "IgnoredItem", "tx_4");

            assertEquals(3, core1.entitlements.entriesFor("steve").size());

            core1.entitlements.recordRevocation("Steve", "lp user Steve parent remove vip");
            core1.entitlements.recordRevocation("Steve", "removekit Steve diamond");
            assertEquals(1, core1.entitlements.entriesFor("Steve").size());
        } finally {
            core1.audit.close();
        }

        // Reload in fresh instance from disk
        KantoPayCore core2 = new KantoPayCore(plat);
        try {
            core2.entitlements.load();
            assertEquals(1, core2.entitlements.entriesFor("Steve").size());

            List<String> dryOut = new ArrayList<>();
            core2.entitlements.replay("Steve", true, dryOut::addAll);
            assertTrue(dryOut.get(0).contains("Would replay"));
            assertTrue(dispatched.isEmpty());

            List<String> liveOut = new ArrayList<>();
            core2.entitlements.replay("all", false, liveOut::addAll);
            assertTrue(liveOut.get(0).contains("Replayed"));
            assertEquals(Collections.singletonList("lp user Steve permission set essentials.fly true"), dispatched);
        } finally {
            core2.audit.close();
        }
    }
}
