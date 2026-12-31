package dev.lonaldeo.kantopay;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A read-only {@link Platform.Config} over a YAML file, so config.yml and messages.yml
 * are the same files on Velocity and the mod loaders as on Spigot. Dotted paths ({@code broadcast.enabled})
 * walk nested maps, matching Bukkit's semantics for the subset the core uses.
 *
 * SnakeYAML 2.x constructs only plain maps/lists/scalars - no arbitrary object
 * instantiation - so loading the server's own config with it is safe.
 */
final class YamlConfig implements Platform.Config {

    private final Map<?, ?> root;
    private final String readError;

    private YamlConfig(Map<?, ?> root, String readError) {
        this.root = root;
        this.readError = readError;
    }

    static YamlConfig empty() {
        return new YamlConfig(Collections.emptyMap(), null);
    }

    static YamlConfig load(Path file, Platform.Log log) {
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object o = new Yaml().load(r);
            return new YamlConfig(o instanceof Map ? (Map<?, ?>) o : Collections.emptyMap(), null);
        } catch (Exception e) {
            log.warning("Could not read " + file.getFileName() + ": " + e.getMessage() + " - using built-in defaults.");
            return new YamlConfig(Collections.emptyMap(), describe(e));
        }
    }

    @Override
    public String readError() {
        return readError;
    }

    /*
     * A parse failure as one line a seller can act on: "YAML error at line 12, column 10 (...)".
     * Bukkit wraps SnakeYAML's exception in its own, so the cause chain is searched; on Bukkit
     * this runs against the server's own SnakeYAML, whose error classes are the same.
     *
     * Where SnakeYAML notices a missing closing quote is rarely where it is missing: the value
     * runs on to the next quote in the file, often a comment's "" a few lines down, and the
     * error lands there, on a line that looks fine. So the start of the setting block it was
     * reading is named too, which in the shipped file is the api-key line. When the value runs
     * to the end of the file instead, the start of that value is the line to fix.
     */
    static String describe(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (!(t instanceof MarkedYAMLException)) continue;
            MarkedYAMLException y = (MarkedYAMLException) t;
            String problem = y.getProblem() == null ? "" : y.getProblem().replaceAll("\\s+", " ").trim();
            Mark at = y.getProblemMark();
            Mark from = y.getContextMark();
            if (from != null && problem.contains("end of stream")) {
                at = from;
                from = null;
            }
            if (at == null) break;
            return "YAML error at line " + (at.getLine() + 1) + ", column " + (at.getColumn() + 1)
                    + (problem.isEmpty() ? "" : " (" + problem + ")")
                    + (from != null && from.getLine() < at.getLine()
                            ? "; the mistake is on that line or above it, back to line " + (from.getLine() + 1) : "");
        }
        return String.valueOf(e.getMessage()).replaceAll("\\s+", " ").trim();
    }

    private Object get(String path) {
        Object cur = root;
        int start = 0;
        int len = path.length();
        while (start <= len) {
            if (!(cur instanceof Map)) return null;
            int dot = path.indexOf('.', start);
            String part = dot < 0 ? path.substring(start) : path.substring(start, dot);
            cur = ((Map<?, ?>) cur).get(part);
            if (dot < 0) break;
            start = dot + 1;
        }
        return cur;
    }

    @Override
    public String getString(String path, String def) {
        Object v = get(path);
        return v == null ? def : String.valueOf(v);
    }

    @Override
    public boolean getBoolean(String path, boolean def) {
        Object v = get(path);
        if (v instanceof Boolean) return (Boolean) v;
        return v == null ? def : Boolean.parseBoolean(String.valueOf(v));
    }

    @Override
    public int getInt(String path, int def) {
        Object v = get(path);
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            return v == null ? def : Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @Override
    public double getDouble(String path, double def) {
        Object v = get(path);
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            return v == null ? def : Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @Override
    public List<String> getStringList(String path) {
        Object v = get(path);
        if (!(v instanceof List)) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (Object o : (List<?>) v) {
            if (o != null) out.add(String.valueOf(o));
        }
        return out;
    }
}
