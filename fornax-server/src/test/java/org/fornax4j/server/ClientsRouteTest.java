package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.fornax4j.Json.get;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code POST /v1/clients} and {@code GET /v1/clients} (#1450), and the {@code Fornax4j-Client} label: behind the same
 * checks as every route, a 405 with {@code Allow} for another method, and the registry's file where the builder says.
 */
class ClientsRouteTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2027-01-02T09:00:00Z"));
    FornaxServer server;

    static final String KEY = "sk-test-clients-1450";

    Path clients() { return dir.resolve("account/clients.json"); }

    FornaxServer start(String key) throws Exception {
        server = FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add).apiKey(key)
                .clock(() -> now.get()).clientsFile(clients()).build().start();
        return server;
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    HttpResponse<String> send(String method, String path, String json, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) b.header("Content-Type", "application/json");
        if (headers.length > 0) b.headers(headers);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> register(String json) throws Exception {
        return send("POST", "/v1/clients", json, "Authorization", "Bearer " + KEY);
    }

    static final String APP = "{\"id\": \"org.example.app\", \"name\": \"Example App\", \"versions\": \"[0.4.14,0.5)\", "
            + "\"appVersion\": \"2.3.0\"}";

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> listed() throws Exception {
        var r = send("GET", "/v1/clients", null, "Authorization", "Bearer " + KEY);
        assertEquals(200, r.statusCode(), r.body());
        return (List<Map<String, Object>>) get(org.fornax4j.Json.parse(r.body()), "clients");
    }

    @Test void anAppRegistersAndIsListed() throws Exception {
        start(KEY);
        var r = register(APP);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("org.example.app", get(org.fornax4j.Json.parse(r.body()), "id"));
        assertEquals("2027-01-02T09:00:00Z", get(org.fornax4j.Json.parse(r.body()), "registered"));
        var listed = listed();
        assertEquals(1, listed.size());
        var app = listed.getFirst();
        assertEquals(List.of("id", "name", "versions", "appVersion", "registered", "lastSeen", "connected"),
                new ArrayList<>(app.keySet()));
        assertEquals("Example App", app.get("name"));
        assertEquals("[0.4.14,0.5)", app.get("versions"));
        assertEquals("2.3.0", app.get("appVersion"));
        assertEquals(true, app.get("connected"));
        assertTrue(Files.exists(clients()), "written where the builder said");
        assertTrue(Files.readString(clients()).contains("\"format\":1") || Files.readString(clients()).contains("\"format\": 1"),
                Files.readString(clients()));
    }

    @Test void connectedIsSeenInTheLastFiveMinutesByTheServersClock() throws Exception {
        start(KEY);
        register(APP);
        now.set(now.get().plus(Duration.ofMinutes(5)));
        assertEquals(false, listed().getFirst().get("connected"), "five minutes on");
        var seen = send("GET", "/v1/models", null, "Authorization", "Bearer " + KEY, "Fornax4j-Client", "org.example.app");
        assertEquals(200, seen.statusCode(), seen.body());
        var app = listed().getFirst();
        assertEquals(true, app.get("connected"), "seen again, by its label");
        assertEquals("2027-01-02T09:05:00Z", app.get("lastSeen"));
    }

    @Test void aBadRegistrationIs400WithTheUsualErrorShape() throws Exception {
        start(KEY);
        for (String body : List.of("{\"id\": \"app\", \"name\": \"A\", \"versions\": \"0.4\"}",
                "{\"id\": \"org.example.app\", \"name\": \"\", \"versions\": \"0.4\"}",
                "{\"id\": \"org.example.app\", \"name\": \"A\", \"versions\": \"0.4.7\"}",
                "{\"id\": \"org.example.app\", \"name\": \"A\", \"versions\": \"0.4\", \"appVersion\": 3}",
                "[]", "not json", "")) {
            var r = register(body);
            assertEquals(400, r.statusCode(), body + ": " + r.body());
            Object parsed = org.fornax4j.Json.parse(r.body());
            assertEquals("invalid_request_error", get(parsed, "error", "type"), r.body());
            assertInstanceOf(String.class, get(parsed, "error", "message"), r.body());
        }
        var r = register("{\"id\": \"app\", \"name\": \"A\", \"versions\": \"0.4\"}");
        assertEquals("id", get(org.fornax4j.Json.parse(r.body()), "error", "param"));
        assertEquals(List.of(), listed(), "nothing registered");
        assertFalse(Files.exists(clients()));
    }

    @Test void aBodyOver64KiBIsRefused() throws Exception {
        start(KEY);
        var r = register("{\"id\": \"org.example.app\", \"name\": \"A\", \"versions\": \"0.4\", \"pad\": \""
                + "x".repeat(70_000) + "\"}");
        assertTrue(r.statusCode() == 400 || r.statusCode() == 413, r.statusCode() + " " + r.body());
        assertEquals(List.of(), listed());
    }

    @Test void aNewAppPastTheCapIs409() throws Exception {
        List<Map<String, Object>> full = new ArrayList<>();
        for (int i = 0; i < ClientRegistry.MAX_CLIENTS; i++)
            full.add(Json.obj("id", "org.example.app" + i, "name", "App", "versions", "0.4",
                    "registered", "2027-01-01T00:00:00Z"));
        Files.createDirectories(clients().getParent());
        Files.writeString(clients(), Json.write(Json.obj("format", 1, "clients", full)));
        start(KEY);
        var r = register("{\"id\": \"org.example.more\", \"name\": \"More\", \"versions\": \"0.4\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("too_many_clients", get(org.fornax4j.Json.parse(r.body()), "error", "code"));
        assertEquals(200, register("{\"id\": \"org.example.app3\", \"name\": \"Three\", \"versions\": \"0.4\"}").statusCode(),
                "one there already");
    }

    @Test void anotherMethodIs405WithAllow() throws Exception {
        start(KEY);
        for (String method : List.of("PUT", "DELETE", "PATCH")) {
            var r = send(method, "/v1/clients", null, "Authorization", "Bearer " + KEY);
            assertEquals(405, r.statusCode(), method);
            assertEquals("GET, HEAD, POST", r.headers().firstValue("Allow").orElse(null), method);
        }
        var head = send("HEAD", "/v1/clients", null, "Authorization", "Bearer " + KEY);
        assertEquals(200, head.statusCode());
        assertEquals("", head.body());
    }

    @Test void theRoutesTakeTheKeyAsEveryRouteDoes() throws Exception {
        start(KEY);
        assertEquals(401, send("GET", "/v1/clients", null).statusCode());
        assertEquals(401, send("POST", "/v1/clients", APP).statusCode());
        assertEquals(401, send("GET", "/v1/clients", null, "Authorization", "Bearer wrong").statusCode());
        assertEquals(401, send("POST", "/v1/clients", APP, "Authorization", "Bearer wrong").statusCode());
        assertFalse(Files.exists(clients()), "nothing registered");
        assertEquals(403, send("GET", "/v1/clients", null, "Authorization", "Bearer " + KEY,
                "Origin", "https://evil.example").statusCode(), "a page from an origin not allowed");
        assertEquals(200, register(APP).statusCode());
    }

    @Test void healthSaysTheServerTakesRegistrations() throws Exception {
        start(KEY);
        var r = send("GET", "/health", null, "Authorization", "Bearer " + KEY);
        assertEquals(true, get(org.fornax4j.Json.parse(r.body()), "clients"), r.body());
    }

    @Test void aLabelOfNoRegisteredAppIsIgnoredAndNeverLogged() throws Exception {
        start(KEY);
        register(APP);
        now.set(now.get().plus(Duration.ofMinutes(10)));
        String unregistered = "org.example.unregistered-marker";
        String garbage = "garbage <marker> \"quoted\"";
        for (String label : List.of(unregistered, garbage))
            assertEquals(200, send("GET", "/v1/models", null, "Authorization", "Bearer " + KEY, "Fornax4j-Client", label)
                    .statusCode());
        assertEquals(200, send("GET", "/v1/models", null, "Authorization", "Bearer " + KEY,
                "Fornax4j-Client", "org.example.app", "Fornax4j-Client", "org.example.app").statusCode());
        assertEquals(false, listed().getFirst().get("connected"), "none of those marked the app seen");
        String log = String.join("\n", logged);
        assertFalse(log.contains("marker"), log);
        assertFalse(log.contains("Fornax4j-Client"), log);
    }

    @Test void aLabelFromACallerRefusedMarksNothing() throws Exception {
        start(KEY);
        register(APP);
        now.set(now.get().plus(Duration.ofMinutes(10)));
        assertEquals(401, send("GET", "/v1/models", null, "Fornax4j-Client", "org.example.app").statusCode());
        assertEquals(401, send("HEAD", "/v1/models", null, "Fornax4j-Client", "org.example.app").statusCode());
        assertEquals(401, send("OPTIONS", "/v1/models", null, "Fornax4j-Client", "org.example.app").statusCode());
        assertEquals(405, send("OPTIONS", "/v1/models", null, "Authorization", "Bearer " + KEY,
                "Fornax4j-Client", "org.example.app").statusCode(), "a method the route hasn't: no request let in");
        assertEquals(false, listed().getFirst().get("connected"));
    }

    @Test void theRegistryIsWrittenOnClose() throws Exception {
        start(KEY);
        register(APP);
        now.set(now.get().plus(Duration.ofSeconds(90)));
        send("GET", "/v1/models", null, "Authorization", "Bearer " + KEY, "Fornax4j-Client", "org.example.app");
        server.close();
        assertTrue(Files.readString(clients()).contains("2027-01-02T09:01:30Z"), Files.readString(clients()));
    }

    @Test void theAllowedMethodsAreSaidForTheRoute() {
        assertEquals("GET, HEAD, POST", FornaxServer.allowed("/v1/clients"));
    }
}
