package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An existing server's config files move to the shipped layout without losing a setting. The
 * owner file in most tests is the real config.yml of 3.5.3, as a seller who installed it then
 * would still have it.
 */
class ConfigUpgradeTest {

    // Looks like a key, is not one.
    private static final String DUMMY_KEY = "kp_live_dummy-key-for-the-upgrade-test";

    private static String resource(String name) {
        InputStream in = ConfigUpgradeTest.class.getResourceAsStream("/" + name);
        assertNotNull(in, name);
        try (Scanner s = new Scanner(in, "UTF-8")) {
            return s.useDelimiter("\\A").hasNext() ? s.next().replace("\r\n", "\n") : "";
        }
    }

    // The shipped file as the jar carries it. Without config-version 2 in it no existing server
    // would ever be upgraded, so a shipped file that loses the key fails here.
    private static int expectedVersion(String name) {
        if ("config.yml".equals(name)) return 6;
        return "celebrations.yml".equals(name) ? 2 : 3;
    }

    private static String shipped(String name) {
        String text = resource(name);
        int ver = expectedVersion(name);
        assertEquals(ver, parse(text).get("config-version"), name + " must ship config-version: " + ver);
        return text;
    }

    // The same file as a version-1 copy on disk.
    private static String withoutVersion(String text) {
        return text.replaceAll("(?m)^config-version:.*\\R?", "");
    }

    private static Map<?, ?> parse(String text) {
        return (Map<?, ?>) new Yaml().load(text);
    }

    private static Object at(Map<?, ?> root, String path) {
        Object cur = root;
        for (String p : path.split("\\.")) cur = cur instanceof Map ? ((Map<?, ?>) cur).get(p) : null;
        return cur;
    }

    // Edge cases

    // A key an older KantoPay shipped is not the owner's typo: it is kept, under its own heading.
    @Test
    void retiredKeyNotMarkedAsTypo() throws Exception {
        String template = shipped("messages.yml");
        String old = withoutVersion(template) + "\nbuy-usage: \"&cUsage: /buy <product>\"\nmy-own-line: \"hello\"\n";
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, old);
        assertEquals(Arrays.asList("buy-usage", "my-own-line"), r.unknownTopLevel);
        int retired = r.text.indexOf(ConfigUpgrade.RETIRED_HEADING);
        int typo = r.text.indexOf(ConfigUpgrade.UNUSED);
        assertTrue(retired > 0 && retired < r.text.indexOf("buy-usage:"), r.text);
        assertTrue(r.text.indexOf("buy-usage:") < typo && typo < r.text.indexOf("my-own-line:"), r.text);
        Map<?, ?> after = parse(r.text);
        assertEquals("&cUsage: /buy <product>", after.get("buy-usage"));
        assertEquals("hello", after.get("my-own-line"));

        ConfigUpgrade.Result onlyRetired = ConfigUpgrade.upgrade(template,
                withoutVersion(template) + "\nstatus-testmode: \"&eTEST\"\n");
        assertFalse(onlyRetired.text.contains(ConfigUpgrade.UNUSED), "no typo heading for a key KantoPay used to ship");
        assertEquals("&eTEST", parse(onlyRetired.text).get("status-testmode"));
    }

    // An owner's file is read with the safe reader: a "!!" tag names a class to build, and on a
    // server's own SnakeYAML 1.x a plain reader built it (shown live on Spigot 1.8.8, where this
    // jar reads with the server's copy; here the test's SnakeYAML 2 refuses the tag either way).
    @Test
    void classTagIgnoredInUserConfig() {
        assertEquals(1, ((Map<?, ?>) ConfigUpgrade.yaml().load("a: 1")).get("a"));
        assertThrows(Exception.class, () -> ConfigUpgrade.yaml().load("a: !!java.io.File [nope]"));
        assertThrows(Exception.class,
                () -> ConfigUpgrade.upgrade(shipped("messages.yml"), "evil: !!java.io.File [nope]\n"));
    }

    private static String oldOwnerFile() {
        String old = resource("config-3.5.3.yml");
        old = old.replace("api-key: \"kp_live_your_key_here\"", "api-key: \"" + DUMMY_KEY + "\"");
        old = old.replace("reward-message: \"&aYour purchase has been delivered! &7({count} rewards)\"",
                "reward-message: \"&aThanks \\\"{player}\\\" &l&bfor buying &7({count})!\"");
        old = old.replace("debug: false", "debug: true");
        old = old.replace("    target: 0  ", "    target: 1000");
        old = old.replace("command-denylist:\n  - op\n  - deop\n  - stop\n  - restart\n  - reload\n  - execute\n",
                "command-denylist:\n  - op\n  - lp\n  - stop\n");
        old = old.replace("  max-players: 100\n", "  max-players: 100\n  color: red\n");
        old += "\n# my own note\nmy-discord-webhook: https://example.invalid/hook  # mine\n";
        return old;
    }

    // The upgrade

    @Test
    void upgradeFrom353PreservesValues() throws Exception {
        String old = oldOwnerFile();
        Map<?, ?> before = parse(old);
        assertEquals(1000, at(before, "placeholders.goal.target"), "the test's own edit took");
        assertEquals(Arrays.asList("op", "lp", "stop"), before.get("command-denylist"), "the test's own edit took");

        String template = shipped("config.yml");
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, old, ConfigUpgrade.builtIn("config.yml", false));
        assertNotNull(r);
        Map<?, ?> after = parse(r.text);

        assertEquals(DUMMY_KEY, after.get("api-key"));
        assertTrue(r.text.contains("api-key: \"" + DUMMY_KEY + "\""));
        assertEquals("&aThanks \"{player}\" &l&bfor buying &7({count})!", after.get("reward-message"));
        assertEquals(true, after.get("debug"));
        assertEquals(1000, at(after, "placeholders.goal.target"));
        // The owner's list exactly: nothing the shipped default gained is added to it.
        assertEquals(Arrays.asList("op", "lp", "stop"), after.get("command-denylist"));
        assertEquals(expectedVersion("config.yml"), after.get("config-version"));
        // Every setting the old file had is there with the same value.
        for (String path : leaves(before)) {
            if (path.equals("placeholders.color") || path.equals("my-discord-webhook")) continue;
            assertEquals(at(before, path), at(after, path), path);
        }
        // Settings the old file never had arrive with their shipped defaults and explanations.
        Map<?, ?> fresh = parse(template);
        assertEquals(at(fresh, "bedrock-detection"), at(after, "bedrock-detection"));
        assertEquals(at(fresh, "audit.file"), at(after, "audit.file"));
        assertEquals(at(fresh, "command-allowlist"), at(after, "command-allowlist"));
        assertTrue(r.text.startsWith(template.substring(0, template.indexOf('\n'))), "the shipped explanations lead");

        // An unknown top-level key stays live, as written; an unknown nested one becomes a note.
        assertEquals("https://example.invalid/hook", after.get("my-discord-webhook"));
        assertTrue(r.text.contains("my-discord-webhook: https://example.invalid/hook  # mine"));
        assertTrue(r.text.indexOf(ConfigUpgrade.UNUSED) < r.text.indexOf("my-discord-webhook"));
        assertEquals(Collections.singletonList("my-discord-webhook"), r.unknownTopLevel);
        assertNull(at(after, "placeholders.color"));
        assertTrue(r.text.contains("  # placeholders.color: red\n"), r.text);
        assertEquals(Collections.singletonList("placeholders.color"), r.unknownNested);
    }

    @Test
    void upgradeIsIdempotent() throws Exception {
        String template = shipped("config.yml");
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, oldOwnerFile());
        assertNull(ConfigUpgrade.upgrade(template, r.text));
    }

    @Test
    void everyShippedFileComesThroughUnchangedFromItsOwnOldCopy() throws Exception {
        for (String name : new String[]{"config.yml", "messages.yml", "celebrations.yml"}) {
            String template = shipped(name);
            ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, withoutVersion(template));
            assertNotNull(r, name);
            assertEquals(template.replaceAll("\\s+$", ""), r.text.replaceAll("\\s+$", ""), name);
        }
    }

    @Test
    void the371FilesMoveOverWhole() throws Exception {
        for (String name : new String[]{"config", "messages", "celebrations"}) {
            String old = resource(name + "-3.7.1.yml");
            ConfigUpgrade.Result r = ConfigUpgrade.upgrade(shipped(name + ".yml"), old, ConfigUpgrade.builtIn(name + ".yml", false));
            assertNotNull(r, name);
            // Every key path of 3.7.1 is still a KantoPay setting, so nothing is left over.
            assertEquals(Collections.emptyList(), r.unknownTopLevel, name);
            assertEquals(Collections.emptyList(), r.unknownNested, name);
            Map<?, ?> before = parse(old);
            Map<?, ?> after = parse(r.text);
            for (String path : leaves(before)) assertEquals(at(before, path), at(after, path), name + ": " + path);
        }
    }

    @Test
    void invalidYamlLeftUntouched() {
        assertThrows(ConfigUpgrade.Unparseable.class,
                () -> ConfigUpgrade.upgrade(shipped("config.yml"), "api-key: \"kp_live_abc\ndebug: false\n"));
    }

    @Test
    void awkwardStringsSurvive() throws Exception {
        String template = "a: \"x\"\nb: plain\nlist:\n  - one\nconfig-version: 2\n";
        String[] values = {"C:\\path\\to", "a: b", "x # y", "*star", "&ampersand", "two\nlines\ttab", "yes", "123",
                "\"quoted\"", "'single'", "- dash", "[not a list]", "{nor: map}", "~", "", " lead and trail ", "é ★ —"};
        for (String v : values) {
            String owner = "a: " + ConfigUpgrade.scalar(v, false) + "\nb: " + ConfigUpgrade.scalar(v, false)
                    + "\nlist:\n  - " + ConfigUpgrade.scalar(v, false) + "\n";
            assertEquals(v, parse(owner).get("a"), "test's own quoting of " + v);
            Map<?, ?> after = parse(ConfigUpgrade.upgrade(template, owner).text);
            assertEquals(v, after.get("a"), v);
            assertEquals(v, after.get("b"), v);
            assertEquals(Collections.singletonList(v), after.get("list"), v);
        }
        // Written bare by the owner, with a colon and a hash that are not a key or a comment.
        Map<?, ?> after = parse(ConfigUpgrade.upgrade(template, "a: http://x/#top\nb: C:\\dir\n").text);
        assertEquals("http://x/#top", after.get("a"));
        assertEquals("C:\\dir", after.get("b"));
    }

    @Test
    void inlineAndBlockListsKeepTheShippedStyle() throws Exception {
        String template = "block:\n  - one\n  - two\ninline: [\"x\", \"y\"]  # a note\nempty: []\nconfig-version: 2\n";
        String owner = "block: [p, \"q r\"]\ninline:\n  - m\n  - 5\nempty:\n  - z\n";
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, owner);
        assertTrue(r.text.contains("block:\n  - p\n  - \"q r\"\n"), r.text);
        assertTrue(r.text.contains("inline: [\"m\", 5]  # a note\n"), r.text);
        assertTrue(r.text.contains("empty: [\"z\"]\n"), r.text);
        Map<?, ?> after = parse(r.text);
        assertEquals(Arrays.asList("p", "q r"), after.get("block"));
        assertEquals(Arrays.asList("m", 5), after.get("inline"));

        ConfigUpgrade.Result emptied = ConfigUpgrade.upgrade(template, "block: []\ninline: []\n");
        assertEquals(Collections.emptyList(), parse(emptied.text).get("block"));
        assertEquals(Collections.emptyList(), parse(emptied.text).get("inline"));
        // A key written with no value stays that way (a denylist emptied like this stays off).
        ConfigUpgrade.Result nulled = ConfigUpgrade.upgrade(template, "block:\n");
        assertTrue(parse(nulled.text).containsKey("block"));
        assertNull(parse(nulled.text).get("block"));
    }

    @Test
    void windowsLineEndingsAreReadAndKept() throws Exception {
        String old = oldOwnerFile().replace("\r\n", "\n").replace("\n", "\r\n");
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(shipped("config.yml"), old);
        assertFalse(r.text.replace("\r\n", "").contains("\n"), "every line ends in CRLF");
        Map<?, ?> after = parse(r.text);
        assertEquals(DUMMY_KEY, after.get("api-key"));
        assertEquals(Arrays.asList("op", "lp", "stop"), after.get("command-denylist"));
        assertEquals("https://example.invalid/hook", after.get("my-discord-webhook"));
    }

    @Test
    void sectionMismatchSkipsUpgrade() {
        assertThrows(IllegalStateException.class,
                () -> ConfigUpgrade.upgrade("a: 1\nb:\n  c: 2\nconfig-version: 2\n", "a: 1\nb: false\n"));
        assertThrows(IllegalStateException.class,
                () -> ConfigUpgrade.upgrade("a: 1\nb:\n  c: 2\nconfig-version: 2\n", "a:\n  x: 1\n"));
    }

    // On disk

    private static final class Logged implements Platform.Log {
        final List<String> lines = new ArrayList<>();
        @Override public void info(String msg) { lines.add("I " + msg); }
        @Override public void warning(String msg) { lines.add("W " + msg); }
        @Override public void warning(String msg, Throwable t) { lines.add("W " + msg); }
        @Override public void severe(String msg) { lines.add("S " + msg); }
        @Override public void fine(String msg) { lines.add("F " + msg); }
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void onDiskTheOldFileIsBackedUpAndASecondRunDoesNothing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.yml");
        byte[] old = oldOwnerFile().getBytes(StandardCharsets.UTF_8);
        Files.write(file, old);
        Logged log = new Logged();
        ConfigUpgrade.run(file, stream(shipped("config.yml")), "3.7.2", false, log);

        Path backup = dir.resolve("config.before-3.7.2.yml");
        assertArrayEquals(old, Files.readAllBytes(backup));
        assertEquals(DUMMY_KEY, parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).get("api-key"));
        assertTrue(log.lines.get(0).startsWith("I Updated config.yml") && log.lines.get(0).contains("config.before-3.7.2.yml"), log.lines.toString());
        // The owner's own comments are only in the old file, and the line says so.
        assertTrue(log.lines.get(0).contains("with any notes of your own, is kept as config.before-3.7.2.yml"), log.lines.get(0));
        assertFalse(log.lines.get(0).contains("nothing"), log.lines.get(0));
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            assertEquals(2, files.count(), "only the file and its backup: no temp or lock file left");
        }

        byte[] upgraded = Files.readAllBytes(file);
        int logged = log.lines.size();
        ConfigUpgrade.run(file, stream(shipped("config.yml")), "3.7.2", false, log);
        assertArrayEquals(upgraded, Files.readAllBytes(file));
        assertEquals(logged, log.lines.size(), log.lines.toString());
    }

    @Test
    void existingBackupNotOverwritten(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("messages.yml");
        Files.write(file, "no-permission: \"&cNo.\"\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("messages.before-3.7.2.yml"), "older".getBytes(StandardCharsets.UTF_8));
        ConfigUpgrade.run(file, stream(shipped("messages.yml")), "3.7.2", false, new Logged());
        assertEquals("older", new String(Files.readAllBytes(dir.resolve("messages.before-3.7.2.yml")), StandardCharsets.UTF_8));
        assertEquals("no-permission: \"&cNo.\"\n", new String(Files.readAllBytes(dir.resolve("messages.before-3.7.2-2.yml")), StandardCharsets.UTF_8));
        assertEquals("&cNo.", parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).get("no-permission"));
    }

    @Test
    void symlinkedFileUpgradedInPlace(@TempDir Path dir) throws Exception {
        Path shared = dir.resolve("shared-messages.yml");
        Files.write(shared, "no-permission: \"&cNo.\"\n".getBytes(StandardCharsets.UTF_8));
        Path link = dir.resolve("messages.yml");
        try {
            Files.createSymbolicLink(link, shared);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "no symlinks here: " + e);
        }
        ConfigUpgrade.run(link, stream(shipped("messages.yml")), "3.7.2", false, new Logged());
        assertTrue(Files.isSymbolicLink(link));
        assertEquals(3, parse(new String(Files.readAllBytes(shared), StandardCharsets.UTF_8)).get("config-version"));
        assertEquals("&cNo.", parse(new String(Files.readAllBytes(shared), StandardCharsets.UTF_8)).get("no-permission"));
    }

    @Test
    void onDiskABrokenOrNonUtf8FileIsLeftAlone(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.yml");
        byte[] broken = "api-key: \"kp_live_abc\ndebug: false\n".getBytes(StandardCharsets.UTF_8);
        Files.write(file, broken);
        Logged log = new Logged();
        ConfigUpgrade.run(file, stream(shipped("config.yml")), "3.7.2", false, log);
        assertArrayEquals(broken, Files.readAllBytes(file));
        assertTrue(log.lines.isEmpty(), "the normal read reports it: " + log.lines);

        byte[] latin1 = "reward-message: \"Merci \u00e9\"\n".getBytes(StandardCharsets.ISO_8859_1);
        Files.write(file, latin1);
        ConfigUpgrade.run(file, stream(shipped("config.yml")), "3.7.2", false, log);
        assertArrayEquals(latin1, Files.readAllBytes(file));
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            assertEquals(1, files.count(), "no backup or temp file left");
        }
    }

    // A key the old file lacks

    @Test
    void missingKeyKeepsLegacyDefault() throws Exception {
        // A 3.7.1 owner who turned celebrations on, kept an announcement, deleted the title,
        // fireworks and GG wave, and left particles: with nothing under it. Before the upgrade
        // those effects were off (the code's default); after it they must still be off.
        String owner = "enabled: true\nannouncement:\n  enabled: true\n  lines:\n    - \"&6{player} bought {product}\"\nparticles:\n";
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(shipped("celebrations.yml"), owner, ConfigUpgrade.builtIn("celebrations.yml", false));
        Map<?, ?> after = parse(r.text);
        assertEquals(true, after.get("enabled"));
        assertEquals(Collections.singletonList("&6{player} bought {product}"), at(after, "announcement.lines"));
        assertEquals(false, at(after, "title.enabled"));
        assertEquals(false, at(after, "fireworks.enabled"));
        assertEquals(false, at(after, "gg-wave.enabled"));
        assertEquals("", at(after, "announcement.sound"));
        assertEquals("", at(after, "title.title"));
        assertEquals(Collections.emptyList(), at(after, "fireworks.colors"));
        assertEquals(30, at(after, "particles.count"));
        // Where the code's default is the shipped one, the shipped line is used as it is.
        assertEquals("buyer", at(after, "title.to"));
        assertEquals(20, at(after, "gg-wave.seconds"));
        // Each such line says what happened and what new files have.
        assertTrue(r.text.contains("  enabled: false  # KantoPay kept its old built-in value, as your old file did not set this. "
                + "The shipped default is true\n"), r.text);
        assertTrue(r.text.contains("  colors: []  # KantoPay kept its old built-in value, as your old file did not set this. "
                + "The shipped default is [\"#ff5555\", \"#ffaa00\", \"#ffff55\"]\n"), r.text);
        assertTrue(r.keptBuiltIn.contains("title.enabled") && r.keptBuiltIn.contains("gg-wave.enabled"), r.keptBuiltIn.toString());
        assertFalse(r.keptBuiltIn.contains("announcement.lines"), "the owner set that one");
        // The goal's lines: a block list, kept empty, with the shipped lines below as comments.
        assertEquals(Collections.emptyList(), at(after, "goal.lines"));
        assertTrue(r.text.contains("  lines: []  # KantoPay kept its old built-in value, as your old file did not set this. "
                + "The shipped default is the list below.\n    # - \""), r.text);
    }

    @Test
    void missingKeyWithVaryingDefaultsStaysMissing() throws Exception {
        // item-need-id has a different built-in text for each /kantopay item command, so no one
        // value is right: the key is written as a comment, and each command keeps its own text.
        String template = shipped("messages.yml");
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, "no-permission: \"&cNo.\"\n", ConfigUpgrade.builtIn("messages.yml", false));
        Map<?, ?> after = parse(r.text);
        assertEquals("&cNo.", after.get("no-permission"));
        assertFalse(after.containsKey("item-need-id"));
        assertTrue(r.text.contains("\n# item-need-id: "), r.text);
        // A message new in this layout has the same text in the code, so it is written live.
        assertEquals(at(parse(template), "testdelivery-admin-perm"), after.get("testdelivery-admin-perm"));
    }

    @Test
    void missingBukkitListUsesJarDefault() throws Exception {
        // Bukkit puts the jar's config.yml behind the owner's, and getStringList falls back to
        // it; Velocity and the mod loaders read nothing there, so the denylist was empty.
        String template = shipped("config.yml");
        String owner = "api-key: \"" + DUMMY_KEY + "\"\n";
        Object shippedList = parse(template).get("command-denylist");
        assertEquals(shippedList, parse(ConfigUpgrade.upgrade(template, owner, ConfigUpgrade.builtIn("config.yml", true)).text)
                .get("command-denylist"));
        assertEquals(Collections.emptyList(), parse(ConfigUpgrade.upgrade(template, owner, ConfigUpgrade.builtIn("config.yml", false)).text)
                .get("command-denylist"));
        // Strings have a default in the call, which Bukkit uses before the jar's copy.
        assertEquals("", parse(ConfigUpgrade.upgrade(template, owner, ConfigUpgrade.builtIn("config.yml", true)).text)
                .get("reward-message"));
    }

    // The readers a key goes through, with the key as a literal (after at most one argument
    // before it, as in send(sender, "key", "default")).
    private static final String READERS = "(?:getString|getBoolean|getInt|getDouble|getStringList|text|send|line|cfg|cfgInt)";
    private static final Object OTHER = new Object();

    // Keys whose name or default the code picks at run time, so the scan cannot pair them:
    // file:path -> what the code reads when the key is missing. Each value must appear in the
    // source as a literal, so a changed text there fails here.
    private static final Map<String, Object> BY_HAND = new java.util.HashMap<>();

    static {
        // DeliveryPoller chooses key and default together from whether it was a removal.
        BY_HAND.put("messages.yml:staff-delivered", "&8[&6KantoPay&8] &aDelivered &7to &f{player}&7: &f{product} &8[{id}] &7ran &f{command}");
        BY_HAND.put("messages.yml:staff-failed", "&8[&6KantoPay&8] &cFAILED &7for &f{player}&7: &f{product} &8[{id}] &7{reason} &8({command})");
        BY_HAND.put("messages.yml:staff-revoked", "&8[&6KantoPay&8] &eRemoved &7from &f{player}&7: &f{product} &8[{id}] &7({why}) ran &f{command}");
        BY_HAND.put("messages.yml:staff-revoke-failed",
                "&8[&6KantoPay&8] &cREMOVAL FAILED &7for &f{player}&7: &f{product} &8[{id}] &7({why}) {reason} &8({command})");
        // ItemCommands: mustExist ? "item-edited" : "item-imported", the defaults likewise.
        BY_HAND.put("messages.yml:item-edited", "&aUpdated &f{id}&a: {material} x{amount}.");
        BY_HAND.put("messages.yml:item-imported", "&aImported &f{id}&a: {material} x{amount}.");
        // Celebrations reads section + ".to" with "buyer".
        for (String s : new String[]{"title", "fireworks", "particles", "sound"}) BY_HAND.put("celebrations.yml:" + s + ".to", "buyer");
    }

    @Test
    void builtInTableMatchesCodeDefaults() throws Exception {
        Map<String, String> sources = sources();
        String all = String.join("\n", sources.values());
        for (String name : new String[]{"config.yml", "messages.yml", "celebrations.yml"}) {
            Map<?, ?> shipped = parse(shipped(name));
            Map<String, Object> expected = new LinkedHashMap<>();
            for (String path : leaves(shipped)) {
                if (path.equals("config-version")) continue;
                List<Object> found = codeDefaults(name, path, sources.values());
                Object byHand = BY_HAND.get(name + ":" + path);
                if (byHand != null) {
                    assertTrue(found.isEmpty(), name + ": " + path + " is read with a literal key now; remove it from BY_HAND");
                    assertTrue(all.contains("\"" + javaLiteral(String.valueOf(byHand)) + "\""), name + ": BY_HAND's " + path + " is not in the code any more");
                    found.add(byHand);
                }
                assertFalse(found.isEmpty(), name + ": nothing reads " + path + " with a literal key; add what the code reads for it to BY_HAND");
                Object shippedValue = at(shipped, path);
                List<Object> distinct = new ArrayList<>();
                for (Object d : found) {
                    boolean seen = false;
                    for (Object x : distinct) seen |= same(x, d);
                    if (!seen) distinct.add(d);
                }
                if (distinct.size() == 1 && same(distinct.get(0), shippedValue)) continue;
                expected.put(path, distinct.size() == 1 && distinct.get(0) != OTHER ? distinct.get(0) : ConfigUpgrade.VARIES);
            }
            Map<String, Object> table = ConfigUpgrade.builtIn(name, false);
            assertEquals(show(expected), show(table), name + ": a key missing from an owner's file must keep what the code reads for it. "
                    + "Make ConfigUpgrade.BUILT_IN say exactly this, or make the code's default and the shipped value the same");
        }
        // The jar's copy covers the lists of Bukkit's config.yml, and nothing else.
        Map<String, Object> bukkit = ConfigUpgrade.builtIn("config.yml", false);
        bukkit.remove("command-denylist");
        bukkit.remove("blocked-groups");
        assertEquals(show(bukkit), show(ConfigUpgrade.builtIn("config.yml", true)));
    }

    private static Map<String, String> sources() throws java.io.IOException {
        // Gradle runs the tests in common/; the other modules sit beside it.
        Path repo = java.nio.file.Paths.get("").toAbsolutePath().getParent();
        Map<String, String> out = new LinkedHashMap<>();
        for (String module : new String[]{"common", "spigot", "velocity", "mod-common", "fabric", "forge", "neoforge"}) {
            Path dir = repo.resolve(module).resolve("src").resolve("main").resolve("java");
            if (!Files.isDirectory(dir)) continue;
            try (java.util.stream.Stream<Path> files = Files.walk(dir)) {
                for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator) {
                    out.put(repo.relativize(p).toString(), new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                }
            }
        }
        assertTrue(out.keySet().stream().anyMatch(k -> k.startsWith("spigot")) && out.keySet().stream().anyMatch(k -> k.startsWith("velocity")),
                "the plugin's sources are found from " + repo);
        return out;
    }

    // Every default the code passes with this key: a string, boolean or number, an empty list
    // for getStringList (no default), or OTHER for one worked out at run time.
    private static List<Object> codeDefaults(String name, String path, java.util.Collection<String> sources) {
        List<String[]> keys = new ArrayList<>();
        keys.add(new String[]{READERS, path});
        // StatsCache reads placeholders.* through cfg("goal.target", ...).
        if (name.equals("config.yml") && path.startsWith("placeholders.")) keys.add(new String[]{"(?:cfg|cfgInt)", path.substring(13)});
        List<Object> out = new ArrayList<>();
        for (String[] key : keys) {
            java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                    "\\b" + key[0] + "\\((?:[^()\",]+,\\s*)?\"" + java.util.regex.Pattern.quote(key[1]) + "\"\\s*([,)])");
            for (String src : sources) {
                java.util.regex.Matcher m = p.matcher(src);
                while (m.find()) out.add(m.group(1).equals(")") ? Collections.emptyList() : parseDefault(src, m.end()));
            }
        }
        return out;
    }

    private static Object parseDefault(String src, int at) {
        int i = skipSpace(src, at);
        StringBuilder s = null;
        while (i < src.length() && src.charAt(i) == '"') {
            if (s == null) s = new StringBuilder();
            for (i++; src.charAt(i) != '"'; i++) {
                char c = src.charAt(i);
                if (c != '\\') {
                    s.append(c);
                    continue;
                }
                c = src.charAt(++i);
                if (c == 'u') {
                    s.append((char) Integer.parseInt(src.substring(i + 1, i + 5), 16));
                    i += 4;
                } else {
                    s.append(c == 'n' ? '\n' : c == 't' ? '\t' : c);
                }
            }
            i = skipSpace(src, i + 1);
            if (i < src.length() && src.charAt(i) == '+') i = skipSpace(src, i + 1);
            else break;
        }
        if (s != null) return i < src.length() && (src.charAt(i) == ',' || src.charAt(i) == ')') ? s.toString() : OTHER;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(true|false|-?\\d+(\\.\\d+)?)\\s*[,)]").matcher(src);
        if (!m.region(i, src.length()).lookingAt()) return OTHER;
        String v = m.group(1);
        if (v.equals("true") || v.equals("false")) return Boolean.valueOf(v);
        return m.group(2) != null ? (Object) Double.valueOf(v) : (Object) Integer.valueOf(v);
    }

    private static int skipSpace(String src, int i) {
        while (i < src.length() && Character.isWhitespace(src.charAt(i))) i++;
        return i;
    }

    private static boolean same(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        return java.util.Objects.equals(a, b);
    }

    private static String javaLiteral(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String show(Map<String, Object> table) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Object> e : new java.util.TreeMap<>(table).entrySet()) {
            Object v = e.getValue();
            b.append(e.getKey()).append(" = ").append(v == ConfigUpgrade.VARIES ? "VARIES" : v instanceof String ? "\"" + v + "\"" : v).append('\n');
        }
        return b.toString();
    }

    // Dotted names

    @Test
    void dottedKeySkipsUpgrade() throws Exception {
        String template = shipped("config.yml");
        // Bukkit reads false here (the section after it wins); moving the line would make it true.
        assertThrows(IllegalStateException.class, () -> ConfigUpgrade.upgrade(template,
                "broadcast.enabled: true\nbroadcast:\n  enabled: false\n"));
        assertThrows(IllegalStateException.class, () -> ConfigUpgrade.upgrade(template,
                "placeholders.goal.target: 5000\n"));
        assertThrows(IllegalStateException.class, () -> ConfigUpgrade.upgrade(template,
                "placeholders:\n  goal.target: 5000\n"));
        // A dotted name that is no KantoPay setting on any reading is kept, live, as before.
        ConfigUpgrade.Result r = ConfigUpgrade.upgrade(template, "my.webhook: x\n");
        assertEquals("x", parse(r.text).get("my.webhook"));
        assertEquals(Collections.singletonList("my.webhook"), r.unknownTopLevel);
    }

    @Test
    void onDiskADottedNameLeavesTheFileAsItIsWithOneWarning(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.yml");
        byte[] old = "broadcast.enabled: true\nbroadcast:\n  enabled: false\n".getBytes(StandardCharsets.UTF_8);
        Files.write(file, old);
        Logged log = new Logged();
        ConfigUpgrade.run(file, stream(shipped("config.yml")), "3.7.2", true, log);
        ConfigUpgrade.run(file, stream(shipped("config.yml")), "3.7.2", true, log);
        assertArrayEquals(old, Files.readAllBytes(file));
        assertEquals(1, log.lines.size(), log.lines.toString());
        assertTrue(log.lines.get(0).contains("broadcast.enabled is written as one name with a dot in it"), log.lines.get(0));
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            assertEquals(1, files.count(), "no backup, temp or lock file left");
        }
    }

    // Two servers at once

    @Test
    void manyUpgradesAtOnceMakeOneBackupAndAWholeFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("messages.yml");
        Files.write(file, "no-permission: \"&cNo.\"\n".getBytes(StandardCharsets.UTF_8));
        String template = shipped("messages.yml");
        List<Thread> threads = new ArrayList<>();
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<Logged> logs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Logged log = new Logged();
            logs.add(log);
            Thread t = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                ConfigUpgrade.run(file, stream(template), "3.7.2", false, log);
            });
            t.start();
            threads.add(t);
        }
        go.countDown();
        for (Thread t : threads) t.join(30000);
        // Each waited its turn, found the file already upgraded, and did nothing more.
        int updated = 0;
        for (Logged log : logs) for (String line : log.lines) if (line.startsWith("I Updated")) updated++;
        assertEquals(1, updated, logs.toString());
        Map<?, ?> after = parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        assertEquals("&cNo.", after.get("no-permission"));
        assertEquals(expectedVersion("messages.yml"), after.get("config-version"));
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            List<String> names = new ArrayList<>();
            files.forEach(p -> names.add(String.valueOf(p.getFileName())));
            Collections.sort(names);
            assertEquals(Arrays.asList("messages.before-3.7.2.yml", "messages.yml"), names);
        }
    }

    @Test
    void fastConfigVersionHandlesEdgeCasesAndSkipsLockWhenCurrent(@TempDir Path dir) throws Exception {
        assertEquals(Integer.valueOf(5), ConfigUpgrade.fastConfigVersion("api-key: \"x\"\nconfig-version: 5\n"));
        assertEquals(Integer.valueOf(5), ConfigUpgrade.fastConfigVersion("config-version: 5  # note\r\n"));
        assertEquals(Integer.valueOf(2), ConfigUpgrade.fastConfigVersion("a: 1\r\nconfig-version: 2\r\n"));
        assertNull(ConfigUpgrade.fastConfigVersion("api-key: \"x\"\n"));
        assertNull(ConfigUpgrade.fastConfigVersion("config-version: 5\nconfig-version: 6\n"));
        assertNull(ConfigUpgrade.fastConfigVersion("note: |\n  hello\nconfig-version: 5\n"));
        assertNull(ConfigUpgrade.fastConfigVersion("note: >\n  hello\nconfig-version: 5\n"));
        assertNull(ConfigUpgrade.fastConfigVersion("config-version: \"5\"\n"));

        String template = shipped("config.yml");
        Path current = dir.resolve("config.yml");
        Files.write(current, template.getBytes(StandardCharsets.UTF_8));
        Logged log = new Logged();
        ConfigUpgrade.run(current, stream(template), "3.13.0", true, log);
        assertTrue(log.lines.isEmpty(), log.lines.toString());
        assertFalse(Files.exists(dir.resolve(ConfigUpgrade.LOCK_FILE)),
                "fast path should not create upgrade lock file when already current");
    }

    @Test
    void writeBooleanToYamlPreservesCommentsAndTogglesKey(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.yml");
        String initial = "# header comment\n"
                + "api-key: \"kp_live_test\"\n"
                + "# toggle comment\n"
                + "goal-bar: false\n"
                + "debug: false\n";
        Files.write(file, initial.getBytes(StandardCharsets.UTF_8));

        assertTrue(KantoPayCore.writeBooleanToYaml(file.toFile(), "goal-bar", true));
        String onText = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertTrue(onText.contains("# header comment\n"));
        assertTrue(onText.contains("# toggle comment\n"));
        assertTrue(onText.contains("goal-bar: true\n"));
        assertTrue(onText.contains("api-key: \"kp_live_test\"\n"));
        assertTrue(onText.contains("debug: false\n"));

        assertTrue(KantoPayCore.writeBooleanToYaml(file.toFile(), "goal-bar", false));
        String offText = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertTrue(offText.contains("# toggle comment\n"));
        assertTrue(offText.contains("goal-bar: false\n"));

        Path missingKey = dir.resolve("missing.yml");
        Files.write(missingKey, "# keep me\napi-key: \"kp_live_test\"\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(KantoPayCore.writeBooleanToYaml(missingKey.toFile(), "goal-bar", true));
        String appended = new String(Files.readAllBytes(missingKey), StandardCharsets.UTF_8);
        assertTrue(appended.contains("# keep me\n"));
        assertTrue(appended.contains("goal-bar: true\n"));
    }

    private static List<String> leaves(Map<?, ?> root) {
        List<String> out = new ArrayList<>();
        leaves("", root, out);
        return out;
    }

    private static void leaves(String prefix, Object v, List<String> out) {
        if (v instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) leaves(prefix + e.getKey() + ".", e.getValue(), out);
        } else {
            out.add(prefix.substring(0, prefix.length() - 1));
        }
    }
}
