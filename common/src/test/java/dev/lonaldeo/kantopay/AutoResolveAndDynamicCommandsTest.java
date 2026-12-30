package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class AutoResolveAndDynamicCommandsTest {

    @Test
    void rewritePlayerTokenReplacesOnlyArgumentTokens() {
        assertEquals(
                "lp user .Cool_Guy parent add vip",
                DeliveryPoller.rewritePlayerToken("lp user Cool_Guy parent add vip", "Cool_Guy", ".Cool_Guy")
        );
        // Case-insensitive match
        assertEquals(
                "crate key .Steve common 1",
                DeliveryPoller.rewritePlayerToken("crate key steve common 1", "Steve", ".Steve")
        );
        // Never rewrites command root (index 0) even if same word as player name
        assertEquals(
                "steve give .Steve diamond 1",
                DeliveryPoller.rewritePlayerToken("steve give steve diamond 1", "steve", ".Steve")
        );
        // Never corrupts substrings inside unrelated words
        assertEquals(
                "eco give .Sam 100 sample",
                DeliveryPoller.rewritePlayerToken("eco give Sam 100 sample", "Sam", ".Sam")
        );
        // No-op when identical or null
        assertEquals(
                "eco give .Sam 100",
                DeliveryPoller.rewritePlayerToken("eco give .Sam 100", ".Sam", ".Sam")
        );
    }

    @Test
    void deliveryWithPlayerCreatesUpdatedCopyWhenDifferent() {
        JsonObject obj = new JsonObject();
        obj.addProperty("id", "d1");
        obj.addProperty("command", "eco give Cool_Guy 100");
        obj.addProperty("player", "Cool_Guy");
        obj.addProperty("requires_online", true);
        Delivery orig = Delivery.parse(obj);
        assertSame(orig, orig.withPlayer("Cool_Guy"));
        Delivery updated = orig.withPlayer(".Cool_Guy");
        assertNotEquals(orig, updated);
        assertEquals(".Cool_Guy", updated.player);
        assertEquals("d1", updated.id);
    }

    @Test
    void checkCannotRunUsesPlatformDynamicPluginResult(@TempDir Path dir) {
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
            @Override public boolean hasShop() { return true; }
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
            @Override public String dynamicCommandPlugin() { return "Skript"; }
            @Override public String cannotRun(String command) {
                if (command.startsWith("kantopay ")) return "item check ran";
                return null;
            }
            @Override public boolean dispatchConsole(String command) { return true; }
        };
        KantoPayCore core = new KantoPayCore(p);
        assertNull(core.checkCannotRun("cratekeys Steve 1", null));
        assertEquals("Skript", p.dynamicCommandPlugin());
        assertEquals("item check ran", core.checkCannotRun("kantopay item give abc Steve", null));
    }
}
