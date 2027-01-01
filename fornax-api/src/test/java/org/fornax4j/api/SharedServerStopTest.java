package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.SharedServer.Options;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.fornax4j.api.internal.ServerLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SharedServer#stop} against stand-ins for the server, in this JVM, so no test can reach the user's own: each
 * answers {@code /health}'s challenge for the file's token as a server does, and {@code POST /v1/shutdown} as the test
 * says ({@link Shutdown}); its {@code server.json}, under tmp, names this process, which is alive. fornax-cli's
 * DetachTest stops a real {@code fornax server --detach}, and fornax-server's tests the route itself.
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the data directory is made the user's alone by POSIX modes")
class SharedServerStopTest {
    @TempDir Path tmp;
    HttpServer stub;
    /** Each stop request the stand-in was sent: its method and Authorization header. */
    final List<String> asked = new CopyOnWriteArrayList<>();
    /** Each stop request's body, as sent. */
    final List<String> bodies = new CopyOnWriteArrayList<>();
    /** What the stand-in's {@code /health} answers, or null for no body (as a server from before #1449 says nothing). */
    volatile String health;
    /** What {@code /health} answers once a stop has been asked for: 200, or an error the server may give meanwhile. */
    volatile int healthOnceAsked = 200;
    /** How often {@code /health} was asked after the stop request. */
    final java.util.concurrent.atomic.AtomicInteger healthAfter = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach void dirs() throws IOException {
        Files.createDirectories(ServerDiscovery.hostDir(data()),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @AfterEach void stopStub() { if (stub != null) stub.stop(0); }

    Path data() { return tmp.resolve("data"); }

    Path file() { return ServerDiscovery.file(data()); }

    /** How the stand-in answers {@code POST /v1/shutdown}. */
    enum Shutdown {
        /** As a server does: 202, then its server.json deleted and its listener stopped. */
        STOPS,
        /** As a server from before the route does: 404. */
        PREDATES,
        /** 202, then it goes on: its file stays, and it keeps proving itself. */
        STAYS,
        /** 403, as for a token it doesn't take. */
        REFUSES,
        /** 202 without the answer to the challenge, as another program on the port might. */
        DOESNT_PROVE_ITSELF,
        /** The connection closed with no reply at all. */
        DROPS
    }

    /** The stand-in, listening, listed in {@code server.json} with this process's pid; its port. */
    int serve(Shutdown how) throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        HttpServer self = stub;
        stub.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            boolean stop = path.equals("/v1/shutdown");
            if (stop) {
                asked.add(ex.getRequestMethod() + " " + ex.getRequestHeaders().getFirst("Authorization"));
                bodies.add(new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!stop && path.equals("/health") && !asked.isEmpty()) healthAfter.incrementAndGet();
            if (stop && how == Shutdown.DROPS) {   // out of the handler unanswered: the connection is closed
                ex.close();
                throw new IOException("dropped");
            }
            if (!(stop && how == Shutdown.DOESNT_PROVE_ITSELF)) attest(ex);
            int status = !stop ? (asked.isEmpty() ? 200 : healthOnceAsked) : switch (how) {
                case STOPS, STAYS, DOESNT_PROVE_ITSELF -> 202;
                case PREDATES -> 404;
                case REFUSES -> 403;
                case DROPS -> throw new AssertionError();
            };
            String said = health;
            if (!stop && said != null) {
                byte[] b = said.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status, b.length);
                ex.getResponseBody().write(b);
            } else ex.sendResponseHeaders(status, -1);
            ex.close();
            if (stop && how == Shutdown.STOPS)
                Thread.ofVirtual().start(() -> {
                    try { Files.deleteIfExists(file()); }
                    catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                    self.stop(0);
                });
        });
        stub.start();
        int port = stub.getAddress().getPort();
        ServerDiscoveryTest.ownerOnly(file(), ServerDiscoveryTest.file("http://127.0.0.1:" + port, port,
                ProcessHandle.current().pid(), ""));
        return port;
    }

    /** Answers the request's challenge for {@link ServerDiscoveryTest#TOKEN}, as a server does. */
    static void attest(HttpExchange ex) {
        String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
        if (challenge == null || challenge.length() <= 23) return;
        String nonce = challenge.substring(0, 22);
        if (ServerDiscoveryTest.mac(ServerDiscoveryTest.TOKEN, "fornax-challenge.v1.", nonce)
                .equals(challenge.substring(23)))
            ex.getResponseHeaders().set("X-Desk-Attestation",
                    ServerDiscoveryTest.mac(ServerDiscoveryTest.TOKEN, "fornax-attest.v1.", nonce));
    }

    StopResult stop(Duration timeout) {
        var env = new Environment(Map.of(), "Linux", tmp.resolve("home").toString(), tmp.resolve("etc"));
        return SharedServerStop.stop(Options.builder().dataDir(data()).timeout(timeout).build(), env);
    }

    StopResult stop(Duration timeout, SharedServer.Stop how) {
        var env = new Environment(Map.of(), "Linux", tmp.resolve("home").toString(), tmp.resolve("etc"));
        return SharedServerStop.stop(Options.builder().dataDir(data()).timeout(timeout).build(), how, env);
    }

    String who(int port) {
        return "the Fornax4j server at http://127.0.0.1:" + port + " (pid " + ProcessHandle.current().pid() + ")";
    }

    @Test void noServerIsNotRunning() {
        StopResult r = stop(Duration.ofSeconds(5));
        assertEquals(new StopResult(Outcome.NOT_RUNNING, 0, "no Fornax4j server is running for "
                + data().toAbsolutePath()), r);
        assertTrue(r.gone());
    }

    /** No data directory named, and none to be found (no account home): not stopped, saying why, and nothing asked. */
    @Test void noDataDirectoryIsSaid() {
        var env = new Environment(Map.of(), "Linux", () -> { throw new IllegalStateException("no account home"); },
                () -> tmp.resolve("etc"));
        StopResult r = SharedServerStop.stop(Options.builder().timeout(Duration.ofSeconds(5)).build(), env);
        assertEquals(new StopResult(Outcome.COULD_NOT_STOP, 0, "couldn't find the shared server's data directory: "
                + "no account home"), r);
        assertFalse(r.gone());
        assertTrue(asked.isEmpty());
    }

    /** A server.json whose server doesn't prove itself (a crash's, its port free): not running, and nothing sent. */
    @Test void aFileWhoseServerDoesntProveItselfIsNotRunning() throws Exception {
        int port;
        try (var free = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        ServerDiscoveryTest.ownerOnly(file(), ServerDiscoveryTest.file("http://127.0.0.1:" + port, port,
                ProcessHandle.current().pid(), ""));
        StopResult r = stop(Duration.ofSeconds(5));
        assertEquals(Outcome.NOT_RUNNING, r.outcome(), r.reason());
        assertTrue(Files.exists(file()), "left as it was");
    }

    /** The server asked with its token, then gone: its file deleted and its /health silent. */
    @Test void aServerAskedToStopIsWaitedForAndStopped() throws Exception {
        int port = serve(Shutdown.STOPS);
        StopResult r = stop(Duration.ofSeconds(10));
        assertEquals(new StopResult(Outcome.STOPPED, ProcessHandle.current().pid(), "stopped " + who(port), "0.4.5"), r);
        assertEquals(List.of("POST Bearer " + ServerDiscoveryTest.TOKEN), asked, "the token, once, by POST");
        assertEquals(List.of(""), bodies, "no body: stop at once, as every server takes it");
        assertFalse(Files.exists(file()));
    }

    /**
     * A server from before the route: a 404, PREDATES_STOP (#1452) with its pid and version, so an app can tell the
     * person what to do without reading the words; named with them too, to stop by kill or update.
     */
    @Test void anOlderServerIsNamedWithKill() throws Exception {
        serve(Shutdown.PREDATES);
        long pid = ProcessHandle.current().pid();
        StopResult r = stop(Duration.ofSeconds(10));
        assertEquals(Outcome.PREDATES_STOP, r.outcome(), r.reason());
        assertEquals(pid, r.pid());
        assertEquals("0.4.5", r.version());
        assertEquals(new StopResult(Outcome.PREDATES_STOP, pid, "this server (version 0.4.5, pid " + pid
                + ") predates stop: stop it with kill " + pid + ", or update Fornax4j", "0.4.5"), r);
        assertFalse(r.gone());
        assertTrue(Files.exists(file()));
    }

    /** One that agrees, then stays: said at the end of the wait, which is at least MIN_WAIT. */
    @Test void aServerStillThereAtTheEndOfTheWaitIsSaid() throws Exception {
        int port = serve(Shutdown.STAYS);
        long t0 = System.nanoTime();
        StopResult r = stop(Duration.ofMillis(500));
        long took = System.nanoTime() - t0;
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(who(port) + " agreed to stop, but was still there after 5 s: it may still be finishing a model's "
                + "load or call (its --shutdown-seconds bounds that), so look again soon", r.reason());
        assertTrue(took >= SharedServerStop.MIN_WAIT.toNanos(), "waited " + took / 1e9);
        assertTrue(took < TimeUnit.SECONDS.toNanos(20), "and not much past it: " + took / 1e9);
    }

    @Test void aRefusalIsSaid() throws Exception {
        int port = serve(Shutdown.REFUSES);
        StopResult r = stop(Duration.ofSeconds(10));
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome());
        assertEquals(who(port) + " refused to stop: POST /v1/shutdown answered 403, as it takes only the token in its "
                + "server.json, which it didn't take from here", r.reason());
    }

    /** A reply that doesn't prove the server: not taken for its answer, whatever its status. */
    @Test void aReplyThatDoesntProveTheServerIsntTakenForIt() throws Exception {
        int port = serve(Shutdown.DOESNT_PROVE_ITSELF);
        StopResult r = stop(Duration.ofSeconds(10));
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome());
        assertTrue(r.reason().startsWith(who(port) + " didn't prove itself on the stop request"), r.reason());
    }

    /** A stop request with no reply: not stopped, saying so, and the server left as it was. */
    @Test void aStopRequestWithNoReplyIsSaid() throws Exception {
        int port = serve(Shutdown.DROPS);
        StopResult r = stop(Duration.ofSeconds(10));
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertTrue(r.reason().startsWith(who(port) + " was asked to stop (POST /v1/shutdown) but didn't answer: "),
                r.reason());
        assertTrue(r.reason().endsWith("; try again"), r.reason());
        assertEquals(1, asked.size(), "asked once, never again");
        assertTrue(Files.exists(file()));
    }

    // ---- stopping when idle (#1449) ----

    @Test void nowIsAsStopWithoutIt() throws Exception {
        int port = serve(Shutdown.STOPS);
        StopResult r = stop(Duration.ofSeconds(10), SharedServer.Stop.now());
        assertEquals(new StopResult(Outcome.STOPPED, ProcessHandle.current().pid(), "stopped " + who(port), "0.4.5"), r);
        assertEquals(List.of(""), bodies);
    }

    /** A server that says it can: asked with the deadline, then waited for until it has gone. */
    @Test void whenIdleAsksAServerThatSaysItCanAndWaitsForIt() throws Exception {
        health = "{\"status\": \"ok\", \"context_sizes\": true, \"stop_when_idle\": true}";
        int port = serve(Shutdown.STOPS);
        var t0 = java.time.Instant.now();
        StopResult r = stop(Duration.ofSeconds(10), SharedServer.Stop.whenIdle(Duration.ofMinutes(5)));
        assertEquals(new StopResult(Outcome.STOPPED, ProcessHandle.current().pid(), "stopped " + who(port), "0.4.5"), r);
        assertEquals(1, bodies.size());
        var body = org.fornax4j.api.internal.Json.map(org.fornax4j.api.internal.Json.parse(bodies.getFirst()));
        assertEquals("idle", body.get("when"));
        var deadline = java.time.Instant.parse((String) body.get("deadline"));
        assertFalse(deadline.isBefore(t0.plus(Duration.ofMinutes(5))), deadline + " is 5 minutes on");
        assertTrue(deadline.isBefore(java.time.Instant.now().plus(Duration.ofMinutes(5)).plusSeconds(1)), deadline.toString());
    }

    /** A server from before it, which would stop at once: not asked, and said so with its version. */
    @Test void whenIdleDoesntStopAServerFromBeforeIt() throws Exception {
        health = "{\"status\": \"ok\", \"context_sizes\": true}";
        int port = serve(Shutdown.STOPS);
        long pid = ProcessHandle.current().pid();
        StopResult r = stop(Duration.ofSeconds(10), SharedServer.Stop.whenIdle(Duration.ofMinutes(5)));
        assertEquals(Outcome.CANNOT_STOP_WHEN_IDLE, r.outcome(), r.reason());
        assertEquals("0.4.5", r.version());
        assertEquals(pid, r.pid());
        assertTrue(r.reason().startsWith(who(port) + " (version 0.4.5) can't wait until it is idle"), r.reason());
        assertFalse(r.gone());
        assertEquals(List.of(), asked, "never asked to stop");
        assertTrue(Files.exists(file()), "and it runs on");
    }

    /** One that agreed, then took work again (DELETE /v1/shutdown, from another app): said, not waited out. */
    @Test void aStopCancelledMeanwhileIsSaid() throws Exception {
        health = "{\"status\": \"ok\", \"stop_when_idle\": true}";
        int port = serve(Shutdown.STAYS);
        long t0 = System.nanoTime();
        StopResult r = stop(Duration.ofSeconds(10), SharedServer.Stop.whenIdle(Duration.ofMinutes(5)));
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(who(port) + " agreed to stop when idle, but its stop was cancelled (DELETE /v1/shutdown), and it "
                + "runs on", r.reason());
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "said at once");
    }

    /**
     * An error from {@code /health} as it waits (its keys file unreadable for a moment: a 503, with an error's JSON) is
     * no answer, not a server that runs on without a stop: it is waited for as before, and stops.
     */
    @Test void anErrorFromHealthMeanwhileIsNoCancel() throws Exception {
        health = "{\"status\": \"ok\", \"stop_when_idle\": true}";
        healthOnceAsked = 503;
        int port = serve(Shutdown.STAYS);
        HttpServer self = stub;
        Thread.ofVirtual().start(() -> {   // it stops a moment later, as a server does once idle
            try {
                while (asked.isEmpty()) Thread.sleep(10);
                Thread.sleep(500);
                Files.deleteIfExists(file());
                self.stop(0);
            } catch (Exception e) { throw new IllegalStateException(e); }
        });
        StopResult r = stop(Duration.ofSeconds(10), SharedServer.Stop.whenIdle(Duration.ofMinutes(5)));
        assertEquals(new StopResult(Outcome.STOPPED, ProcessHandle.current().pid(), "stopped " + who(port), "0.4.5"), r);
    }

    /**
     * The wait for idle may last its deadline, an hour or more, and each look at {@code /health} is a line in the
     * server's log: it looks quickly at first, then at most every {@link SharedServerStop#IDLE_POLL_MAX}, not every
     * {@link SharedServer#POLL}.
     */
    @Test void aStopWhenIdleLooksLessOftenAsItWaits() throws Exception {
        health = "{\"status\": \"ok\", \"stop_when_idle\": true, \"stopping\": {\"when\": \"idle\"}}";
        int port = serve(Shutdown.STAYS);
        HttpServer self = stub;
        Thread.ofVirtual().start(() -> {   // idle 4 s on: it stops
            try {
                while (asked.isEmpty()) Thread.sleep(10);
                Thread.sleep(4000);
                Files.deleteIfExists(file());
                self.stop(0);
            } catch (Exception e) { throw new IllegalStateException(e); }
        });
        StopResult r = stop(Duration.ofSeconds(10), SharedServer.Stop.whenIdle(Duration.ofMinutes(5)));
        assertEquals(new StopResult(Outcome.STOPPED, ProcessHandle.current().pid(), "stopped " + who(port), "0.4.5"), r);
        // 0.1, 0.2, 0.4, 0.8, 1.6, 2 s ...: some 6 looks in 4 s, where every 100 ms would be 40
        assertTrue(healthAfter.get() <= 9, healthAfter.get() + " looks at /health in 4 s");
    }

    @Test void theIdlePollDoublesUpToItsMost() {
        assertEquals(Duration.ofMillis(200), SharedServerStop.nextIdlePoll(SharedServer.POLL));
        Duration d = SharedServer.POLL;
        for (int i = 0; i < 20; i++) d = SharedServerStop.nextIdlePoll(d);
        assertEquals(SharedServerStop.IDLE_POLL_MAX, d);
        assertEquals(Duration.ofSeconds(2), SharedServerStop.IDLE_POLL_MAX);
    }

    @Test void whenIdleTakesADeadlineAfterNow() {
        assertThrows(NullPointerException.class, () -> SharedServer.Stop.whenIdle(null));
        assertThrows(IllegalArgumentException.class, () -> SharedServer.Stop.whenIdle(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> SharedServer.Stop.whenIdle(Duration.ofSeconds(-1)));
        assertNull(SharedServer.Stop.now().deadline());
        assertEquals(Duration.ofMinutes(5), SharedServer.Stop.whenIdle(Duration.ofMinutes(5)).deadline());
    }

    java.nio.channels.FileChannel holdLock() throws IOException {
        var ch = java.nio.channels.FileChannel.open(ServerLock.file(data()), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
        ch.lock();
        return ch;
    }

    /** One still starting, holding the lock with no server.json: not stopped, said as starting, and nothing sent. */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerStillStartingIsntStopped() throws Exception {
        StopResult r;
        try (var lock = holdLock()) {
            r = stop(Duration.ofMillis(300));
        }
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(0, r.pid());
        assertTrue(r.reason().startsWith("a Fornax4j server is starting for " + data().toAbsolutePath()), r.reason());
    }

    /**
     * One its server.json names, alive and holding the lock, that never proves itself: not stopped, named in the words
     * only (pid 0, as StopResult#pid has it), nothing sent, and its server.json left as it was.
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerTooBusyToProveItselfIsntStopped() throws Exception {
        int port;
        try (var free = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        ServerDiscoveryTest.ownerOnly(file(), ServerDiscoveryTest.file("http://127.0.0.1:" + port, port,
                ProcessHandle.current().pid(), ""));
        StopResult r;
        try (var lock = holdLock()) {
            r = stop(Duration.ofMillis(300));
        }
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(0, r.pid());
        assertTrue(r.reason().startsWith(who(port) + " is running for " + data().toAbsolutePath()
                + " but didn't prove itself within 1 s"), r.reason());
        assertTrue(asked.isEmpty());
        assertTrue(Files.exists(file()), "left as it was");
    }
}
