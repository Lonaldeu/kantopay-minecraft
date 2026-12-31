package dev.lonaldeo.kantopay;

import java.util.Locale;

/**
 * Text helpers shared by every platform. Pure functions: no color rendering, no
 * sending - those belong to the platform, which knows what its chat can display.
 */
final class Chat {

    private Chat() {
    }

    // Substitute {placeholder} pairs: fmt(s, "{a}", a, "{b}", b).
    static String fmt(String s, String... pairs) {
        if (s == null) return "";
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            s = s.replace(pairs[i], pairs[i + 1] == null ? "" : pairs[i + 1]);
        }
        return s;
    }

    // '&' color codes to the section sign every Minecraft chat understands.
    static String color(String s) {
        return s == null ? "" : s.replace('&', '§');
    }

    // Strips color codes from server-controlled text so a compromised API can't inject
    // formatting/phishing into player chat. NOT applied to URLs (which may legitimately
    // contain '&' in query strings).
    static String sanitize(String s) {
        return s == null ? "" : s.replace("§", "").replace("&", "");
    }

    private static final java.util.regex.Pattern TAGS = java.util.regex.Pattern.compile("<[^<>]*>");

    static boolean isHttpUrl(String s) {
        if (s == null) return false;
        String t = s.trim();
        String l = t.toLowerCase(Locale.ROOT);
        if (!l.startsWith("http://") && !l.startsWith("https://")) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c <= ' ' || c == 0x7F) return false;
        }
        return true;
    }

    // The heuristic both platforms use to decide between MiniMessage and legacy codes.
    static boolean looksLikeMiniMessage(String s) {
        return s != null && s.indexOf('<') >= 0 && s.indexOf('>') >= 0 && !hasLegacyCodes(s);
    }

    // A line with "&"/"§" codes is not MiniMessage, whatever angle brackets it holds: real
    // MiniMessage would print the codes as written. That covers a template mixing the two, and a
    // legacy template with a product name escaped as "\<VIP>" (RichText.literal) - RichText
    // renders both. Only text OUTSIDE tags counts: "&ref=" in a <click:open_url:...> link is part
    // of the URL, not a color, and that line is real MiniMessage.
    static boolean hasLegacyCodes(String s) {
        if (s.indexOf('§') >= 0) return true;
        String outside = TAGS.matcher(s).replaceAll("");
        for (int i = 0; i + 1 < outside.length(); i++) {
            if (outside.charAt(i) == '&'
                    && "0123456789abcdefklmnorx#".indexOf(Character.toLowerCase(outside.charAt(i + 1))) >= 0) {
                return true;
            }
        }
        return false;
    }
}
