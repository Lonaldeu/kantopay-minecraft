package dev.lonaldeo.kantopay;

import com.google.gson.JsonElement;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/**
 * Compile-time command/permission adapter for Minecraft 26.4+:
 * {@code LEVEL_GAMEMASTERS} moved to {@link CommandPermissionLevels}, and
 * {@link Commands} freezes its command tree into {@link ParseBox} and
 * {@code SuggestionBox} instead of exposing a mutable {@code getDispatcher()}.
 * Optionally delegates to Fabric Permissions API (Lucko) when installed.
 */
final class ModPerms {

    private static final Predicate<CommandSourceStack> GAMEMASTERS = Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS);
    private static final Method FABRIC_PERM_CHECK = findFabricPermCheck();

    private ModPerms() {}

    private static Method findFabricPermCheck() {
        try {
            Class<?> cls = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
            return cls.getMethod("check", CommandSourceStack.class, String.class, boolean.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Op level 2, the level every vanilla admin command requires. */
    static Predicate<CommandSourceStack> gamemasters() {
        return GAMEMASTERS;
    }

    static boolean has(CommandSourceStack src, String node, boolean defaultValue) {
        if (src == null) return false;
        boolean fallback = defaultValue || GAMEMASTERS.test(src);
        if (FABRIC_PERM_CHECK != null && node != null) {
            try {
                Object res = FABRIC_PERM_CHECK.invoke(null, src, node, fallback);
                if (res instanceof Boolean) return (Boolean) res;
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    static Predicate<CommandSourceStack> node(String node, boolean defaultValue) {
        return src -> has(src, node, defaultValue);
    }

    static Predicate<CommandSourceStack> playerNode(String node) {
        return src -> has(src, node, true);
    }

    /**
     * Minecraft 26.4+ freezes the command tree at registration time, so dynamic
     * post-startup registration is skipped (commands register during startup and /reload).
     */
    static CommandDispatcher<CommandSourceStack> dispatcherOrNull(MinecraftServer server) {
        return null;
    }

    static Collection<String> installedCommandRoots(MinecraftServer server) {
        List<String> out = new ArrayList<>();
        try {
            JsonElement report = server.getCommands().suggestionBox().dumpReport();
            if (report != null && report.isJsonObject()) {
                JsonElement children = report.getAsJsonObject().get("children");
                if (children != null && children.isJsonObject()) {
                    out.addAll(children.getAsJsonObject().keySet());
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static String cannotRun(MinecraftServer server, String command) {
        ParseBox.Result result = server.getCommands().parseBox()
                .parse(command, ParseContext.of(server.createCommandSourceStack()));
        try {
            result.unpack();
            return null;
        } catch (CommandSyntaxException ex) {
            if (result.isEmpty()) {
                return CommandSafety.noSuchCommand(command.trim().split("\\s+", 2)[0]);
            }
            return ex.getMessage();
        }
    }
}
