package dev.lonaldeo.kantopay;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/**
 * Compile-time command/permission adapter for Minecraft 1.21.11 - 26.3:
 * permissions are PermissionCheck objects ({@code Commands.LEVEL_GAMEMASTERS}), and
 * {@code Commands#getDispatcher()} still exposes the live Brigadier dispatcher.
 * Optionally delegates to Fabric Permissions API (Lucko) when installed.
 */
final class ModPerms {

    private static final Predicate<CommandSourceStack> GAMEMASTERS = Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);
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

    static CommandDispatcher<CommandSourceStack> dispatcherOrNull(MinecraftServer server) {
        return server.getCommands().getDispatcher();
    }

    static Collection<String> installedCommandRoots(MinecraftServer server) {
        List<String> out = new ArrayList<>();
        try {
            for (CommandNode<CommandSourceStack> node : server.getCommands().getDispatcher().getRoot().getChildren()) {
                out.add(node.getName());
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static String cannotRun(MinecraftServer server, String command) {
        ParseResults<CommandSourceStack> parse = server.getCommands().getDispatcher()
                .parse(command, server.createCommandSourceStack());
        if (parse.getReader().canRead()) {
            if (parse.getContext().getRange().isEmpty()) {
                return CommandSafety.noSuchCommand(command.trim().split("\\s+", 2)[0]);
            }
            if (parse.getExceptions().size() == 1) {
                return parse.getExceptions().values().iterator().next().getMessage();
            }
            return CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherUnknownArgument()
                    .createWithContext(parse.getReader()).getMessage();
        }
        return parse.getContext().getLastChild().getCommand() == null ? "incomplete command: " + command : null;
    }
}
