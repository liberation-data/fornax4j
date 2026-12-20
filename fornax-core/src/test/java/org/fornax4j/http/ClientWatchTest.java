package org.fornax4j.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ClientWatch on the JDK's own server, over real sockets: a handler that has read its request watches its connection
 * while it holds the reply back, as a long prompt read does.
 */
class ClientWatchTest {
    private HttpServer server;
    private final BlockingQueue<ClientWatch> watches = new ArrayBlockingQueue<>(4);
    private final CountDownLatch gone = new CountDownLatch(1), release = new CountDownLatch(1);
    /** /held's watches by their client's port, and the ports seen gone; /quick's watches seen gone. */
    private final Map<Integer, ClientWatch> held = new ConcurrentHashMap<>();
    private final Set<Integer> goneHeld = ConcurrentHashMap.newKeySet();
    private final AtomicInteger goneQuick = new AtomicInteger();

    @BeforeEach void start() throws IOException {
        assumeTrue(System.getProperty("os.name").equals("Linux") || System.getProperty("os.name").startsWith("Mac"),
                "Linux and macOS only");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            try (ClientWatch w = ClientWatch.start(ex, gone::countDown)) {
                watches.add(w);
                release.await(10, TimeUnit.SECONDS);
                byte[] ok = "ok".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(ok); }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // the client has gone
            } finally {
                ex.close();
            }
        });
        // as a chat that isn't streamed: the watch closed before the reply, which then goes out at once
        server.createContext("/quick", ex -> {
            ex.getRequestBody().readAllBytes();
            try (ClientWatch w = ClientWatch.start(ex, goneQuick::incrementAndGet)) {
                assertTrue(w.watching());
            }
            reply(ex);
        });
        server.createContext("/held", ex -> {
            ex.getRequestBody().readAllBytes();
            int port = ex.getRemoteAddress().getPort();
            try (ClientWatch w = ClientWatch.start(ex, () -> goneHeld.add(port))) {
                held.put(port, w);
                release.await(10, TimeUnit.SECONDS);
                reply(ex);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // the client has gone
            }
        });
        server.start();
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex) throws IOException {
        try (ex) {
            byte[] ok = "ok".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(ok); }
        }
    }

    /** A kept-alive request to path on s, without waiting for its reply. */
    private static void request(Socket s, String path) throws IOException {
        s.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\n\r\nhi")
                .getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    /** Waits until cond holds, for up to seconds. */
    private static boolean within(double seconds, java.util.function.BooleanSupplier cond) throws InterruptedException {
        long until = System.nanoTime() + (long) (seconds * 1e9);
        while (!cond.getAsBoolean() && System.nanoTime() < until) Thread.sleep(5);
        return cond.getAsBoolean();
    }

    @AfterEach void stop() {
        release.countDown();
        if (server != null) server.stop(0);
    }

    private Socket send() throws IOException {
        Socket s = new Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort());
        s.getOutputStream().write(("POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\nContent-Length: 2\r\n\r\nhi").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
        return s;
    }

    @Test void aClientThatClosesIsNoticedWithinHalfASecond() throws Exception {
        long closed;
        try (Socket s = send()) {
            ClientWatch w = watches.poll(5, TimeUnit.SECONDS);
            assertNotNull(w);
            assertTrue(w.watching(), "the connection's socket was found: " + w);
            Thread.sleep(300);
            assertFalse(w.gone(), "a client that waits is there");
            closed = System.nanoTime();
        }
        assertTrue(gone.await(5, TimeUnit.SECONDS));
        double after = (System.nanoTime() - closed) / 1e9;
        assertTrue(after < 0.5, after + " s");
    }

    @Test void aResetIsNoticedToo() throws Exception {
        try (Socket s = send()) {
            assertNotNull(watches.poll(5, TimeUnit.SECONDS));
            s.setSoLinger(true, 0);   // its close resets the connection
        }
        assertTrue(gone.await(2, TimeUnit.SECONDS));
    }

    /** A client that waits for its reply, reading nothing for a second, has it: the watch takes nothing off the socket. */
    @Test void aClientThatWaitsHasItsReply() throws Exception {
        try (Socket s = send()) {
            ClientWatch w = watches.poll(5, TimeUnit.SECONDS);
            assertNotNull(w);
            Thread.sleep(1_000);
            assertFalse(w.gone());
            release.countDown();
            String reply = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reply.startsWith("HTTP/1.1 200") && reply.endsWith("ok"), reply);
        }
        assertEquals(1, gone.getCount(), "never taken for gone");
    }

    /**
     * Many connections watched at once: each watch finds its own socket, and the one client that closes is the only one
     * taken for gone.
     */
    @Test void ofManyConnectionsOnlyTheOneThatClosesIsGone() throws Exception {
        List<Socket> sockets = new ArrayList<>();
        try {
            for (int i = 0; i < 16; i++) {
                Socket s = new Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort());
                sockets.add(s);
                request(s, "/held");
            }
            assertTrue(within(5, () -> held.size() == 16), held.toString());
            assertTrue(held.values().stream().allMatch(ClientWatch::watching), held.toString());
            Socket closing = sockets.get(5);
            int port = closing.getLocalPort();
            closing.close();
            assertTrue(within(1, () -> goneHeld.contains(port)), "the closed one noticed: " + goneHeld);
            Thread.sleep(300);
            assertEquals(Set.of(port), goneHeld, "only the closed one");
        } finally {
            for (Socket s : sockets) s.close();
        }
    }

    /**
     * A kept-alive connection: the first request's watch ends with it, so the client's close during the next request is
     * that request's alone, and the first's watch never fires.
     */
    @Test void aKeptAliveConnectionsNextRequestHasAWatchOfItsOwn() throws Exception {
        int port;
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort())) {
            port = s.getLocalPort();
            request(s, "/quick");
            byte[] head = new byte[4096];
            int n = 0;
            InputStream in = s.getInputStream();
            while (!new String(head, 0, n, StandardCharsets.US_ASCII).endsWith("\r\n\r\nok")) {
                int r = in.read(head, n, head.length - n);
                assertTrue(r > 0, "the first reply, whole");
                n += r;
            }
            request(s, "/held");
            assertTrue(within(5, () -> held.containsKey(port)));
            assertTrue(held.get(port).watching());
        }
        assertTrue(within(1, () -> goneHeld.contains(port)), "the next request's client gone");
        Thread.sleep(300);
        assertEquals(0, goneQuick.get(), "the first request's watch had ended");
    }
}
