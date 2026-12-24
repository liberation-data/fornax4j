package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A page that asks for a long output and reads none of it, connected, blocks the thread sending that output, and only
 * it: the server answers another request meanwhile, and stops promptly (#1290). The JDK's server joins its dispatcher
 * thread on stop with no timeout, so this holds only while the handlers run on the server's executor, off it.
 */
class StalledClientTest {
    @TempDir Path dir;
    private Studio studio;
    private StudioServer server;
    private Socket stalled;
    /** The test's own stop, on a thread of its own, or null. */
    private CompletableFuture<Void> stopped;

    @BeforeEach void start() throws Exception {
        Path outputs = Files.createDirectories(dir.resolve("outputs"));
        try (var big = new RandomAccessFile(outputs.resolve("long.wav").toFile(), "rw")) {
            big.setLength(64L << 20);   // 64 MB, far past the sockets' buffers; sparse, so nothing is written
        }
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), outputs);
        server = new StudioServer(studio, 0);
        server.start();
    }

    @AfterEach void stop() throws Exception {
        if (stalled != null) stalled.close();
        if (stopped == null) server.stop();
        studio.close();
    }

    /** Whether a thread is writing a reply to its socket: once the client's buffers are full, blocked doing so. */
    static boolean writingAReply() {
        return Thread.getAllStackTraces().values().stream().anyMatch(stack -> Arrays.stream(stack).anyMatch(f ->
                f.getClassName().equals("sun.net.httpserver.Request$WriteStream") && f.getMethodName().equals("write")));
    }

    /** Waits for {@code done}, 10 s at most. */
    static void until(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not in 10 s: " + what);
            Thread.sleep(10);
        }
    }

    @Test void aPageThatReadsNothingHoldsUpNeitherAnotherRequestNorTheStop() throws Exception {
        stalled = new Socket();
        stalled.setReceiveBufferSize(4096);
        stalled.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5000);
        stalled.getOutputStream().write(("GET /api/outputs/long.wav HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        stalled.getOutputStream().flush();
        until(StalledClientTest::writingAReply, "the output under way");

        try (var http = HttpClient.newHttpClient()) {
            long t0 = System.nanoTime();
            var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/health"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), health.body());
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "answered at once");
        }
        assertTrue(writingAReply(), "the stalled output still under way");

        stopped = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try { server.stop(); stopped.complete(null); } catch (Throwable t) { stopped.completeExceptionally(t); }
        });
        stopped.get(10, TimeUnit.SECONDS);
        until(() -> !writingAReply(), "the stalled output's thread let go: the stop closed its connection");
    }
}
