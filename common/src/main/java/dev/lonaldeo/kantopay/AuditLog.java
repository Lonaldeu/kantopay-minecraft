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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Append-only local delivery log next to pending-acks.json. Format follows the file
 * extension: .log/.txt (text), .json (JSONL), or .db/.sqlite (SQLite when JDBC exists,
 * otherwise text fallback). All disk and SQLite operations run on a single serialized
 * background daemon thread so the server main thread never blocks on fsync or rotation.
 */
final class AuditLog {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int RECENT_CAP = 45;
    private static final int QUEUE_CAP = 2048;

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
    private final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>(QUEUE_CAP);
    private final Object workerLock = new Object();
    private final AtomicLong lastDropWarnMs = new AtomicLong(0L);

    private Thread worker;
    private volatile boolean accepting = false;
    private volatile boolean workerRunning = false;
    private volatile String activeSignature = "";
    private volatile long generation = 0L;

    // Owned exclusively by the writer thread.
    private Mode mode = Mode.OFF;
    private File file;
    private Writer writer;
    private Connection db;
    private PreparedStatement insert;
    private long writtenBytes;
    private int maxMb = 10;

    AuditLog(KantoPayCore core) {
        this.core = core;
    }

    private enum Mode { OFF, TEXT, JSON, SQLITE }

    String currentSignature() {
        if (core == null) return "";
        Platform.Config cfg = core.config();
        boolean en = cfg.getBoolean("audit.enabled", true);
        String name = cfg.getString("audit.file", "audit.log");
        if (name == null || name.trim().isEmpty()) name = "audit.log";
        name = new File(name.trim()).getName();
        int mb = cfg.getInt("audit.max-mb", 10);
        return en + "|" + name + "|" + mb;
    }

    void open() {
        if (core == null) return;
        Platform.Config cfg = core.config();
        boolean enabled = cfg.getBoolean("audit.enabled", true);
        String rawName = cfg.getString("audit.file", "audit.log");
        if (rawName == null || rawName.trim().isEmpty()) rawName = "audit.log";
        // A path, not just a name, would let a delivery write outside the plugin folder.
        final String name = new File(rawName.trim()).getName();
        final int configuredMaxMb = cfg.getInt("audit.max-mb", 10);
        final File folder = core.platform.dataFolder();
        final String sig = enabled + "|" + name + "|" + configuredMaxMb;
        activeSignature = sig;

        if (!enabled) {
            close();
            return;
        }

        final long gen;
        synchronized (workerLock) {
            gen = ++generation;
            accepting = true;
            ensureWorkerLocked();
        }
        enqueueControl(() -> {
            if (gen != generation) return;
            openOnWorker(folder, name, configuredMaxMb);
        });
    }

    void close() {
        final long gen;
        final Thread activeWorker;
        synchronized (workerLock) {
            gen = ++generation;
            accepting = false;
            activeSignature = "";
            activeWorker = worker;
            if (activeWorker == null || !workerRunning) {
                return;
            }
        }
        final CountDownLatch done = new CountDownLatch(1);
        Runnable closer = () -> {
            try {
                if (gen == generation) {
                    closeOnWorker();
                }
            } finally {
                done.countDown();
            }
        };
        if (!queue.offer(closer)) {
            queue.clear();
            queue.offer(closer);
        }
        try {
            // Brief non-blocking grace window so fast local closes complete cleanly
            // without ever stalling the main thread on slow SQLite checkpoints.
            done.await(50L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    void flushForTest() {
        synchronized (workerLock) {
            if (worker == null || !workerRunning) return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        if (queue.offer(latch::countDown)) {
            try {
                latch.await(5L, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void ensureWorkerLocked() {
        if (worker != null && worker.isAlive() && workerRunning) return;
        workerRunning = true;
        Thread t = new Thread(this::workerLoop, "kantopay-audit");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private void workerLoop() {
        try {
            while (true) {
                Runnable task = queue.poll(5L, TimeUnit.SECONDS);
                if (task == null) {
                    synchronized (workerLock) {
                        if (queue.isEmpty() && !accepting) {
                            closeOnWorker();
                            workerRunning = false;
                            worker = null;
                            return;
                        }
                    }
                    continue;
                }
                try {
                    task.run();
                } catch (Throwable ignored) {
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            closeOnWorker();
            synchronized (workerLock) {
                workerRunning = false;
                if (Thread.currentThread() == worker) {
                    worker = null;
                }
            }
        }
    }

    private void enqueueControl(Runnable r) {
        if (!queue.offer(r)) {
            warnDropped();
        }
    }

    private void enqueueWrite(Runnable r) {
        if (!accepting) return;
        if (!queue.offer(r)) {
            warnDropped();
        }
    }

    private void warnDropped() {
        if (core == null) return;
        long now = System.currentTimeMillis();
        long prev = lastDropWarnMs.get();
        if (now - prev >= 30_000L && lastDropWarnMs.compareAndSet(prev, now)) {
            core.log().warning("Audit trail queue full (" + QUEUE_CAP + " entries); dropping excess entries to protect memory.");
        }
    }

    // Recording

    void record(Delivery d, boolean delivered, String error, String run) {
        String status = (d.testMode ? "TEST-" : "")
                + (d.revoke ? (delivered ? "REVOKED" : "REVOKE-FAILED") : (delivered ? "DELIVERED" : "FAILED"));
        String reason = d.revoke ? (error == null ? d.reason : d.reason + ": " + error) : error;
        String now = LocalDateTime.now().format(STAMP);
        recordRecent(now, status, d.testMode, d.player, d.label(), d.price, run, reason, !delivered);
        final long epochMs = System.currentTimeMillis();
        final String player = d.player;
        final String label = d.label();
        final String price = d.price;
        final String id = d.id;
        final String tx = d.transaction;
        final boolean test = d.testMode;
        final long gen = generation;
        enqueueWrite(() -> {
            if (gen != generation) return;
            writeOnWorker(now, epochMs, status, test, player, label, price, id, tx, run, reason);
        });
    }

    void recordStaffTest(String actor, String target, String command, boolean ok, String error) {
        String reason = ok ? error : (error == null ? "command threw" : error);
        String now = LocalDateTime.now().format(STAMP);
        String product = "(test-delivery by " + actor + ")";
        recordRecent(now, "STAFF-TEST", true, target, product, null, command, reason, !ok);
        final long epochMs = System.currentTimeMillis();
        final long gen = generation;
        enqueueWrite(() -> {
            if (gen != generation) return;
            writeOnWorker(now, epochMs, "STAFF-TEST", true, target, product, null, "staff-test", null, command, reason);
        });
    }

    private void recordRecent(String now, String status, boolean test, String player, String product,
                              String price, String command, String reason, boolean failed) {
        synchronized (recent) {
            recent.addFirst(new Entry(now, status, player, product, price, command, reason, test, failed));
            while (recent.size() > RECENT_CAP) {
                recent.removeLast();
            }
        }
    }

    java.util.List<Entry> recentDeliveries() {
        synchronized (recent) {
            return new java.util.ArrayList<>(recent);
        }
    }

    void recordItemOp(String actor, String op, String itemId, String detail, String transaction) {
        String now = LocalDateTime.now().format(STAMP);
        final long epochMs = System.currentTimeMillis();
        final long gen = generation;
        enqueueWrite(() -> {
            if (gen != generation) return;
            writeOnWorker(now, epochMs, op, false, actor, itemId, null, itemId, transaction, detail, null);
        });
    }

    // Worker-thread methods

    private void openOnWorker(File folder, String name, int configuredMaxMb) {
        closeOnWorker();
        this.maxMb = configuredMaxMb;
        String effectiveName = name;
        String ext = effectiveName.contains(".")
                ? effectiveName.substring(effectiveName.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)
                : "";
        Mode wanted = "json".equals(ext) ? Mode.JSON
                : ("db".equals(ext) || "sqlite".equals(ext) || "sqlite3".equals(ext)) ? Mode.SQLITE
                : Mode.TEXT;

        if (wanted == Mode.SQLITE && !sqliteAvailable()) {
            String fallback = effectiveName.substring(0, effectiveName.lastIndexOf('.')) + ".log";
            core.log().warning("audit.file is '" + effectiveName + "', but this server has no SQLite JDBC driver "
                    + "(Bukkit/Spigot/Paper bundle one; Velocity, Fabric, NeoForge and Forge do not). "
                    + "Writing plain text to '" + fallback + "' instead - rename audit.file to end in "
                    + ".log or .json to silence this.");
            effectiveName = fallback;
            wanted = Mode.TEXT;
        }

        file = new File(folder, effectiveName);
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                throw new java.io.IOException("could not create " + dir);
            }
            if (wanted == Mode.SQLITE) {
                openSqliteOnWorker();
            } else {
                writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8));
                writtenBytes = file.length();
            }
            mode = wanted;
            core.log().info("Audit trail: " + mode.name().toLowerCase(Locale.ROOT) + " -> " + file.getName());
        } catch (Throwable t) {
            closeOnWorker();
            core.log().warning("Audit trail disabled: could not open " + file + " (" + t + "). "
                    + "Deliveries still run and are still logged to the console.");
        }
    }

    private void closeOnWorker() {
        closeQuietly(insert, db);
        try {
            if (writer != null) writer.close();
        } catch (Throwable ignored) {
        }
        insert = null;
        db = null;
        writer = null;
        mode = Mode.OFF;
    }

    private void writeOnWorker(String now, long epochMs, String status, boolean test, String player,
                               String product, String price, String id, String transaction,
                               String command, String reason) {
        if (mode == Mode.OFF) return;
        try {
            maybeRotateOnWorker();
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
                    JsonObject o = new JsonObject();
                    o.addProperty("time", now);
                    o.addProperty("epoch", epochMs);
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
                        openSqliteOnWorker();
                    }
                    insert.setString(1, now);
                    insert.setLong(2, epochMs);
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
            core.log().warning("Audit trail write failed (" + t + "); disabling it until the next "
                    + "/kantopay reload. Deliveries are unaffected and still logged to the console.");
            closeOnWorker();
        }
    }

    private void maybeRotateOnWorker() throws Exception {
        if (writer == null || file == null || maxMb <= 0) return;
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
        return s == null || s.isEmpty() ? "-" : s.replace('|', '/').replace('\r', ' ').replace('\n', ' ');
    }

    private static boolean sqliteAvailable() {
        try {
            Class.forName("org.sqlite.JDBC", false, AuditLog.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void openSqliteOnWorker() throws Exception {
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
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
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
