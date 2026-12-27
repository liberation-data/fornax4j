package org.fornax4j.server;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code POST /v1/shutdown} (#1383): only the discovery token this server wrote to its {@code server.json} stops it.
 * Every other credential (an API key, a keys file's key, none on a server without keys, a token sent from a web page)
 * is refused, 401 or 403, and the server goes on serving; nor can an access policy or an identifier plugin grant it,
 * or an app's route take its path. Taken, it answers 202 and closes: its file deleted, {@link FornaxServer#await}
 * returning.
 */
class ShutdownRouteTest {
    @TempDir Path data;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    final List<FornaxServer> servers = new ArrayList<>();

    FornaxServer.Builder builder() {
        return FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add).dataDir(data).discovery(true);
    }

    /**
     * {@link #builder()} over the server's own engines, with no models, which an access policy needs: StubEngines are
     * a test's own, which a plugin's rules can't gate.
     */
    FornaxServer.Builder planned() {
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(data.resolve("hf"))
                .modelFolders(new org.fornax4j.hub.ModelFolders(List.of())).offline(true).build();
        return builder().engines(new ProviderEngines(ProviderEnginesTest.settings(hub, List.of(), 0, 1,
                org.fornax4j.hub.PullListener.NONE, m -> {}, false), FornaxServer.LanguageEngine.LLAMA_CPP, List.of((config, shared) -> new Fake(shared))));
    }

    FornaxServer start(FornaxServer.Builder b) throws Exception {
        var s = b.build().start();
        servers.add(s);
        return s;
    }

    @AfterEach void stop() { servers.forEach(FornaxServer::close); }

    String token() { return ServerDiscovery.read(ServerDiscovery.file(data)).orElseThrow().token().reveal(); }

    /** {@code POST /v1/shutdown} with {@code headers}, name and value in turn. */
    HttpResponse<String> shutdown(FornaxServer s, String... headers) throws Exception {
        return send(s, "POST", headers);
    }

    HttpResponse<String> send(FornaxServer s, String method, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + FornaxServer.SHUTDOWN_PATH))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) b.headers(headers);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** That {@code s} still serves: its /health answers, and its server.json is there. */
    void stillServing(FornaxServer s) throws Exception {
        var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/health")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertNotEquals(0, health.statusCode());
        assertTrue(Files.exists(ServerDiscovery.file(data)), "its server.json is there");
        assertTrue(ServerDiscovery.find(data).isPresent(), "and it proves itself");
    }

    /** That {@code s} closed itself once it was asked: {@link FornaxServer#await} returns, and its file is gone. */
    void closes(FornaxServer s) throws Exception {
        Thread waiter = Thread.ofVirtual().start(() -> {
            try { s.await(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(waiter.join(Duration.ofSeconds(30)), "closed within 30 s");
        assertFalse(Files.exists(ServerDiscovery.file(data)), "its server.json deleted");
        assertTrue(ServerDiscovery.find(data).isEmpty());
    }

    String bearer(String key) { return "Bearer " + key; }

    @Test void theDiscoveryTokenStopsAServerWithoutKeys() throws Exception {
        var s = start(builder());
        String t = token();
        var r = shutdown(s, "Authorization", bearer(t));
        assertEquals(202, r.statusCode(), r.body());
        assertEquals(Map.of("status", "stopping"), org.fornax4j.Json.parse(r.body()));
        closes(s);
        assertTrue(logged.contains("stopping, as asked with the discovery token (POST /v1/shutdown)"), logged.toString());
        assertTrue(logged.stream().anyMatch(l -> l.matches("POST /v1/shutdown 202 .* key=\\(discovery\\)")),
                logged.toString());
        assertFalse(String.join("\n", logged).contains(t), "the token is never logged");
    }

    /** A server without keys lets every other request in; this one, nobody without the token. */
    @Test void aServerWithoutKeysRefusesEveryOtherCaller() throws Exception {
        var s = start(builder());
        assertEquals(401, shutdown(s).statusCode(), "no key");
        assertEquals(401, shutdown(s, "Authorization", "Basic " + token()).statusCode(), "not a bearer token");
        assertEquals(403, shutdown(s, "Authorization", bearer("sk-anything")).statusCode(), "another token");
        assertEquals(403, shutdown(s, "Authorization", bearer(token() + "x")).statusCode(), "nearly the token");
        stillServing(s);
    }

    @Test void theApiKeyAndAKeysFilesKeysAreRefused() throws Exception {
        Path keys = data.resolve("keys");
        String laptop = ApiKeys.add(keys, "laptop");
        var s = start(builder().apiKey("sk-chosen").keysFile(keys));
        var r = shutdown(s, "Authorization", bearer("sk-chosen"));
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("only the token in this server's server.json stops it"), r.body());
        assertEquals(403, shutdown(s, "Authorization", bearer(laptop)).statusCode(), "a keys file's key");
        assertEquals(401, shutdown(s).statusCode(), "none");
        stillServing(s);
        // the token, which this server takes as one of its keys too, does
        assertEquals(202, shutdown(s, "Authorization", bearer(token())).statusCode());
        closes(s);
    }

    /** With discovery off there is no token: nothing stops the server over HTTP. */
    @Test void aServerWithoutDiscoveryRefusesEveryone() throws Exception {
        var s = start(FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add).apiKey("sk-chosen"));
        var r = shutdown(s, "Authorization", bearer("sk-chosen"));
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("wrote no discovery file"), r.body());
        assertEquals(403, shutdown(s).statusCode());
        var open = start(FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add));
        assertEquals(403, shutdown(open).statusCode(), "nor one without keys");
        assertTrue(send(open, "GET").statusCode() != 404, "the route is there");
    }

    /** A web page's request is refused, with the token too, and an allowed origin's too; and only POST is taken. */
    @Test void aWebPageAndOtherMethodsAreRefused() throws Exception {
        var s = start(builder().corsOrigin("https://app.example"));
        String t = token();
        assertEquals(403, shutdown(s, "Authorization", bearer(t), "Origin", "https://app.example").statusCode());
        assertEquals(403, shutdown(s, "Authorization", bearer(t), "Origin", "https://other.example").statusCode());
        var get = send(s, "GET", "Authorization", bearer(t));
        assertEquals(405, get.statusCode());
        assertEquals("POST", get.headers().firstValue("Allow").orElseThrow());
        assertEquals(405, send(s, "DELETE", "Authorization", bearer(t)).statusCode());
        stillServing(s);
    }

    /** A plugin's identifier and access policy are never asked: one that lets everyone in grants it no one. */
    @Test void anAccessPolicyNeitherGrantsNorRefusesIt() throws Exception {
        var asked = new AtomicInteger();
        var allowAll = new Rules(asked, Decision.allow());
        var s = start(planned().plugin(allowAll, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules"));
        int before = asked.get();   // a model's warm-up or listing may ask it; this route never does
        assertEquals(401, shutdown(s).statusCode());
        assertEquals(403, shutdown(s, "Authorization", bearer("sk-admin")).statusCode());
        assertEquals(before, asked.get(), "neither the identifier nor the policy was asked");
        stillServing(s);
        before = asked.get();
        assertEquals(202, shutdown(s, "Authorization", bearer(token())).statusCode());
        closes(s);
        assertEquals(before, asked.get(), "nor for the token");
    }

    @Test void aPolicyThatRefusesEverythingDoesntKeepTheTokenOut() throws Exception {
        var asked = new AtomicInteger();
        var s = start(planned().plugin(new Rules(asked, Decision.refuse("no")),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of()).callerFrom("rules")
                .decisionFrom("rules"));
        int before = asked.get();
        assertEquals(202, shutdown(s, "Authorization", bearer(token())).statusCode());
        closes(s);
        assertEquals(before, asked.get());
    }

    /** No record of it for a usage recorder (#1143), refused or taken: a refused key elsewhere has one. */
    @Test void aRecorderHasNoRecordOfIt() throws Exception {
        var rules = new Rules(new AtomicInteger(), Decision.allow());
        var s = start(planned().apiKey("sk-chosen")
                .plugin(rules, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of()).recordFrom("rules"));
        assertEquals(401, shutdown(s).statusCode());
        assertEquals(403, shutdown(s, "Authorization", bearer("sk-wrong")).statusCode());
        assertEquals(403, shutdown(s, "Authorization", bearer(token()), "Origin", "https://app.example").statusCode());
        assertEquals(405, send(s, "GET", "Authorization", bearer(token())).statusCode());
        var models = http.send(HttpRequest.newBuilder(URI.create(s.url() + "/models"))
                .header("Authorization", bearer("sk-wrong")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, models.statusCode());
        assertEquals(202, shutdown(s, "Authorization", bearer(token())).statusCode());
        closes(s);   // the records still queued are given to the recorder before it has closed
        assertEquals(List.of(401), rules.records.stream().map(Event::status).toList(), "the models request's alone");
    }

    @Test void anAppRouteCantTakeIt() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> FornaxServer.builder().route(FornaxServer.SHUTDOWN_PATH, ex -> {}));
        assertTrue(e.getMessage().contains("is the server's own"), e.getMessage());
    }

    /** The close it starts is bounded as fornax server's shutdown hook is, with Builder.shutdownTimeout. */
    @Test void theCloseIsBoundedByTheShutdownTimeout() throws Exception {
        var s = start(builder().shutdownTimeout(Duration.ZERO));
        assertEquals(202, shutdown(s, "Authorization", bearer(token())).statusCode());
        closes(s);
        assertThrows(IllegalArgumentException.class, () -> builder().shutdownTimeout(Duration.ofSeconds(-1)));
    }

    /** A close that fails still ends the server: await returns, its file gone, and the failure is in its log. */
    @Test void aCloseThatFailsStillEndsItAndIsLogged() throws Exception {
        var engines = new StubEngines();
        engines.closeFails = new IllegalStateException("the engines wouldn't close");
        var s = start(builder().engines(engines));
        assertEquals(202, shutdown(s, "Authorization", bearer(token())).statusCode());
        closes(s);
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (logged.stream().noneMatch(l -> l.startsWith("error stopping, as asked")) && System.nanoTime() < until)
            Thread.sleep(20);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("error stopping, as asked (POST /v1/shutdown): ")
                && l.contains("the engines wouldn't close")), logged.toString());
    }

    /** A plugin whose identifier takes every caller as one, and whose policy answers {@code decision}, counting asks. */
    static final class Rules implements ServerPlugin {
        final AtomicInteger asked;
        final Decision decision;
        final List<Event> records = new CopyOnWriteArrayList<>();   // given where the server records from it

        Rules(AtomicInteger asked, Decision decision) {
            this.asked = asked;
            this.decision = decision;
        }

        @Override public String name() { return "rules"; }

        @Override public void start(PluginContext context) {}

        @Override public void stop() {}

        @Override public Optional<Identifier> identifier() {
            return Optional.of(head -> {
                if (head.path().equals(FornaxServer.SHUTDOWN_PATH)) asked.incrementAndGet();
                return Caller.of("admin");
            });
        }

        @Override public Optional<UsageRecorder> usageRecorder() { return Optional.of(records::add); }

        @Override public Optional<AccessPolicy> accessPolicy() {
            return Optional.of((caller, action) -> {
                asked.incrementAndGet();
                return decision;
            });
        }
    }
}
