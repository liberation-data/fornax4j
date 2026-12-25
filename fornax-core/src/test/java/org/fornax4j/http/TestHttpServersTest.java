package org.fornax4j.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** A handler blocked on something other than its socket holds up the JDK server's stop, unless it has threads of its own (#1290). */
class TestHttpServersTest {

    /** {@code server} with a handler that waits on {@code release}, asked once; returns when the handler is waiting. */
    static void blockAHandler(HttpServer server, CountDownLatch release, CountDownLatch interrupted, HttpClient http)
            throws InterruptedException {
        var entered = new CountDownLatch(1);
        server.createContext("/", ex -> {
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException e) { interrupted.countDown(); }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();
        http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/")).build(),
                HttpResponse.BodyHandlers.discarding());
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the handler entered");
    }

    static CompletableFuture<Void> stopping(Runnable stop) {
        var stopped = new CompletableFuture<Void>();
        Thread.ofPlatform().daemon().start(() -> {
            try { stop.run(); stopped.complete(null); } catch (Throwable t) { stopped.completeExceptionally(t); }
        });
        return stopped;
    }

    /**
     * A characterisation of JDK 25, not of Fornax4j: {@code ServerImpl.stop} joins the dispatcher thread with no
     * timeout. It shows why {@link TestHttpServers} exists, and is expected to break if a JDK bounds that join; then
     * this test goes, and the helper's executor is only a nicety.
     */
    @Test void aServerWithoutAnExecutorWaitsOnABlockedHandlersStop() throws Exception {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        var release = new CountDownLatch(1);
        var http = HttpClient.newHttpClient();   // not closed: close waits for the request, which waits for the handler
        try {
            blockAHandler(server, release, new CountDownLatch(1), http);
            var stopped = stopping(() -> server.stop(0));
            assertThrows(TimeoutException.class, () -> stopped.get(1, TimeUnit.SECONDS), "the JDK's stop waits: what #1290 hung on");
            release.countDown();
            stopped.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            http.shutdownNow();
        }
    }

    @Test void stopReturnsAndInterruptsAHandlerBlockedOnALatch() throws Exception {
        var server = TestHttpServers.loopback();
        var release = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var http = HttpClient.newHttpClient();   // not closed: a stop that hangs would hang close too, not fail
        try {
            blockAHandler(server, release, interrupted, http);
            stopping(() -> TestHttpServers.stop(server)).get(10, TimeUnit.SECONDS);
            assertTrue(interrupted.await(10, TimeUnit.SECONDS), "the handler interrupted");
        } finally {
            release.countDown();
            http.shutdownNow();
        }
    }

    /** One made without it, whose executor is the JDK's own (not an ExecutorService), is stopped as well. */
    @Test void stopTakesAServerWithoutAnExecutorOfItsOwn() throws IOException {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
        assertDoesNotThrow(() -> TestHttpServers.stop(server));
        assertThrows(IOException.class, () -> new java.net.Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort()).close(),
                "stopped: nothing listening");
    }
}
