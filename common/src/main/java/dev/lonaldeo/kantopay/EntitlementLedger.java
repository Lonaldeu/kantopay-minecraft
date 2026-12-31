package dev.lonaldeo.kantopay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Opt-in wipe/season-reset entitlement ledger ({@code track-entitlements: true} in config.yml).
 * Records delivered permission/group grants, prunes them automatically on revocation/expiry,
 * and lets staff replay active entitlements via {@code /kantopay replay <player|all> [--dry-run]}.
 */
final class EntitlementLedger {

    private static final String FILE_NAME = "entitlement_ledger.json";
    private static final Type STORAGE_TYPE = new TypeToken<Map<String, List<Entry>>>() {}.getType();
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    static final class Entry {
        String player;
        String command;
        String product;
        String transaction;
        String rule;
        String recordedAt;
    }

    static final class CustomRule {
        final String grantPrefix;
        final String revokePrefix;

        CustomRule(String grantPrefix, String revokePrefix) {
            this.grantPrefix = grantPrefix;
            this.revokePrefix = revokePrefix;
        }
    }

    private final KantoPayCore core;
    private final Object ioLock = new Object();
    private final Map<String, List<Entry>> byPlayer = new LinkedHashMap<>();
    private volatile boolean dirty = false;
    private volatile boolean saveQueued = false;

    EntitlementLedger(KantoPayCore core) {
        this.core = core;
    }

    void load() {
        if (!enabled()) return;
        File folder = core.platform.dataFolder();
        if (folder == null) return;
        File file = new File(folder, FILE_NAME);
        if (!file.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Map<String, List<Entry>> loaded = PRETTY_GSON.fromJson(raw, STORAGE_TYPE);
            synchronized (this) {
                byPlayer.clear();
                if (loaded != null) {
                    for (Map.Entry<String, List<Entry>> e : loaded.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            byPlayer.put(e.getKey().toLowerCase(Locale.ROOT), new ArrayList<>(e.getValue()));
                        }
                    }
                }
                dirty = false;
            }
        } catch (Throwable t) {
            core.log().warning("Could not load " + FILE_NAME + ": " + t.getMessage());
        }
    }

    void save() {
        if (!dirty) return;
        final File folder = core.platform.dataFolder();
        if (folder == null) return;
        final String json;
        synchronized (this) {
            if (!dirty) return;
            if (!enabled() && byPlayer.isEmpty()) {
                dirty = false;
                return;
            }
            json = PRETTY_GSON.toJson(byPlayer, STORAGE_TYPE);
            dirty = false;
        }
        writeJson(folder, json);
    }

    private void scheduleSave() {
        dirty = true;
        if (!core.platform.isEnabled()) {
            save();
            return;
        }
        synchronized (this) {
            if (saveQueued) return;
            saveQueued = true;
        }
        core.platform.async(() -> {
            synchronized (EntitlementLedger.this) {
                saveQueued = false;
            }
            save();
        });
    }

    private void writeJson(File folder, String json) {
        synchronized (ioLock) {
            Path tmp = null;
            try {
                if (!folder.isDirectory()) Files.createDirectories(folder.toPath());
                Path target = folder.toPath().resolve(FILE_NAME);
                tmp = folder.toPath().resolve(FILE_NAME + ".tmp");
                Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable t) {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (Throwable ignored) {
                    }
                }
                dirty = true;
                core.log().warning("Could not save " + FILE_NAME + ": " + t.getMessage());
            }
        }
    }

    boolean enabled() {
        return core.platform.config().getBoolean("track-entitlements", false);
    }

    synchronized void recordGrant(String player, String rawCmd, String product, String transaction) {
        if (!enabled() || player == null || player.isEmpty() || rawCmd == null || rawCmd.trim().isEmpty()) return;
        String rule = detectGrantRule(rawCmd, customRules());
        if (rule == null) return;

        String key = player.toLowerCase(Locale.ROOT);
        List<Entry> list = byPlayer.computeIfAbsent(key, k -> new ArrayList<>());
        String canonical = normalizeCommand(rawCmd);
        for (Entry existing : list) {
            if (normalizeCommand(existing.command).equalsIgnoreCase(canonical)) {
                existing.command = rawCmd.trim();
                existing.product = product == null ? "" : product;
                existing.transaction = transaction == null ? "" : transaction;
                existing.rule = rule;
                existing.recordedAt = Instant.now().toString();
                scheduleSave();
                return;
            }
        }
        Entry e = new Entry();
        e.player = player;
        e.command = rawCmd.trim();
        e.product = product == null ? "" : product;
        e.transaction = transaction == null ? "" : transaction;
        e.rule = rule;
        e.recordedAt = Instant.now().toString();
        list.add(e);
        scheduleSave();
    }

    synchronized void recordRevocation(String player, String rawCmd) {
        if (!enabled() || player == null || player.isEmpty() || rawCmd == null || rawCmd.trim().isEmpty()) return;
        String key = player.toLowerCase(Locale.ROOT);
        List<Entry> list = byPlayer.get(key);
        if (list == null || list.isEmpty()) return;
        if (pruneByRevoke(list, rawCmd, customRules()) > 0) {
            if (list.isEmpty()) byPlayer.remove(key);
            scheduleSave();
        }
    }

    void replay(String targetOrAll, boolean dryRun, Consumer<List<String>> reply) {
        if (reply == null) return;
        final String cleanTarget = targetOrAll == null ? "" : targetOrAll.trim();
        final boolean tryRemote = core.api != null && !core.api.apiKey().isEmpty();
        if (!tryRemote) {
            replayEntries(collectLocalEntries(cleanTarget), cleanTarget, dryRun, false, reply);
            return;
        }
        core.platform.async(() -> {
            List<Entry> remote = fetchRemoteEntitlements(cleanTarget);
            if (remote != null) {
                replayEntries(remote, cleanTarget, dryRun, true, reply);
                return;
            }
            // Fall back to local entitlement_ledger.json on 404/network/API error.
            replayEntries(collectLocalEntries(cleanTarget), cleanTarget, dryRun, false, reply);
        });
    }

    private List<Entry> collectLocalEntries(String targetOrAll) {
        List<Entry> work = new ArrayList<>();
        synchronized (this) {
            if ("all".equalsIgnoreCase(targetOrAll)) {
                for (List<Entry> entries : byPlayer.values()) work.addAll(entries);
            } else if (!targetOrAll.isEmpty()) {
                List<Entry> entries = byPlayer.get(targetOrAll.toLowerCase(Locale.ROOT));
                if (entries != null) work.addAll(entries);
            }
        }
        return work;
    }

    private List<Entry> fetchRemoteEntitlements(String targetOrAll) {
        try {
            boolean all = "all".equalsIgnoreCase(targetOrAll) || targetOrAll.isEmpty();
            String path = all
                    ? "/server/entitlements?limit=500"
                    : "/server/entitlements/" + KantoPayApi.enc(targetOrAll) + "?limit=500";
            KantoPayApi.Response res = core.api.request("GET", path, null);
            if (res.code != 200 || res.body == null) {
                return null;
            }
            com.google.gson.JsonObject root = core.gson().fromJson(res.body, com.google.gson.JsonObject.class);
            if (root == null || !root.has("entitlements") || !root.get("entitlements").isJsonArray()) {
                return null;
            }
            List<Entry> out = new ArrayList<>();
            String nowIso = Instant.now().toString();
            for (com.google.gson.JsonElement el : root.getAsJsonArray("entitlements")) {
                if (!el.isJsonObject()) continue;
                com.google.gson.JsonObject o = el.getAsJsonObject();
                String cmd = KantoPayApi.optString(o, "command", "");
                if (cmd.trim().isEmpty()) continue;
                Entry e = new Entry();
                e.player = KantoPayApi.optString(o, "player", "");
                e.product = KantoPayApi.optString(o, "product", "");
                e.transaction = KantoPayApi.optString(o, "order_id", "");
                e.command = cmd;
                e.recordedAt = nowIso;
                out.add(e);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void replayEntries(List<Entry> work, String targetOrAll, boolean dryRun, boolean fromApi,
                               Consumer<List<String>> reply) {
        List<String> out = new ArrayList<>();
        if (work.isEmpty()) {
            out.add("&7No " + (fromApi ? "server" : "tracked") + " entitlements found for &f"
                    + Chat.sanitize(targetOrAll == null ? "" : targetOrAll) + "&7.");
            if (!fromApi && !enabled()) {
                out.add("&7Note: &ftrack-entitlements&7 is disabled in config.yml.");
            }
            core.platform.sync(() -> reply.accept(out));
            return;
        }

        CommandSafety.Guard guard = CommandSafety.Guard.of(core.platform.config());
        List<String> valid = new ArrayList<>();
        int blocked = 0;
        for (Entry e : work) {
            String cmd = CommandSafety.stripSlashes(e.command);
            if (cmd.isEmpty()) continue;
            if (guard.check(cmd) != null) {
                blocked++;
                continue;
            }
            valid.add(cmd);
        }

        if (dryRun) {
            out.add("&e[DRY-RUN] Would replay &f" + valid.size() + "&e entitlement(s)"
                    + (fromApi ? " &7(from KantoPay API)" : " &7(from local ledger)")
                    + (blocked > 0 ? (" &7(" + blocked + " blocked by safety)") : "") + ":");
            for (int i = 0; i < Math.min(10, valid.size()); i++) {
                out.add("&7 - &f" + valid.get(i));
            }
            core.platform.sync(() -> reply.accept(out));
            return;
        }

        final int blockedCount = blocked;
        replayChunk(valid, 0, 0, blockedCount, fromApi, reply);
    }

    private static final int REPLAY_CHUNK_SIZE = 10;

    private void replayChunk(List<String> valid, int offset, int okSoFar, int blockedCount,
                             boolean fromApi, Consumer<List<String>> reply) {
        core.platform.sync(() -> {
            int ok = okSoFar;
            int end = Math.min(valid.size(), offset + REPLAY_CHUNK_SIZE);
            for (int i = offset; i < end; i++) {
                String cmd = valid.get(i);
                try {
                    boolean dispatched = core.platform.dispatchAsync(cmd, (success, err) -> {
                        if (!success && err != null) {
                            core.log().warning("Entitlement replay command failed: " + err);
                        }
                    });
                    if (!dispatched) {
                        core.platform.dispatchConsole(cmd);
                    }
                    ok++;
                } catch (Throwable t) {
                    core.log().warning("Entitlement replay command threw: " + t.getMessage());
                }
            }
            if (end < valid.size() && core.platform.isEnabled()) {
                final int nextOk = ok;
                core.platform.syncLater(() -> replayChunk(valid, end, nextOk, blockedCount, fromApi, reply), 1L);
                return;
            }
            List<String> done = new ArrayList<>();
            done.add("&aReplayed &f" + ok + "&a entitlement command(s)"
                    + (fromApi ? " &7(from KantoPay API)" : "")
                    + (blockedCount > 0 ? (" &7(" + blockedCount + " blocked by safety)") : "") + ".");
            reply.accept(done);
        });
    }

    synchronized List<Entry> entriesFor(String player) {
        if (player == null) return new ArrayList<>();
        List<Entry> list = byPlayer.get(player.trim().toLowerCase(Locale.ROOT));
        return list == null ? new ArrayList<>() : new ArrayList<>(list);
    }

    private List<CustomRule> customRules() {
        List<String> raw = core.platform.config().getStringList("custom-entitlement-commands");
        if (raw == null || raw.isEmpty()) return java.util.Collections.emptyList();
        List<CustomRule> out = new ArrayList<>(raw.size());
        for (String line : raw) {
            if (line == null || line.trim().isEmpty()) continue;
            int bar = line.indexOf('|');
            if (bar > 0) {
                String g = line.substring(0, bar).trim();
                String r = line.substring(bar + 1).trim();
                if (!g.isEmpty()) out.add(new CustomRule(g, r));
            } else {
                out.add(new CustomRule(line.trim(), ""));
            }
        }
        return out;
    }

    static String normalizeCommand(String raw) {
        String s = CommandSafety.stripSlashes(raw == null ? "" : raw).trim();
        while (s.toLowerCase(Locale.ROOT).startsWith("minecraft:")) {
            s = s.substring("minecraft:".length()).trim();
        }
        return s;
    }

    static String detectGrantRule(String rawCmd, List<CustomRule> customRules) {
        String norm = normalizeCommand(rawCmd);
        if (norm.isEmpty()) return null;
        String[] parts = norm.split("\\s+");
        if (parts.length < 2) return null;
        String root = parts[0].toLowerCase(Locale.ROOT);
        if (root.contains(":")) root = root.substring(root.indexOf(':') + 1);

        if (("lp".equals(root) || "luckperms".equals(root) || "lpb".equals(root) || "lpv".equals(root))
                && parts.length >= 6 && "user".equalsIgnoreCase(parts[1])) {
            String p3 = parts[3].toLowerCase(Locale.ROOT);
            String p4 = parts[4].toLowerCase(Locale.ROOT);
            if ("parent".equals(p3) && ("add".equals(p4) || "set".equals(p4) || "addtemp".equals(p4))) {
                return "lp-group";
            }
            if ("permission".equals(p3) && ("set".equals(p4) || "settemp".equals(p4))) {
                if (parts.length >= 7 && "false".equalsIgnoreCase(parts[6])) {
                    return null;
                }
                return "lp-perm";
            }
        }
        if ("pex".equals(root) && parts.length >= 5 && "user".equalsIgnoreCase(parts[1])) {
            String p3 = parts[3].toLowerCase(Locale.ROOT);
            if ("group".equals(p3) && ("set".equalsIgnoreCase(parts[4]) || "add".equalsIgnoreCase(parts[4]))) {
                return "pex-group";
            }
            if ("add".equals(p3)) return "pex-perm";
        }
        if ("manuadd".equals(root) && parts.length >= 3) {
            return "gm-group";
        }
        if (customRules != null) {
            for (CustomRule r : customRules) {
                if (r.grantPrefix == null || r.grantPrefix.isEmpty()) continue;
                String gp = r.grantPrefix.trim();
                if (norm.length() > gp.length()
                        && norm.regionMatches(true, 0, gp, 0, gp.length())
                        && Character.isWhitespace(norm.charAt(gp.length()))) {
                    return "custom:" + gp.toLowerCase(Locale.ROOT);
                }
            }
        }
        return null;
    }

    static int pruneByRevoke(List<Entry> list, String rawRevokeCmd, List<CustomRule> customRules) {
        if (list == null || list.isEmpty() || rawRevokeCmd == null || rawRevokeCmd.trim().isEmpty()) return 0;
        String norm = normalizeCommand(rawRevokeCmd);
        String[] parts = norm.split("\\s+");
        if (parts.length < 2) return 0;
        String root = parts[0].toLowerCase(Locale.ROOT);
        if (root.contains(":")) root = root.substring(root.indexOf(':') + 1);
        int removed = 0;

        if (("lp".equals(root) || "luckperms".equals(root) || "lpb".equals(root) || "lpv".equals(root))
                && parts.length >= 6 && "user".equalsIgnoreCase(parts[1])) {
            String user = parts[2];
            String kind = parts[3].toLowerCase(Locale.ROOT);
            String act = parts[4].toLowerCase(Locale.ROOT);
            String node = parts[5];
            boolean isRevoke = ("parent".equals(kind) && ("remove".equals(act) || "removetemp".equals(act)))
                    || ("permission".equals(kind) && ("unset".equals(act) || "unsettemp".equals(act)));
            if (isRevoke) {
                for (int i = list.size() - 1; i >= 0; i--) {
                    String[] gp = normalizeCommand(list.get(i).command).split("\\s+");
                    if (gp.length >= 6 && "user".equalsIgnoreCase(gp[1])
                            && gp[2].equalsIgnoreCase(user)
                            && gp[3].equalsIgnoreCase(kind)
                            && gp[5].equalsIgnoreCase(node)) {
                        list.remove(i);
                        removed++;
                    }
                }
                return removed;
            }
        }

        if (("pex".equals(root) || "permissionsex".equals(root))
                && parts.length >= 4 && "user".equalsIgnoreCase(parts[1])) {
            String user = parts[2];
            String kind = parts[3].toLowerCase(Locale.ROOT);
            if ("group".equals(kind) && parts.length >= 6 && "remove".equalsIgnoreCase(parts[4])) {
                String group = parts[5];
                for (int i = list.size() - 1; i >= 0; i--) {
                    String[] gp = normalizeCommand(list.get(i).command).split("\\s+");
                    if (gp.length >= 6 && "user".equalsIgnoreCase(gp[1])
                            && gp[2].equalsIgnoreCase(user)
                            && "group".equalsIgnoreCase(gp[3])
                            && gp[5].equalsIgnoreCase(group)) {
                        list.remove(i);
                        removed++;
                    }
                }
                return removed;
            }
            if ("remove".equals(kind) && parts.length >= 5) {
                String node = parts[4];
                for (int i = list.size() - 1; i >= 0; i--) {
                    String[] gp = normalizeCommand(list.get(i).command).split("\\s+");
                    if (gp.length >= 5 && "user".equalsIgnoreCase(gp[1])
                            && gp[2].equalsIgnoreCase(user)
                            && "add".equalsIgnoreCase(gp[3])
                            && gp[4].equalsIgnoreCase(node)) {
                        list.remove(i);
                        removed++;
                    }
                }
                return removed;
            }
        }

        if ("manudel".equals(root) && parts.length >= 2) {
            String user = parts[1];
            for (int i = list.size() - 1; i >= 0; i--) {
                if ("gm-group".equals(list.get(i).rule) && normalizeCommand(list.get(i).command).toLowerCase(Locale.ROOT).contains(user.toLowerCase(Locale.ROOT))) {
                    list.remove(i);
                    removed++;
                }
            }
            return removed;
        }

        if (customRules != null) {
            for (CustomRule r : customRules) {
                if (r.revokePrefix == null || r.revokePrefix.isEmpty() || r.grantPrefix == null || r.grantPrefix.isEmpty()) continue;
                String rp = r.revokePrefix.trim();
                if (norm.length() <= rp.length()
                        || !norm.regionMatches(true, 0, rp, 0, rp.length())
                        || !Character.isWhitespace(norm.charAt(rp.length()))) {
                    continue;
                }
                String tail = norm.substring(rp.length()).trim().toLowerCase(Locale.ROOT);
                String ruleName = "custom:" + r.grantPrefix.trim().toLowerCase(Locale.ROOT);
                for (int i = list.size() - 1; i >= 0; i--) {
                    if (!ruleName.equalsIgnoreCase(list.get(i).rule)) continue;
                    if (tail.isEmpty() || normalizeCommand(list.get(i).command).toLowerCase(Locale.ROOT).contains(tail)) {
                        list.remove(i);
                        removed++;
                    }
                }
            }
        }
        return removed;
    }
}
