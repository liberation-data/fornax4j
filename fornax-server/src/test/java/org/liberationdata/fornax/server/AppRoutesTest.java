package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.plugin.PluginContext;
import org.liberationdata.fornax.api.plugin.ServerPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The embedding app's own routes ({@link FornaxServer.Builder#route}) and a plugin's URL ({@link FornaxServer#pluginUrl}). */
class AppRoutesTest {
    final StubEngines engines = new StubEngines();
    final List<String> logged = new CopyOnWriteArrayList<>();
    final List<String> seen = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();
    FornaxServer server;

    @AfterEach void stop() { if (server != null) server.close(); }

    FornaxServer start(FornaxServer.Builder b) throws java.io.IOException {
        server = b.port(0).engines(engines).log(logged::add).build().start();
        return server;
    }

    /** Answers with the method and path it was given. */
    FornaxServer.AppRoute echo() {
        return ex -> {
            seen.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            byte[] body = ("{\"path\":\"" + ex.getRequestURI().getPath() + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
        };
    }

    String root() { return server.url().substring(0, server.url().length() - "/v1".length()); }

    HttpResponse<String> send(String method, String path, String authorization) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(root() + path)).method(method, method.equals("GET") || method.equals("DELETE")
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString("{}"));
        if (authorization != null) b.header("Authorization", authorization);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void aRouteGetsItsPathAndThoseUnderItWithEveryMethod() throws Exception {
        start(FornaxServer.builder().route("/api/voice", echo()).route("/api/voice-keys", echo()));
        assertEquals(200, send("GET", "/api/voice", null).statusCode());
        assertEquals(200, send("POST", "/api/voice/keys", null).statusCode());
        assertEquals(200, send("DELETE", "/api/voice/keys/k1", null).statusCode());
        assertEquals(200, send("GET", "/api/voice-keys", null).statusCode());
        assertEquals(List.of("GET /api/voice", "POST /api/voice/keys", "DELETE /api/voice/keys/k1", "GET /api/voice-keys"), seen);
        // not a route's: the server's own answer, and the app's route never asked
        assertEquals(404, send("GET", "/api", null).statusCode());
        assertEquals(404, send("GET", "/api/voices", null).statusCode());
        assertEquals(4, seen.size());
        assertEquals(200, send("GET", "/health", null).statusCode());
    }

    @Test void theServersKeysGuardItAsTheyGuardV1() throws Exception {
        start(FornaxServer.builder().apiKey("sk-chosen").route("/api/voice", echo()));
        assertEquals(401, send("GET", "/api/voice", null).statusCode());
        assertEquals(401, send("POST", "/api/voice/keys", "Bearer other").statusCode());
        assertTrue(seen.isEmpty(), seen.toString());
        assertEquals(200, send("GET", "/api/voice", "Bearer sk-chosen").statusCode());
        assertEquals(List.of("GET /api/voice"), seen);
        // its request line is logged as the server's own routes' are, with the key's name
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (logged.stream().noneMatch(l -> l.startsWith("GET /api/voice 200 ")) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(logged.stream().anyMatch(l -> l.matches("GET /api/voice 200 \\d+\\.\\d\\ds key=default")), logged.toString());
    }

    @Test void aWebPageNeedsAnAllowedOriginAndItsPreflightIsAnswered() throws Exception {
        start(FornaxServer.builder().corsOrigin("http://127.0.0.1:5173").route("/api/voice", echo()));
        var refused = http.send(HttpRequest.newBuilder(URI.create(root() + "/api/voice"))
                .header("Origin", "http://evil.example").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, refused.statusCode());
        var preflight = http.send(HttpRequest.newBuilder(URI.create(root() + "/api/voice/keys"))
                .header("Origin", "http://127.0.0.1:5173").header("Access-Control-Request-Method", "POST")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(204, preflight.statusCode());
        assertEquals(Optional.of("http://127.0.0.1:5173"), preflight.headers().firstValue("Access-Control-Allow-Origin"));
        var allowed = http.send(HttpRequest.newBuilder(URI.create(root() + "/api/voice"))
                .header("Origin", "http://127.0.0.1:5173").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, allowed.statusCode());
        assertEquals(List.of("GET /api/voice"), seen);   // neither the refused request nor the preflight reached it
    }

    @Test void whatItThrowsIsA500AndTheLogKeepsWhy() throws Exception {
        start(FornaxServer.builder().route("/api/boom", ex -> { throw new IllegalStateException("broke at /home/me/x"); }));
        var r = send("GET", "/api/boom", null);
        assertEquals(500, r.statusCode());
        assertFalse(r.body().contains("/home/me"), r.body());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("error in GET /api/boom: ") && l.contains("broke at")), logged.toString());
    }

    /** A request target that isn't a path ({@code OPTIONS *}, an absolute URI's empty one) is no route's, not a 500. */
    @Test void aTargetThatIsntAPathIsNoRoutes() {
        var routes = Map.of("/api", echo());
        for (String p : new String[] {"*", "", "api", null}) assertNull(FornaxServer.appRoute(routes, p), p);
        assertNotNull(FornaxServer.appRoute(routes, "/api/x/../../v1"));   // under /api as given: the app route's to refuse
        assertNull(FornaxServer.appRoute(routes, "/v1/../api"));
    }

    @Test void pathsTheServerOwnsOrThatOverlapAreRefused() {
        var b = FornaxServer.builder().route("/api/voice", echo());
        for (String p : List.of("/health", "/health/x", "/v1", "/v1/models", "/api/voice", "/api/voice/keys", "/api"))
            assertThrows(IllegalArgumentException.class, () -> b.route(p, echo()), p);
        for (String p : List.of("", "/", "api", "/api/", "/api//x", "/api/./x", "/api/../v1", "/a?b", "/a#b"))
            assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().route(p, echo()), p);
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().route("/x", null));
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().route(null, echo()));
    }

    @Test void aStartedPluginsUrlAndNoneForOthers() throws Exception {
        URI own = URI.create("http://127.0.0.1:61234/");
        ServerPlugin withUrl = new Named("voice", own), without = new Named("quiet", null);
        server = FornaxServer.builder().plugin(withUrl, null, Map.of()).plugin(without, null, Map.of()).port(0)
                .engines(engines).log(logged::add).build();
        assertEquals(Optional.empty(), server.pluginUrl("voice"));   // built, not started yet
        server.start();
        assertEquals(Optional.of(own), server.pluginUrl("voice"));
        assertEquals(Optional.empty(), server.pluginUrl("quiet"));
        assertEquals(Optional.empty(), server.pluginUrl("absent"));
        server.close();
        assertEquals(Optional.empty(), server.pluginUrl("voice"));   // stopped
    }

    /** A plugin given to the builder, with the URL it says, starting and stopping at once. */
    record Named(String name, URI url) implements ServerPlugin {
        @Override public void start(PluginContext context) {}
        @Override public void stop() {}
    }
}
