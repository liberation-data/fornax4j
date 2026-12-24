package org.fornax4j.http;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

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

    /**
     * The threads now writing a reply to a client's socket, in any of the JDK's servers in this JVM: one whose client
     * reads none of a long reply stays there once the sockets' buffers are full. A test of a stalled client takes these
     * before it, so that a thread another test left writing isn't taken for its own.
     */
    public static Set<Thread> writingReplies() {
        return Thread.getAllStackTraces().entrySet().stream().filter(e -> writing(e.getValue())).map(java.util.Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    /** Whether {@code thread} is writing a reply to a client's socket. */
    public static boolean writingAReply(Thread thread) { return writing(thread.getStackTrace()); }

    private static boolean writing(StackTraceElement[] stack) {
        return Arrays.stream(stack).anyMatch(f -> f.getClassName().equals("sun.net.httpserver.Request$WriteStream")
                && f.getMethodName().equals("write"));
    }

    /** A thread writing a reply that isn't one of {@code before}, within 10 s; an AssertionError if none is. */
    public static Thread newWriter(Set<Thread> before) throws InterruptedException {
        Thread[] found = new Thread[1];
        until(() -> (found[0] = writingReplies().stream().filter(t -> !before.contains(t)).findFirst().orElse(null)) != null,
                "a reply under way");
        return found[0];
    }

    /** Waits for {@code done}, 10 s at most; an AssertionError naming {@code what} after. */
    public static void until(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("not in 10 s: " + what);
            Thread.sleep(10);
        }
    }
}
