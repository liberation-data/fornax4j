package org.fornax4j.server;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;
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
        assertEquals("POST, DELETE", get.headers().firstValue("Allow").orElseThrow());
        assertEquals(405, send(s, "PUT", "Authorization", bearer(t)).statusCode());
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

    // ---- stopping when idle (#1449) ----

    /** {@code POST /v1/shutdown} with the token and {@code body}. */
    HttpResponse<String> stopWith(FornaxServer s, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + FornaxServer.SHUTDOWN_PATH))
                .header("Authorization", bearer(token())).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** {@code method path} with {@code body} (none for null), on a server without keys. */
    HttpResponse<String> call(FornaxServer s, String method, String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static final String CHAT = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";

    /** A chat started on another thread, held by the engines until {@code engines.holdChats} is counted down. */
    java.util.concurrent.CompletableFuture<HttpResponse<String>> heldChat(FornaxServer s, StubEngines engines)
            throws Exception {
        var reply = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return call(s, "POST", "/v1/chat/completions", CHAT); }
            catch (Exception e) { throw new IllegalStateException(e); }
        });
        assertTrue(engines.chatRunning.await(30, java.util.concurrent.TimeUnit.SECONDS), "the chat is under way");
        return reply;
    }

    Map<String, Object> json(HttpResponse<String> r) { return org.fornax4j.api.internal.Json.map(org.fornax4j.Json.parse(r.body())); }

    Map<String, Object> health(FornaxServer s) throws Exception { return json(call(s, "GET", "/health", null)); }

    /** That {@code s} hasn't closed within {@code millis}: it is still waiting. */
    void stillWaiting(FornaxServer s, long millis) throws Exception {
        Thread.sleep(millis);
        assertTrue(Files.exists(ServerDiscovery.file(data)), "its server.json is still there");
        assertEquals(200, call(s, "GET", "/health", null).statusCode());
    }

    @Test void healthSaysItStopsWhenIdle() throws Exception {
        var s = start(builder());
        var h = health(s);
        assertEquals(true, h.get("stop_when_idle"));
        assertFalse(h.containsKey("stopping"), "not stopping: " + h);
    }

    @Test void idleWithNothingUnderWayStopsAtOnce() throws Exception {
        var s = start(builder());
        var r = stopWith(s, "{\"when\": \"idle\"}");
        assertEquals(202, r.statusCode(), r.body());
        var body = json(r);
        assertEquals("stopping", body.get("status"));
        assertEquals("idle", body.get("when"));
        assertNull(body.get("deadline"));
        assertEquals(List.of(), body.get("waiting_for"));
        closes(s);
    }

    @Test void idleWaitsForACallThenStops() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines));
        var chat = heldChat(s, engines);
        var r = stopWith(s, "{\"when\": \"idle\"}");
        assertEquals(202, r.statusCode(), r.body());
        var waiting = org.fornax4j.api.internal.Json.list(json(r).get("waiting_for"));
        assertEquals(1, waiting.size(), r.body());
        var entry = org.fornax4j.api.internal.Json.map(waiting.getFirst());
        assertEquals("chat", entry.get("kind"));
        assertEquals("qwen3-4b", entry.get("model"));
        java.time.Instant.parse((String) entry.get("started"));
        stillWaiting(s, 300);
        assertTrue(Files.exists(ServerDiscovery.file(data)));
        engines.holdChats.countDown();
        assertEquals(200, chat.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode(), "the call ends as it would");
        closes(s);
        assertTrue(logged.stream().anyMatch(l -> l.contains("once idle")), logged.toString());
    }

    @Test void newWorkIsRefusedWhileItWaitsAndReadsStillAnswer() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines));
        try {
            heldChat(s, engines);
            assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
            for (String[] work : List.of(new String[]{"/v1/chat/completions", CHAT},
                    new String[]{"/v1/embeddings", "{\"input\": \"hi\"}"},
                    new String[]{"/v1/models/qwen3-4b/load", null}, new String[]{"/v1/models/qwen3-4b/pin", null},
                    new String[]{"/v1/models/other/download", null})) {
                var r = call(s, "POST", work[0], work[1]);
                assertEquals(503, r.statusCode(), work[0] + ": " + r.body());
                assertTrue(r.body().contains("\"server_stopping\""), r.body());
                // as the docs say: not to be sent again here, as a 503's Retry-After: 1 would have it
                assertEquals(java.util.Optional.of("false"), r.headers().firstValue("x-should-retry"), work[0]);
                assertEquals(java.util.Optional.empty(), r.headers().firstValue("Retry-After"), work[0]);
            }
            assertEquals(List.of(), engines.managed, "nothing loaded");
            assertEquals(List.of(), engines.downloads, "nothing downloaded");
            for (String read : List.of("/health", "/v1/info", "/v1/models", "/v1/models/qwen3-4b"))
                assertEquals(200, call(s, "GET", read, null).statusCode(), read);
            var stopping = org.fornax4j.api.internal.Json.map(health(s).get("stopping"));
            assertEquals("idle", stopping.get("when"));
            assertNull(stopping.get("deadline"));
            assertEquals("chat", org.fornax4j.api.internal.Json.map(
                    org.fornax4j.api.internal.Json.list(stopping.get("waiting_for")).getFirst()).get("kind"));
        } finally { engines.holdChats.countDown(); }
        closes(s);
    }

    /** Work under way in the engines, with no request waiting on it (a download), is waited for too. */
    @Test void idleWaitsForTheEnginesWorkToo() throws Exception {
        var engines = new StubEngines();
        engines.underway = List.of(new Engines.Underway("download", "org/repo/model.gguf"));
        var s = start(builder().engines(engines));
        var r = stopWith(s, "{\"when\": \"idle\"}");
        assertEquals(202, r.statusCode(), r.body());
        var entry = org.fornax4j.api.internal.Json.map(org.fornax4j.api.internal.Json.list(json(r).get("waiting_for"))
                .getFirst());
        assertEquals("download", entry.get("kind"));
        assertEquals("org/repo/model.gguf", entry.get("model"));
        stillWaiting(s, 300);
        engines.underway = List.of();
        closes(s);
    }

    /**
     * A request that ends while the work under way is looked at, leaving work of its own running on (a download, a
     * clip queued), is counted from the one look at the requests, taken before the engines' and the clips': were the
     * requests looked at again after those, the request would be gone from both, and a stop would see nothing under way
     * with a download running.
     */
    @Test void aRequestEndingMidLookIsStillCounted() throws Exception {
        var ended = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
        var engines = new StubEngines() {
            @Override public List<Engines.Underway> underway() {
                var chat = ended.getAndSet(null);
                if (chat != null) {   // the engines looked at, the request ends: its work would go on as a download
                    holdChats.countDown();
                    try {
                        chat.get(30, java.util.concurrent.TimeUnit.SECONDS);
                        Thread.sleep(300);   // its handler's end, after the reply
                    } catch (Exception e) { throw new IllegalStateException(e); }
                }
                return List.of();
            }
        };
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines));
        ended.set(heldChat(s, engines));
        assertEquals(List.of("chat"), s.waitingFor().stream().map(Underway.Work::kind).toList(),
                "the request, as it was when the requests were looked at");
    }

    @Test void theDeadlineForcesTheStop() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines).shutdownTimeout(Duration.ofSeconds(1)));
        try {
            heldChat(s, engines);
            String deadline = java.time.Instant.now().plusSeconds(1).toString();
            var r = stopWith(s, "{\"when\": \"idle\", \"deadline\": \"" + deadline + "\"}");
            assertEquals(202, r.statusCode(), r.body());
            assertEquals(java.time.Instant.parse(deadline).toString(), json(r).get("deadline"));
            closes(s);
            assertTrue(logged.stream().anyMatch(l -> l.contains("deadline")), logged.toString());
        } finally { engines.holdChats.countDown(); }
    }

    @Test void nowHurriesIt() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines).shutdownTimeout(Duration.ofSeconds(1)));
        try {
            heldChat(s, engines);
            assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
            stillWaiting(s, 200);
            var r = stopWith(s, "{\"when\": \"now\"}");
            assertEquals(202, r.statusCode(), r.body());
            assertEquals(Map.of("status", "stopping"), json(r));
            closes(s);
        } finally { engines.holdChats.countDown(); }
    }

    /**
     * A server closed another way while a stop waits for idle (the app that embeds it closes it): the wait's thread,
     * not a daemon, ends too, and doesn't keep the JVM.
     */
    /**
     * The stop threads once the wait's has started: it starts once the 202 is on its way, so a client may read the
     * reply first.
     */
    static List<Thread> theWait() throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        List<Thread> threads = stopThreads();
        while (threads.isEmpty() && System.nanoTime() < until) {
            Thread.sleep(5);
            threads = stopThreads();
        }
        return threads;
    }

    @Test void aCloseElsewhereEndsTheWait() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines));
        try {
            heldChat(s, engines);
            assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
            var waiting = theWait();
            assertEquals(1, waiting.size(), "one wait");
            assertFalse(waiting.getFirst().isDaemon());
            s.close(Duration.ofSeconds(1));
            assertTrue(waiting.getFirst().join(Duration.ofSeconds(30)), "the wait has ended");
            closes(s);
        } finally { engines.holdChats.countDown(); }
    }

    @Test void deleteCancelsTheWaitAndWorkIsTakenAgain() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines));
        var chat = heldChat(s, engines);
        assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
        assertEquals(503, call(s, "POST", "/v1/embeddings", "{\"input\": \"hi\"}").statusCode());
        var r = send(s, "DELETE", "Authorization", bearer(token()));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(Map.of("status", "ok"), json(r));
        assertFalse(health(s).containsKey("stopping"));
        engines.holdChats.countDown();
        assertEquals(200, chat.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode());
        stillWaiting(s, 500);
        assertEquals(200, call(s, "POST", "/v1/embeddings", "{\"input\": \"hi\"}").statusCode(), "work again");
        stillServing(s);
        // and it can be asked again
        assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
        closes(s);
    }

    /**
     * A stop when idle whose client has gone before its 202 is written (a script's Ctrl-C, a timeout) still stops the
     * server: it takes no new work from the ask on, so a reply that can't be sent mustn't leave it refusing work
     * forever, never closing.
     */
    @Test void aStopWhoseClientWentStillStops() throws Exception {
        var looked = new java.util.concurrent.CountDownLatch(1);
        var reset = new java.util.concurrent.CountDownLatch(1);
        var engines = new StubEngines() {
            @Override public List<Engines.Underway> underway() {   // the reply's waiting_for: held until the client went
                looked.countDown();
                try { reset.await(30, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return List.of();
            }
        };
        var s = start(builder().engines(engines));
        byte[] body = "{\"when\": \"idle\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var socket = new java.net.Socket(InetAddress.getLoopbackAddress(), s.port())) {
            var out = socket.getOutputStream();
            out.write(("POST " + FornaxServer.SHUTDOWN_PATH + " HTTP/1.1\r\nHost: 127.0.0.1:" + s.port()
                    + "\r\nAuthorization: " + bearer(token()) + "\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + body.length + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
            assertTrue(looked.await(30, java.util.concurrent.TimeUnit.SECONDS), "the stop is asked for");
            socket.setSoLinger(true, 0);   // closed with a reset: the reply can't be written
        }
        Thread.sleep(100);   // the reset met
        reset.countDown();
        closes(s);
    }

    /**
     * The wait's own look failing (the engines' {@code underway()} throwing an Error) doesn't leave the server refusing
     * work with no thread to close it (a {@code now}, which leaves the close to that thread, would close nothing): it
     * closes at once.
     */
    @Test void aWaitWhoseLookFailsStillStops() throws Exception {
        var looks = new java.util.concurrent.atomic.AtomicInteger();
        var engines = new StubEngines() {
            @Override public List<Engines.Underway> underway() {
                if (looks.incrementAndGet() > 1) throw new Error("the engines broke");   // the reply's look answers
                return List.of();
            }
        };
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines).shutdownTimeout(Duration.ofSeconds(1)));
        try {
            heldChat(s, engines);
            assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
            closes(s);
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("error waiting for idle")), logged.toString());
        } finally { engines.holdChats.countDown(); }
    }

    /** A log that throws on the deadline's line, after the close has begun, doesn't leave the server never closing. */
    @Test void aDeadlineWhoseLogFailsStillStops() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines).shutdownTimeout(Duration.ofSeconds(1)).log(l -> {
            if (l.contains("has passed")) throw new IllegalStateException("the log broke");
            logged.add(l);
        }));
        try {
            heldChat(s, engines);
            String deadline = java.time.Instant.now().plusSeconds(1).toString();
            assertEquals(202, stopWith(s, "{\"when\": \"idle\", \"deadline\": \"" + deadline + "\"}").statusCode());
            closes(s);
        } finally { engines.holdChats.countDown(); }
    }

    /**
     * The wait's thread interrupted, which nothing in the server does but any code in an app that embeds it can
     * (finding it by {@link Thread#getAllStackTraces}), doesn't leave the server refusing work with no one to close
     * it: it closes at once.
     */
    @Test void anInterruptedWaitStillStops() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines).shutdownTimeout(Duration.ofSeconds(1)));
        try {
            heldChat(s, engines);
            assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
            var waits = theWait();
            assertEquals(1, waits.size(), "the wait's thread: " + waits);
            waits.getFirst().interrupt();
            closes(s);
        } finally { engines.holdChats.countDown(); }
    }

    /**
     * An interrupt that lands while the wait looks at what's under way, rather than while it sleeps, is held off the
     * close too, as one caught from the sleep is: else the close's own waits (the plugins', the models' unloading) are
     * cut short.
     */
    @Test void anInterruptDuringALookDoesntCutTheCloseShort() throws Exception {
        var closedInterrupted = new java.util.concurrent.CompletableFuture<Boolean>();
        var engines = new StubEngines() {
            @Override public List<Engines.Underway> underway() {
                if (Thread.currentThread().getName().equals("fornax-server-shutdown-request"))
                    Thread.currentThread().interrupt();
                return super.underway();
            }

            @Override public List<org.fornax4j.ModelPool.Entry> close(Duration timeout) {
                closedInterrupted.complete(Thread.currentThread().isInterrupted());
                return super.close(timeout);
            }
        };
        var s = start(builder().engines(engines).shutdownTimeout(Duration.ofSeconds(1)));
        assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
        closes(s);
        assertFalse(closedInterrupted.get(10, java.util.concurrent.TimeUnit.SECONDS), "the close ran interrupted");
    }

    @Test void badBodiesAreA400AndStopNothing() throws Exception {
        var s = start(builder());
        String past = java.time.Instant.now().minusSeconds(60).toString();
        String future = java.time.Instant.now().plusSeconds(3600).toString();
        for (String body : List.of("{", "[]", "\"idle\"", "{\"when\": \"later\"}", "{\"when\": 1}",
                "{\"when\": \"idle\", \"deadline\": \"tomorrow\"}", "{\"when\": \"idle\", \"deadline\": 5}",
                "{\"when\": \"idle\", \"deadline\": \"" + past + "\"}",
                "{\"when\": \"now\", \"deadline\": \"" + future + "\"}",
                "{\"when\": \"idle\", \"client\": \"x\"}", "{\"when\": \"idle\", \"pad\": \""
                        + "x".repeat(8192) + "\"}")) {
            var r = stopWith(s, body);
            assertEquals(400, r.statusCode(), body + ": " + r.body());
        }
        assertFalse(health(s).containsKey("stopping"));
        stillServing(s);
        assertEquals(200, call(s, "POST", "/v1/embeddings", "{\"input\": \"hi\"}").statusCode());
    }

    /** DELETE takes the token alone, as POST does: every other credential, and a web page, is refused. */
    @Test void deleteTakesTheTokenAlone() throws Exception {
        var engines = new StubEngines();
        engines.holdChats = new java.util.concurrent.CountDownLatch(1);
        var s = start(builder().engines(engines).apiKey("sk-chosen").corsOrigin("https://app.example"));
        try {
            var chat = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port()
                            + "/v1/chat/completions")).header("Authorization", bearer("sk-chosen"))
                            .POST(HttpRequest.BodyPublishers.ofString(CHAT)).build(), HttpResponse.BodyHandlers.ofString());
                } catch (Exception e) { throw new IllegalStateException(e); }
            });
            assertTrue(engines.chatRunning.await(30, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(202, stopWith(s, "{\"when\": \"idle\"}").statusCode());
            assertEquals(401, send(s, "DELETE").statusCode(), "none");
            assertEquals(403, send(s, "DELETE", "Authorization", bearer("sk-chosen")).statusCode(), "the API key");
            assertEquals(403, send(s, "DELETE", "Authorization", bearer(token() + "x")).statusCode(), "nearly");
            assertEquals(403, send(s, "DELETE", "Authorization", bearer(token()), "Origin", "https://app.example")
                    .statusCode(), "a web page");
            assertNotNull(json(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/health"))
                    .header("Authorization", bearer("sk-chosen")).build(), HttpResponse.BodyHandlers.ofString()))
                    .get("stopping"), "still stopping");
            engines.holdChats.countDown();
            assertEquals(200, chat.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode());
        } finally { engines.holdChats.countDown(); }
        closes(s);
    }

    // ---- the invariant, under races (#1449) ----

    /** The stress test's rounds, and the base seed each round's seed comes from: the same interleavings each run. */
    static final int ROUNDS = 60;
    static final long BASE_SEED = 1449L;

    /**
     * Whenever a stop is asked for, exactly one thread ends it: it closes the server, or sees a cancel, after which
     * work is taken again. Never is the server left half-stopped, refusing work with no one to close it. Each round, on
     * a fresh server, races chats under way ending at random times, new work, a {@code POST idle} (with a near deadline
     * or none), and sometimes a {@code POST now}, a {@code DELETE} and a stop whose client resets its socket unread,
     * each after a small random delay; then the server must have closed once, or be serving as if never asked. A
     * failure names the round's seed: {@link #round(long)} with it tries the same interleaving again.
     */
    @Test void theStopIsEndedExactlyOnceHoweverItRaces() throws Exception {
        var seeds = new java.util.Random(BASE_SEED);
        for (int i = 0; i < ROUNDS; i++) round(seeds.nextLong());
    }

    /** The threads a stop request starts: its close, or its wait for idle. */
    static List<Thread> stopThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("fornax-server-shutdown-request")).toList();
    }

    /** That every stop thread has ended within {@code millis}. */
    static void stopThreadsEnd(long millis, String seed) throws InterruptedException {
        long until = System.nanoTime() + millis * 1_000_000;
        for (Thread t : stopThreads())
            assertTrue(t.join(Duration.ofNanos(Math.max(1, until - System.nanoTime()))),
                    seed + ": a stop thread still alive: " + t + " " + java.util.Arrays.toString(t.getStackTrace()));
    }

    /** That nothing is under way within {@code millis}: every request of work has ended. */
    static void nothingUnderWay(FornaxServer s, long millis, String seed) throws InterruptedException {
        long until = System.nanoTime() + millis * 1_000_000;
        while (!s.waitingFor().isEmpty() && System.nanoTime() < until) Thread.sleep(10);
        assertEquals(List.of(), s.waitingFor(), seed + ": requests still held");
    }

    /** Whether the server at {@code base} says a stop is asked for; true once it no longer answers, as it closes. */
    boolean stopping(URI base) throws InterruptedException {
        try {
            return json(http.send(HttpRequest.newBuilder(base.resolve("/health")).build(),
                    HttpResponse.BodyHandlers.ofString())).containsKey("stopping");
        } catch (java.io.IOException e) { return true; }
    }

    void round(long seed) throws Exception {
        String at = "seed " + seed;
        var rnd = new java.util.Random(seed);
        Path dir = Files.createDirectories(data.resolve(Long.toHexString(seed)));
        var releaseAll = new java.util.concurrent.CountDownLatch(1);
        var holds = new java.util.concurrent.Semaphore(0);
        var holdFor = new java.util.Random(rnd.nextLong());   // each chat's hold, drawn as the chats arrive
        // in some rounds the engines are slow to say what's under way: a stop's reply waits on it, so a client that
        // resets meanwhile finds the reply unsent
        int slowLooks = rnd.nextBoolean() ? 30 : 0;
        var engines = new StubEngines() {
            @Override public String chat(String model, String requestJson, boolean images, boolean tools,
                    java.util.function.Consumer<String> onContent, org.fornax4j.internal.Stopper stop,
                    org.fornax4j.internal.LoadListener loads) {
                long ms;
                synchronized (holdFor) { ms = holdFor.nextInt(400); }
                holds.release();
                try { releaseAll.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return super.chat(model, requestJson, images, tools, onContent, stop, loads);
            }

            @Override public List<Engines.Underway> underway() {
                if (slowLooks > 0) {
                    long ms;
                    synchronized (holdFor) { ms = holdFor.nextInt(slowLooks); }
                    try { Thread.sleep(ms); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                return super.underway();
            }
        };
        engines.closeEvents = new CopyOnWriteArrayList<>();
        List<String> lines = new CopyOnWriteArrayList<>();
        var s = FornaxServer.builder().port(0).engines(engines).log(lines::add).dataDir(dir).discovery(true)
                .shutdownTimeout(Duration.ZERO).build().start();
        servers.add(s);
        String token = ServerDiscovery.read(ServerDiscovery.file(dir)).orElseThrow().token().reveal();
        URI base = URI.create("http://127.0.0.1:" + s.port());
        List<Integer> workCodes = new CopyOnWriteArrayList<>(), stopCodes = new CopyOnWriteArrayList<>();
        var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try {
            // chats under way before the stop is asked for
            int held = rnd.nextInt(4);
            for (int i = 0; i < held; i++)
                pool.submit(() -> workCodes.add(http.send(HttpRequest.newBuilder(base.resolve("/v1/chat/completions"))
                        .POST(HttpRequest.BodyPublishers.ofString(CHAT)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()));
            assertTrue(holds.tryAcquire(held, 30, java.util.concurrent.TimeUnit.SECONDS), at + ": chats under way");
            // then the race, each after its own small delay: the stop's first, so that its cancel and its hurry
            // mostly come after it, as they race what ends the wait
            List<Map.Entry<Integer, java.util.concurrent.Callable<Object>>> race = new ArrayList<>();
            int work = 1 + rnd.nextInt(4);
            for (int i = 0; i < work; i++) {
                boolean chat = rnd.nextBoolean();
                race.add(Map.entry(rnd.nextInt(100), () -> workCodes.add(http.send(HttpRequest.newBuilder(
                        base.resolve(chat ? "/v1/chat/completions" : "/v1/embeddings")).POST(HttpRequest.BodyPublishers
                        .ofString(chat ? CHAT : "{\"input\": \"hi\"}")).build(), HttpResponse.BodyHandlers.ofString())
                        .statusCode())));
            }
            // at least 400 ms ahead: the client counts it before sending, so a slow runner must not make it past on arrival
            long deadlineMs = rnd.nextBoolean() ? 400 + rnd.nextInt(300) : -1;
            String idle = deadlineMs < 0 ? "{\"when\": \"idle\"}" : null;
            int stops = 1;
            race.add(Map.entry(rnd.nextInt(30), () -> {
                String body = idle != null ? idle : "{\"when\": \"idle\", \"deadline\": \""
                        + java.time.Instant.now().plusMillis(deadlineMs) + "\"}";
                return stopCodes.add(http.send(HttpRequest.newBuilder(base.resolve(FornaxServer.SHUTDOWN_PATH))
                        .header("Authorization", bearer(token)).POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            }));
            if (rnd.nextInt(4) == 0) {
                stops++;
                race.add(Map.entry(20 + rnd.nextInt(150), () -> stopCodes.add(http.send(HttpRequest.newBuilder(
                        base.resolve(FornaxServer.SHUTDOWN_PATH)).header("Authorization", bearer(token))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"when\": \"now\"}")).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode())));
            }
            int deletes = rnd.nextInt(3);
            stops += deletes;
            for (int i = 0; i < deletes; i++)
                race.add(Map.entry(10 + rnd.nextInt(120), () -> stopCodes.add(http.send(HttpRequest.newBuilder(
                        base.resolve(FornaxServer.SHUTDOWN_PATH)).header("Authorization", bearer(token)).DELETE()
                        .build(), HttpResponse.BodyHandlers.ofString()).statusCode())));
            if (rnd.nextInt(2) == 0) {
                stops++;
                String body = rnd.nextBoolean() ? "{\"when\": \"idle\"}" : "{\"when\": \"now\"}";
                int resetAfter = rnd.nextInt(10);
                // a stop whose reply can't be sent: its client resets the socket unread
                race.add(Map.entry(rnd.nextInt(30), () -> {
                    byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (var socket = new java.net.Socket(InetAddress.getLoopbackAddress(), s.port())) {
                        var out = socket.getOutputStream();
                        out.write(("POST " + FornaxServer.SHUTDOWN_PATH + " HTTP/1.1\r\nHost: 127.0.0.1:" + s.port()
                                + "\r\nAuthorization: " + bearer(token) + "\r\nContent-Type: application/json\r\n"
                                + "Content-Length: " + b.length + "\r\n\r\n")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        out.write(b);
                        out.flush();
                        Thread.sleep(resetAfter);
                        socket.setSoLinger(true, 0);
                    }
                    return null;
                }));
            }
            List<java.util.concurrent.Future<Object>> raced = new ArrayList<>();
            for (var action : race) {
                raced.add(pool.submit(() -> {
                    Thread.sleep(action.getKey());
                    try { return action.getValue().call(); }
                    catch (java.io.IOException e) { return e; }   // a server closed meanwhile refuses the connection
                }));
            }
            for (var f : raced) f.get(30, java.util.concurrent.TimeUnit.SECONDS);

            // the outcome: closed, or settled serving: every stop request handled (the reset one's may never be),
            // none asked for, no stop thread left, so nothing can close it. Within a few seconds past the deadline and
            // the chats' holds: a server left half-stopped waits it out, then fails below
            Thread waiter = Thread.ofVirtual().start(() -> {
                try { s.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            long until = System.nanoTime() + (3000 + Math.max(0, deadlineMs)) * 1_000_000L;
            int asked = stops;
            while (waiter.isAlive() && System.nanoTime() < until
                    && (lines.stream().filter(l -> l.matches("(POST|DELETE) /v1/shutdown \\d+ .*")).count() < asked
                    || stopping(base)
                    || stopThreads().stream().anyMatch(Thread::isAlive)))
                Thread.sleep(20);
            boolean closed = waiter.join(Duration.ofMillis(100));
            releaseAll.countDown();
            if (closed) {
                assertEquals(List.of("engines closed"), engines.closeEvents, at + ": closed once");
                nothingUnderWay(s, 10_000, at);
                stopThreadsEnd(10_000, at);
                assertFalse(Files.exists(ServerDiscovery.file(dir)), at + ": its server.json deleted");
            } else {
                assertEquals(List.of(), engines.closeEvents, at + ": not closed");
                assertTrue(Files.exists(ServerDiscovery.file(dir)), at + ": its server.json is there");
                var health = http.send(HttpRequest.newBuilder(base.resolve("/health")).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, health.statusCode(), at);
                assertFalse(json(health).containsKey("stopping"), at + ": half-stopped: " + health.body());
                var more = http.send(HttpRequest.newBuilder(base.resolve("/v1/embeddings"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"hi\"}")).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, more.statusCode(), at + ": work is taken again: " + more.body());
                nothingUnderWay(s, 10_000, at);
                stopThreadsEnd(2_000, at);
                pool.shutdown();
                assertTrue(pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS), at);
                for (int code : workCodes) assertTrue(code == 200 || code == 503, at + ": work answered " + code);
                for (int code : stopCodes)
                    assertTrue(code == 202 || code == 200 || code == 409, at + ": a stop answered " + code);
            }
        } finally {
            releaseAll.countDown();
            pool.shutdownNow();
            s.close();
            assertTrue(pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS), at + ": the round's calls end");
            var waiter = Thread.ofVirtual().start(() -> {
                try { s.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(waiter.join(Duration.ofSeconds(30)), at + ": closed before the next round");
            assertEquals(List.of("engines closed"), engines.closeEvents, at + ": closed once, in all");
            servers.remove(s);
        }
    }

    /** A plugin whose identifier takes every caller as one, and whose policy answers {@code decision}, counting asks. */
    static final class Rules implements ServerPlugin {
        final AtomicInteger asked;
        final Decision decision;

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

        @Override public Optional<AccessPolicy> accessPolicy() {
            return Optional.of((caller, action) -> {
                asked.incrementAndGet();
                return decision;
            });
        }
    }
}
