package dev.lonaldeo.kantopay;

import java.io.File;
import java.util.List;

/**
 * Everything the delivery core needs from the server it runs on, and nothing more.
 *
 * Two implementations: the Spigot/Paper plugin (a backend server with a main thread,
 * inventories and console commands) and the Velocity plugin (a proxy: no world, no
 * inventories, fully asynchronous). The core is written once against this interface, so
 * the exactly-once delivery logic, backoff, diagnosis and stats cache are byte-for-byte
 * the same on both.
 *
 * Deliberately small. Add a method only when a second platform genuinely needs it.
 */
public interface Platform {

    // Identity & configuration

    Config config();

    Config messages();

    /**
     * celebrations.yml - written from the jar's copy on first run like messages.yml, and
     * re-read by {@link #reloadConfigs()}. An empty config (all defaults) when unreadable.
     */
    Config celebrations();

    /** Re-read config.yml, messages.yml and celebrations.yml from disk. */
    void reloadConfigs();

    File dataFolder();

    /** False once shutdown has begun; the core stops scheduling new work. */
    boolean isEnabled();

    String version();

    /**
     * The kind of server this is, in letters only (Paper, Spigot, Folia, Velocity, Fabric,
     * NeoForge, Forge): the "(Paper)" in the User-Agent every request carries.
     */
    String serverType();

    Log log();

    /* Scheduling
     * Delays are in Minecraft ticks (20/s) on both platforms, so the core's constants read
     * the same everywhere; a proxy converts to milliseconds internally. */

    void async(Runnable task);

    /**
     * Runs on the game thread on a server, or an async task on a proxy (where the core
     * serializes access with its own lock).
     */
    void sync(Runnable task);

    Task asyncLater(Runnable task, long delayTicks);

    void syncLater(Runnable task, long delayTicks);

    // Players

    boolean isOnline(String player);

    /** Free main-inventory slots, or -1 when this platform cannot know (a proxy). */
    int freeSlots(String player);

    /**
     * That player's UUID, or null when they are not online here. Its SHAPE is what tells a
     * Bedrock player apart on a server with no Floodgate of its own (see {@link Crossplay}),
     * so it is the id this server sees, never one looked up elsewhere.
     */
    String playerUuid(String player);

    List<String> onlinePlayerNames();

    /**
     * Chat to one player: MiniMessage when it looks like MiniMessage, else legacy
     * &amp;-codes. A no-op when the player is offline.
     */
    void sendMessage(String player, String text);

    /**
     * To every online player (and the console). Legacy "§"/"&amp;" codes, including hex in the
     * "§x§r§r§g§g§b§b" form {@link RichText} writes: rendered as hex where the server has it,
     * as the nearest legacy color where it does not (Bukkit before 1.16).
     */
    void broadcast(String legacyText);

    /** Best effort: a no-op on a proxy, and silently skipped for a name this version lacks. */
    void playSoundAll(String soundName);

    /**
     * Play one player's share of a celebration: title, fireworks at them, particles around them,
     * a sound only they hear. Everything best effort - whatever this platform or version cannot
     * show is skipped silently (a proxy has no world: title only), and a player who left is a
     * no-op. Text in {@code fx} is legacy "§" with "§x" hex, like {@link #broadcast}.
     *
     * May be called from any thread; the platform moves world work to where it must run (the
     * game thread, or on Folia that player's region), so it may happen a tick later.
     */
    void celebrate(String player, Celebrations.Effects fx);

    // Commands

    /**
     * The in-game audit trail: one line per recorded delivery to every online staff
     * member (Spigot/Velocity: permission kantopay.notify; mod loaders: op level 2).
     * Legacy "&" colors. Must be safe to call from the dispatch thread.
     */
    void notifyStaff(String legacyText);

    /** Whether this player is online and one of the staff {@link #notifyStaff} writes to. */
    boolean isStaff(String player);

    default boolean isAdmin(String player) {
        return isStaff(player);
    }

    default void sendSetupNudge(String player, String legacyText) {
        sendMessage(player, legacyText);
    }

    default void sendClickableCommand(String player, String legacyText, String command, String hover) {
        sendMessage(player, legacyText);
    }

    default void sendClickableUrl(String player, String legacyText, String url) {
        sendMessage(player, legacyText);
    }

    default void onGgWaveStart(String buyer, int seconds, String targetPlayerOnly) {
    }

    default void onGgWaveCheer(int count) {
    }

    default void onGgWaveEnd() {
    }

    default boolean needsStats() {
        return false;
    }

    default void onStatsUpdated() {
    }

    /**
     * Called once per recorded delivery, right after the audit trail is written. A
     * default no-op: only the Bukkit platform turns it into a public event other plugins
     * can listen to (KantoPayDeliveryEvent). Runs on the dispatch thread.
     */
    default void onDeliveryRecorded(String player, String product, String command, String transaction,
                                    boolean delivered, boolean testMode, String error) {
    }

    /**
     * Called once per recorded removal (a refund, a chargeback, an expiry), as
     * {@link #onDeliveryRecorded} is for a delivery. A default no-op: only the Bukkit platform
     * turns it into a public event (KantoPayRemovalEvent). Runs on the dispatch thread.
     */
    default void onRemovalRecorded(String player, String product, String command, String transaction,
                                   String reason, boolean removed, String error) {
    }

    /**
     * True on platforms that host interactive in-game shop menus and commands (Bukkit, mod servers).
     */
    default boolean hasShop() {
        return false;
    }

    /**
     * True when a placeholder frontend (PlaceholderAPI or MiniPlaceholders) is actually registered.
     */
    default boolean hasPlaceholders() {
        return false;
    }

    /**
     * Called on the game thread whenever the shop's cached menu list changes so platforms can
     * refresh dynamic top-level {@code /<command>} registrations.
     */
    default void onMenusUpdated(java.util.List<ShopData.Menu> menus) {
    }

    /**
     * Clears any temporary in-hand QR map held by {@code player} once payment delivers.
     */
    default void dismissQrMap(String player) {
    }

    /**
     * Called after every successful poll, off the game thread.
     */
    default void onHealthyPoll() {
    }

    /**
     * Short Minecraft version string (e.g. "1.21.4"), or empty when unknown
     * (e.g. a proxy or unit test).
     */
    default String mcVersion() {
        return "";
    }

    /**
     * Persists an API key (obtained via {@code /kantopay setup <code>}) into the platform's
     * config file. Returns true when saved and reloadable; false when not supported or read-only.
     */
    default boolean writeApiKey(String apiKey) {
        return false;
    }

    /**
     * Console command roots currently registered on this server/proxy (e.g. {@code lp}, {@code eco},
     * {@code give}), normalized to lowercase without leading slash. Used to flag dashboard typos.
     */
    default java.util.Collection<String> installedCommandRoots() {
        return java.util.Collections.emptyList();
    }

    /**
     * Persists {@code command-allowlist} into the platform's config file and reloads it.
     */
    default boolean writeCommandAllowlist(java.util.Collection<String> roots) {
        return false;
    }

    /**
     * True on region-threaded platforms (Folia) where player inventories cannot be inspected
     * from the global region thread.
     */
    default boolean requiresAsyncSlotCheck() {
        return false;
    }

    /**
     * Queries a player's free inventory slots safely for the platform's threading model and passes
     * the result to {@code callback} (-1 if offline or unsupported).
     */
    default void checkSlots(String playerName, java.util.function.IntConsumer callback) {
        callback.accept(freeSlots(playerName));
    }

    /**
     * Name of an enabled dynamic-command plugin (such as Skript, MyCommand, or CMI) whose
     * aliases are handled via {@code ServerCommandEvent} rather than Bukkit's {@code CommandMap},
     * or {@code null} if none is present.
     */
    default String dynamicCommandPlugin() {
        return null;
    }

    /**
     * Resolves a delivery's target username when a Bedrock player may have typed their bare
     * gamertag without the server's Floodgate prefix. Implementations must never call blocking
     * disk lookups (e.g. {@code Bukkit.getOfflinePlayer(String)}) on the main thread.
     */
    default String resolveDeliveryPlayer(String player, String floodgatePrefix) {
        return player;
    }

    /**
     * Why this server cannot run {@code command} at all, or null when it can. Asked before a
     * delivery is dispatched, so a command nothing here provides is reported as failed with
     * this reason (the seller sees it) instead of acknowledged as delivered after running
     * nothing. A platform that cannot look answers null, and the command runs as before.
     */
    String cannotRun(String command);

    /**
     * Runs a command as the console. The returned boolean is the command's own, which says
     * nothing reliable about whether a reward landed. Only a thrown exception counts as a
     * hard failure; an unknown command never gets this far (see cannotRun).
     */
    boolean dispatchConsole(String command);

    /**
     * Dispatches a command asynchronously when the platform must execute it on another world or
     * entity region thread (Folia item deliveries, Hytale multi-world items) and cannot know the
     * outcome synchronously without deadlocking. Returns {@code true} when execution was accepted
     * asynchronously and {@code onComplete(ok, errorMessage)} will be invoked once finished;
     * returns {@code false} when this platform handles commands synchronously via {@link #dispatchConsole}.
     */
    default boolean dispatchAsync(String command, java.util.function.BiConsumer<Boolean, String> onComplete) {
        return false;
    }

    /** True when the platform can display map-based QR Ph codes in a player's inventory. */
    default boolean supportsQrMaps() {
        return true;
    }

    /** Current online player count for 5-minute server snapshots. */
    default int onlinePlayerCount() {
        List<String> names = onlinePlayerNames();
        return names == null ? 0 : names.size();
    }

    /** Recent 1m/5m/15m server TPS when supported by the platform, else null. */
    default double[] recentTps() {
        return null;
    }

    /** Average tick duration in milliseconds (MSPT) when supported, else NaN. */
    default double averageMspt() {
        return Double.NaN;
    }

    /** Client locale tag (e.g. "en_us", "fil_ph") when available, never a player IP. */
    default String playerLocale(String player) {
        return null;
    }

    interface Config {
        String getString(String path, String def);

        boolean getBoolean(String path, boolean def);

        int getInt(String path, int def);

        double getDouble(String path, double def);

        /** Empty list when absent, never null. */
        List<String> getStringList(String path);

        /**
         * Why the file could not be read ("YAML error at line 12, column 10 (...)"), or null when
         * it was. An unreadable file answers every get with its default.
         */
        default String readError() {
            return null;
        }
    }

    interface Log {
        void info(String msg);

        void warning(String msg);

        void warning(String msg, Throwable t);

        void severe(String msg);

        void fine(String msg);
    }

    interface Task {
        void cancel();
    }
}
