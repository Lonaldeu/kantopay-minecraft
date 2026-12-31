package dev.lonaldeo.kantopay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Polls /rewards/info and /rewards/sync (falling back to /rewards/pending + /rewards/revocations),
 * runs removals before deliveries on {@link Platform#sync}, and acknowledges results.
 */
final class DeliveryPoller {

    // Outage handling: exponential backoff on transient failures (5xx/network), and a
    // hard suspend on a repeated 401 (a bad key won't fix itself - needs a reload).
    private static final long POLL_MAX_BACKOFF_MS = 600_000L;  // 10 min cap
    private static final int HEALTH_ALERT_THRESHOLD = 5;       // consecutive fails before SEVERE alert
    // Fixed cadence - deliberately not configurable, so a server owner can't lower the
    // interval and hammer the API. Used only when the API sends no next_check.
    private static final long POLL_INTERVAL_MS = 30_000L;          // 30s between polls
    private static final long SSE_IDLE_POLL_INTERVAL_MS = 120_000L; // 120s safety net while SSE is live & idle
    private static final long POLL_INITIAL_DELAY_TICKS = 20L * 5;  // 5s before first poll
    static final long JOIN_POLL_DELAY_TICKS = 20L * 2;             // 2s after a join
    private static final int MAX_DELIVERIES_PER_TICK = 10;         // backlog spreads across ticks

    private final KantoPayCore core;

    private volatile boolean running = false;
    private volatile boolean lastPollFailed = false;
    private volatile long lastPollTime = 0;
    private volatile int lastPollCount = 0;
    private volatile String lastPollStatus = "N/A";
    private volatile Platform.Task pollTask;
    // Bumped on every (re)start; an in-flight chunk chain aborts its reschedule when its
    // captured epoch no longer matches (so /kantopay reload doesn't leave a backlog
    // running on stale config).
    private final AtomicInteger pollEpoch = new AtomicInteger(0);

    // Atomic: a player-join poll runs concurrently with the scheduled poll, so these
    // must not lose increments (a lost 401 increment could skip the two-strike suspend;
    // a lost failure increment could delay the health alert).
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicInteger consecutive401s = new AtomicInteger(0);
    private volatile long backoffUntilMs = 0;
    private volatile boolean suspended = false;
    private final AtomicBoolean healthAlerted = new AtomicBoolean(false);
    private final AtomicBoolean wakePending = new AtomicBoolean(false);
    private final AtomicBoolean wakeRevoke = new AtomicBoolean(false);
    // Server-dictated poll interval (the API's next_check). 0 = use the default.
    private volatile long serverNextCheckMs = 0;
    // /rewards/revocations keeps its own next_check: not asked again before this time.
    private volatile long revocationsDueMs = 0;
    // A failing removals feed is said once at WARNING, then at FINE until it answers again.
    private volatile boolean revocationsFailing = false;
    // Combined /rewards/sync endpoint support; flips false on HTTP 404/405/501 until restart/reload.
    private volatile boolean syncSupported = true;
    // Why the last attempt failed, for /kantopay status. null once a poll succeeds.
    // Four fields rather than one line - see KantoPayApi.Diagnosis for why.
    private volatile KantoPayApi.Diagnosis lastDiagnosis;

    // Deliveries this platform can never run (an item delivery on a proxy), warned once.
    private final Set<String> warnedUnrunnable = ConcurrentHashMap.newKeySet();

    // Deliveries whose buyer has been told they wait for inventory space, by lowercase player
    // name, so the line comes once per purchase instead of every poll. A player-scoped poll
    // (a join, a /redeliver) forgets that player's, so they hear it again when they ask.
    private final Map<String, Set<String>> toldWaiting = new ConcurrentHashMap<>();
    private final Set<String> inFlightDispatches = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> reservedSlots = new HashMap<>();
    private final Map<String, java.util.ArrayDeque<AsyncSlotRequest>> asyncSlotQueues = new HashMap<>();
    private final Set<String> asyncSlotActive = new java.util.HashSet<>();
    private Batch asyncBatch = new Batch();
    private boolean asyncAnnounceScheduled = false;
    private volatile Platform.Task joinPollTask;
    private volatile Platform.Task wakePendingTask;
    private volatile Platform.Task wakeRevokeTask;
    private volatile Platform.Task asyncAnnounceTask;

    // Coalesced player-join polls so reconnect storms fire one /rewards/pending instead of N.
    private final Set<String> pendingJoinPlayers = new LinkedHashSet<>();
    private boolean joinPollScheduled = false;

    private static final class AsyncSlotRequest {
        final Delivery delivery;
        final String run;
        final boolean debug;
        final int epoch;
        final String slotKey;

        AsyncSlotRequest(Delivery delivery, String run, boolean debug, int epoch, String slotKey) {
            this.delivery = delivery;
            this.run = run;
            this.debug = debug;
            this.epoch = epoch;
            this.slotKey = slotKey;
        }
    }

    // Serializes the check-then-record window in processChunk. Uncontended on a server
    // (everything runs on the main thread); load-bearing on a proxy, where two overlapping
    // polls would otherwise both pass alreadyHandled() and dispatch the same command twice.
    private final Object dispatchLock = new Object();

    // The delivery whose command is running on this thread right now, so a command KantoPay
    // handles itself (kantopay item give) can stamp the transaction it was bought in.
    private final ThreadLocal<Delivery> dispatching = new ThreadLocal<>();

    DeliveryPoller(KantoPayCore core) {
        this.core = core;
    }

    // State read by /kantopay status and the placeholder frontends
    boolean isRunning() { return running && pollTask != null; }
    boolean isSuspended() { return suspended; }
    String lastPollStatus() { return lastPollStatus; }
    long lastPollTime() { return lastPollTime; }
    int lastPollCount() { return lastPollCount; }
    long backoffUntilMs() { return backoffUntilMs; }
    int consecutiveFailures() { return consecutiveFailures.get(); }
    KantoPayApi.Diagnosis lastDiagnosis() { return lastDiagnosis; }

    /** The transaction of the delivery being dispatched on the calling thread, or null. */
    String dispatchingTransaction() {
        Delivery d = dispatching.get();
        return d == null ? null : d.transaction;
    }

    // Handshake

    // GET /rewards/info - validates the key and names the store and this server.
    // Logging server_name on enable is how an admin catches a key pasted from the wrong
    // server; otherwise that stays invisible until rewards land in the wrong place.
    void handshake() {
        // Checked locally first: a placeholder or non-kp_ token is a configuration
        // mistake we can name precisely, without a pointless round-trip and an opaque 401.
        KantoPayApi.Diagnosis keyIssue = core.api.keyDiagnosis();
        if (keyIssue != null) {
            // Else a key broken since the last good handshake still reads "Connected: Yes".
            core.setConnected(false);
            lastDiagnosis = keyIssue;
            core.report(keyIssue);
            return;
        }
        HttpURLConnection conn = null;
        try {
            conn = core.api.open("/rewards/info", "GET");
            int code = conn.getResponseCode();
            if (code != 200) {
                // A single handshake 401 does not hard-suspend - the poll loop's two-strike
                // check decides that, so a transient auth blip self-heals.
                core.setConnected(false);
                lastDiagnosis = core.api.diagnose(code, KantoPayApi.errorBody(conn),
                        "GET", "/rewards/info", KantoPayApi.reqId(conn));
                core.report(lastDiagnosis);
                return;
            }
            JsonObject json = core.gson().fromJson(KantoPayApi.readStream(conn, conn.getInputStream()), JsonObject.class);
            if (json == null) return;
            core.recordServerWarning(json);
            core.storeName = KantoPayApi.optString(json, "store_name", "?");
            core.serverName = KantoPayApi.optString(json, "server_name", "?");
            core.testMode = KantoPayApi.optBool(json, "test_mode", false)
                    || core.api.apiKey().startsWith("kp_test_");
            if (core.analytics != null) {
                core.analytics.setRemoteEnabled(KantoPayApi.optBool(json, "analytics_enabled", true));
            }
            core.setConnected(true);
            // Clear here too, not only in recordSuccess(): the handshake is what runs
            // first after /kantopay reload, so without this a fixed key still shows the
            // old failure next to "Connected: Yes" until the next poll lands.
            lastDiagnosis = null;
            core.clearProblem();
            int pending = KantoPayApi.optInt(json, "pending_deliveries", 0);
            int removals = KantoPayApi.optInt(json, "pending_revocations", 0); // absent on older APIs
            core.log().info("Connected to " + core.storeName + " as " + core.serverName
                    + " (" + pending + " pending" + (removals > 0 ? ", " + removals + " removal(s)" : "") + ").");
        } catch (Exception e) {
            core.setConnected(false);
            lastDiagnosis = core.api.diagnoseError(e, "GET", "/rewards/info");
            core.report(lastDiagnosis);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // Scheduling

    synchronized void start() {
        running = true;
        // Fresh start (incl. /kantopay reload) clears any prior outage/suspend state.
        suspended = false;
        consecutiveFailures.set(0);
        consecutive401s.set(0);
        backoffUntilMs = 0;
        healthAlerted.set(false);
        serverNextCheckMs = 0;
        revocationsDueMs = 0;
        revocationsFailing = false;
        syncSupported = true;
        // Previous generation's results would read as current in /kantopay status.
        // lastDiagnosis is deliberately not cleared here: enable() starts the poller
        // while the handshake is still in flight, and clearing would race it.
        lastPollStatus = "N/A";
        lastPollTime = 0;
        lastPollCount = 0;
        lastPollFailed = false;
        pollEpoch.incrementAndGet();
        synchronized (dispatchLock) {
            reservedSlots.clear();
            asyncBatch = new Batch();
            asyncAnnounceScheduled = false;
        }
        scheduleNext(POLL_INITIAL_DELAY_TICKS);
        core.log().info("Started polling for pending rewards (default every "
                + (POLL_INTERVAL_MS / 1000L) + "s; the API may set its own cadence).");
    }

    synchronized void stop() {
        running = false;
        wakePending.set(false);
        wakeRevoke.set(false);
        pollEpoch.incrementAndGet();
        Platform.Task t = pollTask;
        if (t != null) {
            t.cancel();
            pollTask = null;
        }
        Platform.Task jt = joinPollTask;
        if (jt != null) {
            jt.cancel();
            joinPollTask = null;
        }
        Platform.Task wpt = wakePendingTask;
        if (wpt != null) {
            wpt.cancel();
            wakePendingTask = null;
        }
        Platform.Task wrt = wakeRevokeTask;
        if (wrt != null) {
            wrt.cancel();
            wakeRevokeTask = null;
        }
        Platform.Task aat = asyncAnnounceTask;
        if (aat != null) {
            aat.cancel();
            asyncAnnounceTask = null;
        }
        synchronized (dispatchLock) {
            reservedSlots.clear();
            asyncSlotQueues.clear();
            asyncSlotActive.clear();
            inFlightDispatches.clear();
            asyncBatch = new Batch();
            asyncAnnounceScheduled = false;
        }
        toldWaiting.clear();
        warnedUnrunnable.clear();
        synchronized (pendingJoinPlayers) {
            pendingJoinPlayers.clear();
            joinPollScheduled = false;
        }
    }

    /**
     * Coalesces player-join delivery checks over {@value #JOIN_POLL_DELAY_TICKS} ticks so a
     * single join runs a player-scoped poll while a multi-player reconnect burst runs one
     * unscoped pending poll.
     */
    void scheduleJoinPoll(String playerName) {
        if (!running || suspended || playerName == null || playerName.isEmpty()
                || core.api.keyDiagnosis() != null || System.currentTimeMillis() < backoffUntilMs) {
            return;
        }
        boolean schedule;
        synchronized (pendingJoinPlayers) {
            pendingJoinPlayers.add(playerName);
            schedule = !joinPollScheduled;
            if (schedule) joinPollScheduled = true;
        }
        if (schedule) {
            joinPollTask = core.platform.asyncLater(this::flushJoinPolls, JOIN_POLL_DELAY_TICKS);
        }
    }

    void flushJoinPolls() {
        List<String> drained;
        synchronized (pendingJoinPlayers) {
            joinPollScheduled = false;
            joinPollTask = null;
            if (pendingJoinPlayers.isEmpty()) return;
            drained = new ArrayList<>(pendingJoinPlayers);
            pendingJoinPlayers.clear();
        }
        if (!running || suspended || !core.platform.isEnabled() || System.currentTimeMillis() < backoffUntilMs) return;
        for (String name : drained) {
            toldWaiting.remove(name.toLowerCase(Locale.ROOT));
        }
        if (drained.size() == 1) {
            String only = drained.get(0);
            if (core.debug()) {
                core.log().info("Player " + only + " joined. Triggering player-scoped poll.");
            }
            poll(only);
        } else {
            if (core.debug()) {
                core.log().info(drained.size() + " players joined within 2s. Triggering coalesced pending poll.");
            }
            pollPendingOnly();
        }
    }

    static String coalesceJoinPollPath(List<String> players) {
        if (players == null || players.isEmpty()) return null;
        if (players.size() == 1) {
            return "/rewards/pending?player=" + KantoPayApi.enc(players.get(0));
        }
        return "/rewards/pending";
    }

    /**
     * Triggered by {@link RewardStream} when the backend pushes an SSE {@code event: wake} for
     * pending deliveries. Debounces rapid bursts by ~250ms and runs an off-thread pending poll.
     */
    void wakePendingNow() {
        if (!running || suspended || !core.platform.isEnabled() || System.currentTimeMillis() < backoffUntilMs) return;
        if (!wakePending.compareAndSet(false, true)) return;
        wakePendingTask = core.platform.asyncLater(() -> {
            wakePending.set(false);
            wakePendingTask = null;
            if (running && !suspended && core.platform.isEnabled() && System.currentTimeMillis() >= backoffUntilMs) {
                pollPendingOnly();
            }
        }, 5L);
    }

    /**
     * Triggered by {@link RewardStream} when the backend pushes an SSE {@code event: wake} with
     * {@code kind: "revoke"}. Debounces rapid bursts by ~250ms and polls revocations only.
     */
    void wakeRevocationsNow() {
        if (!running || suspended || !core.platform.isEnabled() || System.currentTimeMillis() < backoffUntilMs) return;
        revocationsDueMs = 0L;
        if (!wakeRevoke.compareAndSet(false, true)) return;
        wakeRevokeTask = core.platform.asyncLater(() -> {
            wakeRevoke.set(false);
            wakeRevokeTask = null;
            if (running && !suspended && core.platform.isEnabled() && System.currentTimeMillis() >= backoffUntilMs) {
                pollRevocationsOnly();
            }
        }, 5L);
    }

    void wakeNow() {
        wakePendingNow();
        wakeRevocationsNow();
    }

    void forgetPlayer(String playerName) {
        if (playerName == null || playerName.isEmpty()) return;
        toldWaiting.remove(playerName.toLowerCase(Locale.ROOT));
    }

    synchronized void restart() {
        stop();
        start();
    }

    private void cycle(int epoch) {
        if (!running || suspended || epoch != pollEpoch.get()) return;
        try {
            poll(null);
        } finally {
            if (running && !suspended && core.platform.isEnabled() && epoch == pollEpoch.get()) {
                scheduleNext(nextDelayTicks());
            }
        }
    }

    private void scheduleNext(long delayTicks) {
        if (!running || !core.platform.isEnabled()) return;
        final int epoch = pollEpoch.get();
        pollTask = core.platform.asyncLater(() -> cycle(epoch), Math.max(1L, delayTicks));
    }

    private long nextDelayTicks() {
        long now = System.currentTimeMillis();
        if (backoffUntilMs > now) {
            return msToTicks(backoffUntilMs - now); // outage backoff takes precedence
        }
        return msToTicks(effectivePollIntervalMs(serverNextCheckMs, core.stream.isConnected(), lastPollCount));
    }

    static long effectivePollIntervalMs(long serverNextCheckMs, boolean sseConnected, int lastPollCount) {
        long base = serverNextCheckMs > 0 ? serverNextCheckMs : POLL_INTERVAL_MS;
        if (sseConnected && lastPollCount == 0 && base < SSE_IDLE_POLL_INTERVAL_MS) {
            return SSE_IDLE_POLL_INTERVAL_MS;
        }
        return base;
    }

    private static long msToTicks(long ms) {
        return Math.max(1L, ms / 50L); // 20 ticks per second
    }

    // Honor the response's top-level next_check (seconds), clamped 5-3600 so a bad
    // value can't spin the scheduler. Absent/<=0 -> fall back to the default cadence.
    private void updateNextCheck(JsonObject json) {
        serverNextCheckMs = nextCheckMs(json);
    }

    static long nextCheckMs(JsonObject json) {
        int nc = KantoPayApi.optInt(json, "next_check", 0);
        return nc > 0 ? Math.min(Math.max(nc * 1000L, 5_000L), 3_600_000L) : 0;
    }

    // Failure handling

    private void suspendForBadKey() {
        core.setConnected(false);
        if (!suspended) {
            suspended = true;
            core.log().severe("KantoPay polling SUSPENDED after two rejected requests. "
                    + "See the problem report above (or run /kantopay status), then /kantopay reload.");
        }
    }

    // Transient failure (429/5xx/network). A 429 or 503 carries Retry-After saying
    // exactly when to come back - 60s on the 120-req/min per-key rate limit, 2s on a busy
    // connection pool - and our own 30s-and-doubling curve would either keep tripping the
    // limiter or idle far longer than needed. Honor the header when present; otherwise
    // fall back to capped exponential backoff with jitter, so a fleet of servers doesn't
    // hammer a recovering API in lockstep.
    private void handleFailure(long retryAfterMs) {
        core.setConnected(false);
        consecutive401s.set(0); // a non-401 response breaks any 401 streak
        int fails = consecutiveFailures.incrementAndGet();
        long delay;
        if (retryAfterMs > 0) {
            delay = Math.min(retryAfterMs, POLL_MAX_BACKOFF_MS);
        } else {
            int exp = Math.min(fails - 1, 5);
            long base = Math.min(POLL_INTERVAL_MS << exp, POLL_MAX_BACKOFF_MS);
            delay = (long) (base * (0.8 + Math.random() * 0.4)); // +/-20% jitter
        }
        backoffUntilMs = System.currentTimeMillis() + delay;
        // The CAUSE was already reported as a labelled block; this only adds the cadence.
        if (!lastPollFailed) {
            lastPollFailed = true;
            core.log().warning("Backing off ~" + (delay / 1000)
                    + "s before retrying; repeats log at FINE until it recovers.");
        } else {
            core.log().fine("Still failing (attempt " + fails + "), next retry ~"
                    + (delay / 1000) + "s.");
        }
        // Escalate a sustained outage once - operators need to know paid deliveries are
        // not flowing (this is the failure mode that otherwise goes unnoticed).
        if (fails >= HEALTH_ALERT_THRESHOLD && healthAlerted.compareAndSet(false, true)) {
            core.log().severe("KantoPay has failed " + fails + " polls in a row - "
                    + "paid rewards are NOT being delivered yet (they wait and arrive once it recovers). "
                    + "Run /kantopay status for the cause and fix.");
        }
    }

    private void recordSuccess() {
        core.setConnected(true);
        consecutiveFailures.set(0);
        consecutive401s.set(0);
        backoffUntilMs = 0;
        lastDiagnosis = null;
        core.clearProblem();
        if (lastPollFailed) {
            core.log().info("KantoPay API connection restored.");
            lastPollFailed = false;
        }
        healthAlerted.set(false);
        // Keep the placeholder cache (and on Bukkit the shop's menus and products) warm off
        // the back of a HEALTHY poll, so an outage never queues those requests behind a
        // failing delivery loop.
        core.stats.refreshIfStale();
        if (core.platform.hasShop()) core.shop.refreshIfStale();
        core.stream.resumeIfAuthRecovered();
        core.platform.onHealthyPoll();
    }

    // The poll

    // GET /rewards/pending, optionally scoped to one player. Runs off the game thread;
    // hands the runnable rows to processChunk on it.
    //
    // Returns the rows the store listed (empty when nothing is waiting), or null when it
    // could not be asked. /redeliver answers from this; the dispatch it queued has not
    // run yet when it returns.
    List<Delivery> poll(String playerFilter) {
        return pollInternal(playerFilter, playerFilter == null);
    }

    void pollPendingOnly() {
        pollInternal(null, false);
    }

    void pollRevocationsOnly() {
        if (!running || suspended || core.api.keyDiagnosis() != null) return;
        if (System.currentTimeMillis() < backoffUntilMs) return;
        final boolean debug = core.debug();
        List<Delivery> removals = fetchRevocations(debug);
        if (removals.isEmpty()) return;
        final CommandSafety.Guard guard = CommandSafety.Guard.of(core.config());
        final int epoch = pollEpoch.get();
        final Batch batch = new Batch();
        core.platform.sync(() -> processChunk(removals, 0, guard, debug, epoch, batch));
    }

    static boolean shouldUseSync(String playerFilter, boolean includeRevocations, boolean syncSupported) {
        return includeRevocations && (playerFilter == null || playerFilter.isEmpty()) && syncSupported;
    }

    static boolean isSyncUnsupportedStatus(int code) {
        return code == 404 || code == 405 || code == 501;
    }

    private List<Delivery> pollInternal(String playerFilter, boolean includeRevocations) {
        if (!running || suspended) return null;
        final int epoch = pollEpoch.get();
        final boolean scoped = playerFilter != null && !playerFilter.isEmpty();

        final boolean debug = core.debug();
        KantoPayApi.Diagnosis keyIssue = core.api.keyDiagnosis();
        if (keyIssue != null) {
            if (!scoped) {
                lastPollStatus = "No usable API key";
            }
            core.setConnected(false);
            lastDiagnosis = keyIssue;
            core.report(keyIssue);
            return null;
        }
        if (scoped) {
            toldWaiting.remove(playerFilter.toLowerCase(Locale.ROOT));
        }

        // Retry any acks the server hasn't confirmed yet (lost-ack recovery),
        // independent of whether this poll finds new deliveries.
        if (!core.acks.isEmpty() && core.platform.isEnabled()) {
            core.platform.async(core.acks::flush);
        }

        HttpURLConnection conn = null;
        boolean useSync = shouldUseSync(playerFilter, includeRevocations, syncSupported);
        String path = useSync
                ? "/rewards/sync"
                : (scoped
                        ? "/rewards/pending?player=" + KantoPayApi.enc(playerFilter)
                        : "/rewards/pending");
        try {
            conn = core.api.open(path, "GET");

            int responseCode = conn.getResponseCode();
            if (useSync && isSyncUnsupportedStatus(responseCode)) {
                core.log().fine("/rewards/sync returned HTTP " + responseCode
                        + "; falling back to /rewards/pending + /rewards/revocations.");
                conn.disconnect();
                conn = null;
                syncSupported = false;
                useSync = false;
                path = "/rewards/pending";
                conn = core.api.open(path, "GET");
                responseCode = conn.getResponseCode();
            }
            if (epoch != pollEpoch.get() || !running || !core.platform.isEnabled()) {
                return null;
            }
            lastPollTime = System.currentTimeMillis();

            if (responseCode == 401) {
                if (!scoped) lastPollStatus = "HTTP 401";
                lastDiagnosis = core.api.diagnose(401, KantoPayApi.errorBody(conn),
                        "GET", path, KantoPayApi.reqId(conn));
                core.setConnected(false);
                core.report(lastDiagnosis);
                if (consecutive401s.incrementAndGet() >= 2) {
                    suspendForBadKey();
                } else {
                    backoffUntilMs = System.currentTimeMillis() + POLL_INTERVAL_MS;
                }
                return null;
            }
            if (responseCode != 200) {
                if (!scoped) lastPollStatus = "HTTP " + responseCode;
                lastDiagnosis = core.api.diagnose(responseCode, KantoPayApi.errorBody(conn),
                        "GET", path, KantoPayApi.reqId(conn));
                core.report(lastDiagnosis);
                handleFailure(KantoPayApi.retryAfterMs(conn.getHeaderField("Retry-After")));
                return null;
            }

            recordSuccess();
            String body = KantoPayApi.readStream(conn, conn.getInputStream());
            if (epoch != pollEpoch.get() || !running || !core.platform.isEnabled()) {
                return null;
            }
            if (debug) {
                core.log().info("[Poll] Response: " + body);
            }

            JsonObject json = core.gson().fromJson(body, JsonObject.class);
            core.recordServerWarning(json);
            if (!scoped) {
                updateNextCheck(json);
            }
            final List<Delivery> pending = rows(json, "deliveries", false);
            if (!scoped) {
                lastPollCount = pending.size();
            }

            final List<Delivery> removals;
            if (useSync) {
                List<Delivery> syncRemovals = rows(json, "revocations", true);
                syncRemovals.sort((a, b) -> Integer.compare(a.sortOrder, b.sortOrder));
                if (revocationsFailing) {
                    revocationsFailing = false;
                    core.log().info("Removals feed answering again.");
                }
                long next = nextCheckMs(json);
                revocationsDueMs = System.currentTimeMillis() + (next > 0 ? next : POLL_INTERVAL_MS);
                removals = syncRemovals;
            } else if (includeRevocations) {
                removals = fetchRevocations(debug);
            } else {
                removals = Collections.emptyList();
            }
            if (epoch != pollEpoch.get() || !running || !core.platform.isEnabled()) {
                return null;
            }
            if (!scoped) {
                lastPollStatus = "OK (" + pending.size() + ")"
                        + (removals.isEmpty() ? "" : " + " + removals.size() + " removal(s)");
            }
            if (pending.isEmpty() && removals.isEmpty()) return pending;

            pending.sort((a, b) -> Integer.compare(a.sortOrder, b.sortOrder));
            if (debug) {
                core.log().info("Fetched " + pending.size() + " pending delivery(s), "
                        + removals.size() + " removal(s).");
            }
            final List<Delivery> run = new ArrayList<>(removals);
            run.addAll(pending);

            final CommandSafety.Guard guard = CommandSafety.Guard.of(core.config());
            final Batch batch = new Batch();
            core.platform.sync(() -> processChunk(run, 0, guard, debug, epoch, batch));
            return pending;

        } catch (Exception e) {
            if (epoch == pollEpoch.get() && running) {
                if (!scoped) lastPollStatus = "Error";
                lastDiagnosis = core.api.diagnoseError(e, "GET", path);
                core.report(lastDiagnosis);
                handleFailure(0L);
            }
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // The rows under `key` of a feed response. Parsed defensively: one malformed row must
    // never abort the whole batch and stall every other reward.
    private List<Delivery> rows(JsonObject json, String key, boolean revoke) {
        List<Delivery> out = new ArrayList<>();
        if (json == null || !json.has(key) || !json.get(key).isJsonArray()) return out;
        for (JsonElement element : json.getAsJsonArray(key)) {
            try {
                Delivery d = Delivery.parse(element.getAsJsonObject(), revoke);
                if (d == null) {
                    core.log().warning("Skipping " + (revoke ? "removal" : "delivery") + " with missing id: " + element);
                    continue;
                }
                out.add(d);
            } catch (Exception ex) {
                core.log().warning("Skipping malformed " + (revoke ? "removal" : "delivery")
                        + " row (" + ex.getMessage() + "): " + element);
            }
        }
        return out;
    }

    // GET /rewards/revocations: the commands that take a reward back. Asked at the cadence its
    // own next_check sets. It never touches the delivery loop's health, backoff or two-strike
    // suspend (the /rewards/pending call just before it owns those): a failure is said once
    // and the next scheduled poll asks again. Runs off the game thread.
    private List<Delivery> fetchRevocations(boolean debug) {
        long now = System.currentTimeMillis();
        if (now < revocationsDueMs) return Collections.emptyList();
        revocationsDueMs = now + POLL_INTERVAL_MS; // until the response names its own cadence
        HttpURLConnection conn = null;
        try {
            conn = core.api.open("/rewards/revocations", "GET");
            int code = conn.getResponseCode();
            if (code != 200) {
                long retryAfter = KantoPayApi.retryAfterMs(conn.getHeaderField("Retry-After"));
                if (retryAfter > 0) revocationsDueMs = now + Math.min(retryAfter, POLL_MAX_BACKOFF_MS);
                revocationsFailed("HTTP " + code + KantoPayApi.reqId(conn) + ": " + KantoPayApi.errorBody(conn).trim());
                return Collections.emptyList();
            }
            String body = KantoPayApi.readStream(conn, conn.getInputStream());
            if (debug) {
                core.log().info("[Poll] Revocations: " + body);
            }
            JsonObject json = core.gson().fromJson(body, JsonObject.class);
            long next = nextCheckMs(json);
            if (next > 0) revocationsDueMs = now + next;
            if (revocationsFailing) {
                revocationsFailing = false;
                core.log().info("Removals feed answering again.");
            }
            List<Delivery> list = rows(json, "revocations", true);
            list.sort((a, b) -> Integer.compare(a.sortOrder, b.sortOrder));
            return list;
        } catch (Exception e) {
            revocationsFailed(e.getClass().getSimpleName() + ": " + e.getMessage());
            return Collections.emptyList();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void revocationsFailed(String why) {
        String line = "Could not fetch removals (refunds, chargebacks, expired ranks) from /rewards/revocations ("
                + why + "). Deliveries are unaffected; removals wait and run once it answers.";
        if (revocationsFailing) {
            core.log().fine(line);
        } else {
            revocationsFailing = true;
            core.log().warning(line);
        }
    }

    // Dispatch (game thread, under dispatchLock)

    // Processes pending[start, start+MAX_DELIVERIES_PER_TICK), then reschedules itself
    // one tick later for the remainder, so a big backlog spreads across ticks instead of
    // freezing one. The dedupe and persist-then-ack guarantees are unaffected: each chunk
    // persists and acknowledges the ids it ran.
    private void processChunk(List<Delivery> pending, int start, CommandSafety.Guard guard,
                              boolean debug, int epoch, Batch batch) {
        if (!running || suspended || !core.platform.isEnabled() || epoch != pollEpoch.get()) {
            return;
        }
        final int end;
        synchronized (dispatchLock) {
            end = dispatchChunk(pending, start, guard, debug, epoch, batch);
        }

        boolean lastChunk = end >= pending.size();
        if (!lastChunk && running && core.platform.isEnabled() && epoch == pollEpoch.get()) {
            // Remaining items continue on the next tick.
            core.platform.syncLater(() -> processChunk(pending, end, guard, debug, epoch, batch), 1L);
            return;
        }
        announce(batch);
    }

    /**
     * Replaces argument tokens equal (case-insensitively) to {@code oldPlayer} with
     * {@code newPlayer}, using exact player-argument positions for known permission/item
     * commands so usernames matching keywords like "user" or "item" never corrupt syntax.
     */
    static String rewritePlayerToken(String command, String oldPlayer, String newPlayer) {
        if (command == null || oldPlayer == null || newPlayer == null
                || oldPlayer.isEmpty() || newPlayer.isEmpty() || oldPlayer.equals(newPlayer)) {
            return command;
        }
        List<int[]> spans = new ArrayList<>();
        int n = command.length();
        int i = 0;
        while (i < n) {
            while (i < n && Character.isWhitespace(command.charAt(i))) i++;
            if (i >= n) break;
            int start = i;
            while (i < n && !Character.isWhitespace(command.charAt(i))) i++;
            spans.add(new int[]{start, i});
        }
        if (spans.size() < 2) return command;
        String root = CommandSafety.normalizeRoot(command.substring(spans.get(0)[0], spans.get(0)[1]));
        int onlyIndex = -1;
        if (("lp".equals(root) || "luckperms".equals(root) || "lpb".equals(root) || "lpv".equals(root)
                || "pex".equals(root) || "permissionsex".equals(root))
                && spans.size() >= 3
                && "user".equalsIgnoreCase(command.substring(spans.get(1)[0], spans.get(1)[1]))) {
            onlyIndex = 2;
        } else if (("kantopay".equals(root) || "kp".equals(root))
                && spans.size() >= 5
                && "item".equalsIgnoreCase(command.substring(spans.get(1)[0], spans.get(1)[1]))
                && "give".equalsIgnoreCase(command.substring(spans.get(2)[0], spans.get(2)[1]))) {
            onlyIndex = 4;
        } else if ("give".equals(root)) {
            onlyIndex = 1;
        }
        StringBuilder out = new StringBuilder(command.length() + 8);
        int cursor = 0;
        for (int idx = 0; idx < spans.size(); idx++) {
            int start = spans.get(idx)[0];
            int end = spans.get(idx)[1];
            out.append(command, cursor, start);
            String tok = command.substring(start, end);
            boolean replace = idx > 0
                    && (onlyIndex < 0 || idx == onlyIndex)
                    && tok.equalsIgnoreCase(oldPlayer);
            out.append(replace ? newPlayer : tok);
            cursor = end;
        }
        out.append(command, cursor, n);
        return out.toString();
    }

    // The body of one chunk. Returns the index it stopped at. Called with dispatchLock
    // held: the alreadyHandled() check and the record() that follows it must not
    // interleave with another poll's copy of the same delivery.
    private int dispatchChunk(List<Delivery> pending, int start, CommandSafety.Guard guard,
                              boolean debug, int epoch, Batch batch) {
        Platform platform = core.platform;
        int end = Math.min(start + MAX_DELIVERIES_PER_TICK, pending.size());
        boolean dispatchedAny = false;

        for (int i = start; i < end; i++) {
            Delivery d = pending.get(i);

            // Dedupe: skip if already dispatched-and-awaiting-ack, currently executing async,
            // or recently delivered.
            if (core.acks.alreadyHandled(d.id) || inFlightDispatches.contains(d.id)) {
                if (debug) {
                    core.log().info("Delivery " + d.id + " already handled or in-flight; skipping re-dispatch.");
                }
                continue;
            }

            if (d.command == null || d.command.trim().isEmpty()) {
                core.log().warning("Empty command for " + kind(d) + " " + d.id + "; marking failed.");
                core.acks.record(new AckStore.Result(d.id, false, "empty command"));
                audit(d, false, "empty command", "<empty>");
                dispatchedAny = true;
                continue;
            }

            // The command is already finished - the backend substituted {player} through
            // its allowlist. We only expand the order-metadata variables, then strip
            // slashes and whitespace, both before the gate so it sees the final string. In
            // that order, because a leading variable that expands to nothing ("{product} op")
            // would otherwise leave a space in front, and the gate would read the root as "".
            String run = CommandSafety.stripSlashes(
                    CommandSafety.applyVariables(d.command, d, core.serverName));
            if (run.isEmpty()) {
                core.acks.record(new AckStore.Result(d.id, false, "empty command"));
                audit(d, false, "empty after variable expansion", "<empty>");
                dispatchedAny = true;
                continue;
            }

            // Automatic Bedrock player resolution: if a Floodgate player typed their bare
            // gamertag (without prefix), match the online/recently-seen prefixed name cleanly.
            if (d.player != null && !d.player.isEmpty() && core.crossplay.enabled()) {
                String resolvedPlayer = platform.resolveDeliveryPlayer(d.player, core.crossplay.effectivePrefix());
                if (resolvedPlayer != null && !resolvedPlayer.isEmpty() && !resolvedPlayer.equals(d.player)) {
                    String rewritten = rewritePlayerToken(run, d.player, resolvedPlayer);
                    core.log().info("Auto-resolved Bedrock player '" + d.player + "' -> '" + resolvedPlayer
                            + "' for delivery " + d.id);
                    run = rewritten;
                    d = d.withPlayer(resolvedPlayer);
                }
            }

            // Block destructive commands so a stolen/compromised key can't op players, hand
            // out admin permissions, stop the server, or (with an allowlist) run anything the
            // owner did not name. Reported failed (not silently dropped) so the seller sees
            // it in the dashboard. A removal goes through the same gate: its text is whatever
            // the dashboard says, so a changed one could grant as easily as any delivery. The
            // gate itself lets unset/remove/clear through, since those can never hand anything out.
            CommandSafety.Refusal refused = guard.check(run);
            if (refused != null) {
                core.log().severe("BLOCKED command for " + kind(d) + " " + d.id + ": '" + run
                        + "' (" + refused.reason + "). " + refused.fix
                        + (d.revoke ? " This was a take-back, so the player may still have what it"
                                + " was meant to remove; take it away by hand." : ""));
                core.acks.record(new AckStore.Result(d.id, false, refused.reason));
                audit(d, false, refused.reason, run);
                dispatchedAny = true;
                continue;
            }

            // A command this server can never run is a failure with a reason, not a delivery:
            // no plugin or mod here provides it, or its item is not in the catalog. Checked
            // before the hold conditions, so the seller hears it now rather than when the
            // player next joins. The API re-offers a failed delivery a few times, then marks
            // it failed with this text.
            String cannot = core.checkCannotRun(run, guard);
            if (cannot != null) {
                core.log().warning("Did not run " + kind(d) + " " + d.id + " (" + d.label() + "): " + cannot
                        + ". Reported to KantoPay as failed, so the seller sees why.");
                core.acks.record(new AckStore.Result(d.id, false, cannot));
                audit(d, false, cannot, run);
                dispatchedAny = true;
                continue;
            }

            if (platform.requiresAsyncSlotCheck() && d.requiredFreeSlots > 0) {
                String preHeld = d.heldBeforeSlots(platform);
                if (preHeld != null) {
                    if (debug) {
                        core.log().info("Delivery " + d.id + " held (" + preHeld + "); leaving pending.");
                    }
                    continue;
                }
                if (!inFlightDispatches.add(d.id)) {
                    continue;
                }
                final String slotKey = d.player == null ? "" : d.player.toLowerCase(Locale.ROOT);
                AsyncSlotRequest req = new AsyncSlotRequest(d, run, debug, epoch, slotKey);
                if (asyncSlotActive.add(slotKey)) {
                    platform.checkSlots(req.delivery.player, free -> onAsyncSlotsChecked(req, free));
                } else {
                    asyncSlotQueues.computeIfAbsent(slotKey, k -> new java.util.ArrayDeque<>()).addLast(req);
                }
                continue;
            }

            // Hold conditions (requires_online / slots / delay). Held means: skip it, do
            // NOT acknowledge it, move on - it comes back next poll.
            String held = d.heldReason(platform);
            if (held != null) {
                // A proxy cannot see inventories, so an item delivery routed to it would
                // sit "held" forever with only a debug line to say why. Say it once, loudly.
                if (d.cannotVerifyHere(platform) && addBounded(warnedUnrunnable, d.id)) {
                    core.log().warning("Delivery " + d.id + " (" + d.label() + ") needs " + d.requiredFreeSlots
                            + " free inventory slot(s), which this platform cannot check. It will stay pending "
                            + "here. Route item deliveries to the KantoPay plugin on the backend server that "
                            + "should hand them out (a separate API key per server in the dashboard).");
                } else if (debug) {
                    core.log().info("Delivery " + d.id + " held (" + held + "); leaving pending.");
                }
                // A full inventory is the one hold the buyer can fix, and without a word they
                // assume the payment failed. Counted per player; said once, in announce().
                if (d.waitingForSpace(platform)) {
                    String who = d.player.toLowerCase(Locale.ROOT);
                    Integer prior = batch.waitingSlots.get(d.player);
                    batch.waitingSlots.put(d.player, (prior == null ? 0 : prior) + d.requiredFreeSlots);
                    if (recordWaiting(who, d.id)) {
                        batch.waitingNews.add(d.player);
                    }
                }
                continue;
            }

            if (executeDispatch(d, run, debug, batch, platform, null)) {
                dispatchedAny = true;
            }
        }

        // Persist this chunk's executed-but-unacked ids before yielding the thread, then
        // acknowledge async. On crash, recovery re-acks (never re-delivers).
        if (dispatchedAny) {
            core.acks.save();
            if (platform.isEnabled()) {
                platform.async(core.acks::flush);
            }
        }
        return end;
    }

    private void onAsyncSlotsChecked(AsyncSlotRequest req, int free) {
        final Delivery d = req.delivery;
        final String run = req.run;
        final boolean debug = req.debug;
        final int epoch = req.epoch;
        final String slotKey = req.slotKey;
        Platform platform = core.platform;
        if (!running || suspended || !platform.isEnabled() || epoch != pollEpoch.get()) {
            finishAsyncSlotRequest(d.id, slotKey, false);
            return;
        }
        if (free < 0) {
            finishAsyncSlotRequest(d.id, slotKey, true);
            if (addBounded(warnedUnrunnable, d.id)) {
                core.log().warning("Delivery " + d.id + " (" + d.label() + ") needs " + d.requiredFreeSlots
                        + " free inventory slot(s), which could not be checked right now.");
            }
            return;
        }
        final int effectiveFree;
        synchronized (dispatchLock) {
            int curReserved = reservedSlots.getOrDefault(slotKey, 0);
            effectiveFree = free - curReserved;
            if (effectiveFree >= d.requiredFreeSlots) {
                reservedSlots.put(slotKey, curReserved + d.requiredFreeSlots);
            }
        }
        if (effectiveFree < d.requiredFreeSlots) {
            finishAsyncSlotRequest(d.id, slotKey, true);
            if (debug) {
                core.log().info("Delivery " + d.id + " held (needs " + d.requiredFreeSlots
                        + " free slot(s), player has " + Math.max(0, effectiveFree) + "); leaving pending.");
            }
            String who = d.player.toLowerCase(Locale.ROOT);
            if (recordWaiting(who, d.id)) {
                String waiting = core.text("delivery-waiting-space",
                        "&eYour purchase is waiting: make {slots} free inventory slot(s) (you have {free}) and it arrives automatically.");
                if (waiting != null && !waiting.isEmpty()) {
                    String msg = Chat.fmt(waiting,
                            "{slots}", String.valueOf(d.requiredFreeSlots),
                            "{free}", String.valueOf(Math.max(0, effectiveFree)));
                    platform.sendClickableCommand(d.player, msg, "/kpbuy claim",
                            "&aClick after freeing inventory slots to claim now");
                }
            }
            return;
        }
        platform.sync(() -> {
            if (!running || suspended || !platform.isEnabled() || epoch != pollEpoch.get()) {
                releaseReservedSlots(d, slotKey);
                finishAsyncSlotRequest(d.id, slotKey, false);
                return;
            }
            synchronized (dispatchLock) {
                if (core.acks.alreadyHandled(d.id) || d.heldBeforeSlots(platform) != null) {
                    releaseReservedSlots(d, slotKey);
                    inFlightDispatches.remove(d.id);
                    startNextAsyncSlotLocked(slotKey);
                    return;
                }
                asyncBatch.waitingFree.put(d.player, Math.max(0, effectiveFree));
                if (executeDispatch(d, run, debug, asyncBatch, platform, slotKey)) {
                    core.acks.save();
                    if (platform.isEnabled()) {
                        platform.async(core.acks::flush);
                    }
                    scheduleAsyncAnnounceLocked();
                }
                startNextAsyncSlotLocked(slotKey);
            }
        });
    }

    private void finishAsyncSlotRequest(String deliveryId, String slotKey, boolean continueQueue) {
        synchronized (dispatchLock) {
            inFlightDispatches.remove(deliveryId);
            if (continueQueue) {
                startNextAsyncSlotLocked(slotKey);
            } else {
                asyncSlotActive.remove(slotKey);
                java.util.ArrayDeque<AsyncSlotRequest> q = asyncSlotQueues.remove(slotKey);
                if (q != null) {
                    for (AsyncSlotRequest r : q) inFlightDispatches.remove(r.delivery.id);
                }
            }
        }
    }

    private void startNextAsyncSlotLocked(String slotKey) {
        java.util.ArrayDeque<AsyncSlotRequest> q = asyncSlotQueues.get(slotKey);
        if (q == null || q.isEmpty()) {
            asyncSlotQueues.remove(slotKey);
            asyncSlotActive.remove(slotKey);
            return;
        }
        AsyncSlotRequest next = q.pollFirst();
        if (q.isEmpty()) asyncSlotQueues.remove(slotKey);
        if (!running || suspended || !core.platform.isEnabled() || next.epoch != pollEpoch.get()) {
            inFlightDispatches.remove(next.delivery.id);
            startNextAsyncSlotLocked(slotKey);
            return;
        }
        core.platform.checkSlots(next.delivery.player, free -> onAsyncSlotsChecked(next, free));
    }

    private void releaseReservedSlots(Delivery d, String slotKey) {
        if (slotKey == null || d.requiredFreeSlots <= 0) return;
        synchronized (dispatchLock) {
            int cur = reservedSlots.getOrDefault(slotKey, 0);
            int next = Math.max(0, cur - d.requiredFreeSlots);
            if (next == 0) reservedSlots.remove(slotKey);
            else reservedSlots.put(slotKey, next);
        }
    }

    private void scheduleAsyncAnnounceLocked() {
        if (asyncAnnounceScheduled || !core.platform.isEnabled()) return;
        asyncAnnounceScheduled = true;
        asyncAnnounceTask = core.platform.asyncLater(() -> {
            core.platform.sync(() -> {
                Batch ready;
                synchronized (dispatchLock) {
                    asyncAnnounceScheduled = false;
                    asyncAnnounceTask = null;
                    ready = asyncBatch;
                    asyncBatch = new Batch();
                }
                announce(ready);
            });
        }, 2L);
    }

    private boolean executeDispatch(Delivery d, String run, boolean debug, Batch batch, Platform platform, String slotKey) {
        if (d.revoke) {
            core.log().info((d.testMode ? "[TEST] " : "") + "Removing " + d.label() + " from "
                    + (d.player == null ? "?" : d.player) + " (" + d.reason + "), removal " + d.id + ": " + run);
        } else {
            core.log().info((d.testMode ? "[TEST] " : "") + "Executing delivery " + d.id + ": " + run);
        }

        final boolean playerOnlineAtDispatch = d.player != null && !d.player.isEmpty() && platform.isOnline(d.player);
        inFlightDispatches.add(d.id);
        dispatching.set(d);
        try {
            boolean handedOff = platform.dispatchAsync(run, (ok, err) -> {
                AckStore.Result asyncResult = ok
                        ? new AckStore.Result(d.id, true, null, playerOnlineAtDispatch)
                        : new AckStore.Result(d.id, false, (err == null || err.isEmpty()) ? "async dispatch failed" : err, playerOnlineAtDispatch);
                // Always persist the outcome even if the plugin disabled while dispatch was in flight,
                // so the reward is never re-delivered on next startup.
                synchronized (dispatchLock) {
                    releaseReservedSlots(d, slotKey);
                    inFlightDispatches.remove(d.id);
                    recordDispatchOutcomeLocked(d, run, asyncResult, asyncBatch, platform);
                    core.acks.save();
                }
                if (platform.isEnabled()) {
                    platform.async(core.acks::flush);
                    platform.sync(() -> {
                        synchronized (dispatchLock) {
                            scheduleAsyncAnnounceLocked();
                        }
                    });
                }
            });
            if (handedOff) {
                return false;
            }
        } catch (Throwable ex) {
            core.log().warning("Async dispatch threw for " + kind(d) + " " + d.id + ": " + ex.getMessage(), ex);
            releaseReservedSlots(d, slotKey);
            inFlightDispatches.remove(d.id);
            AckStore.Result fail = new AckStore.Result(d.id, false,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(), playerOnlineAtDispatch);
            recordDispatchOutcomeLocked(d, run, fail, batch, platform);
            return true;
        } finally {
            dispatching.remove();
        }

        AckStore.Result result;
        dispatching.set(d);
        try {
            boolean ret = platform.dispatchConsole(run);
            if (!ret && debug) {
                core.log().info("Command returned false (may still have succeeded): " + run);
            }
            result = new AckStore.Result(d.id, true, null, playerOnlineAtDispatch);
        } catch (Throwable ex) {
            core.log().warning("Command threw for " + kind(d) + " " + d.id + ": " + ex.getMessage(), ex);
            result = new AckStore.Result(d.id, false, ex.getClass().getSimpleName() + ": " + ex.getMessage(), playerOnlineAtDispatch);
        } finally {
            dispatching.remove();
            releaseReservedSlots(d, slotKey);
            inFlightDispatches.remove(d.id);
        }
        recordDispatchOutcomeLocked(d, run, result, batch, platform);
        return true;
    }

    private void recordDispatchOutcomeLocked(Delivery d, String run, AckStore.Result result, Batch batch, Platform platform) {
        core.acks.record(result);
        audit(d, result.delivered, result.error, run);
        if (core.analytics != null) {
            core.analytics.trackDeliveryResult(
                    d.transaction,
                    result.delivered,
                    computeDeliveryDelayMs(d.createdAtMs, System.currentTimeMillis()),
                    0,
                    Boolean.TRUE.equals(result.playerOnline),
                    result.error
            );
        }
        try {
            core.ranCommand(run);
        } catch (Throwable ignored) {
        }
        if (result.delivered && d.player != null) {
            if (!d.testMode) {
                if (d.revoke) {
                    core.entitlements.recordRevocation(d.player, run);
                } else {
                    core.entitlements.recordGrant(d.player, run, d.productName, d.transaction);
                }
            }
            if (!d.revoke) {
                Integer prior = batch.rewardCounts.get(d.player);
                batch.rewardCounts.put(d.player, prior == null ? 1 : prior + 1);
                Map<String, Set<String>> into = d.testMode ? batch.testProducts : batch.broadcastProducts;
                Set<String> prods = into.computeIfAbsent(d.player, k -> new LinkedHashSet<>());
                if (d.productName != null && !d.productName.isEmpty()) {
                    prods.add(Chat.sanitize(d.productName));
                }
            }
        }
    }

    static long computeDeliveryDelayMs(long createdAtMs, long nowMs) {
        return createdAtMs > 0L ? Math.max(0L, nowMs - createdAtMs) : -1L;
    }

    private static boolean addBounded(Set<String> set, String id) {
        if (set.size() > 1000) set.clear();
        return set.add(id);
    }

    private boolean recordWaiting(String who, String deliveryId) {
        if (toldWaiting.size() > 1000) toldWaiting.clear();
        return toldWaiting.computeIfAbsent(who, k -> ConcurrentHashMap.newKeySet()).add(deliveryId);
    }

    /*
     * The in-game audit trail. Emitted right after a delivery is recorded (and therefore
     * about to be acknowledged), from the same data, so staff see exactly what the
     * dashboard will show: what ran, for whom, and whether it failed. Its purpose is the
     * "I paid and got nothing" claim - a staff member online at the time saw the line, and
     * the dashboard ack is the record that settles it. An empty template silences it.
     */
    private void audit(Delivery d, boolean delivered, String error, String run) {
        // The durable copy first: staff may be offline and the console log rotates away.
        core.audit.record(d, delivered, error, run);
        // KantoPayDeliveryEvent says a reward was handed over; a removal is the opposite, so
        // its listeners are not told about one. A removal has its own event, for a plugin that
        // gave something of its own at the purchase and has to take it back now.
        try {
            if (d.revoke) {
                core.platform.onRemovalRecorded(d.player, d.label(), run, d.transaction,
                        d.reason, delivered, error);
            } else {
                core.platform.onDeliveryRecorded(d.player, d.label(), run, d.transaction,
                        delivered, d.testMode, error);
            }
        } catch (Throwable t2) {
            core.log().warning("A delivery listener threw; the delivery itself is unaffected: " + t2);
        }
        String key;
        String def;
        if (d.revoke) {
            key = delivered ? "staff-revoked" : "staff-revoke-failed";
            def = delivered
                    ? "&8[&6KantoPay&8] &eRemoved &7from &f{player}&7: &f{product} &8[{id}] &7({why}) ran &f{command}"
                    : "&8[&6KantoPay&8] &cREMOVAL FAILED &7for &f{player}&7: &f{product} &8[{id}] &7({why}) {reason} &8({command})";
        } else {
            key = delivered ? "staff-delivered" : "staff-failed";
            def = delivered
                    ? "&8[&6KantoPay&8] &aDelivered &7to &f{player}&7: &f{product} &8[{id}] &7ran &f{command}"
                    : "&8[&6KantoPay&8] &cFAILED &7for &f{player}&7: &f{product} &8[{id}] &7{reason} &8({command})";
        }
        String t = core.text(key, def);
        if (t == null || t.isEmpty()) return;
        String line = Chat.fmt(t,
                "{player}", d.player == null ? "?" : d.player,
                "{product}", d.label(),
                "{id}", d.id.substring(0, Math.min(8, d.id.length())),
                "{command}", run,
                "{why}", d.reason == null ? "" : d.reason,
                "{reason}", error == null ? "" : error);
        if (d.testMode) line = core.text("staff-test-prefix", "&e[TEST] ") + line;
        // The same line in the server log: the persistent half of the trail (staff may be
        // offline; chat scrolls away). Color codes stripped, nothing else changed.
        core.log().info(line.replaceAll("[&§][0-9a-fk-orA-FK-OR]", ""));
        try {
            core.platform.notifyStaff(line);
        } catch (Throwable t2) {
            core.log().fine("Staff notify failed: " + t2);
        }
    }

    // For log lines: what this row is.
    private static String kind(Delivery d) {
        return d.revoke ? "removal" : "delivery";
    }

    // Notify each buyer once with the total across all chunks, then the optional
    // server-wide broadcast - one per buyer, once per batch. Both are tied to real
    // exactly-once deliveries, so neither can announce a sale that didn't happen.
    private void announce(Batch batch) {
        for (String buyer : batch.rewardCounts.keySet()) {
            core.platform.dismissQrMap(buyer);
            if (buyer != null && core.platform.isOnline(buyer)) {
                core.platform.async(() -> core.stats.fetchPlayer(buyer));
            }
        }
        Platform.Config cfg = core.config();
        String msgTemplate = cfg.getString("reward-message", "");
        if (msgTemplate != null && !msgTemplate.isEmpty()) {
            for (Map.Entry<String, Integer> entry : batch.rewardCounts.entrySet()) {
                Set<String> names = new LinkedHashSet<>();
                Set<String> real = batch.broadcastProducts.get(entry.getKey());
                Set<String> test = batch.testProducts.get(entry.getKey());
                if (real != null) names.addAll(real);
                if (test != null) names.addAll(test);
                // sendMessage is a no-op for an offline player, so no presence check here.
                core.platform.sendMessage(entry.getKey(), rewardMessage(msgTemplate, names, entry.getValue()));
            }
        }

        // After the deliveries above took their room, so {free} is what the player has now.
        String waiting = core.text("delivery-waiting-space",
                "&eYour purchase is waiting: make {slots} free inventory slot(s) (you have {free}) and it arrives automatically.");
        if (waiting != null && !waiting.isEmpty()) {
            for (String player : batch.waitingNews) {
                Integer measured = batch.waitingFree.get(player);
                int free = measured != null ? measured : Math.max(0, core.platform.freeSlots(player));
                String msg = Chat.fmt(waiting,
                        "{slots}", String.valueOf(batch.waitingSlots.get(player)),
                        "{free}", String.valueOf(free));
                core.platform.sendClickableCommand(player, msg, "/kpbuy claim",
                        "&aClick after freeing inventory slots to claim now");
            }
        }

        // celebrations.yml: the richer announcement, effects, GG wave. A buyer with any real
        // delivery in this batch is a real sale; one with only test deliveries is a test.
        List<Celebrations.Purchase> purchases = new ArrayList<>();
        for (Map.Entry<String, Integer> e : batch.rewardCounts.entrySet()) {
            Set<String> real = batch.broadcastProducts.get(e.getKey());
            purchases.add(new Celebrations.Purchase(e.getKey(),
                    real != null ? real : batch.testProducts.get(e.getKey()), e.getValue(), real == null));
        }
        try {
            core.celebrations.onDeliveries(purchases);
        } catch (Throwable t) {
            // A party that fails is still no reason to lose the rest of the batch's messages.
            core.log().warning("A celebration failed; the deliveries are unaffected: " + t, t);
        }
        // While celebrations.yml announces sales, this broadcast would say it a second time.
        if (core.celebrations.replacesBroadcast()) return;

        if (!cfg.getBoolean("broadcast.enabled", false)) return;
        String tmpl = cfg.getString("broadcast.message", "");
        if (tmpl == null || tmpl.isEmpty()) return;
        String sound = cfg.getString("broadcast.sound", "");
        for (Map.Entry<String, Set<String>> e : batch.broadcastProducts.entrySet()) {
            String player = e.getKey();
            String product = e.getValue().isEmpty() ? "something" : String.join(", ", e.getValue());
            int count = batch.rewardCounts.getOrDefault(player, e.getValue().size());
            // Rendered here, once, with the names inserted literally: every platform then gets
            // finished legacy text, so "<gold>" in the template colors the line everywhere
            // (not only where MiniMessage exists) and a product name cannot open a tag.
            core.platform.broadcast(RichText.toLegacy(Chat.fmt(tmpl,
                    "{player}", RichText.literal(player),
                    "{product}", RichText.literal(product),
                    "{count}", String.valueOf(count))));
            if (sound != null && !sound.isEmpty()) {
                core.platform.playSoundAll(sound);
            }
        }
    }

    // config.yml's reward-message before it could name the product. {count} is the number of
    // commands that ran, so it read "(3 rewards)" for one rank. An upgrade keeps an owner's
    // values as they are, so a server that never touched the line gets the new default in its
    // place here; an edited line is left exactly as its owner wrote it.
    static final String OLD_REWARD_MESSAGE = "&aYour purchase has been delivered! &7({count} rewards)";
    static final String REWARD_MESSAGE = "&aYour {product} has been delivered! &7Thank you.";

    // The buyer's line: {product} is every product name in the batch, or "purchase" when the
    // store sent none. The names go in literal, so a product called "<red>VIP" cannot become
    // a tag in a MiniMessage template.
    static String rewardMessage(String template, Set<String> products, int count) {
        if (OLD_REWARD_MESSAGE.equals(template)) template = REWARD_MESSAGE;
        String product = products == null || products.isEmpty()
                ? "purchase" : RichText.literal(String.join(", ", products));
        return Chat.fmt(template, "{product}", product, "{count}", String.valueOf(count));
    }

    // Accumulates per-batch state across chunks: reward counts (for the buyer message)
    // and delivered product names per player (for the broadcast).
    private static final class Batch {
        final Map<String, Integer> rewardCounts = new HashMap<>();
        final Map<String, Set<String>> broadcastProducts = new HashMap<>();
        // Test deliveries' product names: never announced, only named in a test celebration.
        final Map<String, Set<String>> testProducts = new HashMap<>();
        // Held for inventory space: the slots each player's held deliveries need in total, and
        // the players with at least one they have not been told about yet.
        final Map<String, Integer> waitingSlots = new HashMap<>();
        final Map<String, Integer> waitingFree = new HashMap<>();
        final Set<String> waitingNews = new LinkedHashSet<>();
    }
}
