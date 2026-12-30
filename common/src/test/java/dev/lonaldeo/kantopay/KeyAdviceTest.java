package dev.lonaldeo.kantopay;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * What a seller reads when the plugin cannot connect: the Problem and Fix lines in the console,
 * /kantopay status and the /kantopay reload answer. Each wording decides whether they fix the
 * real cause or go and make another key, so the live jar's wording is pinned here (the test
 * source compiles against the default, live variant).
 */
class KeyAdviceTest {

    // Config.yml that does not parse

    private static Exception yamlError(String yaml) {
        try {
            new Yaml().load(yaml);
        } catch (Exception e) {
            return e;
        }
        return fail("expected a YAML error");
    }

    @Test
    void unclosedQuoteReportsStartLine() {
        // SnakeYAML reports this one at the end of the file, where the scan ran out.
        String yaml = "# comment\napi-key: \"kp_live_abc\ndebug: false\nbroadcast:\n  enabled: false\n";
        assertEquals("YAML error at line 2, column 10 (found unexpected end of stream)", YamlConfig.describe(yamlError(yaml)));
    }

    @Test
    void unclosedQuoteIntoCommentReportsRange() {
        // The shipped file's shape: the value swallows lines up to the comment's "", and the
        // error lands there. The api-key line is where the block starts.
        String yaml = "# Your key\napi-key: \"kp_live_abc\n\n# Set to \"\" to disable.\nreward-message: \"&aThanks\"\n";
        String d = YamlConfig.describe(yamlError(yaml));
        assertTrue(d.startsWith("YAML error at line 4, ") && d.endsWith("; the mistake is on that line or above it, back to line 2"), d);
    }

    @Test
    void tabErrorReportsLineThroughBukkitWrapper() {
        Exception bukkitStyle = new Exception("Cannot load config.yml", yamlError("api-key: \"kp_x\"\n\tdebug: false\n"));
        assertTrue(YamlConfig.describe(bukkitStyle).startsWith("YAML error at line 2, column 1 ("),
                YamlConfig.describe(bukkitStyle));
    }

    // The key problems

    // A server in plugins/KantoPay whose config.yml holds `key` (null: absent) and, when
    // `readError` is set, did not parse. Everything else answers its default.
    private static KantoPayCore core(String key, String readError) {
        Platform.Config config = (Platform.Config) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Config.class}, (p, m, a) -> {
                    if ("readError".equals(m.getName())) return readError;
                    if ("getString".equals(m.getName())) return "api-key".equals(a[0]) && key != null ? key : a[1];
                    if ("getStringList".equals(m.getName())) return Collections.emptyList();
                    return a != null && a.length > 1 ? a[1] : null;
                });
        Platform.Log log = (Platform.Log) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.Log.class}, (p, m, a) -> null);
        Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(),
                new Class<?>[]{Platform.class}, (p, m, a) -> {
                    switch (m.getName()) {
                        case "config": case "messages": case "celebrations": return config;
                        case "log": return log;
                        case "dataFolder": return new File("plugins/KantoPay");
                        case "version": return "3.7.0";
                        case "serverType": return "Paper";
                        case "isEnabled": case "hasShop": return Boolean.FALSE;
                        default: return null;
                    }
                });
        return new KantoPayCore(platform);
    }

    @Test
    void unreadableConfigReportedExplicitly() {
        KantoPayApi.Diagnosis d = core(null, "YAML error at line 2, column 10 (found unexpected end of stream)")
                .api.keyDiagnosis();
        assertEquals("plugins/KantoPay/config.yml", d.source);
        assertEquals("config.yml could not be read, so every setting in it, api-key included, is being ignored: "
                + "YAML error at line 2, column 10 (found unexpected end of stream)", d.problem);
        assertTrue(d.fix.startsWith("Fix that line"), d.fix);
    }

    @Test
    void emptyKeyShowsDashboardHint() {
        assertEquals("Add this server under Servers → Add server at https://kantopay.com/dashboard/servers, "
                        + "paste the whole key (it is shown only once) as api-key in plugins/KantoPay/config.yml, "
                        + "then run /kantopay reload.",
                core("", null).api.keyDiagnosis().fix);
    }

    @Test
    void unknownKeySuggestsCheckingServer() {
        KantoPayApi.Diagnosis d = core("kp_live_abc", null).api
                .diagnose(401, "{\"message\":\"Invalid or expired API key\"}", "GET", "/rewards/info", "");
        assertTrue(d.fix.startsWith("Was the key cut short when pasting, or replaced with New key? Open Servers at "
                + "https://kantopay.com/dashboard/servers: if this server is listed, press New key on its card"), d.fix);
        assertFalse(d.fix.contains("jar variant"), "the variant wording is for the localhost build");
    }

    // No internet, and KantoPay's own trouble

    @Test
    void networkFailuresSayWhatTheSellerCanCheck() {
        KantoPayApi api = core("kp_live_abc", null).api;
        for (Exception e : Arrays.asList(new java.net.ConnectException("Connection refused"),
                new java.net.UnknownHostException("kantopay.com"),
                new java.net.SocketTimeoutException("Connect timed out"))) {
            KantoPayApi.Diagnosis d = api.diagnoseError(e, "GET", "/rewards/pending");
            assertEquals("this server cannot reach kantopay.com", d.problem, e.toString());
            assertTrue(d.fix.contains("outgoing HTTPS (port 443)") && d.fix.endsWith("resume on their own."), d.fix);
        }
        KantoPayApi.Diagnosis slow = api.diagnoseError(new java.net.SocketTimeoutException("Read timed out"), "GET", "/x");
        assertTrue(slow.fix.startsWith("KantoPay had a problem on its side"), "connected, then no answer: " + slow.fix);
        KantoPayApi.Diagnosis tls = api.diagnoseError(new javax.net.ssl.SSLHandshakeException("PKIX path building failed"), "GET", "/x");
        assertTrue(tls.fix.contains("Java (" + System.getProperty("java.version") + ")"), tls.fix);
    }

    @Test
    void everyServerErrorIsKantoPaysSide() {
        KantoPayApi api = core("kp_live_abc", null).api;
        for (int code : new int[]{500, 502, 503, 504}) {
            assertEquals("KantoPay had a problem on its side. Nothing to change here; the plugin retries.",
                    api.diagnose(code, "", "GET", "/rewards/pending", "").fix, "HTTP " + code);
        }
    }

    @Test
    void repeatedOutageDeduplicatedAcrossRequestIds() {
        // The API stamps every response with a new X-Request-Id; the block logs once, not per poll.
        KantoPayApi api = core("kp_live_abc", null).api;
        KantoPayApi.Diagnosis first = api.diagnose(503, "", "GET", "/rewards/pending", " [req 1b2c]");
        assertTrue(first.sameAs(api.diagnose(503, "", "GET", "/rewards/pending", " [req 9f0e]")));
        assertTrue(first.sameAs(api.diagnose(503, "", "GET", "/rewards/pending", "")));
        assertFalse(first.sameAs(api.diagnose(503, "", "GET", "/menus", " [req 1b2c]")), "another request is news");
        KantoPayApi.Diagnosis revoked = api.diagnose(401, "Invalid or expired API key", "GET", "/rewards/info", " [req a]");
        assertTrue(revoked.sameAs(api.diagnose(401, "Invalid or expired API key", "GET", "/rewards/info", " [req b]")));
    }

    // Reload answer, User-Agent

    @Test
    void reloadAnswersConnectedOrTheProblemAndFix() {
        KantoPayCore core = core("kp_live_abc", null);
        core.connected = true;
        core.storeName = "Isla SMP";
        core.serverName = "Survival";
        assertEquals(Collections.singletonList("&aConnected to Isla SMP as Survival."), core.connectionLines());

        // A key that fails the local check: no request, and no more "Connected: Yes".
        KantoPayCore broken = core("not-a-key", null);
        broken.connected = true;
        broken.poller.handshake();
        assertFalse(broken.connected);
        assertEquals(2, broken.connectionLines().size());
        assertTrue(broken.connectionLines().get(0).startsWith("&cProblem: &fthe key does not start with"));
    }

    @Test
    void userAgentHasTheShapeTheApiRecords() {
        assertEquals("KantoPay/3.7.0 (Paper)", core("kp_live_abc", null).api.userAgent());
    }
}
