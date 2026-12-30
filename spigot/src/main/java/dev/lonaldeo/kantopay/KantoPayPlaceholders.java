package dev.lonaldeo.kantopay;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;

/**
 * PlaceholderAPI expansion backed by {@link Placeholders}. Only loaded when PlaceholderAPI is installed.
 */
public class KantoPayPlaceholders extends PlaceholderExpansion {

    private final KantoPayPlugin plugin;

    KantoPayPlaceholders(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getIdentifier() {
        return "kantopay";
    }

    @Override
    public String getAuthor() {
        return "lonaldeo";
    }

    @Override
    public String getVersion() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public boolean persist() {
        // Stay registered across PlaceholderAPI reloads.
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        // null return = unknown key; PlaceholderAPI then leaves the raw text in place.
        return Placeholders.resolve(plugin.core, player == null ? null : player.getName(), params);
    }

    static String setPlaceholders(org.bukkit.entity.Player player, String text) {
        return me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(player, text);
    }
}
