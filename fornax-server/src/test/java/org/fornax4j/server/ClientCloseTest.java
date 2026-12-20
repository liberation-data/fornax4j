package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A client that closes its connection while its prompt is still being read stops the read within about half a second,
 * streamed or not, before a byte of the reply has gone out and after its headers have (#1098); the next request starts
 * at once. A client that is slow to read, or just waits, is never taken for one that has gone. Over real HTTP, with a
 * stand-in engine whose read takes 100 ms slices and sees a stop between them, as the engine's ubatches do.
 */
class ClientCloseTest {
    private static final String CHAT = "{\"messages\": [{\"role\": \"user\", \"content\": \"Summarise all of the above in one word.\"}]";
    private final StubEngines engines = new StubEngines();
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private FornaxServer server;

    @BeforeEach void start() throws Exception {
        engines.readSlices = 60;   // a 6-second read
        engines.sliceMillis = 100;
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).build().start();
    }

    @AfterEach void stop() { server.close(); }

    /** A close noticed before anything is written: ClientWatch, on Linux and macOS only (elsewhere it notices nothing). */
    private static void assumeWatched() {
        String os = System.getProperty("os.name", "");
        assumeTrue(os.equals("Linux") || os.startsWith("Mac"), "ClientWatch runs on Linux and macOS only");
    }

    /** A request sent on a socket of its own, as an HTTP/1.1 client sends it; the socket is the caller's to close. */
    private Socket send(String body) throws IOException {
        Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port());
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        OutputStream out = s.getOutputStream();
        out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                + "\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + b.length + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
        return s;
    }

    /** The first read's end, the client having closed at closed: within half a second, and stopped. */
    private void stoppedWithinHalfASecond(long closed) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (engines.reads.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5);
        StubEngines.Read r = engines.reads.getFirst();
        double after = (r.ended() - closed) / 1e9;
        System.out.printf("[close] the read stopped %.3f s after the client closed, %d slices in%n", after, r.slices());
        assertTrue(r.stopped(), "the read was stopped");
        assertTrue(after < 0.5, "stopped " + after + " s after the close");
    }

    private void logged499() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (logged.stream().noneMatch(l -> l.startsWith("POST /v1/chat/completions 499")) && System.nanoTime() < deadline)
            Thread.sleep(5);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("POST /v1/chat/completions 499")), logged.toString());
    }

    /**
     * The shape a client saw (0.4.4: noticed only after the whole read): a streamed chat with usage, closed 0.8 s into
     * the read, before the reply's headers; the next request, sent as it closes, starts its read at once.
     */
    @Test void aStreamedClientThatClosesDuringTheReadStopsItBeforeAnythingIsSent() throws Exception {
        assumeWatched();
        long closed;
        try (Socket s = send(CHAT + ", \"stream\": true, \"stream_options\": {\"include_usage\": true}, \"max_tokens\": 2000}")) {
            assertTrue(engines.readStarted.await(5, TimeUnit.SECONDS));
            Thread.sleep(800);
            assertEquals(0, s.getInputStream().available(), "nothing sent yet, not even the headers");
            closed = System.nanoTime();
        }
        nextStartsPromptly(closed);
        stoppedWithinHalfASecond(closed);
        logged499();
    }

    /**
     * The same after the headers and a keep-alive have gone out (the client has read them): noticed before the next
     * keep-alive, whose write would succeed, and the one after it fail.
     */
    @Test void aStreamedClientThatClosesAfterTheHeadersStopsTheReadToo() throws Exception {
        assumeWatched();
        Sse.keepAliveMillis = 1_000;
        try {
            long closed;
            try (Socket s = send(CHAT + ", \"stream\": true}")) {
                InputStream in = s.getInputStream();
                String head = new String(in.readNBytes(12), StandardCharsets.US_ASCII);
                assertEquals("HTTP/1.1 200", head, "the headers, with the first keep-alive");
                Thread.sleep(100);
                closed = System.nanoTime();
            }
            stoppedWithinHalfASecond(closed);
            logged499();
        } finally {
            Sse.keepAliveMillis = 3_000;
        }
    }

    /** A request that isn't streamed has nothing to write until its answer, and is noticed all the same. */
    @Test void aClientThatClosesDuringTheReadOfARequestNotStreamedStopsIt() throws Exception {
        assumeWatched();
        long closed;
        try (Socket s = send(CHAT + "}")) {
            assertTrue(engines.readStarted.await(5, TimeUnit.SECONDS));
            Thread.sleep(800);
            closed = System.nanoTime();
        }
        nextStartsPromptly(closed);
        stoppedWithinHalfASecond(closed);
        logged499();
    }

    /**
     * A streamed picture whose client closes during a step (the stand-in's first image holds until a stop) is stopped
     * within half a second, well before the next keep-alive (3 s) or progress would have been written; and logged 499.
     */
    @Test void aStreamedPictureWhoseClientClosesMidStepIsStoppedBeforeTheNextWrite() throws Exception {
        assumeWatched();
        engines.progressHeld = new CountDownLatch(1);
        try {
            long closed;
            byte[] body = "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"n\": 2, \"stream\": true}"
                    .getBytes(StandardCharsets.UTF_8);
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/images/generations HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                        + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the stream started: the first image's progress");
                Thread.sleep(200);
                closed = System.nanoTime();
            }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!engines.imagesStopped && System.nanoTime() < until) Thread.sleep(5);
            double after = (System.nanoTime() - closed) / 1e9;
            System.out.printf("[close] the picture stopped %.3f s after the client closed%n", after);
            assertTrue(engines.imagesStopped, "the drawing was stopped");
            assertTrue(after < 0.5, "stopped " + after + " s after the close");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (logged.stream().noneMatch(l -> l.startsWith("POST /v1/images/generations 499")) && System.nanoTime() < deadline)
                Thread.sleep(5);
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("POST /v1/images/generations 499")), logged.toString());
        } finally {
            engines.progressHeld = null;
        }
    }

    /** A follow-up sent as the client closed: its read starts within half a second, its reply whole. */
    private void nextStartsPromptly(long closed) throws Exception {
        engines.readSlices = 2;
        engines.readStarted = new CountDownLatch(1);
        try (Socket next = send(CHAT + "}")) {
            String reply = new String(next.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
            assertEquals("HTTP/1.1 200", reply);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (engines.reads.size() < 2 && System.nanoTime() < deadline) Thread.sleep(5);
            double after = (engines.reads.get(1).started() - closed) / 1e9;
            System.out.printf("[close] the next read started %.3f s after the client closed%n", after);
            assertTrue(after < 0.5, "the next started " + after + " s after the close");
        }
    }

    /** A streamed client that reads nothing for a while, then slowly, has its whole reply: it was never taken for gone. */
    @Test void aSlowStreamedClientIsNotCutOff() throws Exception {
        engines.readSlices = 10;
        engines.pieces = Collections.nCopies(800, "word ");   // more than a socket's buffers hold, so its writes wait
        try (Socket s = send(CHAT + ", \"stream\": true}")) {
            s.setReceiveBufferSize(4096);
            Thread.sleep(1_500);   // past the read, and the reply blocked on the client
            InputStream in = s.getInputStream();
            var got = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            for (int n; (n = in.read(buf)) != -1; ) {
                got.write(buf, 0, n);
                byte[] all = got.toByteArray();
                String tail = new String(all, Math.max(0, all.length - 40), Math.min(40, all.length), StandardCharsets.UTF_8);
                if (tail.endsWith("\r\n0\r\n\r\n")) break;   // the last chunk
                Thread.sleep(1);
            }
            String body = got.toString(StandardCharsets.UTF_8);
            assertTrue(body.contains("data: [DONE]"), "the whole stream: " + body.length() + " bytes");
        }
        assertFalse(engines.reads.getFirst().stopped());
        assertEquals(1, engines.stopped.getCount(), "the generation wasn't stopped");
    }

    /** A client that waits for an answer not streamed, reading nothing, has it once the read is done. */
    @Test void aClientWaitingForAnAnswerNotStreamedIsNotCutOff() throws Exception {
        engines.readSlices = 20;   // two seconds of silence
        try (Socket s = send(CHAT + "}")) {
            String reply = new String(s.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
            assertEquals("HTTP/1.1 200", reply);
        }
        assertFalse(engines.reads.getFirst().stopped());
        assertEquals(20, engines.reads.getFirst().slices());
    }
}
