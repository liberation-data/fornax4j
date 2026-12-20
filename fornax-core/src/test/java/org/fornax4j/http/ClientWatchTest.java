package org.fornax4j.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
        server.start();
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
}
