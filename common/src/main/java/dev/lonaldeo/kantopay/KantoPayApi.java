package dev.lonaldeo.kantopay;

import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

/**
 * HTTP client for KantoPay API requests. Callers must invoke off the main thread.
 */
final class KantoPayApi {

    // Compiled-in production API base URL (rewritten into build/variant-src for local variants;
    // keep on one line). Uses root API paths (/rewards/*, /server/*, etc.), not /v1/*.
    private static final String API_BASE_URL = "https://kantopay.com";

    // The placeholder shipped in config.yml - treated as "no key configured".
    private static final String PLACEHOLDER_KEY = "kp_live_your_key_here";

    // Hard ceiling on any single API response body so a malformed/huge payload cannot OOM the server.
    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    // For the static helpers only (they have no core to borrow one from). Gson is
    // thread-safe and stateless.
    private static final com.google.gson.Gson GSON = new com.google.gson.Gson();

    // The live jar's fixes for failures on KantoPay's end and on this machine's. There the
    // seller can neither restart the API nor read its logs, so the developer wording the
    // localhost build keeps would send them looking for something they do not have.
    private static final String KANTOPAY_SIDE_FIX =
            "KantoPay had a problem on its side. Nothing to change here; the plugin retries.";
    private static final String NO_INTERNET_FIX =
            "Check this server has internet access and that your host allows outgoing HTTPS (port 443); "
                    + "ask your host if unsure. Paid deliveries wait and resume on their own.";

    private final KantoPayCore core;
    private final String instanceId = UUID.randomUUID().toString();

    KantoPayApi(KantoPayCore core) {
        this.core = core;
    }

    String instanceId() {
        return instanceId;
    }

    // Diagnosis

    /**
     * Structured API failure details for console, doctor, and status output.
     */
    static final class Diagnosis {
        final String symptom;       // what was observed
        final String source;        // which request, and where the credential came from
        final String problem;       // the full cause (console / /kp doctor)
        final String fix;           // the full fix (console / /kp doctor)
        final String briefProblem;  // 1-line chat cause (/kp status / /kp reload)
        final String briefFix;      // 1-line chat fix (/kp status / /kp reload)

        Diagnosis(String symptom, String source, String problem, String fix) {
            this(symptom, source, problem, fix, problem, fix);
        }

        Diagnosis(String symptom, String source, String problem, String fix,
                  String briefProblem, String briefFix) {
            this.symptom = symptom;
            this.source = source;
            this.problem = problem;
            this.fix = fix;
            this.briefProblem = briefProblem != null ? briefProblem : problem;
            this.briefFix = briefFix != null ? briefFix : fix;
        }

        // Deduplicate repeated failures by ignoring the fix text and per-response request id.
        boolean sameAs(Diagnosis other) {
            return other != null
                    && symptom.equals(other.symptom)
                    && withoutReqId(source).equals(withoutReqId(other.source))
                    && problem.equals(other.problem);
        }

        boolean isAuthOrKeyFailure() {
            return symptom.startsWith("HTTP 401") || symptom.startsWith("no request was sent");
        }

        boolean sameAuthFailureAs(Diagnosis other) {
            return other != null && isAuthOrKeyFailure() && other.isAuthOrKeyFailure()
                    && problem.equals(other.problem);
        }

        private static String withoutReqId(String source) {
            return source.replaceAll(" \\[req [^\\]]*\\]", "");
        }
    }

    // Credentials

    // Runtime key set via /kp setup when KANTOPAY_API_KEY env var is present, so the
    // new key works immediately without waiting for a container/env restart.
    private volatile String runtimeKeyOverride = null;

    void setRuntimeKeyOverride(String key) {
        runtimeKeyOverride = (key == null || key.trim().isEmpty()) ? null : key.trim();
    }

    boolean hasEnvKey() {
        String env = System.getenv("KANTOPAY_API_KEY");
        return env != null && !env.trim().isEmpty();
    }

    // API key resolution: runtime /kp setup override > KANTOPAY_API_KEY env var > config.yml.
    String apiKey() {
        if (runtimeKeyOverride != null) {
            return runtimeKeyOverride;
        }
        String env = System.getenv("KANTOPAY_API_KEY");
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        return core.config().getString("api-key", "");
    }

    boolean usingEnvKey() {
        return runtimeKeyOverride == null && hasEnvKey();
    }

    // Where the key came from. The env var silently wins over config.yml, which is a
    // genuinely confusing trap when both are set and only one of them is right.
    String keySource() {
        if (runtimeKeyOverride != null) {
            return "runtime key from /kp setup (KANTOPAY_API_KEY env is still set)";
        }
        return usingEnvKey() ? "the KANTOPAY_API_KEY environment variable" : "'api-key' in " + configPath();
    }

    // config.yml as the seller finds it from the server folder (plugins/KantoPay/config.yml,
    // config/kantopay/config.yml): "config.yml" alone leaves them hunting through every
    // plugin's folder for the right one.
    String configPath() {
        java.nio.file.Path dir = core.platform.dataFolder().toPath().toAbsolutePath().normalize();
        java.nio.file.Path cwd = java.nio.file.Paths.get("").toAbsolutePath();
        return (dir.startsWith(cwd) ? cwd.relativize(dir) : dir).resolve("config.yml").toString().replace('\\', '/');
    }

    // The dashboard page that makes a server key. Linked only on the live jar: a localhost
    // build's address is a container name that no browser on the seller's machine can open.
    private String keyPage() {
        return live() ? "Servers → Add server at " + baseUrl() + "/dashboard/servers"
                : "Servers → Add server in your KantoPay dashboard";
    }

    // Advice specific to whichever source is actually in play.
    private String keyFixAdvice() {
        return usingEnvKey()
                ? "KANTOPAY_API_KEY is set and OVERRIDES " + configPath() + " - unset it to use the file, "
                        + "or set it to the whole key from " + keyPage() + "."
                : "Add this server under " + keyPage() + ", paste the whole key (it is shown only once) "
                        + "as api-key in " + configPath() + ", then run /kantopay reload.";
    }

    /*
     * What is wrong with the configured key, or null if it looks usable.
     *
     * The format is checkable locally, so a placeholder or a non-KantoPay token is named
     * precisely at startup instead of costing a request and coming back as an opaque 401.
     * Never includes the key itself: it is a credential, not debug output.
     */
    Diagnosis keyDiagnosis() {
        String key = apiKey();
        String src = keySource();
        if (key.isEmpty()) {
            // A file that does not parse reads as empty, and "no key" would send the seller off
            // to make another one and paste it into the same broken file.
            String unreadable = core.config().readError();
            if (unreadable != null) {
                return new Diagnosis(
                        "no request was sent - config.yml could not be read",
                        configPath(),
                        "config.yml could not be read, so every setting in it, api-key included, "
                                + "is being ignored: " + unreadable,
                        "Fix that line (usually a tab, or a missing or extra quote), then run /kantopay reload.",
                        "config.yml has a YAML syntax error: " + unreadable,
                        "Fix that line in config.yml, then run /kp reload.");
            }
            return new Diagnosis(
                    "no request was sent - there is no API key to send",
                    src + " is empty",
                    "no API key is configured",
                    keyFixAdvice(),
                    "No API key configured.",
                    usingEnvKey()
                            ? "Set KANTOPAY_API_KEY or run /kp setup <code|key>."
                            : "Run /kp setup <code|key> (from kantopay.com/dashboard/servers).");
        }
        if (key.equals(PLACEHOLDER_KEY)) {
            return new Diagnosis(
                    "no request was sent - the key is still the shipped placeholder",
                    src,
                    "'api-key' was never changed from the default that ships inside the jar",
                    keyFixAdvice(),
                    "Still using the placeholder API key.",
                    "Run /kp setup <code|key> (from kantopay.com/dashboard/servers).");
        }
        if (!key.startsWith("kp_")) {
            return new Diagnosis(
                    "no request was sent - the key fails the local format check",
                    src + (usingEnvKey() ? " (this OVERRIDES 'api-key' in config.yml)" : ""),
                    "the key does not start with \"kp_\", so it is not a KantoPay API key at all",
                    keyFixAdvice(),
                    "the key does not start with \"kp_\" (" + (usingEnvKey() ? "from KANTOPAY_API_KEY env" : "in config.yml") + ")",
                    usingEnvKey()
                            ? "Fix/unset KANTOPAY_API_KEY, or run /kp setup <code|key>."
                            : "Run /kp setup <code|key> with a valid key.");
        }
        return null;
    }

    boolean hasKey() {
        return keyDiagnosis() == null;
    }

    // Transport

    String baseUrl() {
        return API_BASE_URL;
    }

    // The production jar. Only it gets the seller-facing fixes; see KANTOPAY_SIDE_FIX.
    private boolean live() {
        return baseUrl().startsWith("https://");
    }

    // "KantoPay/3.7.0 (Paper)" on every request, so the dashboard can show which plugin each
    // server runs and flag an old one. The API records it only in exactly this shape.
    String userAgent() {
        return "KantoPay/" + core.platform.version() + " (" + core.platform.serverType() + ")";
    }

    HttpURLConnection open(String path, String method) throws Exception {
        HttpURLConnection conn = openBase(path, method);
        conn.setRequestProperty("Authorization", "Bearer " + apiKey());
        conn.setRequestProperty("X-KantoPay-Instance", instanceId);
        return conn;
    }

    /**
     * Unauthenticated request (used only for pairing-code claim before an API key exists).
     */
    HttpURLConnection openAnonymous(String path, String method) throws Exception {
        return openBase(path, method);
    }

    private HttpURLConnection openBase(String path, String method) throws Exception {
        URL url = new java.net.URI(baseUrl() + path).toURL(); // URI->URL: new URL(String) is deprecated
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setRequestProperty("User-Agent", userAgent());
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        conn.setInstanceFollowRedirects(false); // never follow a redirect that could downgrade/leak the key
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        return conn;
    }

    // Generic request for the player-facing flows (buy/purchases/menus).
    // Returns code + body; never throws. Run off the main thread.
    Response request(String method, String path, String jsonBody) {
        return request(method, path, jsonBody, null);
    }

    Response request(String method, String path, String jsonBody, Map<String, String> extraHeaders) {
        return executeRequest(method, path, jsonBody, extraHeaders, true);
    }

    Response requestAnonymous(String method, String path, String jsonBody) {
        return executeRequest(method, path, jsonBody, null, false);
    }

    private Response executeRequest(String method, String path, String jsonBody,
                                    Map<String, String> extraHeaders, boolean authenticated) {
        HttpURLConnection conn = null;
        try {
            conn = authenticated ? open(path, method) : openAnonymous(path, method);
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
            if (jsonBody != null) {
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                byte[] b = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(b);
                }
            }
            int code = conn.getResponseCode();
            boolean ok = code >= 200 && code < 300;
            String body = (code == 204 || code == 205 || code == 304)
                    ? ""
                    : readStream(conn, ok ? conn.getInputStream() : conn.getErrorStream());
            return new Response(code, body, reqId(conn), null,
                    conn.getHeaderField("ETag"), retryAfterMs(conn.getHeaderField("Retry-After")));
        } catch (Exception e) {
            // Log the real cause server-side; never surface internal host/port to players.
            core.log().fine("API request failed (" + method + " " + path + "): " + e);
            return new Response(-1, e.getMessage(), "", e, null, 0L);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static String readStream(InputStream stream) throws Exception {
        return readStream(null, stream);
    }

    // Reads a response body (unwrapping gzip if signaled), capped at MAX_RESPONSE_BYTES.
    static String readStream(HttpURLConnection conn, InputStream stream) throws Exception {
        if (stream == null) return "";
        InputStream effective = stream;
        if (conn != null) {
            String enc = conn.getContentEncoding();
            if (enc != null && enc.toLowerCase(java.util.Locale.ROOT).contains("gzip")) {
                try {
                    effective = new GZIPInputStream(stream);
                } catch (Exception e) {
                    try {
                        stream.close();
                    } catch (Exception ignored) {
                    }
                    throw e;
                }
            }
        }
        int initialSize = 4096;
        if (conn != null) {
            int cl = conn.getContentLength();
            if (cl > 0) {
                initialSize = Math.max(2048, Math.min(cl, 65536));
            }
        }
        try (InputStream in = effective) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(initialSize);
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("Response body exceeded " + MAX_RESPONSE_BYTES + " byte limit");
                }
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name()).trim();
        }
    }

    // The body of a failed response, if the server sent one. Never throws.
    static String errorBody(HttpURLConnection conn) {
        try {
            return readStream(conn, conn.getErrorStream());
        } catch (Exception e) {
            return "";
        }
    }

    // Retry-After (delta-seconds) as millis; 0 when absent, non-positive, or in the
    // HTTP-date form (the API always sends seconds). Capped at an hour so a nonsense
    // value can't park the poller indefinitely.
    static long retryAfterMs(String header) {
        if (header == null) return 0L;
        try {
            long secs = Long.parseLong(header.trim());
            return secs > 0 ? Math.min(secs, 3600L) * 1000L : 0L;
        } catch (NumberFormatException e) {
            return 0L; // HTTP-date form -> fall back to our own backoff
        }
    }

    // " [req <id>]" from a response's X-Request-ID, else "". Every KantoPay response
    // carries one and it is the id the seller quotes to support, so it belongs on
    // every failure line.
    static String reqId(HttpURLConnection conn) {
        String id = conn == null ? null : conn.getHeaderField("X-Request-Id");
        return id == null || id.isEmpty() ? "" : " [req " + id + "]";
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    // Turning failures into something actionable

    /*
     * Several very different problems all surface as "401", which is the single most
     * confusing thing to debug about this API. The backend's error `code` and `message`
     * DO separate them, so read those rather than the status code alone.
     */
    Diagnosis diagnose(int code, String body, String method, String path, String requestId) {
        String b = body == null ? "" : body;
        String where = method + " " + baseUrl() + path + requestId;
        String authWhere = where + "\n           key from " + keySource();
        switch (code) {
            case 401:
                if (b.contains("Keys start with kp_")) {
                    return new Diagnosis("HTTP 401 Unauthorized", authWhere,
                            "the API rejected the key's FORMAT - it must start with \"kp_\"",
                            keyFixAdvice(),
                            "API key must start with \"kp_\".",
                            "Run /kp setup <code|key> with a valid key.");
                }
                if (b.contains("Invalid or expired")) {
                    return new Diagnosis("HTTP 401 Unauthorized", authWhere,
                            "the key is well-formed but UNKNOWN to this API - deleted, revoked, issued "
                                    + "by a different environment, or the seller account was deactivated "
                                    + "(the API deliberately cannot tell these apart)",
                            // A seller has one environment; the two they actually hit are these.
                            // A key replaced with New key dies the same way, and the server's card is
                            // still there: adding it again would lose its menus and waiting rewards.
                            live() && !usingEnvKey()
                                    ? "Was the key cut short when pasting, or replaced with New key? Open Servers at "
                                            + baseUrl() + "/dashboard/servers: if this server is listed, press New key "
                                            + "on its card; if not, press Add server. Paste the whole key (it is shown "
                                            + "only once) as api-key in " + configPath() + ", then run /kantopay reload."
                                    : live()
                                    ? "Was this server removed under Servers, or was the key cut short when "
                                            + "pasting? " + keyFixAdvice()
                                    : "Confirm the key exists in THIS environment's dashboard and the account is "
                                            + "active. A production key will not work against a local API, or "
                                            + "vice versa - check which jar variant you installed.",
                            "Invalid or unknown API key (" + (usingEnvKey() ? "from KANTOPAY_API_KEY env" : "from config.yml") + ").",
                            usingEnvKey()
                                    ? "Unset/update KANTOPAY_API_KEY, or run /kp setup <code|key>."
                                    : "Run /kp setup <code|key> (get a key at kantopay.com/dashboard/servers).");
                }
                if (b.contains("auth_missing_api_key")) {
                    return new Diagnosis("HTTP 401 Unauthorized", authWhere,
                            "no Authorization header reached the API",
                            "Check nothing is stripping headers between this server and the API "
                                    + "(a proxy or gateway in front of it).",
                            "Auth header was stripped before reaching the API.",
                            "Check any proxy/firewall in front of this server.");
                }
                return new Diagnosis("HTTP 401 Unauthorized", authWhere,
                        "the API rejected the key, without saying which way",
                        keyFixAdvice(),
                        "API key rejected (HTTP 401).",
                        "Run /kp setup <code|key> or check /kp doctor.");
            case 403:
                return new Diagnosis("HTTP 403 Forbidden", authWhere,
                        "the key is valid but not permitted on this endpoint",
                        "This scope needs a seller login, not an API key. If a plugin route is "
                                + "returning this, report it - the plugin should not be calling it.",
                        "Access denied on endpoint (HTTP 403).",
                        "Run /kp doctor and report this if it persists.");
            case 404:
                return new Diagnosis("HTTP 404 Not Found", where,
                        "this base URL does not serve that endpoint",
                        "The jar is built for " + baseUrl() + ". Either that is the wrong environment, "
                                + "or you installed a variant meant for somewhere else.",
                        "Endpoint not found (HTTP 404).",
                        "Make sure you installed the right KantoPay jar.");
            case 413:
                return new Diagnosis("HTTP 413 Payload Too Large", where,
                        "the request body exceeded the API's 2 MiB limit",
                        "Usually a huge acknowledge batch. Report it - the plugin should be chunking.",
                        "Request too large (HTTP 413).",
                        "Report this to KantoPay support.");
            case 415:
                return new Diagnosis("HTTP 415 Unsupported Media Type", where,
                        "the request was missing Content-Type: application/json",
                        "A plugin bug - please report it.",
                        "Unsupported media type (HTTP 415).",
                        "Update the plugin or report this to KantoPay support.");
            case 429:
                return new Diagnosis("HTTP 429 Too Many Requests", where,
                        "rate limited - the API allows 120 requests/minute per key",
                        "Nothing to do: the plugin honors the Retry-After header and backs off. "
                                + "If it persists, another server is sharing this key.",
                        "Rate limited (HTTP 429).",
                        "Retrying automatically - check if another server shares this key.");
            case 500:
                return new Diagnosis("HTTP 500 Internal Server Error", where,
                        "the API failed on its side",
                        live() ? KANTOPAY_SIDE_FIX
                                : "Not a plugin problem. Check the API's own logs; quote the request id above.",
                        "KantoPay API error (HTTP 500).",
                        "Nothing to change - retrying automatically.");
            case 503:
                return new Diagnosis("HTTP 503 Service Unavailable", where,
                        "the API is busy - its database connection pool is exhausted",
                        live() ? KANTOPAY_SIDE_FIX
                                : "Transient. The plugin retries after the Retry-After period (usually 2s).",
                        "KantoPay API error (HTTP 503).",
                        "Nothing to change - retrying automatically.");
            default:
                if (code >= 500 && live()) {
                    return new Diagnosis("HTTP " + code, where, "the API failed on its side", KANTOPAY_SIDE_FIX,
                            "KantoPay API error (HTTP " + code + ").",
                            "Nothing to change - retrying automatically.");
                }
                return new Diagnosis("HTTP " + code, where,
                        "an unexpected status the plugin has no specific handling for",
                        "Check the API's logs; quote the request id above."
                                + (b.isEmpty() ? "" : " Body: " + b),
                        "Unexpected API response (HTTP " + code + ").",
                        "Run /kp doctor for details.");
        }
    }

    // Failures that never reached an HTTP status at all.
    Diagnosis diagnoseError(Throwable e, String method, String path) {
        String where = method + " " + baseUrl() + path;
        if (live()) {
            String host = java.net.URI.create(baseUrl()).getHost();
            if (e instanceof javax.net.ssl.SSLException) {
                // Almost always a Java too old for the certificate's chain or TLS version.
                return new Diagnosis("TLS handshake failed", where,
                        "the connection to " + host + " could not be secured (" + e.getMessage() + ")",
                        "This server's Java (" + System.getProperty("java.version") + ") is probably too old "
                                + "to trust " + host + "'s certificate. Update Java, or ask your host to, "
                                + "then restart the server.",
                        "TLS/SSL handshake failed.",
                        "Update Java or check system clock.");
            }
            // A read timeout means the connection was made: the network is fine, the answer was slow.
            if (e instanceof java.net.SocketTimeoutException
                    && !String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("connect")) {
                return new Diagnosis("timed out after 10s", where,
                        host + " accepted the connection but did not answer in time", KANTOPAY_SIDE_FIX,
                        "Connection timed out.",
                        "Nothing to change - retrying automatically.");
            }
            if (e instanceof java.net.UnknownHostException || e instanceof java.net.SocketException
                    || e instanceof java.net.SocketTimeoutException) {
                return new Diagnosis(e instanceof java.net.UnknownHostException ? "DNS lookup failed"
                        : "could not connect (" + e.getMessage() + ")", where,
                        "this server cannot reach " + host, NO_INTERNET_FIX,
                        "Cannot reach " + host + ".",
                        "Check internet/firewall (port 443). Retrying automatically.");
            }
        }
        if (e instanceof java.net.UnknownHostException) {
            return new Diagnosis("DNS lookup failed", where,
                    "the hostname in the base URL does not resolve from this server",
                    "Check the hostname spelling and server DNS/network configuration.",
                    "DNS lookup failed.",
                    "Check hostname and server DNS/network.");
        }
        if (e instanceof java.net.ConnectException) {
            return new Diagnosis("connection refused", where,
                    "the host resolved, but nothing is listening on that port",
                    "Verify the API is running and reachable on the configured host and port.",
                    "Connection refused.",
                    "Check the API is running and reachable.");
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return new Diagnosis("timed out after 10s", where,
                    "the connection was accepted but the API never answered",
                    "The API is reachable but hung or overloaded. Check its health and logs.",
                    "Connection timed out.",
                    "Check API health. Retrying automatically.");
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return new Diagnosis("TLS handshake failed", where,
                    "the connection could not be secured (" + e.getMessage() + ")",
                    "Check the certificate and that this server's Java trust store is current. "
                            + "An http:// base URL against an https-only API also lands here.",
                    "TLS/SSL handshake failed.",
                    "Update Java or check system clock.");
        }
        return new Diagnosis(e.getClass().getSimpleName(), where,
                e.getMessage() == null ? "the request failed before a response" : e.getMessage(),
                "Check network reachability from this server to " + baseUrl() + ".",
                "Network error: " + e.getClass().getSimpleName(),
                "Check internet/firewall (port 443). Retrying automatically.");
    }

    // Player-safe status text - never echoes internal endpoint/exception detail.
    // The console gets the full Diagnosis; players get this.
    static String statusText(Response res) {
        if (res.code == -1) return "service temporarily unavailable";
        if (res.code == 401) return "service unavailable";
        String message = refusalMessage(res);
        if (message != null) return message;
        return "service error (HTTP " + res.code + ")";
    }

    /*
     * The API's own sentence for a refusal, or null.
     *
     * A 4xx from KantoPay is a decision about this buyer ("You've reached this week's limit
     * for Key Bundle (1 per player). You can buy it again on Monday, September 29."), and it
     * is written for them. "service error (HTTP 409)" tells the same person nothing, and
     * sends them to the seller to ask what 409 means.
     *
     * Only 4xx, and only the API's own shape: a 5xx or a gateway's HTML error page has
     * nothing a player could act on, so those keep the generic wording.
     */
    private static String refusalMessage(Response res) {
        if (res.code < 400 || res.code >= 500) return null;
        String body = res.body.trim();
        if (!body.startsWith("{") || body.length() > 4096) return null;
        try {
            String m = optString(GSON.fromJson(body, JsonObject.class), "message", null);
            if (m == null) return null;
            // One line, no color codes: this is server-controlled text going into chat.
            m = Chat.sanitize(m).replaceAll("\\s+", " ").trim();
            while (m.endsWith(".")) {
                m = m.substring(0, m.length() - 1).trim();   // the caller's line ends the sentence
            }
            return m.isEmpty() || m.length() > 300 ? null : m;
        } catch (Exception e) {
            return null;
        }
    }

    static String optString(JsonObject o, String key, String def) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    static int optInt(JsonObject o, String key, int def) {
        if (o != null && o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isNumber()) {
            try {
                return o.get(key).getAsInt();
            } catch (Exception ignored) {
                return def;
            }
        }
        return def;
    }

    // Reads a boolean that may be absent or the wrong JSON type; def when unusable.
    static boolean optBool(JsonObject o, String key, boolean def) {
        if (o != null && o.has(key) && o.get(key).isJsonPrimitive()
                && o.get(key).getAsJsonPrimitive().isBoolean()) {
            return o.get(key).getAsBoolean();
        }
        return def;
    }

    static final class Response {
        final int code;
        final String body;
        final String requestId;   // " [req ...]" or ""
        final Throwable error;    // non-null only when code == -1
        final String etag;
        final long retryAfterMs;

        Response(int code, String body, String requestId) {
            this(code, body, requestId, null, null, 0L);
        }

        Response(int code, String body, String requestId, Throwable error) {
            this(code, body, requestId, error, null, 0L);
        }

        Response(int code, String body, String requestId, Throwable error, String etag, long retryAfterMs) {
            this.code = code;
            this.body = body == null ? "" : body;
            this.requestId = requestId == null ? "" : requestId;
            this.error = error;
            this.etag = etag == null || etag.isEmpty() ? null : etag;
            this.retryAfterMs = retryAfterMs;
        }
    }
}
