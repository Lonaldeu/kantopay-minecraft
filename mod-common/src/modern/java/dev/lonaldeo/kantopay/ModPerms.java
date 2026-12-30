package dev.lonaldeo.kantopay;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/**
 * Compile-time command/permission adapter for Minecraft 1.21.11 - 26.3:
 * permissions are PermissionCheck objects ({@code Commands.LEVEL_GAMEMASTERS}), and
 * {@code Commands#getDispatcher()} still exposes the live Brigadier dispatcher.
 */
final class ModPerms {

    private ModPerms() {}

    /** Op level 2, the level every vanilla admin command requires. */
    static Predicate<CommandSourceStack> gamemasters() {
        return Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);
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
