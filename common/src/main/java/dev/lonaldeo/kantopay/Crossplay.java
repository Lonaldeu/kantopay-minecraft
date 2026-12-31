package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reports Floodgate setup and joined Bedrock player names to the API for checkout matching.
 * Best-effort only; failures are logged at debug level.
 */
final class Crossplay {

    // Floodgate's own default, used when nothing else names one. A Java name can only hold
    // letters, digits and underscores, so a leading '.' is always a rewritten Bedrock name.
    private static final String DEFAULT_PREFIX = ".";
    // Joins coalesce into one call. A full server restarting its player base sends a few
    // calls instead of one per player, against an API that allows 120 requests a minute.
    private static final long FLUSH_DELAY_TICKS = 20L * 3;
    private static final int MAX_PER_CALL = 100;   // the endpoint's limit

    private final KantoPayCore core;

    // name -> the object to report for them. A map, so a player who joins twice while a
    // batch waits is reported once, with their latest name spelling.
    private final Map<String, JsonObject> queue = new LinkedHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger epoch = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile Platform.Task flushTask;
    private boolean flushScheduled;

    // Last accepted Floodgate report; re-sent on the next join batch if reporting fails or Floodgate loads late.
    private volatile String reported;
    private volatile long rateLimitedUntilMs = 0L;

    Crossplay(KantoPayCore core) {
        this.core = core;
    }

    // Configuration

    /** False turns both calls off entirely (bedrock-detection: off). */
    boolean enabled() {
        // A bare `off` in YAML 1.1 is the boolean false, so getString hands back "false": all
        // three spellings mean off, or "bedrock-detection: off" as the file suggests did nothing.
        String v = core.config().getString("bedrock-detection", "auto").trim().toLowerCase(Locale.ROOT);
        return !(v.equals("off") || v.equals("false") || v.equals("no"));
    }

    // The seller's override always wins: they know their proxy's setting even when the
    // Floodgate that applies it runs somewhere this plugin cannot see.
    private String override() {
        return core.config().getString("floodgate-prefix", "");
    }

    // Whether a Floodgate is known to apply to this server at all. An override counts:
    // the seller only sets one because their network has Floodgate in front of it.
    private boolean floodgateKnown() {
        return !override().isEmpty() || Floodgate.installed();
    }

    // The prefix to test a name against. Never empty, so rule 3 below always has something
    // to match - an empty Floodgate prefix leaves the default, which no Java name can have.
    private String prefix() {
        if (!override().isEmpty()) return override();
        String p = Floodgate.prefix();
        return p == null || p.isEmpty() ? DEFAULT_PREFIX : p;
    }

    /** The active Floodgate prefix when Floodgate or an override is known, else {@code ""}. */
    String effectivePrefix() {
        if (!enabled() || !floodgateKnown()) return "";
        return prefix();
    }

    // Deciding the edition

    /*
     * Three rules, cheapest-and-surest first. They can only ever ADD a Bedrock player:
     * no Java player has a zero UUID or a name starting with the prefix, so a later rule
     * saying yes after Floodgate said no is a Bedrock player Floodgate could not see -
     * which is exactly the proxy case below.
     */
    boolean isBedrock(String name, String uuid) {
        if (!enabled()) return false;
        // Floodgate itself, when it is on this server.
        if (Floodgate.isBedrock(uuid)) return true;
        // The shape of the UUID: Floodgate's are zero in their top half. This is what
        //    catches a backend server with no Floodgate of its own sitting behind a proxy
        //    that has one - the usual network setup, and the case rule 1 cannot see.
        if (uuid != null && uuid.startsWith("00000000-0000-0000")) return true;
        // The name itself. Last, because it is the only rule a seller can misconfigure.
        return name != null && name.startsWith(prefix());
    }

    // Reporting

    // On enable: this server's Floodgate setup, then whoever is already online (a plugin
    // reload on a live server, or a proxy that never emptied). Called from an async task.
    void onEnable() {
        if (core.testMode) return;
        reportFloodgate();
        if (!enabled()) return;
        // Reading the online list happens on the game thread where there is one, like the
        // stats cache does; the batch it fills is sent from the flush task, off it again.
        core.platform.sync(() -> {
            for (String name : core.platform.onlinePlayerNames()) {
                enqueue(name, core.platform.playerUuid(name));
            }
            scheduleFlush();
        });
    }

    void onJoin(String name, String uuid) {
        if (core.testMode || !enabled()) return;
        enqueue(name, uuid);
        scheduleFlush();
    }

    // PUT /server/floodgate - what this server renames Bedrock players to, so the shop
    // configures its own Bedrock support and prefix instead of asking the seller to know
    // what "username-prefix" means.
    //
    // "installed": false is safe to send: the API never switches a shop's Bedrock support
    // off from it, because in a network Floodgate usually runs on the proxy alone and its
    // renamed players still reach every backend server behind it.
    void reportFloodgate() {
        if (core.testMode || !enabled()) return;
        String body = floodgateReport();
        if (send("PUT", "/server/floodgate", body)) reported = body;
    }

    private String floodgateReport() {
        return floodgateReport(floodgateKnown(), override().isEmpty() ? Floodgate.prefix() : override());
    }

    // The body of PUT /server/floodgate. "prefix" is left out when Floodgate will not say
    // what it is, which the API reads as Floodgate's default "."; a blank one is sent as it
    // is, and means this Floodgate renames nobody (username-prefix: "").
    static String floodgateReport(boolean known, String prefix) {
        JsonObject body = new JsonObject();
        body.addProperty("installed", known);
        if (known && prefix != null) body.addProperty("prefix", prefix);
        return body.toString();
    }

    private void enqueue(String name, String uuid) {
        if (name == null || name.isEmpty()) return;
        JsonObject p = new JsonObject();
        // The name this server uses, prefix and all - never the raw gamertag. The whole
        // point is the spelling a command can be run with.
        p.addProperty("name", name);
        p.addProperty("bedrock", isBedrock(name, uuid));
        if (uuid != null && !uuid.isEmpty()) p.addProperty("uuid", uuid);
        synchronized (queue) {
            queue.put(name.toLowerCase(Locale.ROOT), p);
        }
    }

    void stop() {
        epoch.incrementAndGet();
        Platform.Task t = flushTask;
        flushTask = null;
        if (t != null) t.cancel();
        synchronized (queue) {
            queue.clear();
            flushScheduled = false;
        }
    }

    private void scheduleFlush() {
        synchronized (queue) {
            if (flushScheduled) return;
            flushScheduled = true;
        }
        final int myEpoch = epoch.get();
        flushTask = core.platform.asyncLater(() -> flush(myEpoch), FLUSH_DELAY_TICKS);
    }

    // POST /server/players. Call it from an async task only.
    private void flush(int myEpoch) {
        if (core.testMode) return;
        List<JsonObject> batch;
        synchronized (queue) {
            flushScheduled = false;
            flushTask = null;
            if (queue.isEmpty()) return;
            batch = new ArrayList<>(queue.values());
            queue.clear();
        }
        if (myEpoch != epoch.get() || !core.platform.isEnabled()) return;
        if (!core.api.hasKey() || core.poller.isSuspended() || System.currentTimeMillis() < rateLimitedUntilMs) {
            return;
        }
        if (!floodgateReport().equals(reported)) reportFloodgate();
        for (int i = 0; i < batch.size(); i += MAX_PER_CALL) {
            if (!core.api.hasKey() || core.poller.isSuspended() || System.currentTimeMillis() < rateLimitedUntilMs) {
                break;
            }
            JsonArray players = new JsonArray();
            for (JsonObject p : batch.subList(i, Math.min(batch.size(), i + MAX_PER_CALL))) {
                players.add(p);
            }
            JsonObject body = new JsonObject();
            body.add("players", players);
            int code = sendWithCode("POST", "/server/players", body.toString());
            if (code == 401 || code == 403 || code == 429) {
                break;
            }
        }
    }

    // Deliberately quiet. A 404 from an older self-hosted KantoPay, a 500, an outage -
    // none of it is the seller's problem to fix, and none of it costs a delivery.
    //
    // True when the API gave an answer that asking again would not change. An outage, a
    // server error and a rate limit are the ones worth another try; a 404 is not.
    private boolean send(String method, String path, String body) {
        int code = sendWithCode(method, path, body);
        return code > 0 && code < 500 && code != 429;
    }

    private int sendWithCode(String method, String path, String body) {
        if (!core.api.hasKey() || core.poller.isSuspended()) return -1;
        long now = System.currentTimeMillis();
        if (now < rateLimitedUntilMs) return 429;
        KantoPayApi.Response res = core.api.request(method, path, body);
        if (res.code == 429) {
            rateLimitedUntilMs = now + Math.max(60_000L, res.retryAfterMs);
        }
        if (core.debug()) {
            core.log().info("Crossplay " + method + " " + path + " -> HTTP " + res.code
                    + " " + body + (res.body.isEmpty() ? "" : " " + res.body));
        }
        return res.code;
    }
}
