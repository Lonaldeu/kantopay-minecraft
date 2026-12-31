package dev.lonaldeo.kantopay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.HttpURLConnection;
import java.util.Locale;

/**
 * Checks {@code version.json} on startup and every 6 hours, notifying console and staff once
 * per newer version without downloading anything.
 */
final class UpdateCheck {

    // A server stays up for weeks, and a build released in that time is the one it is missing.
    private static final long RECHECK_TICKS = 20L * 60 * 60 * 6;

    private final KantoPayCore core;
    /** The newer version's number, or null while current, unknown, or not yet checked. */
    volatile String available;
    private final java.util.concurrent.atomic.AtomicInteger epoch = new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile Platform.Task recheckTask;

    UpdateCheck(KantoPayCore core) {
        this.core = core;
    }

    synchronized void stop() {
        epoch.incrementAndGet();
        Platform.Task t = recheckTask;
        recheckTask = null;
        if (t != null) t.cancel();
    }

    // Runs off the game thread (a network call). Every failure is swallowed at FINE: a check
    // that cannot run is not a problem, the plugin delivers without it.
    void run() {
        final int myEpoch = epoch.get();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new java.net.URI(core.api.baseUrl() + "/assets/plugin/version.json").toURL().openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("User-Agent", core.api.userAgent());
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != 200) return;
            JsonObject json = core.gson().fromJson(KantoPayApi.readStream(conn, conn.getInputStream()), JsonObject.class);
            if (myEpoch != epoch.get() || !core.platform.isEnabled()) return;
            String latest = resolveLatestVersion(json, core.platform.serverType(), core.platform.mcVersion());
            String mine = core.platform.version();
            if (latest == null || mine == null) return;
            if (compare(latest, mine) <= 0) {
                available = null;
                return;
            }
            boolean news = !latest.equals(available);
            available = latest;
            if (!news) return;   // said already; staff still read it as they join
            core.log().warning("Update needed: this server runs KantoPay " + mine + ", the current version is "
                    + latest + ". Download it from your dashboard: " + downloadUrl());
            String line = core.updateLine();
            if (line != null) core.platform.sync(() -> core.platform.notifyStaff(line));
        } catch (Exception e) {
            core.log().fine("Update check skipped: " + e);
        } finally {
            if (conn != null) conn.disconnect();
            if (myEpoch == epoch.get() && core.platform.isEnabled()) {
                synchronized (this) {
                    if (myEpoch == epoch.get() && core.platform.isEnabled()) {
                        recheckTask = core.platform.asyncLater(this::run, RECHECK_TICKS);
                    }
                }
            }
        }
    }

    // The dashboard address that opens the Plugin download. The log line above and the
    // /kantopay status line both print it, so the two cannot point at different pages.
    String downloadUrl() {
        return core.api.baseUrl() + "/dashboard/plugin";
    }

    /**
     * Resolves the published version applicable to this platform from {@code version.json}.
     * Checks {@code builds.<platform>.version} when present, and on mod loaders verifies
     * {@code builds.<loader>.versions} includes the running Minecraft version so servers are
     * never nagged to update to a release that does not ship a jar for their MC version.
     */
    static String resolveLatestVersion(JsonObject json, String serverType, String mcVersion) {
        if (json == null) return null;
        String top = KantoPayApi.optString(json, "version", null);
        if (!json.has("builds") || !json.get("builds").isJsonObject()) {
            return top;
        }
        String buildKey = platformBuildKey(serverType);
        if (buildKey == null) {
            return top;
        }
        JsonObject builds = json.getAsJsonObject("builds");
        if (!builds.has(buildKey) || !builds.get(buildKey).isJsonObject()) {
            return null;
        }
        JsonObject build = builds.getAsJsonObject(buildKey);
        if (("fabric".equals(buildKey) || "neoforge".equals(buildKey) || "forge".equals(buildKey))
                && mcVersion != null && !mcVersion.trim().isEmpty()
                && build.has("versions") && build.get("versions").isJsonArray()) {
            String target = mcVersion.trim();
            boolean supported = false;
            for (JsonElement el : build.getAsJsonArray("versions")) {
                if (el != null && el.isJsonPrimitive() && target.equals(el.getAsString().trim())) {
                    supported = true;
                    break;
                }
            }
            if (!supported) {
                return null;
            }
        }
        return KantoPayApi.optString(build, "version", top);
    }

    private static String platformBuildKey(String serverType) {
        if (serverType == null) return null;
        switch (serverType.trim().toLowerCase(Locale.ROOT)) {
            case "velocity": return "velocity";
            case "hytale": return "hytale";
            case "fabric": return "fabric";
            case "neoforge": return "neoforge";
            case "forge": return "forge";
            default: return null;
        }
    }

    /** Numeric, segment by segment: 3.10.0 is newer than 3.9.1, and "3.5" equals "3.5.0". */
    static int compare(String a, String b) {
        String[] x = a.trim().replaceFirst("^v", "").split("\\.");
        String[] y = b.trim().replaceFirst("^v", "").split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int xi = i < x.length ? num(x[i]) : 0;
            int yi = i < y.length ? num(y[i]) : 0;
            if (xi != yi) return xi < yi ? -1 : 1;
        }
        return 0;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }
}
