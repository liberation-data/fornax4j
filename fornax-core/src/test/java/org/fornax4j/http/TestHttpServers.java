package org.fornax4j.http;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The JDK's {@link HttpServer} for a test, with handler threads of its own. Without an executor, the JDK runs each
 * handler on the server's one dispatcher thread, and {@link HttpServer#stop} joins that thread with no timeout, so a
 * handler that blocks (on a latch, a sleep, a call to another server) keeps a test's stop from returning, and the
 * build waits for ever (#1290). On a thread of its own, it holds nothing but itself, and {@link #stop} interrupts it.
 * fornax-core's test classes are on most modules' test classpaths, so their tests use this too; not fornax-api's (which
 * fornax-core depends on) or fornax-bench's, whose tests set the same executor in place.
 */
public final class TestHttpServers {
    private TestHttpServers() {}

    /** A server bound to {@code address}, not yet started, its handlers on daemon threads of a pool of its own. */
    public static HttpServer create(InetSocketAddress address) throws IOException {
        HttpServer server = HttpServer.create(address, 0);
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().name("test-http-", 0).daemon().factory()));
        return server;
    }

    /** {@link #create} on the loopback address, at any free port. */
    public static HttpServer loopback() throws IOException {
        return create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    /** Stops it at once, then its handlers' threads: a handler still running is interrupted. */
    public static void stop(HttpServer server) {
        server.stop(0);
        if (server.getExecutor() instanceof ExecutorService handlers) handlers.shutdownNow();
    }
}
