package dev.lonaldeo.kantopay;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders seller menu text (names, lore, titles) to LEGACY § strings so it works on
 * Bukkit/Spigot/Paper from 1.8 to latest - no Adventure dependency.
 *
 * Accepts legacy {@code &}/{@code §} codes and a practical subset of MiniMessage:
 * named colors ({@code <red>}...), hex ({@code <#ff0000>} / {@code <color:#ff0000>} /
 * {@code &#ff0000}), decorations ({@code <bold>}...), and {@code <reset>}. Hex renders via
 * the §x format on 1.16+ and is mapped to the nearest legacy color on older servers.
 * {@code <gradient>}/{@code <rainbow>} spans render in their first/visible color rather
 * than interpolating (a true gradient needs hex, which 1.8 cannot show anyway).
 */
final class Text {

    static final char S = '§';
    // Whether this server's chat reads "§x§r§r§g§g§b§b" hex: decided once, used everywhere.
    static final boolean HEX = detectHexSupport();

    private static final Pattern HEX_TAG = Pattern.compile("(?i)<(?:#|color:#)([0-9a-f]{6})>");
    private static final Pattern HEX_AMP = Pattern.compile("(?i)[&§]#([0-9a-f]{6})");
    private static final Pattern GRADIENT = Pattern.compile("(?is)<gradient:([^>]*)>(.*?)</gradient>");
    private static final Pattern RAINBOW = Pattern.compile("(?is)<rainbow[^>]*>(.*?)</rainbow>");
    private static final Pattern NAMED_TAG = Pattern.compile("(?i)</?([a-z_]+)>");
    private static final Pattern AMP_CODE = Pattern.compile("(?i)&([0-9a-fk-or])");

    // 16 legacy colors as RGB, for nearest-color mapping when hex isn't supported.
    private static final int[][] LEGACY_RGB = {
            {0, 0, 0}, {0, 0, 170}, {0, 170, 0}, {0, 170, 170},
            {170, 0, 0}, {170, 0, 170}, {255, 170, 0}, {170, 170, 170},
            {85, 85, 85}, {85, 85, 255}, {85, 255, 85}, {85, 255, 255},
            {255, 85, 85}, {255, 85, 255}, {255, 255, 85}, {255, 255, 255}};
    private static final char[] LEGACY_CHAR =
            {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'};

    private Text() {
    }

    /** Convert a seller string (legacy and/or MiniMessage) to a legacy § string. */
    static String legacy(String s) {
        if (s == null) return "";
        // Gradient/rainbow: render the span in its first/visible color (no per-char hex;
        // a true gradient needs hex, which 1.8 can't show anyway).
        s = applyGradient(s);
        s = RAINBOW.matcher(s).replaceAll("$1");
        // Hex: <#rrggbb> / <color:#rrggbb> and &#rrggbb -> legacy hex (or nearest color).
        s = replaceHex(HEX_TAG, s);
        s = replaceHex(HEX_AMP, s);
        // Named MiniMessage tags (colors, decorations, reset). Unknown/closing tags drop.
        s = replaceNamedTags(s);
        // Finally legacy & codes -> §.
        s = AMP_CODE.matcher(s).replaceAll(S + "$1");
        return s;
    }

    /**
     * Legacy text as this server can show it: unchanged where there is hex, and every "§x"
     * color mapped to the nearest of the 16 classic ones where there is not (before 1.16, or
     * CraftBukkit without bungee-chat, which cannot be asked). Without this a 1.8 client shows
     * the raw "x" and hex digits between the colors.
     */
    static String fit(String legacy) {
        return HEX ? legacy : RichText.downgrade(legacy);
    }

    // "<gradient:#a:#b:...>text</gradient>" -> first color applied to the whole span.
    private static String applyGradient(String s) {
        Matcher m = GRADIENT.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String first = m.group(1).split(":")[0].trim();
            String code;
            // The gradient color group isn't hex-validated by the regex, so check before
            // parsing - otherwise a bad color (e.g. <gradient:#zzzzzz>) throws on <1.16.
            if (first.startsWith("#") && first.length() >= 7 && isHex6(first.substring(1, 7))) {
                code = hexLegacy(first.substring(1, 7));
            } else {
                code = namedCode(first.toLowerCase());
            }
            m.appendReplacement(out, Matcher.quoteReplacement(code + m.group(2)));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String replaceHex(Pattern p, String s) {
        Matcher m = p.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(hexLegacy(m.group(1))));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String replaceNamedTags(String s) {
        Matcher m = NAMED_TAG.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            boolean closing = m.group(0).charAt(1) == '/';
            String code = namedCode(m.group(1).toLowerCase());
            // A closing tag has no legacy equivalent; only <reset>/<r> resets. Drop others.
            m.appendReplacement(out, Matcher.quoteReplacement(closing ? "" : code));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String namedCode(String name) {
        switch (name) {
            case "black": return S + "0";
            case "dark_blue": return S + "1";
            case "dark_green": return S + "2";
            case "dark_aqua": return S + "3";
            case "dark_red": return S + "4";
            case "dark_purple": return S + "5";
            case "gold": return S + "6";
            case "gray": case "grey": return S + "7";
            case "dark_gray": case "dark_grey": return S + "8";
            case "blue": return S + "9";
            case "green": return S + "a";
            case "aqua": return S + "b";
            case "red": return S + "c";
            case "light_purple": return S + "d";
            case "yellow": return S + "e";
            case "white": return S + "f";
            case "bold": case "b": return S + "l";
            case "italic": case "i": case "em": return S + "o";
            case "underlined": case "u": return S + "n";
            case "strikethrough": case "st": return S + "m";
            case "obfuscated": case "obf": return S + "k";
            case "reset": case "r": return S + "r";
            default: return ""; // unknown tag -> drop (e.g. <click>, <hover>, font, etc.)
        }
    }

    private static boolean isHex6(String s) {
        if (s.length() != 6) return false;
        for (int i = 0; i < 6; i++) {
            char c = Character.toLowerCase(s.charAt(i));
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false;
        }
        return true;
    }

    /** A 6-hex string -> §x§r§r§g§g§b§b on 1.16+, else the nearest legacy color code. */
    private static String hexLegacy(String hex) {
        if (!isHex6(hex)) return "" + S + "f"; // defensive: never throw on bad input
        if (HEX) {
            StringBuilder sb = new StringBuilder(14).append(S).append('x');
            for (int i = 0; i < 6; i++) sb.append(S).append(Character.toLowerCase(hex.charAt(i)));
            return sb.toString();
        }
        int r = Integer.parseInt(hex.substring(0, 2), 16);
        int g = Integer.parseInt(hex.substring(2, 4), 16);
        int b = Integer.parseInt(hex.substring(4, 6), 16);
        int best = 0, bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < LEGACY_RGB.length; i++) {
            int dr = r - LEGACY_RGB[i][0], dg = g - LEGACY_RGB[i][1], db = b - LEGACY_RGB[i][2];
            int d = dr * dr + dg * dg + db * db;
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return "" + S + LEGACY_CHAR[best];
    }

    private static boolean detectHexSupport() {
        // Spigot added net.md_5.bungee.api.ChatColor.of(String) in 1.16.
        try {
            net.md_5.bungee.api.ChatColor.class.getMethod("of", String.class);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
