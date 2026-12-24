package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Fornax#shared()} across a restart of the shared server (#1214), with no real server: stand-ins for each run of
 * it ({@link Stub}), each with its own token (and port, unless it is the same one restarted with a new token), and a
 * join that counts itself and gives the run that is up now. The rule each test holds: a request is sent again, once,
 * to the server joined again, only when its failure proves that no server acted on it (a 401, a connection never
 * made); one lost once sent never is, and joins nothing.
 */
class SharedRejoinTest {
    @TempDir Path tmp;

    /** The stand-ins started, stopped after each test. */
    private final List<Stub> stubs = new CopyOnWriteArrayList<>();
    /** The run of the shared server a join finds now. */
    private volatile Stub current;
    /** The joins made, the first included. */
    private final AtomicInteger joins = new AtomicInteger();
    /** The servers {@code onRejoin} was told of, in order. */
    private final List<RunningServer> told = new CopyOnWriteArrayList<>();
    /** A join: counted, and the current run's server. */
    private final Supplier<RunningServer> join = () -> {
        joins.incrementAndGet();
        return current.running();
    };

    /**
     * What the shared server's discovery file names now, as a follow-up that got no reply reads it: the run a join
     * finds now ({@link #current}), as a server writes its file once it answers and deletes it as it stops; none when
     * none is up.
     */
    private final Supplier<Optional<RunningServer>> listed = () -> Optional.ofNullable(current).map(Stub::running);

    /** The servers a join started, there being none running: the launcher's runs. */
    private final AtomicInteger launches = new AtomicInteger();
    /** Whether a launcher run fails, as one that can't start a server does. */
    private volatile boolean launchFails;
    /**
     * A join that may start the server, as {@link SharedServer.Options.Builder#start} allows by default: with none
     * running ({@link #current} null), it runs the launcher (counted), which starts a new run, unless it fails.
     */
    private final Supplier<RunningServer> launching = () -> {
        joins.incrementAndGet();
        if (current == null) {
            launches.incrementAndGet();
            if (launchFails) throw new SharedServerException("the launcher couldn't start a server");
            try { current = stub("tok-launched"); }
            catch (IOException e) { throw new IllegalStateException(e); }
        }
        return current.running();
    };

    @AfterEach void stop() { stubs.forEach(Stub::close); }

    /** A pid no process has: a child that has exited, its pid not yet given again. */
    static final long DEAD_PID = deadPid();

    private static long deadPid() {
        try {
            var p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            p.waitFor();
            return p.pid();
        } catch (IOException | InterruptedException e) { throw new IllegalStateException(e); }
    }

    Stub stub(String token) throws IOException {
        Stub s = new Stub(token);
        stubs.add(s);
        return s;
    }

    /** A Fornax on the stand-in run {@code first}, as {@link Fornax#shared} makes one, joined by {@link #join}. */
    Fornax shared(Stub first) {
        current = first;
        return Fornax.shared(join, listed, told::add);
    }

    /** A join that never starts the server ({@code start(false)}): with none running, it fails, as connect does. */
    private final Supplier<RunningServer> finding = () -> {
        joins.incrementAndGet();
        if (current == null) throw new SharedServerException.NotRunning("the stand-ins' data directory");
        return current.running();
    };

    /**
     * A Fornax on {@code first}, as {@link Fornax#shared} makes one with starting allowed: joined by
     * {@link #launching}, a server found stopped started by a join, and by {@link #finding} where a join must never
     * start one.
     */
    Fornax sharedMayStart(Stub first) {
        current = first;
        return Fornax.shared(launching, finding, listed, told::add);
    }

    /**
     * {@code s} stopped, as a server that exits, and a moment for the client's pool to drop the connections it kept to
     * it: a restart takes seconds, not microseconds.
     */
    static void die(Stub s) throws InterruptedException {
        s.close();
        Thread.sleep(100);
    }

    // ---- what is sent again, once ----

    @Test void a401AfterARestartRejoinsAndResendsOnce() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            assertEquals(1, fornax.models().size());
            a.token = "tok-b";   // restarted on its port, with a new token
            assertEquals("m", fornax.models().getFirst().id());
            assertEquals(2, joins.get(), "one join for the 401");
            assertEquals(List.of("GET /v1/models tok-a", "GET /v1/models tok-a", "GET /v1/models tok-b"), a.requests);
            assertEquals(1, told.size());
        }
    }

    @Test void aRefusedConnectionRejoinsAndResendsOnce() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            fornax.models();
            die(a);
            Stub b = current = stub("tok-b");   // restarted on another port
            assertEquals(ModelInfo.State.LOADED, fornax.load("m").state());
            assertEquals(2, joins.get());
            assertEquals(List.of("POST /v1/models/m/load tok-b"), b.requests, "sent once, to the server joined");
        }
    }

    /**
     * A server joined again, on another port with another token, is talked to directly too (#1235): neither the
     * request sent once more nor a streamed one after it asks the JVM's proxy selector. The selector is set before the
     * client is made, so that a client which took the JVM's own would be caught.
     */
    @Test void aRejoinedServerNeverAsksTheProxySelector() throws Exception {
        var selector = new SharedServerTest.RecordingSelector();
        var before = ProxySelector.getDefault();
        try {
            ProxySelector.setDefault(selector);
            Stub a = stub("tok-a");
            try (Fornax fornax = shared(a)) {
                fornax.models();
                die(a);
                Stub b = current = stub("tok-b");
                fornax.models();
                assertEquals("Hello",
                        fornax.chat("m").chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS).text());
                assertEquals(2, joins.get());
                assertTrue(b.requests.contains("POST /v1/chat/completions tok-b"), b.requests.toString());
                for (Stub s : List.of(a, b))
                    assertFalse(selector.askedAbout(URI.create(s.url()).getPort()), selector.asked.toString());
            }
        } finally {
            ProxySelector.setDefault(before);
        }
    }

    /** The second sending's failure is the request's: no third, and no loop. */
    @Test void aSecond401AfterTheResendIsTheError() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            fornax.models();
            a.token = "tok-b";
            a.joinsGive = "tok-c";   // the join hands a token this server doesn't take
            var e = assertThrows(ServerRefusedException.class, fornax::models);
            assertEquals(401, e.status());
            assertEquals(2, joins.get());
            assertEquals(List.of("GET /v1/models tok-a", "GET /v1/models tok-a", "GET /v1/models tok-c"), a.requests);
            assertThrows(ServerRefusedException.class, fornax::models);
            assertEquals(3, joins.get(), "the next request joins again, once");
            assertEquals(5, a.requests.size());
        }
    }

    /**
     * A streamed request (sent off the calling thread) is sent again as a plain one is: the join on a thread of its
     * own.
     */
    @Test void anAsyncRequestIsResentAsAPlainOneIs() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Chat chat = fornax.chat("m");
            a.token = "tok-b";
            assertEquals("Hello", chat.chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS).text());
            assertEquals(2, joins.get());
            assertEquals(List.of("POST /v1/chat/completions tok-a", "POST /v1/chat/completions tok-b"),
                    a.requests.subList(1, a.requests.size()));
        }
    }

    // ---- what is never sent again ----

    /** A load lost once sent may have run: not sent again, nothing joined; the next request joins. */
    @Test void aLoadLostMidCallIsNotResentAndTheNextRequestRejoins() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            fornax.models();
            a.dieOnLoad = true;
            Stub b = stub("tok-b");
            current = b;
            var e = assertThrows(ServerUnreachableException.class, () -> fornax.load("m"));
            assertFalse(e.neverConnected());
            assertTrue(e.getMessage().startsWith("lost the connection to " + a.url() + "/v1"), e.getMessage());
            assertEquals(1, joins.get(), "nothing joined for a request lost once sent");
            assertEquals(List.of(), b.requests, "and nothing sent again");
            Thread.sleep(100);
            assertEquals(1, fornax.models().size());
            assertEquals(2, joins.get(), "the next request finds the server gone, and joins it again");
            assertEquals(List.of("GET /v1/models tok-b"), b.requests);
        }
    }

    /** A reply that stops coming (read timeout), or never begins (request timeout), is lost: never sent again. */
    @Test void aTimeoutIsNotResent() throws Exception {
        Stub a = stub("tok-a");
        current = a;
        var timeouts = new FornaxConfig.Timeouts(Duration.ofSeconds(5), Duration.ofMillis(800), Duration.ofMillis(300));
        var remote = new RemoteServer(URI.create(a.url()), Secret.of("tok-a"), timeouts,
                RemoteServer.MAX_EVENT_BYTES, new RemoteServer.Rejoin(a.running(), join, told::add));
        try {
            a.stallModels = true;   // the headers, then nothing
            var read = assertThrows(ServerUnreachableException.class, remote::models);
            assertFalse(read.neverConnected());
            assertTrue(read.getMessage().contains("nothing from it for"), read.getMessage());
            a.stallModels = false;
            a.slowModels = true;    // no headers in time
            var request = assertThrows(ServerUnreachableException.class, remote::models);
            assertFalse(request.neverConnected());
            assertTrue(request.getMessage().contains("no reply within"), request.getMessage());
            assertEquals(0, joins.get());
            assertEquals(2, a.requests.size(), "each sent once");
        } finally {
            remote.close();
        }
    }

    /** A streamed chat the server dies in fails as lost, and joins nothing; the next request joins. */
    @Test void aStreamInFlightWhenTheServerDiesFails() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Chat chat = fornax.chat("m");
            a.dieMidStream = true;
            Stub b = stub("tok-b");
            current = b;
            var e = assertThrows(ExecutionException.class,
                    () -> chat.chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertFalse(lost.neverConnected());
            assertEquals(1, joins.get());
            assertEquals(List.of(), b.requests);
            Thread.sleep(100);
            assertEquals("Hello", chat.chat(List.of(Message.user("hi"))).text(), "the handle goes on, on the new one");
            assertEquals(2, joins.get());
        }
    }

    // ---- one join ----

    /** Requests that find the server gone at once: one join, which those that come while it runs wait for. */
    @Test void concurrentFailuresMakeOneJoin() throws Exception {
        Stub a = stub("tok-a");
        current = a;
        AtomicInteger inJoin = new AtomicInteger(), most = new AtomicInteger();
        try (Fornax fornax = Fornax.shared(() -> {
            most.accumulateAndGet(inJoin.incrementAndGet(), Math::max);
            try { if (joins.get() > 0) Thread.sleep(300); }   // a join takes its time: the others come meanwhile
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            finally { inJoin.decrementAndGet(); }
            return join.get();
        }, listed, told::add)) {
            fornax.models();
            die(a);
            Stub b = current = stub("tok-b");
            int n = 8;
            var start = new CountDownLatch(1);
            List<CompletableFuture<List<ModelInfo>>> calls = new ArrayList<>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < n; i++)
                    calls.add(CompletableFuture.supplyAsync(() -> {
                        try { start.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                        return fornax.models();
                    }, pool));
                start.countDown();
                for (var c : calls) assertEquals(1, c.get(10, TimeUnit.SECONDS).size());
            }
            assertEquals(2, joins.get(), "one join for " + n + " failures at once");
            assertEquals(1, most.get(), "never two at once");
            assertEquals(n, b.count("GET /v1/models tok-b"), "each sent once more");
            assertEquals(1, told.size());
        }
    }

    /** A request that read the endpoint before a join takes the one joined, joining nothing itself. */
    @Test void aRequestThatUsedAnOldEndpointTakesTheNewOneWithoutJoining() throws Exception {
        Stub a = stub("tok-a");
        current = a;
        var remote = new RemoteServer(URI.create(a.url()), Secret.of("tok-a"), FornaxConfig.Timeouts.DEFAULT,
                RemoteServer.MAX_EVENT_BYTES, new RemoteServer.Rejoin(a.running(), join, told::add));
        try {
            RemoteServer.Endpoint old = remote.endpoint();
            die(a);
            Stub b = current = stub("tok-b");
            remote.models();   // joins b
            assertEquals(1, joins.get());
            RemoteServer.Endpoint now = remote.endpoint();
            assertNotSame(old, now);
            assertSame(now, remote.refresh(old), "the newer one, as it is");
            assertEquals(1, joins.get(), "no join for it");
            assertEquals(URI.create(b.url() + "/v1"), now.base());
        } finally {
            remote.close();
        }
    }

    // ---- close ----

    @Test void afterCloseNothingJoins() throws Exception {
        Stub a = stub("tok-a");
        Fornax fornax = shared(a);
        fornax.models();
        fornax.close();
        die(a);
        current = stub("tok-b");
        var e = assertThrows(IllegalStateException.class, fornax::models);
        assertEquals("this Fornax is closed", e.getMessage());
        assertEquals(1, joins.get());
    }

    /** A join under way when the Fornax is closed: what it found isn't taken, nothing is sent, and no one is told. */
    @Test void aJoinThatEndsAfterTheCloseIsNotTaken() throws Exception {
        Stub a = stub("tok-a");
        var joining = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        current = a;
        Fornax fornax = Fornax.shared(() -> {
            if (joins.incrementAndGet() > 1) {
                joining.countDown();
                try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            return current.running();
        }, listed, told::add);
        fornax.models();
        die(a);
        Stub b = current = stub("tok-b");
        var call = CompletableFuture.supplyAsync(fornax::models, Executors.newVirtualThreadPerTaskExecutor());
        assertTrue(joining.await(10, TimeUnit.SECONDS));
        fornax.close();
        release.countDown();
        var e = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
        assertEquals("this Fornax is closed", assertInstanceOf(IllegalStateException.class, e.getCause()).getMessage());
        assertEquals(List.of(), b.requests);
        assertEquals(List.of(), told);
    }

    /**
     * An async request cancelled while its join runs is sent nowhere once the join ends, and stays cancelled: the
     * server joined is still taken, for the next request.
     */
    @Test void anAsyncRequestCancelledDuringItsJoinIsNotSentAgain() throws Exception {
        Stub a = stub("tok-a");
        var joining = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        current = a;
        try (Fornax fornax = Fornax.shared(() -> {
            if (joins.incrementAndGet() > 1) {
                joining.countDown();
                try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            return current.running();
        }, listed, told::add)) {
            Chat chat = fornax.chat("m");
            die(a);
            Stub b = current = stub("tok-b");
            var reply = chat.chatAsync(List.of(Message.user("hi")));
            assertTrue(joining.await(10, TimeUnit.SECONDS));
            assertTrue(reply.cancel(true));
            release.countDown();
            Thread.sleep(300);
            assertTrue(reply.isCancelled());
            assertEquals(List.of(), b.requests, "nothing sent once it was cancelled");
            assertEquals("Hello", chat.chat(List.of(Message.user("hi"))).text(), "the join is taken");
            assertEquals(2, joins.get());
        }
    }

    /** What the caller's thread asked for goes with the request sent once more, from the join's thread. */
    @Test void anAsyncResendCarriesThePriorityAskedForOnTheCallersThread() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Chat chat = fornax.chat("m");
            a.token = "tok-b";
            var reply = Priority.where(Priority.BACKGROUND, () -> chat.chatAsync(List.of(Message.user("hi"))));
            assertEquals("Hello", reply.get(10, TimeUnit.SECONDS).text());
            assertEquals(List.of("background", "background"), a.priorities.subList(1, a.priorities.size()));
        }
    }

    /**
     * A sized load checked against one server is sent to that one: a join by another request between the check and
     * the sending (a server from before sizes, here) has the load checked again there, rather than sent to it unchecked.
     */
    @Test void aSizedLoadIsSentToTheServerItWasCheckedAgainst() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            var arrived = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            a.healthRelease = release;
            a.healthArrived = arrived;
            var load = CompletableFuture.supplyAsync(() -> fornax.load("m", 4096),
                    Executors.newVirtualThreadPerTaskExecutor());
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            a.token = "tok-x";   // restarted on its port: what it says of sizes is still on its way
            Stub b = current = stub("tok-b");
            b.contextSizes = false;
            fornax.models();     // another request finds it gone, and joins b
            release.countDown();
            var e = assertThrows(ExecutionException.class, () -> load.get(10, TimeUnit.SECONDS));
            assertInstanceOf(UnsupportedByServerException.class, e.getCause());
            assertEquals(0, b.count("POST /v1/models/m/load tok-b"), b.requests.toString());
        }
    }

    // ---- what goes on across a restart ----

    @Test void onRejoinIsToldOncePerRejoin() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            fornax.models();
            assertEquals(List.of(), told, "never of the first join");
            die(a);
            Stub b = current = stub("tok-b");
            fornax.models();
            fornax.models();
            die(b);
            Stub c = current = stub("tok-c");
            fornax.models();
            assertEquals(List.of(b.port(), c.port()), told.stream().map(RunningServer::port).toList());
        }
    }

    /** A listener that throws is the app's: the request goes on. */
    @Test void aListenerThatThrowsLeavesTheRequestToGoOn() throws Exception {
        Stub a = stub("tok-a");
        current = a;
        try (Fornax fornax = Fornax.shared(join, listed, s -> { throw new IllegalStateException("the app's"); })) {
            fornax.models();
            a.token = "tok-b";
            assertEquals(1, fornax.models().size());
        }
    }

    @Test void aModelHandleOpenedBeforeTheRestartWorksAfterIt() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Chat chat = fornax.chat("m");
            die(a);
            Stub b = current = stub("tok-b");
            assertEquals("Hello", chat.chat(List.of(Message.user("hi"))).text());
            assertEquals(List.of("POST /v1/chat/completions tok-b"), b.requests);
        }
    }

    /** What /health says is asked again of the server joined: it may take other things. */
    @Test void healthIsAskedOfTheServerJoined() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            assertEquals(Duration.ofMinutes(15), fornax.idleTimeout("m").orElseThrow());
            die(a);
            Stub b = current = stub("tok-b");
            b.idleMinutes = 30;
            fornax.models();
            assertEquals(Duration.ofMinutes(30), fornax.idleTimeout("m").orElseThrow());
            assertTrue(b.requests.contains("GET /health tok-b"), b.requests.toString());
        }
    }

    /**
     * A sized load sent once more goes only to a server joined that says it takes sizes: one that doesn't would drop
     * the size and load the model at its own, so it is refused there, as it is on a first sending, with no load sent.
     */
    @Test void aSizedLoadSentAgainIsCheckedAgainstTheServerJoined() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            assertTrue(fornax.takesContextSizes("m"));
            a.token = "tok-b";   // restarted on its port, as a server from before sizes
            a.contextSizes = false;
            assertThrows(UnsupportedByServerException.class, () -> fornax.load("m", 4096));
            assertEquals(0, a.count("POST /v1/models/m/load tok-b"), a.requests.toString());
        }
    }

    /**
     * A sized load whose server restarted, and whose new server's {@code /health} the check must ask too: one join and
     * one sending more between them, whether the check's {@code /health} or the load itself found the old server gone.
     */
    @Test void aSizedLoadAfterARestartMakesOneJoinAndOneResend() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            assertTrue(fornax.takesContextSizes("m"));   // a's answer kept: the load itself finds a gone
            a.token = "tok-b";
            assertEquals(ModelInfo.State.LOADED, fornax.load("m", 4096).state());
            assertEquals(2, joins.get(), "one join");
            assertEquals(List.of("GET /health tok-a", "POST /v1/models/m/load tok-a", "GET /health tok-b",
                    "POST /v1/models/m/load tok-b"), a.requests);
        }
    }

    /** As above, the check's own {@code /health} the first to find the server gone: it joins nothing of its own. */
    @Test void aSizedLoadWhoseCheckFindsTheRestartMakesOneJoinAndOneResend() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.token = "tok-b";
            assertEquals(ModelInfo.State.LOADED, fornax.load("m", 4096).state());
            assertEquals(2, joins.get(), "one join");
            assertEquals(List.of("GET /health tok-a", "GET /health tok-b", "POST /v1/models/m/load tok-b"),
                    a.requests);
            die(a);
            Stub b = current = stub("tok-c");   // the load never connects: one join, and b's /health asked once
            assertEquals(ModelInfo.State.LOADED, fornax.load("m", 4096).state());
            assertEquals(3, joins.get());
            assertEquals(List.of("GET /health tok-c", "POST /v1/models/m/load tok-c"), b.requests);
        }
    }

    /**
     * Each server's {@code /health} is asked of it once, and kept with it: an answer on its way from the server before
     * a join applies only to that server, never to the one joined since.
     */
    @Test void eachServerAsksItsOwnHealthOnce() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            var arrived = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            a.healthArrived = arrived;
            a.healthRelease = release;
            var asked = CompletableFuture.supplyAsync(() -> fornax.takesContextSizes("m"),
                    Executors.newVirtualThreadPerTaskExecutor());
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            a.token = "tok-x";
            Stub b = current = stub("tok-b");
            b.contextSizes = false;
            b.idleMinutes = 30;
            fornax.models();     // joins b while a's answer is on its way
            release.countDown();
            assertTrue(asked.get(10, TimeUnit.SECONDS), "a's answer, for a");
            assertFalse(fornax.takesContextSizes("m"), "b's own");
            assertTrue(fornax.reportsIdleTimeout("m"));
            assertEquals(Duration.ofMinutes(30), fornax.idleTimeout("m").orElseThrow());
            assertThrows(UnsupportedByServerException.class, () -> fornax.load("m", 4096));
            assertEquals(1, a.count("GET /health tok-a"));
            assertEquals(1, b.count("GET /health tok-b"), b.requests.toString());
            assertEquals(0, b.count("POST /v1/models/m/load tok-b"));
        }
    }

    /** A handle opened on a server: after a join to an upgrade with a trait more, that trait is allowed. */
    @Test void aHandleTakesTheTraitsOfTheServerJoined() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Model m = fornax.open("m");
            assertFalse(m.is(Embedder.class));
            die(a);
            Stub b = current = stub("tok-b");
            b.capabilities = "\"chat\", \"embedding\"";
            fornax.models();   // joins b
            assertTrue(m.is(Embedder.class), "b's traits");
            assertSame(m, m.as(Embedder.class));
            assertEquals(Set.of(Capability.CHAT, Capability.EMBEDDING), m.capabilities());
            assertEquals(1, b.count("GET /v1/models/m tok-b"), "asked again once for the join");
        }
    }

    /** And the reverse: a trait the server joined lacks is refused by its traits, not the old server's. */
    @Test void aHandleIsRefusedWhatTheServerJoinedLacks() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"chat\", \"embedding\"";
        try (Fornax fornax = shared(a)) {
            Embedder e = fornax.embedder("m");
            die(a);
            Stub b = current = stub("tok-b");
            fornax.models();   // joins b, which has no embedding
            var refused = assertThrows(UnsupportedCapabilityException.class, () -> e.embed(List.of("hi")));
            assertFalse(refused.getMessage().contains("tok-"), refused.getMessage());
            assertEquals(List.of("GET /v1/models tok-b", "GET /v1/models/m tok-b"), b.requests, "nothing sent");
            assertEquals(Set.of(Capability.CHAT), ((Model) e).capabilities());
        }
    }

    /**
     * A handle whose model the server joined doesn't have: its traits, asked again there, are that server's 404, as
     * opening it there would be, and its call is never sent.
     */
    @Test void aHandleWhoseModelTheServerJoinedLacksIsUnknownThere() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Chat chat = fornax.chat("m");
            die(a);
            Stub b = current = stub("tok-b");
            b.hasModel = false;
            fornax.models();   // joins b
            assertThrows(UnknownModelException.class, () -> ((Model) chat).is(Chat.class));
            assertThrows(UnknownModelException.class, () -> chat.chat(List.of(Message.user("hi"))));
            assertEquals(0, b.count("POST /v1/chat/completions tok-b"), b.requests.toString());
            assertEquals(2, joins.get(), "one join");
        }
    }

    /** A question of {@code /health} alone that finds the server restarted joins once, and asks the one joined once. */
    @Test void aHealthQuestionThatFindsTheRestartJoinsOnceAndAsksAgain() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.token = "tok-b";
            assertTrue(fornax.takesContextSizes("m"));
            assertTrue(fornax.reportsIdleTimeout("m"));
            assertEquals(2, joins.get(), "one join");
            assertEquals(List.of("GET /health tok-a", "GET /health tok-b"), a.requests);
        }
    }

    /** A download the server joined goes on with is followed there to its end. */
    @Test void downloadPollingContinuesAcrossARestart() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = current = stub("tok-b");   // up before a stops
            b.downloadingPolls.set(1);   // another client's download of it there, done after a poll
            die(a);
            ModelInfo done = d.result().get(20, TimeUnit.SECONDS);
            assertEquals(ModelInfo.State.NOT_LOADED, done.state());
            assertEquals(2, joins.get());
            assertTrue(b.count("GET /v1/models/m tok-b") >= 2, b.requests.toString());
            assertEquals(0, b.count("POST /v1/models/m/download tok-b"), "the download isn't started again");
        }
    }

    /** One the server joined hasn't, nor the model whole on disk, stopped with the server: never taken for done. */
    @Test void aDownloadTheRestartStoppedFails() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = current = stub("tok-b");   // up before a stops
            b.onDisk = false;
            die(a);
            var e = assertThrows(ExecutionException.class, () -> d.result().get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it downloaded m"), lost.getMessage());
            assertEquals(b.url() + "/v1", lost.server());
        }
    }

    /**
     * A server without keys, restarted on its port before a poll, takes the old token: its listing of a download it
     * never had is no proof that the download is done, so it is lost unless the server, joined, has the model whole.
     */
    @Test void aDownloadRestartedOnAKeylessServersPortFailsAsRestarted() throws Exception {
        Stub a = stub("tok-a");
        a.keyless = true;
        a.downloadingPolls.set(1);
        a.onDisk = false;
        try (Fornax fornax = shared(a)) {
            Download d = fornax.download("m");
            a.token = "tok-b";   // restarted on its port before the first poll: no download, the model not on disk
            a.downloadingPolls.set(0);
            var e = assertThrows(ExecutionException.class, () -> d.result().get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it downloaded m"), lost.getMessage());
            assertEquals(2, joins.get(), "the server on its port joined, to ask it as it is");
            assertEquals(1, a.count("GET /v1/models/m tok-b"), a.requests.toString());
        }
    }

    /** Nor is a video job's 404 from a keyless server restarted on its port taken for the job deleted: it was lost. */
    @Test void aVideoJobRestartedOnAKeylessServersPortFailsAsRestarted() throws Exception {
        Stub a = stub("tok-a");
        a.keyless = true;
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            a.token = "tok-b";   // restarted on its port, without the job
            a.posted = false;
            var e = assertThrows(ExecutionException.class, () -> clip.get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(0, a.count("DELETE /v1/videos/video_1 tok-a"), "nothing sent for a job it never had");
        }
    }

    /** A keyless server that is still the one joined proves it on each poll, so its work goes on to the end. */
    @Test void aKeylessServersDownloadIsFollowedToItsEnd() throws Exception {
        Stub a = stub("tok-a");
        a.keyless = true;
        a.downloadingPolls.set(3);
        try (Fornax fornax = shared(a)) {
            assertEquals(ModelInfo.State.NOT_LOADED, fornax.download("m").result().get(20, TimeUnit.SECONDS).state());
            assertEquals(1, joins.get(), "no join");
        }
    }

    /** One the server joined doesn't know at all (a 404) stopped with the server too: it's not said to be cancelled. */
    @Test void aDownloadOfAModelTheServerJoinedLacksFailsAsRestarted() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = current = stub("tok-b");   // up before a stops
            b.hasModel = false;
            die(a);
            var e = assertThrows(ExecutionException.class, () -> d.result().get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it downloaded m"), lost.getMessage());
            assertEquals(b.url() + "/v1", lost.server());
        }
    }

    /** One the server joined has no download of, but has whole on disk: done there. */
    @Test void aDownloadWholeOnTheServerJoinedIsDone() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = current = stub("tok-b");   // up before a stops
            die(a);
            ModelInfo done = d.result().get(20, TimeUnit.SECONDS);
            assertEquals(100, done.diskBytes());
            assertEquals(2, joins.get());
            assertEquals(0, b.count("POST /v1/models/m/download tok-b"));
        }
    }

    // ---- follow-ups go to the server that holds the work ----

    /** A download posted again after a 401 is the new server's: followed there, to its end. */
    @Test void aDownloadPostedAgainAfterA401IsFollowedOnTheNewServer() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            fornax.models();
            die(a);
            Stub b = current = stub("tok-b");
            b.downloadingPolls.set(2);
            ModelInfo done = fornax.download("m").result().get(20, TimeUnit.SECONDS);
            assertEquals(ModelInfo.State.NOT_LOADED, done.state());
            assertEquals(2, joins.get(), "one join, for the POST");
            assertEquals(1, b.count("POST /v1/models/m/download tok-b"));
            assertTrue(b.count("GET /v1/models/m tok-b") >= 2, b.requests.toString());
        }
    }

    /** A restart between polls, once the download is under way: adopted on the server joined, and done there. */
    @Test void aDownloadUnderWayIsAdoptedByTheServerJoined() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            var progressed = new CountDownLatch(2);   // the POST's, then a poll's
            Download d = fornax.download("m", p -> progressed.countDown());
            assertTrue(progressed.await(10, TimeUnit.SECONDS));
            Stub b = current = stub("tok-b");   // up before a stops
            b.downloadingPolls.set(2);
            die(a);
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(20, TimeUnit.SECONDS).state());
            assertEquals(2, joins.get());
            assertEquals(0, b.count("POST /v1/models/m/download tok-b"));
        }
    }

    /** A poll in flight when the server dies: asked again, then adopted on the server joined. */
    @Test void aPollInFlightWhenTheServerDiesIsAskedAgainThenAdopted() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Stub b = stub("tok-b");
            b.downloadingPolls.set(1);
            Download d = fornax.download("m");
            current = b;
            a.dieOnModelPoll = true;
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(30, TimeUnit.SECONDS).state());
            assertEquals(2, joins.get(), "one join");
        }
    }

    /** Another request has joined the new server already: the follower adopts there, joining nothing more. */
    @Test void aDownloadIsAdoptedWithNoJoinOfItsOwnWhenAnotherRequestJoined() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            die(a);
            Stub b = current = stub("tok-b");
            b.downloadingPolls.set(1);
            fornax.models();   // joins b
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(20, TimeUnit.SECONDS).state());
            assertEquals(2, joins.get(), "the follower joined nothing");
        }
    }

    /**
     * A download cancelled once its server restarted: cancelled, and nothing more: no join, no DELETE to the new
     * server (which never had it), and nothing thrown, the result being cancelled already.
     */
    @Test void aDownloadCancelledAfterARestartJoinsNothingAndThrowsNothing() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            die(a);
            Stub b = current = stub("tok-b");
            assertDoesNotThrow(d::cancel);
            assertThrows(CancellationException.class, () -> d.result().get(5, TimeUnit.SECONDS));
            Thread.sleep(700);   // past a poll's wait: the follower asks no more
            assertEquals(1, joins.get(), "no join");
            assertEquals(List.of(), b.requests, "nothing sent to the new server");
        }
    }

    /**
     * A 404 from the server that holds the download, while another request joins another: the download was stopped
     * there (by another client), so it is cancelled, not lost to a restart.
     */
    @Test void aHomeDownloads404WhileAnotherRequestRejoinsIsCancelled() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = stub("tok-b");
            a.beforeModelReply = () -> {   // as the poll comes in: another request finds a gone, and joins b
                a.hasModel = false;
                a.refuseList = true;
                current = b;
                fornax.models();
            };
            assertThrows(CancellationException.class, () -> d.result().get(20, TimeUnit.SECONDS));
            assertEquals(2, joins.get());
        }
    }

    /** Two restarts in a row: adopted on each server joined in turn. */
    @Test void aDownloadIsAdoptedAcrossTwoRestarts() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = current = stub("tok-b");   // up before a stops
            b.downloadingPolls.set(1000);
            die(a);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (b.count("GET /v1/models/m tok-b") < 2 && System.nanoTime() < deadline) Thread.sleep(20);
            Stub c = current = stub("tok-c");   // up before b stops
            c.downloadingPolls.set(1);
            die(b);
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(20, TimeUnit.SECONDS).state());
            assertEquals(3, joins.get());
        }
    }

    /** A video posted again after a 401 is the new server's job: followed there, its clip fetched there. */
    @Test void aVideoPostedAgainAfterA401IsFollowedOnTheNewServer() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            VideoMaker maker = fornax.videoMaker("m");
            die(a);
            Stub b = current = stub("tok-b");
            b.capabilities = "\"video\"";
            b.inProgressPolls.set(1);
            Video v = maker.videoAsync(VideoRequest.of("a kiln"), p -> {}).get(20, TimeUnit.SECONDS);
            assertEquals(64, v.width());
            assertEquals(2, joins.get());
            assertEquals(1, b.count("GET /v1/videos/video_1/content tok-b"));
        }
    }

    /** A video job the restart took with it fails as lost, not cancelled, and joins nothing. */
    @Test void aVideoJobTheRestartStoppedFailsAsRestarted() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            die(a);
            Stub b = current = stub("tok-b");
            b.capabilities = "\"video\"";
            var e = assertThrows(ExecutionException.class, () -> clip.get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(a.url() + "/v1", lost.server(), "the server that had it");
            assertEquals(1, joins.get(), "no join");
            assertEquals(List.of(), b.requests);
        }
    }

    /** Nor one completed whose clip the server lost to a restart before it was fetched. */
    @Test void aVideoJobWhoseClipTheRestartTookFailsAsRestarted() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.restartOnCompleted = true;
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            var e = assertThrows(ExecutionException.class, () -> clip.get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(1, joins.get(), "no join");
            assertEquals(0, a.count("GET /v1/videos/video_1/content tok-b"), "the new run isn't asked");
        }
    }

    /** A restart once the clip is fetched, before its DELETE: the clip is the caller's, and nothing joins. */
    @Test void aRestartBetweenTheClipAndItsDeleteLeavesTheClip() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.inProgressPolls.set(0);
        a.restartOnContent = true;
        try (Fornax fornax = shared(a)) {
            Video v = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {}).get(20, TimeUnit.SECONDS);
            assertEquals(64, v.width());
            Thread.sleep(300);   // the DELETE's time
            assertEquals(1, joins.get(), "no join");
            assertEquals(0, a.count("DELETE /v1/videos/video_1 tok-b"), a.requests.toString());
        }
    }

    /** A video cancelled once its server restarted: no join, and no DELETE to the new server. */
    @Test void aVideoCancelledAfterARestartJoinsNothing() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            die(a);
            Stub b = current = stub("tok-b");
            assertTrue(clip.cancel(true));
            Thread.sleep(500);
            assertEquals(1, joins.get(), "no join");
            assertEquals(List.of(), b.requests);
        }
    }

    /** close() after a restart another request found: no DELETE to the new server, which never had the job. */
    @Test void closeAfterARestartSendsNoDeleteToTheNewServer() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        Fornax fornax = shared(a);
        fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
        die(a);
        Stub b = current = stub("tok-b");
        fornax.models();   // joins b
        fornax.close();
        assertEquals(0, b.count("DELETE /v1/videos/video_1 tok-b"), b.requests.toString());
    }

    /**
     * A join that finds the same server again (a request it refused, or couldn't connect to, for a moment): its video
     * job goes on there, as the server does, and the clip comes, rather than failing as restarted and left running.
     */
    @Test void aJoinOfTheSameServerLeavesItsVideoJobFollowed() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.inProgressPolls.set(2);
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            a.refuseList = true;
            assertThrows(ServerRefusedException.class, fornax::models);   // joins a again, as it is
            a.refuseList = false;
            assertEquals(2, joins.get());
            assertEquals(64, clip.get(20, TimeUnit.SECONDS).width());
            assertEquals(1, a.count("GET /v1/videos/video_1/content tok-a"));
        }
    }

    /**
     * A work's server that gives no reply is gone only by its process and its discovery file: its process dead,
     * whatever the file says (one a crash left still names it), or the file naming another run (another token). A
     * file that names it, or none, while its process lives is a server that may be alive but busy; how the request
     * failed (refused, timed out) says nothing either way, and is a passing fault, asked again.
     */
    @Test void aServerThatGivesNoReplyIsGoneByItsProcessAndItsFile() throws Exception {
        Stub a = stub("tok-a");
        a.pid = ProcessHandle.current().pid();
        RemoteServer.Endpoint home = RemoteServer.Endpoint.of(a.running());
        Optional<RunningServer> itself = Optional.of(a.running());
        a.token = "tok-b";
        Optional<RunningServer> another = Optional.of(a.running());
        assertTrue(RemoteServer.gone(home, () -> another), "another run named");
        assertFalse(RemoteServer.gone(home, () -> itself), "itself named, and alive");
        assertFalse(RemoteServer.gone(home, Optional::empty), "none, and alive");
        a.token = "tok-a";
        a.pid = DEAD_PID;
        RemoteServer.Endpoint dead = RemoteServer.Endpoint.of(a.running());
        assertTrue(RemoteServer.gone(dead, () -> itself), "itself named, a crash's file, and dead");
        assertTrue(RemoteServer.gone(dead, () -> { throw new AssertionError("the file read"); }),
                "dead: the file not read");
        assertTrue(RemoteServer.passing(new ServerUnreachableException("s", new ConnectException("refused"))));
        assertTrue(RemoteServer.passing(new ServerUnreachableException("s", new HttpConnectTimeoutException("no"))));
    }

    /** A connection cut mid-reply on a poll, the server going on: asked again, and the clip comes; not cancelled. */
    @Test void aVideoPollCutOffMidReplyIsAskedAgain() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.inProgressPolls.set(1);
        a.cutNextVideoPoll = true;
        try (Fornax fornax = shared(a)) {
            Video v = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {}).get(30, TimeUnit.SECONDS);
            assertEquals(64, v.width());
            assertEquals(1, joins.get());
        }
    }

    // ---- no reply: the discovery file and the process decide ----

    /** Waits until {@code s} has had {@code request}: work posted, before a test stops its server answering. */
    static void awaitRequest(Stub s, String request) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (s.count(request) == 0 && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(s.count(request) > 0, s.requests.toString());
    }

    /**
     * A download whose server takes its polls and hangs up (alive, but no reply), the discovery file naming another
     * run: gone, with no connection refused, so adopted at once by the run the file names, not asked after for the
     * polls' 15 seconds of retries.
     */
    @Test void aDownloadWhoseServerGivesNoReplyIsAdoptedWhereTheFileNamesAnotherRun() throws Exception {
        Stub a = stub("tok-a");
        a.pid = ProcessHandle.current().pid();   // alive: the file alone tells it gone
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            Stub b = current = stub("tok-b");   // the file names b
            b.downloadingPolls.set(1);
            a.hangUps.set(Integer.MAX_VALUE);
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(10, TimeUnit.SECONDS).state());
            assertEquals(2, joins.get(), "one join, to adopt it");
            assertEquals(0, b.count("POST /v1/models/m/download tok-b"), "never started again");
            assertTrue(b.count("GET /v1/models/m tok-b") >= 1, b.requests.toString());
        }
    }

    /** A video job, likewise: lost at its first poll with no reply, nothing sent to the run the file names. */
    @Test void aVideoWhoseServerGivesNoReplyIsLostWhereTheFileNamesAnotherRun() throws Exception {
        Stub a = stub("tok-a");
        a.pid = ProcessHandle.current().pid();   // alive: the file alone tells it gone
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            awaitRequest(a, "POST /v1/videos tok-a");
            Stub b = current = stub("tok-b");
            a.hangUps.set(Integer.MAX_VALUE);
            var e = assertThrows(ExecutionException.class, () -> clip.get(10, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(1, joins.get(), "no join");
            assertEquals(List.of(), b.requests);
        }
    }

    /** No reply, no discovery file, and the server's process dead: gone, the video lost at once. */
    @Test void aVideoWhoseServerGivesNoReplyIsLostWithNoFileAndItsProcessDead() throws Exception {
        Stub a = stub("tok-a");   // its pid a dead one
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            awaitRequest(a, "POST /v1/videos tok-a");
            current = null;
            a.hangUps.set(Integer.MAX_VALUE);
            var e = assertThrows(ExecutionException.class, () -> clip.get(10, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(1, joins.get(), "no join");
        }
    }

    /**
     * No reply, and the server's process dead, though its discovery file still names it (a crash left it): gone, the
     * video lost at its first poll, not asked after for the polls' 30 seconds and then failed as unreachable.
     */
    @Test void aVideoWhoseServerGivesNoReplyIsLostWhenItsProcessIsDeadThoughItsFileNamesIt() throws Exception {
        Stub a = stub("tok-a");   // its pid a dead one, and current: the file names it
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            awaitRequest(a, "POST /v1/videos tok-a");
            a.hangUps.set(Integer.MAX_VALUE);
            var e = assertThrows(ExecutionException.class, () -> clip.get(5, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(1, joins.get(), "no join");
        }
    }

    /** And a download so: lost, with no server to adopt it, and the launcher never run. */
    @Test void aDownloadWhoseServerGivesNoReplyIsLostWithNoFileAndItsProcessDead() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = sharedMayStart(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            current = null;
            a.hangUps.set(Integer.MAX_VALUE);
            var e = assertThrows(ExecutionException.class, () -> d.result().get(10, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it downloaded m"), lost.getMessage());
            assertEquals(0, launches.get());
        }
    }

    /**
     * No discovery file for a moment, but the server's process alive: busy, not gone, though its connections are
     * refused. The polls are asked again, and the download goes on once the server answers again, on its port, with
     * its token: no join, no adoption.
     */
    @Test void aDownloadWhoseServerIsRefusedWithNoFileButItsProcessAliveGoesOn() throws Exception {
        Stub a = stub("tok-a");
        a.pid = ProcessHandle.current().pid();
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            int port = a.port();
            current = null;   // its file gone for now
            die(a);           // nothing listening on its port
            Thread.sleep(1200);   // a poll or two refused
            Stub back = new Stub("tok-a", port);   // the same server answering again
            stubs.add(back);
            back.pid = a.pid;
            back.downloadingPolls.set(1);
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(20, TimeUnit.SECONDS).state());
            assertEquals(1, joins.get(), "no join");
            assertTrue(back.count("GET /v1/models/m tok-a") >= 1, back.requests.toString());
        }
    }

    /**
     * An uncoded 503 that doesn't prove the work's token (a proxy's, in front of the server): a passing fault, asked
     * again, not another server, so the download goes on there with no join.
     */
    @Test void anUnprovedUncoded503IsAskedAgainNotLost() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            a.proxied503 = true;
            a.unavailable.set(2);
            a.downloadingPolls.set(1);
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(20, TimeUnit.SECONDS).state());
            assertEquals(1, joins.get(), "no join: never taken for another server");
            assertEquals(0, a.unavailable.get(), "both 503s met");
        }
    }

    /**
     * A keyed server's 503 while its keys file can't be read, which proves the token as every reply of a Fornax4j
     * Server does (its guard attests the refusal): the work's own server refusing for a moment, asked again.
     */
    @Test void aKeysFile503FromTheWorksServerIsAskedAgainNotLost() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.inProgressPolls.set(1);
        try (Fornax fornax = shared(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            awaitRequest(a, "POST /v1/videos tok-a");
            a.unavailable.set(1);   // its first poll's
            assertEquals(64, clip.get(20, TimeUnit.SECONDS).width());
            assertEquals(0, a.unavailable.get());
            assertEquals(1, joins.get());
        }
    }

    /** video(), waited for, across a restart: lost, joining nothing. */
    @Test void aSyncVideoAcrossARestartFailsAsRestarted() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = shared(a)) {
            VideoMaker maker = fornax.videoMaker("m");
            var call = CompletableFuture.supplyAsync(() -> maker.video(VideoRequest.of("a kiln")),
                    Executors.newVirtualThreadPerTaskExecutor());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (a.count("POST /v1/videos tok-a") == 0 && System.nanoTime() < deadline) Thread.sleep(20);
            die(a);
            current = stub("tok-b");
            var e = assertThrows(ExecutionException.class, () -> call.get(20, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertTrue(lost.getMessage().contains("restarted while it made video video_1"), lost.getMessage());
            assertEquals(1, joins.get());
        }
    }

    /**
     * A restart on the port, and no server to join (the launcher fails): the job is lost as restarted, not refused
     * for its key, and the launcher runs at most once in all.
     */
    @Test void aFailedJoinIsNotAKeyRefusedAndRunsTheLauncherAtMostOnce() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = sharedMayStart(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            a.token = "tok-b";   // restarted on its port, then stopped
            current = null;
            launchFails = true;
            var e = assertThrows(ExecutionException.class, () -> clip.get(20, TimeUnit.SECONDS));
            assertFalse(e.getCause() instanceof ServerRefusedException, e.getCause().toString());
            Thread.sleep(500);   // a DELETE's time
            assertTrue(launches.get() <= 1, launches.get() + " launcher runs");
        }
    }

    // ---- follow-ups never start a server ----

    /** A video's polls, its server stopped and starting one allowed: the launcher never runs. */
    @Test void aVideoPollNeverStartsAStoppedServer() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = sharedMayStart(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            die(a);
            current = null;   // stopped, not restarted
            assertThrows(ExecutionException.class, () -> clip.get(20, TimeUnit.SECONDS));
            Thread.sleep(500);
            assertEquals(0, launches.get());
        }
    }

    /** A completed clip's fetch, its server stopped: the launcher never runs. */
    @Test void aClipsFetchNeverStartsAStoppedServer() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.restartOnCompleted = true;   // its token changes: the server that had it is gone
        try (Fornax fornax = sharedMayStart(a)) {
            current = null;
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            assertThrows(ExecutionException.class, () -> clip.get(20, TimeUnit.SECONDS));
            Thread.sleep(500);
            assertEquals(0, launches.get());
        }
    }

    /** A clip's DELETE, its server gone once the clip is out: the launcher never runs. */
    @Test void aClipsDeleteNeverStartsAStoppedServer() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        a.inProgressPolls.set(0);
        a.restartOnContent = true;
        try (Fornax fornax = sharedMayStart(a)) {
            current = null;
            fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {}).get(20, TimeUnit.SECONDS);
            Thread.sleep(500);
            assertEquals(0, launches.get());
        }
    }

    /** A video cancelled, its server stopped: its DELETE never runs the launcher. */
    @Test void aVideoCancelNeverStartsAStoppedServer() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"video\"";
        try (Fornax fornax = sharedMayStart(a)) {
            CompletableFuture<Video> clip = fornax.videoMaker("m").videoAsync(VideoRequest.of("a kiln"), p -> {});
            die(a);
            current = null;
            clip.cancel(true);
            Thread.sleep(500);
            assertEquals(0, launches.get());
        }
    }

    /** A download's polls, its server stopped: the launcher never runs, and the download is lost. */
    @Test void aDownloadPollNeverStartsAStoppedServer() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = sharedMayStart(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            die(a);
            current = null;
            var e = assertThrows(ExecutionException.class, () -> d.result().get(20, TimeUnit.SECONDS));
            assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertEquals(0, launches.get());
        }
    }

    /** A download cancelled, its server stopped: the launcher never runs. */
    @Test void aDownloadCancelNeverStartsAStoppedServer() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = sharedMayStart(a)) {
            a.downloadingPolls.set(1000);
            Download d = fornax.download("m");
            die(a);
            current = null;
            try { d.cancel(); } catch (RuntimeException e) { /* the next test's: here, only the launcher counts */ }
            assertEquals(0, launches.get());
        }
    }

    // ---- other calls of several requests ----

    /** A handle whose traits were read on a server that restarts before its call: the call joins once. */
    @Test void aHandleRestartedBetweenItsTraitsAndItsCallJoinsOnce() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            Chat chat = fornax.chat("m");
            die(a);
            Stub b = current = stub("tok-b");
            fornax.models();   // joins b
            b.restartAfterModelGet = "tok-b2";   // the traits are b's; then b restarts on its port
            int before = joins.get();
            assertEquals("Hello", chat.chat(List.of(Message.user("hi"))).text());
            assertEquals(before + 1, joins.get(), "one join for the call");
            assertEquals(1, b.count("GET /v1/models/m tok-b"), "the traits read once");
            assertEquals(List.of("POST /v1/chat/completions tok-b", "POST /v1/chat/completions tok-b2"),
                    b.requests.stream().filter(r -> r.startsWith("POST")).toList());
        }
    }

    /** decide(List) of two runs, a restart between them: one join, and each run's own decisions. */
    @Test void decideOfTwoRunsAcrossARestartJoinsOnce() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"decide\"";
        try (Fornax fornax = shared(a)) {
            Decider d = fornax.decider("m");
            a.restartAfterDecide = "tok-b";
            List<Decision> out = d.decide(List.of(DecideRequest.of("first", "x", List.of("yes", "no")),
                    DecideRequest.of("second", "y", List.of("yes", "no"))));
            assertEquals(List.of("yes", "no"), out.stream().map(x -> x.best().label()).toList());
            assertEquals(2, joins.get(), "one join");
        }
    }

    /** decide(List) whose runs each find a restart: one join in all, the second run's failure the call's. */
    @Test void decideJoinsAtMostOnceAcrossItsRuns() throws Exception {
        Stub a = stub("tok-a");
        a.capabilities = "\"decide\"";
        try (Fornax fornax = shared(a)) {
            Decider d = fornax.decider("m");
            a.token = "tok-b";
            a.restartAfterDecide = "tok-c";
            assertThrows(ServerRefusedException.class, () -> d.decide(List.of(
                    DecideRequest.of("first", "x", List.of("yes", "no")),
                    DecideRequest.of("second", "y", List.of("yes", "no")))));
            assertEquals(2, joins.get(), "one join for the call");
        }
    }

    /**
     * A load with a size, then a chat after the restart: the server joined never had the load, and it isn't made
     * again there; the chat goes to that server as it stands (onRejoin is how an app loads again).
     */
    @Test void aLoadIsNotMadeAgainOnTheServerJoined() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = shared(a)) {
            fornax.load("m", 4096);
            Chat chat = fornax.chat("m");
            die(a);
            Stub b = current = stub("tok-b");
            assertEquals("Hello", chat.chat(List.of(Message.user("hi"))).text());
            assertEquals(0, b.count("POST /v1/models/m/load tok-b"), b.requests.toString());
            assertEquals(2, joins.get());
        }
    }

    // ---- the token ----

    @Test void theTokenIsInNoMessage() throws Exception {
        Stub a = stub("tok-a-secret");
        List<Throwable> failures = new ArrayList<>();
        try (Fornax fornax = shared(a)) {
            fornax.models();
            a.token = "tok-b-secret";
            a.joinsGive = "tok-c-secret";
            failures.add(assertThrows(ServerRefusedException.class, fornax::models));
            a.dieOnLoad = true;
            a.token = "tok-c-secret";
            failures.add(assertThrows(ServerUnreachableException.class, () -> fornax.load("m")));
            Thread.sleep(100);
            current = null;   // the join fails: no server to join
            failures.add(assertThrows(ServerUnreachableException.class, fornax::models));
            assertEquals(1, failures.getLast().getSuppressed().length, "the join's failure, beside the request's");
            assertFalse(fornax.toString().contains("secret"), fornax.toString());
        }
        for (Throwable t : failures) {
            var trace = new StringWriter();
            t.printStackTrace(new PrintWriter(trace));
            assertFalse(trace.toString().contains("secret"), trace.toString());
        }
        var e = RemoteServer.Endpoint.of(URI.create("http://me:pw-secret@127.0.0.1:1"), Secret.of("tok-secret"));
        assertFalse(e.toString().contains("secret"), e.toString());
    }

    // ---- a Fornax not on the shared server ----

    @Test void aPlainRemoteFornaxNeverRejoins() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(URI.create(a.url()), "tok-a").build())) {
            fornax.models();
            a.token = "tok-b";
            assertThrows(ServerRefusedException.class, fornax::models);
            assertEquals(2, a.requests.size(), "the 401 isn't sent again");
            die(a);
            var e = assertThrows(ServerUnreachableException.class, fornax::models);
            assertTrue(e.neverConnected());
            assertEquals(0, joins.get());
        }
    }

    /**
     * A plain remote asks {@code /health} once for all its calls, as before shared servers were joined again, and a
     * model's traits once, at its open.
     */
    @Test void aPlainRemoteAsksHealthAndTraitsOnce() throws Exception {
        Stub a = stub("tok-a");
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(URI.create(a.url()), "tok-a").build())) {
            assertTrue(fornax.takesContextSizes("m"));
            assertTrue(fornax.reportsIdleTimeout("m"));
            assertEquals(Duration.ofMinutes(15), fornax.idleTimeout("m").orElseThrow());
            fornax.load("m", 4096);
            fornax.load("m", 4096);
            Chat chat = fornax.chat("m");
            chat.chat(List.of(Message.user("hi")));
            chat.chat(List.of(Message.user("hi")));
            assertTrue(((Model) chat).is(Chat.class));
            assertEquals(1, a.count("GET /health tok-a"), a.requests.toString());
            assertEquals(1, a.count("GET /v1/models/m tok-a"), a.requests.toString());
        }
    }

    // ---- the server a shared Fornax is on (#1264) ----

    /** Whether {@code s} is {@code stub}'s run: its port and its token. */
    private static boolean isRun(Stub stub, RunningServer s) {
        return s.port() == stub.port() && s.token().reveal().equals(stub.token);
    }

    /** {@link Fornax#server}: empty for a {@code Fornax} that isn't shared, whether in-process or on a server named. */
    @Test void serverIsEmptyForAFornaxThatIsntShared() {
        try (Fornax local = Fornax.open(FornaxConfig.local());
             Fornax named = Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:1"), "k").build())) {
            assertEquals(Optional.empty(), local.server());
            assertEquals(Optional.empty(), named.server());
        }
    }

    /**
     * {@link Fornax#server}: the run joined first, before any call and after; then the run joined again after a
     * restart, already when onRejoin is told, read inside the listener, and after it; and after close, the last.
     * Its token never prints.
     */
    @Test void serverIsTheRunJoinedNowReadInOnRejoinAndAfter() throws Exception {
        Stub a = stub("tok-a");
        current = a;
        var self = new java.util.concurrent.atomic.AtomicReference<Fornax>();
        List<RunningServer> readInListener = new CopyOnWriteArrayList<>();
        Fornax fornax = Fornax.shared(join, listed, s -> {
            told.add(s);
            readInListener.add(self.get().server().orElseThrow());
        });
        self.set(fornax);
        try (fornax) {
            assertTrue(isRun(a, fornax.server().orElseThrow()), "joined, before any call");
            fornax.models();
            assertTrue(isRun(a, fornax.server().orElseThrow()));
            assertFalse(fornax.server().orElseThrow().toString().contains("tok-a"), "never the token");
            die(a);
            Stub b = stub("tok-b");
            current = b;
            assertEquals(1, fornax.models().size());
            assertEquals(1, readInListener.size(), readInListener.toString());
            assertTrue(isRun(b, readInListener.getFirst()), "the new run, inside onRejoin");
            assertTrue(isRun(b, fornax.server().orElseThrow()), "and after it");
        }
        assertTrue(isRun(stubs.getLast(), fornax.server().orElseThrow()), "after close, the last");
    }

    // ---- the real join ----

    /**
     * {@link Fornax#shared(SharedServer.Options)} itself: joined again by {@link SharedServer#connect} with its
     * options, through the server.json the restarted server writes, which it attests, and onRejoin told.
     */
    @Test @DisabledOnOs(value = OS.WINDOWS, disabledReason = "owner-only folders, as POSIX has them")
    void theRealJoinFindsTheRestartedServerByItsServerJson() throws Exception {
        Path data = tmp.resolve("data");
        Files.createDirectories(ServerDiscovery.hostDir(data),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Stub a = stub("tok-a");
        a.writeServerJson(data);
        var options = SharedServer.Options.builder().dataDir(data).start(false).clientVersion(null)
                .onRejoin(told::add).build();
        try (Fornax fornax = Fornax.shared(options)) {
            fornax.models();
            die(a);
            Stub b = stub("tok-b");
            b.writeServerJson(data);
            assertEquals(1, fornax.models().size());
            assertEquals(List.of("GET /v1/models tok-b"), b.requests.stream().filter(r -> !r.startsWith("GET /health"))
                    .toList());
            assertEquals(List.of(b.port()), told.stream().map(RunningServer::port).toList());
        }
    }

    /**
     * A stand-in for one run of the shared server: a port and a token of its own, every route refused (401) for
     * another token, and the routes these tests take: {@code /health} (and discovery's challenge), the model list and
     * one model, a load, a download, a video job, and a chat, plain or streamed. It records each request as
     * {@code "METHOD path token"}, and can die as a server does: mid-load, mid-stream.
     */
    static final class Stub implements AutoCloseable {
        private final HttpServer http;
        private final CountDownLatch closing = new CountDownLatch(1);
        volatile String token;
        /**
         * The process its discovery file names: a dead one unless a test says otherwise, so a stand-in stopped, with no
         * file, is a server gone, as one that exits is.
         */
        volatile long pid = DEAD_PID;
        /** How many more requests it takes and hangs up on, with no reply: a server alive but not answering. */
        final AtomicInteger hangUps = new AtomicInteger();
        /** How many more polls of its work it answers with an uncoded 503, attested as every reply of its is. */
        final AtomicInteger unavailable = new AtomicInteger();
        /** Whether its 503s are unattested, as a proxy's in front of it would be. */
        volatile boolean proxied503;
        /** Whether it lets every token in, as a shared server without API keys does, its last run's included. */
        volatile boolean keyless;
        /** The token a join is given for it, if not its own: a join that finds a server it doesn't hold the key of. */
        volatile String joinsGive;
        volatile int idleMinutes = 15;
        /** Whether its /health says it takes a context size with a load. */
        volatile boolean contextSizes = true;
        /** Dies once a load is in: a server lost mid-load. */
        volatile boolean dieOnLoad;
        /** Dies once a streamed chat's first chunk is out. */
        volatile boolean dieMidStream;
        /** The model list's headers, then nothing: a read timeout. */
        volatile boolean stallModels;
        /** No model list's headers until it is closed: a request timeout. */
        volatile boolean slowModels;
        /** How many more polls of the model list it as downloading. */
        final AtomicInteger downloadingPolls = new AtomicInteger();
        /** The model's traits as it lists them, as JSON strings. */
        volatile String capabilities = "\"chat\"";
        /** Whether the model is whole on disk, once it isn't downloading. */
        volatile boolean onDisk = true;
        /** Whether it has the model at all: else asking for it is a 404, as a server without it answers. */
        volatile boolean hasModel = true;
        /** Whether a video job was posted to it: else it has none, and asking for one is a 404. */
        volatile boolean posted;
        /** Answers its job's poll as completed, restarted on its port with a new token and without the job. */
        volatile boolean restartOnCompleted;
        /** How many more polls of its job answer in progress, before it is completed. */
        final AtomicInteger inProgressPolls = new AtomicInteger(Integer.MAX_VALUE);
        /** Restarted on its port with a new token, and without the job, once the clip is out. */
        volatile boolean restartOnContent;
        /** Cuts its next job poll off mid-reply, and goes on: a connection lost for a moment. */
        volatile boolean cutNextVideoPoll;
        /** Dies once a poll of the model is in: a server lost mid-poll. */
        volatile boolean dieOnModelPoll;
        /** Whether a download was posted to it: else it has none to stop, and its DELETE is a 404. */
        volatile boolean downloadPosted;
        /** Restarted on its port with this token once a request for the model is answered, if set. */
        volatile String restartAfterModelGet;
        /** Run as a poll of the model comes in, before it is answered. */
        volatile Runnable beforeModelReply;
        /** Refuses the model list (a 401) whatever the token: a request that finds it gone. */
        volatile boolean refuseList;
        /** Restarted on its port with this token once a decision is answered, if set. */
        volatile String restartAfterDecide;
        final List<String> requests = new CopyOnWriteArrayList<>();
        /** Each request's {@link Priority#HEADER}, or {@code "-"} for none, in order. */
        final List<String> priorities = new CopyOnWriteArrayList<>();
        /** Set, its {@code /health} counts this down once a request for it with its token is in, then waits. */
        volatile CountDownLatch healthArrived;
        /** What a held {@code /health} waits for. */
        volatile CountDownLatch healthRelease;

        Stub(String token) throws IOException { this(token, 0); }

        /** On {@code port}: 0 for any, or the port of a run stopped, to start again there. */
        Stub(String token, int port) throws IOException {
            this.token = token;
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());   // a handler may stop it
            http.createContext("/", this::handle);
            http.start();
        }

        String url() { return "http://127.0.0.1:" + port(); }

        int port() { return http.getAddress().getPort(); }

        RunningServer running() {
            return new RunningServer(URI.create(url()), port(), pid, "0.4.5",
                    Secret.of(joinsGive != null ? joinsGive : token), Instant.now(), null);
        }

        long count(String request) { return requests.stream().filter(request::equals).count(); }

        /** Its server.json in {@code data}, as a server that starts writes it, naming this JVM's pid. */
        void writeServerJson(Path data) throws IOException {
            ServerDiscoveryTest.ownerOnly(ServerDiscovery.file(data), "{\"format\": 1, \"url\": \"" + url()
                    + "\", \"port\": " + port() + ", \"pid\": " + ProcessHandle.current().pid() + ", \"version\": "
                    + "\"0.4.5\", \"token\": \"" + token + "\", \"started\": \"2026-12-23T05:12:09Z\"}");
        }

        @Override public void close() {
            closing.countDown();
            http.stop(0);
        }

        private static final String MODEL = "{\"id\": \"m\", \"object\": \"model\", \"capabilities\": [%s], "
                + "\"state\": {\"status\": \"%s\"}%s}";

        /** A video job, {@code video_1}, in the status given. */
        private static final String VIDEO = "{\"id\": \"video_1\", \"object\": \"video\", \"model\": \"m\", "
                + "\"status\": \"%s\"}";

        /** {@code video_1} completed, with what its clip is. */
        private static final String COMPLETED = "{\"id\": \"video_1\", \"object\": \"video\", \"model\": \"m\", "
                + "\"status\": \"completed\", \"size\": \"64x64\", \"frames\": 9, \"fps\": 8, \"seconds\": 1.1, "
                + "\"seed\": 1, \"audio\": false}";

        private String model(String status) {
            return MODEL.formatted(capabilities, status, onDisk ? ", \"disk_bytes\": 100, \"size_bytes\": 100" : "");
        }

        /** The model as a download of it lists it, {@code done} bytes of 100 in. */
        private static String downloading(int done) {
            return "{\"id\": \"m\", \"object\": \"model\", \"capabilities\": [\"chat\"], \"state\": {\"status\": "
                    + "\"downloading\", \"downloaded_bytes\": " + done + ", \"total_bytes\": 100}}";
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath(), method = ex.getRequestMethod();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
            // a challenge made with its token is answered on every response, as a server's is; one made with another
            // run's isn't
            String nonce = challenge != null && challenge.length() > 23 ? challenge.substring(0, 22) : null;
            if (nonce != null && ServerDiscoveryTest.mac(token, "fornax-challenge.v1.", nonce)
                    .equals(challenge.substring(23)))
                ex.getResponseHeaders().set("X-Desk-Attestation",
                        ServerDiscoveryTest.mac(token, "fornax-attest.v1.", nonce));
            if (path.equals("/health") && nonce != null && auth == null) {   // discovery's: no token
                send(ex, 200, "{\"status\": \"ok\"}");
                return;
            }
            if (hangUps.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {   // taken, and no reply: the connection closed
                ex.close();
                return;
            }
            boolean poll = method.equals("GET") && (path.equals("/v1/models/m") || path.equals("/v1/videos/video_1"));
            if (poll && unavailable.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                if (proxied503) ex.getResponseHeaders().remove("X-Desk-Attestation");
                // as a Fornax4j Server refuses while its keys file can't be read: no code (Guard's 503)
                send(ex, 503, "{\"error\": {\"message\": \"the server's API keys couldn't be read\", \"type\": "
                        + "\"server_error\", \"param\": null, \"code\": null}}");
                return;
            }
            String sent = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : null;
            requests.add(method + " " + path + " " + sent);
            String priority = ex.getRequestHeaders().getFirst(Priority.HEADER);
            priorities.add(priority == null ? "-" : priority);
            if (!keyless && !token.equals(sent)) {
                send(ex, 401, "{\"error\": {\"message\": \"a valid API key is required\"}}");
                return;
            }
            byte[] body = ex.getRequestBody().readAllBytes();
            switch (method + " " + path) {
                case "GET /health" -> {
                    CountDownLatch arrived = healthArrived, release = healthRelease;
                    if (arrived != null) {
                        healthArrived = null;
                        arrived.countDown();
                        try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    send(ex, 200, "{\"status\": \"ok\", \"context_sizes\": " + contextSizes
                            + ", \"idle_minutes\": " + idleMinutes + "}");
                }
                case "GET /v1/models" -> {
                    if (refuseList) {
                        send(ex, 401, "{\"error\": {\"message\": \"a valid API key is required\"}}");
                        return;
                    }
                    if (stallModels) {
                        ex.sendResponseHeaders(200, 0);
                        ex.getResponseBody().flush();
                        await();
                        return;
                    }
                    if (slowModels) { await(); return; }
                    send(ex, 200, "{\"object\": \"list\", \"data\": [" + model("not_loaded") + "]}");
                }
                case "GET /v1/models/m" -> {
                    if (dieOnModelPoll) { http.stop(0); return; }
                    Runnable before = beforeModelReply;
                    if (before != null) { beforeModelReply = null; before.run(); }
                    if (!hasModel) {
                        send(ex, 404, "{\"error\": {\"message\": \"no model m\", \"code\": \"model_not_found\"}}");
                        return;
                    }
                    send(ex, 200, downloadingPolls.getAndDecrement() > 0 ? downloading(10) : model("not_loaded"));
                    String next = restartAfterModelGet;
                    if (next != null) { restartAfterModelGet = null; token = next; }
                }
                case "POST /v1/videos" -> {
                    posted = true;
                    send(ex, 200, VIDEO.formatted("queued"));
                }
                case "GET /v1/videos/video_1" -> {
                    if (!posted) {   // a run that never had it, as a server restarted since answers
                        send(ex, 404, "{\"error\": {\"message\": \"no video video_1 here\", \"code\": "
                                + "\"video_not_found\"}}");
                        return;
                    }
                    if (restartOnCompleted) {   // restarted before the reply is out, so the fetch finds the new run
                        token = "tok-b";
                        posted = false;
                        send(ex, 200, COMPLETED);
                        return;
                    }
                    if (cutNextVideoPoll) {   // the headers and a little, then the connection closed
                        cutNextVideoPoll = false;
                        ex.sendResponseHeaders(200, 1000);
                        ex.getResponseBody().write("{\"id\"".getBytes(StandardCharsets.UTF_8));
                        ex.getResponseBody().flush();
                        ex.close();
                        return;
                    }
                    send(ex, 200, inProgressPolls.getAndDecrement() > 0 ? VIDEO.formatted("in_progress") : COMPLETED);
                }
                case "DELETE /v1/videos/video_1" -> {
                    posted = false;
                    send(ex, 200, VIDEO.formatted("cancelled"));
                }
                case "DELETE /v1/models/m/download" -> {
                    if (!downloadPosted) {   // a run that never had the download
                        send(ex, 404, "{\"error\": {\"message\": \"no download of m\", \"code\": "
                                + "\"model_not_found\"}}");
                        return;
                    }
                    downloadingPolls.set(0);
                    send(ex, 200, model("not_loaded"));
                }
                case "POST /v1/decide" -> {
                    String b = new String(body, StandardCharsets.UTF_8);
                    String label = b.contains("\"second\"") ? "no" : "yes";
                    send(ex, 200, "{\"data\": [{\"index\": 0, \"prompt_tokens\": 3, \"labels\": [{\"label\": "
                            + "\"yes\", \"logprob\": " + (label.equals("yes") ? "-0.1" : "-3") + "}, {\"label\": "
                            + "\"no\", \"logprob\": " + (label.equals("no") ? "-0.1" : "-3") + "}]}]}");
                    String next = restartAfterDecide;
                    if (next != null) { restartAfterDecide = null; token = next; }
                }
                case "GET /v1/videos/video_1/content" -> {
                    if (!posted) {
                        send(ex, 404, "{\"error\": {\"message\": \"no video video_1 here\", \"code\": "
                                + "\"video_not_found\"}}");
                        return;
                    }
                    send(ex, 200, "....ftypisom");
                    if (restartOnContent) { token = "tok-b"; posted = false; }
                }
                case "POST /v1/models/m/download" -> {
                    downloadPosted = true;
                    send(ex, 200, downloadingPolls.get() > 0 ? downloading(0) : model("not_loaded"));
                }
                case "POST /v1/models/m/load" -> {
                    if (dieOnLoad) { http.stop(0); return; }
                    send(ex, 200, model("loaded"));
                }
                case "POST /v1/chat/completions" -> {
                    if (!new String(body, StandardCharsets.UTF_8).contains("\"stream\":true")) {
                        send(ex, 200, "{\"choices\": [{\"message\": {\"role\": \"assistant\", \"content\": \"Hello\"}, "
                                + "\"finish_reason\": \"stop\"}]}");
                        return;
                    }
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    OutputStream out = ex.getResponseBody();
                    out.write(chunk("Hel"));
                    out.flush();
                    if (dieMidStream) { http.stop(0); return; }
                    out.write(chunk("lo"));
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    out.close();
                }
                default -> send(ex, 404, "{\"error\": {\"message\": \"no route\", \"code\": \"not_found\"}}");
            }
        }

        private static byte[] chunk(String text) {
            return ("data: {\"choices\": [{\"index\": 0, \"delta\": {\"content\": \"" + text + "\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
        }

        private static void send(HttpExchange ex, int status, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(b); }
        }

        /** Until it is closed. */
        private void await() {
            try { closing.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
}
