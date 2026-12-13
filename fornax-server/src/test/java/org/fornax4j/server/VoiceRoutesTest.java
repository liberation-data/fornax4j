package org.fornax4j.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.Secret;
import org.fornax4j.llama.Devices;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Voice on this computer ({@link VoiceRoutes}, {@link FornaxServer.Builder#voicePlugin}, fornax4j#837): on a real
 * server, with a stand-in voice plugin on loopback that answers as a voice plugin's models and key routes do.
 */
class VoiceRoutesTest {
    static final String KEY = "server-key";
    static final Devices.Device GPU = new Devices.Device("Vulkan0", "Test GPU", "Vulkan", Devices.Type.GPU,
            Optional.empty(), 16_000_000_000L, 8_000_000_000L);
    final HttpClient client = HttpClient.newHttpClient();
    final AtomicReference<Optional<URI>> pluginUrl = new AtomicReference<>(Optional.empty());
    final java.util.concurrent.atomic.AtomicBoolean gpu = new java.util.concurrent.atomic.AtomicBoolean(true);
    final List<String> logged = new CopyOnWriteArrayList<>();
    FakePlugin plugin;
    FornaxServer server;

    /** The plugin's side: its models, its one project, and the keys made and revoked through it. */
    static final class FakePlugin implements AutoCloseable {
        final HttpServer http;
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, String> keys = new ConcurrentHashMap<>();
        /** The Authorization each call carried ("none" for none). */
        final List<String> auths = new CopyOnWriteArrayList<>();
        /** The Authorization it takes: the server's key as an admin key, or none (a server without keys). */
        volatile String admin = "Token " + KEY;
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
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            auths.add(auth == null ? "none" : auth);
            if (!java.util.Objects.equals(admin, auth)) { send(ex, 401, "{}"); return; }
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
        server = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(KEY).engines(new StubEngines()).log(logged::add)
                .route(VoiceRoutes.PATH, new VoiceRoutes("voice", name -> name.equals("voice") ? pluginUrl.get() : Optional.empty(),
                        gpu::get))
                .build().start();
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
        gpu.set(false);
        assertEquals(Map.of("available", false, "reason", VoiceRoutes.NO_GPU), without(voice(), "baseUrl"));
        gpu.set(true);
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
        var none = new VoiceRoutes(null, name -> Optional.of(plugin.url()), () -> true);
        assertEquals(new VoiceRoutes.Status(false, VoiceRoutes.NO_PLUGIN, null), none.status(Secret.of(KEY)));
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
        // asked with the caller's own key, as the plugin takes the server's keys
        assertEquals(List.of("Token " + KEY), plugin.auths.stream().distinct().toList());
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
        gpu.set(false);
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
        assertFalse(logged.stream().anyMatch(l -> l.contains(KEY)), logged.toString());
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

    @Test void theCallersKeyIsReadAsTheServersChecksReadIt() {
        assertEquals(Secret.of("k"), VoiceRoutes.bearer("Bearer k"));
        assertEquals(Secret.of("k"), VoiceRoutes.bearer("bearer  k "));
        assertEquals("fxk_…[hidden]", VoiceRoutes.bearer("Bearer fxk_0123456789abcdef").toString(), "a caller's key never prints");
        assertNull(VoiceRoutes.bearer(null));
        assertNull(VoiceRoutes.bearer("Bearer "));
        assertNull(VoiceRoutes.bearer("Token k"));
    }

    // ---- the server option: fornax server --voice-plugin ----

    /** A plugin given to the server whose own listener is the stand-in's. */
    record Voice(URI url) implements org.fornax4j.api.plugin.ServerPlugin {
        @Override public String name() { return "voice"; }
        @Override public void start(org.fornax4j.api.plugin.PluginContext context) {}
        @Override public void stop() {}
    }

    FornaxServer withVoicePlugin(FornaxServer.Builder b, StubEngines engines) throws IOException {
        return b.host("127.0.0.1").port(0).engines(engines).log(logged::add).plugin(new Voice(plugin.url()), null, Map.of())
                .voicePlugin(" voice ").build().start();
    }

    HttpResponse<String> at(FornaxServer s, String method, String path, String body, String key) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) b.header("Authorization", "Bearer " + key);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void theServerOptionServesItsPluginWithTheCallersKey() throws Exception {
        var engines = new StubEngines();
        engines.devices = List.of(engines.devices.getFirst(), GPU);
        server.close();
        server = withVoicePlugin(FornaxServer.builder().apiKey(KEY), engines);
        var v = Json.object(at(server, "GET", "/api/voice", null, KEY).body());
        assertEquals(true, v.get("available"), v.toString());
        assertEquals(VoiceRoutes.baseUrl(plugin.url()), v.get("baseUrl"));
        var made = at(server, "POST", "/api/voice/keys", "{\"user\":\"ada\"}", KEY);
        assertEquals(201, made.statusCode(), made.body());
        assertEquals(List.of("Token " + KEY), plugin.auths.stream().distinct().toList());
        assertEquals(401, at(server, "GET", "/api/voice", null, null).statusCode());
        assertFalse(logged.stream().anyMatch(l -> l.contains(KEY) || l.contains("secret-k1")), logged.toString());
    }

    @Test void aServerWithoutKeysAsksThePluginWithNone() throws Exception {
        var engines = new StubEngines();
        engines.devices = List.of(GPU);
        plugin.admin = null;
        server.close();
        server = withVoicePlugin(FornaxServer.builder(), engines);
        assertEquals(201, at(server, "POST", "/api/voice/keys", "{\"user\":\"ada\"}", null).statusCode());
        assertEquals(List.of("none"), plugin.auths.stream().distinct().toList());
    }

    @Test void theServersOwnDevicesSayWhetherThereIsAGpu() throws Exception {
        server.close();
        var cpuOnly = new StubEngines();   // its one device is the CPU
        server = withVoicePlugin(FornaxServer.builder().apiKey(KEY), cpuOnly);
        assertEquals(VoiceRoutes.NO_GPU, Json.object(at(server, "GET", "/api/voice", null, KEY).body()).get("reason"));
        server.close();
        var unreadable = new StubEngines();
        unreadable.devices = null;   // the engine library can't be loaded
        server = withVoicePlugin(FornaxServer.builder().apiKey(KEY), unreadable);
        assertEquals(VoiceRoutes.NO_GPU, Json.object(at(server, "GET", "/api/voice", null, KEY).body()).get("reason"));
        assertTrue(FornaxServer.anyGpu(List.of(GPU)));
        assertFalse(FornaxServer.anyGpu(List.of()));
    }

    @Test void noVoicePluginNoVoiceRoutes() throws Exception {
        server.close();
        server = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(KEY).engines(new StubEngines()).voicePlugin(" ")
                .log(logged::add).build().start();
        assertEquals(404, at(server, "GET", "/api/voice", null, KEY).statusCode());
    }

    /** "isn't running" sends the caller to the log: a voice plugin none of the plugins is is said there. */
    @Test void aVoicePluginNoPluginIsIsLogged() throws Exception {
        server.close();
        server = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(KEY).engines(new StubEngines()).voicePlugin("voise")
                .log(logged::add).build().start();
        assertEquals(VoiceRoutes.NOT_RUNNING, Json.object(at(server, "GET", "/api/voice", null, KEY).body()).get("reason"));
        assertTrue(logged.contains("warning: the voice plugin voise is none of this server's plugins: voice isn't available"),
                logged.toString());
        server.close();
        logged.clear();
        server = withVoicePlugin(FornaxServer.builder().apiKey(KEY), new StubEngines());
        assertFalse(logged.stream().anyMatch(l -> l.contains("voice plugin")), logged.toString());
    }

    /** With no keys the plugin admits everyone: its key routes, through these, stay on a loopback server. */
    @Test void aKeylessServerPastLoopbackRefusesAVoicePlugin() throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder()
                .host("0.0.0.0").port(0).engines(new StubEngines()).voicePlugin("voice").build());
        assertTrue(e.getMessage().contains("give the server an API key"), e.getMessage());
        // keyed past loopback, or keyless on loopback: both fine
        FornaxServer.builder().host("0.0.0.0").port(0).apiKey(KEY).engines(new StubEngines()).voicePlugin("voice").build().close();
        FornaxServer.builder().host("127.0.0.1").port(0).engines(new StubEngines()).voicePlugin("voice").build().close();
    }

    @Test void aRouteOverTheVoiceRoutesIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().voicePlugin("voice").route("/api", ex -> {}));
        assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().route("/api/voice/x", ex -> {}).voicePlugin("voice"));
        FornaxServer.builder().voicePlugin("voice").voicePlugin("other").route("/api/other", ex -> {});   // named again: fine
    }
}
