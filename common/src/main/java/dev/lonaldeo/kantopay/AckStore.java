package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persists dispatched delivery IDs and pending acknowledgments for exactly-once delivery.
 */
final class AckStore {

    /*
     * pendingAcks holds every delivery id we have already dispatched but not yet had
     * confirmed by the server. Membership means two things at once:
     *   (1) "do not re-dispatch this id" - the keystone dedupe guard, checked on the
     *       main thread right before dispatch, so an overlapping scheduled/join poll
     *       can never run the same command twice; and
     *   (2) "this id still needs acknowledging" - flush() retries it until 200.
     * Persisted to disk so a crash/restart between dispatch and ack does not re-run a
     * paid reward.
     */
    private final Map<String, Result> pendingAcks = new ConcurrentHashMap<>();
    private final Set<String> ackRejectLogged = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean flushing = new AtomicBoolean(false);
    private final AtomicBoolean flushAgain = new AtomicBoolean(false);

    /*
     * Recently delivered ids, retained after their ack is confirmed and they leave
     * pendingAcks. This closes the race where a /rewards/pending GET issued before the
     * ack committed server-side returns an already-run id (common when the join poll
     * overlaps the scheduled poll): without this set the id would be in neither map and
     * would be dispatched twice. Bounded LRU - the server commits "delivered" within
     * seconds, so a few thousand recent ids far exceeds the overlap window.
     * NOTE: only delivered ids go here. Failed-acked ids are intentionally not retained,
     * so the server's retry (which may reuse the id) can re-dispatch.
     */
    private static final int RECENT_DELIVERED_CAP = 5000;
    private static final int PERSISTED_DELIVERED_CAP = 500;
    private static final int QUARANTINE_CAP = 1000;
    static final int MAX_BATCH = 50;

    private final Set<String> deliveredIds = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > RECENT_DELIVERED_CAP;
                }
            }));

    // Poison-pill IDs rejected permanently by 4xx validation (invalid_status/unknown/malformed).
    // Preserved across reloads/restarts so a single broken row never blocks the queue or re-runs.
    private final Set<String> quarantinedIds = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<String, Boolean>(32, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > QUARANTINE_CAP;
                }
            }));

    private final KantoPayCore core;
    private final Object ioLock = new Object();
    private volatile boolean dirty = false;
    private volatile File stateFile;

    interface Sender {
        KantoPayApi.Response send(String jsonBody);
    }

    AckStore(KantoPayCore core) {
        this.core = core;
    }

    boolean isEmpty() {
        return pendingAcks.isEmpty();
    }

    int size() {
        return pendingAcks.size();
    }

    int quarantinedSize() {
        return quarantinedIds.size();
    }

    // True if this id was already dispatched (awaiting ack), recently delivered, or quarantined.
    // Checked on the main thread immediately before dispatch - the dedupe keystone.
    boolean alreadyHandled(String id) {
        return pendingAcks.containsKey(id) || deliveredIds.contains(id) || quarantinedIds.contains(id);
    }

    // Records a dispatched delivery into the pending-ack set. The audit trail is written
    // by AuditLog, from the poller, for this same event - see DeliveryPoller.audit().
    // The caller persists once after the batch (save()); doing it per dispatch would be
    // O(n^2) file rewrites and stall the tick on a large backlog. The remaining window -
    // a JVM hard-crash between a dispatch and the post-loop save - is sub-millisecond
    // and at worst re-delivers one batch.
    void record(Result r) {
        pendingAcks.put(r.id, r);
        dirty = true;
    }

    // Acknowledgment (with retry)

    void flush() {
        flushWithSender(jsonBody -> {
            HttpURLConnection conn = null;
            try {
                byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn = core.api.open("/rewards/acknowledge", "POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bodyBytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                }
                int code = conn.getResponseCode();
                boolean ok = code >= 200 && code < 300;
                String body = (code == 204 || code == 205 || code == 304)
                        ? ""
                        : KantoPayApi.readStream(conn, ok ? conn.getInputStream() : conn.getErrorStream());
                return new KantoPayApi.Response(code, body, KantoPayApi.reqId(conn));
            } catch (Exception e) {
                return new KantoPayApi.Response(-1, e.getMessage(), "", e);
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    void flushWithSender(Sender sender) {
        if (pendingAcks.isEmpty()) return;
        // Single in-flight flush at a time - if a new flush is requested mid-flight, re-run once.
        if (!flushing.compareAndSet(false, true)) {
            flushAgain.set(true);
            return;
        }
        try {
            do {
                flushAgain.set(false);
                List<Result> all = new ArrayList<>(pendingAcks.values());
                for (int i = 0; i < all.size(); i += MAX_BATCH) {
                    List<Result> chunk = all.subList(i, Math.min(all.size(), i + MAX_BATCH));
                    if (!flushChunk(chunk, sender)) {
                        flushAgain.set(false);
                        break;
                    }
                }
            } while (flushAgain.get() && !pendingAcks.isEmpty());
        } finally {
            flushing.set(false);
        }
    }

    private boolean flushChunk(List<Result> chunk, Sender sender) {
        if (chunk.isEmpty()) return true;
        JsonObject payload = new JsonObject();
        JsonArray arr = new JsonArray();
        for (Result r : chunk) {
            JsonObject o = new JsonObject();
            o.addProperty("id", r.id);
            o.addProperty("status", r.delivered ? "delivered" : "failed");
            if (!r.delivered && r.error != null) {
                o.addProperty("error", r.error);
            }
            if (r.playerOnline != null) {
                o.addProperty("player_online", r.playerOnline);
            }
            arr.add(o);
        }
        payload.add("results", arr);

        KantoPayApi.Response res = sender.send(payload.toString());
        if (res.code == -1) {
            core.log().warning("Acknowledge attempt failed (" + res.body + "); will retry "
                    + pendingAcks.size() + " delivery(s) next poll.");
            return false;
        }
        if (res.code == 200) {
            Map<String, String> outcomes = parseOutcomes(res.body);
            for (Result r : chunk) {
                String outcome = outcomes.get(r.id);
                if (isPermanentOutcomeFailure(outcome)) {
                    quarantinedIds.add(r.id);
                    pendingAcks.remove(r.id);
                    ackRejectLogged.remove(r.id);
                    core.log().severe("Acknowledge outcome '" + outcome + "' for delivery " + r.id
                            + " - quarantined so it will not re-execute or block future acks.");
                } else {
                    // Add to deliveredIds before removing from pendingAcks so there is no
                    // instant where a main-thread poll sees the id in neither set.
                    if (r.delivered) {
                        deliveredIds.add(r.id);
                    }
                    pendingAcks.remove(r.id);
                    ackRejectLogged.remove(r.id);
                }
            }
            dirty = true;
            save();
            if (core.debug()) {
                core.log().info("Acknowledged " + chunk.size() + " delivery(s): " + res.body);
            }
            return true;
        }
        if (res.code == 413) {
            if (chunk.size() > 1) {
                int mid = chunk.size() / 2;
                boolean leftOk = flushChunk(chunk.subList(0, mid), sender);
                boolean rightOk = flushChunk(chunk.subList(mid, chunk.size()), sender);
                return leftOk && rightOk;
            }
            core.log().warning("Acknowledge payload too large (HTTP 413" + res.requestId
                    + ") for single delivery " + chunk.get(0).id + "; keeping queued for retry.");
            return false;
        }
        if (res.code == 400 || res.code == 422) {
            // Bisect so one poison-pill row does not wedge valid acks in the same chunk.
            if (chunk.size() > 1) {
                int mid = chunk.size() / 2;
                boolean leftOk = flushChunk(chunk.subList(0, mid), sender);
                boolean rightOk = flushChunk(chunk.subList(mid, chunk.size()), sender);
                return leftOk && rightOk;
            }
            Result r = chunk.get(0);
            quarantinedIds.add(r.id);
            pendingAcks.remove(r.id);
            dirty = true;
            save();
            if (ackRejectLogged.size() > 500) {
                ackRejectLogged.clear();
            }
            if (ackRejectLogged.add(r.id)) {
                core.log().severe("Acknowledge rejected (HTTP " + res.code + res.requestId
                        + ") for delivery " + r.id
                        + " - quarantined and will NOT re-execute; review in dashboard. Body: " + res.body);
            }
            return true;
        }
        // 401 / 403 / 404 / 408 / 429 / 5xx / transient: keep the ids and retry on the next poll cycle.
        core.log().warning("Acknowledge failed (HTTP " + res.code + res.requestId
                + "); will retry " + chunk.size() + " delivery(s) next poll. Body: " + res.body);
        return false;
    }

    private Map<String, String> parseOutcomes(String body) {
        Map<String, String> out = new LinkedHashMap<>();
        if (body == null || body.isEmpty()) return out;
        try {
            JsonObject obj = core.gson().fromJson(body, JsonObject.class);
            if (obj == null || !obj.has("results") || !obj.get("results").isJsonArray()) return out;
            for (JsonElement el : obj.getAsJsonArray("results")) {
                if (!el.isJsonObject()) continue;
                JsonObject row = el.getAsJsonObject();
                String id = KantoPayApi.optString(row, "id", null);
                String outcome = KantoPayApi.optString(row, "outcome", null);
                if (id != null && outcome != null) {
                    out.put(id, outcome);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean isPermanentOutcomeFailure(String outcome) {
        return "invalid_status".equals(outcome)
                || "unknown".equals(outcome)
                || "not_found".equals(outcome)
                || "rejected".equals(outcome);
    }

    // Persistence of executed-but-unacked deliveries

    void load() {
        synchronized (ioLock) {
            File target = new File(core.platform.dataFolder(), "pending-acks.json");
            synchronized (this) {
                stateFile = target;
            }
            if (!target.exists()) return;
            try (Reader r = new InputStreamReader(new FileInputStream(target), StandardCharsets.UTF_8)) {
                JsonObject root = core.gson().fromJson(r, JsonObject.class);
                if (root == null) return;
                synchronized (this) {
                    for (Map.Entry<String, JsonElement> e : root.entrySet()) {
                        if ("_quarantined".equals(e.getKey()) && e.getValue().isJsonArray()) {
                            for (JsonElement q : e.getValue().getAsJsonArray()) {
                                if (q.isJsonPrimitive()) quarantinedIds.add(q.getAsString());
                            }
                            continue;
                        }
                        if ("_delivered".equals(e.getKey()) && e.getValue().isJsonArray()) {
                            for (JsonElement d : e.getValue().getAsJsonArray()) {
                                if (d.isJsonPrimitive()) deliveredIds.add(d.getAsString());
                            }
                            continue;
                        }
                        if (!e.getValue().isJsonObject()) continue;
                        JsonObject o = e.getValue().getAsJsonObject();
                        boolean delivered = !o.has("status")
                                || "delivered".equals(KantoPayApi.optString(o, "status", "delivered"));
                        String error = KantoPayApi.optString(o, "error", null);
                        pendingAcks.put(e.getKey(), new Result(e.getKey(), delivered, error));
                    }
                    dirty = false;
                }
            } catch (Exception ex) {
                core.log().warning("Could not load pending-acks state (" + ex.getMessage() + "); continuing. "
                        + "Server-side id-idempotency still prevents double-acknowledgment.");
            }
        }
    }

    void save() {
        if (!dirty) return;
        final File target;
        final String json;
        synchronized (this) {
            if (!dirty) return;
            if (stateFile == null) {
                File folder = core.platform.dataFolder();
                if (folder == null) return;
                stateFile = new File(folder, "pending-acks.json");
            }
            target = stateFile;
            JsonObject root = new JsonObject();
            for (Result r : pendingAcks.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("status", r.delivered ? "delivered" : "failed");
                if (r.error != null) {
                    o.addProperty("error", r.error);
                }
                root.add(r.id, o);
            }
            synchronized (quarantinedIds) {
                if (!quarantinedIds.isEmpty()) {
                    JsonArray q = new JsonArray();
                    for (String id : quarantinedIds) q.add(id);
                    root.add("_quarantined", q);
                }
            }
            synchronized (deliveredIds) {
                if (!deliveredIds.isEmpty()) {
                    List<String> list = new ArrayList<>(deliveredIds);
                    int start = Math.max(0, list.size() - PERSISTED_DELIVERED_CAP);
                    JsonArray d = new JsonArray();
                    for (int i = start; i < list.size(); i++) d.add(list.get(i));
                    root.add("_delivered", d);
                }
            }
            json = root.toString();
            dirty = false;
        }
        synchronized (ioLock) {
            try {
                File dir = target.getParentFile();
                if (dir != null && !dir.exists()) {
                    dir.mkdirs();
                }
                File tmp = new File(dir, target.getName() + ".tmp");
                try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                    w.write(json);
                }
                try {
                    java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException atomicUnsupported) {
                    java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ex) {
                dirty = true;
                core.log().warning("Could not persist pending-acks state: " + ex.getMessage());
            }
        }
    }

    /** The outcome of one dispatch, as it will be reported to /rewards/acknowledge. */
    static final class Result {
        final String id;
        final boolean delivered;
        final String error;
        final Boolean playerOnline;

        Result(String id, boolean delivered, String error) {
            this(id, delivered, error, null);
        }

        Result(String id, boolean delivered, String error, Boolean playerOnline) {
            this.id = id;
            this.delivered = delivered;
            this.error = error;
            this.playerOnline = playerOnline;
        }
    }
}
