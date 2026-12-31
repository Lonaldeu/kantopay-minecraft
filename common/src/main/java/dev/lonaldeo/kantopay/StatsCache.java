package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory cache backing placeholders and signs. Refreshed asynchronously so reads never
 * perform HTTP calls on the main thread.
 */
final class StatsCache {

    private final KantoPayCore core;

    // Server-wide snapshots. Volatile refs to immutable-once-built objects: readers get a
    // consistent snapshot without locking.
    private volatile Goal goal;
    private volatile List<Customer> top = Collections.emptyList();
    private volatile List<Payment> recent = Collections.emptyList();
    private volatile long serverFetchedAt = 0;
    private final AtomicBoolean serverFetching = new AtomicBoolean(false);
    private volatile boolean batchPlayersSupported = true;

    // Per-player records, keyed by lowercase name.
    private final Map<String, PlayerStats> players = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger epoch = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile Platform.Task goalTask;
    private volatile Platform.Task joinFlushTask;

    // Backoff state for 403 (forbidden/missing scope) and 429 (rate limit), reset on clear()/reload.
    private static final long FORBIDDEN_COOLDOWN_MS = 3_600_000L; // 60 minutes
    private volatile long forbiddenUntilMs = 0L;
    private volatile boolean loggedForbidden = false;
    private volatile long rateLimitedUntilMs = 0L;
    private volatile int goalFetchFailures = 0;

    // Coalesced join stats queue (batches burst joins into GET /server/players?names=...).
    private static final class JoinRequest {
        final String name;
        final java.util.function.Consumer<PlayerStats> onLoaded;

        JoinRequest(String name, java.util.function.Consumer<PlayerStats> onLoaded) {
            this.name = name;
            this.onLoaded = onLoaded;
        }
    }

    private final Map<String, JoinRequest> pendingJoins = new java.util.LinkedHashMap<>();
    private boolean joinFlushScheduled = false;

    StatsCache(KantoPayCore core) {
        this.core = core;
    }

    boolean isForbidden() {
        return System.currentTimeMillis() < forbiddenUntilMs;
    }

    boolean isRateLimited() {
        return System.currentTimeMillis() < rateLimitedUntilMs;
    }

    boolean isBackgroundBlocked() {
        return !core.api.hasKey() || core.poller.isSuspended() || isForbidden() || isRateLimited();
    }

    void recordForbidden() {
        forbiddenUntilMs = System.currentTimeMillis() + FORBIDDEN_COOLDOWN_MS;
        if (!loggedForbidden) {
            loggedForbidden = true;
            core.log().warning("Stats endpoints returned HTTP 403; pausing background stats refresh for 60 minutes "
                    + "(run /kantopay reload to retry sooner).");
        }
    }

    void recordRateLimited(long retryAfterMs) {
        rateLimitedUntilMs = System.currentTimeMillis() + Math.max(15_000L, retryAfterMs);
    }

    // Refresh

    // Called from the poll cycle. Refreshes only when the cache is older than
    // placeholders.refresh-seconds - and only when something on this server actually reads
    // stats (PlaceholderAPI/MiniPlaceholders, shop menu placeholders, or goal celebrations).
    void refreshIfStale() {
        if (core.testMode || isBackgroundBlocked()) return;
        final boolean needFull = enabled()
                && (core.platform.hasPlaceholders()
                        || core.platform.needsStats()
                        || (core.platform.hasShop() && core.shop.usesStatsPlaceholders()));
        final boolean needGoalOnly = !needFull && core.celebrations.goalEnabled();
        if (!needFull && !needGoalOnly) return;
        long age = System.currentTimeMillis() - serverFetchedAt;
        if (age < cfgInt("refresh-seconds", 300) * 1000L) return;
        if (!serverFetching.compareAndSet(false, true)) return; // one refresh in flight
        final int myEpoch = epoch.get();
        core.platform.async(() -> {
            boolean ok = false;
            try {
                if (myEpoch != epoch.get() || !core.platform.isEnabled()) return;
                if (needGoalOnly) {
                    ok = fetchGoal(false);
                } else {
                    ok = fetchServerWide();
                }
                if (ok && myEpoch == epoch.get()) {
                    serverFetchedAt = System.currentTimeMillis();
                }
            } finally {
                serverFetching.set(false);
            }
            if (needFull && myEpoch == epoch.get() && core.platform.isEnabled()) {
                refreshOnlinePlayers();
            }
        });
    }

    // A sale that may have crossed the goal asks for the goal alone, soon, rather than at the
    // next refresh. Asks while one is already waiting are folded into one more look after it -
    // never dropped, or the one sale that crossed the goal could go uncelebrated - and the looks
    // stay 10 s apart, so a burst of deliveries is still a request or two.
    // Not gated on placeholders.enabled: a seller celebrating the goal asked for it explicitly.
    private final AtomicBoolean goalScheduled = new AtomicBoolean(false);
    private volatile boolean goalAskedAgain;
    private volatile long goalFetchedAt = 0;

    void refreshGoalSoon() {
        refreshGoalSoon(0L);
    }

    private void refreshGoalSoon(long minDelayMs) {
        if (core.testMode || !core.api.hasKey() || core.poller.isSuspended() || isForbidden()) return;
        // The flag before the claim: an ask that loses the race to a finishing fetch is then
        // still seen by that fetch's finally, which asks again.
        goalAskedAgain = true;
        if (!goalScheduled.compareAndSet(false, true)) return;
        long cadenceWait = Math.max(2_000L, 10_000L - (System.currentTimeMillis() - goalFetchedAt));
        long wait = Math.max(cadenceWait, minDelayMs);
        final int myEpoch = epoch.get();
        goalTask = core.platform.asyncLater(() -> scheduledGoalFetch(myEpoch), Math.max(1L, wait / 50L));
    }

    private void scheduledGoalFetch(int myEpoch) {
        goalTask = null;
        if (myEpoch != epoch.get() || !core.platform.isEnabled()) {
            goalScheduled.set(false);
            return;
        }
        goalAskedAgain = false;
        boolean applied = false;
        try {
            applied = fetchGoal(false);
        } finally {
            goalFetchedAt = System.currentTimeMillis();
            goalScheduled.set(false);
            if (applied) {
                goalFetchFailures = 0;
            } else {
                goalFetchFailures++;
            }
            boolean canRetry = myEpoch == epoch.get() && core.platform.isEnabled() && !core.testMode
                    && core.api.hasKey() && !core.poller.isSuspended() && !isForbidden();
            if (canRetry) {
                if (goalAskedAgain) {
                    refreshGoalSoon(0L);
                } else if (!applied && core.celebrations.needsGoalBaseline()) {
                    long backoffMs = Math.min(300_000L, 10_000L << Math.min(5, Math.max(0, goalFetchFailures - 1)));
                    refreshGoalSoon(backoffMs);
                }
            }
        }
    }

    void resetGoalSchedule() {
        goalScheduled.set(false);
        goalAskedAgain = false;
        Platform.Task gt = goalTask;
        if (gt != null) {
            gt.cancel();
            goalTask = null;
        }
    }

    void stop() {
        epoch.incrementAndGet();
        resetGoalSchedule();
        Platform.Task jft = joinFlushTask;
        if (jft != null) {
            jft.cancel();
            joinFlushTask = null;
        }
        serverFetching.set(false);
        clear();
    }

    // Two reads of the goal can be in flight at once (the periodic refresh and a sale's), and
    // their answers can land out of order: only the newest request's answer is applied, or an
    // old one could undo the edge a goal celebration watches for.
    private final java.util.concurrent.atomic.AtomicLong goalRequests = new java.util.concurrent.atomic.AtomicLong();
    private long goalApplied = 0;

    Goal fetchGoalSync() {
        fetchGoal(true);
        return goal;
    }

    // GET /server/goal. Also where a goal celebration notices progress reaching 100%.
    private boolean fetchGoal(boolean allowWhenForbidden) {
        if (core.testMode) return false;
        long request = goalRequests.incrementAndGet();
        String goalPath = "/server/goal?period=" + KantoPayApi.enc(cfg("goal.period", "month"));
        double target = core.config().getDouble("placeholders.goal.target", 0);
        if (target > 0) goalPath += "&target=" + target;
        JsonObject g = getJson(goalPath, allowWhenForbidden);
        if (g != null) {
            Goal parsed = new Goal();
            parsed.period = KantoPayApi.optString(g, "period", cfg("goal.period", "month"));
            parsed.currency = KantoPayApi.optString(g, "currency", "");
            parsed.revenue = optDouble(g, "revenue", 0);
            parsed.orders = KantoPayApi.optInt(g, "orders", 0);
            parsed.target = g.has("target") && !g.get("target").isJsonNull() ? optDouble(g, "target", 0) : null;
            parsed.progress = g.has("progress") && !g.get("progress").isJsonNull() ? optDouble(g, "progress", 0) : null;
            formatGoal(parsed);
            synchronized (goalRequests) {
                if (request < goalApplied) return true;   // a newer answer is already in
                goalApplied = request;
                goal = parsed;
                core.celebrations.onGoal(parsed);
            }
            core.platform.onStatsUpdated();
            return true;
        }
        return false;
    }

    // GET /server/goal, /server/top-customers, /server/recent-payments.
    // Each is independent: one failing must not blank the other two.
    private boolean fetchServerWide() {
        if (core.testMode || isBackgroundBlocked()) return false;
        boolean anyOk = fetchGoal(false);
        if (isBackgroundBlocked()) return anyOk;

        JsonObject t = getJson("/server/top-customers?metric=" + KantoPayApi.enc(cfg("top.metric", "spent"))
                + "&period=" + KantoPayApi.enc(cfg("top.period", "all"))
                + "&limit=" + cfgInt("top.limit", 10));
        if (t != null) {
            anyOk = true;
            List<Customer> list = new ArrayList<>();
            for (JsonElement e : arr(t, "customers")) {
                if (!e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                Customer c = new Customer();
                c.player = KantoPayApi.optString(o, "player", "");
                c.orders = KantoPayApi.optInt(o, "orders", 0);
                c.spent = optDouble(o, "spent", 0);
                c.formattedSpent = money(c.spent);
                list.add(c);
            }
            top = Collections.unmodifiableList(list);
        }

        JsonObject r = getJson("/server/recent-payments?period=" + KantoPayApi.enc(cfg("recent.period", "all"))
                + "&limit=" + cfgInt("recent.limit", 10));
        if (r != null) {
            anyOk = true;
            List<Payment> list = new ArrayList<>();
            for (JsonElement e : arr(r, "payments")) {
                if (!e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                Payment p = new Payment();
                p.player = KantoPayApi.optString(o, "player", "");
                p.product = KantoPayApi.optString(o, "product", "");
                p.amount = optDouble(o, "amount", 0);
                p.formattedAmount = money(p.amount);
                p.method = KantoPayApi.optString(o, "method", "");
                p.paidAt = KantoPayApi.optString(o, "paid_at", "");
                list.add(p);
            }
            recent = Collections.unmodifiableList(list);
        }
        if (anyOk) {
            core.platform.onStatsUpdated();
        }
        return anyOk;
    }

    void fetchServerWideAsync(Runnable onComplete) {
        if (core.testMode || !core.api.hasKey() || core.poller.isSuspended()) {
            if (onComplete != null) core.platform.sync(onComplete);
            return;
        }
        final int myEpoch = epoch.get();
        core.platform.async(() -> {
            try {
                if (fetchServerWide() && myEpoch == epoch.get()) {
                    serverFetchedAt = System.currentTimeMillis();
                }
            } finally {
                if (onComplete != null && core.platform.isEnabled()) core.platform.sync(onComplete);
            }
        });
    }

    long serverFetchedAt() {
        return serverFetchedAt;
    }

    // Refreshes up to max-players online records spaced out across ticks.
    private void refreshOnlinePlayers() {
        if (!core.platform.isEnabled() || core.testMode) return;
        // Reading the online list happens on the game thread where there is one.
        core.platform.sync(() -> {
            int cap = cfgInt("max-players", 100);
            List<String> names = new ArrayList<>();
            for (String n : core.platform.onlinePlayerNames()) {
                if (names.size() >= cap) break;
                names.add(n);
            }
            if (names.isEmpty()) return;
            if (batchPlayersSupported) {
                core.platform.async(() -> refreshOnlinePlayersBatched(names));
            } else {
                for (int i = 0; i < names.size(); i++) {
                    final String name = names.get(i);
                    core.platform.asyncLater(() -> fetchPlayer(name), i * 2L);
                }
            }
        });
    }

    private void refreshOnlinePlayersBatched(List<String> names) {
        for (int i = 0; i < names.size(); i += 50) {
            if (!core.platform.isEnabled() || isBackgroundBlocked()) return;
            List<String> chunk = names.subList(i, Math.min(names.size(), i + 50));
            String path = buildBatchPlayersPath(chunk);
            KantoPayApi.Response res = core.api.request("GET", path, null);
            if (res.code == 404) {
                batchPlayersSupported = false;
                for (int j = i; j < names.size(); j++) {
                    final String name = names.get(j);
                    core.platform.asyncLater(() -> fetchPlayer(name), (j - i) * 2L);
                }
                return;
            }
            if (res.code == 401) return;
            if (res.code == 403) {
                recordForbidden();
                return;
            }
            if (res.code == 429) {
                recordRateLimited(res.retryAfterMs);
                return;
            }
            if (res.code != 200) {
                core.log().fine("Batch player stats fetch -> HTTP " + res.code);
                continue;
            }
            parseBatchPlayersResponse(res.body, chunk, null);
        }
    }

    static String buildBatchPlayersPath(List<String> names) {
        StringBuilder query = new StringBuilder();
        for (String n : names) {
            if (query.length() > 0) query.append(',');
            query.append(KantoPayApi.enc(n));
        }
        return "/server/players?names=" + query;
    }

    private void parseBatchPlayersResponse(String body, List<String> chunk,
                                           Map<String, JoinRequest> callbacks) {
        try {
            JsonObject root = core.gson().fromJson(body, JsonObject.class);
            JsonArray arr = arr(root, "players");
            long now = System.currentTimeMillis();
            for (int idx = 0; idx < arr.size(); idx++) {
                JsonElement el = arr.get(idx);
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                String name = KantoPayApi.optString(o, "player",
                        idx < chunk.size() ? chunk.get(idx) : null);
                if (name == null || name.isEmpty()) continue;
                if (!core.platform.isOnline(name)) continue;
                String key = name.toLowerCase(Locale.ROOT);
                PlayerStats ps = parsePlayerStats(o, now);
                ps.formattedSpent = money(ps.spent);
                putPlayerBounded(key, ps);
                if (callbacks != null) {
                    JoinRequest req = callbacks.get(key);
                    if (req != null && req.onLoaded != null) {
                        req.onLoaded.accept(ps);
                    }
                }
            }
        } catch (Exception e) {
            core.log().fine("Batch player stats parse failed: " + e.getMessage());
        }
    }

    /**
     * True when joining players need an eager {@code /server/players} fetch:
     * - a placeholder frontend is installed (and placeholders are enabled), OR
     * - this platform hosts an in-game shop that needs join stats (renewal reminders with
     *   expiring products, cumulative rank ladders, or {@code %kantopay_} menu placeholders).
     * Proxies without MiniPlaceholders and non-expiring stores without PAPI skip join fetches.
     */
    boolean shouldFetchOnJoin() {
        if (core.testMode || isBackgroundBlocked()) return false;
        if (enabled() && core.platform.hasPlaceholders()) return true;
        if (core.platform.hasShop()) {
            if (core.config().getBoolean("renew-reminders", true)) {
                return core.shop.needsJoinPlayerStats();
            }
            return core.shop.usesStatsPlaceholders();
        }
        return false;
    }

    /**
     * Coalesces per-join player stats fetches over a short window so reconnect storms batch into
     * a single {@code GET /server/players?names=...} call instead of tripping rate limits.
     */
    void enqueueJoinFetch(String name, java.util.function.Consumer<PlayerStats> onLoaded) {
        if (name == null || name.isEmpty() || !shouldFetchOnJoin()) return;
        String key = name.toLowerCase(Locale.ROOT);
        boolean schedule;
        synchronized (pendingJoins) {
            pendingJoins.put(key, new JoinRequest(name, onLoaded));
            schedule = !joinFlushScheduled;
            if (schedule) joinFlushScheduled = true;
        }
        if (schedule) {
            final int myEpoch = epoch.get();
            joinFlushTask = core.platform.asyncLater(() -> flushJoinFetches(myEpoch), DeliveryPoller.JOIN_POLL_DELAY_TICKS);
        }
    }

    void flushJoinFetches() {
        flushJoinFetches(epoch.get());
    }

    private void flushJoinFetches(int myEpoch) {
        Map<String, JoinRequest> batch;
        synchronized (pendingJoins) {
            joinFlushScheduled = false;
            joinFlushTask = null;
            if (pendingJoins.isEmpty()) return;
            batch = new java.util.LinkedHashMap<>(pendingJoins);
            pendingJoins.clear();
        }
        if (myEpoch != epoch.get() || !core.platform.isEnabled() || core.testMode || isBackgroundBlocked()) return;
        List<JoinRequest> list = new ArrayList<>(batch.values());
        if (list.size() == 1 || !batchPlayersSupported) {
            for (JoinRequest req : list) {
                if (isBackgroundBlocked()) return;
                PlayerStats ps = fetchPlayer(req.name);
                if (ps != null && req.onLoaded != null) req.onLoaded.accept(ps);
            }
            return;
        }
        for (int i = 0; i < list.size(); i += 50) {
            if (!core.platform.isEnabled() || isBackgroundBlocked()) return;
            List<JoinRequest> slice = list.subList(i, Math.min(list.size(), i + 50));
            List<String> chunk = new ArrayList<>(slice.size());
            for (JoinRequest req : slice) chunk.add(req.name);
            KantoPayApi.Response res = core.api.request("GET", buildBatchPlayersPath(chunk), null);
            if (res.code == 404) {
                batchPlayersSupported = false;
                for (int j = i; j < list.size(); j++) {
                    if (isBackgroundBlocked()) return;
                    JoinRequest req = list.get(j);
                    PlayerStats ps = fetchPlayer(req.name);
                    if (ps != null && req.onLoaded != null) req.onLoaded.accept(ps);
                }
                return;
            }
            if (res.code == 401) return;
            if (res.code == 403) {
                recordForbidden();
                return;
            }
            if (res.code == 429) {
                recordRateLimited(res.retryAfterMs);
                return;
            }
            if (res.code != 200) {
                core.log().fine("Batch join stats fetch -> HTTP " + res.code);
                continue;
            }
            parseBatchPlayersResponse(res.body, chunk, batch);
        }
    }

    /** Lazy async warm-up when a player opens a shop menu without a cached stats record. */
    void warmPlayerAsync(String name) {
        if (name == null || name.isEmpty() || core.testMode || isBackgroundBlocked()) return;
        if (player(name) != null) return;
        core.platform.async(() -> fetchPlayer(name));
    }

    // GET /server/players/{name}. Called on join (when needed), on menu open, or after delivery.
    PlayerStats fetchPlayer(String name) {
        if (core.testMode || (!enabled() && !core.platform.hasShop()) || name == null || name.isEmpty()) return null;
        if (isBackgroundBlocked()) return null;
        final int myEpoch = epoch.get();
        JsonObject o = getJson("/server/players/" + KantoPayApi.enc(name), false);
        if (o == null || myEpoch != epoch.get()) return null;
        if (!core.platform.isOnline(name)) return null;
        PlayerStats s = parsePlayerStats(o, System.currentTimeMillis());
        s.formattedSpent = money(s.spent);
        putPlayerBounded(name.toLowerCase(Locale.ROOT), s);
        return s;
    }

    private void putPlayerBounded(String key, PlayerStats s) {
        int cap = Math.max(512, cfgInt("max-players", 100) * 4);
        if (players.size() >= cap && !players.containsKey(key)) {
            String oldestKey = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, PlayerStats> e : players.entrySet()) {
                long at = e.getValue().fetchedAt;
                if (at < oldestAt) {
                    oldestAt = at;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != null) players.remove(oldestKey);
        }
        players.put(key, s);
    }

    private void formatGoal(Goal g) {
        if (g == null) return;
        g.formattedRevenue = money(g.revenue);
        if (g.target != null) {
            g.formattedTarget = money(g.target);
            g.formattedRemaining = money(Math.max(0, g.target - g.revenue));
        } else {
            g.formattedTarget = null;
            g.formattedRemaining = null;
        }
        if (g.progress != null) {
            g.formattedProgress = String.format(Locale.ROOT, "%.1f", g.progress);
            g.formattedBar = bar(g.progress);
        } else {
            g.formattedProgress = null;
            g.formattedBar = null;
        }
    }

    static PlayerStats parsePlayerStats(JsonObject o, long nowMs) {
        PlayerStats s = new PlayerStats();
        s.found = KantoPayApi.optBool(o, "found", false);
        s.orders = KantoPayApi.optInt(o, "orders", 0);
        s.spent = optDouble(o, "spent", 0);
        s.firstPaidAt = KantoPayApi.optString(o, "first_paid_at", "");
        s.lastPaidAt = KantoPayApi.optString(o, "last_paid_at", "");
        if (o.has("owned") && o.get("owned").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("owned").entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                JsonObject g = e.getValue().getAsJsonObject();
                String gk = e.getKey().toLowerCase(Locale.ROOT);
                // owned holds only the HIGHEST rank_order per ladder, so this is the
                // player's current rank on that ladder, not everything they ever bought.
                s.ownedProduct.put(gk, KantoPayApi.optString(g, "product", ""));
                s.ownedOrder.put(gk, KantoPayApi.optInt(g, "rank_order", 0));
                if (g.has("credit")) {
                    s.creditByGroup.put(gk, optDouble(g, "credit", 0));
                }
            }
        }
        if (o.has("credit") && o.get("credit").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("credit").entrySet()) {
                if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
                    try {
                        s.creditByGroup.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().getAsDouble());
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        Map<String, RenewablePackage> byKey = new java.util.LinkedHashMap<>();
        for (JsonElement el : arr(o, "purchases")) {
            if (!el.isJsonObject()) continue;
            JsonObject p = el.getAsJsonObject();
            String expRaw = KantoPayApi.optString(p, "expires_at", null);
            if (expRaw == null || expRaw.trim().isEmpty()) continue;
            long expMs;
            try {
                expMs = java.time.Instant.parse(expRaw.trim()).toEpochMilli();
            } catch (Exception ignored) {
                continue;
            }
            boolean active = KantoPayApi.optBool(p, "active", false);
            long msLeft = expMs - nowMs;
            boolean dueSoon = active && msLeft > 0L && msLeft <= 72L * 3600_000L;
            boolean recentlyExpired = !active && msLeft <= 0L && (-msLeft) <= 7L * 86400_000L;
            if (!dueSoon && !recentlyExpired) continue;
            String pid = KantoPayApi.optString(p, "product_id", "");
            String pname = KantoPayApi.optString(p, "product", "");
            if ((pid == null || pid.isEmpty()) && (pname == null || pname.isEmpty())) continue;
            String key = (pid != null && !pid.isEmpty()) ? pid.toLowerCase(Locale.ROOT) : ("n:" + pname.toLowerCase(Locale.ROOT));
            RenewablePackage rp = new RenewablePackage();
            rp.productId = pid == null ? "" : pid;
            rp.productName = pname == null ? "" : pname;
            rp.active = active;
            rp.expiresEpochMs = expMs;
            RenewablePackage existing = byKey.get(key);
            if (existing == null || rp.expiresEpochMs > existing.expiresEpochMs) {
                byKey.put(key, rp);
            }
        }
        if (!byKey.isEmpty()) {
            List<RenewablePackage> list = new ArrayList<>(byKey.values());
            list.sort((a, b) -> {
                if (a.active != b.active) return a.active ? -1 : 1;
                return a.active
                        ? Long.compare(a.expiresEpochMs, b.expiresEpochMs)
                        : Long.compare(b.expiresEpochMs, a.expiresEpochMs);
            });
            s.renewables = Collections.unmodifiableList(list);
        }
        s.fetchedAt = nowMs;
        return s;
    }

    void forget(String name) {
        if (name == null) return;
        String key = name.toLowerCase(Locale.ROOT);
        players.remove(key);
        synchronized (pendingJoins) {
            pendingJoins.remove(key);
        }
    }

    void clear() {
        // A reload: an answer to a request sent before it (with the old period or target) must
        // not become the first look after it, so only requests from here on count.
        synchronized (goalRequests) {
            goalApplied = goalRequests.get() + 1;
        }
        synchronized (pendingJoins) {
            pendingJoins.clear();
            joinFlushScheduled = false;
        }
        players.clear();
        goal = null;
        top = Collections.emptyList();
        recent = Collections.emptyList();
        serverFetchedAt = 0;
        forbiddenUntilMs = 0L;
        loggedForbidden = false;
        rateLimitedUntilMs = 0L;
        goalFetchFailures = 0;
    }

    // Accessors - pure reads, safe on the main thread

    Goal goal() { return goal; }
    List<Customer> top() { return top; }
    List<Payment> recent() { return recent; }

    PlayerStats player(String name) {
        return name == null ? null : players.get(name.toLowerCase(Locale.ROOT));
    }

    void cachePlayer(String name, PlayerStats stats) {
        if (name != null && stats != null) {
            if (stats.formattedSpent == null) {
                stats.formattedSpent = money(stats.spent);
            }
            putPlayerBounded(name.toLowerCase(Locale.ROOT), stats);
        }
    }

    boolean enabled() {
        return core.config().getBoolean("placeholders.enabled", true);
    }

    // Formatting

    // Money for DISPLAY only. /server/* sends f64, deliberately not the decimal strings
    // the charging endpoints use - never round-trip these back into a payment.
    String money(double v) {
        return cfg("currency-prefix", "") + String.format(Locale.ROOT, "%,.2f", v);
    }

    String loading() { return cfg("loading", "..."); }
    String none() { return cfg("none", "-"); }

    // Text progress bar for the goal, e.g. "&a||||||&7....." at 55%.
    String bar(double percent) {
        int len = Math.max(1, cfgInt("goal.bar-length", 20));
        String full = cfg("goal.bar-char", "|");
        // Defaults to the same glyph, so color alone separates the halves. Set it to a
        // different character when the bar is shown somewhere color codes do not render
        // (a console, a plain-text export) - otherwise the bar reads as 100%% everywhere.
        String empty = cfg("goal.bar-char-empty", full);
        int filled = (int) Math.round(Math.max(0, Math.min(100, percent)) / 100.0 * len);
        StringBuilder sb = new StringBuilder(cfg("goal.bar-full-color", "&a"));
        for (int i = 0; i < filled; i++) sb.append(full);
        sb.append(cfg("goal.bar-empty-color", "&7"));
        for (int i = filled; i < len; i++) sb.append(empty);
        return Chat.color(sb.toString());
    }

    private String cfg(String key, String def) {
        String v = core.config().getString("placeholders." + key, def);
        return v == null ? def : v;
    }

    private int cfgInt(String key, int def) {
        return core.config().getInt("placeholders." + key, def);
    }

    // Helpers

    // GET + parse, returning null on any failure. Failures here are deliberately quiet
    // (FINE): stats are cosmetic, and the delivery loop already reports real outages
    // loudly - a broken scoreboard must not double-log an outage every refresh.
    private JsonObject getJson(String path) {
        return getJson(path, false);
    }

    private JsonObject getJson(String path, boolean allowWhenForbidden) {
        if (!core.api.hasKey() || core.poller.isSuspended() || isRateLimited()) return null;
        if (!allowWhenForbidden && isForbidden()) return null;
        KantoPayApi.Response res = core.api.request("GET", path, null);
        if (res.code == 403) {
            recordForbidden();
            return null;
        }
        if (res.code == 429) {
            recordRateLimited(res.retryAfterMs);
            return null;
        }
        if (res.code != 200) {
            core.log().fine("Stats fetch " + path + " -> HTTP " + res.code);
            return null;
        }
        if (allowWhenForbidden) {
            forbiddenUntilMs = 0L;
            loggedForbidden = false;
        }
        try {
            return core.gson().fromJson(res.body, JsonObject.class);
        } catch (Exception e) {
            core.log().fine("Stats parse failed for " + path + ": " + e.getMessage());
            return null;
        }
    }

    private static JsonArray arr(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : new JsonArray();
    }

    static double optDouble(JsonObject o, String key, double def) {
        if (o != null && o.has(key) && o.get(key).isJsonPrimitive()
                && o.get(key).getAsJsonPrimitive().isNumber()) {
            try {
                return o.get(key).getAsDouble();
            } catch (Exception ignored) {
                return def;
            }
        }
        return def;
    }

    // Snapshots

    static final class Goal {
        double revenue;
        int orders;
        Double target;      // null when no usable target was configured
        Double progress;    // null likewise; capped at 100 by the API
        String period = "";
        String currency = "";
        String formattedRevenue;
        String formattedTarget;
        String formattedRemaining;
        String formattedProgress;
        String formattedBar;
    }

    static final class Customer {
        String player = "";
        int orders;
        double spent;
        String formattedSpent;
    }

    static final class Payment {
        String player = "";
        String product = "";
        double amount;
        String method = "";
        String paidAt = "";
        String formattedAmount;
    }

    static final class RenewablePackage {
        String productId = "";
        String productName = "";
        boolean active;
        long expiresEpochMs;
    }

    static final class PlayerStats {
        boolean found;
        int orders;
        double spent;
        String formattedSpent;
        String firstPaidAt = "";
        String lastPaidAt = "";
        final Map<String, String> ownedProduct = new HashMap<>();   // cumulative_group -> product
        final Map<String, Integer> ownedOrder = new HashMap<>();    // cumulative_group -> rank_order
        final Map<String, Double> creditByGroup = new HashMap<>();  // cumulative_group -> cumulative paid credit
        List<RenewablePackage> renewables = Collections.emptyList();
        long fetchedAt;
    }
}
