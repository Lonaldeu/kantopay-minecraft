package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Reflection wrapper for Folia's AsyncScheduler, GlobalRegionScheduler, RegionScheduler,
 * and EntityScheduler with cached method handles. Keeps Java 8 bytecode compatible with
 * Bukkit/Spigot/Paper 1.8+.
 */
final class FoliaScheduler {

    static final boolean PRESENT = detect();

    private static final Object ASYNC_SCHEDULER;
    private static final Object GLOBAL_SCHEDULER;
    private static final Object REGION_SCHEDULER;
    private static final Method ASYNC_RUN_NOW;
    private static final Method ASYNC_RUN_DELAYED;
    private static final Method ASYNC_CANCEL_TASKS;
    private static final Method GLOBAL_RUN;
    private static final Method GLOBAL_RUN_DELAYED;
    private static final Method GLOBAL_CANCEL_TASKS;
    private static final Method REGION_RUN;
    private static final Method PLAYER_GET_SCHEDULER;
    private static volatile Method ENTITY_RUN;
    private static volatile Method TASK_CANCEL;

    static {
        Object async = null, global = null, region = null;
        Method aNow = null, aDelay = null, aCancel = null;
        Method gRun = null, gDelay = null, gCancel = null;
        Method rRun = null, pSched = null;
        if (PRESENT) {
            try {
                Class<?> srv = Bukkit.getServer().getClass();
                async = srv.getMethod("getAsyncScheduler").invoke(Bukkit.getServer());
                global = srv.getMethod("getGlobalRegionScheduler").invoke(Bukkit.getServer());
                region = srv.getMethod("getRegionScheduler").invoke(Bukkit.getServer());
                aNow = method(async.getClass(), "runNow", Plugin.class, Consumer.class);
                aDelay = method(async.getClass(), "runDelayed", Plugin.class, Consumer.class, long.class, TimeUnit.class);
                aCancel = method(async.getClass(), "cancelTasks", Plugin.class);
                gRun = method(global.getClass(), "run", Plugin.class, Consumer.class);
                gDelay = method(global.getClass(), "runDelayed", Plugin.class, Consumer.class, long.class);
                gCancel = method(global.getClass(), "cancelTasks", Plugin.class);
                rRun = method(region.getClass(), "run", Plugin.class, Location.class, Consumer.class);
                pSched = method(Player.class, "getScheduler");
            } catch (Throwable ignored) {
            }
        }
        ASYNC_SCHEDULER = async;
        GLOBAL_SCHEDULER = global;
        REGION_SCHEDULER = region;
        ASYNC_RUN_NOW = aNow;
        ASYNC_RUN_DELAYED = aDelay;
        ASYNC_CANCEL_TASKS = aCancel;
        GLOBAL_RUN = gRun;
        GLOBAL_RUN_DELAYED = gDelay;
        GLOBAL_CANCEL_TASKS = gCancel;
        REGION_RUN = rRun;
        PLAYER_GET_SCHEDULER = pSched;
    }

    private FoliaScheduler() {}

    private static boolean detect() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Method method(Class<?> cls, String name, Class<?>... types) throws NoSuchMethodException {
        Method m = cls.getMethod(name, types);
        m.setAccessible(true);
        return m;
    }

    static void async(Plugin plugin, Runnable task) {
        invoke(ASYNC_RUN_NOW, ASYNC_SCHEDULER, "runNow", plugin, wrap(task));
    }

    static Platform.Task asyncLater(Plugin plugin, Runnable task, long delayTicks) {
        final Object scheduled = invoke(ASYNC_RUN_DELAYED, ASYNC_SCHEDULER, "runDelayed",
                plugin, wrap(task), Math.max(1L, delayTicks) * 50L, TimeUnit.MILLISECONDS);
        return () -> {
            if (scheduled == null) return;
            try {
                Method cancel = TASK_CANCEL;
                if (cancel == null) {
                    cancel = method(scheduled.getClass(), "cancel");
                    TASK_CANCEL = cancel;
                }
                cancel.invoke(scheduled);
            } catch (Throwable ignored) {
            }
        };
    }

    static void global(Plugin plugin, Runnable task) {
        invoke(GLOBAL_RUN, GLOBAL_SCHEDULER, "run", plugin, wrap(task));
    }

    static void globalLater(Plugin plugin, Runnable task, long delayTicks) {
        invoke(GLOBAL_RUN_DELAYED, GLOBAL_SCHEDULER, "runDelayed", plugin, wrap(task), Math.max(1L, delayTicks));
    }

    static void region(Plugin plugin, Location loc, Runnable task) {
        invoke(REGION_RUN, REGION_SCHEDULER, "run", plugin, loc, wrap(task));
    }

    static void entity(Plugin plugin, Player player, Runnable task) {
        entity(plugin, player, task, null);
    }

    static void entity(Plugin plugin, Player player, Runnable task, Runnable retired) {
        try {
            Object scheduler = PLAYER_GET_SCHEDULER.invoke(player);
            Method run = ENTITY_RUN;
            if (run == null) {
                run = method(scheduler.getClass(), "run", Plugin.class, Consumer.class, Runnable.class);
                ENTITY_RUN = run;
            }
            run.invoke(scheduler, plugin, wrap(task), retired);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Folia scheduler call failed: entity.run", e);
        }
    }

    static void cancelTasks(Plugin plugin) {
        if (!PRESENT) return;
        try {
            if (ASYNC_CANCEL_TASKS != null) ASYNC_CANCEL_TASKS.invoke(ASYNC_SCHEDULER, plugin);
        } catch (Throwable ignored) {
        }
        try {
            if (GLOBAL_CANCEL_TASKS != null) GLOBAL_CANCEL_TASKS.invoke(GLOBAL_SCHEDULER, plugin);
        } catch (Throwable ignored) {
        }
    }

    private static Consumer<Object> wrap(Runnable task) {
        return ignored -> task.run();
    }

    private static Object invoke(Method m, Object target, String name, Object... args) {
        try {
            return m.invoke(target, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Folia scheduler call failed: " + name, e);
        }
    }
}
