package dev.lonaldeo.kantopay;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one line that tells an owner their plugin is out of date: in /kantopay status, to staff
 * when a newer build is found, and to staff as they join. It has to name both versions.
 */
class UpdateCheckTest {

    // A core on a Paper server running 3.7.1. `wording` is messages.yml's status-update, or
    // null when the file does not have the key and the built-in line answers.
    private static KantoPayCore core(String wording) {
        Platform.Config config = (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("getString".equals(m.getName())) return "status-update".equals(a[0]) && wording != null ? wording : a[1];
                    if ("getStringList".equals(m.getName())) return Collections.emptyList();
                    return a != null && a.length > 1 ? a[1] : null;
                });
        Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.class}, (p, m, a) -> {
                    switch (m.getName()) {
                        case "config": case "messages": case "celebrations": return config;
                        case "dataFolder": return new File("plugins/KantoPay");
                        case "version": return "3.7.1";
                        case "serverType": return "Paper";
                        default: return null;
                    }
                });
        return new KantoPayCore(platform);
    }

    @Test
    void nothingIsSaidWhileThisBuildIsCurrent() {
        assertNull(core(null).updateLine());
    }

    @Test
    void updateLineIncludesVersionsAndLink() {
        KantoPayCore core = core(null);
        core.updates.available = "3.7.2";
        assertEquals("&6Update needed: &fthis server runs KantoPay 3.7.1, the current version is 3.7.2. "
                + "Download: &fhttps://kantopay.com/dashboard/plugin", core.updateLine());
    }

    @Test
    void customUpdateMessageKeepsLink() {
        KantoPayCore core = core("&eNew: {latest}");
        core.updates.available = "3.7.2";
        assertEquals("&eNew: 3.7.2 &7Download: &fhttps://kantopay.com/dashboard/plugin", core.updateLine());

        KantoPayCore silenced = core("");
        silenced.updates.available = "3.7.2";
        assertNull(silenced.updateLine());
    }

    @Test
    void staffNotifiedOncePerVersion() {
        // On a network a join fires at every server switch; one line per person is enough.
        KantoPayCore core = core(null);
        core.updates.available = "3.7.2";
        assertTrue(core.firstTimeTold("Steve"));
        assertFalse(core.firstTimeTold("steve"));
        assertTrue(core.firstTimeTold("Alex"));
        core.updates.available = "3.7.3";
        assertTrue(core.firstTimeTold("Steve"));
    }

    @Test
    void versionsCompareByNumber() {
        assertTrue(UpdateCheck.compare("3.10.0", "3.9.1") > 0);
        assertTrue(UpdateCheck.compare("3.7.1", "3.7.2") < 0);
        assertEquals(0, UpdateCheck.compare("3.5", "v3.5.0"));
    }

    @Test
    void resolvesPlatformSpecificVersionsAndModMcSupport() {
        JsonObject manifest = new Gson().fromJson(
                "{\"version\":\"3.13.0\",\"builds\":{"
                        + "\"velocity\":{\"version\":\"3.12.5\"},"
                        + "\"hytale\":{\"version\":\"3.13.0\"},"
                        + "\"fabric\":{\"version\":\"3.13.0\",\"versions\":[\"26.4.1\",\"26.4\",\"26.3\"]},"
                        + "\"neoforge\":{\"version\":\"3.13.0\",\"versions\":[\"26.4.1\"]}"
                        + "}}",
                JsonObject.class);

        assertEquals("3.13.0", UpdateCheck.resolveLatestVersion(manifest, "Paper", "26.4.1"));
        assertEquals("3.13.0", UpdateCheck.resolveLatestVersion(manifest, "Folia", "26.3"));
        assertEquals("3.12.5", UpdateCheck.resolveLatestVersion(manifest, "Velocity", ""));
        assertEquals("3.13.0", UpdateCheck.resolveLatestVersion(manifest, "Hytale", ""));
        assertEquals("3.13.0", UpdateCheck.resolveLatestVersion(manifest, "Fabric", "26.4.1"));
        assertNull(UpdateCheck.resolveLatestVersion(manifest, "Fabric", "1.19.4"));
        assertNull(UpdateCheck.resolveLatestVersion(manifest, "Forge", "26.4.1"));

        // Legacy version.json without builds falls back to top-level version.
        JsonObject legacy = new Gson().fromJson("{\"version\":\"3.11.0\"}", JsonObject.class);
        assertEquals("3.11.0", UpdateCheck.resolveLatestVersion(legacy, "Fabric", "26.4.1"));
    }
}
