package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Opt-outable telemetry collector for JVM KantoPay platforms. Strips secret/PII keys before
 * queuing, honors local and remote opt-out, skips {@code kp_test_*} keys, and caps the queue
 * at {@value #MAX_QUEUE} events.
 */
public final class AnalyticsCollector {

    static final int MAX_QUEUE = 250;
    static final int MAX_BATCH = 100;
    private static final long FLUSH_TICKS = 45L * 20L;      // 45 seconds
    private static final long SNAPSHOT_TICKS = 300L * 20L;  // 5 minutes

    private static final String[] BLOCKED_KEY_SUBSTRINGS = {
            "password", "passwd", "token", "secret", "key", "rcon",
            "card", "cvv", "pan", "email", "phone", "chat", "message",
            "ip", "address", "cookie", "auth", "credential", "ssn"
    };

    interface Sender {
        KantoPayApi.Response send(String jsonBody);
    }

    private final KantoPayCore core;
    private final Sender sender;
    private final long startedAtMs = System.currentTimeMillis();

    private final Deque<JsonObject> queue = new ArrayDeque<>();
    private final Map<String, Long> joinTimes = new ConcurrentHashMap<>();
    private final Map<String, Long> cartFirstAddAt = new ConcurrentHashMap<>();

    private volatile boolean remoteEnabled = true;
    private volatile boolean running = false;
    private volatile long backoffUntilMs = 0L;
    private volatile Platform.Task flushTask;
    private volatile Platform.Task snapshotTask;

    AnalyticsCollector(KantoPayCore core) {
        this(core, body -> core.api.request("POST", "/server/events", body));
    }

    // Package-private for unit tests.
    AnalyticsCollector(KantoPayCore core, Sender sender) {
        this.core = core;
        this.sender = sender;
    }

    /** True only when both local config and store dashboard allow telemetry, and key is live. */
    public boolean isEnabled() {
        if (core != null && core.testMode) return false;
        if (!remoteEnabled) return false;
        if (core == null || core.platform == null) return true;
        return core.config().getBoolean("analytics.enabled", true);
    }

    public void setRemoteEnabled(boolean enabled) {
        this.remoteEnabled = enabled;
        if (!enabled) {
            clearQueue();
        }
    }

    private final java.util.concurrent.atomic.AtomicInteger epoch = new java.util.concurrent.atomic.AtomicInteger(0);

    public void start() {
        if (core == null || core.platform == null || !core.platform.isEnabled()) return;
        stop();
        backoffUntilMs = 0L;
        running = true;
        int myEpoch = epoch.get();
        scheduleFlush(myEpoch);
        scheduleSnapshot(myEpoch);
    }

    public void stop() {
        epoch.incrementAndGet();
        running = false;
        Platform.Task ft = flushTask;
        flushTask = null;
        if (ft != null) ft.cancel();
        Platform.Task st = snapshotTask;
        snapshotTask = null;
        if (st != null) st.cancel();
        joinTimes.clear();
        cartFirstAddAt.clear();
        clearQueue();
    }

    public int queuedCount() {
        synchronized (queue) {
            return queue.size();
        }
    }

    private void clearQueue() {
        synchronized (queue) {
            queue.clear();
        }
    }

    // Event emitters

    public void onPlayerJoin(String playerName, String playerUuid, boolean bedrock, String locale) {
        if (!isEnabled() || playerName == null || playerName.trim().isEmpty()) return;
        String key = playerName.trim().toLowerCase(Locale.ROOT);
        joinTimes.put(key, System.currentTimeMillis());

        JsonObject props = new JsonObject();
        String client = bedrock ? "bedrock" : defaultClientKind();
        props.addProperty("client", client);
        if (locale != null && !locale.trim().isEmpty()) {
            props.addProperty("locale", truncate(locale.trim(), 24));
        }
        enqueue("player_join", playerName.trim(), playerUuid, props);
    }

    public void onPlayerQuit(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) return;
        String key = playerName.trim().toLowerCase(Locale.ROOT);
        Long joinedAt = joinTimes.remove(key);
        cartFirstAddAt.remove(key);
        if (!isEnabled() || joinedAt == null) return;

        long sessionMs = Math.max(0L, Math.min(86_400_000L, System.currentTimeMillis() - joinedAt));
        JsonObject props = new JsonObject();
        props.addProperty("session_ms", sessionMs);
        enqueue("player_quit", playerName.trim(), null, props);
    }

    public void trackStoreView(String playerName, String entryPoint) {
        if (!isEnabled()) return;
        JsonObject props = new JsonObject();
        props.addProperty("entry_point", entryPoint != null ? truncate(entryPoint, 32) : "cmd");
        props.addProperty("device", "pc");
        enqueue("store_view", playerName, null, props);
    }

    public void trackPackageView(String playerName, String packageId, String packageName, String category) {
        if (!isEnabled()) return;
        JsonObject props = new JsonObject();
        if (packageId != null) props.addProperty("package_id", truncate(packageId, 64));
        if (packageName != null) props.addProperty("package_name", truncate(packageName, 120));
        if (category != null && !category.isEmpty()) props.addProperty("category", truncate(category, 64));
        enqueue("package_view", playerName, null, props);
    }

    public void trackCartAdd(String playerName, String packageId, String packageName, int qty, double price) {
        if (!isEnabled()) return;
        if (playerName != null && !playerName.trim().isEmpty()) {
            cartFirstAddAt.putIfAbsent(playerName.trim().toLowerCase(Locale.ROOT), System.currentTimeMillis());
        }
        JsonObject props = new JsonObject();
        if (packageId != null) props.addProperty("package_id", truncate(packageId, 64));
        if (packageName != null) props.addProperty("package_name", truncate(packageName, 120));
        props.addProperty("qty", Math.max(1, qty));
        props.addProperty("price", price);
        props.addProperty("currency", "PHP");
        enqueue("cart_add", playerName, null, props);
    }

    public void trackCheckoutStart(String playerName, double cartValue, String coupon) {
        if (!isEnabled()) return;
        JsonObject props = new JsonObject();
        props.addProperty("cart_value", cartValue);
        if (coupon != null && !coupon.trim().isEmpty()) {
            props.addProperty("coupon", truncate(coupon.trim(), 48));
        }
        if (playerName != null && !playerName.trim().isEmpty()) {
            Long t0 = cartFirstAddAt.remove(playerName.trim().toLowerCase(Locale.ROOT));
            if (t0 != null) {
                props.addProperty("ms_since_cart_add", Math.max(0L, System.currentTimeMillis() - t0));
            }
        }
        enqueue("checkout_start", playerName, null, props);
    }

    public void trackDeliveryResult(String orderId, boolean success, long delayMs, int retries,
                                    boolean playerOnline, String error) {
        if (!isEnabled()) return;
        JsonObject props = new JsonObject();
        if (orderId != null) props.addProperty("order_id", truncate(orderId, 64));
        props.addProperty("success", success);
        if (delayMs >= 0) props.addProperty("delay_ms", delayMs);
        props.addProperty("retries", Math.max(0, retries));
        props.addProperty("player_online", playerOnline);
        if (error != null && !error.trim().isEmpty()) {
            props.addProperty("error", truncate(error.trim(), 160));
        }
        enqueue("delivery_result", null, null, props);
    }

    public void trackDeathOrPvpLoss(String playerName, String worldName) {
        if (!isEnabled() || playerName == null || playerName.trim().isEmpty()) return;
        JsonObject props = new JsonObject();
        if (worldName != null && !worldName.trim().isEmpty()) {
            props.addProperty("world", truncate(worldName.trim(), 64));
        }
        enqueue("death_or_pvp_loss", playerName.trim(), null, props);
    }

    public void recordServerSnapshot() {
        if (!isEnabled() || core == null || core.platform == null) return;
        JsonObject props = new JsonObject();
        int online = core.platform.onlinePlayerCount();
        props.addProperty("online", Math.max(0, online));
        props.addProperty("uptime_s", Math.max(0L, (System.currentTimeMillis() - startedAtMs) / 1000L));
        double[] tps = core.platform.recentTps();
        if (tps != null && tps.length >= 1 && !Double.isNaN(tps[0]) && tps[0] > 0) {
            props.addProperty("tps_1m", round1(tps[0]));
            if (tps.length >= 2 && !Double.isNaN(tps[1]) && tps[1] > 0) props.addProperty("tps_5m", round1(tps[1]));
            if (tps.length >= 3 && !Double.isNaN(tps[2]) && tps[2] > 0) props.addProperty("tps_15m", round1(tps[2]));
        }
        double mspt = core.platform.averageMspt();
        if (!Double.isNaN(mspt) && mspt >= 0) {
            props.addProperty("mspt_avg", round1(mspt));
        }
        String sw = core.platform.serverType();
        if (sw != null && !sw.isEmpty()) props.addProperty("server_software", truncate(sw, 48));
        String mc = core.platform.mcVersion();
        if (mc != null && !mc.isEmpty()) props.addProperty("mc_version", truncate(mc, 32));
        enqueue("server_snapshot", null, null, props);
    }

    void enqueue(String eventName, String playerName, String playerUuid, JsonObject rawProps) {
        if (!isEnabled() || eventName == null || eventName.trim().isEmpty()) return;
        JsonObject ev = new JsonObject();
        ev.addProperty("event", eventName.trim().toLowerCase(Locale.ROOT));
        ev.addProperty("ts", Instant.now().toString());
        if (playerName != null && !playerName.trim().isEmpty()) {
            ev.addProperty("player_name", truncate(playerName.trim(), 64));
        }
        if (playerUuid != null && !playerUuid.trim().isEmpty()) {
            ev.addProperty("player_uuid", truncate(playerUuid.trim(), 64));
        }
        if (core != null && core.platform != null && core.platform.version() != null) {
            ev.addProperty("plugin_version", truncate(core.platform.version(), 32));
        }
        ev.add("props", sanitizeProps(rawProps));
        synchronized (queue) {
            while (queue.size() >= MAX_QUEUE) {
                queue.pollFirst();
            }
            queue.addLast(ev);
        }
    }

    // Flushing & scheduling

    private void scheduleFlush(int myEpoch) {
        if (!running || myEpoch != epoch.get() || core == null || core.platform == null || !core.platform.isEnabled()) return;
        flushTask = core.platform.asyncLater(() -> {
            if (!running || myEpoch != epoch.get() || !core.platform.isEnabled()) return;
            try {
                flush();
            } catch (Throwable ignored) {
            }
            scheduleFlush(myEpoch);
        }, FLUSH_TICKS);
    }

    private void scheduleSnapshot(int myEpoch) {
        if (!running || myEpoch != epoch.get() || core == null || core.platform == null || !core.platform.isEnabled()) return;
        snapshotTask = core.platform.asyncLater(() -> {
            if (!running || myEpoch != epoch.get() || !core.platform.isEnabled()) return;
            if (isEnabled()) {
                try {
                    core.platform.sync(this::recordServerSnapshot);
                } catch (Throwable ignored) {
                }
            }
            scheduleSnapshot(myEpoch);
        }, SNAPSHOT_TICKS);
    }

    long backoffUntilMs() {
        return backoffUntilMs;
    }

    /** Sends queued events in batches of up to 100. Must be called off the game thread. */
    public void flush() {
        if (!isEnabled()) {
            clearQueue();
            return;
        }
        if (core != null && ((core.api != null && !core.api.hasKey())
                || (core.poller != null && core.poller.isSuspended()))) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < backoffUntilMs) {
            return;
        }

        while (true) {
            List<JsonObject> batch = new ArrayList<>();
            synchronized (queue) {
                if (queue.isEmpty()) return;
                while (!queue.isEmpty() && batch.size() < MAX_BATCH) {
                    batch.add(queue.pollFirst());
                }
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("schema_version", 1);
            if (core != null && core.platform != null) {
                if (core.platform.version() != null) payload.addProperty("plugin_version", core.platform.version());
                if (core.platform.serverType() != null) payload.addProperty("server_software", core.platform.serverType());
                String mc = core.platform.mcVersion();
                if (mc != null && !mc.isEmpty()) payload.addProperty("mc_version", mc);
            }
            JsonArray arr = new JsonArray();
            for (JsonObject ev : batch) arr.add(ev);
            payload.add("events", arr);

            KantoPayApi.Response res = sender.send(payload.toString());
            if (res == null || res.code < 200 || res.code >= 300) {
                long failNow = System.currentTimeMillis();
                if (res != null && (res.code == 401 || res.code == 403)) {
                    backoffUntilMs = failNow + 15L * 60_000L;
                } else if (res != null && res.code == 429) {
                    backoffUntilMs = failNow + Math.max(60_000L, res.retryAfterMs);
                } else {
                    backoffUntilMs = failNow + 120_000L;
                }
                // Best-effort: never stall deliveries or flood logs on telemetry blips.
                if (core != null && core.debug()) {
                    core.log().fine("Analytics flush skipped/failed (HTTP " + (res == null ? -1 : res.code) + ")");
                }
                return;
            }
            backoffUntilMs = 0L;
            // Honor server-side opt-out signal immediately.
            if (res.body != null && res.body.trim().startsWith("{")) {
                try {
                    JsonObject obj = core != null ? core.gson().fromJson(res.body, JsonObject.class)
                            : new com.google.gson.Gson().fromJson(res.body, JsonObject.class);
                    if (obj != null && !KantoPayApi.optBool(obj, "analytics_enabled", true)) {
                        setRemoteEnabled(false);
                        return;
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    // Rule 0.4 Secret/PII sanitization

    static JsonObject sanitizeProps(JsonObject raw) {
        return sanitizeObject(raw, 0);
    }

    private static JsonObject sanitizeObject(JsonObject obj, int depth) {
        JsonObject out = new JsonObject();
        if (obj == null || depth >= 3) return out;
        int count = 0;
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            if (count >= 32) break;
            String k = entry.getKey();
            if (k == null) continue;
            String key = k.trim();
            if (key.isEmpty() || key.length() > 48 || isBlockedKey(key)) continue;
            JsonElement v = entry.getValue();
            if (v == null || v.isJsonNull()) continue;
            if (v.isJsonObject()) {
                out.add(key, sanitizeObject(v.getAsJsonObject(), depth + 1));
                count++;
            } else if (v.isJsonPrimitive()) {
                if (v.getAsJsonPrimitive().isString()) {
                    out.addProperty(key, truncate(v.getAsString().trim(), 160));
                } else {
                    out.add(key, v);
                }
                count++;
            }
        }
        return out;
    }

    static boolean isBlockedKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String bad : BLOCKED_KEY_SUBSTRINGS) {
            if (lower.contains(bad)) return true;
        }
        return false;
    }

    private String defaultClientKind() {
        if (core != null && core.platform != null) {
            String sw = core.platform.serverType();
            if (sw != null && sw.toLowerCase(Locale.ROOT).contains("hytale")) return "hytale";
        }
        return "java";
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
