package org.fornax4j.studio;

import org.fornax4j.http.TestHttpServers;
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
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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

    @Test void aPageThatReadsNothingHoldsUpNeitherAnotherRequestNorTheStop() throws Exception {
        Set<Thread> before = TestHttpServers.writingReplies();
        stalled = new Socket();
        stalled.setReceiveBufferSize(4096);
        stalled.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5000);
        stalled.getOutputStream().write(("GET /api/outputs/long.wav HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        stalled.getOutputStream().flush();
        Thread writer = TestHttpServers.newWriter(before);

        try (var http = HttpClient.newHttpClient()) {
            long t0 = System.nanoTime();
            var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/health"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), health.body());
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "answered at once");
        }
        assertTrue(TestHttpServers.writingAReply(writer), "the stalled output still under way");

        stopped = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try { server.stop(); stopped.complete(null); } catch (Throwable t) { stopped.completeExceptionally(t); }
        });
        stopped.get(10, TimeUnit.SECONDS);
        TestHttpServers.until(() -> !TestHttpServers.writingAReply(writer),
                "the stalled output's thread let go: the stop closed its connection");
    }
}
