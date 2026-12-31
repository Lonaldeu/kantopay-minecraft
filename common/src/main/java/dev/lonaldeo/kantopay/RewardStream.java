package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Long-lived Server-Sent Events listener for {@code GET /rewards/stream}.
 *
 * When a payment clears, a refund/expiry revocation is queued, or the shop changes, the backend
 * pushes a typed SSE frame so connected plugins wake only what changed within a fraction of a
 * second. {@link DeliveryPoller} continues running on its normal cadence as an automatic fallback.
 */
final class RewardStream {

    enum State {
        OFF,
        CONNECTING,
        CONNECTED,
        RECONNECTING,
        UNSUPPORTED
    }

    private static final long INITIAL_BACKOFF_MS = 2_000L;
    private static final long MAX_BACKOFF_MS = 300_000L;
    private static final long STABLE_CONNECTION_MS = 30_000L;
    private static final int MAX_FRAME_DATA_BYTES = 256 * 1024;
    private static final long UNSUPPORTED_COOLDOWN_MS = 600_000L;
    private static final int READ_TIMEOUT_MS = 45_000;

    private final KantoPayCore core;
    private volatile boolean running;
    private volatile int epoch;
    private volatile Thread worker;
    private volatile HttpURLConnection activeConn;
    private volatile State state = State.OFF;
    private volatile String lastError = "";
    private volatile long lastConnectedAt = 0L;
    private volatile boolean authStopped = false;
    private volatile String lastEventId = "";
    private volatile long backoffOverrideMs = 0L;

    RewardStream(KantoPayCore core) {
        this.core = core;
    }

    boolean isConnected() {
        return running && state == State.CONNECTED;
    }

    String placeholderState() {
        if (!core.config().getBoolean("sse-delivery", true)) {
            return "off";
        }
        return state.name().toLowerCase(java.util.Locale.ROOT);
    }

    String statusSummary() {
        if (!core.config().getBoolean("sse-delivery", true)) {
            return "Disabled (config)";
        }
        switch (state) {
            case CONNECTED:
                return "Connected";
            case CONNECTING:
                return "Connecting";
            case RECONNECTING:
                return "Reconnecting" + (lastError.isEmpty() ? "" : " (" + lastError + ")");
            case UNSUPPORTED:
                return "Polling fallback" + (lastError.isEmpty() ? "" : " (" + lastError + ")");
            case OFF:
            default:
                return "Stopped" + (lastError.isEmpty() ? "" : " (" + lastError + ")");
        }
    }

    long lastConnectedAt() {
        return lastConnectedAt;
    }

    synchronized void start() {
        if (!core.config().getBoolean("sse-delivery", true)) {
            state = State.OFF;
            lastError = "";
            return;
        }
        stop();
        authStopped = false;
        running = true;
        state = State.CONNECTING;
        lastError = "";
        final int myEpoch = ++epoch;
        Thread t = new Thread(() -> runLoop(myEpoch), "kantopay-sse");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    /** Called after a successful poll so two transient 401s do not keep SSE disabled forever. */
    synchronized void resumeIfAuthRecovered() {
        if (authStopped && !running && core.platform.isEnabled() && core.config().getBoolean("sse-delivery", true)) {
            start();
        }
    }

    synchronized void stop() {
        running = false;
        authStopped = false;
        epoch++;
        state = State.OFF;
        lastEventId = "";
        Thread t = worker;
        worker = null;
        if (t != null) {
            t.interrupt();
        }
        final HttpURLConnection conn = activeConn;
        activeConn = null;
        if (conn != null) {
            // Always tear down the TLS socket off the caller's thread: on Bukkit/Paper,
            // JavaPlugin.isEnabled() is already false when onDisable() runs.
            Thread closer = new Thread(() -> {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }, "kantopay-sse-close");
            closer.setDaemon(true);
            closer.start();
        }
    }

    // Package-private test hook for verifying non-blocking shutdown teardown.
    void setActiveConnectionForTest(HttpURLConnection conn) {
        this.activeConn = conn;
    }

    void restart() {
        stop();
        start();
    }

    private void runLoop(int myEpoch) {
        long backoff = INITIAL_BACKOFF_MS;
        int authFails = 0;
        int unsupportedCount = 0;
        boolean hadDisconnect = false;

        while (running && myEpoch == epoch && core.platform.isEnabled()) {
            if (!core.config().getBoolean("sse-delivery", true)) {
                state = State.OFF;
                return;
            }
            if (core.api.keyDiagnosis() != null) {
                state = State.OFF;
                lastError = "No valid API key";
                if (!sleepQuiet(10_000L, myEpoch)) return;
                continue;
            }

            HttpURLConnection conn = null;
            long openedAt = 0L;
            try {
                state = State.CONNECTING;
                conn = core.api.open("/rewards/stream", "GET");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setRequestProperty("Cache-Control", "no-cache");
                if (lastEventId != null && !lastEventId.isEmpty()) {
                    conn.setRequestProperty("Last-Event-ID", lastEventId);
                }
                conn.setReadTimeout(READ_TIMEOUT_MS);
                synchronized (this) {
                    if (!running || myEpoch != epoch || !core.platform.isEnabled()) {
                        return;
                    }
                    activeConn = conn;
                }

                int code = conn.getResponseCode();
                if (!isCurrent(myEpoch)) return;
                if (code == 401) {
                    hadDisconnect = true;
                    boolean stoppedNow = false;
                    synchronized (this) {
                        if (!running || myEpoch != epoch || !core.platform.isEnabled()) return;
                        lastError = "HTTP 401";
                        if (++authFails >= 2) {
                            authStopped = true;
                            running = false;
                            state = State.OFF;
                            stoppedNow = true;
                        } else {
                            state = State.RECONNECTING;
                        }
                    }
                    if (stoppedNow) return;
                    if (!sleepQuiet(withJitter(backoff), myEpoch)) return;
                    backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
                    continue;
                }
                if (code == 403 || code == 404) {
                    synchronized (this) {
                        if (!running || myEpoch != epoch || !core.platform.isEnabled()) return;
                        state = State.UNSUPPORTED;
                        lastError = "HTTP " + code;
                    }
                    hadDisconnect = true;
                    unsupportedCount++;
                    long wait = unsupportedCount >= 3 ? UNSUPPORTED_COOLDOWN_MS : withJitter(backoff);
                    backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
                    if (!sleepQuiet(wait, myEpoch)) return;
                    continue;
                }
                if (code != 200) {
                    synchronized (this) {
                        if (!running || myEpoch != epoch || !core.platform.isEnabled()) return;
                        state = State.RECONNECTING;
                        lastError = "HTTP " + code;
                    }
                    hadDisconnect = true;
                    long retryAfter = KantoPayApi.retryAfterMs(conn.getHeaderField("Retry-After"));
                    long wait = retryAfter > 0 ? retryAfter : withJitter(backoff);
                    if (core.debug()) {
                        core.log().fine("SSE /rewards/stream returned HTTP " + code + "; retrying in " + (wait / 1000L) + "s.");
                    }
                    if (!sleepQuiet(wait, myEpoch)) return;
                    backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
                    continue;
                }

                authFails = 0;
                unsupportedCount = 0;
                openedAt = System.currentTimeMillis();
                synchronized (this) {
                    if (!running || myEpoch != epoch || !core.platform.isEnabled()) return;
                    state = State.CONNECTED;
                    lastError = "";
                    lastConnectedAt = openedAt;
                }
                if (hadDisconnect) {
                    hadDisconnect = false;
                    core.poller.wakeNow();
                }
                readEvents(conn.getInputStream(), myEpoch);
                hadDisconnect = true;
                synchronized (this) {
                    if (running && myEpoch == epoch && core.platform.isEnabled()) {
                        state = State.RECONNECTING;
                    }
                }
            } catch (Throwable t) {
                hadDisconnect = true;
                synchronized (this) {
                    if (!running || myEpoch != epoch || !core.platform.isEnabled()) {
                        return;
                    }
                    state = State.RECONNECTING;
                    lastError = t.getClass().getSimpleName();
                }
                if (core.debug()) {
                    core.log().fine("SSE /rewards/stream closed (" + t.getMessage() + "); reconnecting.");
                }
            } finally {
                synchronized (this) {
                    if (activeConn == conn) {
                        activeConn = null;
                    }
                }
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (openedAt > 0L && (System.currentTimeMillis() - openedAt) >= STABLE_CONNECTION_MS) {
                backoff = INITIAL_BACKOFF_MS;
            }
            long wait = backoffOverrideMs > 0L ? backoffOverrideMs : withJitter(backoff);
            backoffOverrideMs = 0L;
            if (!sleepQuiet(wait, myEpoch)) return;
            backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
        }
    }

    private boolean isCurrent(int myEpoch) {
        return running && myEpoch == epoch && core.platform.isEnabled();
    }

    private void readEvents(InputStream stream, int myEpoch) throws Exception {
        if (stream == null) return;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String eventName = "";
            StringBuilder data = new StringBuilder();
            boolean overflow = false;
            String line;
            while (isCurrent(myEpoch) && (line = reader.readLine()) != null) {
                if (!isCurrent(myEpoch)) return;
                if (line.isEmpty()) {
                    if (!overflow && (!eventName.isEmpty() || data.length() > 0)) {
                        dispatchFrame(eventName, data.toString());
                    }
                    eventName = "";
                    if (data.capacity() > 8192) {
                        data = new StringBuilder();
                    } else {
                        data.setLength(0);
                    }
                    overflow = false;
                } else if (line.startsWith(":")) {
                    // Comment/keepalive frame.
                } else if (line.startsWith("event:")) {
                    eventName = line.substring(6).trim();
                } else if (line.startsWith("id:")) {
                    String id = line.substring(3).trim();
                    if (!id.isEmpty() && id.indexOf('\r') < 0 && id.indexOf('\n') < 0) {
                        lastEventId = id;
                    }
                } else if (line.startsWith("retry:")) {
                    try {
                        long ms = Long.parseLong(line.substring(6).trim());
                        backoffOverrideMs = Math.max(INITIAL_BACKOFF_MS, Math.min(MAX_BACKOFF_MS, ms));
                    } catch (NumberFormatException ignored) {
                    }
                } else if (line.startsWith("data:")) {
                    if (overflow) continue;
                    String piece = line.substring(5);
                    if (piece.startsWith(" ")) piece = piece.substring(1);
                    if (data.length() + piece.length() + 1 > MAX_FRAME_DATA_BYTES) {
                        overflow = true;
                        data = new StringBuilder();
                        core.log().warning("Dropping oversized SSE frame (>256 KiB).");
                        continue;
                    }
                    if (data.length() > 0) data.append('\n');
                    data.append(piece);
                }
            }
            if (!overflow && (!eventName.isEmpty() || data.length() > 0) && isCurrent(myEpoch)) {
                dispatchFrame(eventName, data.toString());
            }
        }
    }

    private void dispatchFrame(String eventName, String rawData) {
        String kind = "";
        String trimmed = rawData == null ? "" : rawData.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonObject obj = core.gson().fromJson(trimmed, JsonObject.class);
                kind = KantoPayApi.optString(obj, "kind", "");
            } catch (Exception ignored) {
            }
        }
        if ("shop_updated".equals(eventName) || "shop_updated".equals(kind)) {
            if (core.platform.hasShop()) {
                core.shop.refresh();
            }
            return;
        }
        if ("goal_updated".equals(eventName) || "goal_updated".equals(kind)) {
            core.stats.refreshGoalSoon();
            return;
        }
        if ("order_paid".equals(eventName) || "order_paid".equals(kind)) {
            core.poller.wakePendingNow();
            return;
        }
        if ("wake".equals(eventName) || !kind.isEmpty()) {
            if ("revoke".equals(kind)) {
                core.poller.wakeRevocationsNow();
            } else {
                core.poller.wakePendingNow();
            }
        }
    }

    private static long withJitter(long ms) {
        double factor = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        return Math.max(500L, (long) (ms * factor));
    }

    private boolean sleepQuiet(long ms, int myEpoch) {
        if (!running || myEpoch != epoch || !core.platform.isEnabled()) return false;
        try {
            Thread.sleep(ms);
            return running && myEpoch == epoch && core.platform.isEnabled();
        } catch (InterruptedException e) {
            return false;
        }
    }
}
