package org.liberationdata.fornax.studio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Budget;
import org.liberationdata.fornax.server.FornaxServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Voice on this computer ({@link VoiceRoutes}, fornax4j#837): on a real in-process server, with a stand-in voice plugin
 * on loopback that answers as the bundled one's models and key routes do.
 */
class VoiceRoutesTest {
    static final String KEY = "launch-key";
    @TempDir Path dir;
    final HttpClient client = HttpClient.newHttpClient();
    final AtomicReference<Optional<URI>> pluginUrl = new AtomicReference<>(Optional.empty());
    final AtomicReference<String> backend = new AtomicReference<>("vulkan");
    FakePlugin plugin;
    FornaxServer server;

    /** The plugin's side: its models, its one project, and the keys made and revoked through it. */
    static final class FakePlugin implements AutoCloseable {
        final HttpServer http;
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, String> keys = new ConcurrentHashMap<>();
        volatile String models = "{\"stt\":[{\"name\":\"whisper\"}],\"tts\":[{\"name\":\"af_heart\"}]}";
        volatile int modelsStatus = 200;
        /** How long it takes over each call. */
        volatile long delayMs;
        /** How long it stalls between its headers and its body. */
        volatile long bodyDelayMs;

        FakePlugin() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/", this::handle);
            http.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());   // a slow call holds no other
            http.start();
        }

        URI url() { return URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/"); }

        void handle(HttpExchange ex) throws IOException {
            String method = ex.getRequestMethod(), path = ex.getRequestURI().getPath();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(method + " " + path + (body.isEmpty() ? "" : " " + body));
            if (delayMs > 0) try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!("Token " + KEY).equals(ex.getRequestHeaders().getFirst("Authorization"))) { send(ex, 401, "{}"); return; }
            if (path.equals("/v1/models")) { send(ex, modelsStatus, models); return; }
            if (path.equals("/v1/projects")) { send(ex, 200, "{\"projects\":[{\"project_id\":\"p1\",\"name\":\"here\"}]}"); return; }
            if (path.equals("/v1/projects/p1/keys") && method.equals("POST")) {
                String id = "k" + (keys.size() + 1);
                keys.put(id, "secret-" + id);
                send(ex, 200, "{\"api_key_id\":\"" + id + "\",\"key\":\"secret-" + id + "\",\"comment\":\"x\",\"scopes\":[\"listen\",\"speak\"]}");
                return;
            }
            if (path.startsWith("/v1/projects/p1/keys/") && method.equals("DELETE")) {
                String id = path.substring("/v1/projects/p1/keys/".length());
                send(ex, keys.remove(id) != null ? 200 : 404, "{}");
                return;
            }
            send(ex, 404, "{}");
        }

        void send(HttpExchange ex, int status, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().flush();
            if (bodyDelayMs > 0) try { Thread.sleep(bodyDelayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            ex.getResponseBody().write(b);
            ex.close();
        }

        @Override public void close() { http.stop(0); }
    }

    @BeforeEach void start() throws Exception {
        plugin = new FakePlugin();
        pluginUrl.set(Optional.of(plugin.url()));
        server = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(KEY).log(s -> {})
                .route(VoiceRoutes.PATH, new VoiceRoutes("voice", name -> name.equals("voice") ? pluginUrl.get() : Optional.empty(),
                        backend::get, KEY))
                .standIn(new EmbeddedServerTest.Ears()).build().start();
    }

    @AfterEach void stop() {
        if (server != null) server.close();
        if (plugin != null) plugin.close();
    }

    HttpResponse<String> send(String method, String path, String body, String key) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) b.header("Authorization", "Bearer " + key);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    Map<String, Object> voice() throws Exception {
        var r = send("GET", "/api/voice", null, KEY);
        assertEquals(200, r.statusCode(), r.body());
        return Json.object(r.body());
    }

    @Test void availableWithThePluginsLoopbackUrl() throws Exception {
        var v = voice();
        assertEquals(true, v.get("available"));
        assertNull(v.get("reason"));
        assertEquals("http://127.0.0.1:" + plugin.http.getAddress().getPort(), v.get("baseUrl"));
    }

    @Test void theServersKeyIsNeeded() throws Exception {
        assertEquals(401, send("GET", "/api/voice", null, null).statusCode());
        assertEquals(401, send("POST", "/api/voice/keys", "{\"user\":\"ada\"}", "wrong").statusCode());
        assertTrue(plugin.calls.isEmpty(), plugin.calls.toString());
    }

    @Test void unavailableSaysWhyAndGivesNoUrl() throws Exception {
        backend.set("cpu");
        assertEquals(Map.of("available", false, "reason", VoiceRoutes.NO_GPU), without(voice(), "baseUrl"));
        backend.set(null);
        assertEquals(VoiceRoutes.NO_GPU, voice().get("reason"));
        backend.set("vulkan");
        plugin.models = "{\"stt\":[{\"name\":\"whisper\"}],\"tts\":[]}";
        assertEquals(VoiceRoutes.NO_MODELS, voice().get("reason"));
        plugin.modelsStatus = 500;
        assertEquals(VoiceRoutes.NO_ANSWER, voice().get("reason"));
        plugin.modelsStatus = 200;
        plugin.models = "not json";
        assertEquals(VoiceRoutes.NO_ANSWER, voice().get("reason"));
        pluginUrl.set(Optional.empty());
        assertEquals(VoiceRoutes.NOT_RUNNING, voice().get("reason"));
        pluginUrl.set(Optional.of(URI.create("http://192.0.2.1:8090/")));
        var v = voice();
        assertEquals(VoiceRoutes.NOT_LOCAL, v.get("reason"));
        assertNull(v.get("baseUrl"));
        assertFalse(plugin.calls.stream().anyMatch(c -> c.contains("192.0.2.1")));
    }

    @Test void noPluginNamedSaysSo() {
        var none = new VoiceRoutes(null, name -> Optional.of(plugin.url()), () -> "vulkan", KEY);
        assertEquals(new VoiceRoutes.Status(false, VoiceRoutes.NO_PLUGIN, null), none.status());
        assertTrue(plugin.calls.isEmpty());
    }

    static Map<String, Object> without(Map<String, Object> m, String k) {
        var copy = new java.util.LinkedHashMap<>(m);
        assertNull(copy.remove(k), k);
        return copy;
    }

    @Test void aKeyForAUserListenAndSpeakOnlyThenRevoked() throws Exception {
        var made = send("POST", "/api/voice/keys", "{\"user\":\"ada_assistant\"}", KEY);
        assertEquals(201, made.statusCode(), made.body());
        var k = Json.object(made.body());
        assertEquals("k1", k.get("keyId"));
        assertEquals("secret-k1", k.get("key"));
        assertEquals("http://127.0.0.1:" + plugin.http.getAddress().getPort(), k.get("baseUrl"));
        String asked = plugin.calls.stream().filter(c -> c.startsWith("POST /v1/projects/p1/keys")).findFirst().orElseThrow();
        var askedBody = Json.object(asked.substring(asked.indexOf('{')));
        assertEquals(List.of("listen", "speak"), askedBody.get("scopes"));
        assertEquals("voice for ada_assistant", askedBody.get("comment"));
        // a voice key opens nothing on the server's own routes
        assertEquals(401, send("GET", "/v1/models", null, "secret-k1").statusCode());

        assertEquals(204, send("DELETE", "/api/voice/keys/k1", null, KEY).statusCode());
        assertFalse(plugin.keys.containsKey("k1"));
        assertEquals(404, send("DELETE", "/api/voice/keys/k1", null, KEY).statusCode());
    }

    @Test void aBadUserOrKeyIdIsRefusedBeforeThePluginIsAsked() throws Exception {
        for (String body : List.of("", "{}", "{\"user\":\"\"}", "{\"user\":\" \"}", "{\"user\":7}", "{\"user\":\"a\\u0000b\"}",
                "{\"user\":\"" + "x".repeat(VoiceRoutes.MAX_USER + 1) + "\"}", "not json"))
            assertEquals(400, send("POST", "/api/voice/keys", body, KEY).statusCode(), body);
        assertEquals(400, send("POST", "/api/voice/keys", "{\"user\":\"" + "x".repeat(VoiceRoutes.MAX_BODY) + "\"}", KEY).statusCode());
        for (String id : List.of("..%2Fx", "a.b", "k%20", "a;b"))
            assertEquals(404, send("DELETE", "/api/voice/keys/" + id, null, KEY).statusCode(), id);
        assertEquals(404, send("DELETE", "/api/voice/keys/k1/extra", null, KEY).statusCode());
        assertTrue(plugin.calls.isEmpty(), plugin.calls.toString());
    }

    @Test void noKeyWhileVoiceIsUnavailable() throws Exception {
        backend.set("cpu");
        var r = send("POST", "/api/voice/keys", "{\"user\":\"ada\"}", KEY);
        assertEquals(409, r.statusCode());
        assertTrue(r.body().contains(VoiceRoutes.NO_GPU), r.body());
        assertTrue(plugin.keys.isEmpty());
    }

    /** A plugin that fails its first ask, for its models, is a 502 as it is for its later ones, not a 409. */
    @Test void aPluginThatDoesntAnswerItsModelsIsA502ForAKey() throws Exception {
        plugin.modelsStatus = 500;
        var r = send("POST", "/api/voice/keys", "{\"user\":\"ada\"}", KEY);
        assertEquals(502, r.statusCode(), r.body());
        assertTrue(r.body().contains(VoiceRoutes.NO_ANSWER), r.body());
        assertTrue(plugin.keys.isEmpty());
    }

    /** The voice routes' look for a GPU waits a little for the shared read, and is null when it fails or is slow. */
    @Test void theBackendReadWithinItsWait() {
        assertEquals("Vulkan", StudioServer.backendWithin(java.util.concurrent.CompletableFuture.completedFuture("Vulkan")));
        assertNull(StudioServer.backendWithin(java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("x"))));
        long t0 = System.nanoTime();
        assertNull(StudioServer.backendWithin(new java.util.concurrent.CompletableFuture<>()));
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(took >= 1_900 && took < 3_500, took + " ms");
    }

    @Test void otherMethodsAre405WithAllow() throws Exception {
        var r = send("POST", "/api/voice", "{}", KEY);
        assertEquals(405, r.statusCode());
        assertEquals(Optional.of("GET, HEAD"), r.headers().firstValue("Allow"));
        assertEquals(Optional.of("POST"), send("GET", "/api/voice/keys", null, KEY).headers().firstValue("Allow"));
        assertEquals(Optional.of("DELETE"), send("GET", "/api/voice/keys/k1", null, KEY).headers().firstValue("Allow"));
        assertEquals(404, send("GET", "/api/voice/other", null, KEY).statusCode());
    }

    @Test void loopbackOnly() {
        for (String u : List.of("http://127.0.0.1:1/", "http://localhost:1/", "http://[::1]:1/", "https://127.0.0.2:1/"))
            assertTrue(VoiceRoutes.loopback(URI.create(u)), u);
        for (String u : List.of("http://192.0.2.1:1/", "http://example.com:1/", "ftp://127.0.0.1/", "http://127.0.0.1.nip.io:1/",
                "http://0.0.0.0:1/", "http://127.1:1/", "http://2130706433:1/", "http://cafe:1/", "http://[::ffff:127.0.0.1]:1/"))
            assertFalse(VoiceRoutes.loopback(URI.create(u)), u);
    }

    /**
     * A slow plugin: a key's three calls, each in time on its own, end inside the caller's 5 seconds all the same, as a
     * 502 rather than a key the caller has given up on.
     */
    @Test void aSlowPluginIsAnsweredInsideTheCallersFiveSeconds() throws Exception {
        plugin.delayMs = 1_800;   // under TIMEOUT each; three of them past 5 s
        long t0 = System.nanoTime();
        var r = send("POST", "/api/voice/keys", "{\"user\":\"ada\"}", KEY);
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(502, r.statusCode(), r.body());
        assertTrue(took < 4_800, took + " ms");
        assertFalse(r.body().contains(KEY), r.body());
    }

    /** A plugin that sends its headers at once and then stalls its body is given up at the deadline all the same. */
    @Test void aPluginStallingItsBodyIsGivenUpInTime() throws Exception {
        plugin.bodyDelayMs = 8_000;
        long t0 = System.nanoTime();
        var v = voice();
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(VoiceRoutes.NO_ANSWER, v.get("reason"));
        assertTrue(took < 4_800, took + " ms");
    }

    /** The server main starts: with no voice plugin named, the route is there and says so. */
    @Test void theEmbeddedServerServesTheRouteAndItsOrigins() throws Exception {
        var studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, java.util.EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        try (studio) {
            var inside = StudioServer.embeddedServer(dir.resolve("home"), Budget.set(1L << 30), Duration.ZERO, "the-key",
                    Pulls.standard(studio.catalog()), dir.resolve("hub"), 0, s -> {},
                    StudioServer.Embedding.of(null, "http://127.0.0.1:5173", null), () -> "vulkan");
            try {
                var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + inside.port() + "/api/voice"))
                        .header("Authorization", "Bearer the-key").header("Origin", "http://127.0.0.1:5173").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, r.statusCode(), r.body());
                assertEquals(VoiceRoutes.NO_PLUGIN, Json.object(r.body()).get("reason"));
                assertEquals(Optional.of("http://127.0.0.1:5173"), r.headers().firstValue("Access-Control-Allow-Origin"));
            } finally { inside.close(); }
        }
    }

    @Test void theEmbeddingsSettings() {
        var e = StudioServer.Embedding.of(" /x/plugins.properties ", " http://127.0.0.1:5173 , http://127.0.0.1:8080/ ,", " voice ");
        assertEquals(Path.of("/x/plugins.properties"), e.plugins());
        assertEquals(List.of("http://127.0.0.1:5173", "http://127.0.0.1:8080/"), e.origins());
        assertEquals("voice", e.voicePlugin());
        assertEquals(StudioServer.Embedding.NONE, StudioServer.Embedding.of(null, "", " "));
        for (String bad : List.of("127.0.0.1:5173", "http://a/b", "javascript:x"))
            assertThrows(IllegalArgumentException.class, () -> StudioServer.Embedding.of(null, bad, null), bad);
        assertEquals(Set.of(), Set.copyOf(StudioServer.Embedding.of(null, null, null).origins()));
    }
}
