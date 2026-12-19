package org.fornax4j.server;

import org.fornax4j.api.Capability;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.Priority;
import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.AccessRefusedException;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.Admission;
import org.fornax4j.api.plugin.AllowedModels;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.RequestHead;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.api.spi.LocalProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The server's extension points for an organisation's own access rules and records ({@link Access}), end to end over
 * HTTP on stub engines: a plugin given to the builder supplies each point the settings name, and the tests make it
 * refuse, throw, hang, change its mind, or fail to record. With none named, {@link KeysServerTest} and the rest prove
 * the server unchanged.
 */
class AccessTest {
    static final String CHAT = GuardTest.CHAT;
    @TempDir Path dir;
    final StubEngines engines = new StubEngines();
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();
    /** The keys file's and the allowed-models file's clock, moved on instead of sleeping. */
    final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000_000_000L);
    FornaxServer server;

    /** A plugin that supplies what the test sets, and records what it is asked. */
    static class Points implements ServerPlugin {
        final String name;
        volatile Identifier identifier;
        volatile AccessPolicy policy;
        volatile UsageRecorder recorder;
        volatile AllowedModels list;
        volatile PluginContext ctx;
        final List<Action> asked = new CopyOnWriteArrayList<>();
        final List<Caller> askedFor = new CopyOnWriteArrayList<>();
        final List<Event> events = new CopyOnWriteArrayList<>();

        Points(String name) { this.name = name; }

        @Override public String name() { return name; }

        @Override public void start(PluginContext ctx) { this.ctx = ctx; }

        @Override public void stop() {}

        @Override public Optional<Identifier> identifier() {
            return identifier == null ? Optional.empty() : Optional.of(head -> identifier.identify(head));
        }

        @Override public Optional<AccessPolicy> accessPolicy() {
            return policy == null ? Optional.empty() : Optional.of((caller, action) -> {
                askedFor.add(caller);
                asked.add(action);
                return policy.decide(caller, action);
            });
        }

        @Override public Optional<UsageRecorder> usageRecorder() {
            return recorder == null ? Optional.empty() : Optional.of(new UsageRecorder() {
                @Override public void record(Event e) throws Exception {
                    recorder.record(e);
                    events.add(e);
                }

                @Override public void dropped(long count) throws Exception { recorder.dropped(count); }
            });
        }

        @Override public Optional<AllowedModels> allowedModels() { return Optional.ofNullable(list); }

        /** Allows all, recording each decision. */
        Points allowing() { policy = (c, a) -> Decision.allow(); return this; }

        Points recording() { recorder = e -> {}; return this; }
    }

    FornaxServer.Builder builder(Points p) {
        return FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get).plugin(p, null, Map.of());
    }

    FornaxServer start(FornaxServer.Builder b) throws Exception { return server = b.build().start(); }

    @AfterEach void stop() { if (server != null) server.close(); }

    HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> chat(String... headers) throws Exception { return post("/v1/chat/completions", CHAT, headers); }

    /** {@code a} without the id the server gave it ({@link Action#request}), as {@link Action#of} makes one. */
    static Action plain(Action a) { return a == null ? null : Action.of(a.kind(), a.model(), a.sha256(), a.via()); }

    /** {@code actions}, each {@link #plain(Action)}. */
    static List<Action> plain(List<Action> actions) { return actions.stream().map(AccessTest::plain).toList(); }

    /** The events recorded, once there are {@code n}: a request's record is written as it ends. */
    static List<Event> events(Points p, int n) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (p.events.size() < n && System.nanoTime() < deadline) Thread.sleep(10);
        return List.copyOf(p.events);
    }

    // ---- with nothing named ----

    @Test void withNothingNamedNoPluginIsAskedAndTheEnginesAreTheServersOwn() throws Exception {
        var p = new Points("rules").allowing().recording();
        p.identifier = head -> { throw new AssertionError("not named: never asked"); };
        start(builder(p));
        assertEquals(200, chat().statusCode());
        assertTrue(p.asked.isEmpty());
        assertTrue(p.events.isEmpty());
        assertSame(engines, server.engines());
        assertTrue(logged.stream().anyMatch(l -> l.matches("POST /v1/chat/completions 200 \\d+\\.\\d\\ds")), logged.toString());
    }

    // ---- decision ----

    @Test void aRefusalIsA403WithItsReasonAndNothingRuns() throws Exception {
        var p = new Points("rules");
        p.policy = (c, a) -> Decision.refuse("this model is for the research team");
        start(builder(p).decisionFrom("rules"));
        var r = chat();
        assertEquals(403, r.statusCode());
        assertTrue(r.body().contains("this model is for the research team"), r.body());
        assertTrue(r.body().contains("\"forbidden\""), r.body());
        assertTrue(engines.requests.isEmpty(), "nothing ran");
        // the default model the request got, by the id the engines list it by; the caller its key's, here none
        assertEquals(List.of(Action.of(Action.CHAT, "qwen3-4b")), plain(p.asked));
        assertEquals(Access.OPEN, p.askedFor.getFirst().name());
    }

    @Test void everyRouteThatRunsAModelIsDecidedAsItsKindBeforeItRuns() throws Exception {
        var p = new Points("rules");
        p.policy = (c, a) -> Decision.refuse("nothing runs here");
        start(builder(p).decisionFrom("rules"));
        var routes = List.of(
                List.of("/v1/chat/completions", "{\"model\": \"m\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}", Action.CHAT),
                List.of("/v1/embeddings", "{\"model\": \"m\", \"input\": \"Hi\"}", Action.EMBED),
                List.of("/v1/rerank", "{\"model\": \"m\", \"query\": \"Hi\", \"documents\": [\"Hello\"]}", Action.RERANK),
                List.of("/v1/decide", "{\"model\": \"m\", \"instruction\": \"Classify.\", \"labels\": [\"a\", \"b\"], \"inputs\": [\"x\"]}", Action.DECIDE),
                List.of("/v1/images/generations", "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"64x64\"}", Action.IMAGES),
                List.of("/v1/audio/speech", "{\"model\": \"m\", \"input\": \"Hi\"}", Action.SPEAK),
                List.of("/v1/audio/songs", "{\"model\": \"m\", \"prompt\": \"folk\", \"duration\": 1, \"seed\": 7}", Action.SONG));
        for (var q : routes) {
            p.asked.clear();
            var r = post(q.get(0), q.get(1));
            assertEquals(403, r.statusCode(), q + ": " + r.body());
            assertEquals(List.of(Action.of(q.get(2), "m")), plain(p.asked), q.get(0));
        }
        assertTrue(engines.requests.isEmpty(), "nothing ran: " + engines.requests);
    }

    @Test void theDefaultModelIsDecidedForARequestThatNamesNone() throws Exception {
        var p = new Points("rules");
        p.policy = (c, a) -> a.model().equals("qwen3-embedding-0.6b") ? Decision.refuse("no embeddings here") : Decision.allow();
        start(builder(p).decisionFrom("rules"));
        assertEquals(403, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode());
        assertEquals(200, post("/v1/embeddings", "{\"input\": \"hello\", \"model\": \"bge-m3\"}").statusCode());
        assertEquals(List.of(Action.EMBED, Action.EMBED), p.asked.stream().map(Action::kind).toList());
    }

    @Test void aLoadAndADownloadAreDecidedBeforeAnythingIsDone() throws Exception {
        var p = new Points("rules");
        p.policy = (c, a) -> a.kind().equals(Action.LOAD) || a.kind().equals(Action.DOWNLOAD) || a.kind().equals(Action.PIN)
                ? Decision.refuse("models are managed by the operator") : Decision.allow();
        start(builder(p).decisionFrom("rules"));
        assertEquals(403, post("/v1/models/qwen3-4b/load", "").statusCode());
        assertEquals(403, post("/v1/models/qwen3-4b/download", "").statusCode());
        assertEquals(403, post("/v1/models/qwen3-4b/pin", "").statusCode());
        assertEquals(List.of(Action.LOAD, Action.DOWNLOAD, Action.PIN), p.asked.stream().map(Action::kind).toList());
        assertTrue(engines.managed.isEmpty(), "nothing loaded or pinned: " + engines.managed);
    }

    /** An unload and an unpin are decided as a load and a pin are: a caller refused leaves the model as it is. */
    @Test void anUnloadAndAnUnpinAreDecidedBeforeAnythingIsDone() throws Exception {
        Files.writeString(dir.resolve(SavedPins.FILE), "{\"pinned\": [\"missing\"]}");
        var p = new Points("rules");
        p.identifier = head -> Caller.of(head.header("Authorization") == null ? "guest" : "operator");
        p.policy = (c, a) -> c.name().equals("guest") && (a.kind().equals(Action.UNLOAD) || a.kind().equals(Action.UNPIN))
                ? Decision.refuse("models are managed by the operator") : Decision.allow();
        start(builder(p).dataDir(dir).callerFrom("rules").decisionFrom("rules"));
        assertEquals(200, post("/v1/models/qwen3-4b/pin", "").statusCode());
        assertEquals(403, post("/v1/models/qwen3-4b/unload", "").statusCode());
        assertEquals(403, delete("/v1/models/qwen3-4b/pin").statusCode());
        // a saved pin of a model not here is let go by an unpin allowed, not by one refused
        assertEquals(403, delete("/v1/models/missing/pin").statusCode());
        assertEquals(List.of("missing"), SavedPins.read(dir.resolve(SavedPins.FILE)));
        assertEquals(List.of("PIN qwen3-4b"), engines.managed.stream().filter(m -> !m.endsWith("missing")).toList(),
                "still pinned and loaded");
        // the saved pin restored at start first, decided as the server's own
        assertEquals(List.of(Action.PIN, Action.PIN, Action.UNLOAD, Action.UNPIN, Action.UNPIN),
                p.asked.stream().map(Action::kind).toList());
        assertEquals(Access.SERVER, p.askedFor.getFirst());
        assertEquals(200, delete("/v1/models/qwen3-4b/pin", "Authorization", "Bearer op").statusCode());
        assertEquals(200, post("/v1/models/qwen3-4b/unload", "", "Authorization", "Bearer op").statusCode());
        assertEquals(List.of("PIN qwen3-4b", "UNPIN qwen3-4b", "UNLOAD qwen3-4b"),
                engines.managed.stream().filter(m -> !m.endsWith("missing")).toList());
    }

    /** A guest refused what the test names, and an operator (any key) allowed it. */
    static Points guestRefused(String kind) {
        var p = new Points("rules");
        p.identifier = head -> Caller.of(head.header("Authorization") == null ? "guest" : "operator");
        p.policy = (c, a) -> c.name().equals("guest") && a.kind().equals(kind)
                ? Decision.refuse("that is the operator's") : Decision.allow();
        return p;
    }

    /** Stopping a download deletes its partial files: decided as the download, one refused leaves it running. */
    @Test void cancellingADownloadIsDecidedAsTheDownload() throws Exception {
        var p = guestRefused(Action.DOWNLOAD);
        start(builder(p).callerFrom("rules").decisionFrom("rules"));
        assertEquals(202, post("/v1/models/gemma/download", "", "Authorization", "Bearer op").statusCode());
        var refused = delete("/v1/models/gemma/download");
        assertEquals(403, refused.statusCode(), refused.body());
        assertEquals(List.of("DOWNLOAD gemma"), engines.downloads, "still downloading, its files kept");
        assertEquals(200, delete("/v1/models/gemma/download", "Authorization", "Bearer op").statusCode());
        assertEquals(List.of("DOWNLOAD gemma", "CANCEL gemma"), engines.downloads);
        assertEquals(List.of(Action.of(Action.DOWNLOAD, "gemma"), Action.of(Action.DOWNLOAD, "gemma"),
                Action.of(Action.DOWNLOAD, "gemma")), plain(p.asked));
    }

    /**
     * Stopping and deleting a video job is decided as a video on its model: one refused leaves it being made. Jobs
     * aren't tied to a caller, so reading one's status isn't decided.
     */
    @Test void deletingAVideoJobIsDecidedAsAVideoOnItsModel() throws Exception {
        var begun = new CountDownLatch(1);
        var halted = new CountDownLatch(1);
        var making = new StubEngines() {
            @Override public VideoJob checkVideo(String model, org.fornax4j.api.VideoRequest request) {
                return new VideoJob(model, request.withSeed(1), 1344, 896, 2);
            }

            @Override public org.fornax4j.api.Video video(VideoJob job,
                    java.util.function.Consumer<org.fornax4j.api.VideoProgress> progress, org.fornax4j.internal.Stopper stop) {
                begun.countDown();
                long deadline = System.nanoTime() + 30_000_000_000L;
                while (!stop.requested() && System.nanoTime() < deadline) {
                    try { Thread.sleep(5); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                if (stop.requested()) halted.countDown();
                throw new java.util.concurrent.CancellationException("stopped");
            }
        };
        var p = new Points("rules");
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        p.identifier = head -> Caller.of(head.header("Authorization") == null ? "guest" : "operator");
        p.policy = (c, a) -> closed.get() ? Decision.refuse("video is closed for now") : Decision.allow();
        start(FornaxServer.builder().port(0).engines(making).log(logged::add).nanos(now::get).plugin(p, null, Map.of())
                .callerFrom("rules").decisionFrom("rules"));
        var made = post("/v1/videos", "{\"model\": \"ltx-2.5-distilled\", \"prompt\": \"a kiln\", \"frames\": 9}",
                "Authorization", "Bearer op");
        assertEquals(200, made.statusCode(), made.body());
        String id = (String) Json.object(made.body()).get("id");
        assertTrue(begun.await(30, TimeUnit.SECONDS));
        closed.set(true);
        var refused = delete("/v1/videos/" + id, "Authorization", "Bearer op");
        assertEquals(403, refused.statusCode(), refused.body());
        closed.set(false);
        var status = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/videos/" + id))
                .header("Authorization", "Bearer op").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, status.statusCode(), status.body());
        assertTrue(status.body().contains("\"in_progress\""), "still being made: " + status.body());
        assertEquals(1, halted.getCount(), "still being made");
        assertEquals(200, delete("/v1/videos/" + id, "Authorization", "Bearer op").statusCode());
        assertTrue(halted.await(30, TimeUnit.SECONDS));
        assertEquals(List.of(Action.VIDEO, Action.VIDEO, Action.VIDEO), p.asked.stream().map(Action::kind).toList());
        assertTrue(p.asked.stream().allMatch(a -> a.model().equals("ltx-2.5-distilled")), p.asked.toString());
    }

    HttpResponse<String> delete(String path, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).DELETE();
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void anImageRequestsTextEncoderIsDecidedAsItsModelIs() throws Exception {
        var p = new Points("rules");
        // a reference not in the cache is decided in its one form: owner/repo and a quant in lower case
        p.policy = (c, a) -> a.model().equals("someone/enc-gguf:q8_0") ? Decision.refuse("not that encoder") : Decision.allow();
        start(builder(p).decisionFrom("rules"));
        String body = "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"text_encoder\": \"%s\"}";
        var r = post("/v1/images/generations", body.formatted("someone/enc-GGUF:Q8_0"));
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(engines.requests.isEmpty(), "nothing drawn");
        assertEquals(200, post("/v1/images/generations", body.formatted("someone/other-GGUF:Q8_0")).statusCode());
        assertEquals(List.of("flux2-klein", "someone/enc-gguf:q8_0", "flux2-klein", "someone/other-gguf:q8_0"),
                p.asked.stream().map(Action::model).toList());
        assertEquals(Set.of(Action.IMAGES), p.asked.stream().map(Action::kind).collect(java.util.stream.Collectors.toSet()));
    }

    @Test void aPluginsImageRequestsTextEncoderIsDecidedAsItsModelIs() throws Exception {
        var drawn = new AtomicInteger();
        engines.providers = List.of(new LocalProvider() {
            @Override public Set<Capability> capabilities() { return Set.of(Capability.IMAGE); }

            @Override public Model open(String id) {
                return new org.fornax4j.api.ImageMaker() {
                    @Override public List<org.fornax4j.api.Image> generate(org.fornax4j.api.ImageRequest request) {
                        drawn.incrementAndGet();
                        return List.of();
                    }

                    @Override public java.util.concurrent.CompletableFuture<List<org.fornax4j.api.Image>> generateAsync(
                            org.fornax4j.api.ImageRequest request, java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
                        return java.util.concurrent.CompletableFuture.completedFuture(generate(request));
                    }

                    @Override public String id() { return id; }

                    @Override public Set<Capability> capabilities() { return Set.of(Capability.IMAGE); }
                };
            }

            @Override public List<ModelInfo> models() { return List.of(); }

            @Override public void close() {}
        });
        var p = new Points("rules");
        p.policy = (c, a) -> a.model().equals("/models/enc.gguf") ? Decision.refuse("not that encoder") : Decision.allow();
        start(builder(p).decisionFrom("rules"));
        var maker = p.ctx.fornax().open("flux2-klein").as(org.fornax4j.api.ImageMaker.class);
        var request = org.fornax4j.api.ImageRequest.of("p").withSize(64, 64);
        assertThrows(AccessRefusedException.class, () -> maker.generate(request.withTextEncoder("/models/enc.gguf")));
        assertEquals(0, drawn.get(), "the refused call never ran");
        maker.generate(request);
        assertEquals(1, drawn.get());
        assertEquals(List.of("flux2-klein", "/models/enc.gguf", "flux2-klein"), p.asked.stream().map(Action::model).toList());
    }

    @Test void aPathModelIsDecidedByItsRealPathHoweverItIsSpelled() throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir.resolve("m")).resolve("a.gguf"), "x");
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), file);
        String real = file.toRealPath().toString();
        List<String> spellings = List.of(dir + "/m/./a.gguf", dir + "/m/../m/a.gguf", link.toString(), real);
        var p = new Points("rules");
        p.policy = (c, a) -> a.model().equals(real) ? Decision.refuse("not that file") : Decision.allow();
        engines.providers = List.of(new Embedding());
        start(builder(p).decisionFrom("rules"));
        for (String model : spellings) {
            var r = post("/v1/embeddings", "{\"input\": \"hello\", \"model\": \"" + model + "\"}");
            assertEquals(403, r.statusCode(), model + ": " + r.body());
            // a plugin's call alike
            assertThrows(AccessRefusedException.class, () -> p.ctx.fornax().embedder(model).embed(List.of("x")), model);
        }
        assertTrue(engines.models.isEmpty(), "nothing embedded: " + engines.models);
        assertEquals(Set.of(real), p.asked.stream().map(Action::model).collect(java.util.stream.Collectors.toSet()));
        // a name that isn't a file here is its own id, as given
        assertEquals("org/name:Q8_0", Access.id("org/name:Q8_0"));
        assertEquals(dir + "/gone/./a.gguf", Access.id(dir + "/gone/./a.gguf"));
    }

    @Test void anAllowedModelsListMayGiveAPathAsTheServerListsIt() throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir.resolve("m")).resolve("a.gguf"), "x");
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), file);
        Files.writeString(dir.resolve("m/b.gguf"), "y");
        start(FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get)
                .allowedModels(allowedFile(link.toString())));
        String body = "{\"input\": \"hello\", \"model\": \"%s\"}";
        assertEquals(200, post("/v1/embeddings", body.formatted(dir + "/m/./a.gguf")).statusCode());
        assertEquals(200, post("/v1/embeddings", body.formatted(link)).statusCode());
        assertEquals(403, post("/v1/embeddings", body.formatted(dir + "/m/./b.gguf")).statusCode());
    }

    @Test void aVideoJobIsMadeUnderItsRequestsDecision() throws Exception {
        var seen = new AtomicReference<CallContext>();
        var made = new CountDownLatch(1);
        var making = new StubEngines() {
            @Override public org.fornax4j.api.Video video(VideoJob job,
                    java.util.function.Consumer<org.fornax4j.api.VideoProgress> progress, org.fornax4j.internal.Stopper stop) {
                seen.set(CallContext.current());
                made.countDown();
                throw new IllegalStateException("not made");
            }
        };
        var context = new CallContext(Caller.of("team-v"));
        try (var jobs = new VideoJobs(making, null, java.time.InstantSource.system(), 1L << 20, m -> {})) {
            CallContext.where(context, () -> jobs.submit(new Engines.VideoJob("ltx-2.5-distilled",
                    org.fornax4j.api.VideoRequest.of("a kiln").withFrames(9).withSeed(1), 1344, 896, 2)));
            assertTrue(made.await(30, TimeUnit.SECONDS));
        }
        assertSame(context, seen.get(), "the maker's thread, which has none of its own, makes it in its request's");
    }

    @Test void aPolicyThatThrowsOrAnswersNullIsA503ThatSaysNothingOfIt() throws Exception {
        var p = new Points("rules");
        p.policy = (c, a) -> { throw new IllegalStateException("secret detail"); };
        start(builder(p).decisionFrom("rules"));
        var r = chat();
        assertEquals(503, r.statusCode());
        assertFalse(r.body().contains("secret detail"), r.body());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("plugin rules failed deciding: ")), logged.toString());
        p.policy = (c, a) -> null;
        assertEquals(503, chat().statusCode());
        assertTrue(engines.requests.isEmpty());
    }

    @Test void aPolicyThatHangsIsA503AtItsTimeLimit() throws Exception {
        var p = new Points("rules");
        var interrupted = new CountDownLatch(1);
        p.policy = (c, a) -> {
            try { Thread.sleep(60_000); }
            catch (InterruptedException e) { interrupted.countDown(); throw e; }
            return Decision.allow();
        };
        start(builder(p).decisionFrom("rules").accessTimeout(Duration.ofMillis(200)));
        long t0 = System.nanoTime();
        assertEquals(503, chat().statusCode());
        assertTrue(System.nanoTime() - t0 < 10_000_000_000L);
        assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the call past its time is interrupted");
        assertTrue(engines.requests.isEmpty());
    }

    @Test void aPolicyThatChangesItsMindMidStreamLetsTheStreamEnd() throws Exception {
        var p = new Points("rules");
        var allow = new java.util.concurrent.atomic.AtomicBoolean(true);
        p.policy = (c, a) -> allow.get() ? Decision.allow() : Decision.refuse("no longer");
        engines.pieces = List.of("a", "b", "c", "d");
        engines.pieceDelayMillis = 100;
        start(builder(p).decisionFrom("rules"));
        var stream = http.sendAsync(HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofInputStream());
        var response = stream.get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        try (InputStream in = response.body()) {
            in.read(new byte[1]);   // under way
            allow.set(false);
            String rest = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(rest.contains("[DONE]"), rest);
            for (String piece : engines.pieces) assertTrue(rest.contains("\"" + piece + "\""), rest);
        }
        assertEquals(1, p.asked.size(), "decided once for the request: " + p.asked);
        assertEquals(403, chat().statusCode());   // the next request, under the rule as it is now
    }

    // ---- caller ----

    @Test void anIdentifiedCallerIsDecidedRecordedAndLogged() throws Exception {
        var p = new Points("rules").allowing().recording();
        p.identifier = head -> "Bearer team-a".equals(head.header("Authorization"))
                ? Caller.of("team-a", Priority.BACKGROUND, Map.of("team", "a")) : null;
        start(builder(p).callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        assertEquals(200, chat("Authorization", "Bearer team-a").statusCode());
        assertEquals(401, chat("Authorization", "Bearer nobody").statusCode());
        assertEquals("team-a", p.askedFor.getFirst().name());
        assertEquals(Map.of("team", "a"), p.askedFor.getFirst().attributes());
        var events = events(p, 2);
        assertEquals(Event.Outcome.COMPLETED, events.get(0).outcome());
        assertEquals("team-a", events.get(0).caller().name());
        assertEquals(Action.of(Action.CHAT, "qwen3-4b"), plain(events.get(0).action()));
        assertEquals(200, events.get(0).status());
        assertEquals(Event.Outcome.REFUSED, events.get(1).outcome());
        assertNull(events.get(1).caller());
        assertNull(events.get(1).action());
        assertEquals(401, events.get(1).status());
        assertTrue(ID.matcher(events.get(1).request()).matches(), "a record with no actions has its id too");
        assertNotEquals(events.get(0).request(), events.get(1).request());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("POST /v1/chat/completions 200 ") && l.endsWith(" caller=team-a")),
                logged.toString());
    }

    @Test void theIdentifiersCallerReplacesTheKeysOnTheRoutes() throws Exception {
        var p = new Points("rules");
        p.identifier = head -> Caller.of("anyone");
        start(builder(p).callerFrom("rules").apiKey("sk-1"));
        assertEquals(200, chat().statusCode());   // no key: the identifier decides who may call
        assertEquals(200, chat("Authorization", "Bearer wrong").statusCode());
    }

    @Test void aCallerThatThrowsIsA503AndOneThatAnswersNullA401() throws Exception {
        var p = new Points("rules");
        p.identifier = head -> { throw new IOException("directory offline"); };
        start(builder(p).callerFrom("rules"));
        var r = chat();
        assertEquals(503, r.statusCode());
        assertFalse(r.body().contains("directory offline"), r.body());
        p.identifier = head -> null;
        r = chat();
        assertEquals(401, r.statusCode());
        assertTrue(r.body().contains("\"unauthorized\""), r.body());
        assertTrue(engines.requests.isEmpty());
    }

    @Test void aCallersOwnClassLowersItsRequests() throws Exception {
        var p = new Points("rules").recording();
        var seen = new AtomicReference<Optional<Priority>>();
        p.identifier = head -> Caller.of("batch-jobs", Priority.BACKGROUND, Map.of());
        var watching = new StubEngines() {
            @Override public String chat(String model, String requestJson, boolean images, boolean tools,
                                         java.util.function.Consumer<String> onContent, org.fornax4j.internal.Stopper stop,
                                         org.fornax4j.internal.LoadListener loads) {
                seen.set(Priority.requested());
                return super.chat(model, requestJson, images, tools, onContent, stop, loads);
            }
        };
        server = FornaxServer.builder().port(0).engines(watching).log(logged::add).nanos(now::get).plugin(p, null, Map.of())
                .callerFrom("rules").recordFrom("rules").build().start();
        assertEquals(200, chat().statusCode());
        assertEquals(Optional.of(Priority.BACKGROUND), seen.get());
    }

    // ---- record ----

    @Test void aRecordThatFailsIsLoggedAndTheRequestGoesOn() throws Exception {
        var p = new Points("rules");
        var tries = new AtomicInteger();
        p.recorder = e -> { tries.incrementAndGet(); throw new IOException("disk full"); };
        start(builder(p).recordFrom("rules"));
        assertEquals(200, chat().statusCode());
        assertEquals(200, chat().statusCode());
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (tries.get() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(2, tries.get());
        assertEquals(1, logged.stream().filter(l -> l.startsWith("plugin rules failed recording a request: ")).count(),
                "once a run of failures: " + logged);
    }

    // ---- naming the suppliers ----

    @Test void aNamedSupplierMissingOrNotSuppliedStopsTheStart() {
        var p = new Points("rules");
        var missing = assertThrows(IllegalArgumentException.class, () -> builder(p).decisionFrom("other").build());
        assertTrue(missing.getMessage().contains("name plugin other for its decision, and none of its plugins is named other"),
                missing.getMessage());
        var none = assertThrows(IllegalArgumentException.class, () -> builder(new Points("rules")).recordFrom("rules").build());
        assertTrue(none.getMessage().contains("name plugin rules for its record, which it doesn't supply (its usageRecorder() is empty)"),
                none.getMessage());
        var throwing = new Points("rules") {
            @Override public Optional<Identifier> identifier() { throw new IllegalStateException("not\nready"); }
        };
        var thrown = assertThrows(IllegalArgumentException.class, () -> builder(throwing).callerFrom("rules").build());
        assertTrue(thrown.getMessage().startsWith("plugin rules failed giving the server's caller (identifier()): "),
                thrown.getMessage());
        assertFalse(thrown.getMessage().contains("\n"), thrown.getMessage());
    }

    @Test void thePluginsFileNamesSuppliersAndAJarNamedThatIsntThereStopsTheStart() throws Exception {
        Path file = PluginJars.file(dir, List.of("decision = gone", "access-timeout-ms = 250"));
        var contents = PluginsFile.contents(file);
        assertEquals("gone", contents.access().names().decision());
        assertEquals(Duration.ofMillis(250), contents.access().timeout());
        var e = assertThrows(IllegalArgumentException.class,
                () -> FornaxServer.builder().port(0).engines(engines).log(logged::add).plugins(file).build());
        assertTrue(e.getMessage().contains("name plugin gone for its decision"), e.getMessage());
        // the builder and the file naming different plugins for one point
        var p = new Points("rules").allowing();
        Path named = PluginJars.file(dir, List.of("decision = rules"));
        var both = assertThrows(IllegalArgumentException.class, () -> builder(p).plugins(named).decisionFrom("other").build());
        assertTrue(both.getMessage().contains("name two plugins for decision: other and rules"), both.getMessage());
        for (var bad : List.of("decision = Rules", "access-timeout-ms = 0", "record-wait = true")) {
            Path f = PluginJars.file(dir, List.of(bad));
            assertThrows(IllegalArgumentException.class, () -> PluginsFile.contents(f), bad);
        }
    }

    @Test void theBuildersTimeLimitMustAgreeWithThePluginsFiles() throws Exception {
        Path file = PluginJars.file(dir, List.of("access-timeout-ms = 250"));
        var lines = PluginsFile.contents(file).access();
        var timeout = assertThrows(IllegalArgumentException.class,
                () -> FornaxServer.builder().accessTimeout(Duration.ofSeconds(1)).accessSettings(lines));
        assertTrue(timeout.getMessage().contains("accessTimeout (1000 ms) and the plugins file's access-timeout-ms (250)"),
                timeout.getMessage());
        // the same in both, or given in one alone: the one given
        var same = FornaxServer.builder().accessTimeout(Duration.ofMillis(250)).accessSettings(lines);
        assertEquals(Duration.ofMillis(250), same.timeout());
        var builders = FornaxServer.builder().accessTimeout(Duration.ofSeconds(2)).accessSettings(PluginsFile.AccessLines.NONE);
        assertEquals(Duration.ofSeconds(2), builders.timeout());
        assertEquals(Access.DEFAULT_TIMEOUT, FornaxServer.builder().accessSettings(PluginsFile.AccessLines.NONE).timeout());
        // the plugins file's range, 1 ms to a minute
        for (var out : List.of(Duration.ZERO, Duration.ofNanos(999_999), Duration.ofMillis(60_001), Duration.ofDays(1))) {
            var e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().accessTimeout(out), out.toString());
            assertTrue(e.getMessage().contains("must be from 1 ms to 60 s"), e.getMessage());
        }
        FornaxServer.builder().accessTimeout(Duration.ofMillis(1)).accessTimeout(Duration.ofSeconds(60));
    }

    // ---- plugins ----

    /** A provider whose one model embeds, standing for the server's: what a plugin's Fornax runs on. */
    static final class Embedding implements LocalProvider {
        final AtomicInteger embedded = new AtomicInteger();

        @Override public Set<Capability> capabilities() { return Set.of(Capability.EMBEDDING); }

        @Override public Model open(String id) {
            return new Embedder() {
                @Override public Embeddings embed(List<String> texts) {
                    embedded.incrementAndGet();
                    return new Embeddings(new float[][]{{1f}}, 1);
                }

                @Override public String id() { return id; }

                @Override public Set<Capability> capabilities() { return Set.of(Capability.EMBEDDING); }
            };
        }

        @Override public List<ModelInfo> models() { return List.of(new ModelInfo("bge-m3", Set.of(Capability.EMBEDDING))); }

        @Override public void close() {}
    }

    @Test void aPluginsOwnCallsAreDecidedAndRecordedAsItsOwn() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules").recording();
        p.policy = (c, a) -> a.model().equals("bge-m3") ? Decision.allow() : Decision.refuse("not for plugins");
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        var fornax = p.ctx.fornax();
        assertEquals(1, fornax.embedder("bge-m3").embed(List.of("x")).tokens());
        var refused = assertThrows(AccessRefusedException.class, () -> fornax.embedder("other").embed(List.of("x")));
        assertEquals(403, refused.status());
        assertEquals("not for plugins", refused.getMessage());
        assertEquals(1, provider.embedded.get(), "the refused call never ran");
        assertEquals(List.of("(plugin rules)", "(plugin rules)"), p.askedFor.stream().map(Caller::name).toList());
        var events = events(p, 2);
        assertEquals(List.of(Event.Outcome.COMPLETED, Event.Outcome.REFUSED), events.stream().map(Event::outcome).toList());
        assertEquals(0, events.getFirst().status());
        // a model's handle taken as another interface is held to the rules too
        Model m = fornax.open("other");
        assertThrows(AccessRefusedException.class, () -> m.as(Embedder.class).embed(List.of("x")));
        // the server's own handle for an embedding app is too, outside a request as the server's own
        assertThrows(AccessRefusedException.class, () -> server.fornax().embedder("other").embed(List.of("x")));
        assertEquals(Access.SERVER, p.askedFor.getLast());
        assertNull(p.asked.getLast().via(), "the server's own, through no plugin");
        assertEquals("rules", p.asked.getFirst().via(), "the plugin's own call, through it");
    }

    @Test void aSupplierMayBeAskedForAnotherPluginsCallBeforeItsOwnStartHasReturned() throws Exception {
        engines.providers = List.of(new Embedding());
        var p = new Points("rules");   // started after "a": plugins start in the order of their names
        var startedFirst = new AtomicReference<Boolean>();
        p.policy = (c, a) -> {
            startedFirst.compareAndSet(null, p.ctx != null);
            return Decision.refuse("not yet");
        };
        var a = new ServerPlugin() {
            @Override public String name() { return "a"; }

            @Override public void start(PluginContext ctx) {
                assertThrows(AccessRefusedException.class, () -> ctx.fornax().embedder("bge-m3").embed(List.of("x")));
            }

            @Override public void stop() {}
        };
        start(builder(p).plugin(a, null, Map.of()).decisionFrom("rules"));
        assertEquals(Boolean.FALSE, startedFirst.get(), "asked while its own plugin hadn't started");
    }

    @Test void aPluginsLoadIsDecidedAndRecordedOnceThoughFornaxAsksEachProvider() throws Exception {
        var notIts = new LocalProvider() {
            @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

            @Override public Model open(String id) { return null; }

            @Override public List<ModelInfo> models() { return List.of(); }

            @Override public void close() {}
        };
        var loads = new LocalProvider() {
            @Override public Set<Capability> capabilities() { return Set.of(Capability.EMBEDDING); }

            @Override public Model open(String id) { return null; }

            @Override public List<ModelInfo> models() { return List.of(); }

            @Override public ModelInfo manage(String id, Action action) {
                return new ModelInfo(id, Set.of(Capability.EMBEDDING));
            }

            @Override public void close() {}
        };
        engines.providers = List.of(notIts, loads);
        var p = new Points("rules").recording();
        p.policy = (c, a) -> a.model().equals("nope") ? Decision.refuse("not this one") : Decision.allow();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        assertEquals("bge-m3", p.ctx.fornax().load("bge-m3").id());
        assertThrows(AccessRefusedException.class, () -> p.ctx.fornax().load("nope"));
        // records are written in order: once the refusal's is in, the load's are all in
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (p.events.stream().noneMatch(e -> e.outcome() == Event.Outcome.REFUSED) && System.nanoTime() < deadline)
            Thread.sleep(10);
        assertEquals(List.of(Event.Outcome.COMPLETED, Event.Outcome.REFUSED),
                p.events.stream().map(Event::outcome).toList(), "the provider that answered null isn't a record");
    }

    @Test void aPluginsUnloadAndUnpinAreDecidedBeforeAnythingIsDone() throws Exception {
        var managed = new CopyOnWriteArrayList<String>();
        var loads = new LocalProvider() {
            @Override public Set<Capability> capabilities() { return Set.of(Capability.EMBEDDING); }

            @Override public Model open(String id) { return null; }

            @Override public List<ModelInfo> models() { return List.of(); }

            @Override public ModelInfo manage(String id, Action action) {
                managed.add(action + " " + id);
                return new ModelInfo(id, Set.of(Capability.EMBEDDING));
            }

            @Override public void close() {}
        };
        engines.providers = List.of(loads);
        var p = new Points("rules");
        p.policy = (c, a) -> a.model().equals("shared") ? Decision.refuse("not this one") : Decision.allow();
        start(builder(p).decisionFrom("rules"));
        var fornax = p.ctx.fornax();
        assertEquals(403, assertThrows(AccessRefusedException.class, () -> fornax.unload("shared")).status());
        assertEquals(403, assertThrows(AccessRefusedException.class, () -> fornax.unpin("shared")).status());
        assertTrue(managed.isEmpty(), "nothing unloaded or unpinned: " + managed);
        fornax.unpin("own");
        fornax.unload("own");
        assertEquals(List.of("UNPIN own", "UNLOAD own"), managed);
        assertEquals(List.of(Action.UNLOAD, Action.UNPIN, Action.UNPIN, Action.UNLOAD),
                p.asked.stream().map(Action::kind).toList());
    }

    @Test void aRecordMadeAsTheServerStopsIsDroppedSayingSo() throws Exception {
        var p = new Points("rules").recording();
        start(builder(p).recordFrom("rules"));
        var field = FornaxServer.class.getDeclaredField("access");
        field.setAccessible(true);
        var access = (Access) field.get(server);
        server.close();
        access.record(Event.of(Caller.of("a"), null, Event.Outcome.COMPLETED, 200, java.time.Instant.EPOCH,
                java.time.Instant.EPOCH));
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("the server is stopping: a record made after plugin rules")),
                logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains("coming faster")), logged.toString());
    }

    @Test void aPluginsCallsForARequestAreDecidedAtEachCallAsItsCallersByThePlugin() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules").allowing().recording();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        var team = Caller.of("team-a", Priority.BATCH, Map.of());
        int made = p.ctx.onBehalfOf(team, () -> {
            var e = p.ctx.fornax().embedder("bge-m3");
            e.embed(List.of("x"));
            e.embed(List.of("y"));
            return provider.embedded.get();
        });
        assertEquals(2, made);
        assertEquals(List.of(team, team), p.askedFor, "decided at each call, as team-a's");
        assertEquals(List.of("rules", "rules"), p.asked.stream().map(Action::via).toList(), "through the plugin");
        var events = events(p, 1);
        assertEquals(1, events.size());
        assertEquals(team, events.getFirst().caller());
        assertEquals(List.of(Action.of(Action.EMBED, "bge-m3", null, "rules")), plain(events.getFirst().actions()), "each once");
    }

    @Test void aPluginsCallsForARequestRefusedAreRecordedOnceAsItsCallersRefusal() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules").recording();
        p.policy = (c, a) -> Decision.refuse("not for " + c.name());
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        var team = Caller.of("team-a");
        var refused = assertThrows(AccessRefusedException.class, () -> p.ctx.onBehalfOf(team,
                () -> p.ctx.fornax().embedder("bge-m3").embed(List.of("x"))));
        assertEquals(403, refused.status());
        assertEquals(0, provider.embedded.get());
        var events = events(p, 1);
        assertEquals(1, events.size());
        assertEquals(team, events.getFirst().caller());
        assertEquals(Event.Outcome.REFUSED, events.getFirst().outcome());
        assertEquals(Action.EMBED, events.getFirst().action().kind());
    }

    @Test void aPluginListenersRequestIsIdentifiedAsTheServersRoutesAre() throws Exception {
        int port = freePort();
        var p = new Points("rules");
        p.identifier = head -> head.path().equals("/listen") && "t".equals(head.header("x-team")) ? Caller.of("team-t") : null;
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get)
                .plugin(p, new InetSocketAddress(InetAddress.getLoopbackAddress(), port), Map.of())
                .callerFrom("rules").build().start();
        var guard = p.ctx.guard();
        String host = "127.0.0.1:" + port;
        Admission in = guard.admit(new RequestHead("POST", "/listen", Map.of("Host", List.of(host), "X-Team", List.of("t")),
                null, null));
        assertTrue(in.admitted(), String.valueOf(in.refusal()));
        assertEquals("team-t", in.caller().name());
        Admission out = guard.admit(new RequestHead("POST", "/listen", Map.of("Host", List.of(host)), null, null));
        assertEquals(401, out.refusal().status());
        // the older method is held to it too: from its headers alone, which name no team here
        assertEquals(401, guard.admit("POST", host, null, "Bearer anything").refusal().status());
        // the Host first, as on the server's routes
        assertEquals(403, guard.admit(new RequestHead("POST", "/listen", Map.of("Host", List.of("evil.example"),
                "X-Team", List.of("t")), null, null)).refusal().status());
    }

    @Test void aPluginListenersRequestCarriesItsKeysCallerByDefault() throws Exception {
        int port = freePort();
        Path keys = dir.resolve("keys");
        String laptop = ApiKeys.add(keys, "laptop");
        var p = new Points("rules");
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get).keysFile(keys)
                .plugin(p, new InetSocketAddress(InetAddress.getLoopbackAddress(), port), Map.of()).build().start();
        Admission in = p.ctx.guard().admit(new RequestHead("GET", "/", Map.of("Host", List.of("127.0.0.1:" + port),
                "Authorization", List.of("Bearer " + laptop)), null, null));
        assertEquals("laptop", in.caller().name());
        // the older method as it was: no caller
        assertNull(p.ctx.guard().admit("GET", "127.0.0.1:" + port, null, "Bearer " + laptop).caller());
    }

    static int freePort() throws IOException {
        try (var s = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { return s.getLocalPort(); }
    }

    // ---- allowed models ----

    Path allowedFile(String... lines) throws IOException {
        Path f = dir.resolve("allowed-" + System.nanoTime());
        Files.writeString(f, String.join("\n", lines) + "\n");
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        return f;
    }

    @Test void theAllowedModelsFileAllowsItsModelsAndRefusesTheRest() throws Exception {
        Path f = allowedFile("# chat only", "qwen3-4b");
        start(FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get).allowedModels(f));
        assertTrue(logged.contains("allowed models: 1"), logged.toString());
        assertEquals(200, chat().statusCode());
        var refused = post("/v1/embeddings", "{\"input\": \"hello\"}");
        assertEquals(403, refused.statusCode());
        assertTrue(refused.body().contains("this model isn't one this server runs for its callers"), refused.body());
    }

    /** Read once, at start: a change to it, good or bad, or its deletion, is seen by the next server started. */
    @Test void theAllowedModelsFileIsReadOnceAtStart() throws Exception {
        Path f = allowedFile("qwen3-4b");
        start(FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get).allowedModels(f));
        assertEquals(200, chat().statusCode());
        for (String after : List.of("qwen3-embedding-0.6b\n", "qwen3-4b\nbad\u0007line\n", "")) {
            if (after.isEmpty()) Files.delete(f);
            else Files.writeString(f, after);
            now.addAndGet(60 * KeysFile.INTERVAL_NANOS);
            assertEquals(200, chat().statusCode(), after);
            assertEquals(403, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode(), after);
        }
        assertEquals(List.of("allowed models: 1"), logged.stream().filter(l -> l.contains("allowed")).toList(),
                "read once: " + logged);
        server.close();
        Files.writeString(f, "qwen3-embedding-0.6b\n");
        start(FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get).allowedModels(f));
        assertEquals(200, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode(), "the next server's");
        assertEquals(403, chat().statusCode());
    }

    @Test void anAllowedModelsFileThatIsBadAtStartStopsTheStart() throws Exception {
        Path malformed = allowedFile("qwen3-4b", "bad\u0007line");
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines)
                .log(logged::add).allowedModels(malformed).build());
        assertEquals("the allowed-models file " + malformed + " is malformed: line 2 has a control character in it",
                e.getMessage());
        Path gone = dir.resolve("no-such-allowed-models");
        e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines)
                .log(logged::add).allowedModels(gone).build());
        assertTrue(e.getMessage().startsWith("the allowed-models file " + gone + " "), e.getMessage());
        Path big = allowedFile("x".repeat(ApiKeys.MAX_BYTES));
        e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines)
                .log(logged::add).allowedModels(big).build());
        assertEquals("the allowed-models file " + big + " is malformed: it is over 1 MiB", e.getMessage());
        Path folder = Files.createDirectories(dir.resolve("allowed-folder"));
        e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines)
                .log(logged::add).allowedModels(folder).build());
        assertTrue(e.getMessage().startsWith("the allowed-models file " + folder + " "), e.getMessage());
    }

    @Test void aModelIsAllowedByItsFilesSha256() throws Exception {
        String sha = "ab".repeat(32);
        var hashing = new StubEngines() {
            @Override public String digest(String id) { return id.equals("qwen3-4b") ? sha : null; }
        };
        Path f = allowedFile(sha.toUpperCase());
        server = FornaxServer.builder().port(0).engines(hashing).log(logged::add).nanos(now::get).allowedModels(f).build().start();
        assertEquals(200, chat().statusCode());
        assertEquals(403, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode());
    }

    /** A model's file is hashed only where a hash is read: never for a list of ids alone that has the model. */
    @Test void aModelsFileIsHashedOnlyWhereItsHashIsRead() throws Exception {
        String sha = "ab".repeat(32);
        var hashed = new AtomicInteger();
        var hashing = new StubEngines() {
            @Override public String digest(String id) { hashed.incrementAndGet(); return id.equals("qwen3-4b") ? sha : null; }
        };
        Path ids = allowedFile("qwen3-4b");
        server = FornaxServer.builder().port(0).engines(hashing).log(logged::add).nanos(now::get).allowedModels(ids).build().start();
        assertEquals(200, chat().statusCode());
        assertEquals(403, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode());
        assertEquals(0, hashed.get(), "a list of ids: nothing hashed");
        server.close();
        Path both = allowedFile("qwen3-embedding-0.6b", "cd".repeat(32));
        server = FornaxServer.builder().port(0).engines(hashing).log(logged::add).nanos(now::get).allowedModels(both).build().start();
        assertEquals(200, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode());
        assertEquals(0, hashed.get(), "the id on the list: nothing hashed");
        assertEquals(403, chat().statusCode());
        assertEquals(1, hashed.get(), "an id not on a list with a hash on it: hashed");
        server.close();
        var p = new Points("rules").allowing();
        server = FornaxServer.builder().port(0).engines(hashing).log(logged::add).nanos(now::get).plugin(p, null, Map.of())
                .decisionFrom("rules").allowedModels(ids).build().start();
        assertEquals(200, chat().statusCode());
        assertEquals(2, hashed.get(), "a policy may read it: hashed");
        assertEquals(sha, p.asked.get(0).sha256());
    }

    @Test void aModelFilesSha256IsItsBlobsNameOrItsHashKeptWhileItIsUnchanged() throws Exception {
        String sha = "cd".repeat(32);
        Path blob = Files.writeString(Files.createDirectories(dir.resolve("hub/models--org--m/blobs")).resolve(sha), "x");
        Path link = Files.createSymbolicLink(
                Files.createDirectories(dir.resolve("hub/models--org--m/snapshots/r")).resolve("m.gguf"), blob);
        assertEquals(sha, ModelDigests.sha256(link), "the Hub's name for it, unread");
        String x = "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881";   // sha256 of "x"
        assertEquals(x, ModelDigests.sha256(blob), "a blob not reached through its snapshot: hashed");
        Path other = Files.writeString(Files.createDirectories(dir.resolve("elsewhere/blobs")).resolve(sha), "x");
        Path otherLink = Files.createSymbolicLink(
                Files.createDirectories(dir.resolve("elsewhere/snapshots/r")).resolve("m.gguf"), other);
        assertEquals(x, ModelDigests.sha256(otherLink), "a blobs folder outside a models-- one: hashed");
        Path stranger = Files.createSymbolicLink(
                Files.createDirectories(dir.resolve("hub/models--org--n/snapshots/r")).resolve("m.gguf"), blob);
        assertEquals(x, ModelDigests.sha256(stranger), "another repo's snapshot linking to it: hashed");
        Path plain = Files.writeString(dir.resolve("plain.gguf"), "abc");
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ModelDigests.sha256(plain));
        Files.writeString(plain, "abd");
        Files.setLastModifiedTime(plain, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        assertEquals("a52d159f262b2c6ddb724a61840befc36eb30c88877a4030b65cbe86298449c9", ModelDigests.sha256(plain), "hashed again");
        assertNull(ModelDigests.sha256(dir.resolve("gone")));
        assertNull(ModelDigests.sha256(dir), "a folder has none");
    }

    /** A read that fails unexpectedly stops the start, naming the file; a good one is the only read. */
    @Test void anAllowedModelsFileReadThatThrowsStopsTheStart() throws Exception {
        Path f = allowedFile("qwen3-4b");
        var e = assertThrows(IllegalArgumentException.class, () -> new AllowedModelsFile(f, logged::add, p -> {
            throw new IllegalStateException("boom");
        }, ApiKeys.processUid()));
        assertEquals("the allowed-models file " + f + " can't be read (IllegalStateException: boom)", e.getMessage());
        var reads = new AtomicInteger();
        var a = new AllowedModelsFile(f, logged::add, p -> { reads.incrementAndGet(); return ApiKeys.read(p); },
                ApiKeys.processUid());
        assertEquals(Set.of("qwen3-4b"), a.allowed());
        assertEquals(Set.of("qwen3-4b"), a.allowed());
        assertEquals(1, reads.get(), "read once");
    }

    @Test void anAllowedModelsFileOthersMayWriteStopsTheStart() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        Path f = allowedFile("qwen3-4b");
        Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> FornaxServer.builder().port(0).engines(engines).log(logged::add).allowedModels(f).build());
        assertTrue(e.getMessage().startsWith("the allowed-models file " + f + " can be written by"), e.getMessage());
        assertTrue(e.getMessage().contains("who could allow a model of their own"), e.getMessage());
    }

    @Test void anAllowedModelsListFromAPluginAndAFileTogetherStopTheStart() throws Exception {
        var p = new Points("rules");
        p.list = () -> Set.of("qwen3-4b");
        Path f = allowedFile("qwen3-4b");
        var e = assertThrows(IllegalArgumentException.class, () -> builder(p).allowedModelsFrom("rules").allowedModels(f).build());
        assertTrue(e.getMessage().contains("give it one or the other"), e.getMessage());
    }

    @Test void anAllowedModelsListFromAPluginIsCheckedBeforeThePolicy() throws Exception {
        var p = new Points("rules").allowing();
        var list = new AtomicReference<Set<String>>(Set.of("qwen3-4b"));
        var throwing = new java.util.concurrent.atomic.AtomicBoolean();
        p.list = () -> {
            if (throwing.get()) throw new IOException("catalogue offline");
            return list.get();
        };
        start(builder(p).allowedModelsFrom("rules").decisionFrom("rules"));
        assertEquals(200, chat().statusCode());
        assertEquals(403, post("/v1/embeddings", "{\"input\": \"hello\"}").statusCode());
        assertEquals(1, p.asked.size(), "the policy isn't asked about a model the list refuses");
        list.set(null);
        assertEquals(503, chat().statusCode());
        throwing.set(true);
        var r = chat();
        assertEquals(503, r.statusCode());
        assertFalse(r.body().contains("catalogue offline"), r.body());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("plugin rules failed listing the allowed models: ")), logged.toString());
    }

    @Test void theAllowedModelsFileParsesShaLinesIdsAndComments() {
        assertEquals(Set.of("qwen3-4b", "org/name:Q4_K_M", "ab".repeat(32)),
                AllowedModelsFile.parse("# a comment\n\nqwen3-4b\n  org/name:Q4_K_M  \r\n" + "AB".repeat(32) + "\n"));
        var e = assertThrows(IllegalArgumentException.class, () -> AllowedModelsFile.parse("ok\nbad\u0007line\n"));
        assertEquals("line 2 has a control character in it", e.getMessage());
    }

    // ---- fail closed: the server's own work, and work with no context ----

    @Test void savedPinsAreRestoredAtStartAsTheServersOwnAndOneRefusedIsntPinned() throws Exception {
        Files.writeString(dir.resolve(SavedPins.FILE), "{\"pinned\": [\"forbidden-model\", \"qwen3-4b\"]}");
        var p = new Points("rules").recording();
        p.policy = (c, a) -> a.model().equals("forbidden-model") ? Decision.refuse("not that one") : Decision.allow();
        start(builder(p).dataDir(dir).decisionFrom("rules").recordFrom("rules"));
        assertFalse(p.askedFor.isEmpty());
        assertTrue(p.askedFor.stream().allMatch(Access.SERVER::equals), p.askedFor.toString());
        assertFalse(engines.managed.contains("PIN forbidden-model"), "never pinned: " + engines.managed);
        assertTrue(engines.managed.contains("PIN qwen3-4b"), "the one allowed is: " + engines.managed);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning forbidden-model again") && l.contains("not that one")),
                logged.toString());
        var start = events(p, 1).getFirst();
        assertEquals(Access.SERVER, start.caller(), "the server's start is one record, as its own");
        assertEquals(Set.of("forbidden-model", "qwen3-4b"),
                start.actions().stream().map(Action::model).collect(java.util.stream.Collectors.toSet()));
    }

    @Test void aModelItStartsWithIsDecidedAndOneRefusedStopsTheStart() throws Exception {
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new org.fornax4j.hub.ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        var real = ProviderEnginesTest.engines(hub, List.of("qwen3-4b"), 0, 1, org.fornax4j.hub.PullListener.NONE,
                s -> {}, true);
        try {
            var p = new Points("rules");
            p.policy = (c, a) -> Decision.refuse("not at start");
            var built = FornaxServer.builder().port(0).engines(real).log(logged::add).plugin(p, null, Map.of())
                    .decisionFrom("rules").build();
            var e = assertThrows(IllegalStateException.class, built::start);
            assertTrue(e.getMessage().contains("not at start"), e.getMessage());
            assertEquals(List.of(Action.of(Action.LOAD, "qwen3-4b")), plain(p.asked));
            assertEquals(List.of(Access.SERVER), p.askedFor);
        } finally {
            real.close();
        }
    }

    @Test void aCallWithNoContextIsRefusedAndWhereItCameFromLoggedOnce() throws Exception {
        var p = new Points("rules").allowing();
        start(builder(p).decisionFrom("rules"));
        Engines gated = server.gated();
        var thrown = new CopyOnWriteArrayList<Throwable>();
        for (int i = 0; i < 2; i++) {
            Thread t = new Thread(() -> {
                try { gated.embed("bge-m3", List.of("x")); }
                catch (Throwable e) { thrown.add(e); }
            });
            t.start();
            t.join();
        }
        assertEquals(2, thrown.size());
        for (Throwable e : thrown) assertEquals(503, assertInstanceOf(ApiError.class, e).status);
        assertTrue(engines.models.isEmpty(), "nothing ran: " + engines.models);
        assertTrue(p.asked.isEmpty(), "the policy wasn't asked: there was no one to ask for");
        assertEquals(1, logged.stream().filter(l -> l.contains("reached the access rules with no request or server context")
                && l.contains("AccessTest")).count(), logged.toString());
    }

    @Test void anAppRouteUsingTheServersFornaxIsDecidedAsItsRequestsCaller() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules");
        p.policy = (c, a) -> Decision.refuse("nothing runs");
        FornaxServer[] self = new FornaxServer[1];
        var refusal = new AtomicReference<AccessRefusedException>();
        server = self[0] = builder(p).decisionFrom("rules").route("/app/embed", ex -> {
            try { self[0].fornax().embedder("forbidden").embed(List.of("x")); }
            catch (AccessRefusedException e) { refusal.set(e); }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        }).build().start();
        assertEquals(403, post("/v1/embeddings", "{\"model\": \"forbidden\", \"input\": \"x\"}").statusCode());
        assertEquals(204, post("/app/embed", "").statusCode());
        assertEquals(403, refusal.get().status());
        assertEquals(0, provider.embedded.get(), "the model never ran for the app route's caller");
        assertEquals(List.of(Access.OPEN, Access.OPEN), p.askedFor.stream().map(Caller::name).toList());
        assertNull(p.asked.getLast().via(), "the server's own, through no plugin");
    }

    // ---- one id for a model however it is named ----

    @Test void aReferenceSpelledAnotherWayIsDecidedAsOneId() throws Exception {
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new org.fornax4j.hub.ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        var real = ProviderEnginesTest.engines(hub, List.of(), 0, 1, org.fornax4j.hub.PullListener.NONE, s -> {}, true);
        try {
            var p = new Points("rules");
            String banned = "someone/some-model-gguf:q4_k_m";   // not in the cache: its one form, in lower case
            p.policy = (c, a) -> a.model().equals(banned) ? Decision.refuse("banned") : Decision.allow();
            start(FornaxServer.builder().port(0).engines(real).log(logged::add).plugin(p, null, Map.of())
                    .decisionFrom("rules"));
            String chat = "{\"model\": \"%s\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
            for (String spelled : List.of("someone/some-model-GGUF:Q4_K_M", "someone/some-model-GGUF@main:Q4_K_M",
                    "Someone/Some-Model-GGUF:Q4_K_M", "someone/some-model-GGUF:q4_k_m")) {
                var r = post("/v1/chat/completions", chat.formatted(spelled));
                assertEquals(403, r.statusCode(), spelled + " " + r.body());
            }
            assertEquals(Set.of(banned), p.asked.stream().map(Action::model).collect(java.util.stream.Collectors.toSet()));
        } finally {
            real.close();
        }
    }

    @Test void aCachedReferenceIsDecidedByTheFileItPicksHoweverItIsTagged() throws Exception {
        String commit = "a".repeat(40);
        Path repo = Files.createDirectories(dir.resolve("hf/models--someone--some-model-GGUF"));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), commit);
        Path snap = Files.createDirectories(repo.resolve("snapshots/" + commit));
        Files.writeString(snap.resolve("Some-Model-Q4_K_M.gguf"), "x");
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new org.fornax4j.hub.ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        var real = ProviderEnginesTest.engines(hub, List.of(), 0, 1, org.fornax4j.hub.PullListener.NONE, s -> {}, true);
        try {
            String id = "someone/some-model-gguf:Some-Model-Q4_K_M.gguf";
            for (String spelled : List.of("someone/some-model-GGUF:Q4_K_M", "someone/some-model-GGUF@main:q4_k_m",
                    "Someone/Some-Model-GGUF:Q4_K_M", "someone/some-model-GGUF:Some-Model-Q4_K_M.gguf",
                    "someone/some-model-GGUF"))
                assertEquals(id, Access.referenceId(spelled, real), spelled);
            // a catalogue id, and a name that isn't a reference, are as they are
            assertEquals("qwen3-4b", Access.referenceId("qwen3-4b", real));
        } finally {
            real.close();
        }
    }

    @Test void anAllowedModelsListMayGiveAReferenceSpelledAnotherWay() throws Exception {
        start(FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get)
                .allowedModels(allowedFile("Someone/Some-Model-GGUF@main:Q4_K_M")));
        String body = "{\"input\": \"hello\", \"model\": \"%s\"}";
        assertEquals(200, post("/v1/embeddings", body.formatted("someone/some-model-GGUF:q4_k_m")).statusCode());
        assertEquals(403, post("/v1/embeddings", body.formatted("someone/some-model-GGUF:Q8_0")).statusCode());
    }

    @Test void aPathModelRunsByTheRealPathItWasDecidedBy() throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir.resolve("m")).resolve("a.gguf"), "x");
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), file);
        start(builder(new Points("rules").allowing()).decisionFrom("rules"));
        assertEquals(200, post("/v1/embeddings", "{\"input\": \"hello\", \"model\": \"" + link + "\"}").statusCode());
        assertEquals(List.of(file.toRealPath().toString()), engines.models, "the file decided, not the link");
    }

    @Test void aModelAPluginOpensByAPathIsOpenedByTheRealPathItsCallsAreDecidedBy() throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir.resolve("m")).resolve("a.gguf"), "x");
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), file);
        String real = file.toRealPath().toString();
        var opened = new CopyOnWriteArrayList<String>();
        var embedding = new Embedding();
        engines.providers = List.of(new LocalProvider() {
            @Override public Set<Capability> capabilities() { return embedding.capabilities(); }

            @Override public Model open(String id) {
                opened.add(id);
                return embedding.open(id);
            }

            @Override public List<ModelInfo> models() { return embedding.models(); }

            @Override public void close() {}
        });
        var p = new Points("rules").allowing();
        start(builder(p).decisionFrom("rules"));
        Model m = p.ctx.fornax().open(link.toString());
        assertEquals(List.of(real), opened, "the provider runs the file decided, not whatever the link names at a call");
        assertEquals(real, m.id());
        assertEquals(1, m.as(Embedder.class).embed(List.of("x")).tokens());
        assertEquals(List.of(real), p.asked.stream().map(Action::model).toList());
    }

    @Test void aModelItStartsWithByAPathIsLoadedByTheRealPathItIsDecidedBy() throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir.resolve("m")).resolve("a.gguf"), "x");
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), file);
        String real = file.toRealPath().toString();
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new org.fornax4j.hub.ModelFolders(List.of(dir.resolve("models")))).offline(true).build();
        var p = new Points("rules");
        p.policy = (c, a) -> Decision.refuse("not at start");
        try (var ruled = FornaxServer.builder().port(0).hub(hub).model(link.toString()).log(logged::add)
                .plugin(p, null, Map.of()).decisionFrom("rules").build();
             var plain = FornaxServer.builder().port(0).hub(hub).model(link.toString()).log(logged::add).build()) {
            assertEquals(List.of(real), ((ProviderEngines) ruled.engines()).startsWith(), "what its start loads");
            assertEquals(List.of(link.toString()), ((ProviderEngines) plain.engines()).startsWith(), "without rules, as given");
            var e = assertThrows(IllegalStateException.class, ruled::start);
            assertTrue(e.getMessage().contains("not at start"), e.getMessage());
            assertEquals(List.of(real), p.asked.stream().map(Action::model).toList(), "decided on the name it loads");
        }
    }

    @Test void anImageRequestsTextEncoderRunsByTheRealPathItWasDecidedBy() throws Exception {
        Path file = Files.writeString(Files.createDirectories(dir.resolve("m")).resolve("enc.gguf"), "x");
        Path link = Files.createSymbolicLink(dir.resolve("enc-link.gguf"), file);
        String real = file.toRealPath().toString();
        var given = new CopyOnWriteArrayList<String>();
        engines.providers = List.of(new LocalProvider() {
            @Override public Set<Capability> capabilities() { return Set.of(Capability.IMAGE); }

            @Override public Model open(String id) {
                return new org.fornax4j.api.ImageMaker() {
                    @Override public List<org.fornax4j.api.Image> generate(org.fornax4j.api.ImageRequest request) {
                        given.add(request.textEncoder());
                        return List.of();
                    }

                    @Override public java.util.concurrent.CompletableFuture<List<org.fornax4j.api.Image>> generateAsync(
                            org.fornax4j.api.ImageRequest request, java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
                        return java.util.concurrent.CompletableFuture.completedFuture(generate(request));
                    }

                    @Override public String id() { return id; }

                    @Override public Set<Capability> capabilities() { return Set.of(Capability.IMAGE); }
                };
            }

            @Override public ModelInfo manage(String id, Action action, int contextLength) {
                given.add(id);
                return new ModelInfo(id, Set.of(Capability.IMAGE));
            }

            @Override public List<ModelInfo> models() { return List.of(); }

            @Override public void close() {}
        });
        var p = new Points("rules").allowing();
        start(builder(p).decisionFrom("rules"));
        // the route's
        String body = "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"text_encoder\": \"" + link + "\"}";
        assertEquals(200, post("/v1/images/generations", body).statusCode());
        assertTrue(engines.requests.getLast().contains("textEncoder=" + real + ","), engines.requests.getLast());
        // a plugin's, and a plugin's load of a path
        var request = org.fornax4j.api.ImageRequest.of("p").withSize(64, 64).withTextEncoder(link.toString());
        p.ctx.fornax().open("flux2-klein").as(org.fornax4j.api.ImageMaker.class).generate(request);
        p.ctx.fornax().load(link.toString());
        assertEquals(List.of(real, real), given, "the files decided, not the link");
    }

    @Test void theSettingsMayBeMadeBeforeAnythingElseOfTheRules() throws Exception {
        // a server whose time limit is given makes its settings first: in a fresh class loader, as in a fresh JVM
        var urls = new java.util.ArrayList<java.net.URL>();
        for (String p : System.getProperty("java.class.path").split(java.io.File.pathSeparator))
            urls.add(Path.of(p).toUri().toURL());
        try (var fresh = new java.net.URLClassLoader(urls.toArray(java.net.URL[]::new), ClassLoader.getPlatformClassLoader())) {
            Class.forName(Access.Settings.class.getName(), true, fresh);
            Class.forName(Access.class.getName(), true, fresh);
        }
    }

    @Test void aModelFileRewrittenInPlaceIsHashedAgainThoughItsSizeAndTimeAreSetBack() throws Exception {
        Path f = Files.writeString(dir.resolve("a.gguf"), "aaaa");
        try { assumeTrue(Files.getAttribute(f, "unix:ctime") != null); }
        catch (UnsupportedOperationException | IllegalArgumentException e) { assumeTrue(false, "no ctime here"); }
        var modified = Files.getLastModifiedTime(f);
        String before = ModelDigests.sha256(f);
        Thread.sleep(20);
        Files.writeString(f, "bbbb");
        Files.setLastModifiedTime(f, modified);
        assertNotEquals(before, ModelDigests.sha256(f));
    }

    // ---- the public types' new shapes ----

    @Test void anIdentifierMayRefuseWithItsOwnStatusReasonAndChallenge() throws Exception {
        var p = new Points("rules").recording();
        p.identifier = head -> {
            if (head.header("authorization") == null)
                throw new org.fornax4j.api.plugin.IdentificationRefusedException(401, "sign in with the team's token",
                        "Bearer realm=\"team\"");
            throw new org.fornax4j.api.plugin.IdentificationRefusedException(403, "this server is for the research team");
        };
        start(builder(p).callerFrom("rules").recordFrom("rules"));
        var none = chat();
        assertEquals(401, none.statusCode());
        assertEquals(Optional.of("Bearer realm=\"team\""), none.headers().firstValue("WWW-Authenticate"));
        assertTrue(none.body().contains("sign in with the team's token"), none.body());
        var other = chat("Authorization", "Bearer x");
        assertEquals(403, other.statusCode());
        assertTrue(other.headers().firstValue("WWW-Authenticate").isEmpty());
        assertTrue(other.body().contains("this server is for the research team"), other.body());
        assertEquals(List.of(Event.Outcome.REFUSED, Event.Outcome.REFUSED),
                events(p, 2).stream().map(Event::outcome).toList());
    }

    @Test void theOlderAdmitCarriesTheIdentifiersCaller() throws Exception {
        int port = freePort();
        var p = new Points("rules");
        p.identifier = head -> "Bearer t".equals(head.header("authorization")) ? Caller.of("team-t") : null;
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get)
                .plugin(p, new InetSocketAddress(InetAddress.getLoopbackAddress(), port), Map.of())
                .callerFrom("rules").build().start();
        Admission in = p.ctx.guard().admit("POST", "127.0.0.1:" + port, null, "Bearer t");
        assertTrue(in.admitted(), String.valueOf(in.refusal()));
        assertEquals("team-t", in.caller().name());
    }

    @Test void aRequestsRecordHasEveryActionDecidedAndOneThatRunsNoModelIsNone() throws Exception {
        var p = new Points("rules").allowing().recording();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        String body = "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"text_encoder\": \"someone/enc-GGUF:Q8_0\"}";
        assertEquals(200, post("/v1/images/generations", body).statusCode());
        var events = events(p, 1);   // records are written in order: the health check's would be first
        assertEquals(1, events.size(), events.toString());
        assertEquals(List.of(Action.of(Action.IMAGES, "flux2-klein"), Action.of(Action.IMAGES, "someone/enc-gguf:q8_0")),
                plain(events.getFirst().actions()));
    }

    // ---- a plugin's session sees a rule changed ----

    @Test void aPolicyThatChangesItsMindMidSessionIsSeenAtTheSessionsNextCall() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var open = new java.util.concurrent.atomic.AtomicBoolean(true);
        var p = new Points("rules");
        p.policy = (c, a) -> open.get() ? Decision.allow() : Decision.refuse("revoked");
        start(builder(p).decisionFrom("rules"));
        var refused = assertThrows(AccessRefusedException.class, () -> p.ctx.onBehalfOf(Caller.of("team-a"), () -> {
            var e = p.ctx.fornax().embedder("bge-m3");
            e.embed(List.of("x"));
            open.set(false);
            return e.embed(List.of("y"));
        }));
        assertEquals("revoked", refused.getMessage());
        assertEquals(1, provider.embedded.get(), "the call after the change never ran");
    }

    // ---- a request's id ----

    /** What a server's id looks like: a random UUID, as {@link CallContext#newId} makes. */
    static final java.util.regex.Pattern ID =
            java.util.regex.Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    /** The ids on {@code actions}. */
    static List<String> ids(List<Action> actions) { return actions.stream().map(Action::request).toList(); }

    @Test void aRequestsIdIsOnEveryActionDecidedInItAndOnItsRecord() throws Exception {
        var p = new Points("rules").allowing().recording();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        String body = "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"text_encoder\": \"someone/enc-GGUF:Q8_0\"}";
        assertEquals(200, post("/v1/images/generations", body).statusCode());
        assertEquals(200, post("/v1/images/generations", body).statusCode());
        var events = events(p, 2);
        assertEquals(2, events.size(), events.toString());
        assertEquals(4, p.asked.size(), "two decisions a request: its model and its text encoder");
        String first = events.get(0).request(), second = events.get(1).request();
        assertTrue(ID.matcher(first).matches(), first);
        assertTrue(ID.matcher(second).matches(), second);
        assertNotEquals(first, second, "each request its own");
        assertEquals(List.of(first, first, second, second), ids(p.asked), "what was decided carries its request's id");
        assertEquals(List.of(first, first), ids(events.get(0).actions()));
        assertEquals(List.of(second, second), ids(events.get(1).actions()));
    }

    @Test void aClientCantSetItsRequestsId() throws Exception {
        var p = new Points("rules").allowing().recording();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        String mine = "00000000-0000-4000-8000-000000000000";
        String body = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"request\": \"" + mine
                + "\", \"request_id\": \"" + mine + "\", \"id\": \"" + mine + "\", \"user\": \"" + mine + "\"}";
        String[] headers = {"X-Request-Id", mine, "Request-Id", mine, "X-Correlation-Id", mine, "X-Fornax-Request", mine,
                "traceparent", "00-" + "ab".repeat(16) + "-" + "cd".repeat(8) + "-01"};
        assertEquals(200, post("/v1/chat/completions", body, headers).statusCode());
        assertEquals(200, post("/v1/chat/completions", body, headers).statusCode());
        var events = events(p, 2);
        assertEquals(2, events.size(), events.toString());
        var seen = new java.util.ArrayList<String>(ids(p.asked));
        seen.addAll(events.stream().map(Event::request).toList());
        for (String id : seen) {
            assertNotEquals(mine, id);
            assertTrue(ID.matcher(id).matches(), id);
        }
        assertNotEquals(events.get(0).request(), events.get(1).request(), "the same headers and body: two ids");
    }

    @Test void theServersWorkAtStartHasOneIdForThatStart() throws Exception {
        Files.writeString(dir.resolve(SavedPins.FILE), "{\"pinned\": [\"forbidden-model\", \"qwen3-4b\"]}");
        var p = new Points("rules").recording();
        p.policy = (c, a) -> a.model().equals("forbidden-model") ? Decision.refuse("not that one") : Decision.allow();
        start(builder(p).dataDir(dir).decisionFrom("rules").recordFrom("rules"));
        var start = events(p, 1).getFirst();
        assertEquals(Access.SERVER, start.caller());
        assertTrue(ID.matcher(start.request()).matches(), start.request());
        assertTrue(p.asked.size() >= 2, p.asked.toString());
        assertEquals(Set.of(start.request()), Set.copyOf(ids(p.asked)), "every decision at start: one id");
        assertEquals(Set.of(start.request()), Set.copyOf(ids(start.actions())));
        int atStart = p.asked.size();
        assertEquals(200, chat().statusCode());
        var events = events(p, 2);
        assertNotEquals(start.request(), events.get(1).request(), "a request after: its own");
        assertNotEquals(start.request(), p.asked.get(atStart).request());
    }

    @Test void aPluginsCallsOutsideARequestHaveTheirOwnIdsAndAnOnBehalfOfOneForAll() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules").allowing().recording();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        var fornax = p.ctx.fornax();
        fornax.embedder("bge-m3").embed(List.of("x"));
        fornax.embedder("bge-m3").embed(List.of("y"));
        var team = Caller.of("team-a");
        p.ctx.onBehalfOf(team, () -> {
            var e = p.ctx.fornax().embedder("bge-m3");
            e.embed(List.of("x"));
            return e.embed(List.of("y"));
        });
        server.fornax().embedder("bge-m3").embed(List.of("z"));
        var events = events(p, 4);
        assertEquals(4, events.size(), events.toString());
        var asked = ids(p.asked);
        assertEquals(5, asked.size(), p.asked.toString());
        // each own call: an id of its own, on its decision and its record
        assertEquals(events.get(0).request(), asked.get(0));
        assertEquals(events.get(1).request(), asked.get(1));
        // the onBehalfOf: one id for its two calls and its record
        assertEquals(team, events.get(2).caller());
        assertEquals(List.of(events.get(2).request(), events.get(2).request()), asked.subList(2, 4));
        // an embedding app's call outside a request: its own
        assertEquals(Access.SERVER, events.get(3).caller());
        assertEquals(events.get(3).request(), asked.get(4));
        assertEquals(4, Set.copyOf(events.stream().map(Event::request).toList()).size(), "four ids: " + events);
        for (var e : events) assertEquals(Set.of(e.request()), Set.copyOf(ids(e.actions())));
    }

    @Test void anOnBehalfOfInsideAnotherOutsideARequestSharesItsId() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules").allowing().recording();
        start(builder(p).decisionFrom("rules").recordFrom("rules"));
        var outer = Caller.of("team-a");
        var inner = Caller.of("team-b");
        p.ctx.onBehalfOf(outer, () -> {
            p.ctx.fornax().embedder("bge-m3").embed(List.of("x"));
            return p.ctx.onBehalfOf(inner, () -> p.ctx.fornax().embedder("bge-m3").embed(List.of("y")));
        });
        var events = events(p, 2);   // the inner one's, as it ends; then the outer one's
        assertEquals(List.of(inner, outer), events.stream().map(Event::caller).toList(), events.toString());
        String id = events.get(1).request();
        assertTrue(ID.matcher(id).matches(), id);
        assertEquals(List.of(id, id), events.stream().map(Event::request).toList(),
                "the inner record carries the outer id");
        assertEquals(List.of(id, id), ids(p.asked), "every call in either");
    }

    @Test void aPluginsCallsInsideARequestShareItsId() throws Exception {
        var provider = new Embedding();
        engines.providers = List.of(provider);
        var p = new Points("rules").allowing().recording();
        FornaxServer[] self = new FornaxServer[1];
        var team = Caller.of("team-a");
        server = self[0] = builder(p).decisionFrom("rules").recordFrom("rules").route("/app/embed", ex -> {
            p.ctx.fornax().embedder("bge-m3").embed(List.of("plugin"));
            p.ctx.onBehalfOf(team, () -> p.ctx.fornax().embedder("bge-m3").embed(List.of("for team-a")));
            self[0].fornax().embedder("bge-m3").embed(List.of("app"));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        }).build().start();
        assertEquals(204, post("/app/embed", "").statusCode());
        var events = events(p, 2);   // the onBehalfOf's, as it ends; the request's, as it does
        assertEquals(2, events.size(), events.toString());
        String id = events.get(0).request();
        assertTrue(ID.matcher(id).matches(), id);
        assertEquals(List.of(id, id), events.stream().map(Event::request).toList(), "the request's and its onBehalfOf's");
        assertEquals(team, events.get(0).caller());
        assertEquals(3, p.asked.size(), p.asked.toString());
        assertEquals(List.of(id, id, id), ids(p.asked), "every call inside the request");
    }

    // ---- records dropped ----

    /** The server's access rules, to record on directly. */
    Access access() throws ReflectiveOperationException {
        var field = FornaxServer.class.getDeclaredField("access");
        field.setAccessible(true);
        return (Access) field.get(server);
    }

    static final Event ANY = Event.of(Caller.of("a"), null, Event.Outcome.COMPLETED, 200, java.time.Instant.EPOCH,
            java.time.Instant.EPOCH);

    /**
     * Fills the records' queue behind a record held in {@code inRecord}/{@code release}, then records {@code over}
     * more, which are dropped.
     */
    void overfill(Access access, CountDownLatch inRecord, int over) throws InterruptedException {
        access.record(ANY);   // taken by the records' thread at once, and held there
        assertTrue(inRecord.await(10, TimeUnit.SECONDS));
        for (int i = 0; i < Access.RECORD_QUEUE + over; i++) access.record(ANY);
    }

    @Test void aFullQueuesDropsAreCountedAndTheCountGivenOnTheRecordersThread() throws Exception {
        var p = new Points("rules");
        var inRecord = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var counts = new CopyOnWriteArrayList<Long>();
        var told = new CountDownLatch(1);
        p.recorder = new UsageRecorder() {
            @Override public void record(Event e) throws Exception {
                inRecord.countDown();
                release.await(30, TimeUnit.SECONDS);
            }

            @Override public void dropped(long count) {
                counts.add(count);
                told.countDown();
            }
        };
        start(builder(p).recordFrom("rules").accessTimeout(Duration.ofSeconds(30)));
        var access = access();
        overfill(access, inRecord, 7);
        assertEquals(List.of(), counts, "never told on the path that records");
        assertEquals(1, logged.stream().filter(l -> l.contains("records are coming faster than it writes them")).count(),
                "logged once a run: " + logged);
        release.countDown();
        assertTrue(told.await(10, TimeUnit.SECONDS));
        events(p, 1 + Access.RECORD_QUEUE);
        assertEquals(1 + Access.RECORD_QUEUE, p.events.size(), "every record queued was written");
        access.record(ANY);
        events(p, 2 + Access.RECORD_QUEUE);
        assertEquals(2 + Access.RECORD_QUEUE, p.events.size());
        assertEquals(List.of(7L), counts, "the count once, then reset");
    }

    @Test void aDroppedThatHangsDoesntDelayRequests() throws Exception {
        var p = new Points("rules");
        var inRecord = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var inDropped = new CountDownLatch(1);
        var hang = new CountDownLatch(1);
        p.recorder = new UsageRecorder() {
            @Override public void record(Event e) throws Exception {
                inRecord.countDown();
                release.await(30, TimeUnit.SECONDS);
            }

            @Override public void dropped(long count) throws Exception {
                inDropped.countDown();
                hang.await(60, TimeUnit.SECONDS);
            }
        };
        start(builder(p).recordFrom("rules").accessTimeout(Duration.ofSeconds(30)));
        overfill(access(), inRecord, 1);
        release.countDown();
        assertTrue(inDropped.await(10, TimeUnit.SECONDS));
        long t0 = System.nanoTime();
        for (int i = 0; i < 3; i++) assertEquals(200, chat().statusCode());
        long took = System.nanoTime() - t0;
        assertEquals(1, hang.getCount(), "answered while dropped() still hangs");
        assertTrue(took < TimeUnit.SECONDS.toNanos(5), "requests not held up: " + took / 1_000_000 + " ms");
        hang.countDown();
    }

    @Test void aDroppedThatDoesntAnswerInTimeIsLoggedWithItsCountAndTheRecordsGoOn() throws Exception {
        var p = new Points("rules");
        var inRecord = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var hang = new CountDownLatch(1);
        p.recorder = new UsageRecorder() {
            @Override public void record(Event e) throws Exception {
                inRecord.countDown();
                release.await(30, TimeUnit.SECONDS);
            }

            @Override public void dropped(long count) throws Exception { hang.await(60, TimeUnit.SECONDS); }
        };
        start(builder(p).recordFrom("rules").accessTimeout(Duration.ofSeconds(3)));
        overfill(access(), inRecord, 3);
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (p.events.size() < 1 + Access.RECORD_QUEUE && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(1 + Access.RECORD_QUEUE, p.events.size(), "the records after it written");
        assertTrue(logged.contains("plugin rules failed taking the count of 3 records dropped: "
                + "java.util.concurrent.TimeoutException: no answer within 3000 ms"), logged.toString());
        hang.countDown();
    }

    @Test void aDroppedThatThrowsIsLoggedWithItsCountAndTheRecordsGoOn() throws Exception {
        var p = new Points("rules");
        var inRecord = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        p.recorder = new UsageRecorder() {
            @Override public void record(Event e) throws Exception {
                inRecord.countDown();
                release.await(30, TimeUnit.SECONDS);
            }

            @Override public void dropped(long count) throws Exception { throw new IOException("ledger offline"); }
        };
        start(builder(p).recordFrom("rules").accessTimeout(Duration.ofSeconds(30)));
        overfill(access(), inRecord, 2);
        release.countDown();
        events(p, 1 + Access.RECORD_QUEUE);
        assertEquals(1 + Access.RECORD_QUEUE, p.events.size(), "the records after it written");
        assertTrue(logged.contains("plugin rules failed taking the count of 2 records dropped: java.io.IOException: "
                + "ledger offline"), logged.toString());
    }

    /** Holds the records' thread itself, so no record queued behind it runs until {@code release}. */
    static void holdRecordsThread(Access access, CountDownLatch release) throws Exception {
        var field = Access.class.getDeclaredField("records");
        field.setAccessible(true);
        var held = new CountDownLatch(1);
        ((java.util.concurrent.ExecutorService) field.get(access)).execute(() -> {
            held.countDown();
            try { release.await(60, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(held.await(10, TimeUnit.SECONDS));
    }

    @Test void aCountOfDropsNotGivenByTheTimeTheServerStopsIsLoggedAsItStops() throws Exception {
        var p = new Points("rules");
        var counts = new CopyOnWriteArrayList<Long>();
        p.recorder = new UsageRecorder() {
            @Override public void record(Event e) {}

            @Override public void dropped(long count) { counts.add(count); }
        };
        start(builder(p).recordFrom("rules").accessTimeout(Duration.ofMillis(500)));
        var access = access();
        var release = new CountDownLatch(1);
        holdRecordsThread(access, release);
        for (int i = 0; i < Access.RECORD_QUEUE + 3; i++) access.record(ANY);
        server.close();
        assertTrue(logged.contains("the server is stopping: plugin rules wasn't given the count of 3 records dropped"),
                "logged on the closing thread, as close returns: " + logged);
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (logged.stream().noneMatch(l -> l.startsWith("the server is stopping: a record made after"))
                && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("the server is stopping: a record made after")),
                logged.toString());
        assertEquals(List.of(), counts, "never given to the recorder off its thread, nor after the server stopped");
        assertEquals(1, logged.stream().filter(l -> l.contains("records dropped")).count(), "once: " + logged);
    }

    @Test void aCountOfDropsTheServerStopsBeforeGivingIsLoggedWithTheCount() throws Exception {
        var p = new Points("rules");
        var inDropped = new CountDownLatch(1);
        p.recorder = new UsageRecorder() {
            @Override public void record(Event e) {}

            @Override public void dropped(long count) throws Exception {
                inDropped.countDown();
                new CountDownLatch(1).await(60, TimeUnit.SECONDS);
            }
        };
        start(builder(p).recordFrom("rules").accessTimeout(Duration.ofSeconds(2)));
        var access = access();
        var release = new CountDownLatch(1);
        holdRecordsThread(access, release);
        for (int i = 0; i < Access.RECORD_QUEUE + 2; i++) access.record(ANY);
        var closing = Thread.ofVirtual().start(server::close);
        Thread.sleep(300);
        release.countDown();   // the count taken on the records' thread, dropped() hanging as the server stops
        assertTrue(inDropped.await(10, TimeUnit.SECONDS));
        closing.join(10_000);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (logged.stream().noneMatch(l -> l.contains("the count of 2 records dropped"))
                && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(1, logged.stream().filter(l -> l.contains("the count of 2 records dropped")).count(),
                logged.toString());
    }

    // ---- bounded calls to the suppliers ----

    @Test void callsPastTheirTimeLimitHoldAPlaceAndPastTheLimitAreRefusedAtOnce() throws Exception {
        var running = new AtomicInteger();
        var release = new java.util.concurrent.atomic.AtomicBoolean();
        var p = new Points("rules");
        p.policy = (c, a) -> {
            running.incrementAndGet();
            try {
                while (!release.get()) {
                    try { Thread.sleep(20); }
                    catch (InterruptedException ignored) { /* one that ignores its interrupt */ }
                }
            } finally { running.decrementAndGet(); }
            return Decision.allow();
        };
        start(builder(p).decisionFrom("rules").accessTimeout(Duration.ofMillis(50)));
        try {
            for (int i = 0; i < Access.MAX_IN_FLIGHT + 6; i++) assertEquals(503, chat().statusCode());
            Thread.sleep(200);
            assertEquals(Access.MAX_IN_FLIGHT, running.get(), "no more left running than the limit");
            assertTrue(logged.stream().anyMatch(l -> l.contains("calls to it are still running")), logged.toString());
        } finally {
            release.set(true);
        }
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (running.get() > 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(200, chat().statusCode(), "once they end, it is asked again");
    }

    @Test void aSupplierNotGivenInTimeStopsTheStart() {
        var p = new Points("rules") {
            @Override public Optional<AccessPolicy> accessPolicy() {
                try { Thread.sleep(10_000); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Optional.of((c, a) -> Decision.allow());
            }
        };
        var e = assertThrows(IllegalArgumentException.class,
                () -> builder(p).decisionFrom("rules").accessTimeout(Duration.ofMillis(100)).build());
        assertTrue(e.getMessage().contains("didn't give the server's decision"), e.getMessage());
    }

    @Test void aRecordThatHangsIsARecordFailedAndTheNextAreWritten() throws Exception {
        var p = new Points("rules").allowing();
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        p.recorder = e -> { if (first.getAndSet(false)) Thread.sleep(60_000); };
        start(builder(p).decisionFrom("rules").recordFrom("rules").accessTimeout(Duration.ofMillis(200)));
        assertEquals(200, chat().statusCode());
        assertEquals(200, chat().statusCode());
        assertEquals(1, events(p, 1).size(), "the second written, the first given up");
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("plugin rules failed recording a request: ")
                && l.contains("no answer within")), logged.toString());
    }

    // ---- video jobs are their caller's ----

    @Test void aVideoJobIsSeenOnlyByItsCaller() throws Exception {
        var begun = new CountDownLatch(1);
        var making = new StubEngines() {
            @Override public VideoJob checkVideo(String model, org.fornax4j.api.VideoRequest request) {
                return new VideoJob(model, request.withSeed(1), 1344, 896, 2);
            }

            @Override public org.fornax4j.api.Video video(VideoJob job,
                    java.util.function.Consumer<org.fornax4j.api.VideoProgress> progress, org.fornax4j.internal.Stopper stop) {
                begun.countDown();
                long deadline = System.nanoTime() + 30_000_000_000L;
                while (!stop.requested() && System.nanoTime() < deadline) {
                    try { Thread.sleep(5); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                throw new java.util.concurrent.CancellationException("stopped");
            }
        };
        var p = new Points("rules").allowing();
        p.identifier = head -> head.header("Authorization") == null ? null
                : Caller.of(head.header("Authorization").substring("Bearer ".length()));
        start(FornaxServer.builder().port(0).engines(making).log(logged::add).nanos(now::get).plugin(p, null, Map.of())
                .callerFrom("rules").decisionFrom("rules"));
        var made = post("/v1/videos", "{\"model\": \"ltx-2.5-distilled\", \"prompt\": \"a kiln\", \"frames\": 9}",
                "Authorization", "Bearer alice");
        assertEquals(200, made.statusCode(), made.body());
        String id = (String) Json.object(made.body()).get("id");
        assertTrue(begun.await(30, TimeUnit.SECONDS));
        assertEquals(200, get("/v1/videos/" + id, "alice").statusCode());
        assertTrue(get("/v1/videos", "alice").body().contains(id));
        // another caller: as if there were no such job
        assertEquals(404, get("/v1/videos/" + id, "bob").statusCode());
        assertEquals(404, get("/v1/videos/" + id + "/content", "bob").statusCode());
        assertFalse(get("/v1/videos", "bob").body().contains(id));
        assertEquals(404, delete("/v1/videos/" + id, "Authorization", "Bearer bob").statusCode());
        assertEquals(200, get("/v1/videos/" + id, "alice").statusCode(), "still there");
        assertEquals(200, delete("/v1/videos/" + id, "Authorization", "Bearer alice").statusCode());
    }

    HttpResponse<String> get(String path, String caller) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Authorization", "Bearer " + caller).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
