package dev.lonaldeo.kantopay;

import io.github.miniplaceholders.api.Expansion;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.ArgumentQueue;
import net.kyori.adventure.identity.Identity;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

/**
 * MiniPlaceholders expansion backed by {@link Placeholders}. Only loaded when MiniPlaceholders
 * is installed. Joins tag arguments with {@code _} (e.g. {@code <kantopay_top:'1':'name'>}).
 */
final class KantoPayMiniPlaceholders {

    private KantoPayMiniPlaceholders() {
    }

    // Built and registered by a platform only when MiniPlaceholders is installed. Returns
    // Object rather than Expansion so callers never name a MiniPlaceholders type - that is
    // what keeps this class unloaded on servers without it.
    static Object register(KantoPayCore core, String version) {
        Expansion expansion = Expansion.builder("kantopay")
                .author("lonaldeo")
                .version(version)
                .globalPlaceholder("info", (queue, ctx) -> tag(core, null, join(queue)))
                .globalPlaceholder("goal", (queue, ctx) -> tag(core, null, "goal_" + join(queue)))
                .globalPlaceholder("top", (queue, ctx) -> tag(core, null, "top_" + join(queue)))
                .globalPlaceholder("recent", (queue, ctx) -> tag(core, null, "recent_" + join(queue)))
                /*
                 * Viewer-scoped. Identified through Adventure's own NAME pointer rather
                 * than any platform's Player type: this class is shared by Spigot and
                 * Velocity, and on Spigot Player does not even extend Audience (it does
                 * only on Paper). The pointer is empty for a non-player audience such as
                 * the console, and the shared resolver already renders that as "-".
                 */
                .audiencePlaceholder("player", (viewer, queue, ctx) ->
                        tag(core, viewer.get(Identity.NAME).orElse(null), "player_" + join(queue)))
                .build();
        expansion.register();
        return expansion;
    }

    static void unregister(Object expansion) {
        ((Expansion) expansion).unregister();
    }

    // Joins the tag's arguments with '_' so <kantopay_top:'1':'name'> becomes "top_1_name",
    // matching the PlaceholderAPI spelling exactly.
    private static String join(ArgumentQueue queue) {
        StringBuilder sb = new StringBuilder();
        while (queue.hasNext()) {
            if (sb.length() > 0) sb.append('_');
            sb.append(queue.pop().value());
        }
        return sb.toString();
    }

    private static Tag tag(KantoPayCore core, String viewer, String key) {
        String value = Placeholders.resolve(core, viewer, key);
        if (value == null) {
            // Unknown key. Render it visibly rather than silently blank, so a typo in a
            // scoreboard config is obvious instead of looking like "no data".
            value = "<?" + key + ">";
        }
        return Tag.selfClosingInserting(component(value));
    }

    // Values may carry legacy § codes (the goal bar builds one). Deserialize so they render
    // as real formatting instead of literal "§a" in a MiniMessage pipeline.
    private static Component component(String value) {
        if (value.indexOf('§') >= 0) {
            return LegacyComponentSerializer.legacySection().deserialize(value);
        }
        return Component.text(value);
    }
}
