package dev.lonaldeo.kantopay;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Optional Floodgate lookup via reflection (avoids a compile dependency across platforms).
 */
final class Floodgate {

    // Resolved on first use, then remembered. "absent" is only ever set for a missing
    // CLASS: a present-but-not-started Floodgate is asked again next time.
    private static volatile boolean absent;
    private static volatile Object api;
    private static volatile Method getPlayerPrefix;
    private static volatile Method isFloodgatePlayer;

    private Floodgate() {
    }

    static synchronized void reset() {
        absent = false;
        api = null;
        getPlayerPrefix = null;
        isFloodgatePlayer = null;
    }

    private static synchronized Object api() {
        if (api != null || absent) return api;
        try {
            Class<?> c = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Object instance = c.getMethod("getInstance").invoke(null);
            if (instance == null) return null; // installed, not started yet - ask again later
            getPlayerPrefix = c.getMethod("getPlayerPrefix");
            isFloodgatePlayer = c.getMethod("isFloodgatePlayer", UUID.class);
            api = instance;
        } catch (ClassNotFoundException e) {
            absent = true; // the normal case: no Floodgate on this server
        } catch (Throwable t) {
            // A Floodgate whose API moved. Not our problem to fix: the UUID shape and the
            // name prefix still answer the question, so stay quiet and fall back to them.
            absent = true;
        }
        return api;
    }

    static boolean installed() {
        return api() != null;
    }

    /** Floodgate's configured username-prefix, or null when Floodgate is not here. */
    static String prefix() {
        Object a = api();
        if (a == null) return null;
        try {
            Object p = getPlayerPrefix.invoke(a);
            return p == null ? null : String.valueOf(p);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Whether Floodgate itself says this UUID belongs to a Bedrock player. */
    static boolean isBedrock(String uuid) {
        Object a = api();
        if (a == null || uuid == null) return false;
        try {
            return Boolean.TRUE.equals(isFloodgatePlayer.invoke(a, UUID.fromString(uuid)));
        } catch (Throwable t) {
            return false;
        }
    }
}
