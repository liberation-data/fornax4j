package org.liberationdata.fornax.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How long fornax-api's client waits on a Fornax4j Server (#809): to connect, for a reply to begin, and between a
 * reply's bytes once it has, as {@link FornaxConfig} sets them, against a stand-in server that stalls where it is told
 * to. Bounds of a few hundred milliseconds, so that a stall shows at once; each failure is checked to come near its
 * bound rather than at the end of a stall the test lets go of.
 */
class TimeoutsTest {

    static final Duration SHORT = Duration.ofMillis(300);

    HttpServer server;
    URI url;
    ExecutorService handlers;
    /** Let go once the test is done with a stalled handler, so that nothing outlives it. */
    final CountDownLatch release = new CountDownLatch(1);
    /** Counted down when a stalled reply's next write fails: the client has closed the connection. */
    final CountDownLatch hungUp = new CountDownLatch(1);
    final List<String> asked = new CopyOnWriteArrayList<>();

    static final String CHUNK = "data: {\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":"
            + "{\"content\":\"%s\"},\"finish_reason\":null}]}\n\n";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        handlers = Executors.newVirtualThreadPerTaskExecutor();   // a stalled handler holds up no other
        server.setExecutor(handlers);
        server.createContext("/", this::handle);
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        handlers.shutdownNow();
    }

    /**
     * {@code /v1/models/{id}}: a chat model, but {@code stall} and {@code stall-health}, which never answer; the
     * models' list, a reply begun and then silent; a chat named {@code silent}, a stream that stops after one piece;
     * {@code steady}, a stream that writes a piece every 50 ms; {@code /health} never answers.
     */
    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        asked.add(path);
        try {
            if (path.equals("/health") || path.equals("/v1/models/stall")) { stall(); return; }
            if (path.startsWith("/v1/models/")) {
                String traits = path.equals("/v1/models/picture") ? "\"image\",\"speech\"" : "\"chat\"";
                byte[] b = ("{\"id\":\"" + path.substring(11) + "\",\"capabilities\":[" + traits + "]}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(b); }
                return;
            }
            boolean whole = path.equals("/v1/models") || path.equals("/v1/images/generations") || path.equals("/v1/audio/speech");
            ex.getResponseHeaders().set("Content-Type", whole ? "application/json" : "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            if (whole) silentThenWrite(out, "{\"data\":[");
            else if (body.contains("\"silent\"")) silentThenWrite(out, CHUNK.formatted("Hal"));
            else {   // steady: five pieces 50 ms apart, then the end
                for (int i = 0; i < 5; i++) {
                    out.write(CHUNK.formatted("p" + i).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(50);
                }
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            ex.close();
        }
    }

    private void stall() throws InterruptedException { release.await(30, TimeUnit.SECONDS); }

    /**
     * Writes {@code first}, then nothing until the test says the client gave up; then writes until a write fails, as
     * it does once the client has closed the connection.
     */
    private void silentThenWrite(OutputStream out, String first) throws IOException, InterruptedException {
        out.write(first.getBytes(StandardCharsets.UTF_8));
        out.flush();
        stall();
        try {
            for (int i = 0; i < 500; i++) {
                out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(10);
            }
        } catch (IOException e) {
            hungUp.countDown();
        }
    }

    private FornaxConfig.Builder config() { return FornaxConfig.builder().server(url); }

    private static void assertNear(Duration bound, long startedNanos) {
        long took = System.nanoTime() - startedNanos;
        assertTrue(took >= bound.toNanos() - TimeUnit.MILLISECONDS.toNanos(50), "failed before its bound: " + took / 1_000_000 + " ms");
        assertTrue(took < bound.toNanos() + TimeUnit.SECONDS.toNanos(5), "failed long after its bound: " + took / 1_000_000 + " ms");
    }

    // ---- the defaults and the settings ----

    @Test
    void theDefaultsAreTheWaitsFromBefore() {
        for (FornaxConfig c : List.of(FornaxConfig.local(), FornaxConfig.builder().build(),
                FornaxConfig.fromSettings(name -> null), FornaxConfig.builder().server(url).build())) {
            assertEquals(Duration.ofSeconds(10), c.connectTimeout());
            assertEquals(Duration.ofHours(1), c.requestTimeout());
            assertEquals(Duration.ofMinutes(5), c.readTimeout());
            assertEquals(FornaxConfig.Timeouts.DEFAULT, c.timeouts());
        }
        assertEquals("FornaxConfig[server=local, models={}]", FornaxConfig.local().toString(), "as it was");
        assertEquals(FornaxConfig.Timeouts.DEFAULT, new RemoteServer(url, null).timeouts());
    }

    @Test
    void aTimeoutIsFromAMillisecondToADay() {
        var c = FornaxConfig.builder().connectTimeout(Duration.ofMillis(1)).requestTimeout(Duration.ofDays(1))
                .readTimeout(Duration.ofSeconds(90)).build();
        assertEquals(Duration.ofMillis(1), c.connectTimeout());
        assertEquals(Duration.ofDays(1), c.requestTimeout());
        assertEquals(Duration.ofSeconds(90), c.readTimeout());
        assertEquals("FornaxConfig[server=local, models={}, connectTimeout=1 ms, requestTimeout=24 h, readTimeout=90 s]", c.toString());
        for (Duration bad : List.of(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(999_999), Duration.ofDays(1).plusMillis(1))) {
            var e = assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().requestTimeout(bad));
            assertTrue(e.getMessage().startsWith("requestTimeout must be from 1 ms to 1 day"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().connectTimeout(bad));
            assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().readTimeout(bad));
        }
        assertThrows(NullPointerException.class, () -> FornaxConfig.builder().readTimeout(null));
    }

    @Test
    void aSpanIsSaidInItsLargestWholeUnit() {
        assertEquals("250 ms", FornaxConfig.span(Duration.ofMillis(250)));
        assertEquals("10 s", FornaxConfig.span(Duration.ofSeconds(10)));
        assertEquals("90 s", FornaxConfig.span(Duration.ofSeconds(90)));
        assertEquals("5 min", FornaxConfig.span(Duration.ofMinutes(5)));
        assertEquals("1 h", FornaxConfig.span(Duration.ofHours(1)));
        assertEquals("1500 ms", FornaxConfig.span(Duration.ofMillis(1500)));
    }

    // ---- the bounds ----

    /**
     * A server whose accept queue is full drops the next connection's SYN, so the connect waits: the bound ends it.
     * Where the system takes connections past the queue's length, or refuses them (macOS resets them), so none waits,
     * there is nothing to test.
     */
    @Test
    void aConnectionNotMadeInTimeFailsAtTheConnectTimeout() throws IOException {
        notConnected(FornaxConfig.builder().connectTimeout(SHORT), "connectTimeout");
    }

    /**
     * A request timeout shorter than the connect timeout ends the connect too, and the JDK says so as a connect
     * timeout: the message names the bound that ran out, the request timeout, not the connect timeout's longer one.
     */
    @Test
    void aConnectionNotMadeWithinAShorterRequestTimeoutNamesTheRequestTimeout() throws IOException {
        notConnected(FornaxConfig.builder().requestTimeout(SHORT), "requestTimeout");
    }

    /** {@code builder}'s client against a server whose connect waits: it fails at 300 ms, naming {@code setting}. */
    private static void notConnected(FornaxConfig.Builder builder, String setting) throws IOException {
        List<Socket> filling = new ArrayList<>();
        try (var full = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var at = new InetSocketAddress(InetAddress.getLoopbackAddress(), full.getLocalPort());
            boolean waits = false;
            for (int i = 0; i < 16 && !waits; i++) {
                var s = new Socket();
                filling.add(s);
                try { s.connect(at, 200); }
                catch (SocketTimeoutException e) { waits = true; }
                catch (SocketException e) { break; }   // macOS resets a connection past the queue rather than hold it
            }
            Assumptions.assumeTrue(waits, "this system doesn't hold a connection back from a full accept queue");
            var config = builder.server(URI.create("http://127.0.0.1:" + full.getLocalPort())).build();
            try (Fornax fornax = Fornax.open(config)) {
                long t0 = System.nanoTime();
                var e = assertThrows(ServerUnreachableException.class, fornax::models);
                assertNear(SHORT, t0);
                assertEquals("can't connect to http://127.0.0.1:" + full.getLocalPort() + "/v1: not connected within "
                        + "300 ms; FornaxConfig.Builder." + setting + " sets how long to wait", e.getMessage());
                assertInstanceOf(HttpConnectTimeoutException.class, e.getCause());
            }
        } finally {
            for (Socket s : filling) s.close();
        }
    }

    /** {@code GET /v1/models/{id}} (opening a model) and {@code /health} that never begin their replies. */
    @Test
    void aReplyNotBegunInTimeFailsAtTheRequestTimeoutOnEveryRoute() {
        try (Fornax fornax = Fornax.open(config().requestTimeout(SHORT).build())) {
            long t0 = System.nanoTime();
            var e = assertThrows(ServerUnreachableException.class, () -> fornax.open("stall"));
            assertNear(SHORT, t0);
            assertEquals("lost the connection to " + url + "/v1: no reply within 300 ms; FornaxConfig.Builder."
                    + "requestTimeout sets how long to wait", e.getMessage());
            assertInstanceOf(HttpTimeoutException.class, e.getCause());

            t0 = System.nanoTime();
            e = assertThrows(ServerUnreachableException.class, () -> fornax.reportsIdleTimeout("any"));
            assertNear(SHORT, t0);   // health's own minute, cut to the shorter request timeout
            assertTrue(e.getMessage().contains("no reply within 300 ms"), e.getMessage());
        }
    }

    /** {@code GET /v1/models}: its reply begun, and then nothing. */
    @Test
    void aListOfModelsThatStopsMidReplyFailsAtTheReadTimeout() throws InterruptedException {
        try (Fornax fornax = Fornax.open(config().readTimeout(SHORT).build())) {
            long t0 = System.nanoTime();
            var e = assertThrows(ServerUnreachableException.class, fornax::models);
            assertNear(SHORT, t0);
            assertEquals("lost the connection to " + url + "/v1: nothing from it for 300 ms mid-reply; "
                    + "FornaxConfig.Builder.readTimeout sets how long to wait", e.getMessage());
            assertInstanceOf(IdleBound.ReadTimeoutException.class, e.getCause());
            release.countDown();
            assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the connection was left open");
        }
    }

    /** A streamed chat that gives one piece and then nothing fails, and hangs up, which stops the server's work. */
    @Test
    void aStreamThatStopsMidReplyFailsAtTheReadTimeoutAndHangsUp() throws InterruptedException {
        try (Fornax fornax = Fornax.open(config().readTimeout(SHORT).build())) {
            Chat chat = fornax.chat("silent");
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            long t0 = System.nanoTime();
            var e = assertThrows(ServerUnreachableException.class,
                    () -> chat.chat(ChatRequest.of(List.of(Message.user("Hi"))), deltas::add));
            assertNear(SHORT, t0);
            assertEquals(List.of(new ChatDelta("Hal", false)), deltas, "what came before the silence was given on");
            assertTrue(e.getMessage().endsWith("nothing from it for 300 ms mid-reply; FornaxConfig.Builder.readTimeout "
                    + "sets how long to wait"), e.getMessage());
            release.countDown();
            assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the connection was left open");
        }
    }

    /**
     * The bound is the server's silence: a caller slower over each piece than the bound isn't timed out. The bound is
     * ten times the server's 50 ms between pieces, so a loaded machine's late write isn't taken for a stall.
     */
    @Test
    void aCallerSlowOverEachPieceIsNotTimedOut() {
        try (Fornax fornax = Fornax.open(config().readTimeout(Duration.ofMillis(500)).build())) {
            List<String> pieces = new CopyOnWriteArrayList<>();
            Reply r = fornax.chat("steady").chat(ChatRequest.of(List.of(Message.user("Hi"))), d -> {
                pieces.add(d.text());
                try { Thread.sleep(700); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertEquals("p0p1p2p3p4", r.text());
            assertEquals(5, pieces.size());
        }
    }

    /** The same config, the same bounds, the async route too: a chat future fails at the read timeout. */
    @Test
    void anAsyncChatFailsAtTheReadTimeoutToo() {
        try (Fornax fornax = Fornax.open(config().readTimeout(SHORT).build())) {
            var future = fornax.chat("silent").chatAsync(List.of(Message.user("Hi")));
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(e.getCause().getMessage().contains("nothing from it for 300 ms"), e.getCause().getMessage());
        }
    }

    /**
     * A reply read whole, its body then silent: an async image (read on a thread of its own) and speech (its bytes)
     * fail at the read timeout too, and hang up.
     */
    @Test
    void anAsyncImageAndSpeechThatStopMidReplyFailAtTheReadTimeout() throws InterruptedException {
        try (Fornax fornax = Fornax.open(config().readTimeout(SHORT).build())) {
            long t0 = System.nanoTime();
            var future = fornax.imageMaker("picture").generateAsync(ImageRequest.of("a kiln"));
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertNear(SHORT, t0);
            assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertInstanceOf(IdleBound.ReadTimeoutException.class, e.getCause().getCause());

            t0 = System.nanoTime();
            var speech = assertThrows(ServerUnreachableException.class, () -> fornax.speaker("picture").speak("hi"));
            assertNear(SHORT, t0);
            assertInstanceOf(IdleBound.ReadTimeoutException.class, speech.getCause());
            release.countDown();
            assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the connection was left open");
        }
    }

    /** A reply cut off at the read timeout leaves no connection behind for the next call to use: it goes through. */
    @Test
    void aCallAfterOneCutOffAtTheReadTimeoutGoesThrough() {
        try (Fornax fornax = Fornax.open(config().readTimeout(SHORT).build())) {
            assertThrows(ServerUnreachableException.class, () -> fornax.chat("silent")
                    .chat(ChatRequest.of(List.of(Message.user("Hi"))), d -> { }));
            assertEquals("p0p1p2p3p4", fornax.chat("steady").chat(ChatRequest.of(List.of(Message.user("Hi"))), d -> { }).text());
        }
    }
}
