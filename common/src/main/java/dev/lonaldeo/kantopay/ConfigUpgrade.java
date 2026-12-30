package dev.lonaldeo.kantopay;

import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Migrates config.yml, messages.yml, and celebrations.yml to the current layout using
 * top-level {@code config-version}, preserving user values and saving a backup.
 * Validates the output via {@code new Yaml().load(String)} (compatible with SnakeYAML 1.x/2.x).
 */
final class ConfigUpgrade {

    private ConfigUpgrade() {
    }

    static final String UNUSED = "Not used by KantoPay - check for a typo";
    static final String RETIRED_HEADING = "No longer used by KantoPay";

    // Top-level keys an older KantoPay shipped that no release reads any more (all from
    // messages.yml). An owner who has one never typed it, so it is not reported as a typo.
    private static final Set<String> RETIRED = new LinkedHashSet<>(Arrays.asList(
            "buy-usage", "buy-mode-mismatch", "pay-test-notice", "status-livemode", "status-testmode",
            "reload-config-api-hint"));

    /*
     * The reader for an owner's file. On Bukkit this is the server's SnakeYAML (the Bukkit jar
     * shades none), and before 2.0 a plain `new Yaml()` builds whatever class a "!!" tag names:
     * a messages.yml someone passed around could run code on the next start. 3.7.1 only ever
     * read these files through Bukkit's own safe loader. SafeConstructor has a no-argument
     * constructor in 1.x only, which is exactly where it is needed; 2.x refuses those tags by
     * itself. It is looked up beside the Yaml class in use, so a shaded copy finds its own.
     */
    static Yaml yaml() {
        try {
            String name = Yaml.class.getName();
            Class<?> safe = Class.forName(name.substring(0, name.lastIndexOf('.')) + ".constructor.SafeConstructor",
                    true, Yaml.class.getClassLoader());
            return new Yaml((org.yaml.snakeyaml.constructor.BaseConstructor) safe.getConstructor().newInstance());
        } catch (Exception | LinkageError e) {
            return new Yaml();
        }
    }

    // A key path the owner's file does not have (distinct from a key written with no value).
    private static final Object ABSENT = new Object();

    // A key with more than one built-in value (each command or platform has its own): it is
    // written as a comment, so the key stays missing and every place keeps reading its own.
    static final Object VARIES = new Object();

    /*
     * What KantoPay reads for a key the owner's file does not have, wherever that differs from
     * the shipped file: the default written in the code. Writing the shipped value there instead
     * would change the server, for example turn on titles and fireworks for an owner who deleted
     * those sections. Bukkit's config.yml is the one file with the jar's copy behind it, but only
     * for lists (getStringList has no default of its own), so lists are left out for it.
     * ConfigUpgradeTest reads the code's defaults and fails when this table no longer matches.
     */
    private static final Map<String, Map<String, Object>> BUILT_IN = new HashMap<>();

    static {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("api-key", "");
        config.put("reward-message", "");
        config.put("broadcast.message", "");
        config.put("broadcast.sound", "");
        config.put("command-denylist", Collections.emptyList());
        config.put("blocked-groups", Collections.emptyList());
        // Missing, it is whatever bar-char is, so no one value is right.
        config.put("placeholders.goal.bar-char-empty", VARIES);
        BUILT_IN.put("config.yml", config);

        Map<String, Object> messages = new LinkedHashMap<>();
        messages.put("redeliver-usage", VARIES);
        messages.put("menus-empty", "&7Nothing cached - not connected to the API. See &f/kantopay status&7 for why.");
        messages.put("status-title", VARIES);
        messages.put("item-need-id", VARIES);
        messages.put("item-give-usage", VARIES);
        BUILT_IN.put("messages.yml", messages);

        Map<String, Object> celebrations = new LinkedHashMap<>();
        for (String path : new String[]{"announcement.lines", "fireworks.colors", "gg-wave.words", "gg-wave.colors", "goal.lines"}) {
            celebrations.put(path, Collections.emptyList());
        }
        for (String path : new String[]{"announcement.sound", "title.title", "title.subtitle", "particles.type", "sound.name",
                "gg-wave.summary", "goal.title", "goal.subtitle", "goal.sound"}) {
            celebrations.put(path, "");
        }
        for (String path : new String[]{"title.enabled", "fireworks.enabled", "gg-wave.enabled"}) {
            celebrations.put(path, false);
        }
        celebrations.put("particles.count", 30);
        BUILT_IN.put("celebrations.yml", celebrations);
    }

    /** The {@link #BUILT_IN} values for one file; jarDefaults when the server reads the jar's copy behind it. */
    static Map<String, Object> builtIn(String fileName, boolean jarDefaults) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> all = BUILT_IN.get(fileName);
        if (all == null) return out;
        for (Map.Entry<String, Object> e : all.entrySet()) {
            if (!(jarDefaults && e.getValue() instanceof List)) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    // What the shipped files are made of: "key: value  # comment", "key:" opening a section or
    // a block list, and "- item". A shipped file that needs more than this is refused (and the
    // owner's file left alone) rather than guessed at; the unit tests run every shipped file.
    private static final Pattern KEY = Pattern.compile("( *)([A-Za-z0-9_][A-Za-z0-9_-]*):(?=\\s|$).*");
    private static final Pattern ITEM = Pattern.compile("( *)-(?=\\s|$).*");
    // Strings that read back as the same string when written without quotes. Words YAML 1.1
    // reads as booleans or null are quoted, and so is anything starting with a digit or a sign.
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)y|n|yes|no|true|false|on|off|null|~");

    /** The outcome of one upgrade: the new text, and what in the old file KantoPay does not read. */
    static final class Result {
        String text;
        final List<String> unknownTopLevel = new ArrayList<>();
        final List<String> unknownNested = new ArrayList<>();
        // Keys the old file did not have that keep KantoPay's built-in value, not the shipped one.
        final List<String> keptBuiltIn = new ArrayList<>();
        // The value every shipped key path must have after the upgrade.
        private final Map<String, Object> expected = new LinkedHashMap<>();
        private final Map<?, ?> owner;

        private Result(Map<?, ?> owner) {
            this.owner = owner;
        }

        /** Null when {@code text} parses to exactly the values the upgrade promised, else what differs. */
        String mismatch(String text) {
            Object parsed;
            try {
                parsed = yaml().load(text);
            } catch (Exception e) {
                return "the new file does not parse: " + YamlConfig.describe(e);
            }
            if (!(parsed instanceof Map)) return "the new file is not a set of settings";
            Map<?, ?> root = (Map<?, ?>) parsed;
            for (Map.Entry<String, Object> e : expected.entrySet()) {
                if (!Objects.equals(lookup(root, e.getKey()), e.getValue())) return e.getKey() + " would change";
            }
            for (Map.Entry<?, ?> e : owner.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (!unknownTopLevel.contains(key)) continue;
                if (!root.containsKey(e.getKey()) || !Objects.equals(root.get(e.getKey()), e.getValue())) {
                    return key + " would change";
                }
            }
            return null;
        }
    }

    // On disk

    /**
     * Upgrade {@code path} against the shipped {@code template} (the jar resource; closed here),
     * if it is older. {@code jarDefaults}: the server reads the jar's copy of this file behind the
     * owner's (Bukkit's config.yml). Never throws: whatever goes wrong, the original stays as it was.
     */
    static Integer fastConfigVersion(String text) {
        if (text == null || text.isEmpty()) return null;
        int found = 0;
        Integer value = null;
        int start = 0;
        int len = text.length();
        while (start <= len) {
            int nl = text.indexOf('\n', start);
            int end = nl < 0 ? len : nl;
            int trimEnd = end > start && text.charAt(end - 1) == '\r' ? end - 1 : end;
            if (trimEnd > start) {
                char first = text.charAt(start);
                if (first != ' ' && first != '\t' && first != '#') {
                    int colon = text.indexOf(':', start);
                    if (colon > start && colon < trimEnd) {
                        // A block scalar on any top-level key could contain a literal
                        // "config-version: N" line at column 0 - fall back to full parse.
                        int v = colon + 1;
                        while (v < trimEnd && (text.charAt(v) == ' ' || text.charAt(v) == '\t')) v++;
                        if (v < trimEnd && (text.charAt(v) == '|' || text.charAt(v) == '>')) {
                            return null;
                        }
                        String key = text.substring(start, colon);
                        if ("config-version".equals(key)) {
                            int numStart = v;
                            while (v < trimEnd && Character.isDigit(text.charAt(v))) v++;
                            if (v == numStart) return null;
                            int tail = v;
                            while (tail < trimEnd && (text.charAt(tail) == ' ' || text.charAt(tail) == '\t')) tail++;
                            if (tail < trimEnd && text.charAt(tail) != '#') return null;
                            try {
                                value = Integer.valueOf(text.substring(numStart, v));
                                found++;
                                if (found > 1) return null;
                            } catch (NumberFormatException ignored) {
                                return null;
                            }
                        }
                    }
                }
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        return found == 1 ? value : null;
    }

    static void run(Path path, InputStream template, String pluginVersion, boolean jarDefaults, Platform.Log log) {
        String name = String.valueOf(path.getFileName());
        Path file;
        String templateText;
        try (InputStream in = template) {
            if (in == null || !Files.isRegularFile(path)) return;
            // A symlink (one messages.yml shared by several servers) is upgraded where it really
            // lives; renaming over the link itself would turn it into a private copy.
            file = path.toRealPath();
            templateText = utf8(readAll(in));
        } catch (Exception e) {
            return;
        }
        // Fast path: when both the existing file and shipped template declare a simple scalar
        // config-version and the file is already current, skip acquiring the OS file lock and
        // parsing two full YAML documents on startup/reload.
        try {
            String existing = utf8(Files.readAllBytes(file));
            Integer curVer = fastConfigVersion(existing);
            Integer tplVer = fastConfigVersion(templateText);
            if (curVer != null && tplVer != null && curVer >= tplVer) {
                return;
            }
        } catch (CharacterCodingException e) {
            warnOnce(log, file, name + " is not saved as UTF-8 text, so it was not moved to the new layout. It still works as it is.");
            return;
        } catch (Exception e) {
            return;
        }
        // Servers sharing one file through a symlink start together, and two /kantopay reload
        // on Velocity run at once. One upgrade at a time: inside this JVM by the monitor, and
        // between servers by a lock file beside the real file.
        synchronized (LOCK) {
            Path lockPath = file.resolveSibling(LOCK_FILE);
            FileChannel channel = null;
            try {
                channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                channel.lock();
            } catch (Exception e) {
                // A file system without locks: the upgrade still goes ahead, and the unique temp
                // file and the atomic move keep the file whole either way.
            }
            try {
                upgradeLocked(file, name, templateText, pluginVersion, builtIn(name, jarDefaults), log);
            } finally {
                if (channel != null) {
                    try {
                        channel.close();
                        // Removing it is safe: whoever takes a lock next reads the file again
                        // first, and finds it already upgraded.
                        Files.deleteIfExists(lockPath);
                    } catch (Exception ignored) {
                        // Another server still has it open; it goes when the last one is done.
                    }
                }
            }
        }
    }

    private static final Object LOCK = new Object();
    static final String LOCK_FILE = ".kantopay-upgrade.lock";

    private static void upgradeLocked(Path file, String name, String templateText, String pluginVersion,
                                      Map<String, Object> builtIn, Platform.Log log) {
        // Read only now, under the lock: another server sharing this file may have upgraded it
        // while this one waited, and then upgrade() finds it current and does nothing.
        String existing;
        try {
            existing = utf8(Files.readAllBytes(file));
        } catch (CharacterCodingException e) {
            // Decoding it anyway would turn each odd byte into a replacement character, and the
            // rewrite would then save the damage. The file loads as it always has.
            warnOnce(log, file, name + " is not saved as UTF-8 text, so it was not moved to the new layout. It still works as it is.");
            return;
        } catch (Exception e) {
            return;
        }
        Path tmp = null;
        Path backup = null;
        try {
            Result r;
            try {
                r = upgrade(templateText, existing, builtIn);
            } catch (Unparseable e) {
                // The usual read reports the broken line; that is the problem the owner needs to see.
                return;
            }
            if (r == null) return;
            // A name of its own: a second server writing a fixed name at the same moment would
            // write into the very file this one is about to move into place.
            tmp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".upgrading");
            Files.write(tmp, r.text.getBytes(StandardCharsets.UTF_8));
            try {
                // config.yml holds the API key; an owner who locked it to 600 keeps 600.
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(file));
            } catch (UnsupportedOperationException ignored) {
                // Windows: the new file takes the folder's permissions, as the old one did.
            }
            String problem = r.mismatch(utf8(Files.readAllBytes(tmp)));
            if (problem != null) throw new IllegalStateException(problem);
            Path saved = backupPath(file, pluginVersion);
            Files.copy(file, saved);
            backup = saved;
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            backup = null; // it is the owner's copy now
            // The check covers values; the owner's own comments are not carried over, so the log
            // names the old file as the place to find them.
            log.info("Updated " + name + " to the clearer " + pluginVersion + " layout, keeping the value of every setting. "
                    + "The old file, with any notes of your own, is kept as " + saved.getFileName() + ".");
            if (!r.keptBuiltIn.isEmpty()) {
                boolean one = r.keptBuiltIn.size() == 1;
                log.info(name + ": " + String.join(", ", r.keptBuiltIn) + (one ? " was" : " were")
                        + " not in your old file, so " + (one ? "it keeps" : "they keep")
                        + " the value KantoPay used before rather than the new default. Each is marked in the file.");
            }
            List<String> old = new ArrayList<>(r.unknownTopLevel);
            old.retainAll(RETIRED);
            List<String> typos = new ArrayList<>(r.unknownTopLevel);
            typos.removeAll(RETIRED);
            if (!old.isEmpty()) {
                log.info(name + ": " + String.join(", ", old) + (old.size() == 1 ? " is" : " are")
                        + " from an older KantoPay and no longer used. Kept at the end of the file under \""
                        + RETIRED_HEADING + "\"; safe to delete.");
            }
            if (!typos.isEmpty()) {
                log.warning(name + ": " + String.join(", ", typos) + (typos.size() == 1 ? " is" : " are")
                        + " not a KantoPay setting (a typo?). Kept exactly as written, at the end of the file under \"Not used by KantoPay\".");
            }
            if (!r.unknownNested.isEmpty()) {
                log.warning(name + ": " + String.join(", ", r.unknownNested) + (r.unknownNested.size() == 1 ? " is" : " are")
                        + " not a KantoPay setting (a typo?). Kept as a comment in its section; KantoPay uses the default there.");
            }
        } catch (Throwable e) {
            // Throwable: a server's own SnakeYAML that lacks something would surface as an Error,
            // and this must never stop the plugin from starting.
            warnOnce(log, file, "Could not move " + name + " to the new layout (" + e.getMessage() + "). "
                    + "It was left exactly as it was and still works as it is. To get the new layout, rename it, "
                    + "restart the server so a fresh " + name + " is written, then copy your settings into it.");
        } finally {
            try {
                // The move failed after the copy: without this, every reload would add another
                // numbered backup holding the API key, since a backup is never overwritten.
                if (backup != null) Files.deleteIfExists(backup);
                if (tmp != null) Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
                // A leftover .upgrading file is harmless; KantoPay never reads it.
            }
        }
    }

    // Startup and every /kantopay reload retry a file that cannot be upgraded; saying why once
    // per file is enough, as it keeps working as it is.
    private static final Set<Path> WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void warnOnce(Platform.Log log, Path file, String msg) {
        if (WARNED.add(file)) log.warning(msg);
    }

    // config.yml -> config.before-3.7.2.yml. A backup already there is never replaced: it may be
    // the only copy of an older file, so this one gets a number instead.
    static Path backupPath(Path file, String pluginVersion) {
        String name = String.valueOf(file.getFileName());
        String base = name.endsWith(".yml") ? name.substring(0, name.length() - 4) : name;
        String v = String.valueOf(pluginVersion).replaceAll("[^A-Za-z0-9._-]", "_");
        Path p = file.resolveSibling(base + ".before-" + v + ".yml");
        for (int n = 2; Files.exists(p); n++) p = file.resolveSibling(base + ".before-" + v + "-" + n + ".yml");
        return p;
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }

    // Strict: newDecoder() reports a malformed byte instead of replacing it.
    private static String utf8(byte[] bytes) throws CharacterCodingException {
        String s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return s.startsWith("﻿") ? s.substring(1) : s;
    }

    // The rewrite (pure)

    /** The owner's file does not parse as settings, so there is nothing safe to carry over. */
    static final class Unparseable extends Exception {
        Unparseable(String why) {
            super(why);
        }
    }

    private enum Kind { SECTION, SCALAR, BLOCK }

    // One key line of the shipped file.
    private static final class Node {
        String path;
        int line;
        int indent;
        Kind kind;
        int colonEnd;
        int valueFrom;
        int valueTo;        // the value's columns on the key line; equal when it has none
        boolean plain;      // written without quotes (a list: its first item)
        boolean flow;       // [a, b]
        int itemsFrom = -1; // a block list's "- item" lines
        int itemsTo = -1;
        int itemIndent;
        int end;            // a section's last line
        int childIndent = -1;
        final Set<String> children = new LinkedHashSet<>();
    }

    /**
     * The shipped {@code template} with the owner's values from {@code existing}, or null when
     * the existing file is already at the template's version. Throws {@link Unparseable} when the
     * existing file does not parse, and anything else when the upgrade cannot be made safely.
     */
    static Result upgrade(String template, String existing) throws Unparseable {
        return upgrade(template, existing, Collections.<String, Object>emptyMap());
    }

    /** As above, where {@code builtIn} is what KantoPay reads for a missing key (see {@link #builtIn}). */
    static Result upgrade(String template, String existing, Map<String, Object> builtIn) throws Unparseable {
        Object parsed;
        try {
            parsed = yaml().load(existing);
        } catch (Exception e) {
            throw new Unparseable(YamlConfig.describe(e));
        }
        if (parsed != null && !(parsed instanceof Map)) throw new Unparseable("not a set of settings");
        Map<?, ?> owner = parsed == null ? new LinkedHashMap<>() : (Map<?, ?>) parsed;
        Object t = yaml().load(template);
        if (!(t instanceof Map)) throw new IllegalArgumentException("the shipped file is not a set of settings");
        Map<?, ?> shipped = (Map<?, ?>) t;
        if (version(owner) >= version(shipped)) return null;

        String eol = existing.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(Arrays.asList(template.split("\r?\n", -1)));
        while (!lines.isEmpty() && lines.get(lines.size() - 1).trim().isEmpty()) lines.remove(lines.size() - 1);

        Set<String> top = new LinkedHashSet<>();
        List<Node> nodes = parseTemplate(lines, top);
        checkUnderstood(nodes, shipped);

        // Bukkit reads a key with a dot in its name as a path: "broadcast.enabled: true" sets
        // enabled inside broadcast, or is wiped by a broadcast: section after it. Velocity and the
        // mod loaders ignore it. No one layout keeps both readings, so such a file is left as it is.
        refuseDotted(owner, top, "");
        for (Node node : nodes) {
            Object v = node.kind == Kind.SECTION ? lookup(owner, node.path) : null;
            if (v instanceof Map) refuseDotted((Map<?, ?>) v, node.children, node.path + ".");
        }

        int n = lines.size();
        String[] replaced = new String[n];
        boolean[] dropped = new boolean[n];
        List<List<String>> after = new ArrayList<>();
        for (int i = 0; i < n; i++) after.add(new ArrayList<String>());

        Result r = new Result(owner);
        for (Node node : nodes) {
            if (node.kind == Kind.SECTION) continue;
            Object def = lookup(shipped, node.path);
            // The template's number always: it says which layout the file is now in.
            Object v = node.path.equals("config-version") ? ABSENT : lookup(owner, node.path);
            if (v == ABSENT && builtIn.containsKey(node.path)) {
                keepBuiltIn(node, builtIn.get(node.path), lines, replaced, r);
                continue;
            }
            if (v == ABSENT || Objects.equals(v, def)) {
                r.expected.put(node.path, def);
                continue;
            }
            if (v instanceof Map) throw new IllegalStateException(node.path + " is a section in your file, where KantoPay expects one value");
            r.expected.put(node.path, v);
            String line = lines.get(node.line);
            if (node.kind == Kind.BLOCK) {
                for (int i = node.itemsFrom; i <= node.itemsTo; i++) dropped[i] = true;
                if (v instanceof List && !((List<?>) v).isEmpty()) {
                    String pad = spaces(node.itemIndent);
                    for (Object item : (List<?>) v) after.get(node.line).add(pad + "- " + scalar(item, node.plain));
                    replaced[node.line] = withValue(line, node, "");
                } else {
                    replaced[node.line] = withValue(line, node, v == null ? "" : v instanceof List ? "[]" : scalar(v, node.plain));
                }
            } else {
                replaced[node.line] = withValue(line, node,
                        v == null ? "" : v instanceof List ? flow((List<?>) v, node.plain) : scalar(v, node.plain));
            }
        }

        // Unknown keys inside a known section: kept as comments where the section ends. Deepest
        // first, so a sub-section's notes sit above its parent's when both end on one line.
        for (int i = nodes.size() - 1; i >= 0; i--) {
            Node node = nodes.get(i);
            if (node.kind != Kind.SECTION) continue;
            Object v = lookup(owner, node.path);
            if (v == ABSENT || v == null) continue;
            if (!(v instanceof Map)) throw new IllegalStateException(node.path + " is one value in your file, where KantoPay expects a section");
            List<String> notes = new ArrayList<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                String key = String.valueOf(e.getKey());
                if (!node.children.contains(key)) flatten(node.path + "." + key, e.getValue(), notes, r.unknownNested);
            }
            if (notes.isEmpty()) continue;
            String pad = spaces(node.childIndent);
            List<String> at = after.get(node.end);
            at.add(pad + "# " + UNUSED + ". Kept from your old file as a comment:");
            for (String note : notes) at.add(pad + "# " + note);
        }

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (!dropped[i]) out.append(replaced[i] != null ? replaced[i] : lines.get(i)).append(eol);
            for (String extra : after.get(i)) out.append(extra).append(eol);
        }

        // Top-level keys the shipped file does not have: kept live, exactly as written, where the
        // owner will see them. The ones an older KantoPay shipped go first, under their own
        // heading: the owner never typed those, and "check for a typo" sent them looking for one.
        Map<Object, String> raw = null;
        String rule = "# ---------------------------------------------------------------------------";
        for (int pass = 0; pass < 2; pass++) {
            boolean headed = false;
            for (Object key : owner.keySet()) {
                if (key instanceof String && top.contains(key)) continue;
                if (RETIRED.contains(key) != (pass == 0)) continue;
                if (raw == null) raw = topLevelBlocks(existing);
                if (!headed) {
                    headed = true;
                    out.append(eol).append(rule).append(eol);
                    if (pass == 0) {
                        out.append("# ").append(RETIRED_HEADING).append(".").append(eol)
                                .append("# These were settings of an older KantoPay. Nothing reads them now. They are kept").append(eol)
                                .append("# exactly as they were, and are safe to delete.").append(eol);
                    } else {
                        out.append("# ").append(UNUSED).append(".").append(eol)
                                .append("# These were in your old file, but KantoPay does not read them. They are kept").append(eol)
                                .append("# exactly as you wrote them: correct the name, or delete them.").append(eol);
                    }
                    out.append(rule).append(eol);
                }
                String block = raw.get(key);
                if (block == null) throw new IllegalStateException("could not find where " + key + " is written");
                for (String l : block.split("\n", -1)) out.append(l).append(eol);
                r.unknownTopLevel.add(String.valueOf(key));
            }
        }

        r.text = out.toString();
        String problem = r.mismatch(r.text);
        if (problem != null) throw new IllegalStateException(problem);
        return r;
    }

    // A key the old file lacks, written with the value KantoPay read for it before and a note
    // saying so; the shipped value stays visible in the note (a list's items as comments).
    private static void keepBuiltIn(Node node, Object kept, List<String> lines, String[] replaced, Result r) {
        r.keptBuiltIn.add(node.path);
        String line = lines.get(node.line);
        for (int i = node.itemsFrom; i >= 0 && i <= node.itemsTo; i++) replaced[i] = commentOut(lines.get(i));
        if (kept == VARIES) {
            r.expected.put(node.path, ABSENT);
            replaced[node.line] = commentOut(line)
                    + "  # Not in your old file, so KantoPay keeps its built-in text here. Remove the first # to use this one.";
            return;
        }
        r.expected.put(node.path, kept);
        String value = kept instanceof List ? flow((List<?>) kept, node.plain) : scalar(kept, node.plain);
        replaced[node.line] = withValue(line, node, value)
                + "  # KantoPay kept its old built-in value, as your old file did not set this. The shipped default is "
                + (node.kind == Kind.BLOCK ? "the list below." : line.substring(node.valueFrom, node.valueTo));
    }

    private static String commentOut(String line) {
        int indent = indentOf(line);
        return line.substring(0, indent) + "# " + line.substring(indent);
    }

    private static void refuseDotted(Map<?, ?> map, Set<String> known, String prefix) {
        for (Object k : map.keySet()) {
            String key = String.valueOf(k);
            int dot = key.indexOf('.');
            if (dot > 0 && known.contains(key.substring(0, dot))) {
                throw new IllegalStateException(prefix + key + " is written as one name with a dot in it, which servers read in "
                        + "different ways; write it as " + key.substring(dot + 1) + ": indented under " + key.substring(0, dot) + ":");
            }
        }
    }

    static int version(Map<?, ?> root) {
        Object v = root.get("config-version");
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            return v == null ? 1 : Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static List<Node> parseTemplate(List<String> lines, Set<String> top) {
        List<Node> nodes = new ArrayList<>();
        Deque<Node> sections = new ArrayDeque<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (isNote(line)) continue;
            Matcher m = KEY.matcher(line);
            if (!m.matches()) throw new IllegalArgumentException("shipped line " + (i + 1) + " is not a simple setting");
            int indent = m.group(1).length();
            while (!sections.isEmpty() && sections.peek().indent >= indent) sections.pop();
            Node parent = sections.peek();
            Node node = new Node();
            node.line = i;
            node.indent = indent;
            node.path = parent == null ? m.group(2) : parent.path + "." + m.group(2);
            (parent == null ? top : parent.children).add(m.group(2));
            if (parent != null && parent.childIndent < 0) parent.childIndent = indent;
            node.colonEnd = m.end(2) + 1;
            int[] span = value(line, node.colonEnd, i);
            node.valueFrom = span[0];
            node.valueTo = span[1];
            int last = i;
            if (span[0] < span[1]) {
                node.kind = Kind.SCALAR;
                char c = line.charAt(span[0]);
                node.flow = c == '[';
                node.plain = node.flow ? firstItemPlain(line.substring(span[0] + 1)) : c != '"' && c != '\'';
            } else {
                int j = i + 1;
                while (j < lines.size() && isNote(lines.get(j))) j++;
                String next = j < lines.size() ? lines.get(j) : "";
                int nextIndent = indentOf(next);
                if (ITEM.matcher(next).matches() && nextIndent >= indent) {
                    node.kind = Kind.BLOCK;
                    node.itemIndent = nextIndent;
                    node.itemsFrom = j;
                    int k = j;
                    while (k + 1 < lines.size() && ITEM.matcher(lines.get(k + 1)).matches() && indentOf(lines.get(k + 1)) == nextIndent) k++;
                    node.itemsTo = k;
                    for (int x = j; x <= k; x++) {
                        int[] item = value(lines.get(x), nextIndent + 1, x);
                        if (x == j) node.plain = item[0] < item[1] && "\"'[".indexOf(lines.get(x).charAt(item[0])) < 0;
                    }
                    last = k;
                    i = k;
                } else if (!next.isEmpty() && nextIndent > indent) {
                    node.kind = Kind.SECTION;
                } else {
                    node.kind = Kind.SCALAR;
                }
            }
            for (Node s : sections) s.end = last;
            nodes.add(node);
            if (node.kind == Kind.SECTION) {
                node.end = i;
                sections.push(node);
            }
        }
        return nodes;
    }

    // Every setting SnakeYAML sees in the shipped file must be one this parser found, and the
    // other way round; otherwise a value could be put back in the wrong place.
    private static void checkUnderstood(List<Node> nodes, Map<?, ?> shipped) {
        Set<String> mine = new LinkedHashSet<>();
        for (Node node : nodes) if (node.kind != Kind.SECTION) mine.add(node.path);
        List<String> theirs = new ArrayList<>();
        flatten("", shipped, null, theirs);
        if (!mine.equals(new LinkedHashSet<>(theirs))) {
            throw new IllegalArgumentException("the shipped file's layout was not understood");
        }
    }

    // The [from, to) columns of the value after a key's colon (or a list item's dash), past which
    // only a comment may follow. from == to when there is no value.
    private static int[] value(String line, int start, int lineNo) {
        int i = start;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        if (i == line.length() || line.charAt(i) == '#') return new int[]{i, i};
        int from = i;
        char c = line.charAt(i);
        if (c == '"') {
            for (i++; i < line.length() && line.charAt(i) != '"'; i++) if (line.charAt(i) == '\\') i++;
            i++;
        } else if (c == '\'') {
            for (i++; i < line.length(); i++) {
                if (line.charAt(i) != '\'') continue;
                if (i + 1 < line.length() && line.charAt(i + 1) == '\'') i++;
                else break;
            }
            i++;
        } else if (c == '[') {
            char quote = 0;
            for (i++; i < line.length(); i++) {
                char d = line.charAt(i);
                if (quote != 0) {
                    if (d == '\\' && quote == '"') i++;
                    else if (d == quote) quote = 0;
                } else if (d == '"' || d == '\'') {
                    quote = d;
                } else if (d == ']') {
                    break;
                } else if (d == '[' || d == '{') {
                    i = line.length();
                }
            }
            i++;
        } else if ("{|>&*!%@`".indexOf(c) >= 0) {
            throw new IllegalArgumentException("shipped line " + (lineNo + 1) + " has a value this upgrade cannot carry over");
        } else {
            while (i < line.length() && !(line.charAt(i) == '#' && line.charAt(i - 1) == ' ')) i++;
            while (line.charAt(i - 1) == ' ') i--;
        }
        if (i > line.length()) throw new IllegalArgumentException("shipped line " + (lineNo + 1) + " has an unclosed value");
        int to = i;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        if (i < line.length() && line.charAt(i) != '#') {
            throw new IllegalArgumentException("shipped line " + (lineNo + 1) + " has more than one value");
        }
        return new int[]{from, to};
    }

    private static boolean firstItemPlain(String afterBracket) {
        String s = afterBracket.trim();
        return !s.isEmpty() && s.charAt(0) != '"' && s.charAt(0) != '\'' && s.charAt(0) != ']';
    }

    // The key line with its value swapped, any comment after it kept.
    private static String withValue(String line, Node node, String value) {
        String head = line.substring(0, node.colonEnd);
        String tail = line.substring(node.valueTo);
        if (node.valueFrom == node.valueTo) tail = tail.trim().isEmpty() ? "" : " " + tail.trim();
        else if (!tail.isEmpty() && tail.charAt(0) != ' ') tail = " " + tail;
        return value.isEmpty() ? (head + tail) : (head + " " + value + tail);
    }

    // One value, written so it reads back as exactly itself: a string in double quotes (bare
    // when the shipped line was bare and the string cannot be misread), a number or boolean as is.
    static String scalar(Object v, boolean plainOk) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return String.valueOf(v);
        if (!(v instanceof String)) throw new IllegalStateException("a " + v.getClass().getSimpleName() + " value cannot be written back");
        String s = (String) v;
        if (plainOk && PLAIN.matcher(s).matches() && !RESERVED.matcher(s).matches()) return s;
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': b.append("\\\\"); break;
                case '"': b.append("\\\""); break;
                case '\n': b.append("\\n"); break;
                case '\t': b.append("\\t"); break;
                case '\r': b.append("\\r"); break;
                default:
                    // Characters YAML does not allow written out raw.
                    if (c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == ' ' || c == ' ' || c == '﻿' || c >= '￾') {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }

    private static String flow(List<?> list, boolean plainOk) {
        StringBuilder b = new StringBuilder("[");
        for (Object item : list) {
            if (b.length() > 1) b.append(", ");
            b.append(scalar(item, plainOk));
        }
        return b.append(']').toString();
    }

    // Leaf paths under prefix: as "path: value" notes (for the comments), and as bare paths.
    private static void flatten(String path, Object v, List<String> notes, List<String> paths) {
        if (v instanceof Map && (!((Map<?, ?>) v).isEmpty() || notes == null)) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                flatten(path.isEmpty() ? String.valueOf(e.getKey()) : path + "." + e.getKey(), e.getValue(), notes, paths);
            }
            return;
        }
        paths.add(path);
        if (notes == null) return;
        String shown;
        try {
            shown = v == null ? "" : v instanceof List ? flow((List<?>) v, true) : scalar(v, true);
        } catch (RuntimeException e) {
            shown = String.valueOf(v);
        }
        notes.add(path + ":" + (shown.isEmpty() ? "" : " " + shown));
    }

    // Each top-level key of the owner's file -> its text as written: the key line and every
    // line under it, without the comments and blank lines that lead into the next key.
    private static Map<Object, String> topLevelBlocks(String existing) {
        Map<Object, String> blocks = new LinkedHashMap<>();
        String[] lines = existing.split("\r?\n", -1);
        int i = 0;
        while (i < lines.length) {
            if (!startsKey(lines[i])) {
                i++;
                continue;
            }
            int j = i + 1;
            while (j < lines.length && !startsKey(lines[j])) j++;
            int end = j;
            while (end > i + 1 && isNote(lines[end - 1])) end--;
            StringBuilder b = new StringBuilder();
            for (int k = i; k < end; k++) b.append(k > i ? "\n" : "").append(lines[k]);
            try {
                Object o = yaml().load(b.toString());
                if (o instanceof Map && ((Map<?, ?>) o).size() == 1) blocks.put(((Map<?, ?>) o).keySet().iterator().next(), b.toString());
            } catch (Exception ignored) {
                // Not a block on its own (an alias into another key, say): its key is reported as
                // not found and the upgrade is called off.
            }
            i = j;
        }
        return blocks;
    }

    private static boolean startsKey(String line) {
        if (line.isEmpty() || " \t#%".indexOf(line.charAt(0)) >= 0) return false;
        return !(line.startsWith("-") && (line.length() == 1 || line.charAt(1) == ' ' || line.startsWith("---")))
                && !line.startsWith("...");
    }

    private static boolean isNote(String line) {
        String t = line.trim();
        return t.isEmpty() || t.startsWith("#");
    }

    private static int indentOf(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        return i;
    }

    private static String spaces(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(' ');
        return b.toString();
    }

    private static Object lookup(Map<?, ?> root, String path) {
        Object cur = root;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map) || !((Map<?, ?>) cur).containsKey(part)) return ABSENT;
            cur = ((Map<?, ?>) cur).get(part);
        }
        return cur;
    }
}
