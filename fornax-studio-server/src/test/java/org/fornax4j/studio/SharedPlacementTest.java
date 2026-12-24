package org.fornax4j.studio;

import org.fornax4j.api.Secret;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServerException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.server.FornaxServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio on the shared server ({@code FORNAX_STUDIO_ENGINE=shared}, fornax4j#1205): joined through fornax-api's
 * {@link SharedServer}, its requests placed as on any server, and joined again, once, when it refuses the token (a 401:
 * restarted, with a new one) or can't be reached. A real {@link FornaxServer} that writes its discovery file in a data
 * directory under tmp, found as SharedServer finds the user's, with a stand-in model so that no engine loads; and
 * {@link StubFornaxServer}s, which a test makes refuse the token or go away. No launcher runs: SharedServer's own tests
 * run those (stand-ins in fornax-api, the real one in fornax-cli).
 */
class SharedPlacementTest {
    @TempDir Path dir;
    private final List<AutoCloseable> closing = new ArrayList<>();
    /** The placement's log lines. */
    private final List<String> logged = new CopyOnWriteArrayList<>();

    @AfterEach void close() throws Exception {
        for (AutoCloseable c : closing.reversed()) c.close();
    }

    private <T extends AutoCloseable> T closed(T c) {
        closing.add(c);
        return c;
    }

    /** What SharedServer gives for a server at {@code url} with {@code token}. */
    static RunningServer running(String url, String token) {
        URI u = URI.create(url);
        return new RunningServer(u, u.getPort(), ProcessHandle.current().pid(), "0.4.9", Secret.of(token),
                Instant.now(), null);
    }

    /** A join that gives each of {@code servers} in turn, the last again after, counting its calls. */
    static final class Joins implements Function<Consumer<SharedServer.OlderInstall>, RunningServer> {
        final List<RuntimeException> fail = new ArrayList<>();
        final List<RunningServer> servers = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile SharedServer.OlderInstall passedOver;

        @Override public RunningServer apply(Consumer<SharedServer.OlderInstall> told) {
            int n = calls.getAndIncrement();
            if (passedOver != null) told.accept(passedOver);
            if (n < fail.size() && fail.get(n) != null) throw fail.get(n);
            return servers.get(Math.min(n, servers.size() - 1));
        }
    }

    private Placement shared(Joins joins) { return closed(Placement.shared(joins, logged::add)); }

    // ---- a real server, found as SharedServer finds one ----

    /** A Fornax4j Server for {@code data}, as {@code fornax server --detach} starts one: found by its server.json. */
    private FornaxServer serverFor(Path data, int port) throws Exception {
        return closed(FornaxServer.builder().host("127.0.0.1").port(port).dataDir(data).discovery(true)
                .standIn(new EmbeddedServerTest.Ears()).hub(FornaxHub.builder().cacheRoot(dir.resolve("hub"))
                        .token((String) null).build())
                .log(s -> {}).build().start());
    }

    /** {@link StudioServer#sharedJoin}'s, on {@code data}: the server running there, never one started. */
    static Function<Consumer<SharedServer.OlderInstall>, RunningServer> joinOnly(Path data) {
        return told -> SharedServer.connect(SharedServer.Options.builder().dataDir(data).start(false)
                .clientVersion(null).timeout(Duration.ofSeconds(5)).olderInstall(told).build());
    }

    /**
     * Joined through SharedServer: the server the data directory attests, asked with its token, its placement a
     * server's, provided by the backend, and shared; and the server that took its place, found again by the same join.
     */
    @Test void theSharedServerIsJoinedThroughSharedServerAndAgainWhenItRestarts() throws Exception {
        Path data = dir.resolve("data");
        FornaxServer first = serverFor(data, 0);
        Placement p = closed(Placement.shared(joinOnly(data), logged::add));
        assertEquals(List.of(), p.served(), "a stand-in's server lists nothing over /v1");
        Map<String, Object> status = p.status();
        assertEquals("server", status.get("placement"));
        assertEquals("http://127.0.0.1:" + first.port(), status.get("server"));
        assertEquals(true, status.get("shared"));
        assertEquals(true, status.get("provided"), "the backend chose it, not Settings' server field");
        assertFalse(status.containsKey("notJoined"));
        assertFalse(status.containsKey("olderInstall"));
        assertEquals(Features.Use.SERVER.key, ((Map<?, ?>) status.get("features")).get("chat"));
        assertEquals(List.of(), logged, "the first join is the start line's to say");

        first.close();   // stopped, and another started for the same data directory: another port, another token
        FornaxServer second = serverFor(data, 0);
        assertEquals(List.of(), p.served(), "joined again, and asked again");
        assertEquals("http://127.0.0.1:" + second.port(), p.server());
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().startsWith("joined the shared Fornax4j server again, at http://127.0.0.1:"
                + second.port()) && logged.getFirst().contains("couldn't be reached"), logged.getFirst());
    }

    // ---- joining again ----

    /** A 401, as a restarted server's to the old token: joined again, once, and the request asked again, once. */
    @Test void aRefusedTokenJoinsAgainAndAsksAgainOnce() throws Exception {
        var stub = closed(new StubFornaxServer());
        stub.key = "token-1";
        var joins = new Joins();
        joins.servers.addAll(List.of(running(stub.url(), "token-1"), running(stub.url(), "token-2")));
        Placement p = shared(joins);
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        stub.key = "token-2";   // restarted, with a new token, on the same port
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(2, joins.calls.get());
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().contains("refused the token"), logged.getFirst());

        // refused again after the join: the request's error, never a loop
        stub.key = "token-3";
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().contains("refused the key"), e.getMessage());
        assertEquals(3, joins.calls.get(), "one join for the request, no more");
        assertFalse(e.getMessage().contains("token-"), "never the token: " + e.getMessage());
    }

    /** A server that went: the one that took its place is joined, and asked. */
    @Test void anUnreachableServerJoinsAgain() throws Exception {
        var gone = new StubFornaxServer();
        var next = closed(new StubFornaxServer());
        next.served = Map.of("qwen3-4b", List.of("chat"));
        var joins = new Joins();
        joins.servers.addAll(List.of(running(gone.url(), "t"), running(next.url(), "t")));
        Placement p = shared(joins);
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        gone.close();
        assertEquals("qwen3-4b", p.served().getFirst().id());
        assertEquals(next.url(), p.server());
        assertTrue(logged.getFirst().contains("couldn't be reached"), logged.toString());
    }

    /** A load through the model routes joins again too, on its own thread, once. */
    @Test void aModelRouteJoinsAgainOnARefusedToken() throws Exception {
        var stub = closed(new StubFornaxServer());
        stub.key = "token-1";
        var joins = new Joins();
        joins.servers.addAll(List.of(running(stub.url(), "token-1"), running(stub.url(), "token-2")));
        Placement p = shared(joins);
        stub.key = "token-2";
        var loaded = p.answer(p.manage("qwen3-0.6b", Placement.Manage.LOAD), System.nanoTime() + 10_000_000_000L);
        assertNotNull(loaded);
        assertEquals(List.of("load qwen3-0.6b"), stub.manages);
        assertEquals(2, joins.calls.get());
    }

    /**
     * A load lost on the way, from a server still there (the join finds the same one, its token unchanged), isn't sent
     * again: that server may be loading it already. Nor is the connection swapped, which would cut off others' streams.
     */
    @Test void aRequestLostOnAServerStillThereIsntAskedAgain() throws Exception {
        var stub = closed(new StubFornaxServer());
        var joins = new Joins();
        joins.servers.add(running(stub.url(), "t"));
        Placement p = shared(joins);
        stub.dropManage = true;
        var task = p.manage("qwen3-0.6b", Placement.Manage.LOAD);
        assertThrows(RuntimeException.class, () -> p.answer(task, System.nanoTime() + 10_000_000_000L));
        assertEquals(List.of("load qwen3-0.6b"), stub.manages, "sent once");
        assertEquals(2, joins.calls.get(), "looked for again, and found the same");
        assertEquals(List.of(), logged, "not joined again: it was there");
        stub.dropManage = false;
        assertEquals("qwen3-0.6b", p.served().getFirst().id(), "its connection kept");
    }

    /**
     * A request under way when another request's join closes the old connection is cut off by that close, not by the
     * server: asked again, once, on the server joined, as one that failed for the server would be.
     */
    @Test void aRequestCutOffByAnotherRequestsJoinIsAskedAgainOnTheServerJoined() throws Exception {
        var old = closed(new StubFornaxServer(true));   // its listing answered while the load is held
        var next = closed(new StubFornaxServer());
        old.key = "token-1";
        next.key = "token-2";
        var joins = new Joins();
        joins.servers.addAll(List.of(running(old.url(), "token-1"), running(next.url(), "token-2")));
        Placement p = shared(joins);
        var gate = new java.util.concurrent.CountDownLatch(1);
        old.manageGate = gate;
        var task = p.manage("qwen3-0.6b", Placement.Manage.LOAD);
        for (long end = System.nanoTime() + 10_000_000_000L; old.manages.isEmpty() && System.nanoTime() < end; )
            Thread.sleep(10);
        assertEquals(List.of("load qwen3-0.6b"), old.manages);
        old.key = "token-3";   // restarted: the next request is refused, and joins the next server
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(next.url(), p.server());
        try {
            assertNotNull(p.answer(task, System.nanoTime() + 10_000_000_000L));
            assertEquals(List.of("load qwen3-0.6b"), next.manages, "asked again on the server joined");
        } finally {
            gate.countDown();
        }
        assertEquals(2, joins.calls.get());
    }

    /**
     * A server that can't be joined at start doesn't stop the backend: the status says why, each request tries again,
     * once, and is that one's error; one that then can be is used, and that is logged.
     */
    @Test void aServerThatCantBeJoinedAtStartIsTriedAgainByEachRequest() throws Exception {
        var stub = closed(new StubFornaxServer());
        var joins = new Joins();
        var notInstalled = new SharedServerException.NotInstalled("Fornax4j isn't installed (NOT-INSTALLED)",
                List.of());
        joins.fail.addAll(List.of(notInstalled, notInstalled));
        joins.servers.add(running(stub.url(), "t"));
        Placement p = shared(joins);
        assertTrue(p.onServer(), "nothing runs here meanwhile");
        assertNull(p.server());
        assertEquals("Fornax4j isn't installed (NOT-INSTALLED)", p.status().get("notJoined"));
        assertThrows(Placement.InvalidServer.class, () -> p.requireLocal(PlacementTest.QWEN));
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().startsWith(Placement.NOT_JOINED + ": Fornax4j isn't installed")
                && e.getMessage().endsWith(Placement.NOTHING_RAN_HERE), e.getMessage());
        assertEquals(List.of(Placement.NOT_JOINED + " again: Fornax4j isn't installed (NOT-INSTALLED)"), logged);
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(3, joins.calls.get());
        assertFalse(p.status().containsKey("notJoined"));
        assertTrue(logged.getLast().contains("couldn't be joined before"), logged.toString());
    }

    /**
     * A request once the placement is closed (the backend stopping) doesn't join: a join may start the shared server,
     * which goes on after Studio quits, for a Studio that has.
     */
    @Test void aRequestAfterCloseDoesntJoin() throws Exception {
        var stub = closed(new StubFornaxServer());
        var joins = new Joins();
        joins.fail.add(new SharedServerException.NotInstalled("Fornax4j isn't installed (NOT-INSTALLED)", List.of()));
        joins.servers.add(running(stub.url(), "t"));
        Placement p = shared(joins);
        p.close();
        assertThrows(java.util.concurrent.CancellationException.class, p::served);
        assertEquals(1, joins.calls.get(), "joined at start alone");
        assertEquals(List.of(), stub.manages);
    }

    // ---- an installed launcher too old: Studio's own in its place (decision b) ----

    /** The launcher passed over is logged, in one line naming it and why, and kept for the status (step 7's offer). */
    @Test void anOlderInstallPassedOverIsLoggedAndInTheStatus() throws Exception {
        var stub = closed(new StubFornaxServer());
        var joins = new Joins();
        joins.servers.add(running(stub.url(), "t"));
        joins.passedOver = new SharedServer.OlderInstall(Path.of("/home/jo/.local/share/fornax/current/bin/fornax"),
                "0.4.8", "it is version 0.4.8, older than [0.4.9,0.5)");
        Placement p = shared(joins);
        assertEquals(List.of("passed over the installed Fornax4j launcher "
                + "/home/jo/.local/share/fornax/current/bin/fornax (0.4.8), as it is version 0.4.8, older than "
                + "[0.4.9,0.5): started the shared server with Studio's own launcher"), logged);
        assertEquals(Json.obj("launcher", "/home/jo/.local/share/fornax/current/bin/fornax", "version", "0.4.8",
                "reason", "it is version 0.4.8, older than [0.4.9,0.5)"), p.status().get("olderInstall"));
    }

    // ---- what the shared server doesn't do for Studio (decisions c, d and e) ----

    /**
     * The features are a server's; video and setting the Hugging Face token are refused saying plainly what to do:
     * video needs Studio's own server, and the shared server reads Hugging Face's own token.
     */
    @Test void videoAndTheHubTokenSayWhatToDoInstead() throws Exception {
        var stub = closed(new StubFornaxServer());
        var joins = new Joins();
        joins.servers.add(running(stub.url(), "t"));
        Placement p = shared(joins);
        assertEquals(PlacementTest.SERVER_FEATURES, p.status().get("features"));
        var video = assertThrows(Features.NotSupported.class, () -> Features.require(p, Features.Feature.VIDEO));
        assertEquals(Features.VIDEO_NEEDS_OWN_SERVER, video.getMessage());
        assertTrue(video.getMessage().startsWith("Video needs Studio's own server"), video.getMessage());
        assertEquals(Features.NOT_SUPPORTED_CODE, video.code, "the page's code, as with any server");
        var token = assertThrows(Features.NotSupported.class, () -> Features.require(p, Features.Feature.HUB_TOKEN));
        assertEquals(Features.HUB_TOKEN_SHARED, token.getMessage());
        assertTrue(token.getMessage().contains("HF_TOKEN"), token.getMessage());
        // with any other server, as before
        try (var other = new Placement(stub.url(), null, true, true)) {
            assertEquals(Features.NOT_SUPPORTED,
                    assertThrows(Features.NotSupported.class, () -> Features.require(other, Features.Feature.VIDEO))
                            .getMessage());
        }
    }

    /** The app's plugins are Studio's own server's: with the shared one, the start says they aren't loaded. */
    @Test void pluginsSayTheyNeedStudiosOwnServer() {
        assertEquals(List.of(), StudioServer.sharedNotes(StudioServer.Embedding.NONE));
        assertEquals(List.of(StudioServer.PLUGINS_NEED_OWN_SERVER),
                StudioServer.sharedNotes(StudioServer.Embedding.of("/x/plugins.json", null, null)));
        assertEquals(List.of(StudioServer.PLUGINS_NEED_OWN_SERVER),
                StudioServer.sharedNotes(StudioServer.Embedding.of(null, null, "voice")));
        assertTrue(StudioServer.PLUGINS_NEED_OWN_SERVER.startsWith("plugins need Studio's own server"));
    }

    // ---- the settings ----

    /** FORNAX_STUDIO_SERVER_COMMAND: a full path, or unset for none. */
    @Test void theServerCommandIsAFullPathOrNone() {
        assertNull(StudioServer.serverCommand(null));
        assertNull(StudioServer.serverCommand("  "));
        assertEquals(Path.of("/opt/studio/fornax"), StudioServer.serverCommand(" /opt/studio/fornax "));
        var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.serverCommand("bin/fornax"));
        assertTrue(e.getMessage().startsWith(StudioServer.SERVER_COMMAND) && e.getMessage().contains("bin/fornax"),
                e.getMessage());
    }
}
