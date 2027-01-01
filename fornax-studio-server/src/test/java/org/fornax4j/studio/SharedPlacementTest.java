package org.fornax4j.studio;

import org.fornax4j.api.Fornax;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServerException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.server.FornaxServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio on the shared server ({@code FORNAX_STUDIO_ENGINE=shared}, fornax4j#1205): asked through fornax-api's
 * {@link Fornax#shared(SharedServer.Options)}, its requests placed as on any server, and joined again by that client
 * when the server restarts, with its one rule for what is sent again (fornax4j#1264): a request no server could have
 * acted on (a 401 for the old token, a connection never made) is sent once more; one lost once sent fails, and is
 * never sent again. A real {@link FornaxServer} that writes its discovery file in a data directory under tmp, found as
 * SharedServer finds the user's, with a stand-in model so that no engine loads; and {@link StubFornaxServer}s shared as
 * a run of the shared server is ({@link StubFornaxServer#shareAs}), which a test restarts with a new token, or stops.
 * No launcher runs: SharedServer's own tests run those (stand-ins in fornax-api, the real one in fornax-cli).
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the discovery file's owner-only folders, as POSIX has them")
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

    /** The data directory the tests' shared server is found in. */
    private Path data() { return dir.resolve("data"); }

    /** {@link StudioServer#sharedOptions}' kind, on {@code data}: the server running there, never one started. */
    static SharedServer.Options.Builder joinOnly(Path data) {
        return SharedServer.Options.builder().dataDir(data).start(false).clientVersion(null)
                .timeout(Duration.ofSeconds(5));
    }

    /** What opens the client, as the backend does ({@link Fornax#shared(SharedServer.Options)}), counting its calls. */
    static final class Opens implements Function<SharedServer.Options, Fornax> {
        final List<RuntimeException> fail = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile SharedServer.OlderInstall passedOver;
        /** The options the placement opened the client with, its onRejoin among them. */
        volatile SharedServer.Options options;

        @Override public Fornax apply(SharedServer.Options options) {
            this.options = options;
            int n = calls.getAndIncrement();
            if (passedOver != null) options.olderInstall().accept(passedOver);
            if (n < fail.size() && fail.get(n) != null) throw fail.get(n);
            return Fornax.shared(options);
        }
    }

    private Placement shared(Opens opens) { return closed(Placement.shared(joinOnly(data()), opens, logged::add)); }

    private Placement shared() { return shared(new Opens()); }

    /** A stub shared as the data directory's server, with {@code token}. */
    private StubFornaxServer stub(String token) throws Exception {
        return closed(new StubFornaxServer()).shareAs(data(), token);
    }

    /** How many of {@code stub}'s requests were for {@code path}. */
    private static long asked(StubFornaxServer stub, String path) {
        return stub.paths.stream().filter(path::equals).count();
    }

    // ---- a real server, found as SharedServer finds one ----

    /** A Fornax4j Server for {@code data}, as {@code fornax server --detach} starts one: found by its server.json. */
    private FornaxServer serverFor(Path data, int port) throws Exception {
        return closed(FornaxServer.builder().host("127.0.0.1").port(port).dataDir(data).discovery(true)
                .standIn(new EmbeddedServerTest.Ears()).hub(FornaxHub.builder().cacheRoot(dir.resolve("hub"))
                        .token((String) null).build())
                .log(s -> {}).build().start());
    }

    /**
     * Joined through Fornax.shared: the server the data directory attests, asked with its token, its placement a
     * server's, provided by the backend, and shared; and the server that took its place, joined again by the client,
     * which the status and the log then name.
     */
    @Test void theSharedServerIsJoinedThroughFornaxSharedAndAgainWhenItRestarts() throws Exception {
        Path data = data();
        FornaxServer first = serverFor(data, 0);
        Placement p = closed(Placement.shared(joinOnly(data), Fornax::shared, logged::add));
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
        assertEquals(List.of(), p.served(), "never connected to the old one: joined again, and sent once more");
        assertEquals("http://127.0.0.1:" + second.port(), p.server());
        assertEquals("http://127.0.0.1:" + second.port(), p.status().get("server"));
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().startsWith("joined the shared Fornax4j server again, at http://127.0.0.1:"
                + second.port() + " (pid "), logged.getFirst());
    }

    // ---- what is sent again: fornax-api's one rule ----

    /**
     * A 401, as a restarted server's to the old token, which it never acted on: joined again, and sent once more, once;
     * the status and the log say the server joined. Refused again there, it is the request's error: never a loop.
     */
    @Test void aRefusedTokenIsSentOnceMore() throws Exception {
        var stub = stub("token-1");
        Placement p = shared();
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        stub.shareAs(data(), "token-2");   // restarted, with a new token, on the same port
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(3, asked(stub, "/v1/models"), "once, refused once, and once more");
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().startsWith("joined the shared Fornax4j server again, at " + stub.url()),
                logged.getFirst());

        stub.key = "token-3";   // refuses the token its discovery file gives: sent once more, then the request's error
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().contains("refused the key"), e.getMessage());
        assertEquals(5, asked(stub, "/v1/models"), "sent once more, no more");
        assertFalse(e.getMessage().contains("token-"), "never the token: " + e.getMessage());
    }

    /** A load refused for the old token is sent once more too, on its own thread, to the server joined. */
    @Test void aLoadRefusedForTheOldTokenIsSentOnceMore() throws Exception {
        var stub = stub("token-1");
        Placement p = shared();
        stub.shareAs(data(), "token-2");
        var loaded = p.answer(p.manage("qwen3-0.6b", Placement.Manage.LOAD), System.nanoTime() + 10_000_000_000L);
        assertNotNull(loaded);
        assertEquals(List.of("load qwen3-0.6b"), stub.manages, "refused once, unread, then loaded once");
        assertEquals(1, logged.size(), logged.toString());
    }

    /**
     * A server that went, a connection to it never made: the one that took its place (another port, another token)
     * is joined, and the request sent there; the status's server, and its health, are that one's.
     */
    @Test void aServerNeverConnectedToIsJoinedAgainAndTheStatusFollows() throws Exception {
        var gone = stub("t1");
        Placement p = shared();
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        gone.close();
        var next = stub("t2");
        next.served = Map.of("qwen3-4b", List.of("chat"));
        assertEquals("qwen3-4b", p.served().getFirst().id());
        assertEquals(next.url(), p.server());
        int before = next.paths.size();
        assertEquals(next.url(), p.status().get("server"));
        assertEquals(List.of("/health"), next.paths.subList(before, next.paths.size()), "its health asked there");
        assertEquals("Bearer t2", next.auths.getLast(), "with the token the server joined has");
        assertEquals(List.of("joined the shared Fornax4j server again, at " + next.url() + " (pid "
                + ProcessHandle.current().pid() + "), as a request found it stopped or restarted"), logged);
    }

    /**
     * A load sent, and lost with its server (gone mid-load, restarted on another port, with another token), may be
     * under way: it fails as the server lost, and is never sent again, to that server or the one joined after. The
     * next request, which can't connect, joins the new one.
     */
    @Test void aLoadLostOnceSentIsntSentAgainAfterARestart() throws Exception {
        var old = stub("token-1");
        Placement p = shared();
        old.dropManage = true;   // takes the load, and hangs up
        var task = p.manage("qwen3-0.6b", Placement.Manage.LOAD);
        var e = assertThrows(Placement.ServerFailure.class, () -> p.answer(task, System.nanoTime() + 10_000_000_000L));
        assertTrue(e.getMessage().startsWith("can't reach the server (" + old.url() + ")"), e.getMessage());
        old.close();
        var next = stub("token-2");
        assertEquals(List.of("load qwen3-0.6b"), old.manages, "sent once");
        assertEquals(List.of(), logged, "nothing joined for the lost load");
        assertEquals("qwen3-0.6b", p.served().getFirst().id(), "the next request joins the new server");
        assertEquals(next.url(), p.server());
        assertEquals(List.of(), next.manages, "the lost load never sent again");
        assertEquals(1, logged.size(), logged.toString());
    }

    /**
     * A generation sent, and lost with its server (gone mid-image, another started in its place), may have run: it
     * fails as the server lost, and is never sent again, to that server or the one joined after.
     */
    @Test void anImageLostOnceSentIsntSentAgainAfterARestart() throws Exception {
        var old = stub("token-1");
        old.served = Map.of("qwen-image", List.of("image"));
        Placement p = shared();
        var images = p.remote(new Placement.Where("qwen-image", old.url()), org.fornax4j.api.ImageMaker.class);
        old.dropWork = true;   // takes the image, and hangs up
        var e = assertThrows(RuntimeException.class,
                () -> images.generate(org.fornax4j.api.ImageRequest.of("a fox")));
        assertInstanceOf(Placement.ServerFailure.class, p.failure(e), e.toString());
        old.close();
        var next = stub("token-2");
        assertEquals(1, old.work.size(), "sent once");
        assertEquals(List.of(), next.work, "never sent again");
        assertEquals(List.of(), logged, "nothing joined for the lost image");
    }

    /**
     * Two joins close on each other, on two threads, may tell onRejoin in either order. A notice of the older server
     * that arrives after the newer one's (here, told again once the newer is joined, the deterministic equivalent)
     * leaves the status and health on the server the client is on now, as the placement reads that, not the notice.
     */
    @Test void anOnRejoinNoticeOutOfOrderLeavesTheStatusOnTheServerNow() throws Exception {
        var old = stub("t1");
        var opens = new Opens();
        Placement p = shared(opens);
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        old.close();
        var next = stub("t2");
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(next.url(), p.server());
        var stale = new org.fornax4j.api.ServerDiscovery.RunningServer(java.net.URI.create(old.url()),
                java.net.URI.create(old.url()).getPort(), ProcessHandle.current().pid(), "0.4.9",
                org.fornax4j.api.Secret.of("t1"), java.time.Instant.now(), null);
        opens.options.onRejoin().accept(stale);   // the older join's notice, late
        assertEquals(next.url(), p.server());
        int before = next.paths.size();
        assertEquals(next.url(), p.status().get("server"));
        assertEquals(List.of("/health"), next.paths.subList(before, next.paths.size()), "its health asked there");
        assertEquals("Bearer t2", next.auths.getLast());
        assertTrue(logged.getLast().startsWith("joined the shared Fornax4j server again, at " + next.url()),
                logged.getLast());
    }

    /**
     * A request whose join after a restart takes longer than Studio's usual wait for a server (here its discovery
     * check held a second, for a wait of 300 ms, standing in for a cold start) waits for it, as the wait on the shared
     * server covers a start's own timeout, and is answered rather than failed.
     */
    @Test void aRequestWhoseRejoinIsSlowerThanTheUsualWaitIsAnswered() throws Exception {
        var old = stub("t1");
        Placement p = shared();
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        old.close();
        var next = stub("t2");
        next.challengeDelay = Duration.ofSeconds(1);
        Duration before = Placement.askTimeout;
        Placement.askTimeout = Duration.ofMillis(300);
        try {
            long start = System.nanoTime();
            assertEquals("qwen3-0.6b", p.served().getFirst().id());
            assertTrue(System.nanoTime() - start > 300_000_000L, "longer than the usual wait");
            assertEquals(next.url(), p.server());
        } finally {
            Placement.askTimeout = before;
        }
    }

    /** A load lost on a server still there isn't sent again either, and its connection is kept. */
    @Test void aLoadLostOnAServerStillThereIsntSentAgain() throws Exception {
        var stub = stub("t");
        Placement p = shared();
        stub.dropManage = true;
        var task = p.manage("qwen3-0.6b", Placement.Manage.LOAD);
        assertThrows(Placement.ServerFailure.class, () -> p.answer(task, System.nanoTime() + 10_000_000_000L));
        assertEquals(List.of("load qwen3-0.6b"), stub.manages, "sent once");
        assertEquals(List.of(), logged, "not joined again");
        stub.dropManage = false;
        assertEquals("qwen3-0.6b", p.served().getFirst().id(), "its connection kept");
        assertEquals(List.of(), logged);
    }

    /**
     * A server gone, with none to join in its place: the request's error says it couldn't be joined, in SharedServer's
     * words, and that is logged.
     */
    @Test void aRejoinThatFailsIsTheRequestsError() throws Exception {
        var gone = stub("t");
        Placement p = shared();
        gone.close();   // its discovery file left behind, stale
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().startsWith(Placement.NOT_JOINED + ": ")
                && e.getMessage().endsWith(Placement.NOTHING_RAN_HERE), e.getMessage());
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().startsWith(Placement.NOT_JOINED + " again: "), logged.getFirst());
        assertFalse(p.status().containsKey("notJoined"), "joined once: the status keeps its server");
    }

    // ---- joining at start ----

    /**
     * A server that can't be joined at start doesn't stop the backend: the status says why, each request tries to join
     * it, once, before sending anything, and is that one's error; one that then can be is used, and that is logged.
     */
    @Test void aServerThatCantBeJoinedAtStartIsTriedAgainByEachRequest() throws Exception {
        var stub = stub("t");
        var opens = new Opens();
        var notInstalled = new SharedServerException.NotInstalled("Fornax4j isn't installed (NOT-INSTALLED)",
                List.of());
        opens.fail.addAll(List.of(notInstalled, notInstalled));
        Placement p = shared(opens);
        assertTrue(p.onServer(), "nothing runs here meanwhile");
        assertNull(p.server());
        assertEquals("Fornax4j isn't installed (NOT-INSTALLED)", p.status().get("notJoined"));
        assertThrows(Placement.InvalidServer.class, () -> p.requireLocal(PlacementTest.QWEN));
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().startsWith(Placement.NOT_JOINED + ": Fornax4j isn't installed")
                && e.getMessage().endsWith(Placement.NOTHING_RAN_HERE), e.getMessage());
        assertEquals(List.of(Placement.NOT_JOINED + " again: Fornax4j isn't installed (NOT-INSTALLED)"), logged);
        assertEquals(0, asked(stub, "/v1/models"), "nothing sent while it couldn't be joined");
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(3, opens.calls.get());
        assertFalse(p.status().containsKey("notJoined"));
        assertEquals(stub.url(), p.status().get("server"));
        assertEquals("joined the shared Fornax4j server, at " + stub.url() + " (pid " + ProcessHandle.current().pid()
                + "), as it couldn't be joined before", logged.getLast());
    }

    /**
     * On Windows with no server running, {@code Fornax.shared} can't start one and throws
     * {@link UnsupportedOperationException}: the backend still starts, its status says why, and a request tries again,
     * failing so, until a server runs.
     */
    @Test void windowsWithNoServerRunningIsNotJoinedAndTriedAgain() throws Exception {
        var opens = new Opens();
        var windows = new UnsupportedOperationException("starting the shared Fornax4j server isn't available on "
                + "Windows yet (WINDOWS)");
        opens.fail.addAll(List.of(windows, windows));
        Placement p = shared(opens);
        assertEquals(windows.getMessage(), p.status().get("notJoined"));
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().startsWith(Placement.NOT_JOINED + ": " + windows.getMessage()), e.getMessage());
        assertEquals(List.of(Placement.NOT_JOINED + " again: " + windows.getMessage()), logged);
        var stub = stub("t");   // one started by hand: the next request joins it
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(stub.url(), p.server());
        assertFalse(p.status().containsKey("notJoined"));
    }

    /**
     * A request once the placement is closed (the backend stopping) doesn't join: a join may start the shared server,
     * which goes on after Studio quits, for a Studio that has.
     */
    @Test void aRequestAfterCloseDoesntJoin() throws Exception {
        var stub = stub("t");
        var opens = new Opens();
        opens.fail.add(new SharedServerException.NotInstalled("Fornax4j isn't installed (NOT-INSTALLED)", List.of()));
        Placement p = shared(opens);
        p.close();
        assertThrows(java.util.concurrent.CancellationException.class, p::served);
        assertEquals(1, opens.calls.get(), "joined at start alone");
        assertEquals(0, stub.requests.get() - asked(stub, "/health"), "nothing asked but discovery's check");
    }

    // ---- an installed launcher too old: Studio's own in its place (decision b) ----

    /** The launcher passed over is logged, in one line naming it and why, and kept for the status (step 7's offer). */
    @Test void anOlderInstallPassedOverIsLoggedAndInTheStatus() throws Exception {
        stub("t");
        var opens = new Opens();
        opens.passedOver = new SharedServer.OlderInstall(Path.of("/home/jo/.local/share/fornax/current/bin/fornax"),
                "0.4.8", "it is version 0.4.8, older than [0.4.9,0.5)");
        Placement p = shared(opens);
        assertEquals(List.of("passed over the installed Fornax4j launcher "
                + "/home/jo/.local/share/fornax/current/bin/fornax (0.4.8), as it is version 0.4.8, older than "
                + "[0.4.9,0.5): started the shared server with Studio's own launcher"), logged);
        assertEquals(Json.obj("launcher", "/home/jo/.local/share/fornax/current/bin/fornax", "version", "0.4.8",
                "reason", "it is version 0.4.8, older than [0.4.9,0.5)"), p.status().get("olderInstall"));
    }

    // ---- what the shared server doesn't do for Studio (decisions c, d and e) ----

    /**
     * The features are a server's, video's among them (#1206); setting the Hugging Face token is refused saying plainly
     * what to do: the shared server reads its model cache's token file, never HF_TOKEN.
     */
    @Test void theHubTokenSaysWhatToDoInstead() throws Exception {
        var stub = stub("t");
        Placement p = shared();
        assertEquals(PlacementTest.SERVER_FEATURES, p.status().get("features"));
        Features.require(p, Features.Feature.VIDEO);   // made on the shared server, as on any (#1206)
        var token = assertThrows(Features.NotSupported.class, () -> Features.require(p, Features.Feature.HUB_TOKEN));
        assertEquals(Features.HUB_TOKEN_SHARED, token.getMessage());
        assertTrue(token.getMessage().contains("model cache's token file alone, never HF_TOKEN"), token.getMessage());
        assertEquals(Features.NOT_SUPPORTED_CODE, token.code, "the page's code, as with any server");
        // with any other server, as before
        try (var other = new Placement(stub.url(), null, true, true)) {
            assertEquals(Features.NOT_SUPPORTED,
                    assertThrows(Features.NotSupported.class, () -> Features.require(other, Features.Feature.HUB_TOKEN))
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

    // ---- Studio's Stop server and Start server (fornax4j#1383) ----

    /** The shared server's stand-in now, null once stopped; what each join asked for, start or not. */
    private volatile StubFornaxServer current;
    private final List<Boolean> starting = new CopyOnWriteArrayList<>();
    private final AtomicInteger startedOnes = new AtomicInteger();
    /** {@link #studioOnShared}'s placement. */
    private Placement sharedPlacement;
    /** {@link #studioOnShared}'s models here. */
    private Studio sharedStudio;

    /**
     * What opens the client, as the backend's does, but where a join that may start one finds none running, a stand-in
     * is started in its place, as the launcher would start a server: no launcher runs.
     */
    private Fornax openStarting(SharedServer.Options options) {
        starting.add(options.start());
        RuntimeException fails = openFails;
        if (fails != null) throw fails;
        if (options.start() && current == null) {
            try { current = stub("token-" + startedOnes.incrementAndGet()); }
            catch (Exception e) { throw new AssertionError(e); }
        }
        Fornax f = Fornax.shared(options);
        opened.add(f);
        return f;
    }

    /** What {@link #openStarting} throws, when set: a join that fails for another reason than none running. */
    private volatile RuntimeException openFails;

    /** Every client {@link #openStarting} opened, in turn. */
    private final List<Fornax> opened = new CopyOnWriteArrayList<>();

    /** Studio's server over a shared placement whose joins may start the server, its stop a stand-in's. */
    private StudioServer studioOnShared() throws Exception {
        current = stub("token-0");
        Placement p = sharedPlacement = Placement.shared(joinOnly(data()).start(true), this::openStarting, logged::add);
        var studio = sharedStudio = closed(new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null,
                java.util.EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs")));
        var server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, p);
        closing.add(server::stop);
        server.start(() -> null);
        server.stopShared = () -> {
            current.close();   // gone: its port shut, so its server.json no longer proves itself
            current = null;
            return new SharedServer.StopResult(SharedServer.StopResult.Outcome.STOPPED, 7, "stopped it");
        };
        return server;
    }

    private Map<String, Object> call(StudioServer server, String method, String path) throws Exception {
        var r = send(server, method, path, java.net.http.HttpRequest.BodyPublishers.noBody());
        assertEquals(200, r.statusCode(), r.body());
        return Json.object(r.body());
    }

    /**
     * With the shared server, video models are the server's, as every other kind's (#1206): listed as it lists them, by
     * Studio's id for the set ({@code video:ltx-2.5-distilled}, the server's {@code ltx-2.5-distilled}), loaded and pinned
     * there; and a clip is made there, through the server Studio joined, written to the outputs as one made here.
     */
    @SuppressWarnings("unchecked")
    @Test void videoModelsAreTheServersAndAClipIsMadeThere() throws Exception {
        var server = studioOnShared();
        current.served = Map.of("qwen3-0.6b", List.of("chat"), "ltx-2.5-distilled", List.of("video"));
        var models = (List<Map<String, Object>>) (List<?>) Json.list(call(server, "GET", "/api/models"), "models");
        assertEquals(List.of("chat:qwen3-0.6b", "video:ltx-2.5-distilled"),
                models.stream().map(m -> (String) m.get("id")).sorted().toList(), "the server's alone: none of this computer's");
        var ltx = models.stream().filter(m -> m.get("id").equals("video:ltx-2.5-distilled")).findFirst().orElseThrow();
        assertEquals("video", ltx.get("kind"));
        assertEquals(true, ltx.get("available"), "the server has it");
        assertEquals(List.of(), ltx.get("parts"), "its files are the server's");
        assertEquals(Features.Use.SERVER.key, ((Map<?, ?>) call(server, "GET", "/api/placement").get("features")).get("video"));

        for (String route : List.of("/api/models/load", "/api/models/pin"))
            assertEquals(200, post(server, route, "{\"id\": \"video:ltx-2.5-distilled\"}").statusCode(), route);
        assertEquals(List.of("load ltx-2.5-distilled", "pin ltx-2.5-distilled"), current.manages);

        current.videoPolls.add("\"status\":\"completed\",\"progress\":100");
        var r = post(server, "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"a fox\", \"frames\": 9}");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("event: done"), r.body());
        var done = Json.object(r.body().substring(r.body().indexOf("event: done\ndata: ") + "event: done\ndata: ".length()).strip());
        assertEquals(current.url(), done.get("ranOn"));
        assertArrayEquals(StubFornaxServer.MP4, java.nio.file.Files.readAllBytes(Path.of((String) done.get("file"))));
        assertEquals("ltx-2.5-distilled", current.work.getFirst().get("model"));
    }

    /**
     * A shared server with no ffmpeg says it makes no videos ({@code "video": false}): video is off in the placement,
     * and a clip or a video model's load is refused in plain words, nothing sent there (#1206).
     */
    @Test void aSharedServerWithNoFfmpegHasVideoOff() throws Exception {
        var server = studioOnShared();
        current.served = Map.of("ltx-2.5-distilled", List.of("video"));
        current.health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, \"video\": false}";
        var features = (Map<?, ?>) call(server, "GET", "/api/placement").get("features");
        assertEquals(Features.Use.OFF.key, features.get("video"));
        for (var ask : List.of(List.of("/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"a fox\"}"),
                List.of("/api/models/load", "{\"id\": \"video:ltx-2.5-distilled\"}"))) {
            var r = post(server, ask.get(0), ask.get(1));
            assertEquals(409, r.statusCode(), r.body());
            assertEquals(Json.obj("error", Features.VIDEO_OFF, "code", Features.OFF_CODE, "feature", "video"),
                    Json.object(r.body()), ask.get(0));
        }
        assertEquals(List.of(), current.work);
        assertEquals(List.of(), current.manages);
    }

    /**
     * The shared server stopped and another started in its place mid-clip: the job, which only the server that took it
     * had, is lost, and the stream says so naming the server it was on, as for any request lost once sent, soon rather
     * than after a poll's retries; nothing is written. Stopped with Stop server, a clip is refused before the stream,
     * as any request then is, and none starts.
     */
    @Test void aSharedServerStoppedMidClipIsTheStreamsError() throws Exception {
        var server = studioOnShared();
        current.served = Map.of("ltx-2.5-distilled", List.of("video"));
        var first = current;
        var stream = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return post(server, "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"a fox\"}").body(); }
            catch (Exception e) { throw new AssertionError(e); }
        });
        String job = "GET /v1/videos/" + StubFornaxServer.VIDEO_ID;
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!first.videoAsks.contains(job) && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(first.videoAsks.contains(job), "followed: " + first.videoAsks);
        first.close();   // stopped, and another run started: another port, another token
        current = stub("token-restarted");
        String s = stream.get(20, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(s.contains("event: error\ndata: "), s);
        String said = Json.str(Json.object(s.substring(s.indexOf("event: error\ndata: ") + "event: error\ndata: ".length()).lines()
                .findFirst().orElseThrow()), "message", "");
        assertTrue(said.startsWith("can't reach the server (" + first.url() + ")"), said);
        assertFalse(s.contains("event: done"), s);
        assertEquals(List.of(), current.videoAsks, "the new run never had the job: " + current.videoAsks);
        assertFalse(java.nio.file.Files.exists(dir.resolve("outputs")) && java.nio.file.Files.list(dir.resolve("outputs"))
                .anyMatch(f -> f.getFileName().toString().endsWith(".mp4")), "nothing written");

        call(server, "POST", "/api/server/stop");
        var refused = post(server, "/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"a fox\"}");
        assertEquals(502, refused.statusCode(), refused.body());
        assertTrue(Json.str(Json.object(refused.body()), "error", "").startsWith(Placement.NOT_JOINED), refused.body());
    }

    private static java.net.http.HttpResponse<String> post(StudioServer server, String path, String body) throws Exception {
        return send(server, "POST", path, java.net.http.HttpRequest.BodyPublishers.ofString(body));
    }

    private static java.net.http.HttpResponse<String> send(StudioServer server, String method, String path,
                                                           java.net.http.HttpRequest.BodyPublisher body) throws Exception {
        try (var http = java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()) {
            return http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + server.port()
                    + path)).timeout(Duration.ofSeconds(30)).method(method, body).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    /**
     * Stop server holds Studio off the shared server: a request that needs it doesn't start one (joins only, and
     * fails, as none runs), and the status says stopped; Start server ends that, starting one, and the next request
     * joins it; a second Start finds Studio on it already.
     */
    @Test void afterStopNothingOfStudiosStartsTheServerUntilStart() throws Exception {
        var server = studioOnShared();
        Placement p = sharedPlacement;
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertFalse(call(server, "GET", "/api/placement").containsKey("stopped"));

        var stopped = call(server, "POST", "/api/server/stop");
        assertEquals("stopped", stopped.get("outcome"), stopped.toString());
        assertEquals(true, call(server, "GET", "/api/placement").get("stopped"));
        starting.clear();
        var e = assertThrows(Placement.ServerFailure.class, p::served);
        assertTrue(e.getMessage().startsWith(Placement.NOT_JOINED), e.getMessage());
        assertEquals(List.of(false), starting, "joined only: never a start");
        assertNull(current, "no server was started");
        assertEquals(0, startedOnes.get());

        var started = call(server, "POST", "/api/server/start");
        assertEquals("started", started.get("outcome"), started.toString());
        assertEquals(1, startedOnes.get());
        assertFalse(call(server, "GET", "/api/placement").containsKey("stopped"));
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals("joined", call(server, "POST", "/api/server/start").get("outcome"));
        assertEquals(1, startedOnes.get(), "nothing more started");
    }

    /** Stopped, while another app starts the server: a request joins that one, and Start says it found it. */
    @Test void whileStoppedARunningServerIsJoinedAndStartFindsIt() throws Exception {
        var server = studioOnShared();
        Placement p = sharedPlacement;
        call(server, "POST", "/api/server/stop");
        current = stub("another-apps");
        assertEquals("qwen3-0.6b", p.served().getFirst().id(), "joined, as it runs");
        assertEquals(true, p.status().get("stopped"), "still not one to start it");
        Fornax joinedOnly = opened.getLast();
        var found = call(server, "POST", "/api/server/start");
        assertEquals("found", found.get("outcome"), found.toString());
        // the client that joined while held off, which never starts the server, is closed for the one opened at start
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class,
                () -> joinedOnly.takesContextSizes("qwen3-0.6b")).getMessage());
        assertNotSame(joinedOnly, opened.getLast());
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        assertEquals(0, startedOnes.get());
        assertFalse(p.stopped());
    }

    /** Stopped by another app (fornax server stop), not by Studio: Start doesn't say joined, but starts it again. */
    @Test void startAfterAnotherAppStoppedTheServerStartsIt() throws Exception {
        var server = studioOnShared();
        Placement p = sharedPlacement;
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        current.close();   // gone, while Studio's client is still on it and isn't holding off
        current = null;
        var started = call(server, "POST", "/api/server/start");
        assertEquals("started", started.get("outcome"), started.toString());
        assertEquals(1, startedOnes.get());
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
    }

    /** Start whose join fails for another reason than none running: could_not_start, saying why, and no longer held. */
    @Test void aStartThatCantJoinSaysWhy() throws Exception {
        var server = studioOnShared();
        Placement p = sharedPlacement;
        call(server, "POST", "/api/server/stop");
        openFails = new IllegalStateException("the server at http://127.0.0.1:1 is version 0.1.0");
        var r = call(server, "POST", "/api/server/start");
        assertEquals(Map.of("outcome", "could_not_start", "reason", "the server at http://127.0.0.1:1 is version 0.1.0"),
                r);
        assertFalse(p.stopped(), "Start ends the holding off all the same");
        assertEquals("the server at http://127.0.0.1:1 is version 0.1.0", p.status().get("notJoined"));
        assertEquals(0, startedOnes.get());
    }

    /** A stop that fails leaves the server running: Studio stops holding off it, and joins it again at once. */
    @Test void aStopThatFailsEndsTheHoldingOff() throws Exception {
        var server = studioOnShared();
        Placement p = sharedPlacement;
        server.stopShared = () -> new SharedServer.StopResult(SharedServer.StopResult.Outcome.COULD_NOT_STOP, 7,
                "it hadn't ended");
        var r = call(server, "POST", "/api/server/stop");
        assertEquals("could_not_stop", r.get("outcome"));
        assertFalse(p.stopped());
        assertFalse(call(server, "GET", "/api/placement").containsKey("stopped"));
        assertEquals("qwen3-0.6b", p.served().getFirst().id());
        // one too old to stop (#1452) runs on too, and is could_not_stop on the wire with its words, the outcomes a
        // Studio app of any version knows
        server.stopShared = () -> new SharedServer.StopResult(SharedServer.StopResult.Outcome.PREDATES_STOP, 7,
                "this server (version 0.4.10, pid 7) predates stop", "0.4.10");
        r = call(server, "POST", "/api/server/stop");
        assertEquals(Map.of("outcome", "could_not_stop", "pid", 7L,
                "reason", "this server (version 0.4.10, pid 7) predates stop"), r);
        assertFalse(p.stopped());
        assertFalse(call(server, "GET", "/api/placement").containsKey("stopped"));
        // and one that throws, likewise
        server.stopShared = () -> { throw new IllegalStateException("no"); };
        assertThrows(IllegalStateException.class, server::stopServer);
        assertFalse(p.stopped());
    }

    /** Start on an engine that isn't the shared server: it doesn't start that server, and says so. */
    @Test void startOnAnotherEngineSaysItIsntOnTheSharedServer() {
        try (var here = Placement.here()) {
            var r = here.startShared();
            assertEquals("could_not_start", r.get("outcome"));
            assertTrue(((String) r.get("reason")).startsWith("Studio doesn't run its models on the shared"), r.toString());
            here.holdOff();
            assertFalse(here.stopped());
        }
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
