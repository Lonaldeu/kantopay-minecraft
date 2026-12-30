package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnalyticsCollectorTest {

    @Test
    void secretAndPiiKeysAreStrippedRecursively() {
        JsonObject raw = new JsonObject();
        raw.addProperty("package_id", "vip_plus");
        raw.addProperty("qty", 2);
        raw.addProperty("rcon_password", "secret123");
        raw.addProperty("api_key", "kp_live_abc");
        raw.addProperty("player_ip", "1.2.3.4");
        raw.addProperty("chat_message", "hello world");
        raw.addProperty("buyer_email", "a@b.com");
        JsonObject nested = new JsonObject();
        nested.addProperty("safe_key_ignored", "nope"); // contains "key"
        nested.addProperty("tier", "gold");
        nested.addProperty("db_token", "tok");
        raw.add("nested", nested);

        JsonObject clean = AnalyticsCollector.sanitizeProps(raw);
        assertEquals("vip_plus", clean.get("package_id").getAsString());
        assertEquals(2, clean.get("qty").getAsInt());
        assertFalse(clean.has("rcon_password"));
        assertFalse(clean.has("api_key"));
        assertFalse(clean.has("player_ip"));
        assertFalse(clean.has("chat_message"));
        assertFalse(clean.has("buyer_email"));
        JsonObject cn = clean.getAsJsonObject("nested");
        assertEquals("gold", cn.get("tier").getAsString());
        assertFalse(cn.has("safe_key_ignored"));
        assertFalse(cn.has("db_token"));
    }

    @Test
    void remoteOptOutClearsQueueAndDropsFutureEvents() {
        List<String> sent = new ArrayList<>();
        AnalyticsCollector collector = new AnalyticsCollector(null, body -> {
            sent.add(body);
            return new KantoPayApi.Response(200, "{\"accepted\":1,\"analytics_enabled\":true}", "");
        });

        collector.onPlayerJoin("Steve", "11111111-1111-1111-1111-111111111111", false, "en_us");
        assertEquals(1, collector.queuedCount());

        collector.setRemoteEnabled(false);
        assertFalse(collector.isEnabled());
        assertEquals(0, collector.queuedCount());

        collector.trackStoreView("Steve", "cmd");
        assertEquals(0, collector.queuedCount());
        collector.flush();
        assertTrue(sent.isEmpty());
    }

    @Test
    void queueIsBoundedAtMaxQueueCapacity() {
        AnalyticsCollector collector = new AnalyticsCollector(null,
                body -> new KantoPayApi.Response(200, "{\"accepted\":100}", ""));
        for (int i = 0; i < AnalyticsCollector.MAX_QUEUE + 75; i++) {
            collector.trackStoreView("Player" + i, "cmd");
        }
        assertEquals(AnalyticsCollector.MAX_QUEUE, collector.queuedCount());
    }

    @Test
    void joinQuitAndFlushProduceValidBatchAndRespectServerOptOutResponse() {
        List<String> payloads = new ArrayList<>();
        AnalyticsCollector collector = new AnalyticsCollector(null, body -> {
            payloads.add(body);
            return new KantoPayApi.Response(200, "{\"accepted\":2,\"analytics_enabled\":false}", "");
        });

        collector.onPlayerJoin("Alex", null, true, "fil_ph");
        collector.onPlayerQuit("Alex");
        assertEquals(2, collector.queuedCount());

        collector.flush();
        assertEquals(1, payloads.size());
        assertEquals(0, collector.queuedCount());
        // Server response signaled analytics_enabled: false -> collector disables immediately.
        assertFalse(collector.isEnabled());

        JsonObject root = JsonParser.parseString(payloads.get(0)).getAsJsonObject();
        assertEquals(1, root.get("schema_version").getAsInt());
        JsonArray events = root.getAsJsonArray("events");
        assertEquals(2, events.size());
        assertEquals("player_join", events.get(0).getAsJsonObject().get("event").getAsString());
        assertEquals("bedrock", events.get(0).getAsJsonObject().getAsJsonObject("props").get("client").getAsString());
        assertEquals("player_quit", events.get(1).getAsJsonObject().get("event").getAsString());
        assertTrue(events.get(1).getAsJsonObject().getAsJsonObject("props").has("session_ms"));
    }

    @Test
    void authAndRateLimitFailuresTriggerBackoffUntilCleared() {
        List<String> attempts = new ArrayList<>();
        AnalyticsCollector collector = new AnalyticsCollector(null, body -> {
            attempts.add(body);
            return new KantoPayApi.Response(401, "{\"error\":\"unauthorized\"}", "");
        });

        collector.trackStoreView("Steve", "cmd");
        collector.flush();
        assertEquals(1, attempts.size());
        assertTrue(collector.backoffUntilMs() > System.currentTimeMillis());

        // Subsequent flush during backoff does not hit the sender again.
        collector.trackStoreView("Alex", "cmd");
        collector.flush();
        assertEquals(1, attempts.size());
    }
}
