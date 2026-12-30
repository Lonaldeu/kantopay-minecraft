package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class PlaceholdersTest {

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
    void resolvesModeSseAndSessionPlaceholders(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        assertEquals("live", Placeholders.resolve(core, "Steve", "mode"));
        core.testMode = true;
        assertEquals("test", Placeholders.resolve(core, "Steve", "mode"));
        assertEquals("off", Placeholders.resolve(core, "Steve", "sse"));

        ShopEngine.BuyerSession s = core.shop.session("Steve");
        s.promoCode = "CREATOR";
        s.giftCardCode = "GC-1234";
        s.giftRecipient = "Alex";

        assertEquals("CREATOR", Placeholders.resolve(core, "Steve", "session_promo"));
        assertEquals("GC-1234", Placeholders.resolve(core, "Steve", "session_giftcard"));
        assertEquals("Alex", Placeholders.resolve(core, "Steve", "session_gift"));
        assertEquals("", Placeholders.resolve(core, "Nobody", "session_promo"));
    }
}
