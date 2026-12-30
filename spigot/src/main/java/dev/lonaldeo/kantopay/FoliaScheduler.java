package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Reflection wrapper for Folia's AsyncScheduler, GlobalRegionScheduler, and EntityScheduler.
 * Keeps Java 8 bytecode compatible with Bukkit/Spigot/Paper 1.8+.
 */
final class FoliaScheduler {

    static final boolean PRESENT = detect();

    private FoliaScheduler() {}

    private static boolean detect() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static void async(Plugin plugin, Runnable task) {
        call(asyncScheduler(), "runNow", new Class<?>[]{Plugin.class, Consumer.class}, plugin, wrap(task));
    }

    static Platform.Task asyncLater(Plugin plugin, Runnable task, long delayTicks) {
        final Object scheduled = call(asyncScheduler(), "runDelayed",
                new Class<?>[]{Plugin.class, Consumer.class, long.class, TimeUnit.class},
                plugin, wrap(task), Math.max(1L, delayTicks) * 50L, TimeUnit.MILLISECONDS);
        return () -> call(scheduled, "cancel", new Class<?>[0]);
    }

    static void global(Plugin plugin, Runnable task) {
        call(globalScheduler(), "run", new Class<?>[]{Plugin.class, Consumer.class}, plugin, wrap(task));
    }

    static void globalLater(Plugin plugin, Runnable task, long delayTicks) {
        call(globalScheduler(), "runDelayed", new Class<?>[]{Plugin.class, Consumer.class, long.class},
                plugin, wrap(task), Math.max(1L, delayTicks));
    }

    static void region(Plugin plugin, org.bukkit.Location loc, Runnable task) {
        Object scheduler = call(Bukkit.getServer(), "getRegionScheduler", new Class<?>[0]);
        call(scheduler, "run", new Class<?>[]{Plugin.class, org.bukkit.Location.class, Consumer.class},
                plugin, loc, wrap(task));
    }

    // Runs on the player's region thread; calls retired if the player is gone before execution.
    static void entity(Plugin plugin, Player player, Runnable task) {
        entity(plugin, player, task, null);
    }

    static void entity(Plugin plugin, Player player, Runnable task, Runnable retired) {
        Object scheduler = call(player, "getScheduler", new Class<?>[0]);
        call(scheduler, "run", new Class<?>[]{Plugin.class, Consumer.class, Runnable.class}, plugin, wrap(task), retired);
    }

    private static Object asyncScheduler() {
        return call(Bukkit.getServer(), "getAsyncScheduler", new Class<?>[0]);
    }

    private static Object globalScheduler() {
        return call(Bukkit.getServer(), "getGlobalRegionScheduler", new Class<?>[0]);
    }

    // Folia's Consumer<ScheduledTask>; the task handle is never needed.
    private static Consumer<Object> wrap(Runnable task) {
        return ignored -> task.run();
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) {
        try {
            Method m = target.getClass().getMethod(name, types);
            m.setAccessible(true); // the implementing classes are not all public
            return m.invoke(target, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Folia scheduler call failed: " + name, e);
        }
    }
}
