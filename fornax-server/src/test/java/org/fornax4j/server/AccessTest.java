package org.fornax4j.server;

import org.fornax4j.MemoryReader;
import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.BatchAccessPolicy;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.IdentificationRefusedException;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.fornax4j.Json.get;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The server's extension points over HTTP, on a stand-in engine ({@link Fake}): who a request is for
 * ({@link Identifier}), whether they may ({@link AccessPolicy}), what was done ({@link UsageRecorder}) and the
 * allowed-models file, all through the runtime's gate, which the server sets only when it decides or records; and a
 * video job kept to its caller.
 */
class AccessTest {
    static final String CHAT = "qwen3-0.6b", OTHER = "qwen3-4b", VIDEO = "ltx-2.5-distilled", VAD = "silero-vad";

    @TempDir Path dir;
    private Fake fake;
    private ProviderEngines engines;
    private FornaxServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> logged = new CopyOnWriteArrayList<>();

    /** What the plugin was asked to decide, and what it answers: allowed unless {@link #decide} says. */
    private final List<Action> asked = new CopyOnWriteArrayList<>();
    private final List<Caller> askedFor = new CopyOnWriteArrayList<>();
    private final PolicyCalls handed = new PolicyCalls();

    /**
     * How many times the rules' policy was handed each action, by every way in: one action at a time
     * ({@link AccessPolicy#decide}), or many at once ({@link BatchAccessPolicy#decideAll}), counted through
     * {@link #handed(java.util.Collection)}, so a check that each reaches the policy at most once per call counts both.
     * An action carries its request's id, so counting by action counts within a call.
     */
    static final class PolicyCalls {
        private final Map<Action, java.util.concurrent.atomic.AtomicInteger> times =
                new java.util.concurrent.ConcurrentHashMap<>();

        void handed(Action action) {
            times.computeIfAbsent(action, a -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
        }

        void handed(java.util.Collection<Action> actions) { actions.forEach(this::handed); }

        /** The actions handed more than once, with how many times. */
        Map<Action, Integer> moreThanOnce() {
            var more = new java.util.LinkedHashMap<Action, Integer>();
            times.forEach((a, n) -> { if (n.get() > 1) more.put(a, n.get()); });
            return more;
        }

        boolean none() { return times.isEmpty(); }
    }
    private volatile BiFunction<Caller, Action, Decision> decide = (c, a) -> Decision.allow();
    /**
     * Set before the server starts: the rules' policy is then a {@link BatchAccessPolicy}, deciding many actions
     * together as this answers, and each call to its {@code decideAll} is counted in {@link #askedAll}; null for a
     * plain {@link AccessPolicy}.
     */
    private volatile BiFunction<Caller, List<Action>, Map<Action, Decision>> decideAll;
    private final List<List<Action>> askedAll = new CopyOnWriteArrayList<>();
    /** What the rules supply for a plain {@link AccessPolicy}, given its lambda: that lambda itself by default. */
    private volatile UnaryOperator<AccessPolicy> plainPolicy = p -> p;
    /** Who a request is for, by its {@code X-Caller} header; null for no one. */
    private volatile Identifier identifier = head -> head.header("x-caller") == null ? null : Caller.of(head.header("x-caller"));
    private final BlockingQueue<Event> records = new LinkedBlockingQueue<>();
    private final AtomicLong droppedTold = new AtomicLong();
    /** Whether the rules' plugin was stopped, and the records it was given after. */
    private volatile boolean stopped;
    private final List<Event> recordedAfterStop = new CopyOnWriteArrayList<>();
    /** Held by the recorder until it counts down; null for none. */
    private volatile CountDownLatch recording;
    /** The runtime's pin cap, in bytes, for a test that sets one; -1 for the default. */
    private long pinCap = -1;
    /** What the rules' plugin does as it starts; nothing by default. */
    private volatile java.util.function.Consumer<PluginContext> onStart = ctx -> {};

    /** A plugin that supplies every extension point. */
    final class Rules implements ServerPlugin {
        @Override public String name() { return "rules"; }

        @Override public void start(PluginContext context) { onStart.accept(context); }

        @Override public void stop() { stopped = true; }

        @Override public Optional<Identifier> identifier() { return Optional.of(head -> identifier.identify(head)); }

        @Override public Optional<AccessPolicy> accessPolicy() {
            AccessPolicy one = (caller, action) -> {
                handed.handed(action);
                asked.add(action);
                askedFor.add(caller);
                return decide.apply(caller, action);
            };
            if (decideAll == null) return Optional.of(plainPolicy.apply(one));
            return Optional.of(new BatchAccessPolicy() {
                @Override public Decision decide(Caller caller, Action action) throws Exception {
                    return one.decide(caller, action);
                }

                @Override public Map<Action, Decision> decideAll(Caller caller, List<Action> actions) {
                    handed.handed(actions);
                    askedAll.add(List.copyOf(actions));
                    askedFor.add(caller);
                    return AccessTest.this.decideAll.apply(caller, actions);
                }
            });
        }

        @Override public Optional<UsageRecorder> usageRecorder() {
            return Optional.of(new UsageRecorder() {
                @Override public void record(Event event) throws Exception {
                    CountDownLatch hold = recording;
                    if (hold != null) hold.await(10, TimeUnit.SECONDS);
                    if (stopped) recordedAfterStop.add(event);
                    records.add(event);
                }

                @Override public void dropped(long count) { droppedTold.addAndGet(count); }
            });
        }
    }

    @BeforeEach void models() throws Exception {
        Path meminfo = Files.createDirectories(dir.resolve("machine/proc")).resolve("meminfo");
        Files.writeString(meminfo, "MemTotal: " + (16L << 20) + " kB\nMemAvailable: " + (6L << 20) + " kB\n");
        for (String id : List.of(CHAT, OTHER, VIDEO, VAD))
            for (var p : ModelCatalog.require(id).parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, ProviderEnginesTest.header(1024));
            }
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    /** The server over a fresh runtime, built by {@code b} as a test asks. */
    private FornaxServer start(UnaryOperator<FornaxServer.Builder> b) throws Exception { return start(List.of(), b); }

    /** {@link #start(UnaryOperator)}, the server started with {@code models} ({@code -m}). */
    private FornaxServer start(List<String> models, UnaryOperator<FornaxServer.Builder> b) throws Exception {
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
        return start(hub, false, models, b);
    }

    /** {@link #start(List, UnaryOperator)} over {@code hub}, downloading from it if {@code downloads}. */
    private FornaxServer start(FornaxHub hub, boolean downloads, List<String> models, UnaryOperator<FornaxServer.Builder> b)
            throws Exception {
        // the runtime's log too: what an explicit load logs of what it unloaded (#733)
        var settings = ProviderEnginesTest.settings(hub, models, 0, 1, PullListener.NONE, logged::add, downloads);
        if (pinCap >= 0) settings = new org.fornax4j.LocalRuntime.Settings(settings.hub(), settings.budgetBytes(), pinCap,
                settings.idleTimeout(), settings.contextSize(), settings.parallel(), settings.fullWindowCache(),
                settings.models(), settings.allowDownloads(), settings.loading(), settings.embeddings(),
                settings.embeddingSha256(), settings.wording(), settings.pulls(), settings.log());
        engines = new ProviderEngines(settings,
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of((config, shared) -> fake = new Fake(shared)),
                MemoryReader.linux(dir.resolve("machine")));
        engines.ffmpeg(() -> "ffmpeg");
        server = b.apply(FornaxServer.builder().port(0).engines(engines).log(logged::add)).build().start();
        return server;
    }

    /** The allowed-models file, with {@code content}, the server's user's alone. */
    private Path allowed(String content) {
        try {
            Path file = Files.writeString(dir.resolve("allowed.txt"), content);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            return file;
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    private HttpResponse<String> send(String method, String path, String json, String key) throws Exception {
        var r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) r.header("Content-Type", "application/json");
        if (key != null) r.header("Authorization", "Bearer " + key);
        return http.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> chat(String model) throws Exception {
        return send("POST", "/v1/chat/completions", "{\"model\": \"" + model + "\", \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}", null);
    }

    private HttpResponse<String> video(String key) throws Exception {
        return send("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}", key);
    }

    private FornaxServer withRules() throws Exception { return withRules(List.of()); }

    /** {@link #withRules()}, the server started with {@code models} ({@code -m}). */
    private FornaxServer withRules(List<String> models) throws Exception {
        return start(models, b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
    }

    /** {@code method} on {@code path}, for the caller its {@code X-Caller} header names to the rules' identifier. */
    private HttpResponse<String> sendAs(String method, String path, String json, String caller) throws Exception {
        var r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) r.header("Content-Type", "application/json");
        if (caller != null) r.header("X-Caller", caller);
        return http.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> chatAs(String model, String caller) throws Exception {
        return sendAs("POST", "/v1/chat/completions", "{\"model\": \"" + model + "\", \"messages\": [{\"role\": "
                + "\"user\", \"content\": \"Hi\"}]}", caller);
    }

    /** Without the file, no gate is set: the host may set its own, as before, and nothing is decided. */
    @Test void withoutTheFileNoGateIsSet() throws Exception {
        start(b -> b);
        assertDoesNotThrow(() -> engines.runtime().gate((model, kind) -> {}), "none set before");
        assertEquals(200, chat(CHAT).statusCode());
    }

    /** A model the file lists runs; any other is a 403, and nothing of it loads. */
    @Test void theFileListsWhatRuns() throws Exception {
        start(b -> b.allowedModels(allowed("# what runs\n" + CHAT + "\n")));
        assertThrows(IllegalStateException.class, () -> engines.runtime().gate((model, kind) -> {}), "the server's, set once");
        assertEquals(200, chat(CHAT).statusCode());
        var r = chat(OTHER);
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("permission_error"), r.body());
        assertEquals(1, fake.loaded.size(), fake.loaded.toString());
        assertTrue(fake.loaded.getFirst().contains(CHAT), fake.loaded.toString());
        assertTrue(logged.contains("allowed models: 1"), logged.toString());
    }

    @Test void theFileTakesAMainFilesSha256() throws Exception {
        Path main = dir.resolve("models").resolve(ModelCatalog.require(OTHER).parts().getFirst().primary().file());
        Files.write(main, ProviderEnginesTest.header(2048));   // other bytes than CHAT's
        String sha = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(main)));
        start(b -> b.allowedModels(allowed(sha.toUpperCase(java.util.Locale.ROOT) + "\n")));
        assertEquals(200, chat(OTHER).statusCode());
        assertEquals(403, chat(CHAT).statusCode());
    }

    /** A file others may write is refused at start, as the keys file is: they could allow a model. */
    @Test void aFileOthersMayWriteIsRefused() throws Exception {
        Path file = allowed(CHAT + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-rw-"));
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.allowedModels(file)));
        assertTrue(e.getMessage().contains("allowed-models file"), e.getMessage());
        server = null;
    }

    /** A file over the keys file's 1 MiB is refused at start as the allowed-models file it is, by its path. */
    @Test void aFileTooBigIsRefusedNamingIt() {
        Path file = allowed("#".repeat(ApiKeys.MAX_BYTES + 1));
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.allowedModels(file)));
        assertTrue(e.getMessage().contains("allowed-models file " + file), e.getMessage());
        assertFalse(e.getMessage().contains("keys file"), e.getMessage());
        server = null;
    }

    /** A line with a control character in it is refused at start, by its number; a file listing none refuses all. */
    @Test void aLineWithAControlCharacterIsRefusedAndAnEmptyListRefusesAll() throws Exception {
        Path file = allowed(CHAT + "\nqwen3\u00014b\n");
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.allowedModels(file)));
        assertTrue(e.getMessage().contains("allowed-models file " + file + " is malformed: line 2 has a control character"),
                e.getMessage());
        server = null;
        engines.close();   // a test's own: the server leaves them open
        start(b -> b.allowedModels(allowed("# none yet\n\n")));
        assertTrue(logged.contains("allowed models: 0 (none: every model is refused)"), logged.toString());
        assertEquals(403, chat(CHAT).statusCode());
    }

    /** The list is decided on through the server's own runtime: with engines of another kind, the build fails. */
    @Test void aListNeedsTheServersOwnEngines() {
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(new StubEngines())
                .allowedModels(allowed(CHAT + "\n")).log(logged::add).build());
        assertTrue(e.getMessage().contains("needs the server's own engines"), e.getMessage());
    }

    /**
     * A model loaded by one name is listed as loaded by another for the same files: looked up in the pool by the key
     * the gate shares between them ({@code LocalRuntime#poolKey}).
     */
    @Test void aModelLoadedByAnotherNameIsListedLoaded() throws Exception {
        String path = dir.resolve("models").resolve(ModelCatalog.require(CHAT).parts().getFirst().primary().file())
                .toRealPath().toString();
        start(List.of(path), b -> b.allowedModels(allowed(CHAT + "\n" + path + "\n")));
        var p = chat(path);
        assertEquals(200, p.statusCode(), p.body());
        assertEquals(200, chat(CHAT).statusCode());
        assertEquals(1, fake.loaded.size(), "one load for the two names: " + fake.loaded);
        var r = send("GET", "/v1/models/" + CHAT, null, null);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().replace(" ", "").contains("\"loaded\":true"), r.body());
    }

    /** A refused model's default context is the refusal, not "no context" (-1). */
    @Test void aRefusedModelsContextIsTheRefusal() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        assertThrows(org.fornax4j.GateRefusedException.class, () -> engines.defaultContextLength(OTHER));
        assertNotEquals(-1, engines.defaultContextLength(CHAT));
    }

    /** A listing leaves out a model the file doesn't list, rather than failing. */
    @Test void aListingLeavesOutWhatIsNotListed() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        var r = send("GET", "/v1/models", null, null);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("\"" + CHAT + "\""), r.body());
        assertFalse(r.body().contains("\"" + OTHER + "\""), r.body());
        assertEquals(404, send("GET", "/v1/models/" + OTHER, null, null).statusCode(), "asked for by id, as one not here");
    }

    /** Work with no request behind it, the app's own through {@link FornaxServer#fornax()}, is held to the file alike. */
    @Test void workWithNoRequestIsHeldToTheFile() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        server.fornax().load(CHAT);
        assertThrows(RuntimeException.class, () -> server.fornax().load(OTHER));
        assertEquals(1, fake.loaded.size(), fake.loaded.toString());
    }

    /** A video the file doesn't list is refused when it is asked for, with the 403 a run gets: no job is made. */
    @Test void aVideoIsDecidedOnAtSubmit() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        var r = video(null);
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("permission_error"), r.body());
        var listed = send("GET", "/v1/videos", null, null);
        assertEquals(200, listed.statusCode(), listed.body());
        assertFalse(listed.body().contains("\"video_"), listed.body());
        assertEquals(List.of(), fake.loaded);
    }

    /** A video job is its caller's, by its API key's name: another's is a 404 and isn't listed. */
    @Test void aVideoJobIsItsCallersAlone() throws Exception {
        Path keys = dir.resolve("keys");
        String alice = ApiKeys.add(keys, "alice"), bob = ApiKeys.add(keys, "bob");
        start(b -> b.keysFile(keys).allowedModels(allowed(VIDEO + "\n")));
        var r = video(alice);
        assertEquals(200, r.statusCode(), r.body());
        String id = (String) ((Map<?, ?>) org.fornax4j.Json.parse(r.body())).get("id");
        assertEquals(200, send("GET", "/v1/videos/" + id, null, alice).statusCode());
        assertTrue(send("GET", "/v1/videos", null, alice).body().contains(id));
        assertEquals(404, send("GET", "/v1/videos/" + id, null, bob).statusCode());
        assertEquals(404, send("GET", "/v1/videos/" + id + "/content", null, bob).statusCode());
        assertFalse(send("GET", "/v1/videos", null, bob).body().contains(id));
        assertEquals(404, send("DELETE", "/v1/videos/" + id, null, bob).statusCode());
        assertEquals(200, send("GET", "/v1/videos/" + id, null, alice).statusCode(), "still there for its caller");
    }

    /**
     * With rules but no plugin that identifies callers, a chat runs for its API key, not the key's name, as on a server
     * without rules (#1130): what an engine keeps for a caller (a chat's kept prompt start) is the same key's alone,
     * so a name revoked and given a new key is a new caller. Its rules (the policy, the record, the call bound) still
     * see the name.
     */
    @Test void withRulesAChatIsForItsKeyNotItsName() throws Exception {
        Path keys = dir.resolve("keys");
        String laptop = ApiKeys.add(keys, "laptop"), phone = ApiKeys.add(keys, "phone");
        AtomicLong now = new AtomicLong(1_000_000_000_000L);
        start(b -> b.keysFile(keys).nanos(now::get).allowedModels(allowed(CHAT + "\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .decisionFrom("rules").recordFrom("rules"));
        List<Object> seen = new CopyOnWriteArrayList<>();
        List<String> named = new CopyOnWriteArrayList<>();
        fake.midChat = () -> {
            seen.add(java.util.Objects.requireNonNullElse(org.fornax4j.internal.CallScope.key(), "none"));
            named.add(Access.current().caller.name());
        };
        String body = "{\"model\": \"" + CHAT + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
        for (String key : List.of(laptop, laptop, phone)) assertEquals(200, send("POST", "/v1/chat/completions", body, key).statusCode());
        ApiKeys.revoke(keys, "laptop");
        String renewed = ApiKeys.add(keys, "laptop");
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        assertEquals(401, send("POST", "/v1/chat/completions", body, laptop).statusCode());
        assertEquals(200, send("POST", "/v1/chat/completions", body, renewed).statusCode());
        assertEquals(4, seen.size(), seen.toString());
        assertSame(seen.get(0), seen.get(1), "one key twice: one caller");
        assertSame(Guard.caller(laptop), seen.get(0), "its key's caller");
        assertNotSame(seen.get(0), seen.get(2), "another key, another caller");
        assertNotSame(seen.get(0), seen.get(3), "the same name, another key: another caller");
        assertSame(Guard.caller(renewed), seen.get(3));
        assertFalse(seen.contains(org.fornax4j.internal.CallScope.of("caller", "laptop")), "not the name's");
        List<String> byName = List.of("laptop", "laptop", "phone", "laptop");
        assertEquals(byName, named, "the call bound is the name's");
        var decided = askedFor.stream().map(Caller::name).filter(n -> !n.startsWith("(")).toList();
        assertEquals(java.util.Set.of("laptop", "phone"), java.util.Set.copyOf(decided), "the policy decides for the name");
        assertEquals("laptop", decided.getLast(), "the renewed key's too");
        List<String> recorded = new ArrayList<>();
        while (recorded.size() < byName.size()) {
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded: " + recorded);
            if (e.caller() != null && !e.caller().name().startsWith("(")) recorded.add(e.caller().name());
        }
        assertEquals(byName, recorded, "recorded for the name");
    }

    /**
     * Files the catalogue has an engine run beside a call's model (a live transcription's VAD) run with it, unlisted;
     * a file a request names in place of a model's own is decided on by its path, and refused unless listed.
     */
    @Test void filesRunBesideAModelAreTheCataloguesOrListed() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        assertFalse(engines.runtime().companionForCall(VAD, org.fornax4j.hub.ModelSet.Kind.VAD).isEmpty());
        var f = engines.runtime().forCall(CHAT, org.fornax4j.api.Capability.CHAT);
        Path other = dir.resolve("models").resolve(ModelCatalog.require(OTHER).parts().getFirst().primary().file());
        var e = assertThrows(org.fornax4j.GateRefusedException.class,
                () -> engines.runtime().withFile(f, f.files().keySet().iterator().next(), other));
        assertEquals(403, ApiError.server(e).status);
    }

    /**
     * Only a companion kind (a VAD) runs unlisted as files beside a model: a catalogue set of a kind with a use of its
     * own, asked for through the runtime as such files, is decided on as the model it is.
     */
    @Test void aModelAskedForAsFilesBesideAModelIsHeldToTheList() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n" + VIDEO + "\n")));
        var runtime = engines.runtime();
        var e = assertThrows(org.fornax4j.GateRefusedException.class, () -> runtime.companionForCall(
                runtime.resolveCompanionForCall(OTHER, org.fornax4j.hub.ModelSet.Kind.CHAT)));
        assertEquals(403, ApiError.server(e).status);
    }

    /**
     * A set's optional group (an image set's prompt upsampler) runs as its set does: refused for a set not listed, and
     * let through once its set, listed, has been.
     */
    @Test void aSetsGroupIsDecidedOnByItsSet() throws Exception {
        String image = imageSetWithItsUpsampler();
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        var e = assertThrows(org.fornax4j.GateRefusedException.class,
                () -> engines.runtime().groupForCall(image, ModelCatalog.UPSAMPLER, Map.of()));
        assertEquals(403, ApiError.server(e).status);
        server.close();
        start(b -> b.allowedModels(allowed(image + "\n")));
        engines.runtime().forCall(image, org.fornax4j.api.Capability.IMAGE);
        assertFalse(engines.runtime().groupForCall(image, ModelCatalog.UPSAMPLER, Map.of()).files().isEmpty());
    }

    /** An image set and its prompt upsampler group, on disk: the set's id. */
    private String imageSetWithItsUpsampler() throws java.io.IOException {
        String image = "flux3-klein";
        var set = ModelCatalog.require(image);
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, ProviderEnginesTest.header(1024));
        }
        for (var p : set.group(ModelCatalog.UPSAMPLER).parts()) {   // in a folder named for each file's repo
            Path f = dir.resolve("models").resolve(p.primary().repo()).resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, p.role().equals(ModelCatalog.UPSAMPLER_PROMPTS) ? "{}".getBytes()
                    : ProviderEnginesTest.header(1024));
        }
        return image;
    }

    /** A gate refusal that isn't the list's (a file changed after it was decided on) is a 503 naming no path. */
    @Test void aRefusalNotTheListsIsAGeneric503() {
        var e = ApiError.server(new RuntimeException(new org.fornax4j.GateRefusedException(null, null,
                "/home/someone/models/m.gguf changed since it was decided on")));
        assertEquals(503, e.status);
        assertFalse(e.getMessage().contains("/home"), e.getMessage());
    }


    /**
     * The model routes and a streamed chat are held to the list as a call is: each a 403 for a model it doesn't have,
     * with nothing of it loaded.
     */
    @Test void theModelRoutesAreHeldToTheList() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")));
        String model = "/v1/models/" + OTHER;
        for (String[] asked : List.of(new String[]{"POST", model + "/load"}, new String[]{"POST", model + "/pin"},
                new String[]{"DELETE", model + "/pin"}, new String[]{"POST", model + "/unload"},
                new String[]{"GET", model + "/estimate?context_length=512"}, new String[]{"POST", model + "/download"},
                new String[]{"DELETE", model + "/download"})) {
            var r = send(asked[0], asked[1], null, null);
            assertEquals(403, r.statusCode(), asked[0] + " " + asked[1] + ": " + r.body());
            assertTrue(r.body().contains("permission_error"), r.body());
        }
        var streamed = send("POST", "/v1/chat/completions", "{\"model\": \"" + OTHER + "\", \"stream\": true, "
                + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}", null);
        assertEquals(403, streamed.statusCode(), "a status, not a stream: " + streamed.body());
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * The server's own engines, built from its builder, with saved pins, a plugin and the models it starts with: the
     * gate is set before any of them first uses the runtime, so each is held to the list, and none is set without it.
     */
    @Test void theServersOwnEnginesAreGatedBeforeTheirFirstUse() throws Exception {
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
        Path data = Files.createDirectories(dir.resolve("data"));
        SavedPins.write(data.resolve(SavedPins.FILE), java.util.Set.of(OTHER), Map.of());
        List<Throwable> refused = new CopyOnWriteArrayList<>();
        var plugin = new org.fornax4j.api.plugin.ServerPlugin() {
            @Override public String name() { return "asks"; }
            @Override public void start(org.fornax4j.api.plugin.PluginContext ctx) {
                ctx.fornax().models();
                try { ctx.fornax().load(OTHER); }
                catch (RuntimeException e) { refused.add(e); }
            }
            @Override public void stop() {}
        };
        server = FornaxServer.builder().port(0).hub(hub).dataDir(data).allowedModels(allowed(CHAT + "\n"))
                .plugin(plugin, null, Map.of()).log(logged::add).build().start();
        var runtime = ((ProviderEngines) server.engines()).runtime();
        var e = assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        assertTrue(e.getMessage().contains("set already"), "the server's gate, not none: " + e.getMessage());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("not pinning 1 saved model again") && l.contains("refuse " + OTHER)),
                logged.toString());
        assertEquals(1, refused.size(), "the plugin's load of a model not listed");
        server.close();
        server = null;
        var started = FornaxServer.builder().port(0).hub(hub).model(OTHER).allowedModels(allowed(CHAT + "\n"))
                .log(logged::add).build();
        assertThrows(org.fornax4j.GateRefusedException.class, started::start);
    }

    /** A model the server starts with ({@code -m}) that the list doesn't have stops it starting. */
    @Test void aModelItStartsWithIsHeldToTheList() {
        assertThrows(org.fornax4j.GateRefusedException.class,
                () -> start(List.of(OTHER), b -> b.allowedModels(allowed(CHAT + "\n"))));
        server = null;
        engines.close();   // a test's own: the server leaves them open
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * The server's own work at start (the models it starts with) is decided on and recorded as {@code (server)}, and a
     * plugin's start as {@code (plugin NAME)}: each a call of its own, not a request's.
     */
    @Test void theServersStartAndAPluginsStartAreCallsOfTheirOwn() throws Exception {
        onStart = ctx -> ctx.fornax().load(CHAT);
        start(List.of(OTHER), b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        Map<String, String> by = new HashMap<>();
        for (int i = 0; i < asked.size(); i++) by.putIfAbsent(asked.get(i).model(), askedFor.get(i).name());
        assertEquals("(server)", by.get(OTHER), asked + " " + askedFor);
        assertEquals("(plugin rules)", by.get(CHAT), asked + " " + askedFor);
        Map<String, Event> recorded = new HashMap<>();
        for (int i = 0; i < 2; i++) {
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded: " + recorded);
            recorded.put(e.caller().name(), e);
        }
        for (Event e : recorded.values()) {
            assertEquals(Event.Outcome.COMPLETED, e.outcome());
            assertEquals(0, e.status(), "no HTTP status for the server's own work");
            assertEquals(e.request(), e.call(), "no request behind it: its call's id is its request's too (#1134)");
            assertTrue(e.actions().stream().allMatch(a -> a.call().equals(e.call()) && a.request().equals(e.request())));
        }
        assertTrue(recorded.get("(server)").actions().stream().anyMatch(a -> a.model().equals(OTHER)), recorded.toString());
        assertTrue(recorded.get("(plugin rules)").actions().stream().anyMatch(a -> a.model().equals(CHAT)), recorded.toString());
    }

    /**
     * A plugin that supplies a point starts before the server's own work, so a policy that takes its settings in its
     * start is ready when the models the server starts with ({@code -m}) are decided on.
     */
    @Test void aSuppliersPluginStartsBeforeTheServersOwnWork() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        var ready = new AtomicBoolean();
        onStart = ctx -> {
            seen.add("start");
            ready.set(true);
        };
        decide = (c, a) -> {
            seen.add(c.name() + " " + a.kind());
            return ready.get() ? Decision.allow() : Decision.refuse("not started");
        };
        start(List.of(OTHER), b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .decisionFrom("rules"));
        int started = seen.indexOf("start"), load = seen.indexOf("(server) load");
        assertTrue(started >= 0 && load > started, seen.toString());
        assertTrue(fake.loaded.stream().anyMatch(f -> f.contains(OTHER)), fake.loaded.toString());
    }

    /**
     * With the policy and the recorder in plugins of their own, the policy's starts first, and the record of what its
     * start asked for is given to the recorder only once the recorder's own start has run.
     */
    @Test void aRecordIsGivenOnlyOnceItsRecordersPluginHasStarted() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        var recorderStarted = new AtomicBoolean();
        onStart = ctx -> {
            seen.add("policy start");
            ctx.fornax().load(CHAT);
        };
        ServerPlugin recorder = new ServerPlugin() {
            @Override public String name() { return "a-records"; }   // first by name: started second all the same

            @Override public void start(PluginContext context) throws Exception {
                seen.add("recorder start");
                Thread.sleep(200);   // a record given now would be seen before the start ends
                recorderStarted.set(true);
            }

            @Override public void stop() {}

            @Override public Optional<UsageRecorder> usageRecorder() {
                return Optional.of(event -> {
                    seen.add("record " + event.caller().name() + (recorderStarted.get() ? "" : " before its start"));
                    records.add(event);
                });
            }
        };
        var loopback = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        start(List.of(OTHER), b -> b.plugin(new Rules(), loopback, Map.of()).plugin(recorder, loopback, Map.of())
                .decisionFrom("rules").recordFrom("a-records"));
        for (int i = 0; i < 2; i++) assertNotNull(records.poll(10, TimeUnit.SECONDS), seen.toString());
        assertEquals(List.of("policy start", "recorder start", "record (plugin rules)", "record (server)"), seen);
    }

    /**
     * A request's model is decided on once, for its caller, with the request's id, before it loads, though the route
     * finds it and then calls it; and the request is recorded once, with the same id, off its thread.
     */
    @Test void aRequestIsDecidedOnOnceAndRecorded() throws Exception {
        withRules();
        assertThrows(IllegalStateException.class, () -> engines.runtime().gate((model, kind) -> {}), "the server's, set once");
        var r = chatAs(CHAT, "alice");
        assertEquals(200, r.statusCode(), r.body());
        List<Action> runs = asked.stream().filter(a -> a.kind().equals("run")).toList();
        assertEquals(1, runs.size(), asked.toString());
        Action run = runs.getFirst();
        assertEquals("chat", run.use());
        assertEquals(CHAT, run.model());
        assertNotNull(run.sha256(), "a file on disk is known by its SHA-256");
        assertEquals("alice", askedFor.getFirst().name());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.COMPLETED, e.outcome());
        assertEquals(200, e.status());
        assertEquals("alice", e.caller().name());
        assertEquals(run.request(), e.request(), "the action carries its request's id");
        assertEquals(e.request(), e.call(), "a request's own call has its request's id");
        assertEquals(e.call(), run.call(), "the action carries its record's call");
        assertTrue(e.actions().contains(run));
        assertTrue(e.asked(e.actions().indexOf(run)), "asked of the policy");
    }

    /** {@link #withRules()} with {@link #CHAT} saved as pinned, its pin refused at start, so a request's load pins it. */
    private void withRulesAndASavedPin() throws Exception {
        Path data = Files.createDirectories(dir.resolve("data"));
        SavedPins.write(data.resolve(SavedPins.FILE), java.util.Set.of(CHAT), Map.of());
        decide = (c, a) -> a.kind().equals("pin") ? Decision.refuse("no pins today") : Decision.allow();
        start(b -> b.dataDir(data).plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        assertFalse(engines.pinned(CHAT), "refused at start: " + logged);
        assertNotNull(records.poll(10, TimeUnit.SECONDS), "the start's record");
        asked.clear();
        askedFor.clear();
    }

    /** {@link #withRules()} with {@code saved} saved as pinned, in that order, and every pin refused. */
    private void withRulesRefusingSavedPins(String... saved) throws Exception {
        Path data = Files.createDirectories(dir.resolve("data"));
        SavedPins.write(data.resolve(SavedPins.FILE), new java.util.LinkedHashSet<>(List.of(saved)), Map.of());
        decide = (c, a) -> a.kind().equals("pin") ? Decision.refuse("no pins today") : Decision.allow();
        start(b -> b.dataDir(data).plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
    }

    /** The lines logged at start about saved pins not pinned again. */
    private List<String> notPinnedAgain() {
        return logged.stream().filter(l -> l.startsWith("not pinning ")).toList();
    }

    /** Saved pins the rules refuse at start are logged in one line, with their count and names, not a line each. */
    @Test void savedPinsTheRulesRefuseAreLoggedInOneLine() throws Exception {
        withRulesRefusingSavedPins(CHAT, OTHER, VIDEO);
        List<String> lines = notPinnedAgain();
        assertEquals(1, lines.size(), logged.toString());
        String line = lines.getFirst();
        assertTrue(line.startsWith("not pinning 3 saved models again"), line);
        assertTrue(line.contains("refuse " + CHAT + ", " + OTHER + ", " + VIDEO + " ("), line);
    }

    /**
     * Past {@link SavedPins#NAMED} refused, the line names that many and counts the rest; a 503 from the rules (one that
     * failed to decide) is no refusal, and has a line of its own.
     */
    @Test void aLineOfManyRefusedSavedPinsNamesTheFirstAndCountsTheRest() throws Exception {
        Path data = Files.createDirectories(dir.resolve("data"));
        var saved = new java.util.LinkedHashSet<String>();
        for (int i = 1; i <= SavedPins.NAMED + 2; i++) saved.add("m" + i);
        saved.add("down");
        SavedPins.write(data.resolve(SavedPins.FILE), saved, Map.of());
        var stub = new StubEngines() {
            @Override public Listed manage(String model, org.fornax4j.api.spi.LocalProvider.Action action, int size) {
                throw new org.fornax4j.GateRefusedException(null, null, model.equals("down")
                        ? new ApiError(503, "server_error", "the rules are down", null, null)
                        : new ApiError(403, "permission_error", "no pins today", null, "forbidden"));
            }
        };
        new SavedPins(data, logged::add).restore(stub);
        List<String> lines = notPinnedAgain();
        assertEquals(2, lines.size(), lines.toString());
        String names = String.join(", ", saved.stream().limit(SavedPins.NAMED).toList());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("not pinning " + (SavedPins.NAMED + 2) + " saved models again")
                && l.contains("refuse " + names + ", and 2 more (") && !l.contains("m" + (SavedPins.NAMED + 1))), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("not pinning down again") && l.contains("the rules are down")),
                lines.toString());
    }

    /** {@code n} saved pins, m1 to mn, written to a new data folder, for a {@link SavedPins} of their own. */
    private Path savedPinsNamedM(int n) throws Exception {
        Path data = Files.createDirectories(dir.resolve("data"));
        var saved = new java.util.LinkedHashSet<String>();
        for (int i = 1; i <= n; i++) saved.add("m" + i);
        SavedPins.write(data.resolve(SavedPins.FILE), saved, Map.of());
        return data;
    }

    /** A refusal from the rules, as the runtime's gate throws it. */
    private static org.fornax4j.GateRefusedException refusedByTheRules() {
        return new org.fornax4j.GateRefusedException(null, null,
                new ApiError(403, "permission_error", "no pins today", null, "forbidden"));
    }

    /** Exactly {@link SavedPins#NAMED} refused are all named, with none counted as more. */
    @Test void aLineOfAsManyRefusedSavedPinsAsItNamesNamesThemAll() throws Exception {
        Path data = savedPinsNamedM(SavedPins.NAMED);
        new SavedPins(data, logged::add).restore(new StubEngines() {
            @Override public Listed manage(String model, org.fornax4j.api.spi.LocalProvider.Action action, int size) {
                throw refusedByTheRules();
            }
        });
        List<String> lines = notPinnedAgain();
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.getFirst().contains("refuse m1, m2,") && lines.getFirst().contains(", m" + SavedPins.NAMED + " (")
                && !lines.getFirst().contains("more"), lines.getFirst());
    }

    /** The refusals found before the server closed during the start are still logged. */
    @Test void savedPinsRefusedBeforeTheServerClosesAreStillLogged() throws Exception {
        Path data = savedPinsNamedM(3);
        var pins = new SavedPins(data, logged::add);
        pins.restore(new StubEngines() {
            @Override public Listed manage(String model, org.fornax4j.api.spi.LocalProvider.Action action, int size) {
                if (model.equals("m2")) pins.close();
                throw refusedByTheRules();
            }
        });
        assertEquals(List.of(true), notPinnedAgain().stream()
                .map(l -> l.startsWith("not pinning 1 saved model again") && l.contains("refuse m1 (")).toList(),
                logged.toString());
    }

    /**
     * Only a gate's refusal with a 403 for its cause is the server's refusal: not one with a 503 (a policy that failed),
     * no cause or another cause, nor a 403 that is no gate's or is wrapped, nor null.
     */
    @Test void onlyAGatesRefusalWithA403IsTheServersRefusal() {
        var forbidden = new ApiError(403, "permission_error", "no", null, "forbidden");
        assertEquals(forbidden, Access.refusal(new org.fornax4j.GateRefusedException(null, null, forbidden)));
        for (Throwable e : new Throwable[] {
                new org.fornax4j.GateRefusedException(null, null, new ApiError(503, "server_error", "down", null, null)),
                new org.fornax4j.GateRefusedException(null, null, "no"),
                new org.fornax4j.GateRefusedException(null, null, new IllegalStateException("no")),
                forbidden,
                new RuntimeException(new org.fornax4j.GateRefusedException(null, null, forbidden)),
                null})
            assertNull(Access.refusal(e), String.valueOf(e));
    }

    /** A saved pin refused and one that fails otherwise (a name that names nothing here) are a line each. */
    @Test void aRefusedSavedPinAndOneThatFailsOtherwiseAreALineEach() throws Exception {
        withRulesRefusingSavedPins(CHAT, "no-such-model");
        List<String> lines = notPinnedAgain();
        assertEquals(2, lines.size(), logged.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("not pinning 1 saved model again") && l.contains(CHAT)),
                lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("not pinning no-such-model again")), lines.toString());
    }

    /**
     * Saved pins the rules refuse at start are kept, and their line says so: listed as pinned, though not pinned in the
     * pool.
     */
    @Test void savedPinsTheRulesRefuseStaySaved() throws Exception {
        withRulesRefusingSavedPins(CHAT, OTHER);
        assertEquals(List.of(true), notPinnedAgain().stream()
                .map(l -> l.startsWith("not pinning 2 saved models again") && l.contains("kept in the saved pins")).toList(),
                logged.toString());
        for (String id : List.of(CHAT, OTHER)) {
            assertFalse(engines.pinned(id), id);
            var r = sendAs("GET", "/v1/models/" + id, null, "alice");
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().replace(" ", "").contains("\"pinned\":true"), id + ": " + r.body());
        }
    }

    /**
     * A request's load of a model the server keeps pinned pins it as the server's own work: the pin decided and
     * recorded as {@code (server)}, with the request's id, though only the server may pin; the request's own use of the
     * model decided as its caller's. Once it is pinned, a request's load decides no pin.
     */
    @Test void aRequestsSavedPinIsDecidedAndRecordedAsTheServers() throws Exception {
        withRulesAndASavedPin();
        decide = (c, a) -> !a.kind().equals("pin") || c.equals(Access.SERVER) ? Decision.allow()
                : Decision.refuse("only the server pins");
        var r = chatAs(CHAT, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(engines.pinned(CHAT), "pinned by the request's load");
        int pin = asked.stream().map(Action::kind).toList().indexOf("pin");
        assertTrue(pin >= 0, asked.toString());
        assertEquals(Access.SERVER, askedFor.get(pin));
        Action run = asked.stream().filter(a -> a.kind().equals("run")).findFirst().orElseThrow();
        assertEquals("alice", askedFor.get(asked.indexOf(run)).name());
        assertEquals(run.request(), asked.get(pin).request(), "the pin carries the request's id");
        Map<String, Event> by = new HashMap<>();
        for (int i = 0; i < 2; i++) {
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded: " + by);
            by.put(e.caller().name(), e);
        }
        Event server = by.get("(server)"), alice = by.get("alice");
        assertNotNull(server, by.toString());
        assertEquals(run.request(), server.request());
        assertNotEquals(server.request(), server.call(), "the pin is a call of its own under the request");
        assertEquals(server.call(), asked.get(pin).call(), "the pin carries its own record's call");
        assertEquals(alice.call(), run.call(), "the run carries the request's record's call");
        assertEquals(List.of(asked.get(pin)), server.actions());
        assertEquals(Event.Outcome.COMPLETED, server.outcome());
        assertTrue(alice.actions().stream().noneMatch(a -> a.kind().equals("pin")), alice.actions().toString());
        // pinned now: the next request's load leaves the pin as it is, so it decides and records none
        assertEquals(200, chatAs(CHAT, "alice").statusCode());
        Event next = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(next, "the request's record");
        assertEquals("alice", next.caller().name());
        assertNull(records.poll(200, TimeUnit.MILLISECONDS), "no (server) record for a pin left as it is");
        assertEquals(1, asked.stream().filter(a -> a.kind().equals("pin")).count(), asked.toString());
    }

    /**
     * A saved pin the rules refuse is logged and not applied: the request's model loads unpinned, and the request
     * succeeds; the next such request decides the pin again.
     */
    @Test void aRefusedSavedPinLoadsTheModelUnpinned() throws Exception {
        withRulesAndASavedPin();
        logged.clear();
        var r = chatAs(CHAT, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, fake.loaded.size(), fake.loaded.toString());
        assertTrue(fake.loaded.getFirst().contains(CHAT), fake.loaded.toString());
        assertFalse(engines.pinned(CHAT), "loaded unpinned");
        Action pin = asked.stream().filter(a -> a.kind().equals("pin")).findFirst().orElseThrow();
        List<String> lines = logged.stream().filter(l -> l.startsWith("the saved pin of " + CHAT + " wasn't applied")).toList();
        assertEquals(1, lines.size(), logged.toString());
        assertTrue(lines.getFirst().contains(pin.request()) && lines.getFirst().contains("no pins today"), lines.toString());
        assertEquals(200, chatAs(CHAT, "alice").statusCode());
        assertEquals(2, asked.stream().filter(a -> a.kind().equals("pin")).count(), "decided again: " + asked);
    }

    /**
     * A policy that fails on a request's saved pin fails the request (503), as any policy failure does: the model isn't
     * loaded unpinned for it, nor pinned, and nothing is logged as a pin not applied.
     */
    @Test void aPolicyThatFailsOnASavedPinFailsTheRequest() throws Exception {
        withRulesAndASavedPin();
        logged.clear();
        decide = (c, a) -> {
            if (a.kind().equals("pin")) throw new IllegalStateException("down");
            return Decision.allow();
        };
        var r = chatAs(CHAT, "alice");
        assertEquals(503, r.statusCode(), r.body());
        assertEquals(List.of(), fake.loaded);
        assertFalse(engines.pinned(CHAT));
        assertTrue(asked.stream().anyMatch(a -> a.kind().equals("pin")), "the pin was asked: " + asked);
        assertTrue(logged.stream().noneMatch(l -> l.startsWith("the saved pin of ")), logged.toString());
    }

    /** A refusal is a 403 with the policy's reason; nothing loads; it is recorded as refused. */
    @Test void aRefusalIsAForbiddenWithItsReasonAndNothingLoads() throws Exception {
        withRules();
        decide = (c, a) -> c.name().equals("bob") ? Decision.refuse("bob runs no models") : Decision.allow();
        var r = chatAs(CHAT, "bob");
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("bob runs no models"), r.body());
        assertEquals(List.of(), fake.loaded);
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertEquals(Event.Outcome.REFUSED, e.outcome());
        assertEquals(403, e.status());
        assertEquals(200, chatAs(CHAT, "alice").statusCode(), "another caller's request runs");
    }

    /**
     * With rules, a request's line and a chat's own line (#1086) never name its caller: a chat refused by the policy, in
     * its route, says {@code refused 403}; one refused before its route, by its identifier or for no caller, has no chat
     * line, only its request line.
     */
    @Test void theLogsLinesNeverNameTheCaller() throws Exception {
        withRules();
        decide = (c, a) -> c.name().equals("bob") ? Decision.refuse("bob runs no models") : Decision.allow();
        identifier = head -> {
            String who = head.header("x-caller");
            if ("eve".equals(who)) throw new IdentificationRefusedException(401, "sign in first", null);
            return who == null ? null : Caller.of(who);
        };
        assertEquals(200, chatAs(CHAT, "alice").statusCode());
        assertEquals(403, chatAs(CHAT, "bob").statusCode());
        assertEquals(401, chatAs(CHAT, "eve").statusCode());
        assertEquals(401, chatAs(CHAT, null).statusCode());
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        List<String> requests;
        // a request's line is logged once its reply is out
        while ((requests = logged.stream().filter(l -> l.startsWith("POST /v1/chat/completions ")).toList()).size() < 4
                && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(4, requests.size(), logged.toString());
        assertEquals(List.of(200, 403, 401, 401), requests.stream().map(l -> Integer.parseInt(l.split(" ")[2])).toList());
        List<String> chats = logged.stream().filter(l -> l.startsWith("chat ")).toList();
        assertEquals(2, chats.size(), chats.toString());
        assertTrue(chats.get(0).startsWith("chat " + CHAT + " interactive finished "), chats.get(0));
        assertTrue(chats.get(1).startsWith("chat " + CHAT + " interactive refused 403 "), chats.get(1));
        for (String l : Stream.concat(requests.stream(), chats.stream()).toList())
            for (String who : List.of("alice", "bob", "eve", "key="))
                assertFalse(l.contains(who), l);
    }

    /** A policy that throws is a 503, with a generic message; one past its time limit is too. */
    @Test void aPolicyThatFailsFailsClosed() throws Exception {
        withRules();
        decide = (c, a) -> { throw new IllegalStateException("the rules' store is down at /secret/place"); };
        var r = chatAs(CHAT, "alice");
        assertEquals(503, r.statusCode(), r.body());
        assertFalse(r.body().contains("secret"), r.body());
        assertEquals(List.of(), fake.loaded);
    }

    /** No caller is a 401; an identifier's refusal is its own status, reason and challenge. */
    @Test void anIdentifierSaysWhoAndMayRefuse() throws Exception {
        withRules();
        assertEquals(401, chatAs(CHAT, null).statusCode());
        identifier = head -> { throw new IdentificationRefusedException(401, "sign in first", "Bearer realm=\"fornax\""); };
        var r = chatAs(CHAT, "alice");
        assertEquals(401, r.statusCode());
        assertTrue(r.body().contains("sign in first"), r.body());
        assertEquals("Bearer realm=\"fornax\"", r.headers().firstValue("WWW-Authenticate").orElseThrow());
        assertEquals(List.of(), asked, "nothing decided for a request refused before it was known");
    }

    /**
     * A listing leaves out a model its caller may not know of, rather than failing; asked by id, it is a 404, as a model
     * not here is.
     */
    @Test void aListingLeavesOutWhatTheCallerMayNotKnowOf() throws Exception {
        withRules();
        decide = (c, a) -> a.model().equals(OTHER) ? Decision.refuse("not yours") : Decision.allow();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains(CHAT), r.body());
        assertFalse(r.body().contains("\"" + OTHER + "\""), r.body());
        assertEquals(404, sendAs("GET", "/v1/models/" + OTHER, null, "alice").statusCode());
    }

    /**
     * A policy that fails on a model of a listing fails the listing closed (503), as it fails any request: a model is
     * left out only when it is refused, and a policy that is down isn't answered as a list of none.
     */
    @Test void aListingWhosePolicyFailsFailsClosed() throws Exception {
        withRules();
        decide = (c, a) -> { if (a.model().equals(OTHER)) throw new IllegalStateException("down"); return Decision.allow(); };
        assertEquals(503, sendAs("GET", "/v1/models", null, "alice").statusCode());
        assertEquals(503, sendAs("GET", "/v1/models/" + OTHER, null, "alice").statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
    }

    /** A model's load through the model routes is decided on as a load, and refused as one. */
    @Test void aLoadIsDecidedOn() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("load") ? Decision.refuse("no loads") : Decision.allow();
        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(403, r.statusCode(), r.body());
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * An import is decided on as a download before its path is looked at (#1415): a caller the policy refuses downloads
     * gets the refusal whether or not a file is there, so it can't learn which paths exist on the server's machine; one
     * allowed is told what is wrong with the path. Decided on the catalogue's pins, so the offline hub isn't asked.
     */
    @Test void anImportIsDecidedOnBeforeItsPathIsLookedAt() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("download") ? Decision.refuse("no downloads") : Decision.allow();
        Path there = Files.write(dir.resolve("all-MiniLM-L6-v2.Q8_0.gguf"), new byte[] {1, 2, 3});
        for (Path p : List.of(dir.resolve("missing.gguf"), dir, there)) {
            var r = sendAs("POST", "/v1/models/all-minilm-l6-v2/import",
                    "{\"path\": " + org.fornax4j.api.internal.Json.write(p.toString()) + "}", "alice");
            assertEquals(403, r.statusCode(), p + ": " + r.body());
            assertNotEquals(FornaxServer.INVALID_PATH, get(org.fornax4j.Json.parse(r.body()), "error", "code"), p + ": " + r.body());
        }
        assertTrue(askedOn("download", "all-minilm-l6-v2"), "asked: " + asked);

        decide = (c, a) -> Decision.allow();   // a caller allowed is told what is wrong with the path
        for (Path p : List.of(dir.resolve("missing.gguf"), dir)) {
            var r = sendAs("POST", "/v1/models/all-minilm-l6-v2/import",
                    "{\"path\": " + org.fornax4j.api.internal.Json.write(p.toString()) + "}", "alice");
            assertEquals(400, r.statusCode(), p + ": " + r.body());
            assertEquals(FornaxServer.INVALID_PATH, get(org.fornax4j.Json.parse(r.body()), "error", "code"), p + ": " + r.body());
            assertEquals("path", get(org.fornax4j.Json.parse(r.body()), "error", "param"), p + ": " + r.body());
        }
        // decided on the catalogue's pins alone: the offline hub isn't asked about a file not in the cache
        var wrong = sendAs("POST", "/v1/models/all-minilm-l6-v2/import",
                "{\"path\": " + org.fornax4j.api.internal.Json.write(there.toString()) + "}", "alice");
        assertEquals(400, wrong.statusCode(), wrong.body());
        assertEquals("checksum_mismatch", get(org.fornax4j.Json.parse(wrong.body()), "error", "code"), wrong.body());
    }

    /** The path of {@code id}'s main file in the model folder, as {@code -m} names it. */
    private String fileOf(String id) throws Exception {
        return dir.resolve("models").resolve(ModelCatalog.require(id).parts().getFirst().primary().file()).toRealPath()
                .toString();
    }

    /** Whether the policy was asked {@code kind} on {@code id}. */
    private boolean askedOn(String kind, String id) {
        return asked.stream().anyMatch(a -> a.kind().equals(kind) && a.model().equals(id));
    }

    /**
     * A listing asks the policy about each id, also two ids for the same files (a catalogue id and the path of its
     * file): decisions are kept by id, so one id's decision never stands for the other's, and only the id allowed is
     * listed.
     */
    @Test void aListingDecidesOnEachIdOfTheSameFiles() throws Exception {
        String path = fileOf(CHAT);
        withRules(List.of(path));
        decide = (c, a) -> a.model().equals(CHAT) ? Decision.refuse("not yours") : Decision.allow();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(askedOn("info", CHAT), "asked about " + CHAT + ": " + asked);
        assertTrue(askedOn("info", path), "asked about " + path + ": " + asked);
        assertTrue(r.body().contains("\"" + path + "\""), r.body());
        assertFalse(r.body().contains("\"" + CHAT + "\""), r.body());
    }

    /** The other way round: the id allowed is listed though the path of its file, which comes first, is refused. */
    @Test void aListingListsTheIdAllowedThoughItsFilesPathIsRefused() throws Exception {
        String path = fileOf(CHAT);
        withRules(List.of(path));
        decide = (c, a) -> a.model().equals(path) ? Decision.refuse("not yours") : Decision.allow();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("\"" + CHAT + "\""), r.body());
        assertFalse(r.body().contains("\"" + path + "\""), r.body());
    }

    /** A model asked for by an id the policy refuses is a 404, though the path of its file is allowed. */
    @Test void aModelAskedForByARefusedIdIsNotHereThoughItsFilesPathIsAllowed() throws Exception {
        withRules(List.of(fileOf(CHAT)));
        decide = (c, a) -> a.model().equals(CHAT) ? Decision.refuse("not yours") : Decision.allow();
        var r = sendAs("GET", "/v1/models/" + CHAT, null, "alice");
        assertEquals(404, r.statusCode(), r.body());
        assertTrue(askedOn("info", CHAT), "asked about " + CHAT + ": " + asked);
    }

    /**
     * A download's start and its cancel answer with what the model is only once the policy is asked about the id's own
     * INFO, and a refusal of it is no answer of the model, though the path of its file is allowed.
     */
    @Test void aDownloadsAnswersAreDecidedOnByTheIdsOwnInfo() throws Exception {
        withRules(List.of(fileOf(CHAT)));
        decide = (c, a) -> a.model().equals(CHAT) && a.kind().equals("info") ? Decision.refuse("not yours")
                : Decision.allow();
        for (String method : List.of("POST", "DELETE")) {
            asked.clear();
            var r = sendAs(method, "/v1/models/" + CHAT + "/download", null, "alice");
            assertTrue(askedOn("info", CHAT), method + ": asked about " + CHAT + ": " + asked);
            assertFalse(r.statusCode() == 200 && r.body().contains("\"" + CHAT + "\""), method + ": " + r.body());
        }
    }

    /** A chat on an id the policy refuses is refused, though the path of its file is allowed. */
    @Test void aChatOnARefusedIdIsRefusedThoughItsFilesPathIsAllowed() throws Exception {
        withRules(List.of(fileOf(CHAT)));
        decide = (c, a) -> a.model().equals(CHAT) ? Decision.refuse("not yours") : Decision.allow();
        var r = chatAs(CHAT, "alice");
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(askedOn("run", CHAT), "asked about " + CHAT + ": " + asked);
    }

    /**
     * The allowed-models file lists a model by the name it was asked by as well as by its id, so a call's decision on
     * one spelling of a model never stands for another the file doesn't list, which is refused in either order.
     */
    @Test void aSpellingTheFileListsNeverStandsForOneItDoesnt() throws Exception {
        String listed = CHAT.toUpperCase(java.util.Locale.ROOT);
        start(b -> b.allowedModels(allowed(listed + "\n")));
        Access access = server.access();
        org.fornax4j.Resolved asListed = resolved(listed), byId = resolved(CHAT);
        assertEquals(asListed, byId, "the same files");
        assertEquals(asListed.id(), byId.id(), "the same id");
        Access.Call first = access.call(Caller.of("alice"));
        assertNull(decideOn(access, first, asListed), "listed");
        assertNotNull(decideOn(access, first, byId), "not listed, after one listed");
        Access.Call second = access.call(Caller.of("alice"));
        assertNotNull(decideOn(access, second, byId), "not listed");
        assertNull(decideOn(access, second, asListed), "listed, after one not listed");
    }

    /**
     * Without an allowed-models file, the name a model was asked by decides nothing, so a request by another spelling
     * of its id asks the policy once, as one by the id does, though the runtime finds it again by its id.
     */
    @Test void aRequestByAnotherSpellingIsDecidedOnOnce() throws Exception {
        withRules();
        var r = chatAs(CHAT.toUpperCase(java.util.Locale.ROOT), "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, asked.stream().filter(a -> a.kind().equals("run")).count(), asked.toString());
    }

    /**
     * With an allowed-models file too, a request by another spelling of an id it lists asks the policy once: the name
     * is the file's to decide by, not part of what the policy is asked.
     */
    @Test void aRequestByAnotherSpellingWithAFileIsDecidedOnOnce() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n")).plugin(new Rules(),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        var r = chatAs(CHAT.toUpperCase(java.util.Locale.ROOT), "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, asked.stream().filter(a -> a.kind().equals("run")).count(), asked.toString());
    }

    /**
     * A set's optional group asked for before its set in a call is refused, and let through in the same call once
     * the set is: the list is asked every time, as what it lets through grows within a call.
     */
    @Test void aSetsGroupRefusedBeforeItsSetIsLetThroughOnceItsSetIs() throws Exception {
        String image = "flux3-klein";
        var set = ModelCatalog.require(image);
        for (var p : set.parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, ProviderEnginesTest.header(1024));
        }
        for (var p : set.group(ModelCatalog.UPSAMPLER).parts()) {   // in a folder named for each file's repo
            Path f = dir.resolve("models").resolve(p.primary().repo()).resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, p.role().equals(ModelCatalog.UPSAMPLER_PROMPTS) ? "{}".getBytes()
                    : ProviderEnginesTest.header(1024));
        }
        start(b -> b.allowedModels(allowed(image + "\n")));
        var runtime = engines.runtime();
        Access.Call c = server.access().call(Caller.of("alice"));
        org.fornax4j.internal.CallScope.call(c.bound(), () -> {
            var e = assertThrows(org.fornax4j.GateRefusedException.class,
                    () -> runtime.groupForCall(image, ModelCatalog.UPSAMPLER, Map.of()));
            assertEquals(403, ApiError.server(e).status);
            runtime.forCall(image, org.fornax4j.api.Capability.IMAGE);
            assertFalse(runtime.groupForCall(image, ModelCatalog.UPSAMPLER, Map.of()).files().isEmpty());
            return null;
        });
    }

    /**
     * With an allowed-models file too, a model whose main file the Hub keeps in git is asked of the policy again once
     * it is downloaded in the same request, with its SHA-256.
     */
    @Test void aModelDownloadedMidCallIsAskedAgainWithAFile() throws Exception {
        try (var hubServer = new org.fornax4j.hub.FakeHub()) {
            hubServer.add("test-org/Tiny-GGUF", "tiny-Q4_K_M.gguf", ProviderEnginesTest.header(1024), false);
            FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(hubServer.endpoint())
                    .token(hubServer.token).modelFolders(ModelFolders.none()).offline(false).reserveBytes(0)
                    .retryDelay(Duration.ofMillis(10)).build();
            start(hub, true, List.of(), b -> b.allowedModels(allowed("test-org/Tiny-GGUF:Q4_K_M\n")).plugin(new Rules(),
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                    .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
            var r = chatAs("test-org/Tiny-GGUF:Q4_K_M", "alice");
            assertEquals(200, r.statusCode(), r.body());
            List<Action> runs = asked.stream().filter(a -> a.kind().equals("run")).toList();
            assertEquals(2, runs.size(), runs.toString());
            assertNull(runs.getFirst().sha256(), "not on disk yet: git's hash alone");
            assertNotNull(runs.get(1).sha256(), "on disk: its SHA-256");
        }
    }

    /** A listing asks the policy about each model once for each kind of action. */
    @Test void aListingAsksAboutEachModelOncePerKind() throws Exception {
        withRules();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertFalse(asked.isEmpty(), "asked");
        var times = asked.stream().collect(java.util.stream.Collectors.groupingBy(a -> a.kind() + " " + a.model(),
                java.util.stream.Collectors.counting()));
        times.forEach((what, n) -> assertEquals(1, n, what + ": " + asked));
        for (String id : List.of(CHAT, OTHER)) assertTrue(times.containsKey("info " + id), id + ": " + asked);
    }

    /**
     * Each action reaches the policy at most once per call, on every route that decides on several models in one
     * (a listing, a model by id, a download's start and cancel, an unpin or unload of a saved pin not here), with the
     * model asked for by several spellings and by the path of its file ({@link PolicyCalls}); and so with a policy
     * that decides a listing together, across its {@code decideAll} and its {@code decide}.
     */
    @Test void eachActionReachesThePolicyAtMostOncePerCall() throws Exception {
        handedOncePerCallOnEveryRoute();
        assertTrue(askedAll.isEmpty(), "a plain policy is asked decide alone: " + askedAll);
    }

    /** {@link #eachActionReachesThePolicyAtMostOncePerCall}, with a {@link BatchAccessPolicy}. */
    @Test void eachActionReachesABatchPolicyAtMostOncePerCall() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        handedOncePerCallOnEveryRoute();
        assertFalse(askedAll.isEmpty(), "a listing decided together");
        assertFalse(asked.isEmpty(), "and the routes' own actions alone");
    }

    private void handedOncePerCallOnEveryRoute() throws Exception {
        String path = fileOf(CHAT), upper = CHAT.toUpperCase(java.util.Locale.ROOT);
        for (String gone : List.of(OTHER, VIDEO))   // saved as pinned, not on disk now
            for (var p : ModelCatalog.require(gone).parts())
                Files.delete(dir.resolve("models").resolve(p.primary().file()));
        Path data = Files.createDirectories(dir.resolve("data"));
        SavedPins.write(data.resolve(SavedPins.FILE), java.util.Set.of(OTHER, VIDEO), Map.of());
        start(List.of(path), b -> b.dataDir(data).allowedModels(allowed(String.join("\n", CHAT, OTHER, VIDEO, path)))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        List<String[]> routes = List.of(new String[]{"GET", "/v1/models"}, new String[]{"GET", "/v1/models/" + CHAT},
                new String[]{"GET", "/v1/models/" + upper}, new String[]{"POST", "/v1/models/" + upper + "/download"},
                new String[]{"DELETE", "/v1/models/" + CHAT + "/download"},
                new String[]{"DELETE", "/v1/models/" + OTHER + "/pin"},
                new String[]{"POST", "/v1/models/" + VIDEO + "/unload"}, new String[]{"GET", "/health"},
                new String[]{"GET", "/v1/models/" + CHAT + "/estimate"});
        for (String[] route : routes) {
            var r = sendAs(route[0], route[1], null, "alice");
            if (route[1].contains(OTHER) || route[1].contains(VIDEO))
                assertEquals(200, r.statusCode(), "the saved pin let go: " + r.body());
        }
        assertEquals(200, chatAs(upper, "alice").statusCode());
        assertFalse(handed.none(), "asked");
        assertEquals(Map.of(), handed.moreThanOnce(), asked.toString());
    }

    /**
     * A call's {@code observe} is kept by its action as its others are: asked of the policy once, however many times
     * the call asks, and a refusal of it is a view with less in it, so it never marks the call refused.
     */
    @Test void anObserveIsAskedOncePerCallAndRefusesNoCall() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        Access access = server.access();
        Access.Call c = access.call(Caller.of("alice"));
        asked.clear();
        for (int i = 0; i < 3; i++) assertFalse(access.observes(c), "refused: " + i);
        assertEquals(List.of(new Action("observe", null, "(server)", null, c.id)), asked);
        assertEquals(Map.of(), handed.moreThanOnce(), asked.toString());
        assertFalse(c.refused, "a lessened view, not a refused call");
        assertEquals(1, c.actions.size(), "entered once");
    }

    /**
     * A listing decided together and an {@code observe} in one call are claimed by their actions alike: the listing's
     * models are handed over in its one call, the {@code observe} alone, once however many times the call asks, and
     * each is in the record once, asked. A refused {@code observe} leaves the call completed; one the policy failed on
     * marks it failed, as without a listing.
     */
    @Test void aListingDecidedTogetherAndAnObserveInOneCallAreEachAskedOnce() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        Access access = server.access();
        for (boolean fails : List.of(false, true)) {
            decide = (c, a) -> {
                if (!a.kind().equals("observe")) return Decision.allow();
                if (fails) throw new IllegalStateException("the rules' store is down");
                return Decision.refuse("not an operator");
            };
            asked.clear();
            askedAll.clear();
            records.clear();
            String id = "listing-and-observe-" + fails;
            var listed = new AtomicReference<List<Engines.Listed>>();
            access.runAs(Caller.of("alice"), id, () -> {
                listed.set(engines.models());
                for (int i = 0; i < 3; i++) assertFalse(access.observes(), "not observed: " + i);
            });
            assertFalse(listed.get().isEmpty(), "listed");
            assertEquals(1, askedAll.size(), "the listing in one call: " + askedAll);
            List<Action> infos = askedAll.getFirst();
            assertTrue(infos.stream().allMatch(a -> a.kind().equals("info")), infos.toString());
            assertEquals(1, asked.size(), "observe alone, once: " + asked);
            assertNotEquals(id, asked.getFirst().call(), "a run is a call of its own under its request (#1134)");
            assertEquals(List.of(new Action("observe", null, "(server)", null, id, asked.getFirst().call())), asked,
                    "observe alone, once");
            assertEquals(Map.of(), handed.moreThanOnce(), "no action handed twice: " + asked);
            Event r;
            do { r = records.poll(10, TimeUnit.SECONDS); } while (r != null && !r.request().equals(id));
            assertNotNull(r, "recorded");
            List<Action> expected = new ArrayList<>(infos);
            expected.add(asked.getFirst());
            assertEquals(expected, r.actions(), "the listing's actions, then the observe, each once");
            assertTrue(r.asked().stream().allMatch(b -> b), r.asked().toString());
            assertEquals(fails ? Event.Outcome.FAILED : Event.Outcome.COMPLETED, r.outcome(),
                    "a refused observe refuses no call; a failed one is recorded failed");
        }
    }

    /**
     * Two {@code observe}s of one call at once, on two threads, ask the policy once: the second waits for the first's
     * claim and takes its answer, an allow here, rather than asking again or failing closed.
     */
    @Test void twoObservesRacingInOneCallAskThePolicyOnce() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        decide = (c, a) -> {
            if (calls.incrementAndGet() == 1) {
                inCall.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Decision.allow();
            }
            return Decision.refuse("asked again");
        };
        withRules();
        Access access = server.access();
        Access.Call c = access.call(Caller.of("alice"));
        var first = new AtomicReference<Boolean>();
        var second = new AtomicReference<Boolean>();
        Thread one = Thread.ofPlatform().start(() -> first.set(access.observes(c)));
        Thread two = null;
        try {
            assertTrue(inCall.await(10, TimeUnit.SECONDS), "the first's call made");
            two = Thread.ofPlatform().start(() -> second.set(access.observes(c)));
            awaitParkedOrDone(two);
        } finally { release.countDown(); }
        one.join(Duration.ofSeconds(10));
        two.join(Duration.ofSeconds(10));
        assertEquals(1, calls.get(), "the policy asked once");
        assertEquals(Map.of(), handed.moreThanOnce());
        assertEquals(1, c.actions.size(), "entered once");
        assertEquals(true, first.get(), "the claimer's allow");
        assertEquals(true, second.get(), "the waiter's: the claimer's allow");
        assertFalse(c.undecided(), "allowed: not undecided");
    }

    /** A supplier named that no plugin of the server has stops the start: a missing jar never means no rules. */
    @Test void aSupplierNamedThatNoPluginHasStopsTheStart() {
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.decisionFrom("nobody")));
        assertTrue(e.getMessage().contains("nobody"), e.getMessage());
    }

    /**
     * The plugins file's {@code caller}, {@code decision} and {@code record} lines name the plugin for each point, as the
     * builder does; a point the two name different plugins for stops the build.
     */
    @Test void thePluginsFileNamesThePluginForEachPoint() throws Exception {
        Path file = PluginJars.file(dir, List.of("caller = rules", "decision = rules", "record = rules"));
        start(b -> b.plugins(file).plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of()));
        decide = (c, a) -> Decision.refuse("not today");
        assertEquals(401, chatAs(CHAT, null).statusCode(), "the identifier's, in place of the keys");
        var r = chatAs(CHAT, "alice");
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("not today"), r.body());
        assertNotNull(records.poll(10, TimeUnit.SECONDS), "recorded");
        server.close();
        server = null;
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.plugins(file).decisionFrom("other")));
        assertTrue(e.getMessage().contains("rules") && e.getMessage().contains("other"), e.getMessage());
    }

    /** The rules' plugin, given to the server, as {@link #withRules} gives it, named for no point. */
    private FornaxServer.Builder rules(FornaxServer.Builder b) {
        return b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of());
    }

    /** A required plugin the plugins file doesn't list stops the build, before any model the server starts with loads. */
    @Test void aRequiredPluginThatIsAbsentStopsTheStart() throws Exception {
        Path file = PluginJars.file(dir, List.of("# no plugins"));
        var e = assertThrows(IllegalArgumentException.class, () -> start(List.of(OTHER), b -> b.plugins(file)
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required, but the plugins file names no plugin rules", e.getMessage());
        assertTrue(fake == null || fake.loaded.isEmpty(), "nothing loaded");
    }

    /** With no plugins file at all, a requirement still stops the build: losing the file doesn't lose it. */
    @Test void aRequirementWithNoPluginsFileStopsTheStart() {
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.requirePlugin("rules", Set.of())));
        assertEquals("plugin rules is required, but the server has no plugins file", e.getMessage());
    }

    /**
     * A required plugin loaded but not named for a point it is required for, or named for another point, or one with
     * another plugin named for it, stops the build before the plugin starts or is asked for its points; the error says
     * where the point was named, the builder's own apart from the plugins file's.
     */
    @Test void aRequiredPluginNotNamedForItsPointStopsTheStart() throws Exception {
        var started = new AtomicBoolean();
        onStart = ctx -> started.set(true);
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b)
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required for decision, but the server's settings name no decision", e.getMessage(),
                "no plugins file: the builder's settings");
        e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b).recordFrom("rules")
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required for decision, but the server's settings name no decision", e.getMessage(),
                "named for another point than it is required for");
        e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b).decisionFrom("other")
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required for decision, but the builder's decisionFrom names plugin other",
                e.getMessage());
        Path none = PluginJars.file(dir, List.of("record = rules"));
        e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b.plugins(none))
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required for decision, but the plugins file names no decision", e.getMessage());
        Path other = PluginJars.file(dir, List.of("decision = other"));
        e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b.plugins(other))
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required for decision, but the plugins file names plugin other for decision",
                e.getMessage());
        PluginJars.file(dir, List.of("record = rules"));   // the one file, written again
        e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b.plugins(none)).decisionFrom("other")
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("plugin rules is required for decision, but the builder's decisionFrom names plugin other",
                e.getMessage(), "a plugins file naming no decision: the builder's");
        assertFalse(started.get(), "not started");
        assertEquals(List.of(), asked, "not asked");
    }

    /** A required plugin named for its point that then supplies nothing there doesn't meet the requirement. */
    @Test void aRequiredPluginThatSuppliesNothingAtItsPointStopsTheStart() {
        ServerPlugin empty = new ServerPlugin() {
            @Override public String name() { return "rules"; }
            @Override public void start(PluginContext context) {}
            @Override public void stop() {}
            @Override public Optional<AccessPolicy> accessPolicy() { return Optional.empty(); }
        };
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> b.plugin(empty,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of()).decisionFrom("rules")
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertEquals("the server's settings name plugin rules for its decision, which it doesn't supply", e.getMessage());
    }

    /** A name given twice is required for the points of both: the second's points add to the first's. */
    @Test void aRequirementGivenTwiceMergesItsPoints() {
        var e = assertThrows(IllegalArgumentException.class, () -> start(b -> rules(b).callerFrom("rules")
                .requirePlugin("rules", Set.of(FornaxServer.Point.CALLER))
                .requirePlugin("rules", Set.of(FornaxServer.Point.RECORD))));
        assertEquals("plugin rules is required for record, but the server's settings name no record", e.getMessage());
    }

    /** A required plugin's name is a plugin's name, and its points none null: anything else is refused as it is given. */
    @Test void aRequiredPluginsNameIsAPluginsName() {
        for (String bad : List.of("", "Rules", "-rules", "a b"))
            assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().requirePlugin(bad, Set.of()), bad);
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().requirePlugin(null, Set.of()));
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().requirePlugin("rules", null));
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().requirePlugin("rules",
                Collections.singleton(null)));
    }

    /**
     * A required plugin whose start throws stops the start, as any plugin's does: one that supplies a point, started
     * before the server's own start work, and one required for no point, started after it.
     */
    @Test void aRequiredPluginWhoseStartFailsStopsTheStart() {
        onStart = ctx -> { throw new IllegalStateException("no settings"); };
        var e = assertThrows(IllegalStateException.class, () -> start(b -> rules(b).decisionFrom("rules")
                .requirePlugin("rules", Set.of(FornaxServer.Point.DECISION))));
        assertTrue(e.getMessage().startsWith("plugin rules failed to start"), e.getMessage());
        e = assertThrows(IllegalStateException.class, () -> start(b -> rules(b).requirePlugin("rules", Set.of())));
        assertTrue(e.getMessage().startsWith("plugin rules failed to start"), e.getMessage());
    }

    /** A plugin required for no point, loaded and started, meets the requirement: the server starts. */
    @Test void aRequirementOfNoPointIsMetByThePluginLoaded() throws Exception {
        var started = new AtomicBoolean();
        onStart = ctx -> started.set(true);
        start(b -> rules(b).requirePlugin("rules", Set.of()));
        assertTrue(started.get(), "started");
    }

    /** With every required plugin loaded and named for its points, the server starts and runs as without the requirement. */
    @Test void aRequirementMetStartsTheServerAsBefore() throws Exception {
        Path file = PluginJars.file(dir, List.of("caller = rules", "decision = rules", "record = rules"));
        start(b -> rules(b.plugins(file))
                .requirePlugin("rules", Set.of(FornaxServer.Point.CALLER, FornaxServer.Point.DECISION, FornaxServer.Point.RECORD)));
        decide = (c, a) -> Decision.refuse("not today");
        var r = chatAs(CHAT, "alice");
        assertEquals(403, r.statusCode(), r.body());
        assertNotNull(records.poll(10, TimeUnit.SECONDS), "recorded");
    }

    /** With an identifier, a request's Host and Origin are still checked first: one from a page not allowed is refused. */
    @Test void anIdentifiersServerStillRefusesAnOriginNotAllowed() throws Exception {
        withRules();
        var identified = new AtomicLong();
        identifier = head -> { identified.incrementAndGet(); return Caller.of("alice"); };
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models"))
                .header("Origin", "https://elsewhere.example").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode(), r.body());
        assertEquals(0, identified.get(), "refused before it is asked");
        assertEquals(200, sendAs("GET", "/v1/models", null, "alice").statusCode());
    }

    /** Work bound to no call, the app's own outside a request, is refused under the gate, and logged once. */
    @Test void workBoundToNoCallIsRefused() throws Exception {
        withRules();
        var e = assertThrows(RuntimeException.class, () -> server.fornax().load(CHAT));
        assertEquals(List.of(), fake.loaded);
        assertEquals(1, logged.stream().filter(l -> l.contains("no request or server call bound")).count(), e + " " + logged);
    }

    /**
     * A plugin's in-process call with no request or call of its own bound, which the gate can't decide on, is fornax-api's
     * refusal, undecided (a 503, the server's code): its load, and its listing, which fails rather than leaving the
     * models out, as the server's listing fails.
     */
    @Test void aPluginsCallTheGateCouldNotDecideOnIsAnUndecidedRefusal() throws Exception {
        var context = new AtomicReference<PluginContext>();
        onStart = context::set;
        withRules();
        var load = assertInstanceOf(org.fornax4j.api.RefusedException.class,
                assertThrows(RuntimeException.class, () -> context.get().fornax().load(CHAT)));
        assertEquals(503, load.status());
        assertTrue(load.isUndecided());
        assertEquals("server_error", load.code());
        assertEquals("the server couldn't decide on the request just now", load.getMessage());
        var listing = assertInstanceOf(org.fornax4j.api.RefusedException.class,
                assertThrows(RuntimeException.class, () -> context.get().fornax().models()));
        assertTrue(listing.isUndecided(), listing.toString());
        assertEquals(List.of(), fake.loaded);
    }

    /**
     * A plugin's in-process call its rules refuse is fornax-api's refusal, decided (a 403, {@code forbidden}), with the
     * rules' reason; its listing leaves the model refused out and lists the rest, as the server's does.
     */
    @Test void aPluginsCallTheRulesRefuseIsARefusal() throws Exception {
        List<RuntimeException> refused = new CopyOnWriteArrayList<>();
        List<List<String>> listed = new CopyOnWriteArrayList<>();
        onStart = ctx -> {
            listed.add(ctx.fornax().models().stream().map(org.fornax4j.api.ModelInfo::id).toList());
            try { ctx.fornax().load(OTHER); }
            catch (RuntimeException e) { refused.add(e); }
        };
        decide = (c, a) -> a.model().equals(OTHER) ? Decision.refuse("not yours") : Decision.allow();
        withRules();
        assertEquals(1, refused.size(), refused.toString());
        var e = assertInstanceOf(org.fornax4j.api.RefusedException.class, refused.getFirst());
        assertEquals(403, e.status());
        assertFalse(e.isUndecided());
        assertEquals("forbidden", e.code());
        assertEquals("not yours", e.getMessage());
        assertTrue(listed.getFirst().contains(CHAT), listed.toString());
        assertFalse(listed.getFirst().contains(OTHER), listed.toString());
    }

    /**
     * A plugin loaded apart, which sees fornax-api alone, catches the gate's refusal by fornax-api's type: its listing,
     * at its start, where the rules fail on what a model's files say (INFO), is an undecided refusal, a 503.
     */
    @Test void aPluginLoadedApartCatchesTheRefusalByFornaxApisType() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        String key = "fornax.test.plugin." + java.util.UUID.randomUUID();
        System.getProperties().put(key, events);
        try {
            Path jar = PluginJars.jar(dir, "echo");
            var lines = new ArrayList<>(PluginJars.entry("echo", jar, key,
                    "probe = org.fornax4j.api.RefusedException,org.fornax4j.GateRefusedException"));
            lines.addAll(List.of("caller = rules", "decision = rules", "record = rules"));
            Path file = PluginJars.file(dir, lines);
            decide = (c, a) -> {
                if (c.name().equals("(plugin echo)") && a.kind().equals("info")) throw new IllegalStateException("down");
                return Decision.allow();
            };
            start(b -> rules(b.plugins(file)));
            assertTrue(events.contains("sees org.fornax4j.api.RefusedException"), events.toString());
            assertTrue(events.contains("blind org.fornax4j.GateRefusedException"), events.toString());
            assertTrue(events.contains("models refused 503 server_error"), events.toString());
        } finally {
            System.getProperties().remove(key);
            System.getProperties().remove(key + ".context");
        }
    }

    /**
     * The server's gate's error reaches the runtime as its refusal with the error's status and code, the error its cause:
     * so the server's own refusal ({@link Access#refusal}) and its answer ({@link ApiError#server(Throwable)}) are the
     * error's, as they were; and a refusal is no fault of the lookup's ({@link ProviderEngines#apiError}).
     */
    @Test void theServersGateErrorIsARefusalWithItsStatusAndCode() {
        var forbidden = new ApiError(403, "permission_error", "no", null, "forbidden");
        var refused = ProviderEngines.refusal(null, org.fornax4j.Gate.Kind.RUN, forbidden);
        assertEquals(403, refused.status());
        assertEquals("forbidden", refused.code());
        assertEquals("no", refused.getMessage());
        assertSame(forbidden, refused.getCause());
        assertSame(forbidden, Access.refusal(refused));
        assertSame(forbidden, ApiError.server(refused));
        assertSame(refused, ProviderEngines.apiError(refused));
        var down = new ApiError(503, "server_error", "the server couldn't decide on the request just now", null, null);
        var undecided = ProviderEngines.refusal(null, org.fornax4j.Gate.Kind.INFO, down);
        assertEquals(503, undecided.status());
        assertTrue(undecided.isUndecided());
        assertEquals("server_error", undecided.code(), "its type, where it has no code");
        assertNull(Access.refusal(undecided));
        assertSame(down, ApiError.server(undecided));
    }

    /** Records past the queue are dropped and counted, and the count is given to the recorder before its next record. */
    @Test void recordsPastTheQueueAreCounted() throws Exception {
        withRules();
        recording = new CountDownLatch(1);
        Access access = server.access();
        Access.Call c = access.call(Caller.of("alice"));
        c.add(new Action("run", "chat", CHAT, null, c.id));
        for (int i = 0; i < Access.RECORD_QUEUE + 5; i++) access.record(c, Event.Outcome.COMPLETED, 200);
        recording.countDown();
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (droppedTold.get() == 0 && System.nanoTime() < deadline) {
            access.record(c, Event.Outcome.COMPLETED, 200);
            Thread.sleep(5);
        }
        assertTrue(droppedTold.get() >= 4, "dropped " + droppedTold.get());
    }

    /**
     * With an identifier, a video job is its caller's by the identifier's name: another's is a 404 and not listed; its clip, made after its request ended, is decided
     * on for its caller and recorded under its request's id.
     */
    @Test void aVideoJobIsItsCallersAloneByTheIdentifier() throws Exception {
        withRules();
        var r = sendAs("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}", "alice");
        assertEquals(200, r.statusCode(), r.body());
        String id = (String) ((Map<?, ?>) org.fornax4j.Json.parse(r.body())).get("id");
        assertEquals(200, sendAs("GET", "/v1/videos/" + id, null, "alice").statusCode());
        assertEquals(404, sendAs("GET", "/v1/videos/" + id, null, "bob").statusCode());
        assertFalse(sendAs("GET", "/v1/videos", null, "bob").body().contains(id));
        assertEquals(404, sendAs("DELETE", "/v1/videos/" + id, null, "bob").statusCode());
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (asked.stream().noneMatch(a -> a.kind().equals("run") && a.model().equals(VIDEO)) && System.nanoTime() < deadline)
            Thread.sleep(20);
        Action run = asked.stream().filter(a -> a.kind().equals("run") && a.model().equals(VIDEO)).findFirst().orElseThrow();
        assertEquals("alice", askedFor.get(asked.indexOf(run)).name());
        // the clip is a call of its own under the request (#1134): its request's id, a call id of its own
        List<Event> seen = new java.util.ArrayList<>();
        Event clip = null;
        while (clip == null) {
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "the clip recorded: " + seen);
            seen.add(e);
            if (!e.call().equals(e.request())) clip = e;
        }
        Event c = clip;
        assertEquals("alice", c.caller().name());
        assertTrue(c.actions().stream().anyMatch(a -> a.kind().equals("run") && a.model().equals(VIDEO)), c.toString());
        assertTrue(c.actions().stream().allMatch(a -> a.call().equals(c.call()) && a.request().equals(c.request())));
        assertTrue(seen.stream().anyMatch(e -> e.request().equals(c.request()) && e.call().equals(e.request())),
                "its request's own record has the request's id: " + seen);
    }

    /** A video the policy refuses is refused when it is asked for, with its reason: no job is made, and it is recorded. */
    @Test void aVideoThePolicyRefusesMakesNoJob() throws Exception {
        withRules();
        decide = (c, a) -> a.model().equals(VIDEO) ? Decision.refuse("no clips today") : Decision.allow();
        var r = sendAs("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}", "alice");
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("no clips today"), r.body());
        assertFalse(sendAs("GET", "/v1/videos", null, "alice").body().contains("\"video_"));
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.REFUSED, e.outcome());
    }

    /**
     * A request refused before its caller is known is recorded with no caller; one whose identifier fails is recorded
     * as failed, not refused.
     */
    @Test void aRequestRefusedBeforeItsCallerIsKnownIsRecordedWithNone() throws Exception {
        withRules();
        assertEquals(401, chatAs(CHAT, null).statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertNull(e.caller(), "no caller: it was refused before it was known");
        assertEquals(Event.Outcome.REFUSED, e.outcome());
        assertEquals(401, e.status());
        identifier = head -> { throw new IllegalStateException("down"); };
        assertEquals(503, chatAs(CHAT, "alice").statusCode());
        e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertNull(e.caller());
        assertEquals(Event.Outcome.FAILED, e.outcome(), "its identifier failed: nothing was refused");
        assertEquals(503, e.status());
    }

    /** A policy that fails is recorded as a failure (503), not a refusal. */
    @Test void aPolicyThatFailsIsRecordedAsFailed() throws Exception {
        withRules();
        decide = (c, a) -> { throw new IllegalStateException("down"); };
        assertEquals(503, chatAs(CHAT, "alice").statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(503, e.status());
        assertEquals(List.of(true), e.asked(), "handed to the policy, which threw: " + e.actions());
    }

    /** A policy that answers null fails the request; the action was handed to it, so its record marks it asked. */
    @Test void aPolicyThatAnswersNullIsRecordedAsAsked() throws Exception {
        withRules();
        decide = (c, a) -> null;
        assertEquals(503, chatAs(CHAT, "alice").statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(List.of(true), e.asked(), e.actions().toString());
    }

    /**
     * Each action a record lists is marked by whether the policy was asked about it: those it allowed and those it
     * refused are; one the allowed-models file refused, which the policy never saw, is listed too, unmarked.
     */
    @Test void aRecordMarksTheActionsThePolicyWasAsked() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n" + OTHER + "\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        decide = (c, a) -> a.model().equals(OTHER) ? Decision.refuse("not yours") : Decision.allow();
        assertEquals(200, sendAs("GET", "/v1/models", null, "alice").statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(e.actions().size(), e.asked().size());
        Map<String, Boolean> byModel = new HashMap<>();
        for (int i = 0; i < e.actions().size(); i++) byModel.put(e.actions().get(i).model(), e.asked(i));
        assertEquals(true, byModel.get(CHAT), "allowed: " + byModel);
        assertEquals(true, byModel.get(OTHER), "refused by the policy: " + byModel);
        assertEquals(false, byModel.get(VIDEO), "refused by the file, never asked: " + byModel);
        assertTrue(asked.stream().noneMatch(a -> a.model().equals(VIDEO)), asked.toString());
    }

    /** With a recorder and no policy, every action is recorded, none of them asked. */
    @Test void withNoPolicyNoActionIsAsked() throws Exception {
        start(b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").recordFrom("rules"));
        assertEquals(200, chatAs(CHAT, "alice").statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertFalse(e.actions().isEmpty());
        assertTrue(e.asked().stream().noneMatch(b -> b), e.asked().toString());
        assertTrue(asked.isEmpty(), asked.toString());
    }

    /**
     * A hand-over is decided once: raced against its time limit, many times over, it has begun once the call returns or
     * throws if and only if the supplier is then called, so a record never names as unasked what a policy decided.
     *
     * <p>The race is lopsided: with limits of up to 49 us it begins before its caller gives up in all but some 2 to 260
     * rounds of 5,000 on Linux, and a fast machine can see none given up (#1157). So after the 5,000 it goes on until
     * both sides have been seen, for up to a minute, at the limit that gives the side still missing: 0, which gives up
     * far more often, or a second, which begins. The invariant is checked in every round however the race falls.
     */
    @Test void aHandOverHasBegunIfAndOnlyIfItsSupplierIsCalled() throws Exception {
        withRules();
        Access access = server.access();
        var inFlight = new java.util.concurrent.Semaphore(Access.MAX_IN_FLIGHT);
        var s = new Access.Supplied<>("race", new Object(), getClass().getClassLoader(), inFlight);
        int n = 5_000, most = 1_000_000, gaveUp = 0, began = 0;
        boolean[] atReturn = new boolean[most];
        var entered = new java.util.concurrent.atomic.AtomicIntegerArray(most);
        long until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        int i = 0;
        for (; i < n || (began == 0 || gaveUp == 0) && i < most && System.nanoTime() - until < 0; i++) {
            int k = i;
            var h = new Access.HandOver();
            Duration limit = i < n ? Duration.ofNanos(i % 50 * 1_000) : began == 0 ? Duration.ofSeconds(1) : Duration.ZERO;
            try { access.call(s, h, () -> { entered.set(k, 1); return null; }, limit); }
            catch (java.util.concurrent.TimeoutException e) { /* past it: the race */ }
            atReturn[i] = h.began();
            if (atReturn[i]) began++; else gaveUp++;
        }
        int rounds = i;
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (inFlight.availablePermits() < Access.MAX_IN_FLIGHT && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(Access.MAX_IN_FLIGHT, inFlight.availablePermits(), "every call begun has ended");
        Thread.sleep(50);   // a call given up on that was to run would have by now
        for (int j = 0; j < rounds; j++) assertEquals(atReturn[j], entered.get(j) == 1, "call " + j);
        System.out.printf("[race] %d rounds: %d began, %d given up%n", rounds, began, gaveUp);
        assertTrue(began > 0 && gaveUp > 0, "both sides of the race were run, in " + rounds + " rounds: " + began
                + " began, " + gaveUp + " given up");
    }

    /** A call made as the server closes is given up on, never begun, and gives its place back. */
    @Test void aCallAsTheServerClosesIsGivenUpOn() throws Exception {
        withRules();
        Access access = server.access();
        var inFlight = new java.util.concurrent.Semaphore(Access.MAX_IN_FLIGHT);
        var s = new Access.Supplied<>("closing", new Object(), getClass().getClassLoader(), inFlight);
        access.close();
        var h = new Access.HandOver();
        var entered = new AtomicBoolean();
        var x = assertThrows(IllegalStateException.class,
                () -> access.call(s, h, () -> { entered.set(true); return null; }, Duration.ofSeconds(5)));
        assertTrue(x.getMessage().contains("closing"), x.getMessage());
        assertFalse(h.began(), "not handed over");
        assertFalse(h.begin(), "given up on: final");
        assertFalse(entered.get());
        assertEquals(Access.MAX_IN_FLIGHT, inFlight.availablePermits(), "its place given back");
    }

    /** An action not handed to the policy, as {@value Access#MAX_IN_FLIGHT} calls to it are still running, is unmarked. */
    @Test void anActionThePolicyWasntCalledForIsUnmarked() throws Exception {
        withRules();
        var hold = new AtomicBoolean(true);
        decide = (c, a) -> {
            while (hold.get()) {   // deaf to its interrupt
                Thread.interrupted();
                LockSupport.parkNanos(10_000_000);
            }
            return Decision.allow();
        };
        try {
            List<Thread> late = new ArrayList<>();
            for (int i = 0; i < Access.MAX_IN_FLIGHT; i++)
                late.add(Thread.ofVirtual().start(() -> {
                    try { chatAs(CHAT, "alice"); } catch (Exception x) { throw new IllegalStateException(x); }
                }));
            for (Thread t : late) t.join();
            List<Event> lateRecords = new ArrayList<>();
            for (int i = 0; i < Access.MAX_IN_FLIGHT; i++) {
                Event e = records.poll(10, TimeUnit.SECONDS);
                assertNotNull(e, "recorded");
                lateRecords.add(e);
            }
            assertTrue(lateRecords.stream().allMatch(e -> e.asked().equals(List.of(true))), "late, but asked");
            int before = asked.size();
            assertEquals(503, chatAs(CHAT, "bob").statusCode());
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded");
            assertEquals("bob", e.caller().name());
            assertEquals(1, e.actions().size(), e.actions().toString());
            assertEquals(List.of(false), e.asked(), "not handed to it");
            assertEquals(before, asked.size(), "the policy wasn't called");
        } finally { hold.set(false); }
    }

    /**
     * A policy past its time limit is interrupted, and its late allow is ignored: the request is a 503, nothing loads,
     * and it is recorded as failed (503), so a plugin takes what was done from the record, not from its own answer.
     */
    @Test void aPolicyPastItsTimeLimitIsInterruptedAndItsLateAnswerIgnored() throws Exception {
        withRules();
        var interrupted = new CountDownLatch(1);
        decide = (c, a) -> {
            try { new CountDownLatch(1).await(Access.TIMEOUT.toSeconds() * 3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { interrupted.countDown(); }
            return Decision.allow();   // late: ignored
        };
        var r = chatAs(CHAT, "alice");
        assertEquals(503, r.statusCode(), r.body());
        assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the policy's thread was interrupted");
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(503, e.status());
        assertEquals(List.of(), fake.loaded, "the late allow loaded nothing");
        assertEquals(List.of(true), e.asked(), "handed to it, though late");
    }

    /** A listing that leaves out a model its caller may not know of answers in full: it is recorded as completed. */
    @Test void aListingLeavingOutAModelIsRecordedCompleted() throws Exception {
        withRules();
        decide = (c, a) -> a.model().equals(OTHER) ? Decision.refuse("not yours") : Decision.allow();
        assertEquals(200, sendAs("GET", "/v1/models", null, "alice").statusCode());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.COMPLETED, e.outcome());
        assertEquals(200, e.status());
    }

    /**
     * The names the server gives its own work and the plugins' are its own: an identifier that gives one fails closed
     * (503), rather than the request passing as the server's, which sees every video job.
     */
    @Test void anIdentifierCantNameACallerAsTheServersOwn() throws Exception {
        withRules();
        var r = sendAs("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}", "alice");
        assertEquals(200, r.statusCode(), r.body());
        String id = (String) ((Map<?, ?>) org.fornax4j.Json.parse(r.body())).get("id");
        for (String name : List.of("(server)", "(open)", "(plugin rules)")) {
            var s = sendAs("GET", "/v1/videos/" + id, null, name);
            assertEquals(503, s.statusCode(), name + ": " + s.body());
        }
        assertTrue(logged.stream().anyMatch(l -> l.contains("plugin rules failed identifying a caller")), logged.toString());
    }

    /**
     * The calls to a supplier still running past their time limit count toward its limit, so that one that never ends
     * can't make threads without end; once they end, it is called again.
     */
    @Test void callsPastTheirTimeLimitCountUntilTheyEnd() throws Exception {
        withRules();
        var hold = new AtomicBoolean(true);
        identifier = head -> {
            while (hold.get()) {   // deaf to its interrupt
                Thread.interrupted();
                LockSupport.parkNanos(10_000_000);
            }
            return Caller.of("alice");
        };
        var head = new org.fornax4j.api.plugin.RequestHead("GET", "/v1/models", Map.of(), null);
        Access access = server.access();
        List<Thread> late = new ArrayList<>();
        for (int i = 0; i < Access.MAX_IN_FLIGHT; i++)
            late.add(Thread.ofVirtual().start(() -> assertThrows(ApiError.class, () -> access.identify(head))));
        for (Thread t : late) t.join();
        identifier = head2 -> Caller.of("bob");
        long t0 = System.nanoTime();
        var e = assertThrows(ApiError.class, () -> access.identify(head), "the late calls still count");
        assertEquals(503, e.status);
        assertTrue(System.nanoTime() - t0 < Access.TIMEOUT.toNanos() / 2, "at once, not after a time limit");
        hold.set(false);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Caller c = null;
        while (c == null && System.nanoTime() < deadline) {
            try { c = access.identify(head); }
            catch (ApiError x) { Thread.sleep(20); }
        }
        assertNotNull(c, "called again once the late calls end");
    }

    /**
     * The records dropped past the queue are counted exactly, each once: the first is taken by the recorder's thread at
     * once, the queue holds the next {@value Access#RECORD_QUEUE}, and the rest are dropped.
     */
    @Test void theDroppedCountIsExact() throws Exception {
        withRules();
        recording = new CountDownLatch(1);
        Access access = server.access();
        Access.Call c = access.call(Caller.of("alice"));
        c.add(new Action("run", "chat", CHAT, null, c.id));
        for (int i = 0; i < 1 + Access.RECORD_QUEUE + 7; i++) access.record(c, Event.Outcome.COMPLETED, 200);
        recording.countDown();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (records.size() < Access.RECORD_QUEUE && System.nanoTime() < deadline) Thread.sleep(20);
        assertEquals(7, droppedTold.get(), "each record dropped, counted once");
    }

    /**
     * A model whose main file the Hub keeps in git has no SHA-256 until it is downloaded: it is decided on again with it
     * once on disk, before it is opened, in the same request.
     */
    @Test void aModelDecidedOnBeforeItsDownloadIsDecidedOnAgainWithItsSha256() throws Exception {
        try (var hubServer = new org.fornax4j.hub.FakeHub()) {
            hubServer.add("test-org/Tiny-GGUF", "tiny-Q4_K_M.gguf", ProviderEnginesTest.header(1024), false);
            FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(hubServer.endpoint())
                    .token(hubServer.token).modelFolders(ModelFolders.none()).offline(false).reserveBytes(0)
                    .retryDelay(Duration.ofMillis(10)).build();
            start(hub, true, List.of(), b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                    Map.of()).callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
            var r = chatAs("test-org/Tiny-GGUF:Q4_K_M", "alice");
            assertEquals(200, r.statusCode(), r.body());
            List<Action> runs = asked.stream().filter(a -> a.kind().equals("run")).toList();
            assertEquals(2, runs.size(), runs.toString());
            assertNull(runs.getFirst().sha256(), "not on disk yet: git's hash alone");
            assertNotNull(runs.get(1).sha256(), "on disk: its SHA-256");
        }
    }

    /**
     * A model whose main file the Hub keeps in LFS is decided on, before its download, with the SHA-256 the Hub gives,
     * which the download is checked against: once, as it is the SHA-256 that is then on disk.
     */
    @Test void aModelInLfsIsDecidedOnBeforeItsDownloadWithTheHubsSha256() throws Exception {
        try (var hubServer = new org.fornax4j.hub.FakeHub()) {
            byte[] content = ProviderEnginesTest.header(1024);
            hubServer.add("test-org/Tiny-GGUF", "tiny-Q4_K_M.gguf", content, true);
            FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(hubServer.endpoint())
                    .token(hubServer.token).modelFolders(ModelFolders.none()).offline(false).reserveBytes(0)
                    .retryDelay(Duration.ofMillis(10)).build();
            start(hub, true, List.of(), b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                    Map.of()).decisionFrom("rules"));
            var r = chatAs("test-org/Tiny-GGUF:Q4_K_M", "alice");
            assertEquals(200, r.statusCode(), r.body());
            List<Action> runs = asked.stream().filter(a -> a.kind().equals("run")).toList();
            assertEquals(1, runs.size(), runs.toString());
            String expected = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
            assertEquals(expected, runs.getFirst().sha256(), "the Hub's SHA-256, before the download");
        }
    }

    /**
     * An identifier's refusal says its status, reason and challenge as it was made: none can be changed by a subclass,
     * as each reaches the response.
     */
    @Test void aRefusalsStatusAndChallengeAreFixed() throws Exception {
        for (String m : List.of("status", "challenge", "getMessage"))
            assertTrue(java.lang.reflect.Modifier.isFinal(IdentificationRefusedException.class.getMethod(m).getModifiers()), m);
    }

    /** A stream that fails once its 200 has gone out ends in an error event: recorded as failed, not completed. */
    @Test void aStreamThatFailsMidReplyIsRecordedAsFailed() throws Exception {
        withRules();
        fake.failure = new IllegalStateException("the engine failed part-way");
        var r = sendAs("POST", "/v1/chat/completions", "{\"model\": \"" + CHAT + "\", \"stream\": true, "
                + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}", "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("\"error\""), "an error event: " + r.body());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(200, e.status());
    }

    /** The records still queued as the server stops are given to their plugin before it is stopped. */
    @Test void recordsAreGivenBeforeTheirPluginStops() throws Exception {
        withRules();
        recording = new CountDownLatch(1);
        assertEquals(200, chatAs(CHAT, "alice").statusCode());
        assertEquals(200, chatAs(CHAT, "alice").statusCode());
        Thread closing = Thread.ofVirtual().start(server::close);
        Thread.sleep(1500);
        recording.countDown();
        closing.join();
        server = null;
        assertEquals(2, records.size(), "both given");
        assertEquals(List.of(), recordedAfterStop, "none after its plugin stopped");
    }

    /** With an identifier alone, no rules or records, a video job is still its caller's alone, by the name it gives. */
    @Test void aVideoJobIsItsCallersAloneWithAnIdentifierAlone() throws Exception {
        start(b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules"));
        var r = sendAs("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}", "alice");
        assertEquals(200, r.statusCode(), r.body());
        String id = (String) ((Map<?, ?>) org.fornax4j.Json.parse(r.body())).get("id");
        assertEquals(200, sendAs("GET", "/v1/videos/" + id, null, "alice").statusCode());
        assertEquals(404, sendAs("GET", "/v1/videos/" + id, null, "bob").statusCode());
        assertFalse(sendAs("GET", "/v1/videos", null, "bob").body().contains(id));
    }

    /** {@code model} as the runtime resolves it for a chat, for a decision on it made here ({@link Access#check}). */
    private org.fornax4j.Resolved resolved(String model) {
        return engines.runtime().models().resolve(model, org.fornax4j.api.Capability.CHAT, false);
    }

    // ---- a listing decided at once (BatchAccessPolicy.decideAll) ----

    /** Every action of {@code e}, without its request's id, which differs from one listing to the next. */
    private static List<List<Object>> withoutIds(Event e) {
        return e.actions().stream().map(a -> Arrays.<Object>asList(a.kind(), a.use(), a.model(), a.sha256()))
                .toList();
    }

    /** The models a listing's body lists, in its order. */
    private static List<String> listedIds(String body) {
        var m = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        List<String> out = new ArrayList<>();
        while (m.find()) out.add(m.group(1));
        return out;
    }

    /**
     * A listing asks a policy that decides many actions together once, for the {@code info} of every model it lists,
     * not once per model, and never asks its {@code decide}; each action is recorded as asked.
     */
    @Test void aListingAsksThePolicyOnceForAllItsModels() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, askedAll.size(), "one call: " + askedAll);
        assertTrue(asked.isEmpty(), "decide not called: " + asked);
        List<Action> given = askedAll.getFirst();
        assertTrue(given.size() >= 2, "every model listed, in the one call: " + given);
        assertTrue(given.stream().allMatch(a -> a.kind().equals("info")), given.toString());
        assertEquals(listedIds(r.body()), given.stream().map(Action::model).toList(), "each model it lists, in order");
        assertEquals("alice", askedFor.getFirst().name());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.COMPLETED, e.outcome());
        assertEquals(given, e.actions(), "the record's actions are those asked, in order");
        assertTrue(e.asked().stream().allMatch(b -> b), e.asked().toString());
    }

    /** A decision for each of {@code as}, keyed by its action, as a {@link BatchAccessPolicy} answers. */
    private static Map<Action, Decision> each(List<Action> as, java.util.function.Function<Action, Decision> f) {
        Map<Action, Decision> out = new java.util.LinkedHashMap<>();
        for (Action a : as) out.put(a, f.apply(a));
        return out;
    }

    /**
     * Each decision is taken for the action it is keyed by, not by its place: refusing every other action, in a map
     * built in the reverse order, leaves out exactly those models, and lists the rest in order.
     */
    @Test void aListingTakesEachDecisionForItsAction() throws Exception {
        decideAll = (c, as) -> {
            Map<Action, Decision> out = new java.util.LinkedHashMap<>();
            for (int i = as.size() - 1; i >= 0; i--)
                out.put(as.get(i), i % 2 == 1 ? Decision.refuse("odd") : Decision.allow());
            return out;
        };
        withRules();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        List<Action> given = askedAll.getFirst();
        assertTrue(given.size() >= 2, given.toString());
        List<String> even = new ArrayList<>();
        for (int i = 0; i < given.size(); i += 2) even.add(given.get(i).model());
        assertEquals(even, listedIds(r.body()));
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.COMPLETED, e.outcome(), "left out, as refused: answered in full");
    }

    /**
     * A policy that builds its answer in another order than the actions given (from a hash map, or sorted) has each
     * decision taken for its own action: one model's refusal is never applied to another, which would fail open.
     */
    @Test void decisionsBuiltInAnyOrderAreEachTakenForTheirAction() throws Exception {
        java.util.function.Function<Action, Decision> refuseOther =
                a -> a.model().equals(OTHER) ? Decision.refuse("not that one") : Decision.allow();
        List<BiFunction<Caller, List<Action>, Map<Action, Decision>>> orders = List.of(
                (c, as) -> {
                    Map<Action, Decision> out = new HashMap<>();
                    for (Action a : as.reversed()) out.put(a, refuseOther.apply(a));
                    return out;
                },
                (c, as) -> {   // sorted, the last model first
                    Map<Action, Decision> out = new java.util.TreeMap<>(
                            java.util.Comparator.comparing(Action::model).reversed());
                    for (Action a : as) out.put(a, refuseOther.apply(a));
                    return out;
                });
        decideAll = orders.getFirst();
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT), other = resolved(OTHER);
        for (var order : orders) {
            decideAll = order;
            askedAll.clear();
            Access.Call c = access.call(Caller.of("alice"));
            org.fornax4j.internal.CallScope.run(c.bound(),
                    () -> access.decideAll(List.of(chat, other), org.fornax4j.Gate.Kind.RUN));
            assertEquals(List.of(CHAT, OTHER), askedAll.getFirst().stream().map(Action::model).toList());
            assertNull(decideOn(access, c, chat), "CHAT allowed");
            ApiError refused = decideOn(access, c, other);
            assertNotNull(refused, "OTHER refused");
            assertEquals(403, refused.status);
            assertEquals("not that one", refused.getMessage());
            assertTrue(asked.isEmpty(), "decided together, decide never asked: " + asked);
        }
    }

    /**
     * A policy whose answer isn't keyed by exactly the actions given (one missing, one for an action not given), or
     * that answers null, a null key or value, a value that isn't a decision (made through a raw type), or one action
     * twice, fails the listing closed (503), as a lone call that fails does, and none of its answer is taken: each
     * action is recorded as asked.
     */
    @Test void aListingWhosePolicyAnswersAWrongMapFailsClosed() throws Exception {
        java.util.function.Function<List<Action>, Action> notGiven =
                as -> new Action("info", "chat", "not-given", null, as.getFirst().request());
        List<BiFunction<Caller, List<Action>, Map<Action, Decision>>> wrong = List.of(
                (c, as) -> each(as.subList(1, as.size()), a -> Decision.allow()),   // one missing
                (c, as) -> {   // one for an action not given
                    var out = each(as, a -> Decision.allow());
                    out.put(notGiven.apply(as), Decision.allow());
                    return out;
                },
                (c, as) -> {   // as many as given, one of them not given
                    var out = each(as.subList(1, as.size()), a -> Decision.allow());
                    out.put(notGiven.apply(as), Decision.allow());
                    return out;
                },
                (c, as) -> null,
                (c, as) -> {
                    var out = new HashMap<>(each(as, a -> Decision.allow()));
                    out.put(null, Decision.allow());
                    return out;
                },
                (c, as) -> {
                    var out = new HashMap<>(each(as, a -> Decision.allow()));
                    out.put(as.getLast(), null);
                    return out;
                },
                (c, as) -> rawMap(each(as, a -> Decision.allow()), as.getLast(), "allow"),
                (c, as) -> twice(as));
        decideAll = wrong.getFirst();
        withRules();
        for (var w : wrong) {
            decideAll = w;
            var r = sendAs("GET", "/v1/models", null, "alice");
            assertEquals(503, r.statusCode(), r.body());
            assertFalse(r.body().contains("decision"), "the generic message: " + r.body());
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded");
            assertEquals(Event.Outcome.FAILED, e.outcome());
            assertEquals(503, e.status());
            assertTrue(e.asked().size() >= 2, e.asked().toString());
            assertTrue(e.asked().stream().allMatch(b -> b), "handed to it: " + e.asked());
        }
        for (String said : List.of("weren't keyed by the", "1 missing, 0 for actions not given",
                "0 missing, 1 for actions not given", "1 missing, 1 for actions not given",
                "plugin rules failed deciding: it answered null", "it answered a decision for a null action",
                "it answered null for an action of", "it answered a java.lang.String for a decision",
                "it answered twice for an action"))
            assertTrue(logged.stream().anyMatch(l -> l.contains(said)), said + ": " + logged);
    }

    /** {@code map} with {@code value} for {@code key}, as a plugin's raw type can make it, whatever it holds. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<Action, Decision> rawMap(Map<Action, Decision> map, Action key, Object value) {
        ((Map) map).put(key, value);
        return map;
    }

    /** A map that holds each of {@code as}, the first of them twice, with two decisions, as no real map does. */
    private static Map<Action, Decision> twice(List<Action> as) {
        var entries = new ArrayList<Map.Entry<Action, Decision>>();
        for (Action a : as) entries.add(Map.entry(a, Decision.allow()));
        entries.add(Map.entry(as.getFirst(), Decision.refuse("again")));
        return new java.util.AbstractMap<>() {
            @Override public Set<Map.Entry<Action, Decision>> entrySet() {
                return new java.util.AbstractSet<>() {
                    @Override public java.util.Iterator<Map.Entry<Action, Decision>> iterator() {
                        return entries.iterator();
                    }

                    @Override public int size() { return entries.size(); }
                };
            }
        };
    }

    /**
     * The map a policy answers is the plugin's code too: one that throws as it is read fails the listing closed (503),
     * logged as the policy's failure, read on the policy's thread within its time limit rather than on the request's.
     */
    @Test void aListingWhosePolicyAnswersAMapThatThrowsFailsClosed() throws Exception {
        decideAll = (c, as) -> new java.util.AbstractMap<>() {
            @Override public Set<Map.Entry<Action, Decision>> entrySet() {
                throw new IllegalStateException("unreadable");
            }
        };
        withRules();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(503, r.statusCode(), r.body());
        assertTrue(logged.stream().anyMatch(l -> l.contains("plugin rules failed deciding") && l.contains("unreadable")),
                logged.toString());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
    }

    /** A policy that throws deciding a listing together fails it closed (503), as one throwing alone does. */
    @Test void aListingWhosePolicyThrowsTogetherFailsClosed() throws Exception {
        decideAll = (c, as) -> { throw new IllegalStateException("down"); };
        withRules();
        assertEquals(503, sendAs("GET", "/v1/models", null, "alice").statusCode());
        assertEquals(1, askedAll.size(), "asked once, not again model by model: " + askedAll);
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
    }

    /**
     * A listing's one call has one time limit: past it, the call is interrupted, the listing is a 503, and each action
     * is recorded as asked, as a lone call that is late is.
     */
    @Test void aListingWhosePolicyIsLateFailsClosed() throws Exception {
        var interrupted = new CountDownLatch(1);
        decideAll = (c, as) -> {
            try { new CountDownLatch(1).await(Access.TIMEOUT.toSeconds() * 3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { interrupted.countDown(); }
            return each(as, a -> Decision.allow());   // late: ignored
        };
        withRules();
        long t0 = System.nanoTime();
        var r = sendAs("GET", "/v1/models", null, "alice");
        long took = System.nanoTime() - t0;
        assertEquals(503, r.statusCode(), r.body());
        assertTrue(took < Access.TIMEOUT.toNanos() * 2, "one time limit, not one per model: " + took / 1_000_000 + " ms");
        assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the policy's thread was interrupted");
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(503, e.status());
        assertTrue(e.asked().size() >= 2 && e.asked().stream().allMatch(b -> b), "handed to it, though late: " + e.asked());
    }

    /**
     * A policy that isn't a {@link BatchAccessPolicy} decides a listing as before, model by model through its
     * {@code decide}; and one that is is recorded with the very same actions, in the same order, each asked.
     */
    @Test void aListingDecidedTogetherIsRecordedAsOneDecidedAlone() throws Exception {
        withRules();
        var before = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, before.statusCode(), before.body());
        Event alone = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(alone, "recorded");
        assertEquals(alone.actions(), asked, "decide asked of each, in the record's order");
        assertTrue(askedAll.isEmpty());
        server.close();

        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        var after = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, after.statusCode(), after.body());
        Event together = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(together, "recorded");
        assertEquals(1, askedAll.size());
        assertEquals(withoutIds(alone), withoutIds(together));
        assertEquals(alone.asked(), together.asked());
        assertEquals(listedIds(before.body()), listedIds(after.body()));
    }

    /**
     * A model the allowed-models file refuses isn't handed to the policy deciding a listing together: its action is
     * recorded unasked, as when decided alone, and the rest asked in one call.
     */
    @Test void aListingDecidedTogetherHandsThePolicyOnlyWhatTheFileLets() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        start(b -> b.allowedModels(allowed(CHAT + "\n" + OTHER + "\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        assertEquals(200, sendAs("GET", "/v1/models", null, "alice").statusCode());
        assertEquals(1, askedAll.size());
        assertEquals(Set.of(CHAT, OTHER), askedAll.getFirst().stream().map(Action::model).collect(
                Collectors.toSet()));
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        Map<String, Boolean> byModel = new HashMap<>();
        for (int i = 0; i < e.actions().size(); i++) byModel.put(e.actions().get(i).model(), e.asked(i));
        assertEquals(true, byModel.get(CHAT), byModel.toString());
        assertEquals(false, byModel.get(VIDEO), "refused by the file, never asked: " + byModel);
    }

    /**
     * With an allowed-models file that refuses some of a listing's models, its record decided together holds what it
     * would decided alone, each asked or not as then, but in the order decided: those handed in the one call first, in
     * its order, then those the file refused, as the listing reaches them.
     */
    @Test void aListingDecidedTogetherRecordsTheCallsActionsFirst() throws Exception {
        List<Event> events = new ArrayList<>();
        for (boolean together : List.of(false, true)) {
            decideAll = together ? (c, as) -> each(as, a -> Decision.allow()) : null;
            start(b -> b.allowedModels(allowed(VIDEO + "\n"))
                    .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                    .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
            assertEquals(200, sendAs("GET", "/v1/models", null, "alice").statusCode());
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded");
            events.add(e);
            if (!together) server.close();
        }
        Event alone = events.get(0), together = events.get(1);
        Map<List<Object>, Boolean> asAlone = new HashMap<>(), asTogether = new HashMap<>();
        for (int i = 0; i < alone.actions().size(); i++) asAlone.put(withoutIds(alone).get(i), alone.asked(i));
        for (int i = 0; i < together.actions().size(); i++)
            asTogether.put(withoutIds(together).get(i), together.asked(i));
        assertEquals(alone.actions().size(), together.actions().size());
        assertEquals(asAlone, asTogether, "the same actions, each asked as alone");
        assertNotEquals(VIDEO, alone.actions().getFirst().model(), "a model the file refuses is listed before it");
        assertEquals(askedAll.getFirst(), together.actions().subList(0, askedAll.getFirst().size()), "the call's first");
        assertTrue(together.asked().subList(askedAll.getFirst().size(), together.asked().size()).stream()
                .noneMatch(b -> b), "then the file's, unasked: " + together.asked());
    }

    /**
     * A listing whose every model the allowed-models file refuses hands the policy nothing: it is never asked
     * {@code decideAll} with no actions, as its contract promises, and the listing is answered, empty.
     */
    @Test void aListingTheFileRefusesWhollyNeverAsksThePolicy() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        start(b -> b.allowedModels(allowed("# none yet\n\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(), listedIds(r.body()));
        assertTrue(askedAll.isEmpty(), "never asked with nothing to decide: " + askedAll);
        assertTrue(asked.isEmpty(), asked.toString());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertFalse(e.asked().isEmpty(), "each model's info decided, by the file");
        assertTrue(e.asked().stream().noneMatch(b -> b), "none handed to the policy: " + e.asked());
    }

    /**
     * Deciding together for a call that has ended asks nothing and keeps each as "the request has ended" (503), as a
     * lone decision does; those decided already for a call are not asked again; and with no call bound, nothing.
     */
    @Test void decidingTogetherAsksOnlyWhatACallHasYetToDecide() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT), other = resolved(OTHER);
        access.decideAll(List.of(chat), org.fornax4j.Gate.Kind.RUN);   // no call bound
        assertTrue(askedAll.isEmpty(), askedAll.toString());

        Access.Call c = access.call(Caller.of("alice"));
        assertNull(decideOn(access, c, chat), "decided alone first");
        org.fornax4j.internal.CallScope.run(c.bound(),
                () -> access.decideAll(List.of(chat, other, other), org.fornax4j.Gate.Kind.RUN));
        assertEquals(1, askedAll.size());
        assertEquals(List.of(OTHER), askedAll.getFirst().stream().map(Action::model).toList(), "each once, the rest");
        assertNull(decideOn(access, c, other), "kept as decided");
        assertEquals(1, askedAll.size());
        assertEquals(2, c.actions.size());

        Access.Call ended = access.call(Caller.of("alice"));
        access.record(ended, Event.Outcome.CANCELLED, 499);
        org.fornax4j.internal.CallScope.run(ended.bound(),
                () -> access.decideAll(List.of(chat), org.fornax4j.Gate.Kind.RUN));
        assertEquals(1, askedAll.size(), "not asked");
        ApiError e = decideOn(access, ended, chat);
        assertNotNull(e);
        assertEquals(503, e.status);
        assertEquals("the request has ended", e.getMessage());
        assertTrue(ended.actions.isEmpty());
    }

    /**
     * Decided together, a set's optional group whose set hasn't passed the allowed-models file yet is left out of the
     * batch and decided alone as the listing reaches it, as it would be with no batch: refused by the file (a 403)
     * where its set was refused or failed, asked of {@code decide} alone once its set is let through; and handed in
     * with the batch once its set has passed.
     */
    @Test void decidingTogetherLeavesASetsGroupToBeDecidedAloneAfterItsSet() throws Exception {
        String image = imageSetWithItsUpsampler();
        decideAll = (c, as) -> each(as, a -> a.model().equals(image) ? Decision.refuse("no images")
                : Decision.allow());
        start(b -> b.allowedModels(allowed(image + "\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        Access access = server.access();
        org.fornax4j.Resolved set = engines.runtime().models().resolve(image, org.fornax4j.api.Capability.IMAGE, false);
        Access.Call probe = access.call(Caller.of("alice"));
        org.fornax4j.Resolved group = org.fornax4j.internal.CallScope.call(probe.bound(),
                () -> assertThrows(org.fornax4j.GateRefusedException.class,
                        () -> engines.runtime().groupForCall(image, ModelCatalog.UPSAMPLER, Map.of()))).model();
        assertNotNull(group, "the group, as the runtime resolves it");
        List<org.fornax4j.Resolved> both = List.of(set, group);

        Access.Call refused = access.call(Caller.of("alice"));
        org.fornax4j.internal.CallScope.run(refused.bound(), () -> access.decideAll(both, org.fornax4j.Gate.Kind.RUN));
        assertEquals(List.of(set.id()), askedAll.getFirst().stream().map(Action::model).toList(),
                "the group, not through the file yet, left out");
        assertEquals(403, decideOn(access, refused, set).status);
        assertEquals(403, decideOn(access, refused, group).status, "its set refused: the file's, as decided alone");

        decideAll = (c, as) -> { throw new IllegalStateException("down"); };
        Access.Call failed = access.call(Caller.of("alice"));
        org.fornax4j.internal.CallScope.run(failed.bound(), () -> access.decideAll(both, org.fornax4j.Gate.Kind.RUN));
        assertEquals(503, decideOn(access, failed, set).status);
        assertEquals(403, decideOn(access, failed, group).status, "its set not let through: the file's, as alone");
        assertTrue(asked.isEmpty(), "decide never asked: " + asked);

        decideAll = (c, as) -> each(as, a -> Decision.allow());
        askedAll.clear();
        Access.Call c = access.call(Caller.of("alice"));
        org.fornax4j.internal.CallScope.run(c.bound(), () -> access.decideAll(both, org.fornax4j.Gate.Kind.RUN));
        assertEquals(List.of(set.id()), askedAll.getFirst().stream().map(Action::model).toList());
        assertNull(decideOn(access, c, set));
        assertTrue(asked.isEmpty(), asked.toString());
        assertNull(decideOn(access, c, group), "let through after its set, as decided alone");
        assertEquals(List.of(group.id()), asked.stream().map(Action::model).toList(), "asked of decide alone");

        askedAll.clear();
        asked.clear();
        Access.Call after = access.call(Caller.of("alice"));
        org.fornax4j.internal.CallScope.run(after.bound(), () -> access.decideAll(both, org.fornax4j.Gate.Kind.RUN));
        assertEquals(List.of(set.id(), group.id()), askedAll.getFirst().stream().map(Action::model).toList(),
                "its set through the file now: both handed in, in one call");
        assertNull(decideOn(access, after, set));
        assertNull(decideOn(access, after, group));
        assertTrue(asked.isEmpty(), "decide never asked: " + asked);
    }

    /** A hand-over for many is made final with each of them: begun, they are all begun; given up on, none is. */
    @Test void aHandOverForManySettlesEach() {
        var settled = new AtomicInteger();
        var a = new Access.HandOver(settled::incrementAndGet);
        var b = new Access.HandOver(settled::incrementAndGet);
        var all = Access.HandOver.of(List.of(a, b));
        assertTrue(all.begin());
        assertTrue(a.began() && b.began());
        assertEquals(2, settled.get(), "each settled once");
        assertFalse(a.giveUp(), "final");
        var c = new Access.HandOver();
        var none = Access.HandOver.of(List.of(c));
        assertTrue(none.giveUp());
        assertFalse(c.began());
        assertFalse(c.begin(), "given up on: final");
    }

    /**
     * Given up on once it has begun, as a listing gives up on its call past the time limit just as the policy's thread
     * begins it, a hand-over for many leaves each it holds begun: each was handed to the policy, so recorded asked.
     */
    @Test void aHandOverForManyBegunStaysBegunGivenUp() {
        var settled = new AtomicInteger();
        var a = new Access.HandOver(settled::incrementAndGet);
        var b = new Access.HandOver(settled::incrementAndGet);
        var all = Access.HandOver.of(List.of(a, b));
        assertTrue(all.begin());
        assertFalse(all.giveUp(), "begun: final");
        assertTrue(a.began() && b.began(), "each still begun");
        assertEquals(2, settled.get(), "each settled once");
    }

    /**
     * A listing whose one call is refused a place ({@value Access#MAX_IN_FLIGHT} calls still running) never makes it,
     * and each action it would have handed over is still made final, unasked: the listing is a 503 and recorded, its
     * end not left waiting on any of them.
     */
    @Test void aListingRefusedAPlaceSettlesEachItWouldHaveHanded() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        var hold = new AtomicBoolean(true);
        decide = (c, a) -> {
            while (hold.get()) {   // deaf to its interrupt: keeps its place
                Thread.interrupted();
                LockSupport.parkNanos(10_000_000);
            }
            return Decision.allow();
        };
        try {
            List<Thread> late = new ArrayList<>();
            for (int i = 0; i < Access.MAX_IN_FLIGHT; i++)
                late.add(Thread.ofVirtual().start(() -> {
                    try { chatAs(CHAT, "alice"); } catch (Exception x) { throw new IllegalStateException(x); }
                }));
            for (Thread t : late) t.join();
            for (int i = 0; i < Access.MAX_IN_FLIGHT; i++) assertNotNull(records.poll(10, TimeUnit.SECONDS), "recorded");
            var r = sendAs("GET", "/v1/models", null, "bob");
            assertEquals(503, r.statusCode(), r.body());
            assertTrue(askedAll.isEmpty(), "never called: " + askedAll);
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded, its end not waiting");
            assertEquals("bob", e.caller().name());
            assertTrue(e.asked().size() >= 2, e.actions().toString());
            assertTrue(e.asked().stream().noneMatch(b -> b), "not handed to it: " + e.asked());
        } finally { hold.set(false); }
    }

    /**
     * A plain {@link AccessPolicy}, a lambda, is asked about a listing model by model, one {@code decide} for each, each
     * its own call on a thread of its own, with its own time limit: never in one call for them all, which would hold a
     * policy that takes a while over each to one time limit for the lot.
     */
    @Test void aListingAsksALambdaPolicyOneCallPerModel() throws Exception {
        aListingAsksOneCallPerModel();
    }

    /**
     * So is a {@link java.lang.reflect.Proxy} of {@link AccessPolicy} (a mock's, say): it isn't a
     * {@link BatchAccessPolicy}, whatever methods it answers, so the server never asks it {@code decideAll}.
     */
    @Test void aListingAsksAProxyPolicyOneCallPerModel() throws Exception {
        plainPolicy = p -> (AccessPolicy) java.lang.reflect.Proxy.newProxyInstance(AccessPolicy.class.getClassLoader(),
                new Class<?>[] {AccessPolicy.class}, (proxy, m, args) -> {
                    try { return m.invoke(p, args); }
                    catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                });
        aListingAsksOneCallPerModel();
    }

    private void aListingAsksOneCallPerModel() throws Exception {
        List<Thread> on = new CopyOnWriteArrayList<>();
        decide = (c, a) -> {
            on.add(Thread.currentThread());
            return Decision.allow();
        };
        withRules();
        assertFalse(server.access().decidesTogether());
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(asked.size() >= 2, asked.toString());
        assertEquals(listedIds(r.body()), asked.stream().map(Action::model).toList(), "one decide per model, in order");
        assertEquals(asked.size(), Set.copyOf(on).size(), "each decide its own call: " + on);
    }

    /** A {@link BatchAccessPolicy} decides together; any other policy doesn't. */
    @Test void onlyABatchAccessPolicyDecidesTogether() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        assertTrue(server.access().decidesTogether());
    }

    /**
     * A model the listing's gathering pass didn't find (one downloaded as the policy decides the rest) is decided on
     * alone as the listing reaches it, through {@code decide}: listed, never left undecided.
     */
    @Test void aModelTheGatheringMissedIsDecidedAlone() throws Exception {
        List<Path> files = ModelCatalog.require(OTHER).parts().stream()
                .map(p -> dir.resolve("models").resolve(p.primary().file())).toList();
        for (Path f : files) Files.delete(f);
        decideAll = (c, as) -> {
            if (askedAll.size() == 1)   // between the gathering pass and the listing: it is on disk now
                for (Path f : files)
                    try { Files.write(f, ProviderEnginesTest.header(1024)); }
                    catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            return each(as, a -> Decision.allow());
        };
        withRules();
        var r = sendAs("GET", "/v1/models", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, askedAll.size(), askedAll.toString());
        assertFalse(askedAll.getFirst().stream().anyMatch(a -> a.model().equals(OTHER)), "not gathered: " + askedAll);
        assertEquals(List.of(OTHER), asked.stream().map(Action::model).toList(), "decided alone: " + asked);
        assertEquals("info", asked.getFirst().kind());
        assertTrue(listedIds(r.body()).contains(OTHER), r.body());
    }

    /**
     * What answers through the listing is decided through the one call too: {@code GET /v1/models/{id}} (a 404 for a
     * model refused, a 200 for one let through), and a download's answer and its cancel's, whose own action alone is
     * asked of {@code decide}.
     */
    @Test void whatAnswersThroughTheListingIsDecidedTogether() throws Exception {
        decideAll = (c, as) -> each(as, a -> a.model().equals(OTHER) ? Decision.refuse("not that one")
                : Decision.allow());
        withRules();
        assertEquals(200, sendAs("GET", "/v1/models/" + CHAT, null, "alice").statusCode());
        assertEquals(404, sendAs("GET", "/v1/models/" + OTHER, null, "alice").statusCode());
        assertEquals(2, askedAll.size(), askedAll.toString());
        assertTrue(asked.isEmpty(), "decide not called: " + asked);
        var d = sendAs("POST", "/v1/models/" + CHAT + "/download", null, "alice");
        assertEquals(200, d.statusCode(), d.body());
        assertEquals(3, askedAll.size(), askedAll.toString());
        var x = sendAs("DELETE", "/v1/models/" + CHAT + "/download", null, "alice");
        assertEquals(200, x.statusCode(), x.body());
        assertEquals(4, askedAll.size(), askedAll.toString());
        assertFalse(asked.isEmpty(), "the download and its cancel decided alone");
        assertTrue(asked.stream().noneMatch(a -> a.kind().equals("info")), "no info decided alone: " + asked);
    }

    /**
     * The request's thread interrupted while it waits on the one call fails each action closed, the 503 a lone call's
     * interrupt gives, and keeps its interrupt.
     */
    @Test void anInterruptDuringTheOneCallFailsClosed() throws Exception {
        var started = new CountDownLatch(1);
        decideAll = (c, as) -> {
            started.countDown();
            try { new CountDownLatch(1).await(30, TimeUnit.SECONDS); }
            catch (InterruptedException e) { /* cancelled: answers late, ignored */ }
            return each(as, a -> Decision.allow());
        };
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT);
        Access.Call c = access.call(Caller.of("alice"));
        var interrupted = new AtomicBoolean();
        var outcome = new AtomicReference<ApiError>();
        Thread t = Thread.ofVirtual().start(() -> org.fornax4j.internal.CallScope.run(c.bound(), () -> {
            access.decideAll(List.of(chat), org.fornax4j.Gate.Kind.RUN);
            interrupted.set(Thread.interrupted());
            outcome.set(decideOn(access, c, chat));
        }));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the call made");
        t.interrupt();
        t.join(Duration.ofSeconds(10));
        assertTrue(interrupted.get(), "its interrupt kept");
        assertNotNull(outcome.get(), "failed closed");
        assertEquals(503, outcome.get().status);
        assertEquals("the server couldn't decide on the request just now", outcome.get().getMessage());
        assertEquals(1, askedAll.size(), "not asked again: " + askedAll);
        assertTrue(asked.isEmpty(), asked.toString());
    }

    /**
     * Two threads of one call asking about the same action at once, a listing's batch and a lone decide, claim it once:
     * the lone one, arriving while the batch's call is under way, waits for its answer. The policy is asked once, the
     * action entered once, and both threads are answered alike.
     */
    @Test void aBatchAndALoneDecideRacingInOneCallAskThePolicyOnce() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        decideAll = (c, as) -> {
            inCall.countDown();
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return each(as, a -> Decision.refuse("not now"));
        };
        decide = (c, a) -> Decision.refuse("asked alone");
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT);
        Access.Call c = access.call(Caller.of("alice"));
        var batchAnswer = new AtomicReference<ApiError>();
        var loneAnswer = new AtomicReference<ApiError>();
        Thread batch = Thread.ofPlatform().start(() -> org.fornax4j.internal.CallScope.run(c.bound(), () -> {
            access.decideAll(List.of(chat), org.fornax4j.Gate.Kind.RUN);
            batchAnswer.set(decideOn(access, c, chat));
        }));
        Thread lone = null;
        try {
            assertTrue(inCall.await(10, TimeUnit.SECONDS), "the batch's call made");
            lone = Thread.ofPlatform().start(() -> loneAnswer.set(decideOn(access, c, chat)));
            awaitParkedOrDone(lone);
        } finally { release.countDown(); }
        batch.join(Duration.ofSeconds(10));
        lone.join(Duration.ofSeconds(10));
        assertEquals(Map.of(), handed.moreThanOnce(), "the policy asked once");
        assertEquals(1, askedAll.size(), askedAll.toString());
        assertTrue(asked.isEmpty(), "not asked again alone: " + asked);
        assertEquals(1, c.actions.size(), "entered once");
        for (var answer : List.of(batchAnswer, loneAnswer)) {
            assertNotNull(answer.get(), "refused");
            assertEquals(403, answer.get().status);
            assertEquals("not now", answer.get().getMessage());
        }
    }

    /**
     * So do two lone decides of one call on the same action at once: the second waits for the first's answer, the
     * policy asked once and the action entered once.
     */
    @Test void twoLoneDecidesRacingInOneCallAskThePolicyOnce() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        decide = (c, a) -> {
            if (calls.incrementAndGet() == 1) {
                inCall.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Decision.refuse("not now");
            }
            return Decision.refuse("asked again");
        };
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT);
        Access.Call c = access.call(Caller.of("alice"));
        var first = new AtomicReference<ApiError>();
        var second = new AtomicReference<ApiError>();
        Thread one = Thread.ofPlatform().start(() -> first.set(decideOn(access, c, chat)));
        Thread two = null;
        try {
            assertTrue(inCall.await(10, TimeUnit.SECONDS), "the first's call made");
            two = Thread.ofPlatform().start(() -> second.set(decideOn(access, c, chat)));
            awaitParkedOrDone(two);
        } finally { release.countDown(); }
        one.join(Duration.ofSeconds(10));
        two.join(Duration.ofSeconds(10));
        assertEquals(1, calls.get(), "the policy asked once");
        assertEquals(Map.of(), handed.moreThanOnce());
        assertEquals(1, c.actions.size(), "entered once");
        for (var answer : List.of(first, second)) {
            assertNotNull(answer.get(), "refused");
            assertEquals(403, answer.get().status);
            assertEquals("not now", answer.get().getMessage());
        }
    }

    /**
     * A listing's batch claims none of its actions until it has built them all, as building one may hash its model's
     * files, seconds for a large one: a lone decide of its first model meanwhile, on another thread of the call, isn't
     * left waiting on a claim for the time limit, a 503, but claims the action itself and asks the policy about it
     * once; the batch then leaves it to that decide, and asks about the rest.
     */
    @Test void aBatchClaimsNothingUntilItHasBuiltEveryAction() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        decide = (c, a) -> Decision.refuse("asked alone");
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT), other = resolved(OTHER);
        var hashing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        access.hashing = m -> {
            if (m.id().equals(OTHER)) {   // the batch's second model: its hashing held
                hashing.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        Access.Call c = access.call(Caller.of("alice"));
        var loneAnswer = new AtomicReference<ApiError>();
        Thread batch = Thread.ofPlatform().start(() -> org.fornax4j.internal.CallScope.run(c.bound(),
                () -> access.decideAll(List.of(chat, other), org.fornax4j.Gate.Kind.RUN)));
        try {
            assertTrue(hashing.await(10, TimeUnit.SECONDS), "the batch hashing its second model");
            Thread lone = Thread.ofPlatform().start(() -> loneAnswer.set(decideOn(access, c, chat)));
            lone.join(Duration.ofSeconds(10));
            assertFalse(lone.isAlive(), "answered while the batch hashes: " + Arrays.toString(lone.getStackTrace()));
            assertTrue(batch.isAlive(), "the batch still hashing");
        } finally { release.countDown(); }
        batch.join(Duration.ofSeconds(10));
        assertNotNull(loneAnswer.get(), "refused");
        assertEquals(403, loneAnswer.get().status, loneAnswer.get().getMessage());
        assertEquals("asked alone", loneAnswer.get().getMessage());
        assertEquals(List.of(CHAT), asked.stream().map(Action::model).toList(), "asked alone once: " + asked);
        assertEquals(List.of(List.of(OTHER)), askedAll.stream().map(as -> as.stream().map(Action::model).toList())
                .toList(), "the rest together: " + askedAll);
        assertEquals(Map.of(), handed.moreThanOnce(), "the policy asked once about each");
        assertEquals(2, c.actions.size(), "each entered once");
    }

    /**
     * A decide waiting on another's answer for the same action waits within the time limit, then fails closed, the
     * generic 503; interrupted, at once, its interrupt kept. Neither is the action's answer, which is the other's.
     */
    @Test void aDecideWaitingOnAnothersAnswerFailsClosedPastTheLimit() {
        var never = new java.util.concurrent.CompletableFuture<RuntimeException>();
        long t0 = System.nanoTime();
        RuntimeException late = Access.awaited(never);
        long took = System.nanoTime() - t0;
        assertTrue(took >= Access.TIMEOUT.toNanos(), "waited the limit: " + took / 1_000_000 + " ms");
        assertTrue(took < Access.TIMEOUT.toNanos() * 2, "and no longer: " + took / 1_000_000 + " ms");
        Thread.currentThread().interrupt();
        RuntimeException interrupted = Access.awaited(never);
        assertTrue(Thread.interrupted(), "its interrupt kept");
        for (RuntimeException e : List.of(late, interrupted)) {
            ApiError a = assertInstanceOf(ApiError.class, e);
            assertEquals(503, a.status);
            assertEquals("the server couldn't decide on the request just now", a.getMessage());
        }
        assertFalse(never.isDone(), "not kept as the answer");
    }

    /**
     * A lone decide waiting on a batch's claim for the same action is answered as the batch's call fails: the generic
     * 503, as the batch's own decide is, the policy not asked again alone.
     */
    @Test void aLoneDecideWaitingOnABatchThatFailsIsA503() throws Exception {
        assertALoneDecideWaitingOnTheBatchIsA503(false);
    }

    /** So is one waiting on a batch whose call is late, cut off at its time limit. */
    @Test void aLoneDecideWaitingOnABatchThatIsLateIsA503() throws Exception {
        assertALoneDecideWaitingOnTheBatchIsA503(true);
    }

    /**
     * A batch's call held until a lone decide of its action waits on its claim, then failing: throwing once released,
     * or, {@code late}, never released, so cut off at its time limit.
     */
    private void assertALoneDecideWaitingOnTheBatchIsA503(boolean late) throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cutOff = new CountDownLatch(1);
        decideAll = (c, as) -> {
            inCall.countDown();
            try {
                if (!release.await(Access.TIMEOUT.toSeconds() * 3, TimeUnit.SECONDS)) fail("never cut off");
            } catch (InterruptedException e) {
                cutOff.countDown();
                return each(as, a -> Decision.allow());   // late: ignored
            }
            throw new IllegalStateException("down");
        };
        decide = (c, a) -> Decision.allow();
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved chat = resolved(CHAT);
        Access.Call c = access.call(Caller.of("alice"));
        var batchAnswer = new AtomicReference<ApiError>();
        var loneAnswer = new AtomicReference<ApiError>();
        Thread batch = Thread.ofPlatform().start(() -> org.fornax4j.internal.CallScope.run(c.bound(), () -> {
            access.decideAll(List.of(chat), org.fornax4j.Gate.Kind.RUN);
            batchAnswer.set(decideOn(access, c, chat));
        }));
        Thread lone;
        try {
            assertTrue(inCall.await(10, TimeUnit.SECONDS), "the batch's call made");
            lone = Thread.ofPlatform().start(() -> loneAnswer.set(decideOn(access, c, chat)));
            awaitParkedOrDone(lone);
        } finally { if (!late) release.countDown(); }
        batch.join(Duration.ofSeconds(10));
        lone.join(Duration.ofSeconds(10));
        assertFalse(batch.isAlive() || lone.isAlive(), "both answered");
        if (late) assertTrue(cutOff.await(10, TimeUnit.SECONDS), "the late call cut off");
        for (var answer : List.of(batchAnswer, loneAnswer)) {
            assertNotNull(answer.get(), "failed closed");
            assertEquals(503, answer.get().status, answer.get().getMessage());
            assertEquals("the server couldn't decide on the request just now", answer.get().getMessage());
        }
        assertEquals(1, askedAll.size(), askedAll.toString());
        assertTrue(asked.isEmpty(), "not asked again alone: " + asked);
        assertEquals(1, c.actions.size(), "entered once");
    }

    /**
     * Until {@code t} has ended, or waits on another decide's answer for the same action: so that it overlaps the call
     * it races, rather than starting after it.
     */
    private static void awaitParkedOrDone(Thread t) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < until) {
            Thread.State state = t.getState();
            if (state == Thread.State.TERMINATED) return;
            if (state != Thread.State.RUNNABLE && Arrays.stream(t.getStackTrace()).anyMatch(f ->
                    f.getClassName().equals(java.util.concurrent.CompletableFuture.class.getName())))
                return;
            Thread.onSpinWait();
        }
        fail("neither waiting nor done: " + t.getState() + " " + Arrays.toString(t.getStackTrace()));
    }

    /**
     * A gathering pass that throws leaves its thread gathering for no one: those it reached are given, and a listing
     * after on the same thread is gathered and decided together, not left gathering for the one that failed.
     */
    @Test void aGatheringPassThatThrowsLeavesItsThreadClear() throws Exception {
        decideAll = (c, as) -> each(as, a -> Decision.allow());
        withRules();
        Access.Call c = server.access().call(Caller.of("alice"));
        List<Engines.Listed> listed = org.fornax4j.internal.CallScope.call(c.bound(), () -> {
            var reached = engines.gathered(() -> {
                engines.models();   // gathering: each model's info gathered, none decided
                throw new IllegalStateException("broken");
            });
            assertFalse(reached.isEmpty(), "those it reached");
            assertTrue(askedAll.isEmpty(), askedAll.toString());
            return engines.models();
        });
        assertEquals(1, askedAll.size(), "the listing after decided together: " + askedAll);
        assertFalse(listed.isEmpty(), "and listed");
    }

    /** {@link Access#check} of a run on {@code model} for {@code c}, bound here: null if allowed, else what it threw. */
    private ApiError decideOn(Access access, Access.Call c, org.fornax4j.Resolved model) {
        return org.fornax4j.internal.CallScope.call(c.bound(), () -> {
            try {
                access.check(model, org.fornax4j.Gate.Kind.RUN);
                return null;
            } catch (ApiError e) { return e; }
        });
    }

    /**
     * Once a call's record is made, a decision on it (work left running for a client that went) is a 503, "the request
     * has ended", and the policy isn't asked: it would keep a decision no record names.
     */
    @Test void aDecisionAfterItsCallsRecordIsRefusedUnasked() throws Exception {
        withRules();
        Access access = server.access();
        Access.Call c = access.call(Caller.of("alice"));
        access.record(c, Event.Outcome.CANCELLED, 499);
        ApiError e = decideOn(access, c, resolved(CHAT));
        assertNotNull(e, "refused");
        assertEquals(503, e.status);
        assertEquals("the request has ended", e.getMessage());
        assertTrue(asked.isEmpty(), "the policy wasn't asked: " + asked);
        assertTrue(c.actions.isEmpty(), "nothing added after its record: " + c.actions.size());
        Event r = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(r, "recorded");
        assertEquals(List.of(), r.actions());
    }

    /**
     * A model the allowed-models file refuses is refused each time it is asked for in a call, entered in what the call
     * decided on once, unasked; once the call's record is made, it is a 503, "the request has ended", every time.
     */
    @Test void aModelNotListedIsEnteredOnceAndAfterItsCallsRecordIsA503() throws Exception {
        start(b -> b.allowedModels(allowed(OTHER + "\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        Access access = server.access();
        Access.Call c = access.call(Caller.of("alice"));
        for (int i = 0; i < 2; i++) assertEquals(403, decideOn(access, c, resolved(CHAT)).status, "not listed: " + i);
        assertEquals(1, c.actions.size(), "entered once");
        assertTrue(asked.isEmpty(), "the policy wasn't asked: " + asked);
        Access.Call ended = access.call(Caller.of("alice"));
        access.record(ended, Event.Outcome.CANCELLED, 499);
        for (int i = 0; i < 2; i++) {
            ApiError e = decideOn(access, ended, resolved(CHAT));
            assertEquals(503, e.status, "after its record: " + i);
            assertEquals("the request has ended", e.getMessage());
        }
        assertTrue(ended.actions.isEmpty(), "nothing added after its record: " + ended.actions.size());
    }

    /**
     * A decision raced against its call's record, many times over on fresh calls: each is either in the record, marked
     * asked if and only if the policy was asked of it, or refused with a 503 and the policy not asked. Never asked and
     * missing from the record.
     *
     * <p>One decider thread runs every round, and both threads meet before they spin, so the spins alone decide the
     * order: a thread's start-up, slower than the spin on macOS (#1154), never gives the record every round. They meet
     * spinning ({@link #meet}), not parked at a barrier, as the one woken from a park would start late and lose. A
     * decision's path is longer than a record's, on macOS by more than the whole spin range, so the record side also
     * spins a lead that each round moves toward the even race: longer after a refusal, shorter after a decision in.
     */
    @Test void aDecisionRacedAgainstItsRecordIsInItOrNeverAsked() throws Exception {
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved model = resolved(CHAT);
        int n = 3_000, inRecord = 0, refused = 0;
        Map<String, ApiError> outcomes = new HashMap<>();
        List<Access.Call> calls = new ArrayList<>();
        var random = new java.util.Random(1137);
        int lead = 0;
        var arrived = new AtomicInteger();
        var done = new java.util.concurrent.CyclicBarrier(2);
        // Set before meeting and read after done, so the meeting and the barrier order them between the threads.
        Access.Call[] round = {null};
        int[] spinDecide = {0};
        ApiError[] decided = {null};
        Thread decider = Thread.ofPlatform().daemon().start(() -> {
            try {
                for (int i = 0; i < n; i++) {
                    meet(arrived, i);
                    for (int s = 0; s < spinDecide[0]; s++) Thread.onSpinWait();
                    decided[0] = decideOn(access, round[0], model);
                    done.await();
                }
            } catch (InterruptedException | java.util.concurrent.BrokenBarrierException
                     | java.util.concurrent.TimeoutException x) {
                // the test thread gave up on a round, or ended
            }
        });
        try {
            for (int i = 0; i < n; i++) {
                Access.Call c = access.call(Caller.of("alice"));
                calls.add(c);
                round[0] = c;
                spinDecide[0] = random.nextInt(2_000);
                int spinRecord = lead + random.nextInt(2_000);
                meet(arrived, i);
                for (int s = 0; s < spinRecord; s++) Thread.onSpinWait();
                access.record(c, Event.Outcome.COMPLETED, 200);
                done.await(10, TimeUnit.SECONDS);
                outcomes.put(c.id, decided[0]);
                lead = decided[0] == null ? Math.max(0, lead - 50) : lead + 50;
            }
        } finally {
            decider.interrupt();
            decider.join();   // gone before the next test, on a failure too: a meet gives up within 10 s
        }
        Map<String, Event> byRequest = new HashMap<>();
        for (int i = 0; i < n; i++) {
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded: " + i);
            assertNull(byRequest.put(e.request(), e), "recorded once: " + e.request());
        }
        java.util.Set<String> entered = new java.util.HashSet<>();
        for (Action a : asked) entered.add(a.request());
        for (Access.Call c : calls) {
            Event e = byRequest.get(c.id);
            assertNotNull(e, "its record");
            ApiError out = outcomes.get(c.id);
            if (e.actions().isEmpty()) {
                refused++;
                assertNotNull(out, "missing from its record, so refused");
                assertEquals(503, out.status);
                assertEquals("the request has ended", out.getMessage());
                assertFalse(entered.contains(c.id), "refused, never asked: " + c.id);
            } else {
                inRecord++;
                assertEquals(1, e.actions().size(), e.actions().toString());
                assertEquals(entered.contains(c.id), e.asked(0), "marked as the policy was asked: " + c.id);
                assertTrue(e.asked(0), "allowed by it, so asked: " + c.id);
                assertNull(out, "allowed: " + out);
            }
        }
        System.out.printf("[race] %d in the record, %d refused, the record's lead at the end %d spins%n", inRecord,
                refused, lead);
        assertTrue(inRecord > 0 && refused > 0, "both sides of the race were run: " + inRecord + " in the record, "
                + refused + " refused");
    }

    /**
     * Two threads meeting for {@code round} (from 0) of a race: each counts itself in and spins until both have, so
     * both are running as they leave, and neither waits on a wake-up.
     */
    private static void meet(AtomicInteger arrived, int round)
            throws InterruptedException, java.util.concurrent.TimeoutException {
        arrived.incrementAndGet();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (arrived.get() < 2 * (round + 1)) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (System.nanoTime() - deadline > 0) {
                throw new java.util.concurrent.TimeoutException("the other side never came: round " + round);
            }
            Thread.onSpinWait();
        }
    }

    /**
     * A streamed chat whose work decides on another model once its first bytes have reached the client is not refused:
     * its call ends only as the stream does, so it is recorded once, then, with that action asked.
     */
    @Test void aStreamDecidingMidWayIsRecordedOnceAtItsEnd() throws Exception {
        withRules();
        Access access = server.access();
        org.fornax4j.Resolved other = resolved(OTHER);
        var firstBytes = new CountDownLatch(1);
        ApiError[] midWay = {null};
        boolean[] decided = {false};
        fake.midChat = () -> {
            try { assertTrue(firstBytes.await(10, TimeUnit.SECONDS), "the client had the stream's first bytes"); }
            catch (InterruptedException x) { throw new IllegalStateException(x); }
            try { access.check(other, org.fornax4j.Gate.Kind.RUN); }
            catch (ApiError e) { midWay[0] = e; }
            decided[0] = true;
        };
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("X-Caller", "alice")
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"" + CHAT + "\", \"stream\": true, "
                        + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}")).build();
        var r = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, r.statusCode());
        StringBuilder body = new StringBuilder();
        try (var lines = new java.io.BufferedReader(new java.io.InputStreamReader(r.body(),
                java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line; (line = lines.readLine()) != null; ) {
                body.append(line).append('\n');
                if (line.contains("Hi.")) firstBytes.countDown();
            }
        }
        assertTrue(decided[0], "decided mid-way");
        assertNull(midWay[0], "not refused mid-stream");
        assertTrue(body.toString().contains("[DONE]") && !body.toString().contains("\"error\""), body.toString());
        Event e = records.poll(10, TimeUnit.SECONDS);
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.COMPLETED, e.outcome());
        List<String> models = e.actions().stream().map(Action::model).toList();
        assertTrue(models.contains(CHAT) && models.contains(OTHER), models.toString());
        assertEquals(e.actions().size(), e.asked().stream().filter(b -> b).count(), "each asked: " + e.asked());
        assertNull(records.poll(500, TimeUnit.MILLISECONDS), "recorded once");
    }

    /**
     * Ending a call waits for a decide on it still in hand-over, through an interrupt (kept for after), until the
     * hand-over is final; then no decide enters it, and ending it again is at once.
     */
    @Test void endingACallWaitsForADecideInHandOver() throws Exception {
        Access.Call c = new Access.Call(Access.NONE, Caller.of("alice"), "r", "r", java.time.Instant.now());
        Access.Decided d = c.enter(new Action("run", "chat", CHAT, null, c.id));
        assertNotNull(d, "entered");
        boolean[] stillInterrupted = {false};
        Thread ending = Thread.ofPlatform().start(() -> {
            c.end();
            stillInterrupted[0] = Thread.currentThread().isInterrupted();
        });
        ending.join(200);
        assertTrue(ending.isAlive(), "waits for the decide in hand-over");
        ending.interrupt();
        ending.join(200);
        assertTrue(ending.isAlive(), "waits through an interrupt");
        assertTrue(d.handOver.begin(), "handed over");
        ending.join(10_000);
        assertFalse(ending.isAlive(), "ended once the hand-over was final");
        assertTrue(stillInterrupted[0], "its interrupt kept");
        assertFalse(d.handOver.giveUp(), "final: settled once");
        assertNull(c.enter(new Action("run", "chat", OTHER, null, c.id)), "none enters once ended");
        assertEquals(1, c.actions.size());
        assertTrue(c.actions.getFirst().handOver.began());
        c.end();   // at once
    }

    /** The server's own work ({@link Access#runAs}) ends its call as it returns: work it left running decides no more. */
    @Test void workLeftRunningByRunAsDecidesNoMore() throws Exception {
        withRules();
        Access access = server.access();
        int before = asked.size();
        Access.Call[] bound = {null};
        access.runAs(Access.SERVER, null, () -> {
            bound[0] = Access.current();
            access.check(resolved(CHAT), org.fornax4j.Gate.Kind.RUN);
        });
        ApiError e = decideOn(access, bound[0], resolved(OTHER));
        assertNotNull(e, "refused");
        assertEquals(503, e.status);
        assertEquals("the request has ended", e.getMessage());
        assertEquals(before + 1, asked.size(), "the policy asked only of the decision made as it ran");
        Event r;
        do { r = records.poll(10, TimeUnit.SECONDS); } while (r != null && !r.request().equals(bound[0].id));
        assertNotNull(r, "recorded");
        assertEquals(List.of(CHAT), r.actions().stream().map(Action::model).toList());
        assertEquals(List.of(true), r.asked());
    }

    /**
     * Two calls under one request, by one caller, deciding the same action at once (two clips of one video, say) each
     * get a call id of their own: the policy can tell their decisions apart, and each record holds only its own (#1134).
     */
    @Test void twoCallsUnderOneRequestEachMatchOnlyTheirOwnDecisions() throws Exception {
        withRules();
        Access access = server.access();
        Caller alice = Caller.of("alice");
        String request = java.util.UUID.randomUUID().toString();
        int before = asked.size();
        var both = new java.util.concurrent.CyclicBarrier(2);
        Runnable work = () -> {
            try { both.await(10, TimeUnit.SECONDS); }
            catch (Exception e) { throw new IllegalStateException(e); }
            access.check(resolved(CHAT), org.fornax4j.Gate.Kind.RUN);
        };
        Thread other = Thread.ofPlatform().daemon().start(() -> access.runAs(alice, request, work));
        access.runAs(alice, request, work);
        other.join(10_000);
        List<Action> decided = asked.subList(before, asked.size());
        assertEquals(2, decided.size(), decided.toString());
        Action first = decided.get(0), second = decided.get(1);
        assertEquals(first.kind(), second.kind());
        assertEquals(first.model(), second.model());
        assertEquals(request, first.request());
        assertEquals(request, second.request());
        assertNotEquals(first.call(), second.call(), "a call id each");
        assertNotEquals(request, first.call(), "neither is the request's own call");
        assertNotEquals(request, second.call(), "neither is the request's own call");
        Map<String, Event> byCall = new java.util.HashMap<>();
        while (byCall.size() < 2) {
            Event e = records.poll(10, TimeUnit.SECONDS);
            assertNotNull(e, "recorded: " + byCall);
            if (request.equals(e.request())) assertNull(byCall.put(e.call(), e), "recorded once: " + e.call());
        }
        for (Action a : decided) {
            Event e = byCall.get(a.call());
            assertNotNull(e, "its record: " + a.call());
            assertEquals(List.of(a), e.actions(), "its own decision only");
            assertTrue(e.actions().stream().allMatch(x -> x.call().equals(e.call())));
        }
    }

    /** A saved pin applied by a call run beside its request (a video's clip, say) keeps that request's id (#1134). */
    @Test void aPinUnderACallBesideItsRequestKeepsTheRequestsId() throws Exception {
        withRules();
        Access access = server.access();
        String request = java.util.UUID.randomUUID().toString();
        int before = asked.size();
        access.runAs(Caller.of("alice"), request,
                () -> access.savedPin(CHAT, () -> access.check(resolved(CHAT), org.fornax4j.Gate.Kind.PIN)));
        Action pin = asked.get(before);
        assertEquals(request, pin.request());
        assertNotEquals(request, pin.call(), "a call id of its own");
    }

    // ---- observe (#1222) ----

    /** /health's fields, in the order the server has always written them. */
    static final List<String> HEALTH = List.of("status", "load", "downloads", "context_sizes", "cpu_light",
            "stop_when_idle", "clients", "idle_minutes", "devices", "memory_checked_at", "video", "detection", "budget",
            "plugins", "gpu");
    /** An estimate's fields for each size, in that order, without the reasons a size that doesn't fit adds. */
    static final List<String> ESTIMATE = List.of("context_length", "memory_bytes", "fits", "budget_bytes",
            "available_bytes", "pin_fits", "pin_cap_bytes", "pinned_bytes");

    private static Map<String, Object> object(HttpResponse<String> r) {
        return org.fornax4j.api.internal.Json.map(org.fornax4j.api.internal.Json.parse(r.body()));
    }

    /**
     * Asserts that {@code r} is the whole of /health, as the server wrote it before {@code observe}: each field, in its
     * order, written as the server writes it, the GPU gates' as they are now, and each plugin with its URL.
     */
    private static void assertWholeHealth(HttpResponse<String> r) {
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Object> h = object(r);
        assertEquals(HEALTH, List.copyOf(h.keySet()), r.body());
        Map<String, Object> expected = new java.util.LinkedHashMap<>();
        for (String k : HEALTH) expected.put(k, h.get(k));
        expected.put("gpu", FornaxServer.gpuGates());
        assertEquals(org.fornax4j.api.internal.Json.write(expected), r.body(), "byte for byte");
        for (Object d : org.fornax4j.api.internal.Json.list(h.get("devices")))
            assertTrue(((Map<?, ?>) d).containsKey("memory_free"), r.body());
        for (Object p : org.fornax4j.api.internal.Json.list(h.get("plugins")))
            assertTrue(((Map<?, ?>) p).containsKey("url"), r.body());
    }

    /** The next record that decided {@code kind}, the others skipped; null for none within 10 seconds. */
    private Event recordOf(String kind) throws InterruptedException {
        for (Event e; (e = records.poll(10, TimeUnit.SECONDS)) != null; )
            if (e.actions().stream().anyMatch(a -> a.kind().equals(kind))) return e;
        return null;
    }

    /** With no plugin, /health is as it always was, and nothing is asked. */
    @Test void withNoPluginHealthIsWhole() throws Exception {
        start(b -> b);
        assertWholeHealth(send("GET", "/health", null, null));
        server.close();
        start(b -> b.allowedModels(allowed(CHAT + "\n")));   // the file is about models: it has no say here
        assertWholeHealth(send("GET", "/health", null, null));
    }

    /**
     * A recorder alone asks no one, so /health is whole and isn't recorded: a liveness probe polling it doesn't fill the
     * records.
     */
    @Test void withARecorderAloneHealthIsWholeAndNotRecorded() throws Exception {
        start(b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").recordFrom("rules"));
        assertWholeHealth(sendAs("GET", "/health", null, "alice"));
        assertNull(records.poll(300, TimeUnit.MILLISECONDS), "no record of a /health");
    }

    /** A policy that allows {@code observe} gets the whole of /health; it is asked once, of {@code (server)}. */
    @Test void anObserveAllowedGetsTheWholeHealth() throws Exception {
        withRules();
        asked.clear();
        assertWholeHealth(sendAs("GET", "/health", null, "alice"));
        assertEquals(List.of(new Action("observe", null, "(server)", null, asked.getFirst().request())), asked);
        assertEquals("alice", askedFor.getFirst().name());
    }

    /**
     * A refused {@code observe} is a 200 still, with what says the server is up and how it is set (its status, its
     * plugins' names and versions, its devices) and none of what it is doing now: no {@code gpu}, no plugin's URL, and
     * none of the memory figures (no device's free or total memory, nor when it was read, no budget), which beside an
     * estimate's {@code fits} would tell what hidden models hold.
     */
    @Test void anObserveRefusedGetsALessenedHealth() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        var r = sendAs("GET", "/health", null, "alice");
        assertEquals(200, r.statusCode(), "a view, not an error: " + r.body());
        Map<String, Object> h = object(r);
        assertEquals(HEALTH.stream().filter(k -> !List.of("gpu", "budget", "memory_checked_at").contains(k)).toList(),
                List.copyOf(h.keySet()), r.body());
        assertEquals("ok", h.get("status"));
        assertEquals("on-request", h.get("load"));
        List<Object> plugins = org.fornax4j.api.internal.Json.list(h.get("plugins"));
        assertEquals(1, plugins.size(), r.body());
        assertEquals(List.of("name", "version"), List.copyOf(((Map<?, ?>) plugins.getFirst()).keySet()));
        assertEquals("rules", ((Map<?, ?>) plugins.getFirst()).get("name"));
        for (Object d : org.fornax4j.api.internal.Json.list(h.get("devices"))) {
            assertFalse(((Map<?, ?>) d).containsKey("memory_free"), r.body());
            assertFalse(((Map<?, ?>) d).containsKey("memory_total"), r.body());
            assertTrue(((Map<?, ?>) d).containsKey("label"), "what a device is stays: " + r.body());
        }
        assertFalse(r.body().contains("last_job"), r.body());
        decide = (c, a) -> Decision.allow();
        assertWholeHealth(sendAs("GET", "/health", null, "alice"));   // asked again by the next request
    }

    /**
     * A device's label names its memory, as {@code (Vulkan, 96 GB)}: not observed, it is said without it, as its
     * {@code memory_total} is left out; observed, the device is as it always was.
     */
    @Test void aDeviceNotObservedHasNoMemoryInItsLabel() {
        var gpu = new org.fornax4j.llama.Devices.Device("Vulkan0", "AMD Radeon 8060S Graphics", "Vulkan",
                org.fornax4j.llama.Devices.Type.INTEGRATED_GPU,
                java.util.Optional.of(new org.fornax4j.llama.Devices.Driver("radv", "Mesa 26.2.8")), 96_000_000_000L,
                40_000_000_000L);
        Map<String, Object> seen = FornaxServer.deviceList(List.of(gpu), true).getFirst();
        assertEquals(List.of("name", "description", "backend", "type", "driver", "memory_total", "memory_free", "label"),
                List.copyOf(seen.keySet()));
        assertEquals(gpu.label(), seen.get("label"));
        assertTrue(gpu.label().contains("96 GB"), gpu.label());
        Map<String, Object> unseen = FornaxServer.deviceList(List.of(gpu), false).getFirst();
        assertEquals(List.of("name", "description", "backend", "type", "driver", "label"), List.copyOf(unseen.keySet()));
        assertEquals("AMD Radeon 8060S Graphics (Vulkan, radv Mesa 26.2.8)", unseen.get("label"));
        assertEquals(gpu.label(false), unseen.get("label"), "the device's own label without its memory");
        // no driver, and no description: named by its name, as the device's own label words it without memory
        var cpu = new org.fornax4j.llama.Devices.Device("CPU", "", "CPU", org.fornax4j.llama.Devices.Type.CPU,
                java.util.Optional.empty(), 130_000_000_000L, 130_000_000_000L);
        Map<String, Object> cpuUnseen = FornaxServer.deviceList(List.of(cpu), false).getFirst();
        assertEquals("CPU (CPU)", cpuUnseen.get("label"));
        assertEquals(new org.fornax4j.llama.Devices.Device("CPU", "", "CPU", org.fornax4j.llama.Devices.Type.CPU,
                java.util.Optional.empty(), 0, 0).label(), cpuUnseen.get("label"), "worded as the device words it");
    }

    /**
     * The {@code observe} of a /health is in its record, asked of the policy; a refused one leaves the request completed,
     * as it was answered.
     */
    @Test void anObserveIsInTheRecord() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        assertEquals(200, sendAs("GET", "/health", null, "alice").statusCode());
        Event e = recordOf("observe");
        assertNotNull(e, "recorded");
        assertEquals("alice", e.caller().name());
        assertEquals(List.of(new Action("observe", null, "(server)", null, e.request())), e.actions());
        assertEquals(List.of(true), e.asked());
        assertEquals(Event.Outcome.COMPLETED, e.outcome());
        assertEquals(200, e.status());
    }

    /**
     * A policy that fails on {@code observe} doesn't fail /health: a liveness check keeps working while it is down. The
     * body is the lessened one, as for a refusal, the failure logged, and the record says it failed, with the 200.
     */
    @Test void anObserveThePolicyFailsOnGetsALessenedHealthRecordedFailed() throws Exception {
        withRules();
        decide = (c, a) -> { throw new IllegalStateException("the rules' store is down"); };
        var r = sendAs("GET", "/health", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("ok", object(r).get("status"));
        assertFalse(object(r).containsKey("gpu"), r.body());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("plugin rules failed deciding")), logged.toString());
        Event e = recordOf("observe");
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(200, e.status());
        assertEquals(List.of(true), e.asked());
    }

    /**
     * An estimate whose {@code observe} the policy fails on is answered as for a refusal, its model's own estimate
     * allowed, and recorded failed with its 200: the record reads the failure from the call's answers as it is made.
     */
    @Test void anEstimateWhoseObserveThePolicyFailsOnIsRecordedFailed() throws Exception {
        withRules();
        decide = (c, a) -> {
            if (a.kind().equals("observe")) throw new IllegalStateException("the rules' store is down");
            return Decision.allow();
        };
        var r = estimateAs(CHAT, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertFalse(r.body().contains("budget_bytes"), r.body());
        Event e = recordOf("observe");
        assertNotNull(e, "recorded");
        assertEquals(List.of("estimate", "observe"), e.actions().stream().map(Action::kind).toList());
        assertEquals(Event.Outcome.FAILED, e.outcome());
        assertEquals(200, e.status());
    }

    /**
     * Work run as a call of its own ({@link Access#runAs}) that went on without an {@code observe} the policy failed
     * on is recorded failed though it returned; one refused it, or allowed it, is completed.
     */
    @Test void workRunAsItsOwnCallIsRecordedFailedForAnObserveThePolicyFailedOn() throws Exception {
        withRules();
        Access access = server.access();
        Map<String, Event.Outcome> expected = new java.util.LinkedHashMap<>();
        expected.put("fail", Event.Outcome.FAILED);
        expected.put("refuse", Event.Outcome.COMPLETED);
        expected.put("allow", Event.Outcome.COMPLETED);
        for (var each : expected.entrySet()) {
            decide = (c, a) -> switch (each.getKey()) {
                case "fail" -> throw new IllegalStateException("the rules' store is down");
                case "refuse" -> Decision.refuse("not an operator");
                default -> Decision.allow();
            };
            String id = "work-" + each.getKey();
            access.runAs(Caller.of("alice"), id, () -> assertEquals(each.getKey().equals("allow"), access.observes()));
            Event r;
            do { r = records.poll(10, TimeUnit.SECONDS); } while (r != null && !r.request().equals(id));
            assertNotNull(r, each.getKey() + ": recorded");
            assertEquals(List.of("observe"), r.actions().stream().map(Action::kind).toList());
            assertEquals(each.getValue(), r.outcome(), each.getKey());
        }
    }

    /**
     * Only an {@code observe} the policy failed on marks a call failed though it was answered: a model's failure that
     * the call went on without leaves it completed, as before {@code observe}. A listing has no such case (it fails
     * closed, {@link #aListingWhosePolicyFailsFailsClosed}), so the server's own work stands in for one here.
     */
    @Test void aModelThePolicyFailedOnAndWasGoneOnWithoutLeavesTheCallCompleted() throws Exception {
        withRules();
        decide = (c, a) -> {
            if (!a.kind().equals("observe") && a.model().equals(OTHER)) throw new IllegalStateException("down");
            return Decision.allow();
        };
        Access access = server.access();
        Access.Call direct = access.call(Caller.of("alice"));
        assertEquals(503, decideOn(access, direct, resolved(OTHER)).status);
        assertFalse(direct.undecided(), "a model's 503: not undecided");
        decide = (c, a) -> { throw new IllegalStateException("down"); };
        assertFalse(access.observes(direct));
        assertTrue(direct.undecided(), "an observe's 503: undecided");

        decide = (c, a) -> {
            if (a.model().equals(OTHER)) throw new IllegalStateException("down");
            return Decision.allow();
        };
        String id = "work-without-" + OTHER;
        access.runAs(Caller.of("alice"), id, () -> {
            access.check(resolved(CHAT), org.fornax4j.Gate.Kind.RUN);
            var e = assertThrows(ApiError.class, () -> access.check(resolved(OTHER), org.fornax4j.Gate.Kind.RUN));
            assertEquals(503, e.status);   // gone on without, as a listing of what may be listed would
        });
        Event r;
        do { r = records.poll(10, TimeUnit.SECONDS); } while (r != null && !r.request().equals(id));
        assertNotNull(r, "recorded");
        assertEquals(List.of(CHAT, OTHER), r.actions().stream().map(Action::model).toList());
        assertEquals(Event.Outcome.COMPLETED, r.outcome(), "as on main: only an observe's failure marks it failed");
    }

    private HttpResponse<String> estimateAs(String model, String caller) throws Exception {
        return sendAs("GET", "/v1/models/" + model + "/estimate?context_length=512&context_length=1024", null, caller);
    }

    /** With no plugin, or {@code observe} allowed, an estimate says every field, as it always did. */
    @Test void anEstimateIsWholeWithNoPluginOrObserveAllowed() throws Exception {
        start(b -> b);
        assertWholeEstimate(estimateAs(CHAT, null));
        server.close();
        withRules();
        asked.clear();
        assertWholeEstimate(estimateAs(CHAT, "alice"));
        assertEquals(List.of("estimate", "observe"), asked.stream().map(Action::kind).toList(),
                "the model's own estimate decided first, as before");
    }

    private static void assertWholeEstimate(HttpResponse<String> r) {
        assertEquals(200, r.statusCode(), r.body());
        List<Object> sizes = org.fornax4j.api.internal.Json.list(org.fornax4j.api.internal.Json.parse(r.body()));
        assertEquals(2, sizes.size(), r.body());
        for (Object o : sizes) {
            assertEquals(ESTIMATE, List.copyOf(((Map<?, ?>) o).keySet()).subList(0, ESTIMATE.size()), r.body());
            for (String disk : List.of("sized", "download_bytes", "disk_free_bytes", "disk_fits"))
                assertTrue(((Map<?, ?>) o).containsKey(disk), disk + ": " + r.body());
        }
    }

    /**
     * A refused {@code observe} leaves out the server-wide totals of an estimate, which beside /health would tell what
     * others' models hold; what each size takes, and whether it fits now, as a load and as a pin, stay. The model's own
     * estimate is decided as ever: refused, it is a 403, and {@code observe} isn't asked.
     */
    @Test void anObserveRefusedLeavesTheTotalsOutOfAnEstimate() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        var r = estimateAs(CHAT, "alice");
        assertEquals(200, r.statusCode(), r.body());
        List<Object> sizes = org.fornax4j.api.internal.Json.list(org.fornax4j.api.internal.Json.parse(r.body()));
        assertEquals(2, sizes.size(), r.body());
        for (Object o : sizes) {
            Map<?, ?> m = (Map<?, ?>) o;
            assertEquals(List.of("context_length", "memory_bytes", "fits", "pin_fits"),
                    List.copyOf(m.keySet()).subList(0, 4), r.body());
            assertInstanceOf(Boolean.class, m.get("fits"), "it still says whether it fits");
            for (String total : List.of("budget_bytes", "available_bytes", "pin_cap_bytes", "pinned_bytes",
                    "disk_free_bytes"))
                assertFalse(m.containsKey(total), total + ": " + r.body());
            assertEquals(true, m.get("disk_fits"), "it still says whether a download would fit: " + r.body());
        }
        Event e = recordOf("observe");
        assertNotNull(e, "recorded");
        assertEquals(List.of("estimate", "observe"), e.actions().stream().map(Action::kind).toList());

        decide = (c, a) -> a.kind().equals("estimate") ? Decision.refuse("no estimates") : Decision.allow();
        asked.clear();
        assertEquals(403, estimateAs(CHAT, "alice").statusCode());
        assertEquals(List.of("estimate"), asked.stream().map(Action::kind).toList(), "observe not asked");
    }

    /**
     * A refused {@code observe} leaves the server-wide totals out of a 409 too, and its message says none of them: it
     * has what the model needs, the holders listed and what they would free, and its {@code limit}. Allowed, the 409 is
     * whole.
     */
    @Test void anObserveRefusedLeavesTheTotalsOutOfA409() throws Exception {
        pinCap = 0;   // every pin past it
        withRules();
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        var r = sendAs("POST", "/v1/models/" + CHAT + "/pin", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        Map<String, Object> body = object(r);
        assertEquals("insufficient_memory", ((Map<?, ?>) body.get("error")).get("code"));
        for (String total : ProviderEnginesTest.TOTALS) assertFalse(body.containsKey(total), total + ": " + r.body());
        assertTrue(body.get("needed_bytes") instanceof Number n && n.longValue() > 0, r.body());
        assertEquals(0L, body.get("visible_holders_bytes"), "nothing pinned to unpin: " + r.body());
        assertEquals("pin_cap", body.get("limit"));
        String message = (String) ((Map<?, ?>) body.get("error")).get("message");
        assertFalse(message.contains("pin cap is free"), message);
        Event e = recordOf("observe");
        assertNotNull(e, "recorded");
        assertEquals(List.of("pin", "observe"), e.actions().stream().map(Action::kind).toList());
        assertEquals(Event.Outcome.FAILED, e.outcome(), "failed for memory, as before: the observe refused no request");
        assertEquals(409, e.status());

        decide = (c, a) -> Decision.allow();
        r = sendAs("POST", "/v1/models/" + CHAT + "/pin", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(0L, object(r).get("pin_cap_bytes"), "whole: " + r.body());
        assertTrue(object(r).containsKey("budget_bytes"), r.body());
        assertFalse(object(r).containsKey("visible_holders_bytes"), r.body());
        assertEquals("pin_cap", object(r).get("limit"));
    }

    // ---- observe: the keys of each reduced body, pinned ----
    // Each test pins the whole body's keys and the reduced body's, exactly: a field added to the whole body fails it,
    // so whoever adds one decides whether a caller that may not observe the server sees it.

    /** The keys of {@code /health}, whole and reduced. */
    @Test void healthsKeysArePinned() throws Exception {
        withRules();
        var whole = object(sendAs("GET", "/health", null, "alice"));
        assertEquals(List.of("status", "load", "downloads", "context_sizes", "cpu_light", "stop_when_idle",
                "clients", "idle_minutes", "devices", "memory_checked_at", "video", "detection", "budget", "plugins",
                "gpu"),
                List.copyOf(whole.keySet()));
        assertEquals(List.of("name", "version", "url"), List.copyOf(
                ((Map<?, ?>) org.fornax4j.api.internal.Json.list(whole.get("plugins")).getFirst()).keySet()));
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        var reduced = object(sendAs("GET", "/health", null, "alice"));
        assertEquals(List.of("status", "load", "downloads", "context_sizes", "cpu_light", "stop_when_idle",
                "clients", "idle_minutes", "devices", "video", "detection", "plugins"), List.copyOf(reduced.keySet()));
        assertEquals(List.of("name", "version"), List.copyOf(
                ((Map<?, ?>) org.fornax4j.api.internal.Json.list(reduced.get("plugins")).getFirst()).keySet()));
    }

    /**
     * A stop waiting for idle (#1449) is told to every caller in {@code /health}'s {@code stopping}; what it waits for,
     * which names other callers' models, only to one that may observe the server.
     */
    @Test void aStopsWaitingForIsToldOnlyToAnObserver() throws Exception {
        var inCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        decide = (c, a) -> {
            if (a.kind().equals("observe"))
                return c.name().equals("alice") ? Decision.allow() : Decision.refuse("not an operator");
            if (a.kind().equals("run")) {   // bob's chat, held under way
                inCall.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return Decision.allow();
        };
        Path data = dir.resolve("server");
        start(List.of(), b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules").dataDir(data).discovery(true));
        var chat = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return chatAs(CHAT, "bob"); }
            catch (Exception e) { throw new IllegalStateException(e); }
        });
        try {
            assertTrue(inCall.await(10, TimeUnit.SECONDS), "bob's chat under way");
            String token = org.fornax4j.api.ServerDiscovery.read(org.fornax4j.api.ServerDiscovery.file(data))
                    .orElseThrow().token().reveal();
            var stop = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                    + FornaxServer.SHUTDOWN_PATH)).header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"when\": \"idle\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(202, stop.statusCode(), stop.body());
            var seen = org.fornax4j.api.internal.Json.map(object(sendAs("GET", "/health", null, "alice"))
                    .get("stopping"));
            assertEquals(List.of("when", "deadline", "waiting_for"), List.copyOf(seen.keySet()));
            assertEquals("chat", org.fornax4j.api.internal.Json.map(
                    org.fornax4j.api.internal.Json.list(seen.get("waiting_for")).getFirst()).get("kind"));
            var unseen = org.fornax4j.api.internal.Json.map(object(sendAs("GET", "/health", null, "carol"))
                    .get("stopping"));
            assertEquals(List.of("when", "deadline"), List.copyOf(unseen.keySet()), "nothing of what it waits for");
            assertEquals("idle", unseen.get("when"));
        } finally { release.countDown(); }
        assertEquals(200, chat.get(30, TimeUnit.SECONDS).statusCode(), "bob's chat ends as it would");
    }

    /** The keys of each device entry in {@code /health}, whole and reduced, with a driver and without. */
    @Test void aDeviceEntrysKeysArePinned() {
        var gpu = new org.fornax4j.llama.Devices.Device("Vulkan0", "AMD Radeon 8060S Graphics", "Vulkan",
                org.fornax4j.llama.Devices.Type.INTEGRATED_GPU,
                java.util.Optional.of(new org.fornax4j.llama.Devices.Driver("radv", "Mesa 26.2.8")), 96_000_000_000L,
                40_000_000_000L);
        var cpu = new org.fornax4j.llama.Devices.Device("CPU", "", "CPU", org.fornax4j.llama.Devices.Type.CPU,
                java.util.Optional.empty(), 130_000_000_000L, 130_000_000_000L);
        for (var d : List.of(gpu, cpu)) {
            assertEquals(List.of("name", "description", "backend", "type", "driver", "memory_total", "memory_free",
                    "label"), List.copyOf(FornaxServer.deviceList(List.of(d), true).getFirst().keySet()), d.name());
            assertEquals(List.of("name", "description", "backend", "type", "driver", "label"),
                    List.copyOf(FornaxServer.deviceList(List.of(d), false).getFirst().keySet()), d.name());
        }
        assertEquals(List.of("name", "info"), List.copyOf(
                ((Map<?, ?>) FornaxServer.deviceList(List.of(gpu), false).getFirst().get("driver")).keySet()));
    }

    /**
     * The keys of an estimate's entry, whole and reduced: a size that doesn't fit adds its reason, as a load and as a
     * pin, in both.
     */
    @Test void anEstimateEntrysKeysArePinned() throws Exception {
        withRules();
        for (boolean observes : List.of(true, false)) {
            decide = (c, a) -> a.kind().equals("observe") && !observes ? Decision.refuse("not an operator")
                    : Decision.allow();
            var r = estimateAs(CHAT, "alice");
            assertEquals(200, r.statusCode(), r.body());
            for (Object o : org.fornax4j.api.internal.Json.list(org.fornax4j.api.internal.Json.parse(r.body()))) {
                Map<?, ?> m = (Map<?, ?>) o;
                List<String> expected = new java.util.ArrayList<>(observes
                        ? List.of("context_length", "memory_bytes", "fits", "budget_bytes", "available_bytes",
                                "pin_fits", "pin_cap_bytes", "pinned_bytes")
                        : List.of("context_length", "memory_bytes", "fits", "pin_fits"));
                if (!Boolean.TRUE.equals(m.get("fits"))) expected.add("reason");
                if (!Boolean.TRUE.equals(m.get("pin_fits"))) expected.add("pin_reason");
                // how it was sized, and the disk: the free bytes a server-wide total, as the memory's are
                expected.addAll(observes ? List.of("sized", "download_bytes", "disk_free_bytes", "disk_fits")
                        : List.of("sized", "download_bytes", "disk_fits"));
                assertEquals(expected, List.copyOf(m.keySet()), (observes ? "whole: " : "reduced: ") + r.body());
            }
        }
    }

    /** A refusal for want of memory, as the pool gives one: its message quotes the budget's totals. */
    private static org.fornax4j.NoRoomException noRoom() {
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:a", 30, () -> (AutoCloseable) () -> {}).close();
            return assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold("CHAT:b", 90, org.fornax4j.ModelPool.Admission.EXISTING));
        }
    }

    /**
     * A stream refused for want of memory once its 200 has gone out ends in an error event told as its caller may see
     * it: without the totals for a caller refused {@code observe}, whole for one allowed it. Of its two holders, the one
     * the caller may know of ({@link #CHAT}, decided on in the call) is listed and summed; the other ({@code CHAT:a}, no
     * model the server keeps) is in neither.
     */
    @Test void aStreamsErrorEventForWantOfMemoryIsToldWithoutTheTotals() throws Exception {
        org.fornax4j.NoRoomException refused;
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {   // CHAT, decided on in the call; a, no model kept
            pool.acquire("CHAT:" + CHAT, 30, () -> (AutoCloseable) () -> {}).close();
            pool.acquire("CHAT:a", 20, () -> (AutoCloseable) () -> {}).close();
            refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold("CHAT:b", 90, org.fornax4j.ModelPool.Admission.EXISTING));
        }
        assertEquals(2, refused.holders().size(), refused.getMessage());
        withRules();
        fake.failure = refused;
        String chat = "{\"model\": \"" + CHAT + "\", \"stream\": true, \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}";
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        var r = sendAs("POST", "/v1/chat/completions", chat, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("insufficient_memory"), r.body());
        assertTrue(r.body().contains("visible_holders_bytes"), r.body());
        for (String total : ProviderEnginesTest.TOTALS) assertFalse(r.body().contains(total), total + ": " + r.body());
        assertFalse(r.body().contains(ApiError.insufficientMemory(refused).getMessage()), r.body());
        Map<?, ?> event = r.body().lines().filter(l -> l.startsWith("data: ") && l.contains("insufficient_memory"))
                .map(l -> (Map<?, ?>) org.fornax4j.api.internal.Json.parse(l.substring("data: ".length())))
                .findFirst().orElseThrow();
        List<?> holders = (List<?>) event.get("holders");
        assertEquals(List.of(CHAT), holders.stream().map(h -> get(h, "id")).toList(), "a hidden: " + r.body());
        assertEquals(holders.stream().mapToLong(h -> ((Number) get(h, "resident_bytes")).longValue()).sum(),
                ((Number) event.get("visible_holders_bytes")).longValue(), "the visible holders' sum: " + r.body());
        assertEquals(30L, ((Number) event.get("visible_holders_bytes")).longValue(), "a's size left out: " + r.body());
        decide = (c, a) -> Decision.allow();
        r = sendAs("POST", "/v1/chat/completions", chat, "alice");
        assertTrue(r.body().contains("\"budget_bytes\""), "whole: " + r.body());
    }

    /**
     * A clip refused for want of memory, made after its request ended, fails with the message its caller may see: the
     * one without the totals for a caller refused {@code observe}, decided in its clip's own call; the whole one for a
     * caller allowed it. Its holder ({@link #noRoom}'s {@code CHAT:a}) is no model the server keeps, so with rules it is
     * hidden from both ({@link Access#knowing}): the two compose, its size not in the sum without the totals either.
     * The {@code observe} carries the clip's call id and its request's id (#1134), and is in the clip's record.
     */
    @Test void aClipRefusedForWantOfMemoryFailsWithoutTheTotals() throws Exception {
        var refused = noRoom();
        withRules();
        fake.videoFailure = refused;
        String withoutTotals = ApiError.withoutTotals(ApiError.insufficientMemory(refused, k -> false)).getMessage();
        String whole = ApiError.insufficientMemory(refused, k -> false).getMessage();
        assertNotEquals(whole, withoutTotals);
        for (boolean observes : List.of(false, true)) {
            decide = (c, a) -> a.kind().equals("observe") && !observes ? Decision.refuse("not an operator")
                    : Decision.allow();
            asked.clear();
            records.clear();
            var r = sendAs("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}",
                    "alice");
            assertEquals(200, r.statusCode(), r.body());
            String id = (String) object(r).get("id");
            Map<String, Object> job = Map.of();
            for (long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                 !"failed".equals(job.get("status")) && System.nanoTime() < deadline; Thread.sleep(20))
                job = object(sendAs("GET", "/v1/videos/" + id, null, "alice"));
            assertEquals("failed", job.get("status"), job.toString());
            Map<?, ?> error = (Map<?, ?>) job.get("error");
            assertEquals("insufficient_memory", error.get("code"), job.toString());
            assertEquals(observes ? whole : withoutTotals, error.get("message"), job.toString());
            List<Action> observed = asked.stream().filter(x -> x.kind().equals("observe")).toList();
            assertEquals(1, observed.size(), "observe asked once, by the clip: " + asked);
            Action observe = observed.getFirst();
            assertNotEquals(observe.request(), observe.call(), "asked in the clip's call, under its request");
            Event clip = null, request = null;
            while (clip == null || request == null) {
                Event e = records.poll(10, TimeUnit.SECONDS);
                assertNotNull(e, "the request's record and its clip's: " + request + ", " + clip);
                if (e.call().equals(observe.call())) clip = e;
                if (e.call().equals(observe.request())) request = e;
            }
            assertEquals(observe.request(), clip.request(), "the clip's record has its request's id");
            assertEquals(observe.request(), request.request(), "and that is the id of the request that made the job");
            assertTrue(clip.actions().contains(observe), clip.toString());
            assertFalse(request.actions().contains(observe), request.toString());
        }
    }

    // ---- the memory error's holders ----

    /** A chat model besides {@link #CHAT} and {@link #OTHER}, for a refusal with two holders. */
    static final String THIRD = "qwen3-coder-30b";
    private static final long MB = 1L << 20;

    /**
     * The 409 that {@code main} builds when {@link #OTHER} (pinned, 400 MB) holds the budget and a load of {@link #CHAT}
     * (700 MB) doesn't fit, going over the budget breaking the machine's floor ({@link #otherPinned}), with the
     * {@code limit} every such 409 now ends with: what a server with no rules, or rules that hide nothing, still sends
     * byte for byte.
     */
    static final String MAIN_409 =
            "{\"error\":{\"message\":\"qwen3-0.6b needs 0.7 GB; 0.6 GB of the 1 GB budget is free: qwen3-4b (pinn"
            + "ed, 0.4 GB) holds it. Going over the budget would leave 3.4 GB of the machine's memory free, under the 4"
            + " GB kept for the rest of it\",\"type\":\"invalid_request_error\",\"param\":\"model\",\"code\":\"insuf"
            + "ficient_memory\"},\"id\":\"qwen3-0.6b\",\"pinned\":false,\"needed_bytes\":734003450,\"available_b"
            + "ytes\":654311174,\"budget_bytes\":1073741824,\"holders\":[{\"id\":\"qwen3-4b\",\"resident_bytes\":4"
            + "19430650,\"pinned\":true,\"in_use\":false}],\"max_context_length\":32768,\"limit\":\"budget\"}";

    /** What {@link #MAIN_409} names its one holder by, and says of it, in its message and its body. */
    static final String MAIN_HELD = ": qwen3-4b (pinned, 0.4 GB) holds it", MAIN_HOLDERS = ",\"holders\":[{\"id\":"
            + "\"qwen3-4b\",\"resident_bytes\":419430650,\"pinned\":true,\"in_use\":false}]";

    /**
     * The models' files, each its own bytes: with the gate, names whose files are the same share one loaded model, so
     * {@link #CHAT} would be loaded already as {@link #OTHER} is. {@link #THIRD}'s too.
     */
    private void filesOfTheirOwn() throws Exception {
        int bytes = 2048;
        for (String id : List.of(OTHER, THIRD)) {
            for (var p : ModelCatalog.require(id).parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, ProviderEnginesTest.header(bytes));
            }
            bytes *= 2;
        }
    }

    /** {@link #OTHER} loaded by a caller who may know of it, each model taking {@code bytes} of the budget. */
    private void otherLoaded(java.util.function.ToLongFunction<org.fornax4j.LocalModels.Found> bytes) throws Exception {
        fake.extra = bytes;
        var r = sendAs("POST", "/v1/models/" + OTHER + "/load", null, "admin");
        assertEquals(200, r.statusCode(), r.body());
    }

    /**
     * {@link #OTHER} pinned by a caller who may know of it, and {@code alsoPinned} after it, each model taking
     * {@code bytes} of the budget (within the 512 MB pin cap together); then the machine left so little free that a load
     * going over the budget would break its 4 GiB floor. So a load that doesn't fit beside them is refused, naming them:
     * a load unloads idle models to make room (#733), and a pinned one is never unloaded.
     */
    private void otherPinned(java.util.function.ToLongFunction<org.fornax4j.LocalModels.Found> bytes, String... alsoPinned)
            throws Exception {
        fake.extra = bytes;
        for (String id : java.util.stream.Stream.concat(java.util.stream.Stream.of(OTHER), java.util.Arrays.stream(alsoPinned)).toList()) {
            var r = sendAs("POST", "/v1/models/" + id + "/pin", null, "admin");
            assertEquals(200, r.statusCode(), r.body());
        }
        lowOnMemory();
    }

    /** The machine left 4 GiB and 100 MiB free: going over the budget by more than 100 MiB would break its floor. */
    private void lowOnMemory() throws Exception {
        Files.writeString(dir.resolve("machine/proc/meminfo"), "MemTotal: " + (16L << 20) + " kB\nMemAvailable: "
                + ((4L << 20) + 100 * 1024) + " kB\n");
    }

    private static Object json(HttpResponse<String> r) { return org.fornax4j.Json.parse(r.body()); }

    /**
     * Asserts {@code r}, the 409 told a caller who may not know of {@code hidden}, is {@code told}, the one a caller who
     * may know of every holder gets, with only {@code hidden} left out: not in its {@code holders}, and in its message
     * the part naming the holders, {@code heldAll}, said as {@code heldShown}. Every figure and the rest of the
     * message, its reason among it, are the same.
     */
    private static void assertToldWithout(HttpResponse<String> told, HttpResponse<String> r, String hidden,
                                          String heldAll, String heldShown) {
        assertEquals(409, r.statusCode(), r.body());
        assertFalse(r.body().contains(hidden), "names the hidden model: " + r.body());
        var all = new java.util.LinkedHashMap<>((Map<?, ?>) json(told));
        var some = new java.util.LinkedHashMap<>((Map<?, ?>) json(r));
        var allError = new java.util.LinkedHashMap<>((Map<?, ?>) all.remove("error"));
        var someError = new java.util.LinkedHashMap<>((Map<?, ?>) some.remove("error"));
        String message = (String) allError.remove("message");
        assertTrue(message.contains(heldAll), message);
        assertEquals(message.replace(heldAll, heldShown), someError.remove("message"));
        assertEquals(allError, someError);
        assertEquals(((List<?>) all.remove("holders")).stream().filter(h -> !hidden.equals(get(h, "id"))).toList(),
                some.remove("holders"), r.body());
        assertEquals(all, some, "every figure as the pool gives it");
    }

    /** The rules refuse alice what a listing reads of {@link #OTHER} (info), and allow everything else. */
    private void otherHiddenFromAlice() {
        decide = (c, a) -> c.name().equals("alice") && a.kind().equals("info") && a.model().equals(OTHER)
                ? Decision.refuse("not yours") : Decision.allow();
    }

    /**
     * The next record of a request {@code caller} sent that was answered with {@code status} and decided on
     * {@code model}: by its status, since a listing's record (a {@code GET /v1/models/{id}} that 404s) decides on every
     * model too.
     */
    private Event recordOf(String caller, int status, String model) throws Exception {
        for (Event e; (e = records.poll(10, TimeUnit.SECONDS)) != null; )
            if (e.caller() != null && e.caller().name().equals(caller) && e.status() == status
                    && e.actions().stream().anyMatch(a -> a.model().equals(model))) return e;
        throw new AssertionError("no record of " + caller + " for " + model + " with " + status);
    }

    /**
     * The 409 for a load that doesn't fit names no model its caller may not know of: not in its holders, not in its
     * message, which is otherwise the pool's, its reason (the budget) and figures as they are; the body's figures stay
     * too. The model is hidden by the same decision a listing makes, recorded as any other, and the request recorded
     * as failed, not refused: the rules refused it nothing it asked for. A caller who may know of it is told it as
     * before. No action reaches the policy twice in a call, the holders' among them ({@link PolicyCalls}).
     */
    @Test void aMemoryErrorNamesNoModelItsCallerMayNotKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherPinned(f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB);
        assertEquals(404, sendAs("GET", "/v1/models/" + OTHER, null, "alice").statusCode(), "hidden from her listing");

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        assertEquals(MAIN_409.replace(MAIN_HELD, "").replace(MAIN_HOLDERS, ",\"holders\":[]"), r.body(),
                "main's 409 with the hidden holder left out, every figure and the budget's reason as they are");
        Event e = recordOf("alice", 409, CHAT);
        assertEquals(Event.Outcome.FAILED, e.outcome(), "a 409, not a refusal by the rules");
        assertTrue(e.actions().stream().anyMatch(a -> a.kind().equals("info") && a.model().equals(OTHER)),
                e.actions().toString());

        var told = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "admin");
        assertEquals(MAIN_409, told.body(), "named to a caller who may know of it");
        assertEquals(Map.of(), handed.moreThanOnce(), "the holders' decisions hand no action twice: " + asked);
    }

    /**
     * A load's report names no model it unloaded that its caller may not know of (#733), as a 409's holders don't: a
     * streamed chat that unloads the hidden model to make room reports nothing unloaded to her, and the model to a
     * caller who may know of it. Hidden by the decision a listing makes, which is no refusal of her request.
     */
    @Test void aLoadsReportNamesNoModelItsCallerMayNotKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherLoaded(f -> 600 * MB);   // with the chat's 600 MB, over the 1 GB budget: the idle one goes
        String ask = "{\"model\": \"" + CHAT + "\", \"stream\": true, \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}";

        var r = sendAs("POST", "/v1/chat/completions", ask, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().startsWith(": fornax load-report {\"model\":\"" + CHAT + "\",\"expected_seconds\":"), r.body());
        assertTrue(r.body().contains("\"unloaded\":[]}"), "the hidden model left out: " + r.body());
        assertFalse(r.body().contains(OTHER), "names the hidden model: " + r.body());
        assertEquals(Event.Outcome.COMPLETED, recordOf("alice", 200, CHAT).outcome(), "no refusal of her request");

        assertEquals(200, sendAs("POST", "/v1/models/" + CHAT + "/unload", null, "admin").statusCode());
        otherLoaded(f -> 600 * MB);
        var told = sendAs("POST", "/v1/chat/completions", ask, "admin");
        assertEquals(200, told.statusCode(), told.body());
        assertTrue(told.body().contains("\"unloaded\":[{\"id\":\"" + OTHER + "\""), "named to her: " + told.body());
    }

    /**
     * Once the policy fails on one model a load unloaded, its report decides on no more, as a 409's holders don't
     * (#733): each would wait for the policy as long, so every model after it is left out unasked.
     */
    @Test void aLoadsReportDecidesOnNoMoreModelsOnceThePolicyFails() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherLoaded(f -> f.id().equals(CHAT) ? 600 * MB : 450 * MB);   // both idle ones go to make room for the chat
        assertEquals(200, sendAs("POST", "/v1/models/" + THIRD + "/load", null, "admin").statusCode());
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        decide = (c, a) -> {
            if (!c.name().equals("alice") || !a.kind().equals("info") || a.model().equals(CHAT)) return Decision.allow();
            asked.add(a.model());
            if (a.model().equals(OTHER)) throw new IllegalStateException("down");
            return Decision.allow();
        };
        String ask = "{\"model\": \"" + CHAT + "\", \"stream\": true, \"messages\": [{\"role\": \"user\", "
                + "\"content\": \"Hi\"}]}";

        var r = sendAs("POST", "/v1/chat/completions", ask, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("\"unloaded\":[]}"), "the one it failed on, and the one after: " + r.body());
        assertEquals(List.of(OTHER), asked, "the first unloaded, then no more");
    }

    /**
     * With rules, a load's report made with no call bound names no model it unloaded (#733): whoever hears it isn't
     * known, so nothing is told rather than everything, and the policy isn't asked on no one's behalf.
     */
    @Test void aLoadsReportWithNoCallBoundNamesNothing() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherLoaded(f -> 600 * MB);
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        decide = (c, a) -> {
            if (a.kind().equals("info") && a.model().equals(OTHER)) asked.add(c.name());
            return Decision.allow();
        };
        var runtime = engines.runtime();
        String other = runtime.poolKey(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER));
        var loading = new org.fornax4j.ModelPool.Loading("CHAT:" + CHAT, 600 * MB,
                List.of(new org.fornax4j.ModelPool.Unloaded(other, 600 * MB, null)), Duration.ofSeconds(1), false);

        assertNull(Access.current(), "no call bound on the test's thread");
        assertEquals(List.of(), runtime.report(CHAT, loading).unloaded(), "named with no one to tell it to");
        assertEquals(List.of(), asked, "the policy asked on no one's behalf");
    }

    /**
     * A load whose report no one is told (a chat that isn't streamed) asks the policy nothing about the models it
     * unloaded (#733): no wait on the policy for a report that goes nowhere, and no decision recorded for the call about
     * a model it was never told of.
     */
    @Test void aLoadsReportNoOneHearsAsksThePolicyNothing() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherLoaded(f -> 600 * MB);   // with the chat's 600 MB, over the 1 GB budget: the idle one goes
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        decide = (c, a) -> {
            if (c.name().equals("alice") && a.kind().equals("info") && a.model().equals(OTHER)) asked.add(a.model());
            return Decision.allow();
        };
        String ask = "{\"model\": \"" + CHAT + "\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";

        var r = sendAs("POST", "/v1/chat/completions", ask, "alice");
        assertEquals(200, r.statusCode(), r.body());
        var other = sendAs("GET", "/v1/models/" + OTHER, null, "admin");
        assertTrue(other.body().contains("\"not_loaded\""), "the idle one went to make room: " + other.body());
        assertEquals(List.of(), asked, "asked about a model for a report no one hears");
    }

    /**
     * A model loaded whose files are gone from disk since is still decided on, as what it was decided on when loaded:
     * it is hidden from a caller the rules refuse, not named because its files can no longer be read.
     */
    @Test void aMemoryErrorHidesALoadedModelWhoseFilesAreGone() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherPinned(f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB);
        for (var p : ModelCatalog.require(OTHER).parts())
            Files.delete(dir.resolve("models").resolve(p.primary().file()));

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertFalse(r.body().contains(OTHER), "names the hidden model: " + r.body());
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        Event e = recordOf("alice", 409, CHAT);
        assertTrue(e.actions().stream().anyMatch(a -> a.kind().equals("info") && a.model().equals(OTHER)),
                "decided on, not skipped: " + e.actions());
    }

    /**
     * A loaded model whose files are gone from disk since, which the caller is allowed {@code info} on, is still named:
     * decided on as the model kept for its pool key, not read again from its files.
     */
    @Test void aMemoryErrorNamesALoadedModelWhoseFilesAreGoneToACallerWhoMayKnowOfIt() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherPinned(f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB);
        for (var p : ModelCatalog.require(OTHER).parts())
            Files.delete(dir.resolve("models").resolve(p.primary().file()));

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals(OTHER, get(json(r), "holders", 0, "id"), r.body());
        assertTrue(((String) get(json(r), "error", "message")).contains(OTHER), r.body());
        Event e = recordOf("alice", 409, CHAT);
        assertTrue(e.actions().stream().anyMatch(a -> a.kind().equals("info") && a.model().equals(OTHER)),
                "decided on and allowed: " + e.actions());
    }

    /**
     * A chat whose model doesn't fit beside a pinned one is the same 409, by the request's own load, which tells its
     * refusal by id before the server does ({@code NoRoomException#told}): the hidden model is still not named, nor in a
     * streamed chat's.
     */
    @Test void aChatsMemoryErrorNamesNoModelItsCallerMayNotKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherLoaded(f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB);   // pinned within the 512 MB pin cap
        assertEquals(200, sendAs("POST", "/v1/models/" + OTHER + "/pin", null, "admin").statusCode());
        // going over the budget would leave the machine under its 4 GiB floor: refused, not let over
        Files.writeString(dir.resolve("machine/proc/meminfo"), "MemTotal: " + (16L << 20) + " kB\nMemAvailable: "
                + ((4L << 20) + 100 * 1024) + " kB\n");

        var r = chatAs(CHAT, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        var streamed = sendAs("POST", "/v1/chat/completions", "{\"model\": \"" + CHAT + "\", \"stream\": true, "
                + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}", "alice");
        assertTrue(streamed.body().contains("insufficient_memory"), streamed.body());
        assertFalse(streamed.body().contains(OTHER), "a stream names the hidden model: " + streamed.body());

        var told = chatAs(CHAT, "admin");
        assertEquals(409, told.statusCode(), told.body());
        assertToldWithout(told, r, OTHER, ": " + OTHER + " (pinned, 0.4 GB) holds it", "");
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.contains(" of the machine's memory free, under the 4 GB kept for the rest of it"),
                "the floor's reason, as the pool says it: " + message);
    }

    /**
     * A pin refused for the pin cap names no pinned model its caller may not know of either; its message is otherwise
     * the pool's, the pin cap's reason and advice as they are, and {@code pin_cap_bytes} stays, as every figure does.
     */
    @Test void aPinCapsMemoryErrorNamesNoModelItsCallerMayNotKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherLoaded(f -> f.id().equals(CHAT) ? 200 * MB : 400 * MB);   // with it pinned, 0.1 GB of the 0.5 GB cap is free
        assertEquals(200, sendAs("POST", "/v1/models/" + OTHER + "/pin", null, "admin").statusCode());

        var r = sendAs("POST", "/v1/models/" + CHAT + "/pin", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        assertEquals(CHAT + " can't be pinned: it needs 0.2 GB, and 0.1 GB of the 0.5 GB pin cap is free. Unpin a model "
                + "first, or raise the pin cap", get(json(r), "error", "message"));

        var told = sendAs("POST", "/v1/models/" + CHAT + "/pin", null, "admin");
        assertEquals(409, told.statusCode(), told.body());
        assertTrue(((Map<?, ?>) json(told)).containsKey("pin_cap_bytes"), told.body());
        assertToldWithout(told, r, OTHER, ": " + OTHER + " (pinned, 0.4 GB) holds it", "");
    }

    /**
     * A video job's clip, made after its request ended, that doesn't fit beside a pinned model fails the job with the
     * same 409, told as its call: the job's error names no model its caller may not know of.
     */
    @Test void aVideoJobsMemoryErrorNamesNoModelItsCallerMayNotKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherLoaded(f -> f.id().equals(OTHER) ? 400 * MB : 700 * MB);
        assertEquals(200, sendAs("POST", "/v1/models/" + OTHER + "/pin", null, "admin").statusCode());   // not evicted
        // going over the budget would leave the machine under its 4 GiB floor: refused, not let over
        Files.writeString(dir.resolve("machine/proc/meminfo"), "MemTotal: " + (16L << 20) + " kB\nMemAvailable: "
                + ((4L << 20) + 100 * 1024) + " kB\n");
        var r = sendAs("POST", "/v1/videos", "{\"model\": \"" + VIDEO + "\", \"prompt\": \"a kiln\", \"frames\": 9}",
                "alice");
        assertEquals(200, r.statusCode(), r.body());
        String id = (String) get(json(r), "id");
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        HttpResponse<String> job;
        do {
            job = sendAs("GET", "/v1/videos/" + id, null, "alice");
            Thread.sleep(20);
        } while (!"failed".equals(get(json(job), "status")) && System.nanoTime() < deadline);
        assertEquals("insufficient_memory", get(json(job), "error", "code"), job.body());
        assertFalse(job.body().contains(OTHER), "names the hidden model: " + job.body());
    }

    /**
     * An explicit load that unloads a model to make room (#733) logs which, naming only what its caller may know of, as
     * its report and a 409's holders do: alice's load unloads {@link #OTHER}, hidden from her, and the log doesn't name
     * it; the admin's, the same unload, does.
     */
    @Test void anExplicitLoadsUnloadsAreLoggedOnlyAsItsCallerMayKnowOfThem() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        for (String caller : List.of("alice", "admin")) {
            otherLoaded(f -> 600 * MB);   // 600 MB each: the two don't fit the 1 GB budget together
            logged.clear();
            var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, caller);
            assertEquals(200, r.statusCode(), r.body());
            assertFalse(engines.runtime().pool().entries().stream().anyMatch(e -> e.loaded()
                    && e.key().equals(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER))),
                    caller + ": the idle one was unloaded for it");
            boolean named = logged.stream().anyMatch(l -> l.contains("unloaded " + OTHER));
            assertEquals(caller.equals("admin"), named, caller + ": " + logged);
            assertEquals(200, sendAs("POST", "/v1/models/" + CHAT + "/unload", null, "admin").statusCode());
        }
    }

    /** With rules that hide nothing from the caller, the 409 is what it was, byte for byte. */
    @Test void aMemoryErrorHidingNothingIsAsItWas() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherPinned(f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB);
        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(MAIN_409, r.body());
    }

    /** With no rules, the 409 is what it was, byte for byte. */
    @Test void aMemoryErrorWithNoRulesIsAsItWas() throws Exception {
        filesOfTheirOwn();
        start(b -> b);
        fake.extra = f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB;
        assertEquals(200, send("POST", "/v1/models/" + OTHER + "/pin", null, null).statusCode());
        lowOnMemory();
        var r = send("POST", "/v1/models/" + CHAT + "/load", null, null);
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(MAIN_409, r.body());
    }

    /**
     * With one holder the caller may know of and one it may not, only the first is listed, as whole as before, and the
     * message names it alone, said as the pool says one holder.
     */
    @Test void aMemoryErrorListsOnlyTheHoldersItsCallerMayKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherPinned(f -> f.id().equals(CHAT) ? 600 * MB : f.id().equals(OTHER) ? 300 * MB : 200 * MB, THIRD);

        var all = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "admin");
        assertEquals(409, all.statusCode(), all.body());
        assertEquals(2, ((List<?>) get(json(all), "holders")).size(), all.body());
        Object third = ((List<?>) get(json(all), "holders")).stream().filter(h -> THIRD.equals(get(h, "id"))).findFirst()
                .orElseThrow();

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(List.of(third), get(json(r), "holders"), "the one she may know of, whole");
        String heldAll = ": " + OTHER + " (pinned, 0.3 GB), " + THIRD + " (pinned, 0.2 GB) hold it";
        assertToldWithout(all, r, OTHER, heldAll, ": " + THIRD + " (pinned, 0.2 GB) holds it");
    }

    /**
     * A caller refused {@code observe} and the {@code info} of one of two holders gets the 409 without the totals, which
     * lists only the holder it may know of: {@code visible_holders_bytes} is that one's size alone, and neither the
     * body nor its message names the hidden one or tells its size. Recorded failed, as a 409 is, with both decisions.
     */
    @Test void aMemoryErrorWithoutTheTotalsListsAndSumsOnlyTheHoldersItsCallerMayKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        decide = (c, a) -> c.name().equals("alice") && (a.kind().equals("observe")
                || a.kind().equals("info") && a.model().equals(OTHER)) ? Decision.refuse("not yours") : Decision.allow();
        otherPinned(f -> f.id().equals(CHAT) ? 600 * MB : f.id().equals(OTHER) ? 300 * MB : 200 * MB, THIRD);
        var all = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "admin");
        assertEquals(409, all.statusCode(), all.body());
        assertEquals(2, ((List<?>) get(json(all), "holders")).size(), all.body());
        Object third = ((List<?>) get(json(all), "holders")).stream().filter(h -> THIRD.equals(get(h, "id"))).findFirst()
                .orElseThrow();

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertFalse(r.body().contains(OTHER), "names the hidden model: " + r.body());
        Map<String, Object> body = object(r);
        for (String total : ProviderEnginesTest.TOTALS) assertFalse(body.containsKey(total), total + ": " + r.body());
        assertEquals(List.of(third), body.get("holders"), "the one she may know of, whole");
        assertEquals(((Number) get(third, "resident_bytes")).longValue(),
                ((Number) body.get("visible_holders_bytes")).longValue(), "the hidden holder's size left out");
        assertEquals("budget", body.get("limit"));
        assertEquals("the model needs 0.6 GB, more than is free for it now; the models listed hold 0.2 GB. Unload or "
                + "unpin one first", ((Map<?, ?>) body.get("error")).get("message"));
        Event e = recordOf("alice", 409, CHAT);
        assertEquals(Event.Outcome.FAILED, e.outcome(), "a 409, not a refusal by the rules");
        assertTrue(e.actions().stream().anyMatch(a -> a.kind().equals("observe")), e.actions().toString());
        assertTrue(e.actions().stream().anyMatch(a -> a.kind().equals("info") && a.model().equals(OTHER)),
                e.actions().toString());
        assertEquals(Map.of(), handed.moreThanOnce(), "no action handed twice: " + asked);
    }

    /**
     * A message in which the part naming the holders isn't found (worded otherwise than the pool words it) is said
     * again naming no holder, rather than risk one hidden; with every holder shown, it is as it is.
     */
    @Test void aMemoryErrorWordedOtherwiseNamesNoHolder() {
        var hidden = new org.fornax4j.api.NoRoomException.Holder(OTHER, 600 * MB, false, false);
        var shown = new org.fornax4j.api.NoRoomException.Holder(THIRD, 300 * MB, true, false);
        String message = "worded otherwise: " + OTHER + " and " + THIRD;
        assertEquals(CHAT + " doesn't fit in memory just now",
                ApiError.named(CHAT, message, false, List.of(hidden, shown), List.of(shown)));
        assertEquals(message, ApiError.named(CHAT, message, false, List.of(hidden, shown), List.of(hidden, shown)));
    }

    /**
     * A holder the policy fails to decide on is hidden too, as one refused is: the 409 stays a 409, not the 503 the
     * failure is elsewhere, and names it nowhere. The failure is no refusal: the request is recorded as failed.
     */
    @Test void aMemoryErrorHidesAHolderThePolicyFailsToDecideOn() throws Exception {
        filesOfTheirOwn();
        withRules();
        decide = (c, a) -> {
            if (c.name().equals("alice") && a.kind().equals("info") && a.model().equals(OTHER))
                throw new IllegalStateException("down");
            return Decision.allow();
        };
        otherPinned(f -> f.id().equals(CHAT) ? 700 * MB : 400 * MB);

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertFalse(r.body().contains(OTHER), "names the undecided model: " + r.body());
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        assertEquals(1073741824L, ((Number) get(json(r), "budget_bytes")).longValue(), "the figures stay: " + r.body());
        assertEquals(Event.Outcome.FAILED, recordOf("alice", 409, CHAT).outcome());
    }

    /**
     * Once the policy fails on one holder, no more are decided on: each would wait for the policy as long, so every
     * holder after it is hidden unasked. A refusal of one, though, leaves the rest to be decided on and listed.
     */
    @Test void aMemoryErrorDecidesOnNoMoreHoldersOnceThePolicyFails() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherPinned(f -> f.id().equals(CHAT) ? 600 * MB : f.id().equals(OTHER) ? 300 * MB : 200 * MB, THIRD);
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        boolean[] fails = {true};
        decide = (c, a) -> {
            if (!c.name().equals("alice") || !a.kind().equals("info")) return Decision.allow();
            asked.add(a.model());
            if (!a.model().equals(OTHER)) return Decision.allow();
            if (fails[0]) throw new IllegalStateException("down");
            return Decision.refuse("not yours");
        };

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(List.of(), get(json(r), "holders"), "the one it failed on, and the one after: " + r.body());
        assertEquals(List.of(OTHER), asked, "the largest holder first, then no more");

        fails[0] = false;
        asked.clear();
        var refused = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, refused.statusCode(), refused.body());
        assertEquals(THIRD, get(json(refused), "holders", 0, "id"), "decided on after a refusal: " + refused.body());
        assertEquals(List.of(OTHER, THIRD), asked);
    }

    /**
     * With an allowed-models file and no policy, a holder the file doesn't list is hidden from the 409 too, and the
     * request is recorded as failed. The server's own work is held to the file, so such a holder is one the pool holds
     * without a model kept for its key (here put in the pool past the gate), which is hidden unasked. And the file's
     * refusal, found deciding whether the caller may know of a model, hides it and is no refusal of the call; the same
     * action asked by the request after is one, its action in the record once, as {@link Access#check} enters it.
     */
    @Test void aMemoryErrorNamesNoModelTheAllowedModelsFileLeavesOut() throws Exception {
        start(b -> b.allowedModels(allowed(CHAT + "\n"))
                .plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").recordFrom("rules"));
        fake.extra = f -> 700 * MB;
        // pinned: an idle one would be unloaded for the load (#733)
        engines.runtime().pool().pin(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER),
                400 * MB, () -> () -> {});
        lowOnMemory();

        var r = sendAs("POST", "/v1/models/" + CHAT + "/load", null, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertFalse(r.body().contains(OTHER), "names the unlisted model: " + r.body());
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        assertEquals(1073741824L, ((Number) get(json(r), "budget_bytes")).longValue(), r.body());
        assertEquals(Event.Outcome.FAILED, recordOf("alice", 409, CHAT).outcome(), "a 409, not a refusal");

        Access access = server.access();
        String id = "file-" + System.nanoTime();
        boolean[] seen = {true, true};
        assertThrows(IllegalStateException.class, () -> access.runAs(Caller.of("alice"), id, () -> {
            Access.Call c = Access.current();
            Predicate<String> byTheFile = key -> {
                access.check(resolved(OTHER), org.fornax4j.Gate.Kind.INFO);   // the file's 403, as a holder's would be
                return true;
            };
            access.knows(byTheFile);
            seen[0] = Access.knowing().test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER));
            seen[1] = c.refused;
            throw new IllegalStateException("failed after");
        }));
        assertFalse(seen[0], "hidden by the file");
        assertFalse(seen[1], "the file's refusal of the 409's own decision is no refusal of the call");
        Event e;
        do { e = records.poll(10, TimeUnit.SECONDS); } while (e != null && !e.request().equals(id));
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.FAILED, e.outcome(), e.actions().toString());

        // the 409's first, then the request asking the same: the file's refusal, entered once, is one of the call
        String asked = "file-asked-" + System.nanoTime();
        assertThrows(IllegalStateException.class, () -> access.runAs(Caller.of("alice"), asked, () -> {
            Access.Call c = Access.current();
            access.knows(key -> {
                access.check(resolved(OTHER), org.fornax4j.Gate.Kind.INFO);
                return true;
            });
            assertFalse(Access.knowing().test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER)));
            assertFalse(c.refused, "the 409's own decision");
            var refused = assertThrows(ApiError.class, () -> access.check(resolved(OTHER), org.fornax4j.Gate.Kind.INFO));
            assertEquals(403, refused.status);
            assertTrue(c.refused, "the request's own, the action entered already");
            throw new IllegalStateException("failed after");
        }));
        do { e = records.poll(10, TimeUnit.SECONDS); } while (e != null && !e.request().equals(asked));
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.REFUSED, e.outcome(), e.actions().toString());
        assertEquals(1, e.actions().stream().filter(a -> a.kind().equals("info") && a.model().equals(OTHER)).count(),
                "entered once: " + e.actions());
    }

    /** A pool's own refusal of {@link #CHAT}, {@link #OTHER} holding what it would need, by their pool keys. */
    private static org.fornax4j.NoRoomException poolsRefusal() throws Exception {
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:" + OTHER, 60, () -> () -> {}).close();
            return assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold("CHAT:" + CHAT, 50, org.fornax4j.ModelPool.Admission.EXISTING));
        }
    }

    /**
     * A request's log line says a memory error's status as the reply's, 409, without deciding on a holder: the body it
     * would build only to read the status from asks the gate of each one ({@link Access#knowing}). Raw, and wrapped as
     * a load run on another thread throws it, which {@link ApiError#server(Throwable)} finds in the cause chain too.
     */
    @Test void theLogLineOfAMemoryErrorDecidesOnNoHolder() throws Exception {
        start(b -> b.plugin(new Rules(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Map.of())
                .callerFrom("rules").decisionFrom("rules").recordFrom("rules"));
        Access access = server.access();
        var refusal = poolsRefusal();
        for (Throwable failure : List.of(refusal, new java.util.concurrent.CompletionException(refusal))) {
            var weighed = new java.util.concurrent.atomic.AtomicInteger();
            String[] line = {null};
            int[] replied = {0};
            String id = "log-" + System.nanoTime();
            assertThrows(IllegalStateException.class, () -> access.runAs(Caller.of("alice"), id, () -> {
                access.knows(key -> {
                    weighed.incrementAndGet();
                    return true;
                });
                line[0] = ChatLog.ending(failure, null, false);
                assertEquals(0, weighed.get(), "the line decided on a holder: " + failure);
                replied[0] = ApiError.server(failure).status;
                throw new IllegalStateException("failed after");
            }));
            assertEquals("refused 409", line[0], failure.toString());
            assertEquals(409, replied[0], "the reply's status, as the line says it: " + failure);
            assertEquals(1, weighed.get(), "the reply's body weighs its holder: " + failure);
        }
    }

    /**
     * Holders whose pool keys can't be had, one each (none in the refusal's chain, or not as many as it has holders),
     * can't be weighed, so every one is hidden, whatever would be decided on them; with their keys they are weighed.
     */
    @Test void aMemoryErrorWhoseHoldersHaveNoKeysHidesThemAll() throws Exception {
        var told = poolsRefusal().told();
        for (List<String> keys : java.util.Arrays.<List<String>>asList(null, List.of(),
                List.of("CHAT:" + OTHER, "CHAT:" + THIRD))) {
            var body = ApiError.insufficientMemory(told, keys, k -> true).body();
            assertEquals(List.of(), body.get("holders"), "keys " + keys);
            assertFalse(((String) get(body, "error", "message")).contains(OTHER), "keys " + keys + ": " + body);
        }
        var body = ApiError.insufficientMemory(told, List.of("CHAT:" + OTHER), k -> true).body();
        assertEquals(OTHER, get(body, "holders", 0, "id"), "with its key: " + body);
    }

    /**
     * With every holder hidden while requests hold memory of their own, the message says what they hold as the pool
     * says it when no model holds any (": requests running hold"), not after an "and" that follows no list.
     */
    @Test void aMemoryErrorHidingEveryHolderSaysWhatRequestsHoldAsThePoolDoes() throws Exception {
        long g = 1L << 30;
        try (var pool = new org.fornax4j.ModelPool(10 * g, null); var held = pool.hold("work", 2 * g)) {
            pool.acquire("CHAT:" + OTHER, 4 * g, () -> () -> {}).close();
            var refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold("CHAT:" + CHAT, 5 * g, org.fornax4j.ModelPool.Admission.EXISTING));
            String all = (String) get(ApiError.insufficientMemory(refused, k -> true).body(), "error", "message");
            String part = ": " + OTHER + " (loaded, 4 GB) holds it, and requests running hold 2 GB";
            assertTrue(all.contains(part), all);
            assertEquals(all.replace(part, ": requests running hold 2 GB"),
                    get(ApiError.insufficientMemory(refused, k -> false).body(), "error", "message"));
        }
    }

    /**
     * The budget's message with two holders while requests hold memory, each hidden in turn and both: the message the
     * pool words for the holders shown alone, byte for byte, the "and" before what requests hold kept while one is
     * named; the body's holders the shown ones.
     */
    @Test void aMemoryErrorHidingSomeHoldersWhileRequestsHoldMemoryIsWordedAsThePoolWordsIt() throws Exception {
        long g = 1L << 30;
        try (var pool = new org.fornax4j.ModelPool(10 * g, null, 0, 10 * g); var held = pool.hold("work", g)) {
            pool.acquire("CHAT:" + OTHER, 4 * g, () -> () -> {}).close();
            pool.acquire("CHAT:" + THIRD, 3 * g, () -> () -> {}).close();
            var refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold("CHAT:" + CHAT, 5 * g, org.fornax4j.ModelPool.Admission.EXISTING));
            String start = CHAT + " needs 5 GB; 2 GB of the 10 GB budget is free", end = " of their own. Nothing is"
                    + " unloaded to make room for a request's own memory where models load only when told to: unload"
                    + " or unpin a model first, or raise the budget";
            Map<Predicate<String>, List<Object>> said = new java.util.LinkedHashMap<>();
            said.put(k -> true, List.of(": " + OTHER + " (loaded, 4 GB), " + THIRD + " (loaded, 3 GB) hold it, and "
                    + "requests running hold 1 GB", List.of(OTHER, THIRD)));
            said.put(k -> !k.endsWith(OTHER), List.of(": " + THIRD + " (loaded, 3 GB) holds it, and requests running "
                    + "hold 1 GB", List.of(THIRD)));
            said.put(k -> !k.endsWith(THIRD), List.of(": " + OTHER + " (loaded, 4 GB) holds it, and requests running "
                    + "hold 1 GB", List.of(OTHER)));
            said.put(k -> false, List.of(": requests running hold 1 GB", List.of()));
            for (var s : said.entrySet()) {
                var body = ApiError.insufficientMemory(refused, s.getKey()).body();
                assertEquals(start + s.getValue().get(0) + end, get(body, "error", "message"));
                assertEquals(s.getValue().get(1),
                        ((List<?>) body.get("holders")).stream().map(h -> get(h, "id")).toList());
            }
        }
    }

    /**
     * The pin cap's message, which names only the pinned holders: one of two pinned hidden is said as the pool says
     * one; both, as it says none; an unpinned holder hidden leaves the message as it is, byte for byte, and only its
     * holders without it.
     */
    @Test void aPinCapsMemoryErrorHidingSomeHoldersIsWordedAsThePoolWordsIt() throws Exception {
        long g = (1L << 30) / 10;   // tenths of a GB: a pin is weighed against the machine's free memory too
        try (var pool = new org.fornax4j.ModelPool(20 * g, null, 0, 8 * g)) {
            pool.pin("CHAT:" + OTHER, 4 * g, () -> () -> {});
            pool.pin("CHAT:" + THIRD, 3 * g, () -> () -> {});
            pool.acquire("CHAT:" + VAD, 2 * g, () -> () -> {}).close();
            var refused = assertThrows(org.fornax4j.NoRoomException.class,
                    () -> pool.pin("CHAT:" + CHAT, 2 * g, () -> () -> {}));
            String start = CHAT + " can't be pinned: it needs 0.2 GB, and 0.1 GB of the 0.8 GB pin cap is free",
                    end = ". Unpin a model first, or raise the pin cap";
            String both = ": " + OTHER + " (pinned, 0.4 GB), " + THIRD + " (pinned, 0.3 GB) hold it";
            Map<Predicate<String>, List<Object>> said = new java.util.LinkedHashMap<>();
            said.put(k -> true, List.of(both, List.of(OTHER, THIRD, VAD)));
            said.put(k -> !k.endsWith(VAD), List.of(both, List.of(OTHER, THIRD)));
            said.put(k -> !k.endsWith(OTHER),
                    List.of(": " + THIRD + " (pinned, 0.3 GB) holds it", List.of(THIRD, VAD)));
            said.put(k -> k.endsWith(VAD), List.of("", List.of(VAD)));
            said.put(k -> false, List.of("", List.of()));
            for (var s : said.entrySet()) {
                var body = ApiError.insufficientMemory(refused, s.getKey()).body();
                assertEquals(start + s.getValue().get(0) + end, get(body, "error", "message"));
                assertEquals(s.getValue().get(1),
                        ((List<?>) body.get("holders")).stream().map(h -> get(h, "id")).toList());
                assertEquals(8 * g, ((Number) body.get("pin_cap_bytes")).longValue(), body.toString());
            }
        }
    }

    /**
     * A key that names no use ({@link org.fornax4j.LocalModels#key}: a use, a colon, an id), or one the pool holds no
     * decision for, is hidden: no model is told of without the gate's yes on it. The model's own key is decided on.
     */
    @Test void aKeyNamingNoUseIsHidden() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherLoaded(f -> 100 * MB);
        boolean[] known = new boolean[3];
        server.access().runAs(Caller.of("alice"), null, () -> {
            var knowing = Access.knowing();
            known[0] = knowing.test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER));
            known[1] = knowing.test(OTHER);
            known[2] = knowing.test("NOT_A_USE:" + OTHER);
        });
        assertArrayEquals(new boolean[] {true, false, false}, known);
    }

    /**
     * A loaded model another name shares (the same files) is decided on as the name the 409 tells it by, the one
     * that loaded it, never as the other: a caller who may know of {@link #CHAT} but not {@link #OTHER} isn't told
     * of {@link #OTHER} for {@link #CHAT}'s model, kept for the same pool key, whichever was decided on last.
     */
    @Test void aSharedLoadIsDecidedOnAsTheNameItIsToldBy() throws Exception {
        withRules();
        otherHiddenFromAlice();
        for (String id : List.of(OTHER, CHAT, OTHER))   // OTHER's decision then the last used, CHAT's first
            assertEquals(200, sendAs("POST", "/v1/models/" + id + "/load", null, "admin").statusCode());
        boolean[] known = {true};
        server.access().runAs(Caller.of("alice"), null, () -> known[0] = Access.knowing()
                .test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER)));
        assertFalse(known[0], "told of by the other name's decision");
    }

    /**
     * A refusal for want of memory that escapes a route, rather than one the route tells, is told as its call too, the
     * call bound again for it: it names no model its caller may not know of.
     */
    @Test void aMemoryErrorEscapingTheRoutesNamesNoModelItsCallerMayNotKnowOf() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherHiddenFromAlice();
        otherLoaded(f -> 100 * MB);
        fake.failure = poolsRefusal();   // thrown from the engine's run, out of the route
        var r = chatAs(CHAT, "alice");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertFalse(r.body().contains(OTHER), "names the hidden model: " + r.body());
        assertEquals(List.of(), get(json(r), "holders"), r.body());
        var told = chatAs(CHAT, "admin");
        assertEquals(OTHER, get(json(told), "holders", 0, "id"), "to a caller who may know of it: " + told.body());
    }

    /**
     * The server's own work hides nothing from itself: its errors go to its log, for whoever runs the server. A
     * caller's call, run the same way, has its holders decided on.
     */
    @Test void theServersOwnWorkIsToldEveryHolder() throws Exception {
        withRules();
        Access access = server.access();
        boolean[] hides = {true, false};
        access.runAs(Access.SERVER, null, () -> hides[0] = Access.knowing() != null);
        access.runAs(Caller.of("alice"), null, () -> hides[1] = Access.knowing() != null);
        assertFalse(hides[0], "the server's own work");
        assertTrue(hides[1], "a caller's");
    }

    /**
     * The 409's own decisions on its holders leave the call's refusals alone, on its own thread only: another thread of
     * the same call (a stream's model thread) refused while one is made is still a refusal, and the call is recorded so.
     */
    @Test void aRefusalOnAnotherThreadWhileTheHoldersAreDecidedOnIsKept() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherLoaded(f -> 100 * MB);   // a holder: what the 409 decides on
        var asking = new CountDownLatch(1);
        var refusedThere = new CountDownLatch(1);
        decide = (c, a) -> {
            if (!c.name().equals("alice")) return Decision.allow();
            if (a.kind().equals("info") && a.model().equals(OTHER)) {
                asking.countDown();
                try { assertTrue(refusedThere.await(10, TimeUnit.SECONDS), "refused on the other thread"); }
                catch (InterruptedException x) { throw new IllegalStateException(x); }
                return Decision.refuse("not yours");
            }
            return a.model().equals(THIRD) ? Decision.refuse("nor this") : Decision.allow();
        };
        Access access = server.access();
        String id = "race-" + System.nanoTime();
        boolean[] known = {true};
        assertThrows(IllegalStateException.class, () -> access.runAs(Caller.of("alice"), id, () -> {
            Access.Call c = Access.current();
            Thread other = Thread.ofPlatform().start(() -> {
                try { assertTrue(asking.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException x) { throw new IllegalStateException(x); }
                try { org.fornax4j.internal.CallScope.run(c.bound(), () -> access.check(resolved(THIRD), org.fornax4j.Gate.Kind.RUN)); }
                catch (ApiError e) { /* refused, as asked */ }
                refusedThere.countDown();
            });
            known[0] = Access.knowing().test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER));
            try { other.join(10_000); }
            catch (InterruptedException x) { throw new IllegalStateException(x); }
            throw new IllegalStateException("failed after");
        }));
        assertFalse(known[0], "hidden from her");
        Event e;
        do { e = records.poll(10, TimeUnit.SECONDS); } while (e != null && !e.request().equals(id));
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.REFUSED, e.outcome(), "refused on the other thread: " + e.actions());
    }

    /**
     * A refusal is marked where {@link Access#check} gives a decision to its caller, not where it is made: a decision
     * kept for the rest of the call counts as its first use did not. Decided first for the 409's holders, and refused
     * there unmarked, the same decision asked by the request itself is a refusal of the call, from what was kept. And a
     * request's refusal first stays one when the 409 then asks the same, which still hides the model. The 409 asks the
     * action the request does ({@link org.fornax4j.LocalRuntime#mayInform}, on the model kept for its pool key), so
     * each reaches the policy once, whichever asks first ({@link PolicyCalls}).
     */
    @Test void aKeptDecisionIsARefusalWhereverItIsAskedFrom() throws Exception {
        filesOfTheirOwn();
        withRules();
        otherLoaded(f -> 100 * MB);   // holders: what the 409 decides on
        assertEquals(200, sendAs("POST", "/v1/models/" + THIRD + "/load", null, "admin").statusCode());
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        decide = (c, a) -> {
            if (!c.name().equals("alice") || !a.kind().equals("info")) return Decision.allow();
            asked.incrementAndGet();
            return Decision.refuse("not yours");
        };
        Access access = server.access();
        String id = "kept-" + System.nanoTime();
        assertThrows(IllegalStateException.class, () -> access.runAs(Caller.of("alice"), id, () -> {
            Access.Call c = Access.current();
            // the 409's first: refused and kept, no refusal of the call
            assertFalse(Access.knowing().test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, OTHER)));
            assertFalse(c.refused, "the 409's own decision");
            var refused = assertThrows(ApiError.class, () -> access.check(resolved(OTHER), org.fornax4j.Gate.Kind.INFO));
            assertEquals(403, refused.status);
            assertTrue(c.refused, "the request's own, from what was kept");
            // the request's first: the 409 asking the same leaves it refused, and the model hidden
            var third = assertThrows(ApiError.class, () -> access.check(resolved(THIRD), org.fornax4j.Gate.Kind.INFO));
            assertEquals(403, third.status);
            assertFalse(Access.knowing().test(org.fornax4j.LocalModels.key(org.fornax4j.api.Capability.CHAT, THIRD)));
            assertTrue(c.refused, "still refused");
            throw new IllegalStateException("failed after");
        }));
        assertEquals(2, asked.get(), "each decided once in the call, then kept");
        assertEquals(Map.of(), handed.moreThanOnce(), "each action handed to the policy once: " + this.asked);
        Event e;
        do { e = records.poll(10, TimeUnit.SECONDS); } while (e != null && !e.request().equals(id));
        assertNotNull(e, "recorded");
        assertEquals(Event.Outcome.REFUSED, e.outcome(), e.actions().toString());
    }

    // ---- the client label (#1450) ----

    /** {@code method} on {@code path} for {@code caller}, with each {@code Fornax4j-Client} value given. */
    private HttpResponse<String> sendLabelled(String method, String path, String json, String caller, String... labels)
            throws Exception {
        var r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) r.header("Content-Type", "application/json");
        r.header("X-Caller", caller);
        for (String label : labels) r.header("Fornax4j-Client", label);
        return http.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String CHAT_BODY = "{\"model\": \"" + CHAT + "\", \"messages\": [{\"role\": \"user\", "
            + "\"content\": \"Hi\"}]}";

    /** A registered app's id, named in its request's header, reaches the recorder as the request's Event.client. */
    @Test void aRegisteredAppsLabelReachesTheRecord() throws Exception {
        withRules();
        assertEquals(200, sendLabelled("POST", "/v1/clients", "{\"id\": \"org.example.app\", \"name\": \"App\", "
                + "\"versions\": \"0.4\"}", "alice").statusCode());
        assertEquals(200, sendLabelled("POST", "/v1/chat/completions", CHAT_BODY, "alice", "org.example.app").statusCode());
        Event e = recordOf("alice", 200, CHAT);
        assertEquals("org.example.app", e.client());
        assertEquals(200, sendLabelled("POST", "/v1/chat/completions", CHAT_BODY, "alice").statusCode());
        assertNull(recordOf("alice", 200, CHAT).client(), "none named");
    }

    /**
     * {@code GET /v1/clients} lists the apps registered to a caller that may observe the server, and none to one that
     * may not: the apps are other callers' too. Registering needs no observe.
     */
    @Test void theAppsAreListedOnlyToAnObserver() throws Exception {
        withRules();
        decide = (c, a) -> a.kind().equals("observe") ? Decision.refuse("not an operator") : Decision.allow();
        assertEquals(200, sendLabelled("POST", "/v1/clients", "{\"id\": \"org.example.app\", \"name\": \"App\", "
                + "\"versions\": \"0.4\"}", "alice").statusCode());
        var r = sendAs("GET", "/v1/clients", null, "alice");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(), object(r).get("clients"), "not an observer");
        decide = (c, a) -> Decision.allow();
        var listed = org.fornax4j.api.internal.Json.list(object(sendAs("GET", "/v1/clients", null, "alice")).get("clients"));
        assertEquals(1, listed.size(), listed.toString());
        assertEquals("org.example.app", ((Map<?, ?>) listed.getFirst()).get("id"));
    }

    /**
     * An id not registered, garbage, or the header sent twice gives a null client, and none of it is logged: a label is
     * only ever a registered id.
     */
    @Test void anyOtherLabelGivesNoClientAndIsntLogged() throws Exception {
        withRules();
        sendLabelled("POST", "/v1/clients", "{\"id\": \"org.example.app\", \"name\": \"App\", \"versions\": \"0.4\"}",
                "alice");
        assertEquals(200, sendLabelled("POST", "/v1/chat/completions", CHAT_BODY, "alice", "org.example.unknown-mark")
                .statusCode());
        assertNull(recordOf("alice", 200, CHAT).client(), "not registered");
        assertEquals(200, sendLabelled("POST", "/v1/chat/completions", CHAT_BODY, "alice", "<garbage mark>").statusCode());
        assertNull(recordOf("alice", 200, CHAT).client(), "garbage");
        assertEquals(200, sendLabelled("POST", "/v1/chat/completions", CHAT_BODY, "alice", "org.example.app",
                "org.example.app").statusCode());
        assertNull(recordOf("alice", 200, CHAT).client(), "sent twice");
        assertFalse(String.join("\n", logged).contains("mark"), logged.toString());
    }
}
