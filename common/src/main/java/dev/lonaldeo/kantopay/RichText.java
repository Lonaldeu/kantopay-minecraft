package dev.lonaldeo.kantopay;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Converts legacy {@code &} codes, {@code &#rrggbb}, and basic MiniMessage tags
 * ({@code <color>}, {@code <gradient>}, {@code <rainbow>}, decorations, {@code <reset>})
 * into legacy section-sign strings with Bungee hex format so output works across all platforms.
 */
final class RichText {

    private RichText() {
    }

    private static final char S = '§';

    // The 16 legacy colors: code -> RGB. Order matters for downgrade() ties (lowest code wins).
    private static final char[] CODES = "0123456789abcdef".toCharArray();
    private static final int[] RGB = {
            0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA,
            0x555555, 0x5555FF, 0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF};

    private static final Map<String, Character> NAMED = new HashMap<>();
    private static final Map<String, Character> DECORATIONS = new HashMap<>();

    static {
        String[] names = {"black", "dark_blue", "dark_green", "dark_aqua", "dark_red", "dark_purple", "gold",
                "gray", "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow", "white"};
        for (int i = 0; i < names.length; i++) NAMED.put(names[i], CODES[i]);
        NAMED.put("grey", '7');
        NAMED.put("dark_grey", '8');
        for (String n : new String[]{"bold", "b"}) DECORATIONS.put(n, 'l');
        for (String n : new String[]{"italic", "i", "em"}) DECORATIONS.put(n, 'o');
        for (String n : new String[]{"underlined", "u"}) DECORATIONS.put(n, 'n');
        for (String n : new String[]{"strikethrough", "st"}) DECORATIONS.put(n, 'm');
        for (String n : new String[]{"obfuscated", "obf"}) DECORATIONS.put(n, 'k');
    }

    // Parse

    // A tag node: its name, argument list and children; or a text leaf (name == null).
    private static final class Node {
        final String name;
        final String[] args;
        final String text;
        final boolean legacy;    // opened by an "&"/"§" code rather than a tag
        final List<Node> children = new ArrayList<>();

        Node(String name, String[] args, boolean legacy) {
            this.name = name;
            this.args = args;
            this.text = null;
            this.legacy = legacy;
        }

        Node(String text) {
            this.name = null;
            this.args = null;
            this.text = text;
            this.legacy = false;
        }
    }

    /** Render seller text to legacy "§" text with "§x" hex. Null in, "" out. Never throws. */
    static String toLegacy(String input) {
        if (input == null || input.isEmpty()) return "";
        try {
            Node root = parse(input);
            StringBuilder out = new StringBuilder();
            render(root, new Style(), out, new Emitted());
            return out.toString();
        } catch (RuntimeException | StackOverflowError e) {
            // Text nobody anticipated must never cost a message (or the rest of a batch's
            // messages): show it with its plain "&" codes instead.
            return Chat.color(input);
        }
    }

    private static Node parse(String s) {
        Node root = new Node("", new String[0], false);
        List<Node> stack = new ArrayList<>();
        stack.add(root);
        StringBuilder text = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '<') {
                text.append('<');
                i += 2;
                continue;
            }
            if (c == '&' || c == S) {
                int used = legacyCode(s, i, stack, text);
                if (used > 0) {
                    i += used;
                    continue;
                }
            }
            if (c == '<') {
                int end = s.indexOf('>', i + 1);
                if (end > i + 1) {
                    String body = s.substring(i + 1, end);
                    boolean closing = body.startsWith("/");
                    String raw = closing ? body.substring(1) : body;
                    String[] parts = raw.split(":");
                    String name = parts.length == 0 ? "" : parts[0].toLowerCase(Locale.ROOT);
                    if (parts.length > 0 && known(name, parts)) {
                        flush(text, stack);
                        if (name.equals("reset")) {
                            while (stack.size() > 1) stack.remove(stack.size() - 1);
                        } else if (closing) {
                            // Close the nearest matching open tag, and anything opened inside it
                            // (codes included). A code is never closed by a tag of its own.
                            for (int k = stack.size() - 1; k >= 1; k--) {
                                if (!stack.get(k).legacy && sameTag(stack.get(k).name, name)) {
                                    while (stack.size() > k) stack.remove(stack.size() - 1);
                                    break;
                                }
                            }
                        } else {
                            String[] args = new String[parts.length - 1];
                            System.arraycopy(parts, 1, args, 0, args.length);
                            Node n = new Node(name, args, false);
                            if (stack.size() >= MAX_DEPTH) {   // styling this deep is noise: drop it
                                i = end + 1;
                                continue;
                            }
                            stack.get(stack.size() - 1).children.add(n);
                            stack.add(n);
                        }
                        i = end + 1;
                        continue;
                    }
                }
            }
            text.append(c);
            i++;
        }
        flush(text, stack);
        return root;
    }

    private static void flush(StringBuilder text, List<Node> stack) {
        if (text.length() == 0) return;
        stack.get(stack.size() - 1).children.add(new Node(text.toString()));
        text.setLength(0);
    }

    /*
     * An "&"/"§" code at i, turned into a node like a tag: a color (the 16, "&#rrggbb", or the
     * BungeeCord "&x&r&r&g&g&b&b" / "§x..." forms) or a reset ends the codes before it at this
     * level - legacy semantics, where each color replaces the last and clears its decorations -
     * and a decoration adds to them. Either way it lasts until its enclosing tag closes, so
     * "&aThanks <bold>{player}</bold> for buying" stays green after the bold, as the seller
     * meant. Returns the characters it used, or 0 when there is no code at i.
     */
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final java.util.regex.Pattern STRIP_TAGS = java.util.regex.Pattern.compile("<[^<>]*>");
    private static final java.util.regex.Pattern STRIP_LEGACY = java.util.regex.Pattern.compile("[&§](#[0-9a-fA-F]{6}|[0-9a-fk-orxA-FK-ORX])");
    private static final java.util.regex.Pattern STRIP_SECTION_PAIR = java.util.regex.Pattern.compile("§.?");

    private static String toHashHex(int rgb) {
        char[] buf = new char[7];
        buf[0] = '#';
        for (int i = 6; i >= 1; i--) {
            buf[i] = HEX_CHARS[rgb & 0xF];
            rgb >>>= 4;
        }
        return new String(buf);
    }

    private static int legacyCode(String s, int i, List<Node> stack, StringBuilder text) {
        if (i + 1 >= s.length()) return 0;
        String name;
        int used;
        int rgb = hexCodeAt(s, i);
        if (rgb >= 0) {
            name = toHashHex(rgb);
            used = s.charAt(i + 1) == '#' ? 8 : 14;
        } else {
            char code = Character.toLowerCase(s.charAt(i + 1));
            int digit = Character.digit(code, 16);
            if (digit >= 0) name = toHashHex(RGB[digit]);
            else if ("klmno".indexOf(code) >= 0 || code == 'r') name = "&" + code;
            else return 0;
            used = 2;
        }
        flush(text, stack);
        if (!DECORATION_CODES.contains(name)) {
            while (stack.size() > 1 && stack.get(stack.size() - 1).legacy) stack.remove(stack.size() - 1);
        }
        // The same code again ("&l&l", or "&l" run after run) is already in force: no new level.
        Node top = stack.get(stack.size() - 1);
        if (top.legacy && top.name.equals(name) || stack.size() >= MAX_DEPTH) return used;
        Node n = new Node(name, new String[0], true);
        stack.get(stack.size() - 1).children.add(n);
        stack.add(n);
        return used;
    }

    // Rendering recurses once per level, so nesting is capped well short of any thread's stack.
    private static final int MAX_DEPTH = 64;

    private static final java.util.Set<String> DECORATION_CODES =
            new java.util.HashSet<>(java.util.Arrays.asList("&k", "&l", "&m", "&n", "&o"));

    // The RGB of a hex color code at i - "&#rrggbb", or "&x&r&r&g&g&b&b" with "&" or "§" - or -1.
    private static int hexCodeAt(String t, int i) {
        char lead = t.charAt(i);
        if (lead != '&' && lead != S || i + 1 >= t.length()) return -1;
        if (t.charAt(i + 1) == '#') {
            return isHex(t, i + 2, 6) ? Integer.parseInt(t.substring(i + 2, i + 8), 16) : -1;
        }
        if (Character.toLowerCase(t.charAt(i + 1)) != 'x' || i + 13 >= t.length()) return -1;
        int rgb = 0;
        for (int k = 0; k < 6; k++) {
            int at = i + 2 + k * 2;
            char c = t.charAt(at);
            int d = Character.digit(t.charAt(at + 1), 16);
            if (c != '&' && c != S || d < 0) return -1;
            rgb = (rgb << 4) | d;
        }
        return rgb;
    }

    // "<#abc123>" closes with "</#abc123>" or "</#>"; "<c:red>" with "</c>" or "</color>".
    private static boolean sameTag(String open, String close) {
        if (open.equals(close)) return true;
        if (open.startsWith("#") && close.startsWith("#")) return true;
        Character od = DECORATIONS.get(open);
        if (od != null && od.equals(DECORATIONS.get(close))) return true; // <bold> ... </b>
        return isColorAlias(open) && isColorAlias(close);
    }

    private static boolean isColorAlias(String n) {
        return n.equals("color") || n.equals("colour") || n.equals("c");
    }

    private static boolean known(String name, String[] parts) {
        if (NAMED.containsKey(name) || DECORATIONS.containsKey(name)) return true;
        if (name.equals("reset") || name.equals("rainbow") || name.equals("gradient")) return true;
        if (name.startsWith("#")) return name.length() == 1 || (name.length() == 7 && isHex(name, 1, 6));
        return isColorAlias(name);
    }

    // Render

    // The inherited style at a point in the tree. color is RGB, or -1 for "none set".
    private static final class Style {
        int color = -1;
        int[] gradient;          // stops, when inside <gradient> / <rainbow> (rainbow = null stops, flag)
        boolean rainbow;
        int span;                // characters the innermost gradient spreads over
        // A position in every enclosing gradient, innermost last. Each visible character moves
        // them all on - even under a color that overrides the gradient there - so a gradient
        // still reaches its last color at the end of its span.
        List<int[]> cursors = new ArrayList<>();
        String decorations = ""; // legacy decoration codes in force, e.g. "lo"

        Style copy() {
            Style s = new Style();
            s.color = color;
            s.gradient = gradient;
            s.rainbow = rainbow;
            s.span = span;
            s.cursors = cursors;
            s.decorations = decorations;
            return s;
        }
    }

    // What has already been written, so a run of same-styled characters costs one code. Starts
    // as the chat default (no color, no decorations): unstyled text needs no code at all.
    private static final class Emitted {
        int color = -1;
        String decorations = "";
    }

    private static void render(Node node, Style inherited, StringBuilder out, Emitted em) {
        if (node.name == null) {
            renderText(node.text, inherited, out, em);
            return;
        }
        Style s = inherited.copy();
        String n = node.name;
        if (NAMED.containsKey(n)) {
            s.color = RGB[Character.digit(NAMED.get(n), 16)];
            s.gradient = null;
            s.rainbow = false;
        } else if (n.startsWith("#") && n.length() == 7) {
            s.color = Integer.parseInt(n.substring(1), 16);
            s.gradient = null;
            s.rainbow = false;
        } else if (isColorAlias(n) && node.args.length > 0) {
            int c = parseColor(node.args[0]);
            if (c >= 0) {
                s.color = c;
                s.gradient = null;
                s.rainbow = false;
            }
        } else if (DECORATIONS.containsKey(n) || DECORATION_CODES.contains(n)) {
            char d = n.startsWith("&") ? n.charAt(1) : DECORATIONS.get(n);
            if (s.decorations.indexOf(d) < 0) s.decorations = s.decorations + d;
        } else if (n.equals("&r")) {
            s.color = -1;
            s.gradient = null;
            s.rainbow = false;
            s.decorations = "";
        } else if (n.equals("gradient") || n.equals("rainbow")) {
            List<Integer> stops = new ArrayList<>();
            if (n.equals("gradient")) {
                for (String a : node.args) {
                    int c = parseColor(a);
                    if (c >= 0) stops.add(c);
                }
                if (stops.isEmpty()) {
                    stops.add(0xFFFFFF);
                    stops.add(0x000000);
                } else if (stops.size() == 1) {
                    stops.add(stops.get(0));
                }
                s.gradient = toArray(stops);
                s.rainbow = false;
            } else {
                s.gradient = null;
                s.rainbow = true;
            }
            s.span = Math.max(1, visibleLength(node));
            List<int[]> cursors = new ArrayList<>(s.cursors);
            cursors.add(new int[]{0});
            s.cursors = cursors;
        }
        for (Node child : node.children) render(child, s, out, em);
    }

    // Codes were all turned into nodes by parse(), so text is just characters in a style.
    // One color per code point, not per char: an emoji is two chars, and a color code between
    // them would split it into two broken halves.
    private static void renderText(String text, Style style, StringBuilder out, Emitted em) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int n = Character.charCount(cp);
            int shown = style.color;
            if (style.rainbow || style.gradient != null) {
                int pos = style.cursors.get(style.cursors.size() - 1)[0];
                shown = style.rainbow ? rainbowAt(pos, style.span) : gradientAt(style.gradient, pos, style.span);
            }
            for (int[] cursor : style.cursors) cursor[0]++;
            emit(shown, style.decorations, out, em, Character.isWhitespace(cp));
            out.append(text, i, i + n);
            i += n;
        }
    }

    private static void emit(int color, String decorations, StringBuilder out, Emitted em, boolean whitespace) {
        // A space needs no color of its own unless a decoration (underline, strike) shows on it.
        if (whitespace && decorations.indexOf('n') < 0 && decorations.indexOf('m') < 0
                && em.decorations.equals(decorations)) {
            return;
        }
        if (color == em.color && decorations.equals(em.decorations)) return;
        if (color >= 0) {
            appendColor(color, out);
        } else {
            out.append(S).append('r');
        }
        for (int i = 0; i < decorations.length(); i++) out.append(S).append(decorations.charAt(i));
        em.color = color;
        em.decorations = decorations;
    }

    // A legacy color when the RGB is exactly one of the 16 (shorter, and readable everywhere),
    // otherwise the "§x§r§r§g§g§b§b" hex form.
    private static void appendColor(int rgb, StringBuilder out) {
        for (int i = 0; i < RGB.length; i++) {
            if (RGB[i] == rgb) {
                out.append(S).append(CODES[i]);
                return;
            }
        }
        out.append(S).append('x');
        for (int shift = 20; shift >= 0; shift -= 4) {
            out.append(S).append(HEX_CHARS[(rgb >>> shift) & 0xF]);
        }
    }

    private static int visibleLength(Node node) {
        if (node.name == null) return node.text.codePointCount(0, node.text.length());
        int n = 0;
        for (Node c : node.children) n += visibleLength(c);
        return n;
    }

    // Color math

    static int gradientAt(int[] stops, int pos, int span) {
        if (span <= 1 || stops.length == 1) return stops[0];
        double t = (double) pos / (double) (span - 1);
        double scaled = t * (stops.length - 1);
        int seg = Math.min((int) Math.floor(scaled), stops.length - 2);
        double local = scaled - seg;
        return lerp(stops[seg], stops[seg + 1], local);
    }

    static int rainbowAt(int pos, int span) {
        float hue = span <= 1 ? 0f : (float) pos / (float) span;
        return hsvToRgb(hue, 1f, 1f);
    }

    private static int lerp(int a, int b, double t) {
        int r = (int) Math.round(((a >> 16) & 0xFF) + (((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * t);
        int g = (int) Math.round(((a >> 8) & 0xFF) + (((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * t);
        int bl = (int) Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * t);
        return (r << 16) | (g << 8) | bl;
    }

    // java.awt.Color.HSBtoRGB without loading AWT on a headless server.
    private static int hsvToRgb(float h, float s, float v) {
        float hh = (h - (float) Math.floor(h)) * 6f;
        int sector = (int) Math.floor(hh);
        float f = hh - sector;
        float p = v * (1 - s), q = v * (1 - s * f), t = v * (1 - s * (1 - f));
        float r, g, b;
        switch (sector) {
            case 0: r = v; g = t; b = p; break;
            case 1: r = q; g = v; b = p; break;
            case 2: r = p; g = v; b = t; break;
            case 3: r = p; g = q; b = v; break;
            case 4: r = t; g = p; b = v; break;
            default: r = v; g = p; b = q; break;
        }
        return (Math.round(r * 255) << 16) | (Math.round(g * 255) << 8) | Math.round(b * 255);
    }

    /** "#ff5555", "ff5555" or a color name -> RGB; -1 when it is neither. */
    static int parseColor(String s) {
        if (s == null) return -1;
        String t = s.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith("#")) t = t.substring(1);
        if (t.length() == 6 && isHex(t, 0, 6)) return Integer.parseInt(t, 16);
        Character code = NAMED.get(t);
        return code == null ? -1 : RGB[Character.digit(code, 16)];
    }

    private static boolean isHex(String s, int from, int len) {
        if (from + len > s.length()) return false;
        for (int i = from; i < from + len; i++) {
            if (Character.digit(s.charAt(i), 16) < 0) return false;
        }
        return true;
    }

    private static int[] toArray(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    // Helpers the platforms and the GG wave use

    /**
     * "§x§r§r§g§g§b§b" -> the nearest of the 16 legacy colors, for a server that has no hex
     * (Bukkit before 1.16). Everything else is left as it is.
     */
    static String downgrade(String legacy) {
        if (legacy == null || (legacy.indexOf(S + "x") < 0 && legacy.indexOf(S + "X") < 0)) return legacy;
        StringBuilder out = new StringBuilder(legacy.length());
        for (int i = 0; i < legacy.length(); i++) {
            char c = legacy.charAt(i);
            if (c == S && i + 13 < legacy.length() && Character.toLowerCase(legacy.charAt(i + 1)) == 'x') {
                StringBuilder hex = new StringBuilder(6);
                boolean ok = true;
                for (int k = 0; k < 6; k++) {
                    int at = i + 2 + k * 2;
                    if (legacy.charAt(at) != S || Character.digit(legacy.charAt(at + 1), 16) < 0) {
                        ok = false;
                        break;
                    }
                    hex.append(legacy.charAt(at + 1));
                }
                if (ok) {
                    out.append(S).append(nearest(Integer.parseInt(hex.toString(), 16)));
                    i += 13;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    static char nearest(int rgb) {
        int best = 0;
        long bestDist = Long.MAX_VALUE;
        for (int i = 0; i < RGB.length; i++) {
            long dr = ((rgb >> 16) & 0xFF) - ((RGB[i] >> 16) & 0xFF);
            long dg = ((rgb >> 8) & 0xFF) - ((RGB[i] >> 8) & 0xFF);
            long db = (rgb & 0xFF) - (RGB[i] & 0xFF);
            long d = dr * dr + dg * dg + db * db;
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return CODES[best];
    }

    /**
     * A player's own words, painted - never parsed. Color codes and tags a player typed are
     * removed first, so chat cannot smuggle formatting in through a GG.
     *
     * @param style "rainbow", "gradient" or "solid"
     */
    static String paint(String playerText, String style, int[] colors) {
        String plain = strip(playerText);
        StringBuilder out = new StringBuilder(plain.length() * 14);
        Emitted em = new Emitted();
        int span = Math.max(1, plain.codePointCount(0, plain.length()));
        int[] stops = colors == null || colors.length == 0 ? new int[]{0xFF55FF, 0x55FFFF} : colors;
        String mode = style == null ? "rainbow" : style.toLowerCase(Locale.ROOT);
        int pos = 0;
        for (int i = 0; i < plain.length(); pos++) {
            int cp = plain.codePointAt(i);
            int n = Character.charCount(cp);
            int c;
            if (mode.equals("solid")) c = stops[0];
            else if (mode.equals("gradient")) c = gradientAt(stops.length == 1 ? new int[]{stops[0], stops[0]} : stops, pos, span);
            else c = rainbowAt(pos, span);
            emit(c, "", out, em, Character.isWhitespace(cp));
            out.append(plain, i, i + n);
            i += n;
        }
        return out.toString();
    }

    /** Legacy codes and angle-bracket tags removed: what a player typed, as plain text. */
    static String strip(String s) {
        if (s == null) return "";
        String noTags = STRIP_TAGS.matcher(s).replaceAll("");
        return STRIP_LEGACY.matcher(noTags).replaceAll("").replace("§", "");
    }

    /**
     * A value going into a template - a product name, a player name - kept literal: its "<"
     * escaped so it cannot open a tag, its color codes removed so it cannot recolor the line.
     * Backslashes go too, or a trailing one would escape the template's next tag.
     */
    static String literal(String value) {
        if (value == null) return "";
        return STRIP_SECTION_PAIR.matcher(value).replaceAll("").replace("\\", "").replace("<", "\\<").replace("&", "");
    }
}
