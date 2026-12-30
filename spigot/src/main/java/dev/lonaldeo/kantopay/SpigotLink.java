package dev.lonaldeo.kantopay;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.entity.Player;

/**
 * The only class that touches bungee-chat, and deliberately nothing else lives here.
 *
 * CraftBukkit does not bundle bungee-chat (Spigot adds it), and the JVM verifier resolves
 * these component types while LOADING the class that uses them - before any method runs,
 * so a try/catch around the call is useless. When this code sat in KantoPayPlugin the whole
 * plugin failed to load on CraftBukkit 1.8.8 with NoClassDefFoundError. Here, the error
 * lands when SpigotLink itself is first touched, inside sendLink's catch, and the
 * plain-text fallback runs instead.
 */
final class SpigotLink {

    private SpigotLink() {}

    @SuppressWarnings("deprecation") // HoverEvent(Action, BaseComponent[]) works on 1.8; the
    // content-based replacement doesn't exist there.
    static void send(Player p, String label, String url) {
        TextComponent c = new TextComponent(Chat.color(label));
        c.setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
        c.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new ComponentBuilder("§7Open: §f" + url).create()));
        p.spigot().sendMessage(c);
    }

    @SuppressWarnings("deprecation") // HoverEvent(Action, BaseComponent[]) works on 1.8
    static void sendCommand(Player p, String label, String command, String hover) {
        TextComponent c = new TextComponent(Chat.color(label));
        c.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        if (hover != null && !hover.isEmpty()) {
            c.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    new ComponentBuilder(Chat.color(hover)).create()));
        }
        p.spigot().sendMessage(c);
    }

    @SuppressWarnings("deprecation") // HoverEvent(Action, BaseComponent[]) works on 1.8
    static void sendSuggest(Player p, String label, String command, String hover) {
        TextComponent c = new TextComponent(Chat.color(label));
        c.setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, command));
        if (hover != null && !hover.isEmpty()) {
            c.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    new ComponentBuilder(Chat.color(hover)).create()));
        }
        p.spigot().sendMessage(c);
    }
}
