package dev.lonaldeo.kantopay;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * Platform-independent core: API client, ack store, delivery loop, stats cache, and lifecycle.
 */
public final class KantoPayCore {

    final Platform platform;
    private final Gson gson = new Gson();

    final KantoPayApi api;
    final AckStore acks;
    final DeliveryPoller poller;
    final RewardStream stream;
    final StatsCache stats;
    final AuditLog audit;
    public final ItemCatalog items;
    final UpdateCheck updates;
    final Crossplay crossplay;
    final Celebrations celebrations;
    public final ShopEngine shop;
    final EntitlementLedger entitlements;
    final JavaInputFlow inputFlow;
    public final AnalyticsCollector analytics;

    // Connection identity, written by the handshake/poller and read by status output and
    // the placeholder frontends. Package-private on purpose: shared state, not a detail.
    volatile boolean connected = false;
    volatile boolean testMode = false;
    volatile String storeName = "?";
    volatile String serverName = "?";

    // Optional operational warning surfaced by the backend (e.g. two servers sharing one API key).
    private static final long SERVER_WARNING_INTERVAL_MS = 30L * 60_000L;
    volatile String serverWarning = null;
    volatile int serverWarningInstances = 0;
    private volatile long serverWarningLoggedAt = 0L;
    private volatile String lastLoggedServerWarning = null;

    // Exclusive file lock on <dataFolder>/.instance.lock to catch two processes or a
    // hot-reloaded copy sharing the same plugin data directory.
    private FileChannel instanceLockChannel;
    private FileLock instanceLock;
    volatile String instanceLockWarning = null;

    // Last problem written to the log in full, so a persistent failure reports once
    // rather than every 30 seconds. Cleared when a poll succeeds.
    private volatile KantoPayApi.Diagnosis lastReported;

    // The command roots this server has run for KantoPay (deliveries, removals, menu
    // buttons), kept across restarts in command-roots.txt. /kantopay status lists them while
    // command-allowlist is off, so turning it on is a copy and paste rather than a guess
    // that refuses the next sale.
    private final Set<String> ranRoots = ConcurrentHashMap.newKeySet();

    // Staff already told about a newer build, as "name|version": the notice is one line per
    // person per version, not one on every join (on a network a join fires at every server
    // switch). Forgotten at a restart, when an owner who has still not updated hears it again.
    private final Set<String> toldUpdate = ConcurrentHashMap.newKeySet();
    private final Set<String> toldWarning = ConcurrentHashMap.newKeySet();
    private final Set<String> toldSetup = ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Long> renewNotifiedAt = new ConcurrentHashMap<>();
    private final AtomicBoolean serverReady = new AtomicBoolean(false);

    public KantoPayCore(Platform platform) {
        this.platform = platform;
        // Each only stores the reference; anything needing the data folder waits for enable().
        this.api = new KantoPayApi(this);
        this.acks = new AckStore(this);
        this.poller = new DeliveryPoller(this);
        this.stream = new RewardStream(this);
        this.stats = new StatsCache(this);
        this.audit = new AuditLog(this);
        this.items = new ItemCatalog(this);
        this.updates = new UpdateCheck(this);
        this.crossplay = new Crossplay(this);
        this.celebrations = new Celebrations(this);
        this.shop = new ShopEngine(this);
        this.entitlements = new EntitlementLedger(this);
        this.inputFlow = new JavaInputFlow();
        this.analytics = new AnalyticsCollector(this);
    }

    // Lifecycle

    public void enable() {
        enable(false);
    }

    public void enable(boolean deferPoller) {
        serverReady.set(false);
        acquireInstanceLock();
        testMode = api.apiKey().startsWith("kp_test_");
        acks.load();
        // Before the poller: the first delivery must already have somewhere to be
        // recorded, and an item delivery needs the catalog loaded to find its item.
        audit.open();
        items.load();
        entitlements.load();
        loadRanRoots();
        // Handshake async so we never block the game thread on enable.
        platform.async(poller::handshake);
        // Beside the handshake, not after it: a server whose key is wrong still learns it is
        // running an old build.
        platform.async(updates::run);
        // Tells the store what this server renames Bedrock players to, so a buyer's typed
        // gamertag finds them at checkout. Optional everywhere: see Crossplay.
        platform.async(crossplay::onEnable);
        // A fresh first look at the goal, so a goal met while this server was down is not
        // celebrated late, and the sale that crosses it has a baseline to cross from.
        stats.resetGoalSchedule();
        celebrations.onEnable();
        if (platform.hasShop()) {
            shop.loadDiskCache();
            shop.refresh();
        }
        if (!deferPoller) {
            markServerReady();
        }
        // Recover acks left un-confirmed by a previous run. These were already executed,
        // so we must not re-dispatch them - only re-attempt the acknowledgment.
        if (!acks.isEmpty()) {
            log().info("Recovered " + acks.size() + " un-acknowledged delivery(s) from a previous run; "
                    + "they will NOT be re-executed, only re-acknowledged.");
            platform.async(acks::flush);
        }
    }

    /** Starts polling and SSE once the server finishes loading plugins/worlds (safe to call twice). */
    public void markServerReady() {
        if (!platform.isEnabled()) return;
        if (!serverReady.compareAndSet(false, true)) return;
        poller.start();
        stream.start();
        analytics.start();
        platform.async(this::reportServerCommands);
    }

    private static final Object CONFIG_WRITE_LOCK = new Object();

    /** Comment-preserving atomic update of {@code command-allowlist:} in a YAML config file. */
    public static boolean writeAllowlistToYaml(File file, java.util.Collection<String> roots) {
        if (file == null || !file.isFile()) return false;
        synchronized (CONFIG_WRITE_LOCK) {
            try {
                Set<String> clean = new TreeSet<>();
                if (roots != null) {
                    for (String r : roots) {
                        if (r == null) continue;
                        String ar = CommandSafety.allowRoot(r);
                        if (!ar.isEmpty()) clean.add(formatYamlAllowToken(ar));
                    }
                }
                String replacement = clean.isEmpty()
                        ? "command-allowlist: []"
                        : "command-allowlist: [" + String.join(", ", clean) + "]";
                String existing = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                // Consume blank/comment lines strictly when followed by another list item so
                // comments belonging to the next config key are preserved verbatim.
                Pattern pat = Pattern.compile("(?m)^command-allowlist:[^\\r\\n]*(?:\\r?\\n(?:[ \\t]*(?:#[^\\r\\n]*)?\\r?\\n)*[ \\t]*-[^\\r\\n]*)*");
                String updated;
                if (pat.matcher(existing).find()) {
                    updated = pat.matcher(existing).replaceFirst(
                            java.util.regex.Matcher.quoteReplacement(replacement));
                } else {
                    String nl = existing.contains("\r\n") ? "\r\n" : "\n";
                    updated = existing.endsWith("\n") ? existing + replacement + nl
                            : existing + nl + replacement + nl;
                }
                if (!isValidYamlMapping(updated)) return false;
                return writePrivateFileAtomically(file, updated);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private static String formatYamlAllowToken(String token) {
        String clean = token.replaceAll("[\\p{Cntrl}\\u2028\\u2029\\u0085]+", "").trim();
        if (clean.length() > 64) clean = clean.substring(0, 64);
        if (clean.matches("[a-z0-9][a-z0-9_.:/-]*")
                && !clean.endsWith(":")
                && !"true".equals(clean) && !"false".equals(clean) && !"null".equals(clean)
                && !"yes".equals(clean) && !"no".equals(clean)
                && !"on".equals(clean) && !"off".equals(clean)) {
            return clean;
        }
        return "\"" + clean.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static boolean isValidYamlMapping(String yamlText) {
        try {
            Object parsed = ConfigUpgrade.yaml().load(yamlText);
            return parsed == null || parsed instanceof java.util.Map;
        } catch (LinkageError ignored) {
            // Standalone environments without SnakeYAML at runtime (rare): skip parse validation.
            return true;
        } catch (Throwable invalid) {
            return false;
        }
    }

    private static boolean writePrivateFileAtomically(File target, String content) throws Exception {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) return false;
        File tmp = new File(dir, target.getName() + "." + java.util.UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.setPosixFilePermissions(tmp.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
            }
            try {
                Files.move(tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            try {
                Files.deleteIfExists(tmp.toPath());
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    /**
     * Checks whether this server can run {@code run} after {@link CommandSafety.Guard} accepted it.
     * Catalog item deliveries ({@code kantopay item give}) are always validated. Regular commands
     * check {@link Platform#cannotRun(String)} unless {@code verify-commands: false} or the
     * command root is explicitly listed in {@code command-allowlist} (supporting Skript, MyCommand,
     * and other {@code ServerCommandEvent} aliases not registered in Bukkit's {@code CommandMap}).
     */
    public String checkCannotRun(String run, CommandSafety.Guard guard) {
        if (run == null || run.trim().isEmpty()) return "empty command";
        if (CommandSafety.isItemGive(run)) {
            String platformErr = platform.cannotRun(run);
            if (platformErr != null) return platformErr;
            return items.giveProblem(run);
        }
        boolean verify = config().getBoolean("verify-commands", true);
        if (!verify) return null;
        String firstWord = run.trim().split("\\s+", 2)[0];
        if (guard != null && !guard.allow.isEmpty()
                && guard.allow.contains(CommandSafety.allowRoot(firstWord))) {
            return null;
        }
        return platform.cannotRun(run);
    }

    /** Reports installed console command roots and active {@code command-allowlist} to the dashboard. */
    public void reportServerCommands() {
        if (!platform.isEnabled()) return;
        if (!api.hasKey() || poller.isSuspended()) return;
        try {
            Set<String> cmds = new TreeSet<>();
            for (String raw : platform.installedCommandRoots()) {
                if (raw == null) continue;
                String ar = CommandSafety.allowRoot(raw);
                if (!ar.isEmpty()) {
                    cmds.add(ar);
                    if (cmds.size() >= 500) break;
                }
            }
            Set<String> allow = new TreeSet<>(CommandSafety.allowRoots(config()));
            com.google.gson.JsonArray cmdArr = new com.google.gson.JsonArray();
            for (String c : cmds) cmdArr.add(c);
            com.google.gson.JsonArray allowArr = new com.google.gson.JsonArray();
            for (String a : allow) allowArr.add(a);
            com.google.gson.JsonObject body = new com.google.gson.JsonObject();
            body.add("commands", cmdArr);
            body.add("allowlist", allowArr);
            api.request("PUT", "/server/commands", body.toString());
        } catch (Throwable ignored) {
            // Optional diagnostic hint for dashboard linter; delivery never waits on this.
        }
    }

    /**
     * Locks {@code command-allowlist} to the command roots configured on this store's dashboard
     * (merged with any commands seen running locally), previews them, or clears the allowlist.
     */
    public void lockCommands(String rawMode, Consumer<String> reply) {
        String mode = rawMode == null ? "" : rawMode.trim().toLowerCase(java.util.Locale.ROOT);
        if ("off".equals(mode) || "clear".equals(mode) || "disable".equals(mode)) {
            boolean saved = platform.writeCommandAllowlist(java.util.Collections.emptyList());
            if (!saved) {
                platform.sync(() -> reply.accept("&cThis platform does not support writing command-allowlist to config.yml."));
                return;
            }
            platform.async(this::reportServerCommands);
            platform.sync(() -> reply.accept("&eCommand allowlist cleared (&fcommand-allowlist: []&e)."));
            return;
        }
        platform.async(() -> {
            Set<String> roots = new TreeSet<>();
            Set<String> denied = CommandSafety.denyRoots(config());
            KantoPayApi.Response res = api.request("GET", "/server/command-roots", null);
            if (res.code == 200 && res.body != null) {
                try {
                    com.google.gson.JsonObject obj = gson.fromJson(res.body, com.google.gson.JsonObject.class);
                    com.google.gson.JsonArray arr = obj != null ? obj.getAsJsonArray("roots") : null;
                    if (arr != null) {
                        for (int i = 0; i < arr.size(); i++) {
                            String r = CommandSafety.allowRoot(arr.get(i).getAsString());
                            if (!r.isEmpty() && !denied.contains(CommandSafety.normalizeRoot(r))) roots.add(r);
                        }
                    }
                } catch (Exception ignored) {
                }
            } else if (!"preview".equals(mode) && res.code != 200) {
                String why = KantoPayApi.statusText(res);
                platform.sync(() -> reply.accept("&cCould not fetch store commands from KantoPay: &f" + why));
                return;
            }
            for (String r : ranRoots) {
                String ar = CommandSafety.allowRoot(r);
                if (!ar.isEmpty() && !denied.contains(CommandSafety.normalizeRoot(ar))) roots.add(ar);
            }
            if (roots.isEmpty()) {
                platform.sync(() -> reply.accept("&eNo product or menu commands found for this server yet - configure products in your dashboard first."));
                return;
            }
            String list = "[" + String.join(", ", roots) + "]";
            if ("preview".equals(mode)) {
                platform.sync(() -> reply.accept("&eCommand allowlist preview: &f" + list + " &7(run &f/kantopay lock-commands&7 to apply)"));
                return;
            }
            boolean saved = platform.writeCommandAllowlist(roots);
            if (!saved) {
                platform.sync(() -> reply.accept("&eCopy into config.yml: &fcommand-allowlist: " + list));
                return;
            }
            reportServerCommands();
            platform.sync(() -> reply.accept("&aLocked command-allowlist to: &f" + list + " &7(use &f/kantopay lock-commands off&7 to unlock)"));
        });
    }

    /** Comment-preserving atomic update of {@code api-key:} in a YAML config file. */
    public static boolean writeApiKeyToYaml(File file, String apiKey) {
        if (file == null || apiKey == null) return false;
        synchronized (CONFIG_WRITE_LOCK) {
            try {
                String stripped = apiKey.replaceAll("[\\p{Cntrl}\\u2028\\u2029\\u0085]+", "").trim();
                if (stripped.isEmpty()) return false;
                String cleanKey = stripped.replace("\\", "\\\\").replace("\"", "\\\"");
                String replacement = "api-key: \"" + cleanKey + "\"";
                String existing = file.isFile()
                        ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
                        : "";
                String updated;
                Pattern pat = Pattern.compile("(?m)^api-key:.*$");
                if (pat.matcher(existing).find()) {
                    updated = pat.matcher(existing).replaceFirst(
                            java.util.regex.Matcher.quoteReplacement(replacement));
                } else if (existing.isEmpty()) {
                    updated = replacement + "\nconfig-version: 3\n";
                } else {
                    String nl = existing.contains("\r\n") ? "\r\n" : "\n";
                    updated = existing.endsWith("\n") ? existing + replacement + nl
                            : existing + nl + replacement + nl;
                }
                if (!isValidYamlMapping(updated)) return false;
                return writePrivateFileAtomically(file, updated);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    /** Comment-preserving atomic update of a top-level boolean key in a YAML config file. */
    public static boolean writeBooleanToYaml(File file, String key, boolean value) {
        if (file == null || key == null || !key.matches("[A-Za-z0-9_][A-Za-z0-9_-]*")) return false;
        synchronized (CONFIG_WRITE_LOCK) {
            try {
                String replacement = key + ": " + (value ? "true" : "false");
                String existing = file.isFile()
                        ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
                        : "";
                Pattern pat = Pattern.compile("(?m)^" + Pattern.quote(key) + ":[^\\r\\n]*$");
                String updated;
                if (pat.matcher(existing).find()) {
                    updated = pat.matcher(existing).replaceFirst(
                            java.util.regex.Matcher.quoteReplacement(replacement));
                } else if (existing.isEmpty()) {
                    updated = replacement + "\n";
                } else {
                    String nl = existing.contains("\r\n") ? "\r\n" : "\n";
                    updated = existing.endsWith("\n") ? existing + replacement + nl
                            : existing + nl + replacement + nl;
                }
                if (!isValidYamlMapping(updated)) return false;
                return writePrivateFileAtomically(file, updated);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    public void disable() {
        serverReady.set(false);
        updates.stop();
        stream.stop();
        poller.stop();
        analytics.stop();
        entitlements.save();
        audit.close();
        renewNotifiedAt.clear();
        // Never block the server main thread on HTTP flushes during disable: pending acks are
        // persisted atomically here and recovered/flushed asynchronously on next startup without
        // re-executing commands. Telemetry is best-effort and flushes periodically while running.
        acks.save();
        releaseInstanceLock();
    }

    synchronized void acquireInstanceLock() {
        releaseInstanceLock();
        File dir = platform.dataFolder();
        if (dir == null) return;
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        File lockFile = new File(dir, ".instance.lock");
        Path lockPath = lockFile.toPath();
        FileChannel ch = null;
        try {
            ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = ch.tryLock();
            if (lock != null) {
                this.instanceLockChannel = ch;
                this.instanceLock = lock;
                this.instanceLockWarning = null;
                try {
                    ch.truncate(0);
                    ch.write(ByteBuffer.wrap((api.instanceId() + "\n").getBytes(StandardCharsets.UTF_8)));
                } catch (Exception ignored) {
                }
                return;
            }
            closeQuietly(ch);
            this.instanceLockWarning = "Another KantoPay instance is already holding " + lockFile.getPath()
                    + ". Two servers or a hot-reloaded copy sharing one data folder can cause duplicate "
                    + "deliveries - stop the duplicate process or do a full restart.";
            log().severe(this.instanceLockWarning);
        } catch (OverlappingFileLockException e) {
            closeQuietly(ch);
            this.instanceLockWarning = "Another KantoPay instance is already holding " + lockFile.getPath()
                    + ". Two servers or a hot-reloaded copy sharing one data folder can cause duplicate "
                    + "deliveries - stop the duplicate process or do a full restart.";
            log().severe(this.instanceLockWarning);
        } catch (IOException | UnsupportedOperationException e) {
            closeQuietly(ch);
            this.instanceLockWarning = null;
            log().fine("Could not acquire .instance.lock (" + e.getMessage()
                    + "); continuing without local lock check.");
        }
    }

    synchronized void releaseInstanceLock() {
        FileLock lock = this.instanceLock;
        this.instanceLock = null;
        if (lock != null) {
            try {
                lock.release();
            } catch (Throwable ignored) {
            }
        }
        FileChannel ch = this.instanceLockChannel;
        this.instanceLockChannel = null;
        closeQuietly(ch);
    }

    private static void closeQuietly(FileChannel ch) {
        if (ch == null) return;
        try {
            ch.close();
        } catch (Throwable ignored) {
        }
    }

    boolean hasInstanceLock() {
        return instanceLock != null;
    }

    String instanceLockWarning() {
        return instanceLockWarning;
    }

    /**
     * Normalizes the optional sub-argument of {@code /kantopay reload [config|all]}.
     * Returns {@code "config"} (blank/config/cfg/configs/yml - default), {@code "all"} (all/full/api),
     * or {@code null} for any unrecognised value.
     */
    public static String normalizeReloadScope(String raw) {
        if (raw == null) return "config";
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.isEmpty() || "config".equals(s) || "cfg".equals(s) || "configs".equals(s) || "yml".equals(s)) {
            return "config";
        }
        if ("all".equals(s) || "full".equals(s) || "api".equals(s)) return "all";
        return null;
    }

    /**
     * Reloads only local configuration files (config.yml, messages.yml, celebrations.yml,
     * audit-log settings, captured items, and local entitlements) without touching the API
     * connection, SSE stream, poller, handshake, stats cache, or shop refresh - unless
     * {@code api-key} or {@code sse-delivery} changed on disk, in which case a full reconnect runs.
     */
    public void reloadConfigOnly(Consumer<String> reply) {
        String prevKey = api.apiKey();
        boolean prevSse = config().getBoolean("sse-delivery", true);
        platform.reloadConfigs();
        testMode = api.apiKey().startsWith("kp_test_");
        audit.open();
        items.load();
        entitlements.load();
        String configErr = config().readError();
        if (configErr != null && !configErr.isEmpty()) {
            if (reply != null) reply.accept("&cConfig error: " + configErr);
            return;
        }
        if (!prevKey.equals(api.apiKey()) || prevSse != config().getBoolean("sse-delivery", true)) {
            if (reply != null) {
                reply.accept(text("reload-config-reconnecting",
                        "&eAPI or SSE settings changed in config.yml - reconnecting..."));
            }
            reload(reply);
            return;
        }
        if (reply != null) {
            reply.accept(text("reload-config-done",
                    "&aConfig reloaded &7(local files only; API connection kept)."));
        }
    }

    // /kantopay reload: fresh config, fresh poller generation, fresh handshake. The stats
    // cache is dropped too, so a changed period/target/limit takes effect now instead of
    // at the end of the current refresh window.
    //
    // Once the handshake has answered, reply gets whether the key connected, on the
    // platform's sync thread. Without that the seller read "reloaded" in green and believed
    // the store was live until a buyer paid and got nothing.
    public void reload(Consumer<String> reply) {
        platform.reloadConfigs();
        testMode = api.apiKey().startsWith("kp_test_");
        // The problem logged at startup would otherwise keep a still-wrong key quiet now.
        clearProblem();
        lastLoggedServerWarning = null;
        serverWarningLoggedAt = 0L;
        toldWarning.clear();
        audit.open();   // config may have changed the file name, the format, or turned it off
        items.load();   // and an operator may have hand-edited items.json
        poller.restart();
        stream.restart();
        platform.async(() -> {
            poller.handshake();
            List<String> lines = connectionLines();
            platform.sync(() -> lines.forEach(reply));
        });
        // The reload is how a seller applies a changed floodgate-prefix, so re-report it.
        platform.async(crossplay::reportFloodgate);
        platform.async(this::reportServerCommands);
        stats.clear();
        renewNotifiedAt.clear();
        // After clear(): the goal's first look after a reload only records (see Celebrations).
        celebrations.onEnable();
        if (platform.hasShop()) {
            shop.loadDiskCache();
            shop.refresh();
        }
    }

    // Delay to let the player fully load in, then poll only this player's held
    // (requires_online) deliveries. The dispatch dedupe makes this safe to race against
    // the scheduled poll. Also warms their stats record so a scoreboard has real numbers
    // instead of "..." by the time they finish loading.
    public void onPlayerJoin(final String name, final String uuid) {
        // Straight away, not after the delay: the storefront can only answer a buyer who
        // is typing right now, and the batch is coalesced on its own schedule anyway.
        crossplay.onJoin(name, uuid);
        analytics.onPlayerJoin(name, uuid, crossplay.isBedrock(name, uuid), platform.playerLocale(name));
        // Staff read about a newer build or duplicate-key warning here, after the join messages
        // have passed: nobody rereads a startup log. Only schedule if there is something to say.
        if (updateLine() != null || staffWarningLine() != null || setupNudgeLine() != null) {
            platform.asyncLater(() -> {
                String update = updateLine();
                String warnLine = staffWarningLine();
                String setupNudge = setupNudgeLine();
                if (update != null || warnLine != null || setupNudge != null) {
                    platform.sync(() -> {
                        if (platform.isStaff(name)) {
                            if (update != null && firstTimeTold(name)) platform.sendClickableUrl(name, update, updates.downloadUrl());
                            if (warnLine != null && firstTimeToldWarning(name, warnLine)) platform.sendMessage(name, warnLine);
                        }
                        if (setupNudge != null && platform.isAdmin(name) && firstTimeToldSetup(name)) {
                            platform.sendSetupNudge(name, setupNudge);
                        }
                    });
                }
            }, DeliveryPoller.JOIN_POLL_DELAY_TICKS);
        }
        poller.scheduleJoinPoll(name);
        stats.enqueueJoinFetch(name, ps -> checkJoinRenewal(name, ps));
    }

    void checkJoinRenewal(final String name, StatsCache.PlayerStats statsSnapshot) {
        if (!platform.hasShop() || name == null || name.isEmpty()) return;
        boolean on = config().getBoolean("renew-reminders", true);
        if (!on || statsSnapshot == null || statsSnapshot.renewables.isEmpty()) return;
        long now = System.currentTimeMillis();
        StatsCache.RenewablePackage target = null;
        for (StatsCache.RenewablePackage rp : statsSnapshot.renewables) {
            if (rp.active && rp.expiresEpochMs > now && (rp.expiresEpochMs - now) <= 72L * 3600_000L) {
                target = rp;
                break;
            }
        }
        if (target == null) return;
        String key = name.toLowerCase(java.util.Locale.ROOT);
        if (renewNotifiedAt.size() > 2000) {
            long cutoff = now - 24L * 3600_000L;
            renewNotifiedAt.entrySet().removeIf(e -> e.getValue() < cutoff);
        }
        Long last = renewNotifiedAt.get(key);
        if (last != null && (now - last) < 12L * 3600_000L) return;
        renewNotifiedAt.put(key, now);
        String tpl = text("renew-join-notice",
                "&eYour &6{product} &eexpires in &f{time}&e! Run &f/buy renew &eto extend it.");
        if (tpl == null || tpl.isEmpty()) return;
        final String msg = Chat.fmt(tpl.replace("/buy", shop.displayBuyCommand()),
                "{product}", Chat.sanitize(target.productName == null ? "package" : target.productName),
                "{time}", formatRemaining(target.expiresEpochMs - now));
        platform.sync(() -> platform.sendClickableCommand(name, msg, "/kpbuy renew", "&aClick to renew your package"));
    }

    static String formatRemaining(long msRemaining) {
        long hours = Math.max(0L, msRemaining / 3600_000L);
        if (hours >= 24L) {
            long days = hours / 24L;
            long remHours = hours % 24L;
            return remHours > 0L ? (days + "d " + remHours + "h") : (days + "d");
        }
        return hours >= 1L ? (hours + "h") : "<1h";
    }

    /*
     * What /redeliver says once poller.poll(player) has returned its rows, on every platform:
     * that the store could not be asked, or that it has nothing for that name. Null when the
     * store listed something (the delivery is the answer then), or the line is silenced.
     * Without this a player who paid saw "Checking..." and then nothing, and spammed it.
     */
    String redeliverReply(List<Delivery> rows, String player) {
        String t = rows == null
                ? text("redeliver-unreachable", "&cCould not reach the store right now, try again shortly.")
                : rows.isEmpty()
                ? text("redeliver-none", "&7Nothing is waiting for {player}. Just paid? Confirmation can take up "
                        + "to a minute. Check the name you bought under.")
                : null;
        return t == null || t.isEmpty() ? null : Chat.fmt(t, "{player}", Chat.sanitize(player));
    }

    // Drop their cached record: nothing displays it once they are gone, and this keeps the
    // map bounded by the online count rather than by everyone who ever joined.
    public void onPlayerQuit(String name) {
        stats.forget(name);
        shop.forgetPlayer(name);
        poller.forgetPlayer(name);
        inputFlow.forget(name);
        analytics.onPlayerQuit(name);
    }

    /**
     * Fetches the current monthly store revenue goal and formats it for staff/player chat.
     */
    void goalsLines(Consumer<List<String>> reply) {
        if (reply == null) return;
        if (testMode) {
            List<String> out = new ArrayList<>();
            out.add(text("goals-test-mode", "&7Community goals require a live API key."));
            reply.accept(out);
            return;
        }
        platform.async(() -> {
            StatsCache.Goal g = stats.fetchGoalSync();
            List<String> out = new ArrayList<>();
            if (g == null) {
                out.add(text("goals-unavailable", "&cCould not fetch store goal right now."));
            } else if (g.target != null && g.target > 0) {
                String cp = goalCurrencyPrefix(g);
                double pct = g.progress != null ? g.progress : Math.min(100.0, (g.revenue * 100.0) / g.target);
                int filled = Math.max(0, Math.min(20, (int) Math.round(pct / 5.0)));
                StringBuilder bar = new StringBuilder();
                for (int i = 0; i < 20; i++) bar.append(i < filled ? '#' : '-');
                out.add(Chat.fmt(text("goals-progress",
                                "&6Store Goal ({period}): &7[{bar}] &a{percent}% &7({revenue} / {target}, {orders} orders)"),
                        "{period}", g.period == null || g.period.isEmpty() ? "month" : g.period,
                        "{bar}", bar.toString(),
                        "{percent}", String.format(java.util.Locale.ROOT, "%.1f", pct),
                        "{revenue}", cp + String.format(java.util.Locale.ROOT, "%.2f", g.revenue),
                        "{target}", cp + String.format(java.util.Locale.ROOT, "%.2f", g.target),
                        "{orders}", String.valueOf(g.orders)));
            } else {
                String cp = goalCurrencyPrefix(g);
                out.add(Chat.fmt(text("goals-revenue-only",
                                "&6Store Revenue ({period}): &a{revenue} &7({orders} orders)"),
                        "{period}", g.period == null || g.period.isEmpty() ? "month" : g.period,
                        "{revenue}", cp + String.format(java.util.Locale.ROOT, "%.2f", g.revenue),
                        "{orders}", String.valueOf(g.orders)));
            }
            platform.sync(() -> reply.accept(out));
        });
    }

    private String goalCurrencyPrefix(StatsCache.Goal g) {
        String cp = config().getString("placeholders.currency-prefix", "");
        if (cp != null && !cp.isEmpty()) return cp;
        String cur = g == null || g.currency == null ? "" : g.currency.trim();
        if (cur.isEmpty()) return "";
        if ("PHP".equalsIgnoreCase(cur)) return "₱";
        return cur + " ";
    }

    /**
     * Staff player lookup combining {@code /server/players/{name}} stats and recent purchases.
     */
    void lookupPlayer(String targetName, Consumer<List<String>> reply) {
        if (reply == null) return;
        String clean = targetName == null ? "" : targetName.trim();
        if (clean.isEmpty()) return;
        if (testMode) {
            List<String> out = new ArrayList<>();
            out.add(text("lookup-test-mode", "&7Player lookup requires a live API key."));
            reply.accept(out);
            return;
        }
        platform.async(() -> {
            List<String> out = new ArrayList<>();
            KantoPayApi.Response res = api.request("GET", "/server/players/" + KantoPayApi.enc(clean), null);
            if (res.code != 200 || res.body == null) {
                out.add(Chat.fmt(text("purchases-error", "&cPurchase lookup failed ({error})."),
                        "{error}", KantoPayApi.statusText(res)));
                platform.sync(() -> reply.accept(out));
                return;
            }
            try {
                com.google.gson.JsonObject o = gson.fromJson(res.body, com.google.gson.JsonObject.class);
                StatsCache.PlayerStats ps = StatsCache.parsePlayerStats(o, System.currentTimeMillis());
                out.add(Chat.fmt(text("lookup-header",
                                "&6=== Lookup: &f{player} &7({orders} orders, spent {spent}) &6==="),
                        "{player}", Chat.sanitize(clean),
                        "{orders}", String.valueOf(ps.orders),
                        "{spent}", String.format(java.util.Locale.ROOT, "%.2f", ps.spent)));
                if (!ps.ownedProduct.isEmpty()) {
                    out.add("&eOwned ranks: &f" + Chat.sanitize(String.join(", ", ps.ownedProduct.values())));
                }
                com.google.gson.JsonArray arr = o != null && o.has("purchases") && o.get("purchases").isJsonArray()
                        ? o.getAsJsonArray("purchases") : null;
                if (arr == null || arr.size() == 0) {
                    out.add(text("purchases-none", "&7No purchases found."));
                } else {
                    int max = Math.min(8, arr.size());
                    for (int i = 0; i < max; i++) {
                        if (!arr.get(i).isJsonObject()) continue;
                        com.google.gson.JsonObject p = arr.get(i).getAsJsonObject();
                        int qty = KantoPayApi.optInt(p, "quantity", 1);
                        String prod = Chat.sanitize(KantoPayApi.optString(p, "product", "?"));
                        if (qty > 1) prod = qty + "x " + prod;
                        String amt = KantoPayApi.optString(p, "amount", null);
                        if (amt == null && p.has("spent") && !p.get("spent").isJsonNull()) {
                            amt = String.format(java.util.Locale.ROOT, "%.2f", StatsCache.optDouble(p, "spent", 0));
                        }
                        if (amt == null) amt = "?";
                        String rawDate = KantoPayApi.optString(p, "last_paid_at",
                                KantoPayApi.optString(p, "paid_at", ""));
                        String shortDate = rawDate.length() > 10 ? rawDate.substring(0, 10) : rawDate;
                        out.add(Chat.fmt(text("purchases-item", "&e- {product} &7({amount}) &8{date}"),
                                "{product}", prod,
                                "{amount}", Chat.sanitize(amt),
                                "{date}", Chat.sanitize(shortDate)));
                    }
                }
            } catch (Throwable t) {
                out.add(text("purchases-read-error", "&cCould not read purchases response."));
            }
            platform.sync(() -> reply.accept(out));
        });
    }

    /**
     * Every chat line a player sends, from whatever thread the platform delivers chat on.
     * Returns the line repainted (legacy "§" with "§x" hex) while a GG wave is open and the line
     * is a cheer, else null - leave the message alone. A platform that cannot rewrite chat
     * (a proxy under signed chat) still calls this, so the cheer counts toward the summary.
     */
    public String onChat(String player, String message) {
        return celebrations.onChat(player, message);
    }

    /**
     * /kantopay celebrate &lt;player&gt; [product...]: the whole celebration on that online player,
     * with the announcement sent to {@code reply} instead of the server. Every line of the
     * command's answer arrives through {@code reply}, already legacy "§" text.
     */
    public void previewCelebration(String player, String product, java.util.function.Consumer<String> reply) {
        celebrations.preview(player, product, reply);
    }

    // Shared helpers

    Gson gson() {
        return gson;
    }

    Platform.Log log() {
        return platform.log();
    }

    Platform.Config config() {
        return platform.config();
    }

    // Resolve a configurable message from messages.yml, else the built-in default (so a
    // missing file/key still works).
    String text(String key, String def) {
        return platform.messages().getString(key, def);
    }

    // Leave false in production: debug output includes buyer names and full command
    // streams, which is buyer PII in the server log.
    boolean debug() {
        return config().getBoolean("debug", false);
    }

    // Logs a structured failure once per distinct problem; repeats drop to FINE.
    synchronized void report(KantoPayApi.Diagnosis d) {
        if (d == null) return;
        if (d.sameAs(lastReported) || d.sameAuthFailureAs(lastReported)) {
            log().fine("Still failing: " + d.briefProblem);
            return;
        }
        lastReported = d;
        log().warning("KantoPay is not connected: " + d.briefProblem
                + "\n  Fix: " + d.briefFix + " (run /kp doctor for full details)");
        log().fine("Details -> Symptom: " + d.symptom + " | Source: " + d.source
                + " | Problem: " + d.problem + " | Fix: " + d.fix);
    }

    // Called on a successful poll, so the next distinct failure reports in full again.
    void clearProblem() {
        lastReported = null;
    }

    void recordServerWarning(JsonObject json) {
        recordServerWarning(json, System.currentTimeMillis());
    }

    synchronized void recordServerWarning(JsonObject json, long nowMs) {
        String raw = KantoPayApi.optString(json, "warning", null);
        String clean = raw == null ? "" : Chat.sanitize(raw).replaceAll("\\s+", " ").trim();
        if (clean.length() > 500) {
            clean = clean.substring(0, 500).trim();
        }
        if (clean.isEmpty()) {
            serverWarning = null;
            serverWarningInstances = 0;
            lastLoggedServerWarning = null;
            serverWarningLoggedAt = 0L;
            if (instanceLockWarning == null) {
                toldWarning.clear();
            }
            return;
        }
        serverWarning = clean;
        serverWarningInstances = Math.max(0, KantoPayApi.optInt(json, "active_instances", 0));
        if (!clean.equals(lastLoggedServerWarning)
                || (nowMs - serverWarningLoggedAt) >= SERVER_WARNING_INTERVAL_MS) {
            log().warning("[KantoPay Warning] " + clean);
            lastLoggedServerWarning = clean;
            serverWarningLoggedAt = nowMs;
        }
    }

    // The command roots behind command-allowlist

    private File ranRootsFile() {
        return new File(platform.dataFolder(), "command-roots.txt");
    }

    private void loadRanRoots() {
        File f = ranRootsFile();
        if (!f.isFile()) return;
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String root = CommandSafety.allowRoot(line.trim());
                if (!root.isEmpty()) ranRoots.add(root);
            }
        } catch (Exception e) {
            // Only a hint for the owner; the next command that runs starts it again.
            log().fine("Could not read " + f.getName() + ": " + e.getMessage());
        }
    }

    // Called on the dispatch thread after a command is handed to the console. Writes only
    // when the set grew, which after the first few sales is never, and off that thread.
    void ranCommand(String run) {
        if (CommandSafety.isItemGive(run)) return; // always allowed, so never worth listing
        // Spelled the way the allowlist compares it (a plugin's namespace kept), so a root the
        // status line offers is one that, copied into command-allowlist, lets that command run.
        String root = CommandSafety.allowRoot(run.trim().split("\\s+", 2)[0]);
        if (root.isEmpty() || !ranRoots.add(root)) return;
        if (platform.isEnabled()) platform.async(this::saveRanRoots);
    }

    private synchronized void saveRanRoots() {
        try {
            File dir = platform.dataFolder();
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            Files.write(ranRootsFile().toPath(), new TreeSet<>(ranRoots), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log().fine("Could not write command-roots.txt: " + e.getMessage());
        }
    }

    // One line on what command-allowlist does here: what it lets through when on, and when
    // off, what this server has run since 3.7.2, as a starting point for the allowlist. It
    // misses whatever has not run yet, so the line tells the owner to check the dashboard.
    private void allowlistLines(List<String> out) {
        Set<String> allow = CommandSafety.allowRoots(config());
        if (!allow.isEmpty()) {
            line(out, "status-allowlist-on", "&eCommand allowlist: &aon &7(runs only: &f{roots}&7)",
                    "{roots}", String.join(", ", new TreeSet<>(allow)));
        } else if (ranRoots.isEmpty()) {
            line(out, "status-allowlist-off-none", "&eCommand allowlist: &7off &7(no commands recorded here since 3.7.2 yet)");
        } else {
            line(out, "status-allowlist-off", "&eCommand allowlist: &7off &7- commands run here since 3.7.2: "
                    + "&f[{roots}] &7(products not sold since then, take-backs that have not run and menu "
                    + "buttons nobody has clicked are missing; check your dashboard before copying this "
                    + "into command-allowlist)",
                    "{roots}", String.join(", ", new TreeSet<>(ranRoots)));
        }
    }

    // Read by the placeholder frontends and status commands
    /**
     * The /kantopay status report as legacy-colored lines ("&a..."), same fields and same
     * messages.yml keys as the Spigot command, so an operator sees one shape everywhere.
     * {@code scope} names the platform in the title ("proxy", "mod").
     */
    public List<String> statusLines(String scope) {
        return statusLines(scope, true);
    }

    void setConnected(boolean next) {
        boolean prev = this.connected;
        this.connected = next;
        if (next) toldSetup.clear();
        if (prev != next && platform.isEnabled() && platform.hasShop()) {
            final List<ShopData.Menu> snap = shop.menus();
            platform.sync(() -> platform.onMenusUpdated(snap));
        }
    }

    public List<String> statusLines(String scope, boolean includeSensitive) {
        List<String> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        long last = poller.lastPollTime();
        String lastPoll = last > 0 ? ((now - last) / 1000) + "s ago" : "never";

        line(out, "status-title", "&6=== KantoPay Status &7(" + scope + ") &6===");
        String connLine = text("status-connected", "&eConnected: &f{connected}");
        if (connLine != null && !connLine.isEmpty()) {
            String rendered = Chat.fmt(connLine, "{connected}", connected ? "&aYes" : "&cNo");
            if (includeSensitive) {
                rendered += " &7(" + (testMode ? "TEST" : "LIVE") + " · stream: " + stream.statusSummary() + ")";
            }
            out.add(rendered);
        }
        if (connected || (storeName != null && !storeName.isEmpty() && !"?".equals(storeName))) {
            line(out, "status-store", "&eStore: &f{store} &7/ &eServer: &f{server}",
                    "{store}", storeName, "{server}", serverName);
        }
        if (!includeSensitive) {
            return out;
        }
        String update = updateLine();
        if (update != null) out.add(update);
        if (serverWarning != null) {
            line(out, "status-warning", "&cWarning: &e{warning}", "{warning}", serverWarning);
        }
        if (instanceLockWarning != null) {
            line(out, "status-lock-warning", "&cInstance lock: &e{warning}", "{warning}", instanceLockWarning);
        }
        if (poller.isSuspended()) {
            line(out, "status-suspended", "&cPoller SUSPENDED - bad API key (401). Fix the key and /kantopay reload.");
        }
        long backoffLeft = poller.backoffUntilMs() - now;
        StringBuilder q = new StringBuilder("&eQueue: &f")
                .append(poller.lastPollCount()).append(" pending &7· &f")
                .append(acks.size()).append(" unacked");
        if (acks.quarantinedSize() > 0) {
            q.append(" &7· &c").append(acks.quarantinedSize()).append(" quarantined");
        }
        q.append(" &7· &8poll ").append(lastPoll).append(" (").append(poller.lastPollStatus()).append(")");
        if (!poller.isSuspended() && backoffLeft > 0) {
            q.append(" &7· &ebackoff ").append(backoffLeft / 1000).append("s");
        }
        out.add(q.toString());
        KantoPayApi.Diagnosis d = poller.lastDiagnosis();
        if (d != null) {
            problemLines(out, d);
            out.add("&8Run &7/kp doctor &8for full diagnostics.");
        }
        return out;
    }

    /**
     * Pairs this server using a short one-time pairing code generated in the dashboard
     * ({@code POST /servers/claim}) OR saves a raw {@code kp_live_}/{@code kp_test_} API key,
     * then reloads.
     */
    public void setupWithCode(String rawCode, Consumer<String> reply) {
        String code = rawCode == null ? "" : rawCode.trim();
        if (code.isEmpty()) {
            platform.sync(() -> reply.accept(text("setup-usage",
                    "&cUsage: /kp setup <code> &7(get a one-time code at kantopay.com/dashboard/servers)")));
            return;
        }
        if (code.startsWith("kp_live_") || code.startsWith("kp_test_")) {
            if (code.length() < 16 || code.chars().anyMatch(Character::isWhitespace)) {
                String msg = Chat.fmt(text("setup-failed", "&cPairing failed: {reason}"),
                        "{reason}", "invalid API key format");
                platform.sync(() -> reply.accept(msg));
                return;
            }
            boolean envSet = api.hasEnvKey();
            boolean saved = platform.writeApiKey(code);
            if (envSet) {
                api.setRuntimeKeyOverride(code);
            }
            if (!saved && !envSet) {
                String msg = text("setup-key-manual",
                        "&eThis platform cannot write config.yml automatically. Set KANTOPAY_API_KEY or paste api-key into config.yml, then run /kantopay reload.");
                platform.sync(() -> reply.accept(msg));
                return;
            }
            String msg = saved
                    ? text("setup-key-saved",
                            "&aAPI key saved to config.yml &7(tip: delete/avoid pasting live keys in shared console logs - pairing codes are safer)&a; checking connection...")
                    : "&aAPI key activated for this session; checking connection...";
            platform.sync(() -> {
                reply.accept(msg);
                if (envSet) {
                    reply.accept("&eNote: &fKANTOPAY_API_KEY &eenv var is set - using your new key now, but unset/update &fKANTOPAY_API_KEY &ebefore restarting.");
                }
                reload(reply);
            });
            return;
        }
        platform.async(() -> {
            com.google.gson.JsonObject payload = new com.google.gson.JsonObject();
            payload.addProperty("code", code);
            payload.addProperty("mc_version", platform.mcVersion());
            payload.addProperty("plugin_version", platform.version());
            payload.addProperty("server_type", platform.serverType());
            KantoPayApi.Response res = api.requestAnonymous("POST", "/servers/claim", payload.toString());
            if (res.code != 200) {
                String why = KantoPayApi.statusText(res);
                if (res.code == 404) {
                    why = "pairing endpoint is not enabled on this API build";
                }
                final String msg = Chat.fmt(text("setup-failed", "&cPairing failed: {reason}"), "{reason}", why);
                platform.sync(() -> reply.accept(msg));
                return;
            }
            try {
                com.google.gson.JsonObject json = gson.fromJson(res.body, com.google.gson.JsonObject.class);
                String apiKey = KantoPayApi.optString(json, "api_key", "");
                String srv = KantoPayApi.optString(json, "server_name", "server");
                String store = KantoPayApi.optString(json, "store_name", "store");
                if (apiKey.isEmpty()) {
                    String msg = Chat.fmt(text("setup-failed", "&cPairing failed: {reason}"),
                            "{reason}", "API returned no api_key");
                    platform.sync(() -> reply.accept(msg));
                    return;
                }
                boolean envSet = api.hasEnvKey();
                boolean saved = platform.writeApiKey(apiKey);
                if (envSet) {
                    api.setRuntimeKeyOverride(apiKey);
                }
                if (!saved && !envSet) {
                    String msg = Chat.fmt(text("setup-manual",
                                    "&ePaired &f{store} &7(&f{server}&7), but this platform cannot write config.yml automatically. Check KANTOPAY_API_KEY or configure api-key manually."),
                            "{store}", store, "{server}", srv);
                    platform.sync(() -> reply.accept(msg));
                    return;
                }
                String msg = saved
                        ? Chat.fmt(text("setup-ok",
                                        "&aPaired with &f{store} &7(&f{server}&7). Key saved; checking connection..."),
                                "{store}", store, "{server}", srv)
                        : Chat.fmt("&aPaired with &f{store} &7(&f{server}&7). Key activated for this session; checking connection...",
                                "{store}", store, "{server}", srv);
                platform.sync(() -> {
                    reply.accept(msg);
                    if (envSet) {
                        reply.accept("&eNote: &fKANTOPAY_API_KEY &eenv var is set - using your new key now, but unset/update &fKANTOPAY_API_KEY &ebefore restarting.");
                    }
                    reload(reply);
                });
            } catch (Exception e) {
                String msg = Chat.fmt(text("setup-failed", "&cPairing failed: {reason}"),
                        "{reason}", "could not read pairing response");
                platform.sync(() -> reply.accept(msg));
            }
        });
    }

    /**
     * Runs an async self-diagnostic suite and returns legacy-formatted report lines on the game thread.
     */
    public void doctorLines(Consumer<List<String>> callback) {
        platform.async(() -> {
            List<String> out = new ArrayList<>();
            line(out, "doctor-title", "&6=== KantoPay Doctor ===");
            String mc = platform.mcVersion();
            out.add("&ePlatform: &f" + platform.serverType()
                    + (mc != null && !mc.isEmpty() ? " " + mc : "")
                    + " &7(plugin v" + platform.version() + ", Java " + System.getProperty("java.version") + ")");
            KantoPayApi.Diagnosis kd = api.keyDiagnosis();
            if (kd != null) {
                line(out, "status-symptom", "&cSymptom: &f{v}", "{v}", kd.symptom);
                line(out, "status-source", "&cSource:  &f{v}", "{v}", kd.source.replaceAll("\\s*\\n\\s*", " | "));
                out.add("&eKey: &c" + kd.problem + " &7(" + api.keySource() + ")");
                out.add("&aFix: &f" + kd.fix);
            } else {
                out.add("&eKey: &aOK &7(" + (testMode ? "test" : "live") + " via " + api.keySource() + ")");
                long t0 = System.currentTimeMillis();
                KantoPayApi.Response info = api.request("GET", "/rewards/info", null);
                long ms = System.currentTimeMillis() - t0;
                if (info.code == 200) {
                    out.add("&eAPI /rewards/info: &a200 OK &7(" + ms + "ms)");
                    try {
                        JsonObject obj = gson.fromJson(info.body, JsonObject.class);
                        recordServerWarning(obj);
                    } catch (Exception ignored) {
                    }
                    if (serverWarning != null) {
                        out.add("&cWarning: &e" + serverWarning);
                    }
                } else {
                    KantoPayApi.Diagnosis d = info.error != null
                            ? api.diagnoseError(info.error, "GET", "/rewards/info")
                            : api.diagnose(info.code, info.body, "GET", "/rewards/info", info.requestId);
                    line(out, "status-symptom", "&cSymptom: &f{v}", "{v}", d.symptom);
                    line(out, "status-source", "&cSource:  &f{v}", "{v}", d.source.replaceAll("\\s*\\n\\s*", " | "));
                    out.add("&eAPI /rewards/info: &c" + d.symptom + " &7- " + d.problem);
                    out.add("&aFix: &f" + d.fix);
                }
            }
            if (instanceLockWarning != null) {
                out.add("&cInstance lock: &e" + instanceLockWarning);
            } else if (instanceLock != null) {
                out.add("&eInstance lock: &aOK (exclusive)");
            }
            long now = System.currentTimeMillis();
            long last = poller.lastPollTime();
            String lastPoll = last > 0 ? ((now - last) / 1000) + "s ago" : "never";
            line(out, "status-mode", "&eMode: &f{mode}", "{mode}", testMode ? "TEST (no real money)" : "LIVE");
            line(out, "status-sse", "&eLive stream: &f{sse}", "{sse}", stream.statusSummary());
            line(out, "status-poller", "&ePoller running: &f{running}", "{running}", poller.isRunning() ? "Yes" : "No");
            long backoffLeft = poller.backoffUntilMs() - now;
            if (backoffLeft > 0) {
                line(out, "status-backoff", "&eBacking off: &f{seconds}s left ({failures} consecutive failure(s))",
                        "{seconds}", String.valueOf(backoffLeft / 1000),
                        "{failures}", String.valueOf(poller.consecutiveFailures()));
            }
            line(out, "status-lastpoll", "&eLast poll: &f{lastpoll}", "{lastpoll}", lastPoll);
            line(out, "status-lastpollstatus", "&eLast poll status: &f{status}", "{status}", poller.lastPollStatus());
            line(out, "status-pending-fetched", "&ePending fetched last poll: &f{count}",
                    "{count}", String.valueOf(poller.lastPollCount()));
            line(out, "status-awaiting-ack", "&eAwaiting acknowledgment: &f{count}",
                    "{count}", String.valueOf(acks.size()));
            if (acks.quarantinedSize() > 0) {
                line(out, "status-quarantined-ack", "&eQuarantined acks: &c{count}",
                        "{count}", String.valueOf(acks.quarantinedSize()));
            }
            allowlistLines(out);
            if (platform.hasShop()) {
                out.add("&eShop cache: &f" + shop.cacheStatus());
            }
            out.add("&eSafety: &fallowlist=" + CommandSafety.allowRoots(config()).size()
                    + ", denylist=" + CommandSafety.denyRoots(config()).size()
                    + ", blocked-groups=" + CommandSafety.blockedGroups(config()).size());
            out.add("&eCrossplay/Floodgate: &finstalled=" + Floodgate.installed()
                    + ", detection=" + crossplay.enabled());
            String dyn = platform.dynamicCommandPlugin();
            if (dyn != null && !dyn.isEmpty()) {
                out.add("&eDynamic commands: &f" + dyn + " (CommandMap bypass active)");
            }
            platform.sync(() -> callback.accept(out));
        });
    }

    // "This server runs X, the current version is Y", or null while this build is current or
    // the line is silenced. One line for /kantopay status and for staff, in the console's words.
    String updateLine() {
        String latest = updates.available;
        if (latest == null) return null;
        // A messages.yml written before the link existed has no {url}, and an owner's own
        // wording is kept as written, so without this most servers would never see it: the link
        // is the useful half of the line.
        String t = text("status-update",
                "&6Update needed: &fthis server runs KantoPay {running}, the current version is {latest}. Download: &f{url}");
        if (t == null || t.isEmpty()) return null;   // "" still silences it
        if (!t.contains("{url}")) t += " &7Download: &f{url}";
        return Chat.fmt(t, "{latest}", latest, "{running}", platform.version(), "{url}", updates.downloadUrl());
    }

    // True the first time this player is told about the newer build that is out now.
    boolean firstTimeTold(String name) {
        return toldUpdate.add(name.toLowerCase(java.util.Locale.ROOT) + "|" + updates.available);
    }

    String staffWarningLine() {
        String w = instanceLockWarning != null ? instanceLockWarning : serverWarning;
        if (w == null || w.isEmpty()) return null;
        String t = text("staff-warning-notice", "&8[&6KantoPay&8] &cWarning: &e{warning}");
        if (t == null || t.isEmpty()) return null;
        return Chat.fmt(t, "{warning}", w);
    }

    String setupNudgeLine() {
        if (connected) return null;
        if (poller.lastDiagnosis() == null && api.hasKey()) return null;
        return "&8[&6KantoPay&8] &eNot connected yet &7- run &f/kp setup <code> &7to link this server.";
    }

    boolean firstTimeToldSetup(String name) {
        if (name == null || name.isEmpty()) return false;
        if (toldSetup.size() > 2000) toldSetup.clear();
        return toldSetup.add(name.toLowerCase(java.util.Locale.ROOT));
    }

    boolean firstTimeToldWarning(String name, String warningLine) {
        if (name == null || warningLine == null) return false;
        if (toldWarning.size() > 2000) toldWarning.clear();
        return toldWarning.add(name.toLowerCase(java.util.Locale.ROOT) + "|" + warningLine);
    }

    // What /kantopay reload says after its handshake: the store and server the key connected
    // as, or the same Problem and Fix lines /kantopay status shows.
    List<String> connectionLines() {
        List<String> out = new ArrayList<>();
        KantoPayApi.Diagnosis d = poller.lastDiagnosis();
        if (d != null) {
            problemLines(out, d);
        } else if (connected) {
            line(out, "reload-connected", "&aConnected to {store} as {server}.",
                    "{store}", storeName, "{server}", serverName);
        } else {
            line(out, "status-connected", "&eConnected: &f{connected}", "{connected}", "No");
        }
        return out;
    }

    private void problemLines(List<String> out, KantoPayApi.Diagnosis d) {
        line(out, "status-problem", "&cProblem: &f{v}", "{v}", d.briefProblem);
        line(out, "status-fix", "&aFix:     &f{v}", "{v}", d.briefFix);
    }

    private void line(List<String> out, String key, String def, String... pairs) {
        String t = text(key, def);
        if (t == null || t.isEmpty()) return; // an empty template silences that line
        out.add(Chat.fmt(t, pairs));
    }

    public boolean isConnected() { return connected; }
    public boolean isTestMode() { return testMode; }
    public String getSseState() { return stream.placeholderState(); }
    public boolean isSuspended() { return poller.isSuspended(); }
    public String getStoreName() { return storeName; }
    public String getServerName() { return serverName; }
    public String getLastPollStatus() { return poller.lastPollStatus(); }
    public int getPendingAckCount() { return acks.size(); }
    public int getQuarantinedAckCount() { return acks.quarantinedSize(); }
    public int getConsecutiveFailures() { return poller.consecutiveFailures(); }
    public String getServerWarning() { return serverWarning; }
}
