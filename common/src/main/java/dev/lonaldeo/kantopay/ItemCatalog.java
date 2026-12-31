package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Consumer;

/**
 * The server's item catalog: {@code items.json} in the plugin folder.
 *
 * Local on purpose, for now. The KantoPay API has no write endpoint for items yet
 * (the plugin only ever READS /products/catalog and /menus), so an operator can build
 * the catalog today and it uploads unchanged when the API gains the endpoints - the file
 * is a JSON array of exactly the objects that API will take. See ItemDefinition.
 *
 * Ordinary LinkedHashMap under one lock: a catalog is edited by a human typing commands,
 * so it is tens of entries and a handful of writes an hour, not a hot path.
 */
public final class ItemCatalog {

    /** ISO-8601 UTC, the same shape the API uses for created_at/updated_at. */
    private static final String ISO = "yyyy-MM-dd'T'HH:mm:ss'Z'";
    static final int MAX_REMOTE_DATA_BYTES = 65536;

    private final KantoPayCore core;
    private final Object ioLock = new Object();
    private final Map<String, ItemDefinition> items = new LinkedHashMap<>();
    private File file;

    ItemCatalog(KantoPayCore core) {
        this.core = core;
    }

    // Load / save

    public synchronized void load() {
        String name = core.config().getString("items.file", "items.json");
        if (name == null || name.trim().isEmpty()) name = "items.json";
        file = new File(core.platform.dataFolder(), new File(name.trim()).getName());
        items.clear();
        if (!file.exists()) return;
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            JsonElement root = new JsonParser().parse(r);
            JsonArray arr = root != null && root.isJsonArray() ? root.getAsJsonArray()
                    : root != null && root.isJsonObject() && root.getAsJsonObject().has("items")
                    ? root.getAsJsonObject().getAsJsonArray("items") : null;
            if (arr == null) {
                core.log().warning("items.json is not a JSON array; ignoring it. Nothing was overwritten.");
                return;
            }
            for (JsonElement e : arr) {
                if (e == null || !e.isJsonObject()) continue;
                ItemDefinition d = ItemDefinition.parse(e.getAsJsonObject());
                if (d != null) items.put(d.id.toLowerCase(Locale.ROOT), d);
            }
            core.log().info("Item catalog: " + items.size() + " item(s) from " + file.getName() + ".");
        } catch (Exception ex) {
            // Never start with a half-read catalog: an empty one is obvious, a partial one
            // silently breaks deliveries.
            items.clear();
            core.log().warning("Could not read " + file.getName() + " (" + ex + "). The catalog is empty "
                    + "until this is fixed; the file was NOT overwritten.");
            file = null;
        }
    }

    private void save() {
        final File target;
        final String json;
        synchronized (this) {
            if (file == null) return;
            target = file;
            JsonArray arr = new JsonArray();
            for (ItemDefinition d : items.values()) arr.add(d.toJson());
            json = core.gson().toJson(arr);
        }
        if (core.platform.isEnabled()) {
            core.platform.async(() -> writeSnapshot(target, json));
        } else {
            writeSnapshot(target, json);
        }
    }

    private void writeSnapshot(File target, String json) {
        synchronized (ioLock) {
            File tmp = null;
            try {
                File dir = target.getParentFile();
                if (dir != null && !dir.exists()) dir.mkdirs();
                tmp = new File(target.getAbsolutePath() + ".tmp");
                try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                    w.write(json);
                }
                try {
                    java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ex) {
                if (tmp != null) {
                    try {
                        java.nio.file.Files.deleteIfExists(tmp.toPath());
                    } catch (Exception ignored) {
                    }
                }
                core.log().severe("Could not save the item catalog: " + ex);
            }
        }
    }

    // CRUD

    public synchronized ItemDefinition get(String id) {
        return id == null ? null : items.get(id.toLowerCase(Locale.ROOT));
    }

    public synchronized Collection<ItemDefinition> all() {
        return new ArrayList<>(items.values());
    }

    public synchronized int size() {
        return items.size();
    }

    /** Adds or replaces. Returns the previous definition, or null if this is new. */
    public synchronized ItemDefinition put(ItemDefinition d, String actor) {
        ItemDefinition prev = items.get(d.id.toLowerCase(Locale.ROOT));
        String now = stamp();
        if (prev == null) {
            d.createdBy = actor;
            d.createdAt = now;
        } else {
            d.createdBy = prev.createdBy;
            d.createdAt = prev.createdAt;
            d.updatedBy = actor;
            d.updatedAt = now;
        }
        items.put(d.id.toLowerCase(Locale.ROOT), d);
        save();
        pushAsync(d);
        return prev;
    }

    public synchronized ItemDefinition remove(String id) {
        ItemDefinition gone = items.remove(id == null ? "" : id.toLowerCase(Locale.ROOT));
        if (gone != null) save();
        return gone;
    }

    // Server catalog sync (/items)

    /** Pushes one item definition to {@code PUT /items/{id}} asynchronously (live keys only). */
    public void pushAsync(ItemDefinition def) {
        if (def == null || def.id == null || core.testMode
                || !core.api.hasKey() || !core.platform.isEnabled()) {
            return;
        }
        core.platform.async(() -> {
            String err = pushSync(def);
            if (err != null && core.debug()) {
                core.log().fine("Remote item sync failed for '" + def.id + "': " + err);
            }
        });
    }

    private String pushSync(ItemDefinition def) {
        JsonObject json = def.toJson();
        if (def.data != null && def.data.length() > MAX_REMOTE_DATA_BYTES) {
            core.log().warning("Item '" + def.id + "' serialized NBT exceeds " + MAX_REMOTE_DATA_BYTES
                    + " chars (" + def.data.length() + "); syncing plain fields without exact data blob.");
            json.remove("data");
        }
        KantoPayApi.Response res = core.api.request("PUT", "/items/" + KantoPayApi.enc(def.id), json.toString());
        if (res.code == 200 || res.code == 201) return null;
        return KantoPayApi.statusText(res);
    }

    /** Deletes one item remotely via {@code DELETE /items/{id}}, surfacing 409 product-in-use conflicts. */
    public void deleteRemoteAsync(String id, Consumer<String> feedback) {
        if (id == null || id.isEmpty() || core.testMode || !core.api.hasKey() || !core.platform.isEnabled()) {
            return;
        }
        core.platform.async(() -> {
            KantoPayApi.Response res = core.api.request("DELETE", "/items/" + KantoPayApi.enc(id), null);
            if (res.code == 200 || res.code == 204 || res.code == 404) {
                return;
            }
            String msg;
            if (res.code == 409) {
                msg = formatConflictMessage(id, res.body);
            } else {
                msg = Chat.fmt(core.text("item-remote-delete-failed",
                                "&eRemoved locally, but could not remove &f{id}&e from the website: {reason}"),
                        "{id}", id, "{reason}", KantoPayApi.statusText(res));
            }
            if (feedback != null) {
                final String finalMsg = msg;
                core.platform.sync(() -> feedback.accept(finalMsg));
            }
        });
    }

    private String formatConflictMessage(String id, String body) {
        try {
            JsonObject o = core.gson().fromJson(body, JsonObject.class);
            if (o != null) {
                List<String> names = new ArrayList<>();
                if (o.has("products") && o.get("products").isJsonArray()) {
                    for (JsonElement el : o.getAsJsonArray("products")) {
                        if (el.isJsonPrimitive()) names.add(el.getAsString());
                        else if (el.isJsonObject()) {
                            String n = KantoPayApi.optString(el.getAsJsonObject(), "name", null);
                            if (n != null) names.add(n);
                        }
                    }
                }
                if (!names.isEmpty()) {
                    return Chat.fmt(core.text("item-remote-in-use",
                                    "&eRemoved &f{id}&e locally, but it is still used by website product(s): &f{products}&e."),
                            "{id}", id, "{products}", String.join(", ", names));
                }
                String m = KantoPayApi.optString(o, "message", null);
                if (m != null && !m.isEmpty()) {
                    return "&e" + Chat.sanitize(m);
                }
            }
        } catch (Exception ignored) {
        }
        return Chat.fmt(core.text("item-remote-delete-failed",
                        "&eRemoved locally, but could not remove &f{id}&e from the website: {reason}"),
                "{id}", id, "{reason}", "in use by a product");
    }

    /** Pulls items from {@code GET /items?include_data=true} into the local catalog. */
    public void pullFromServer(Consumer<String> feedback) {
        core.platform.async(() -> {
            int[] counts = pullSync();
            String msg = counts == null
                    ? core.text("item-pull-failed", "&cCould not pull items from the website.")
                    : Chat.fmt(core.text("item-pull-ok",
                                    "&aPulled item catalog: &f{added} &aadded, &f{updated} &aupdated &7({total} total)."),
                            "{added}", String.valueOf(counts[0]),
                            "{updated}", String.valueOf(counts[1]),
                            "{total}", String.valueOf(size()));
            if (feedback != null) core.platform.sync(() -> feedback.accept(msg));
        });
    }

    /** Pushes local items to the website, then pulls remote items into local {@code items.json}. */
    public void syncWithServer(Consumer<String> feedback) {
        core.platform.async(() -> {
            if (core.testMode) {
                String msg = core.text("item-sync-test-mode", "&cItem sync requires a live API key.");
                if (feedback != null) core.platform.sync(() -> feedback.accept(msg));
                return;
            }
            Collection<ItemDefinition> snapshot = all();
            int pushed = 0;
            int pushErrs = 0;
            for (ItemDefinition d : snapshot) {
                if (pushSync(d) == null) pushed++;
                else pushErrs++;
            }
            int[] pulled = pullSync();
            final String msg;
            if (pulled == null) {
                msg = Chat.fmt(core.text("item-sync-partial",
                                "&ePushed &f{pushed} &eitem(s) ({errors} error(s)), but pulling from the website failed."),
                        "{pushed}", String.valueOf(pushed), "{errors}", String.valueOf(pushErrs));
            } else {
                msg = Chat.fmt(core.text("item-sync-ok",
                                "&aSynced item catalog: &f{pushed} &apushed ({errors} error(s)), &f{added} &aadded, &f{updated} &aupdated."),
                        "{pushed}", String.valueOf(pushed),
                        "{errors}", String.valueOf(pushErrs),
                        "{added}", String.valueOf(pulled[0]),
                        "{updated}", String.valueOf(pulled[1]));
            }
            if (feedback != null) core.platform.sync(() -> feedback.accept(msg));
        });
    }

    private int[] pullSync() {
        if (!core.api.hasKey()) return null;
        KantoPayApi.Response res = core.api.request("GET", "/items?include_data=true", null);
        if (res.code != 200) return null;
        try {
            JsonElement root = new JsonParser().parse(res.body);
            JsonArray arr = root != null && root.isJsonObject() && root.getAsJsonObject().has("items")
                    ? root.getAsJsonObject().getAsJsonArray("items")
                    : (root != null && root.isJsonArray() ? root.getAsJsonArray() : null);
            if (arr == null) return null;
            int added = 0;
            int updated = 0;
            final File target;
            final String jsonToSave;
            synchronized (this) {
                for (JsonElement el : arr) {
                    if (el == null || !el.isJsonObject()) continue;
                    ItemDefinition remote = ItemDefinition.parse(el.getAsJsonObject());
                    if (remote == null) continue;
                    String key = remote.id.toLowerCase(Locale.ROOT);
                    ItemDefinition existing = items.get(key);
                    if (existing == null) {
                        items.put(key, remote);
                        added++;
                    } else if (!existing.toJson().equals(remote.toJson())) {
                        items.put(key, remote);
                        updated++;
                    }
                }
                if ((added > 0 || updated > 0) && file != null) {
                    target = file;
                    JsonArray out = new JsonArray();
                    for (ItemDefinition d : items.values()) out.add(d.toJson());
                    jsonToSave = core.gson().toJson(out);
                } else {
                    target = null;
                    jsonToSave = null;
                }
            }
            if (target != null && jsonToSave != null) {
                writeSnapshot(target, jsonToSave);
            }
            return new int[]{added, updated};
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Flattens a kit to the concrete item ids it delivers. Kits may nest; a cycle or a
     * missing id is reported by the caller rather than throwing, because it is a data
     * problem an operator can fix, not a bug.
     *
     * @param missing collects ids that do not exist (may be null)
     */
    public synchronized List<String> resolve(String id, Set<String> missing) {
        List<String> out = new ArrayList<>();
        expand(id, out, new LinkedHashSet<String>(), missing, 0);
        return out;
    }

    private void expand(String id, List<String> out, Set<String> seen, Set<String> missing, int depth) {
        if (id == null || depth > 8) return;             // depth: a kit of kits of kits is a mistake
        String key = id.toLowerCase(Locale.ROOT);
        if (!seen.add(key)) return;                       // cycle: kit A contains kit B contains A
        ItemDefinition d = items.get(key);
        if (d == null) {
            if (missing != null) missing.add(id);
            return;
        }
        if (!d.isKit()) {
            out.add(d.id);
            return;
        }
        for (String child : d.kit) expand(child, out, seen, missing, depth + 1);
    }

    /**
     * Why a "kantopay item give" command cannot hand anything over, or null when it can (or is
     * not an item give). Asked before dispatch: the give command itself can only print its
     * complaint to the console, which the delivery loop never reads.
     */
    String giveProblem(String command) {
        if (!CommandSafety.isItemGive(command)) return null;
        String[] w = CommandSafety.stripSlashes(command).split("\\s+");
        if (w.length < 5) return "\"kantopay item give\" needs an item id and a player";
        if (resolve(w[3], null).isEmpty()) {
            return "no item \"" + w[3] + "\" in this server's item catalog (items.json)";
        }
        return null;
    }

    /** Every kit that names this id, so a delete can warn instead of breaking them. */
    public synchronized List<String> kitsContaining(String id) {
        List<String> out = new ArrayList<>();
        if (id == null) return out;
        for (ItemDefinition d : items.values()) {
            if (!d.isKit()) continue;
            for (String child : d.kit) {
                if (id.equalsIgnoreCase(child)) {
                    out.add(d.id);
                    break;
                }
            }
        }
        return out;
    }

    static String stamp() {
        SimpleDateFormat f = new SimpleDateFormat(ISO, Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }
}
