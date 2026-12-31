package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.SimpleCommandMap;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Registers top-level {@code /<command>} aliases for the active shop command (default {@code /buy},
 * customizable in Dashboard or {@code config.yml} so Tebex/other stores keep {@code /buy}) plus
 * dashboard menus that set {@code top_command: true}, yielding politely to any command already
 * claimed by the server or another plugin.
 */
final class DynamicMenuCommands {

    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "kantopay", "kp", "kpbuy", "cart", "renew", "gift", "purchases", "redeliver",
            "help", "stop", "op", "deop", "reload", "plugins", "pl", "version", "ver"
    ));

    private final KantoPayPlugin plugin;
    private final Map<String, Command> registered = new HashMap<>();
    private final Map<String, Command> registeredBuy = new HashMap<>();
    private final Set<String> warnedCollisions = new HashSet<>();
    private boolean lastConnected = false;
    private boolean syncScheduled = false;
    private int syncEpoch = 0;

    private static final Method UPDATE_COMMANDS_METHOD = findUpdateCommandsMethod();

    DynamicMenuCommands(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    synchronized boolean hasActiveBuyCommand() {
        return !registeredBuy.isEmpty();
    }

    synchronized boolean isRegistered(String command) {
        if (command == null) return false;
        String lower = command.toLowerCase(Locale.ROOT);
        return registered.containsKey(lower) || registeredBuy.containsKey(lower);
    }

    synchronized void syncMenus(List<ShopData.Menu> menus) {
        syncMenus(menus, false);
    }

    synchronized void syncMenus(List<ShopData.Menu> menus, boolean initialBoot) {
        CommandMap map = commandMap();
        if (map == null) return;
        Map<String, Command> known = knownCommands(map);
        String prefix = plugin.getName().toLowerCase(Locale.ROOT);

        boolean connected = plugin.core.isConnected();
        boolean registerAtBoot = initialBoot && plugin.core.api.hasKey();
        boolean wantCommands = connected || registerAtBoot;
        Set<String> desiredBuy = new LinkedHashSet<>();
        if (wantCommands) {
            String primaryBuy = plugin.core.shop.activeBuyCommand();
            if (primaryBuy == null && registerAtBoot) {
                String cfgBuy = plugin.config().getString("buy-command", "auto");
                String norm = cfgBuy == null ? "auto" : cfgBuy.trim().toLowerCase(Locale.ROOT);
                if (norm.isEmpty() || "auto".equals(norm)) {
                    primaryBuy = "buy";
                } else if (!"none".equals(norm) && !"off".equals(norm) && !"disabled".equals(norm)) {
                    primaryBuy = norm.startsWith("/") ? norm.substring(1) : norm;
                }
            }
            if (primaryBuy != null && !RESERVED.contains(primaryBuy)) {
                desiredBuy.add(primaryBuy);
            }
            for (String alias : plugin.core.shop.activeBuyAliases()) {
                if (!RESERVED.contains(alias)) desiredBuy.add(alias);
            }
        }

        Set<String> desired = new HashSet<>();
        Map<String, ShopData.Menu> byCmd = new HashMap<>();
        if (wantCommands && menus != null) {
            for (ShopData.Menu m : menus) {
                if (!m.topCommand || m.command == null) continue;
                String cmd = m.command.trim().toLowerCase(Locale.ROOT);
                if (!cmd.matches("[a-z0-9_-]{1,32}") || RESERVED.contains(cmd) || desiredBuy.contains(cmd)) continue;
                if (desired.add(cmd)) byCmd.put(cmd, m);
            }
        }

        boolean changed = false;

        // Unregister custom shop commands no longer desired
        Iterator<Map.Entry<String, Command>> bit = registeredBuy.entrySet().iterator();
        while (bit.hasNext()) {
            Map.Entry<String, Command> e = bit.next();
            if (desiredBuy.contains(e.getKey())) continue;
            unregisterOne(e.getKey(), e.getValue(), map, known, prefix);
            bit.remove();
            changed = true;
        }

        // Unregister menu commands whose menu vanished, disabled top_command, or became the shop command
        Iterator<Map.Entry<String, Command>> it = registered.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Command> e = it.next();
            if (desired.contains(e.getKey())) continue;
            unregisterOne(e.getKey(), e.getValue(), map, known, prefix);
            it.remove();
            changed = true;
        }

        // Register missing shop commands when unclaimed by another plugin (e.g. Tebex keeping /buy)
        for (String cmd : desiredBuy) {
            if (registeredBuy.containsKey(cmd)) continue;
            Command existing = map.getCommand(cmd);
            if (existing != null) {
                if (warnedCollisions.add(cmd)) {
                    plugin.getLogger().info("/" + cmd + " is already claimed by another plugin - keeping /kpbuy active. "
                            + "Set buy-command in config.yml or on your KantoPay dashboard to pick another command.");
                }
                continue;
            }
            Command wrapper = createBuyCommand(cmd);
            if (map.register(prefix, wrapper)) {
                registeredBuy.put(cmd, wrapper);
                changed = true;
            }
        }

        // Register missing menu commands when unclaimed by server / other plugins
        for (Map.Entry<String, ShopData.Menu> e : byCmd.entrySet()) {
            String cmd = e.getKey();
            if (registered.containsKey(cmd)) continue;
            Command existing = map.getCommand(cmd);
            if (existing != null) continue;
            Command wrapper = createCommand(cmd, e.getValue().name);
            if (map.register(prefix, wrapper)) {
                registered.put(cmd, wrapper);
                changed = true;
            }
        }

        boolean connChanged = (lastConnected != connected);
        lastConnected = connected;
        if (changed && !initialBoot) {
            scheduleCommandSync();
        } else if (connChanged && !initialBoot) {
            refreshOnlinePlayerCommands(plugin);
        }
    }

    private void scheduleCommandSync() {
        if (syncScheduled || !plugin.isEnabled()) return;
        syncScheduled = true;
        final int myEpoch = syncEpoch;
        try {
            plugin.syncLater(() -> runScheduledSync(myEpoch), 10L);
        } catch (Throwable ignored) {
            syncScheduled = false;
        }
    }

    private void runScheduledSync(int myEpoch) {
        synchronized (this) {
            if (myEpoch != syncEpoch) return;
            syncScheduled = false;
        }
        if (!plugin.isEnabled()) return;
        syncServerCommands();
    }

    synchronized void unregisterAll() {
        syncEpoch++;
        syncScheduled = false;
        lastConnected = false;
        CommandMap map = commandMap();
        String prefix = plugin.getName().toLowerCase(Locale.ROOT);
        if (map != null) {
            Map<String, Command> known = knownCommands(map);
            for (Map.Entry<String, Command> e : registered.entrySet()) {
                unregisterOne(e.getKey(), e.getValue(), map, known, prefix);
            }
            for (Map.Entry<String, Command> e : registeredBuy.entrySet()) {
                unregisterOne(e.getKey(), e.getValue(), map, known, prefix);
            }
        }
        registered.clear();
        registeredBuy.clear();
        warnedCollisions.clear();
    }

    private Command createBuyCommand(String cmdName) {
        Command cmd = new Command(cmdName) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                return plugin.commands.handleBuyCommand(sender, label, args);
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                return plugin.commands.tabCompleteBuy(sender, args);
            }
        };
        cmd.setDescription("Open the store, a specific menu, or start a purchase");
        cmd.setUsage("/" + cmdName + " [help|menu|product...|products|cart|gift|top|renew|link|goals|purchases|claim|code|giftcard]");
        cmd.setPermission("kantopay.buy");
        return cmd;
    }

    private Command createCommand(String cmdName, String menuTitle) {
        Command cmd = new Command(cmdName) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!sender.hasPermission("kantopay.buy")) {
                    plugin.send(sender, "no-permission", "&cYou don't have permission.");
                    return true;
                }
                if (!(sender instanceof Player)) {
                    plugin.send(sender, "players-only", "&cOnly players can use this.");
                    return true;
                }
                ShopData.Menu target = plugin.core.shop.findByCommand(cmdName);
                if (target == null) {
                    plugin.send(sender, "menu-not-found", "&cThat menu is unavailable.");
                    return true;
                }
                Player p = (Player) sender;
                plugin.syncFor(p, () -> {
                    if (p.isOnline()) plugin.shop.openMenu(p, target);
                });
                return true;
            }
        };
        cmd.setDescription("Open the " + (menuTitle == null ? cmdName : menuTitle) + " shop menu");
        cmd.setPermission("kantopay.buy");
        return cmd;
    }

    private static void unregisterOne(String name, Command cmd, CommandMap map, Map<String, Command> known, String prefix) {
        if (known != null) {
            if (known.get(name) == cmd) known.remove(name);
            if (known.get(prefix + ":" + name) == cmd) known.remove(prefix + ":" + name);
            if (known.get("kantopay:" + name) == cmd) known.remove("kantopay:" + name);
        }
        try {
            cmd.unregister(map);
        } catch (Throwable ignored) {
        }
    }

    private static CommandMap commandMap() {
        try {
            Method m = Bukkit.getServer().getClass().getMethod("getCommandMap");
            Object res = m.invoke(Bukkit.getServer());
            return res instanceof CommandMap ? (CommandMap) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Command> knownCommands(CommandMap map) {
        Class<?> c = map.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField("knownCommands");
                f.setAccessible(true);
                Object v = f.get(map);
                if (v instanceof Map) return (Map<String, Command>) v;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
            if (c == SimpleCommandMap.class) {
                try {
                    Field f = SimpleCommandMap.class.getDeclaredField("knownCommands");
                    f.setAccessible(true);
                    Object v = f.get(map);
                    if (v instanceof Map) return (Map<String, Command>) v;
                } catch (Throwable ignored) {
                    return null;
                }
                break;
            }
        }
        return null;
    }

    private static Method findUpdateCommandsMethod() {
        try {
            return Player.class.getMethod("updateCommands");
        } catch (Throwable ignored) {
            return null; // 1.8-1.12 servers lack Player#updateCommands
        }
    }

    private static void refreshOnlinePlayerCommands(KantoPayPlugin plugin) {
        if (UPDATE_COMMANDS_METHOD == null) return;
        try {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (FoliaScheduler.PRESENT) {
                    plugin.syncFor(p, () -> {
                        try {
                            UPDATE_COMMANDS_METHOD.invoke(p);
                        } catch (Throwable ignored) {
                        }
                    });
                } else {
                    try {
                        UPDATE_COMMANDS_METHOD.invoke(p);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void syncServerCommands() {
        try {
            Method m = Bukkit.getServer().getClass().getMethod("syncCommands");
            m.invoke(Bukkit.getServer());
        } catch (Throwable ignored) {
            // 1.8-1.12 servers do not have CraftServer#syncCommands
        }
    }
}
