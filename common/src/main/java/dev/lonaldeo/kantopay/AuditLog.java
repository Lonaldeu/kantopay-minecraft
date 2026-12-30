package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Append-only local delivery log next to pending-acks.json. Format follows the file
 * extension: .log/.txt (text), .json (JSONL), or .db/.sqlite (SQLite when JDBC exists,
 * otherwise text fallback). Errors are logged once and never block acknowledgments.
 */
final class AuditLog {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int RECENT_CAP = 45;

    static final class Entry {
        final String time;
        final String status;
        final String player;
        final String product;
        final String price;
        final String command;
        final String reason;
        final boolean test;
        final boolean failed;

        Entry(String time, String status, String player, String product, String price,
              String command, String reason, boolean test, boolean failed) {
            this.time = time;
            this.status = status;
            this.player = player;
            this.product = product;
            this.price = price;
            this.command = command;
            this.reason = reason;
            this.test = test;
            this.failed = failed;
        }
    }

    private final KantoPayCore core;
    private final java.util.ArrayDeque<Entry> recent = new java.util.ArrayDeque<>(RECENT_CAP);

    private Mode mode = Mode.OFF;
    private File file;
    private Writer writer;      // text + json
    private Connection db;      // sqlite
    private PreparedStatement insert;
    private long writtenBytes;
    private int openEpoch = 0;

    AuditLog(KantoPayCore core) {
        this.core = core;
    }

    private enum Mode { OFF, TEXT, JSON, SQLITE }

    // Lifecycle - open on enable, reopen on reload, close on disable

    synchronized void open() {
        close();
        Platform.Config cfg = core.config();
        if (!cfg.getBoolean("audit.enabled", true)) {
            mode = Mode.OFF;
            return;
        }
        String name = cfg.getString("audit.file", "audit.log");
        if (name == null || name.trim().isEmpty()) name = "audit.log";
        // A path, not just a name, would let a delivery write outside the plugin folder;
        // the file always lives beside the plugin's own state.
        name = new File(name.trim()).getName();

        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        Mode wanted = "json".equals(ext) ? Mode.JSON
                : ("db".equals(ext) || "sqlite".equals(ext) || "sqlite3".equals(ext)) ? Mode.SQLITE
                : Mode.TEXT;

        if (wanted == Mode.SQLITE && !sqliteAvailable()) {
            String fallback = name.substring(0, name.lastIndexOf('.')) + ".log";
            core.log().warning("audit.file is '" + name + "', but this server has no SQLite JDBC driver "
                    + "(Bukkit/Spigot/Paper bundle one; Velocity, Fabric, NeoForge and Forge do not). "
                    + "Writing plain text to '" + fallback + "' instead - rename audit.file to end in "
                    + ".log or .json to silence this.");
            name = fallback;
            wanted = Mode.TEXT;
        }

        file = new File(core.platform.dataFolder(), name);
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                throw new java.io.IOException("could not create " + dir);
            }
            if (wanted == Mode.SQLITE) {
                mode = Mode.SQLITE;
                if (core.platform.isEnabled()) {
                    final int myEpoch = ++openEpoch;
                    final File target = file;
                    core.platform.async(() -> openSqliteAsync(target, myEpoch));
                    return;
                }
                openSqlite();
            } else {
                writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8));
                writtenBytes = file.length();
            }
            mode = wanted;
            core.log().info("Audit trail: " + mode.name().toLowerCase(Locale.ROOT) + " -> " + file.getName());
        } catch (Throwable t) {
            mode = Mode.OFF;
            core.log().warning("Audit trail disabled: could not open " + file + " (" + t + "). "
                    + "Deliveries still run and are still logged to the console.");
        }
    }

    synchronized void close() {
        openEpoch++;
        try {
            if (insert != null) insert.close();
        } catch (Throwable ignored) {
            // closing a broken handle is not worth reporting
        }
        try {
            if (db != null) db.close();
        } catch (Throwable ignored) {
        }
        try {
            if (writer != null) writer.close();
        } catch (Throwable ignored) {
        }
        insert = null;
        db = null;
        writer = null;
        mode = Mode.OFF;
    }

    // Recording

    /**
     * A real delivery, at the moment it is recorded (and therefore about to be acked). A removal
     * reads REVOKED or REVOKE-FAILED, with why it was taken back in the reason column.
     */
    synchronized void record(Delivery d, boolean delivered, String error, String run) {
        String status = (d.testMode ? "TEST-" : "")
                + (d.revoke ? (delivered ? "REVOKED" : "REVOKE-FAILED") : (delivered ? "DELIVERED" : "FAILED"));
        String reason = d.revoke ? (error == null ? d.reason : d.reason + ": " + error) : error;
        recordRecent(status, d.testMode, d.player, d.label(), d.price, run, reason, !delivered);
        write(status, d.testMode, d.player, d.label(), d.price, d.id, d.transaction, run, reason);
    }

    /**
     * A staff member's /kantopay test-delivery. It runs a command through the real
     * dispatch path without a purchase, so it belongs in the trail too - marked as
     * staff-run, never as a sale, with the operator's name as the actor.
     */
    synchronized void recordStaffTest(String actor, String target, String command, boolean ok, String error) {
        String reason = ok ? error : (error == null ? "command threw" : error);
        recordRecent("STAFF-TEST", true, target, "(test-delivery by " + actor + ")", null, command, reason, !ok);
        write("STAFF-TEST", true, target, "(test-delivery by " + actor + ")", null,
                "staff-test", null, command, reason);
    }

    private void recordRecent(String status, boolean test, String player, String product,
                              String price, String command, String reason, boolean failed) {
        String now = LocalDateTime.now().format(STAMP);
        recent.addFirst(new Entry(now, status, player, product, price, command, reason, test, failed));
        while (recent.size() > RECENT_CAP) {
            recent.removeLast();
        }
    }

    synchronized java.util.List<Entry> recentDeliveries() {
        return new java.util.ArrayList<>(recent);
    }

    /**
     * A catalog change: import, edit, delete, kit, or a give. Same trail as a delivery,
     * because "who added this item and when" is the other half of a chargeback argument.
     * {@code op} is the status column (ITEM-IMPORT, ITEM-EDIT, ITEM-DELETE, KIT-CREATE,
     * KIT-EDIT, ITEM-GIVE); the actor goes in the player column, and a give the delivery loop
     * ran carries the purchase's transaction.
     */
    synchronized void recordItemOp(String actor, String op, String itemId, String detail, String transaction) {
        write(op, false, actor, itemId, null, itemId, transaction, detail, null);
    }

    private void write(String status, boolean test, String player, String product, String price,
                       String id, String transaction, String command, String reason) {
        if (mode == Mode.OFF) return;
        String now = LocalDateTime.now().format(STAMP);
        try {
            maybeRotate();
            switch (mode) {
                case TEXT: {
                    String line = now + " | " + status + " | " + n(player) + " | " + n(product) + " | "
                            + n(price) + " | " + n(id) + " | " + n(transaction) + " | " + n(command)
                            + " | " + n(reason) + System.lineSeparator();
                    writer.write(line);
                    writer.flush();
                    writtenBytes += line.getBytes(StandardCharsets.UTF_8).length;
                    break;
                }
                case JSON: {
                    // Gson, not string concatenation: a product name or a command can contain
                    // a quote, and a half-escaped audit record is worse than none.
                    JsonObject o = new JsonObject();
                    o.addProperty("time", now);
                    o.addProperty("epoch", System.currentTimeMillis());
                    o.addProperty("status", status);
                    o.addProperty("test", test);
                    o.addProperty("player", player);
                    o.addProperty("product", product);
                    o.addProperty("price", price);
                    o.addProperty("id", id);
                    o.addProperty("transaction", transaction);
                    o.addProperty("command", command);
                    o.addProperty("reason", reason);
                    o.addProperty("server", core.serverName);
                    String line = o.toString() + System.lineSeparator();
                    writer.write(line);
                    writer.flush();
                    writtenBytes += line.getBytes(StandardCharsets.UTF_8).length;
                    break;
                }
                case SQLITE:
                    if (db == null || insert == null) {
                        openSqlite();
                    }
                    insert.setString(1, now);
                    insert.setLong(2, System.currentTimeMillis());
                    insert.setString(3, status);
                    insert.setInt(4, test ? 1 : 0);
                    insert.setString(5, player);
                    insert.setString(6, product);
                    insert.setString(7, price);
                    insert.setString(8, id);
                    insert.setString(9, transaction);
                    insert.setString(10, command);
                    insert.setString(11, reason);
                    insert.setString(12, core.serverName);
                    insert.executeUpdate();
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            // One report, then stop trying: a delivery must never fail because the audit
            // file is full, locked or on a dead disk.
            core.log().warning("Audit trail write failed (" + t + "); disabling it until the next "
                    + "/kantopay reload. Deliveries are unaffected and still logged to the console.");
            close();
        }
    }

    private void maybeRotate() throws Exception {
        if (writer == null || file == null) return;
        int maxMb = core.config().getInt("audit.max-mb", 10);
        if (maxMb <= 0) return;
        long limit = maxMb * 1024L * 1024L;
        if (writtenBytes < limit) return;
        writer.close();
        writer = null;
        File backup = new File(file.getParentFile(), file.getName() + ".1");
        if (file.exists()) {
            Files.move(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8));
        writtenBytes = 0L;
    }

    private static String n(String s) {
        return s == null || s.isEmpty() ? "-" : s.replace('|', '/').replace('\n', ' ');
    }

    // SQLite

    private static boolean sqliteAvailable() {
        try {
            Class.forName("org.sqlite.JDBC");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void openSqliteAsync(File target, int myEpoch) {
        Connection openedDb = null;
        PreparedStatement openedInsert = null;
        try {
            Class.forName("org.sqlite.JDBC");
            openedDb = DriverManager.getConnection("jdbc:sqlite:" + target.getAbsolutePath());
            initSqliteSchema(openedDb);
            openedInsert = prepareInsert(openedDb);
        } catch (Throwable t) {
            closeQuietly(openedInsert, openedDb);
            synchronized (this) {
                if (myEpoch != openEpoch || mode != Mode.SQLITE) return;
                mode = Mode.OFF;
            }
            core.log().warning("Audit trail disabled: could not open " + target + " (" + t + "). "
                    + "Deliveries still run and are still logged to the console.");
            return;
        }
        synchronized (this) {
            if (myEpoch != openEpoch || mode != Mode.SQLITE || db != null) {
                closeQuietly(openedInsert, openedDb);
                return;
            }
            db = openedDb;
            insert = openedInsert;
        }
        core.log().info("Audit trail: sqlite -> " + target.getName());
    }

    private void openSqlite() throws Exception {
        Class.forName("org.sqlite.JDBC");
        Connection openedDb = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try {
            initSqliteSchema(openedDb);
            PreparedStatement openedInsert = prepareInsert(openedDb);
            db = openedDb;
            insert = openedInsert;
        } catch (Exception e) {
            closeQuietly(null, openedDb);
            throw e;
        }
    }

    private static void initSqliteSchema(Connection conn) throws Exception {
        try (Statement s = conn.createStatement()) {
            // No unique index on delivery_id: one delivery can legitimately appear twice
            // (held, then delivered; or failed, then redelivered). The trail records
            // attempts, not final state.
            s.executeUpdate("CREATE TABLE IF NOT EXISTS deliveries ("
                    + "time TEXT NOT NULL, epoch INTEGER NOT NULL, status TEXT NOT NULL, "
                    + "test INTEGER NOT NULL, player TEXT, product TEXT, price TEXT, "
                    + "delivery_id TEXT, transaction_id TEXT, command TEXT, reason TEXT, server TEXT)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_deliveries_player ON deliveries(player)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_deliveries_epoch ON deliveries(epoch)");
        }
    }

    private static PreparedStatement prepareInsert(Connection conn) throws Exception {
        return conn.prepareStatement("INSERT INTO deliveries (time, epoch, status, test, player, "
                + "product, price, delivery_id, transaction_id, command, reason, server) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)");
    }

    private static void closeQuietly(PreparedStatement ps, Connection conn) {
        try {
            if (ps != null) ps.close();
        } catch (Throwable ignored) {
        }
        try {
            if (conn != null) conn.close();
        } catch (Throwable ignored) {
        }
    }
}
