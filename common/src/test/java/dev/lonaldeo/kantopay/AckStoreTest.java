package dev.lonaldeo.kantopay;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class AckStoreTest {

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
    void chunksLargeBatchesToMax50(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        AckStore store = core.acks;
        store.load();
        for (int i = 0; i < 120; i++) {
            store.record(new AckStore.Result("del-" + i, true, null));
        }
        List<Integer> chunkSizes = new ArrayList<>();
        store.flushWithSender(jsonBody -> {
            JsonObject obj = GSON.fromJson(jsonBody, JsonObject.class);
            chunkSizes.add(obj.getAsJsonArray("results").size());
            return new KantoPayApi.Response(200, "{}", "");
        });
        assertEquals(3, chunkSizes.size());
        assertEquals(50, chunkSizes.get(0));
        assertEquals(50, chunkSizes.get(1));
        assertEquals(20, chunkSizes.get(2));
        assertTrue(store.isEmpty());
        assertTrue(store.alreadyHandled("del-0"));
        assertTrue(store.alreadyHandled("del-119"));
    }

    @Test
    void bisects4xxBatchAndPersistsQuarantinedPoisonPill(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        AckStore store = core.acks;
        store.load();
        store.record(new AckStore.Result("good-1", true, null));
        store.record(new AckStore.Result("bad-pill", true, null));
        store.record(new AckStore.Result("good-2", true, null));

        AtomicInteger calls = new AtomicInteger();
        store.flushWithSender(jsonBody -> {
            calls.incrementAndGet();
            JsonObject obj = GSON.fromJson(jsonBody, JsonObject.class);
            JsonArray arr = obj.getAsJsonArray("results");
            for (int i = 0; i < arr.size(); i++) {
                if ("bad-pill".equals(arr.get(i).getAsJsonObject().get("id").getAsString())) {
                    return new KantoPayApi.Response(422, "{\"error\":\"bad\"}", "");
                }
            }
            return new KantoPayApi.Response(200, "{}", "");
        });

        assertTrue(calls.get() >= 3);
        assertTrue(store.isEmpty());
        assertEquals(1, store.quarantinedSize());
        assertTrue(store.alreadyHandled("bad-pill"));
        assertTrue(store.alreadyHandled("good-1"));
        assertTrue(store.alreadyHandled("good-2"));

        // Reload from disk and verify quarantined and delivered IDs both persist.
        AckStore reloaded = new AckStore(core);
        reloaded.load();
        assertTrue(reloaded.isEmpty());
        assertEquals(1, reloaded.quarantinedSize());
        assertTrue(reloaded.alreadyHandled("bad-pill"));
        assertTrue(reloaded.alreadyHandled("good-1"));
        assertTrue(reloaded.alreadyHandled("good-2"));
    }

    @Test
    void persistsBoundedDeliveredTailAcrossRestarts(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        AckStore store = core.acks;
        store.load();
        // Flush an older batch first, then 500 newer items, so insertion order into deliveredIds
        // is deterministic (pendingAcks itself is a ConcurrentHashMap).
        for (int i = 0; i < 50; i++) {
            store.record(new AckStore.Result("old-" + i, true, null));
        }
        store.flushWithSender(jsonBody -> new KantoPayApi.Response(200, "{}", ""));
        for (int i = 0; i < 500; i++) {
            store.record(new AckStore.Result("new-" + i, true, null));
        }
        store.flushWithSender(jsonBody -> new KantoPayApi.Response(200, "{}", ""));
        assertTrue(store.isEmpty());

        AckStore reloaded = new AckStore(core);
        reloaded.load();
        // Oldest 50 were trimmed past the 500-entry persisted tail; newest 500 remain handled.
        assertFalse(reloaded.alreadyHandled("old-0"));
        assertFalse(reloaded.alreadyHandled("old-49"));
        assertTrue(reloaded.alreadyHandled("new-0"));
        assertTrue(reloaded.alreadyHandled("new-499"));
    }

    @Test
    void quarantinesInvalidOutcomeFrom200ResultsArray(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        AckStore store = core.acks;
        store.load();
        store.record(new AckStore.Result("bad-status", true, null));
        store.flushWithSender(jsonBody -> new KantoPayApi.Response(200,
                "{\"results\":[{\"id\":\"bad-status\",\"outcome\":\"invalid_status\"}]}", ""));
        assertTrue(store.isEmpty());
        assertEquals(1, store.quarantinedSize());
        assertTrue(store.alreadyHandled("bad-status"));
    }

    @Test
    void transient403And404And408RetryWithoutQuarantine(@TempDir Path dir) {
        KantoPayCore core = stubCore(dir);
        AckStore store = core.acks;
        store.load();
        store.record(new AckStore.Result("del-1", true, null));
        for (int code : new int[]{403, 404, 408, 413}) {
            store.flushWithSender(jsonBody -> new KantoPayApi.Response(code, "", ""));
            assertFalse(store.isEmpty(), "HTTP " + code + " must keep ack queued");
            assertEquals(0, store.quarantinedSize(), "HTTP " + code + " must not quarantine");
        }
    }
}
