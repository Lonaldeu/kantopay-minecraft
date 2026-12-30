package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for RichText formatting and GG-wave matching.
 */
class RichTextTest {

    // The words celebrations.yml ships with.
    private static final List<String> DEFAULT_WORDS = Arrays.asList("gg", "ggs", "ggwp", "gg wp", "good game");

    // ToLegacy

    @Test
    void ampersandCodesBecomeSectionCodes() {
        assertEquals("§aHi", RichText.toLegacy("&aHi"));
        // A decoration after a color keeps the color; the space between needs no code.
        assertEquals("§aHi §a§lthere", RichText.toLegacy("&aHi &lthere"));
    }

    @Test
    void closingTagResetsOnTheFirstVisibleCharacter() {
        // The space still counts as red (a space shows no color), so the reset waits for "t".
        assertEquals("§chi §rthere", RichText.toLegacy("<red>hi</red> there"));
    }

    @Test
    void hexWrittenEitherWayRendersTheBungeeCordForm() {
        assertEquals("§x§1§2§3§4§5§6ab", RichText.toLegacy("<#123456>ab"));
        assertEquals("§x§1§2§3§4§5§6ab", RichText.toLegacy("&#123456ab"));
    }

    @Test
    void codeAppliesUntilClosingTag() {
        // "&a" stays in force across the bold tag, and after it: the line is green throughout.
        assertEquals("§aThanks §a§lSteve§a for buying!", RichText.toLegacy("&aThanks <bold>Steve</bold> for buying!"));
        assertEquals("§7Thanks §6Steve §7for the support", RichText.toLegacy("&7Thanks <gold>Steve</gold> for the support"));
        // A decoration code before a rainbow keeps the rainbow bold.
        assertTrue(RichText.toLegacy("&l<rainbow>ab</rainbow>").contains("§l"));
        // Legacy semantics among codes: a new color ends the decoration before it.
        assertEquals("§a§lHi §cthere", RichText.toLegacy("&a&lHi &cthere"));
        // A code opened inside a tag ends with that tag.
        assertEquals("§c§lA§rB", RichText.toLegacy("<red>&lA</red>B"));
    }

    @Test
    void everyHexSpellingIsAColour() {
        String want = "§x§f§f§5§5§0§0Thanks";
        assertEquals(want, RichText.toLegacy("&x&f&f&5&5&0&0Thanks"));   // EssentialsX style
        assertEquals(want, RichText.toLegacy("§x§f§f§5§5§0§0Thanks"));
        assertEquals(want, RichText.toLegacy("&#ff5500Thanks"));
        assertEquals(want, RichText.toLegacy("<#ff5500>Thanks"));
    }

    @Test
    void gradientReachesEndColorAroundOverride() {
        String out = RichText.toLegacy("<gradient:#ff0000:#0000ff>ab <red>X</red> cd</gradient>");
        assertTrue(out.endsWith("§x§0§0§0§0§f§fd") || out.endsWith("§9d") || out.contains("§x§0§0§0§0§f§fd"), out);
    }

    @Test
    void oddInputNeverThrows() {
        assertEquals("<:>", RichText.toLegacy("<:>"));
        assertEquals("</:>", RichText.toLegacy("</:>"));
        assertEquals("a & b", RichText.toLegacy("a & b"));
        assertEquals("&", RichText.toLegacy("&"));
    }

    @Test
    void miniMessageIsGuessedOnlyWithoutLegacyCodes() {
        assertTrue(Chat.looksLikeMiniMessage("<gold>Thanks \\<VIP>"));
        assertFalse(Chat.looksLikeMiniMessage("&aYour \\<VIP> Rank has been delivered!"));
        assertFalse(Chat.looksLikeMiniMessage("&a<bold>mixed"));
        assertFalse(Chat.looksLikeMiniMessage("plain text"));
        // "&ref=" inside a tag is part of a URL, not a color code.
        assertTrue(Chat.looksLikeMiniMessage("<green>Join <click:open_url:'https://x.gg/?a=1&ref=store'>here</click>"));
    }

    @Test
    void emojiNotSplitByColor() {
        String out = RichText.toLegacy("<rainbow>GG 🎉 wow</rainbow>");
        assertTrue(out.contains("🎉"), out);
        String painted = RichText.paint("GG 🎉", "rainbow", null);
        assertTrue(painted.contains("🎉"), painted);
    }

    @Test
    void deepNestingIsCappedNotFatal() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 5000; i++) b.append("<bold>").append("&l");
        b.append("x");
        assertTrue(RichText.toLegacy(b.toString()).endsWith("x"));
    }

    @Test
    void textThatArrivesAlreadyInHexKeepsItsColour() {
        // A platform's own output rendered a second time must not turn "§x" into a stray code.
        assertEquals("§x§1§2§3§4§5§6ab", RichText.toLegacy("§x§1§2§3§4§5§6ab"));
        assertEquals("§x§1§2§3§4§5§6a§cb", RichText.toLegacy("§x§1§2§3§4§5§6a&cb"));
    }

    @Test
    void closingADecorationRestoresTheColourWithoutIt() {
        assertEquals("§c§lA§cB", RichText.toLegacy("<red><bold>A</bold>B</red>"));
    }

    @Test
    void textThatIsNotATagIsLeftAlone() {
        assertEquals("I <3 you", RichText.toLegacy("I <3 you"));
        assertEquals("<red>x", RichText.toLegacy("\\<red>x"));
        assertEquals("", RichText.toLegacy(null));
    }

    @Test
    void twoStopGradientRunsFromTheFirstColourToTheSecond() {
        String out = RichText.toLegacy("<gradient:#ff0000:#0000ff>abc</gradient>");
        assertTrue(out.startsWith("§x§f§f§0§0§0§0a"), out);
        assertTrue(out.endsWith("§x§0§0§0§0§f§fc"), out);
    }

    @Test
    void rainbowGivesEveryCharacterItsOwnColour() {
        String out = RichText.toLegacy("<rainbow>abcdef</rainbow>");
        assertTrue(colourCodes(out) >= 5, out);
        assertEquals("abcdef", RichText.strip(out));
    }

    // Helpers

    @Test
    void downgradePicksTheNearestLegacyColour() {
        assertEquals("§chi", RichText.downgrade("§x§f§f§5§5§5§5hi"));
        // Text with no hex passes through untouched.
        assertEquals("§chi", RichText.downgrade("§chi"));
    }

    @Test
    void literalValuesCannotOpenATagOrRecolourTheLine() {
        // Every "&" goes, not only one that starts a code: toLegacy has no escape for "&" yet,
        // so "Rank & Kit" becomes "Rank  Kit". Update this line if RichText gains one.
        assertEquals("\\<red>VIP  Co", RichText.literal("<red>VIP & Co§c"));
        assertEquals("Thanks <red>VIP", RichText.toLegacy("Thanks " + RichText.literal("<red>VIP")));
    }

    @Test
    void paintDropsWhatThePlayerTypedAndUsesOnlyTheConfiguredColour() {
        assertEquals("§x§1§2§3§4§5§6gg", RichText.paint("&cgg<bold>", "solid", new int[]{0x123456}));
    }

    // The GG wave

    @Test
    void cheersAreRecognised() {
        assertTrue(Celebrations.isCheer("gg", DEFAULT_WORDS));
        assertTrue(Celebrations.isCheer("GG!!", DEFAULT_WORDS));
        assertTrue(Celebrations.isCheer("gggg", DEFAULT_WORDS));
        assertTrue(Celebrations.isCheer("gg wp", DEFAULT_WORDS));
        assertTrue(Celebrations.isCheer("gg gg", DEFAULT_WORDS));
        assertTrue(Celebrations.isCheer("Poggers!", Collections.singletonList("poggers")));
    }

    @Test
    void anythingElseIsNotACheer() {
        assertFalse(Celebrations.isCheer("gg guys this sucks", DEFAULT_WORDS));
        assertFalse(Celebrations.isCheer("egg", DEFAULT_WORDS));
        assertFalse(Celebrations.isCheer("", DEFAULT_WORDS));
    }

    // Color codes in legacy text: "§x" hex counts once, and so does each plain color code.
    private static int colourCodes(String legacy) {
        int n = 0;
        for (int i = 0; i + 1 < legacy.length(); i++) {
            if (legacy.charAt(i) != '§') continue;
            char c = Character.toLowerCase(legacy.charAt(i + 1));
            if (c == 'x') {
                n++;
                i += 13;
            } else if (Character.digit(c, 16) >= 0) {
                n++;
                i++;
            }
        }
        return n;
    }
}
