package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A client that asks for a long reply and reads none of it, connected, blocks the thread writing that reply, and only
 * it: the server answers another request meanwhile, and closes promptly (#1290). The JDK's server joins its dispatcher
 * thread on stop with no timeout, so this holds only while the handlers run on the server's executor, off it.
 */
class StalledClientTest {
    private final StubEngines engines = new StubEngines();
    private FornaxServer server;
    private Socket stalled;
    /** The test's own close, on a thread of its own: a second would wait for it, past any bound. */
    private CompletableFuture<Void> closed;

    @BeforeEach void start() throws Exception {
        engines.pieces = Collections.nCopies(4096, "x".repeat(16384));   // 64 MB streamed: far past the sockets' buffers
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).build().start();
    }

    @AfterEach void stop() throws Exception {
        if (stalled != null) stalled.close();
        if (closed == null) server.close();
    }

    /** Whether a thread is writing a reply to its socket: once the client's buffers are full, blocked doing so. */
    static boolean writingAReply() {
        return Thread.getAllStackTraces().values().stream().anyMatch(stack -> java.util.Arrays.stream(stack).anyMatch(f ->
                f.getClassName().equals("sun.net.httpserver.Request$WriteStream") && f.getMethodName().equals("write")));
    }

    /** Waits for {@code done}, 10 s at most. */
    static void until(java.util.function.BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not in 10 s: " + what);
            Thread.sleep(10);
        }
    }

    @Test void aClientThatReadsNothingHoldsUpNeitherAnotherRequestNorTheClose() throws Exception {
        byte[] body = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Go on\"}]}"
                .getBytes(StandardCharsets.UTF_8);
        stalled = new Socket();
        stalled.setReceiveBufferSize(4096);
        stalled.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5000);
        OutputStream out = stalled.getOutputStream();
        out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
        until(StalledClientTest::writingAReply, "the reply under way");

        try (var http = HttpClient.newHttpClient()) {
            long t0 = System.nanoTime();
            var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), health.body());
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "answered at once");
        }
        assertTrue(writingAReply(), "the stalled reply still under way");

        closed = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try { server.close(); closed.complete(null); } catch (Throwable t) { closed.completeExceptionally(t); }
        });
        closed.get(10, TimeUnit.SECONDS);
        until(() -> !writingAReply(), "the stalled reply's thread let go: the close closed its connection");
    }
}
