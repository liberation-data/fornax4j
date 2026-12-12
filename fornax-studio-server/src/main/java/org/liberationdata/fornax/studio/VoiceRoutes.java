package org.liberationdata.fornax.studio;

import com.sun.net.httpserver.HttpExchange;
import org.liberationdata.fornax.server.FornaxServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Voice on this computer, for an app beside Studio (fornax4j#837): on the in-process server's own listener, beside
 * {@code /v1} and under its keys ({@link FornaxServer.Builder#route}), whether the bundled voice plugin can listen and
 * speak here now, and a voice-only key per user of that app.
 *
 * <pre>
 * GET    /api/voice              {available, reason, baseUrl}
 * POST   /api/voice/keys {user}  201 {keyId, key, baseUrl}: a key for that user's listen and speak sockets only
 * DELETE /api/voice/keys/{keyId} 204 revoked; 404 no such key
 * </pre>
 *
 * <p>Studio keeps no keys of its own here. The voice plugin keeps them: its key routes make a key with the listen and
 * speak scopes, which it accepts on its sockets and nowhere else, and revoke one. This asks them over loopback with
 * the server's launch key, which the plugin takes as an admin key, as it takes every key of the server's. A key made
 * this way is in neither the server's {@code --api-key} nor its keys file, so it opens nothing on {@code /v1}.
 *
 * <p>The plugin is the one the app names ({@code FORNAX_STUDIO_VOICE_PLUGIN}), its address the one the server says it
 * started on ({@link FornaxServer#pluginUrl}), and only ever a loopback one. Calls to it follow no redirect, use no
 * proxy, and give up after {@link #TIMEOUT}, and all of a request's calls (a key takes three) within {@link #BUDGET} of
 * its start, so an answer comes inside the 5 seconds a caller waits.
 */
final class VoiceRoutes implements FornaxServer.AppRoute {

    /** The route's path: the server gives it every request to this path and under it. */
    static final String PATH = "/api/voice";
    /** How long a call to the plugin may take, connecting included. */
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    /**
     * How long a request may take, the look for a GPU and every call to the plugin in it included: inside the 5 seconds
     * a caller waits. A call past it isn't made, and one under way when it runs out is given up.
     */
    static final Duration BUDGET = Duration.ofSeconds(4);
    /** The largest request body read: a user id's. */
    static final int MAX_BODY = 4 << 10;
    /** The longest user id taken: the plugin keeps a key's comment, "voice for USER", to 256 characters. */
    static final int MAX_USER = 200;
    /** A key id as the plugin gives one, and so the only shape put into the plugin's path. */
    static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    static final String NO_PLUGIN = "Fornax4j Studio has no voice plugin.";
    static final String NOT_RUNNING = "Fornax4j Studio's voice plugin isn't running: Studio's log says why.";
    static final String NOT_LOCAL = "Fornax4j Studio's voice plugin listens past this computer, so it isn't used.";
    static final String NO_GPU = "Voice needs a GPU, and Fornax4j Studio found none on this computer.";
    static final String NO_MODELS = "Voice needs a speech recognition model and a voice: get them in Fornax4j Studio's Models window.";
    static final String NO_ANSWER = "Fornax4j Studio's voice plugin didn't answer.";

    private final String plugin;
    private final Function<String, Optional<URI>> urls;
    private final Supplier<String> gpuBackend;
    private final String key;
    private final HttpClient http;

    /**
     * @param plugin     the voice plugin's name, or null for none
     * @param urls       where a plugin, by name, serves once started ({@link FornaxServer#pluginUrl})
     * @param gpuBackend what Studio's engines run on ({@code vulkan}, {@code metal}, ...; {@code cpu} or null for no GPU)
     * @param key        the server's launch key, which the plugin takes as an admin key
     */
    VoiceRoutes(String plugin, Function<String, Optional<URI>> urls, Supplier<String> gpuBackend, String key) {
        this(plugin, urls, gpuBackend, key, HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(TIMEOUT).build());
    }

    VoiceRoutes(String plugin, Function<String, Optional<URI>> urls, Supplier<String> gpuBackend, String key, HttpClient http) {
        this.plugin = plugin == null || plugin.isBlank() ? null : plugin.strip();
        this.urls = java.util.Objects.requireNonNull(urls, "urls");
        this.gpuBackend = java.util.Objects.requireNonNull(gpuBackend, "gpuBackend");
        this.key = java.util.Objects.requireNonNull(key, "key");
        this.http = http;
    }

    @Override public void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod(), path = ex.getRequestURI().getPath();
        long deadline = System.nanoTime() + BUDGET.toNanos();
        if (path.equals(PATH)) {
            if (method.equals("GET") || method.equals("HEAD")) { json(ex, 200, status(deadline).json()); return; }
            notAllowed(ex, "GET, HEAD");
        } else if (path.equals(PATH + "/keys")) {
            if (method.equals("POST")) { issue(ex, deadline); return; }
            notAllowed(ex, "POST");
        } else if (path.startsWith(PATH + "/keys/")) {
            if (method.equals("DELETE")) { revoke(ex, path.substring((PATH + "/keys/").length()), deadline); return; }
            notAllowed(ex, "DELETE");
        } else {
            json(ex, 404, error("no such voice route: " + path));
        }
    }

    /** Whether voice can run here now, and where; {@code url} is the plugin's, set only when it is available. */
    record Status(boolean available, String reason, URI url) {
        static Status no(String reason) { return new Status(false, reason, null); }

        /** {@code {available, reason, baseUrl}}: the plugin's root without its last {@code /}. */
        Map<String, Object> json() {
            return Json.obj("available", available, "reason", reason, "baseUrl", url == null ? null : baseUrl(url));
        }
    }

    /** Whether the plugin can listen and speak here now: named, started on loopback, a GPU here, and its models there. */
    Status status() { return status(System.nanoTime() + BUDGET.toNanos()); }

    private Status status(long deadline) {
        if (plugin == null) return Status.no(NO_PLUGIN);
        URI url = urls.apply(plugin).orElse(null);
        if (url == null) return Status.no(NOT_RUNNING);
        if (!loopback(url)) return Status.no(NOT_LOCAL);
        String backend = gpuBackend.get();
        if (backend == null || backend.isBlank() || backend.equalsIgnoreCase("cpu")) return Status.no(NO_GPU);
        Map<String, Object> models;
        try {
            Reply r = call(url, "GET", "/v1/models", null, deadline);
            if (r.status != 200) return Status.no(NO_ANSWER);
            models = Json.object(r.body);
        } catch (IOException | RuntimeException e) {
            return Status.no(NO_ANSWER);
        }
        if (Json.list(models, "stt").isEmpty() || Json.list(models, "tts").isEmpty()) return Status.no(NO_MODELS);
        return new Status(true, null, url);
    }

    private void issue(HttpExchange ex, long deadline) throws IOException {
        String user;
        try {
            user = user(body(ex));
        } catch (IllegalArgumentException e) {
            json(ex, 400, error(e.getMessage()));
            return;
        }
        Status s = status(deadline);
        if (NO_ANSWER.equals(s.reason())) { json(ex, 502, error(NO_ANSWER)); return; }   // as for its other calls
        if (!s.available()) { json(ex, 409,Json.obj("error", Json.obj("message", s.reason(), "code", "voice_unavailable"))); return; }
        try {
            String project = project(s.url(), deadline);
            Reply made = call(s.url(), "POST", "/v1/projects/" + segment(project) + "/keys",
                    Json.obj("comment", "voice for " + user, "scopes", List.of("listen", "speak"), "tags", List.of("fornax-studio")),
                    deadline);
            if (made.status != 200 && made.status != 201) { json(ex, 502, error(NO_ANSWER)); return; }
            Map<String, Object> k = Json.object(made.body);
            String id = Json.str(k, "api_key_id", ""), secret = Json.str(k, "key", "");
            if (!KEY_ID.matcher(id).matches() || secret.isEmpty()) { json(ex, 502, error(NO_ANSWER)); return; }
            json(ex, 201, Json.obj("keyId", id, "key", secret, "baseUrl", baseUrl(s.url())));
        } catch (IOException | RuntimeException e) {
            json(ex, 502, error(NO_ANSWER));
        }
    }

    private void revoke(HttpExchange ex, String id, long deadline) throws IOException {
        if (!KEY_ID.matcher(id).matches()) { json(ex, 404, error("no such voice key")); return; }
        if (plugin == null) { json(ex, 404, error("no such voice key")); return; }
        URI url = urls.apply(plugin).orElse(null);
        if (url == null || !loopback(url)) { json(ex, 503, error(url == null ? NOT_RUNNING : NOT_LOCAL)); return; }
        try {
            Reply r = call(url, "DELETE", "/v1/projects/" + segment(project(url, deadline)) + "/keys/" + id, null, deadline);
            if (r.status == 200 || r.status == 204) { ex.sendResponseHeaders(204, -1); return; }
            if (r.status == 404) { json(ex, 404, error("no such voice key")); return; }
            json(ex, 502, error(NO_ANSWER));
        } catch (IOException | RuntimeException e) {
            json(ex, 502, error(NO_ANSWER));
        }
    }

    /** The plugin's one project, which its keys are under. */
    private String project(URI url, long deadline) throws IOException {
        Reply r = call(url, "GET", "/v1/projects", null, deadline);
        if (r.status != 200) throw new IOException("projects: " + r.status);
        List<Object> projects = Json.list(Json.object(r.body), "projects");
        if (projects.isEmpty() || !(projects.getFirst() instanceof Map<?, ?> p) || !(p.get("project_id") instanceof String id) || id.isBlank())
            throw new IOException("no project");
        return id;
    }

    record Reply(int status, String body) {}

    /**
     * A call to the plugin at {@code url}, with the server's key, as the plugin takes a key ({@code Token}), given up
     * after {@link #TIMEOUT} or at {@code deadline} ({@link System#nanoTime}), whichever comes first.
     */
    Reply call(URI url, String method, String path, Object body, long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new IOException("out of time");
        var b = HttpRequest.newBuilder(url.resolve(path)).timeout(Duration.ofNanos(Math.min(TIMEOUT.toNanos(), left)))
                .header("Authorization", "Token " + key)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(Json.write(body)));
        if (body != null) b.header("Content-Type", "application/json");
        // the request's timeout ends at the reply's headers: waiting on the whole exchange holds its body to it too
        var reply = http.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> r = reply.get(Math.min(TIMEOUT.toNanos(), left), java.util.concurrent.TimeUnit.NANOSECONDS);
            return new Reply(r.statusCode(), r.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("out of time", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } finally {
            reply.cancel(true);
        }
    }

    /** The user id in a body: a string of 1 to {@link #MAX_USER} characters, none of them control characters. */
    static String user(Map<String, Object> body) {
        if (!(body.get("user") instanceof String u) || u.isBlank())
            throw new IllegalArgumentException("user is required: the id of the user the key is for");
        if (u.length() > MAX_USER) throw new IllegalArgumentException("user is at most " + MAX_USER + " characters");
        if (u.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("user has a control character");
        return u;
    }

    /**
     * Whether {@code url} is http(s) on this computer only: localhost, a 127.x address or [::1], as written
     * ({@link Placement#loopback}): no name is looked up, and no other spelling of an address ({@code 127.1}) taken.
     */
    static boolean loopback(URI url) {
        String scheme = url.getScheme(), host = url.getHost();
        return scheme != null && host != null && (scheme.equals("http") || scheme.equals("https")) && Placement.loopback(host);
    }

    /** {@code http://127.0.0.1:8090/} as {@code http://127.0.0.1:8090}. */
    static String baseUrl(URI url) {
        String s = url.toString();
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String segment(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }

    private static Map<String, Object> error(String message) { return Json.obj("error", Json.obj("message", message)); }

    private static Map<String, Object> body(HttpExchange ex) throws IOException {
        byte[] read = ex.getRequestBody().readNBytes(MAX_BODY + 1);
        if (read.length > MAX_BODY) throw new IllegalArgumentException("the request is larger than " + MAX_BODY + " bytes");
        String s = new String(read, StandardCharsets.UTF_8);
        if (s.isBlank()) return Map.of();
        try { return Json.object(s); }
        catch (RuntimeException e) { throw new IllegalArgumentException("the body must be JSON, such as {\"user\": \"ada\"}"); }
    }

    private static void notAllowed(HttpExchange ex, String allow) throws IOException {
        ex.getResponseHeaders().set("Allow", allow);
        json(ex, 405, error(ex.getRequestMethod() + " isn't allowed on " + ex.getRequestURI().getPath()));
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        byte[] b = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        if ("HEAD".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(status, -1); return; }
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(b); }
    }
}
