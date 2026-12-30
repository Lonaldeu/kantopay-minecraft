package dev.lonaldeo.kantopay;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;

/**
 * KantoPay's text -> a chat component, for every line the mod loaders show a player.
 *
 * The vanilla client reads the 16 "§" codes inside literal text, but not the BungeeCord hex form
 * "§x§r§r§g§g§b§b" that {@link RichText} writes: it would show a stray x and six wrong colors. So
 * the codes are turned into real component styles here instead of being left in the text.
 */
final class ModText {

    private ModText() {}

    private static final char S = '§';

    /**
     * Raw messages.yml / config.yml text for one player (Platform.sendMessage): &amp; codes,
     * &amp;#rrggbb and MiniMessage, rendered by {@link RichText}. Only raw text comes here. A line
     * RichText already rendered must go to {@link #legacy} instead: rendering it twice would turn
     * the escaped "\<" of a product name back into a live tag (see RichText.literal).
     */
    static MutableComponent of(String text) {
        if (text == null || text.isEmpty()) return Component.empty();
        return legacy(RichText.toLegacy(text));
    }

    /**
     * Legacy "§" text -> a component: 0-9 a-f, the "§x" hex form, k l m n o, r. Legacy semantics,
     * which Style.applyLegacyFormat already implements: a color (hex too) clears the
     * decorations before it, and r clears everything.
     */
    static MutableComponent legacy(String s) {
        return legacyWithBase(s, Style.EMPTY);
    }

    /**
     * Item name / lore line for chest GUIs: renders {@code &}/{@code §} and MiniMessage
     * {@code <gradient>}/{@code <rainbow>}/{@code <#hex>} with {@code italic=false} unless
     * explicitly styled with {@code &o}/{@code <italic>}.
     */
    static MutableComponent itemLine(String raw, ChatFormatting defaultColor) {
        if (ShopData.isBlankItemName(raw)) {
            return Component.empty().setStyle(Style.EMPTY.withItalic(false));
        }
        Style base = Style.EMPTY.withItalic(false).withColor(defaultColor);
        return legacyWithBase(ShopData.renderItemLine(raw, ""), base);
    }

    private static MutableComponent legacyWithBase(String s, Style base) {
        MutableComponent out = Component.empty();
        if (s == null) return out;
        Style style = base;
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == S && i + 1 < s.length()) {
                char code = Character.toLowerCase(s.charAt(i + 1));
                int rgb = code == 'x' ? hex(s, i + 2) : -1;
                ChatFormatting f = code == 'x' ? null : ChatFormatting.getByCode(code);
                if (rgb >= 0 || f != null) {
                    flush(out, run, style);
                    if (rgb >= 0) {
                        style = base.withColor(TextColor.fromRgb(rgb));
                    } else if (f == ChatFormatting.RESET) {
                        style = base;
                    } else if (f == ChatFormatting.BOLD || f == ChatFormatting.ITALIC
                            || f == ChatFormatting.UNDERLINE || f == ChatFormatting.STRIKETHROUGH
                            || f == ChatFormatting.OBFUSCATED) {
                        style = style.applyLegacyFormat(f);
                    } else {
                        style = base.withColor(f);
                    }
                    i += rgb >= 0 ? 13 : 1;
                    continue;
                }
            }
            run.append(c);
        }
        flush(out, run, style);
        return out;
    }

    // The six "§r" pairs after "§x" as one RGB value, or -1 when they are not all there.
    private static int hex(String s, int from) {
        if (from + 11 >= s.length()) return -1;
        int rgb = 0;
        for (int k = 0; k < 6; k++) {
            int d = Character.digit(s.charAt(from + 2 * k + 1), 16);
            if (s.charAt(from + 2 * k) != S || d < 0) return -1;
            rgb = rgb << 4 | d;
        }
        return rgb;
    }

    private static void flush(MutableComponent out, StringBuilder run, Style style) {
        if (run.length() == 0) return;
        out.append(Component.literal(run.toString()).setStyle(style));
        run.setLength(0);
    }
}
