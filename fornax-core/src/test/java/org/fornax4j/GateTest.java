package org.fornax4j;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.Message;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A {@link Gate} on a runtime: none changes nothing; with one, two names for the same files share one loaded model and
 * one decision each on equal values, a model resolved to new content never leases the older load, a file changed
 * between its decision and its lease is refused, and a model no decision found is never leased. Against a Hub on
 * localhost ({@link FakeHub}), with a stub engine, on the CPU.
 */
class GateTest {
    static final String REPO = GateCoverageTest.REPO, FILE = GateCoverageTest.FILE, REF = GateCoverageTest.REF;

    @TempDir Path dir;
    FakeHub fake;
    final SharedState shared = new SharedState();
    LocalRuntime runtime;
    /** What the test's one gate decides as now: {@link #gate} sets it. */
    volatile Gate rules;

    /**
     * The runtime's gate deciding as {@code g} from now on: the first sets the gate ({@link LocalRuntime#gate(Gate)}),
     * which is set once; each after changes what that gate decides, as a host's rules may change.
     */
    void gate(Gate g) {
        boolean first = rules == null;
        rules = g;
        if (first) runtime.gate((model, kind) -> rules.check(model, kind));
    }
    GateCoverageTest.Stub provider;
    final List<Resolved> decided = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
        runtime = runtime(hub, List.of());
        shared.get(LocalRuntime.class, () -> runtime);
        provider = new GateCoverageTest.Stub(shared);
    }

    /** A runtime over {@code hub}, on the CPU, started with {@code models} ({@link LocalRuntime#warm}). */
    static LocalRuntime runtime(FornaxHub hub, List<String> models) {
        return new LocalRuntime(new LocalRuntime.Settings(hub, 1L << 30, 1L << 29, null, 2048, 1, models, true,
                LocalRuntime.Loading.ON_REQUEST, Map.of(), Map.of(), LocalModels.Wording.IN_PROCESS, PullListener.NONE,
                s -> {}), MadeUp.roomy());
    }

    @AfterEach void stop() {
        provider.close();
        shared.close();
        fake.close();
    }

    /** The reference, in the cache as the Hub's tools lay it out: a blob named for its hash, linked from its snapshot. */
    Path cachedReference() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096);
        return ResolvedTest.cached(dir.resolve("hf"), REPO, "c".repeat(40), FILE, content, ResolvedTest.sha256(content));
    }

    void chat(String name) { ((Chat) provider.open(name)).chat(List.of(Message.user("hi"))); }

    /** A gate that lets everything through, keeping what it decided on, and asking each file's SHA-256, as a rule might. */
    void gateHashing() {
        gate((model, kind) -> {
            decided.add(model);
            model.files().forEach(Resolved.File::sha256);
        });
    }

    /** Without a gate, nothing is resolved, hashed or asked of the Hub, and each model is keyed by its name, as before. */
    @Test void noGateChangesNothing() throws Exception {
        cachedReference();
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        chat(REF);
        chat(local.toString());
        runtime.manage(REF, LocalProvider.Action.PIN);
        runtime.sizes(local.toString(), Capability.CHAT);
        runtime.load(runtime.models().find(local.toString(), Capability.CHAT, false));   // found without the runtime: no decision needed
        assertEquals(0, runtime.models().hashes().hashed(), "nothing hashed");
        assertEquals(0, fake.requests(), "nothing asked of the Hub: both on disk");
        assertEquals(java.util.Set.of(LocalModels.key(Capability.CHAT, REF), LocalModels.key(Capability.CHAT, local.toString())),
                runtime.pool().entries().stream().map(ModelPool.Entry::key).collect(java.util.stream.Collectors.toSet()),
                "keyed by name");

        // a gate set now would come after uses with none: it is refused, and nothing changes
        assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        chat(local.toString());
        assertEquals(0, runtime.models().hashes().hashed());
    }

    /** A gate is set once, for the runtime's life: none is no gate, and a second is refused. */
    @Test void aGateIsSetOnce() {
        assertThrows(NullPointerException.class, () -> runtime.gate(null), "none is no gate to set");
        runtime.gate((model, kind) -> {});
        var e = assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        assertTrue(e.getMessage().contains("set already"), e.getMessage());
        assertTrue(runtime.gated());
    }

    /**
     * A runtime asked anything with no gate takes none after, though nothing it loaded is loaded any more: what it found
     * then was found with no decision. Finding a model for a call is enough.
     */
    @Test void aRuntimeUsedWithNoGateTakesNone() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        chat(local.toString());
        runtime.manage(local.toString(), LocalProvider.Action.UNLOAD);
        var e = assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        assertTrue(e.getMessage().contains("used with no gate"), e.getMessage());
        assertFalse(runtime.gated());

        LocalRuntime listed = runtime(runtime.settings().hub(), List.of());
        try {
            listed.forCall(local.toString(), Capability.CHAT);
            assertThrows(IllegalStateException.class, () -> listed.gate((model, kind) -> {}));
        } finally { listed.close(); }
    }

    /**
     * A pin or a lease through the runtime's models ({@link LocalModels#pin}, {@link LocalModels#lease}) is a use: a gate
     * is not set after it, so that a model loaded with no decision is never leased under one.
     */
    @Test void aPinOrLeaseThroughItsModelsIsAUse() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        Found f = runtime.models().find(local, Capability.CHAT, false);
        runtime.models().pin(f, 0, 1, x -> () -> {});
        var e = assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        assertTrue(e.getMessage().contains("used with no gate"), e.getMessage());
        assertEquals(1, runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).count(), "pinned as with none");

        LocalRuntime leased = runtime(runtime.settings().hub(), List.of());
        try {
            try (var lease = leased.models().lease(leased.models().find(local, Capability.CHAT, false), 0, 1,
                    x -> () -> {})) {
                assertNotNull(lease);
            }
            assertThrows(IllegalStateException.class, () -> leased.gate((model, kind) -> {}));
        } finally { leased.close(); }
    }

    /**
     * A header read before a gate (a model's facts and GGUF, a model opened, a size where no provider runs the use) is
     * no use: a gate is set after it, and decides on the model before it is read again or leased, a model opened before
     * it included.
     */
    @Test void aGateIsSetAfterHeaderReads() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        assertNotNull(runtime.facts(local, Capability.CHAT));
        assertTrue(runtime.models().gguf(local, Capability.CHAT).isPresent());
        assertEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes(local, Capability.IMAGE));
        Chat opened = (Chat) provider.open(local);
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> kinds.add(kind));
        assertTrue(runtime.gated());
        runtime.facts(local, Capability.CHAT);
        opened.chat(List.of(Message.user("hi")));
        assertEquals(List.of(Gate.Kind.INFO, Gate.Kind.RUN), kinds);
        assertEquals(1, provider.loaded.size());
    }

    /**
     * {@code path}, on a runtime asked nothing before it, trying to set a gate as it leases its model (after what it found
     * with no gate, and before the pool), and once it is done: refused each time, so that what it found with no decision
     * never loads, nor is lent or pinned, under a gate. It goes on as with none: its model loaded under its name.
     */
    static void noGateOnceUnderWay(LocalRuntime on, GateCoverageTest.Stub stub, String model, Runnable path) {
        List<Throwable> tried = new CopyOnWriteArrayList<>();
        on.models().leasing = f -> {
            try { on.gate((m, k) -> {}); }
            catch (IllegalStateException e) { tried.add(e); return; }
            tried.add(new AssertionError("a gate was set as " + f.id() + ", found with none, was leased"));
        };
        path.run();
        on.models().leasing = f -> {};
        assertFalse(tried.isEmpty(), "leased nothing");
        tried.forEach(t -> assertInstanceOf(IllegalStateException.class, t));
        assertThrows(IllegalStateException.class, () -> on.gate((m, k) -> {}), "nor once it is done");
        assertFalse(on.gated());
        assertEquals(List.of(LocalModels.key(Capability.CHAT, model)), stub.loaded.stream().map(Found::key).distinct().toList(),
                "loaded as with no gate");
        assertEquals(0, on.models().hashes().hashed(), "nothing decided, so nothing hashed");
    }

    /** {@link #noGateOnceUnderWay}: a call. */
    @Test void noGateIsSetUnderACall() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        noGateOnceUnderWay(runtime, provider, local, () -> chat(local));
    }

    /** {@link #noGateOnceUnderWay}: a host's load of a model found for a call, and a gate tried in between. */
    @Test void noGateIsSetUnderALoad() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        noGateOnceUnderWay(runtime, provider, local, () -> {
            Found f = runtime.forCall(local, Capability.CHAT);
            assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
            runtime.load(f);
        });
    }

    /** {@link #noGateOnceUnderWay}: a host's pin of a model found for a call, and a gate tried in between. */
    @Test void noGateIsSetUnderAPin() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        noGateOnceUnderWay(runtime, provider, local, () -> {
            Found f = runtime.forCall(local, Capability.CHAT);
            assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
            runtime.pin(f);
        });
        assertEquals(1, runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).count());
    }

    /** {@link #noGateOnceUnderWay}: a load and a pin by name ({@link LocalRuntime#manage}). */
    @Test void noGateIsSetUnderManage() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        noGateOnceUnderWay(runtime, provider, local, () -> {
            runtime.manage(local, LocalProvider.Action.LOAD);
            runtime.manage(local, LocalProvider.Action.PIN);
        });
    }

    /** {@link #noGateOnceUnderWay}: the models a runtime starts with, loaded by {@link LocalRuntime#warm}. */
    @Test void noGateIsSetUnderWarm() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        SharedState state = new SharedState();
        LocalRuntime started = runtime(runtime.settings().hub(), List.of(local));
        state.get(LocalRuntime.class, () -> started);
        var stub = new GateCoverageTest.Stub(state);
        try { noGateOnceUnderWay(started, stub, local, started::warm); }
        finally {
            stub.close();
            state.close();
        }
    }

    /** {@link #noGateOnceUnderWay}: a call's own pin of a model its host keeps pinned, and a gate tried as it is asked. */
    @Test void noGateIsSetUnderACallsOwnPin() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        List<Throwable> asked = new CopyOnWriteArrayList<>();
        runtime.savedPins(id -> {
            assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
            return asked.add(new Throwable());
        });
        noGateOnceUnderWay(runtime, provider, local, () -> chat(local));
        assertFalse(asked.isEmpty(), "its pin asked about");
        assertEquals(1, runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).count(), "pinned by the call");
    }

    /**
     * A call's pin of a model its host keeps pinned is decided where it pins it: not again once the model is pinned,
     * loaded and well, which a pin would leave as it is; the call's own use is decided each time.
     */
    @Test void aCallDecidesNoPinOfAModelPinnedAlready() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> kinds.add(kind));
        runtime.savedPins(id -> true);
        chat(local);
        assertEquals(1, runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).count(), "pinned by the call");
        assertEquals(1, kinds.stream().filter(k -> k == Gate.Kind.PIN).count(), kinds.toString());
        chat(local);
        assertEquals(1, kinds.stream().filter(k -> k == Gate.Kind.PIN).count(), "not decided again: " + kinds);
        assertEquals(2, kinds.stream().filter(k -> k == Gate.Kind.RUN).count(), kinds.toString());
    }

    /**
     * A pin its host doesn't apply leaves a model pinned already as it is: one whose pinned load has failed is loaded
     * again, still pinned, by a call whose pin isn't applied.
     */
    @Test void aPinNotAppliedLeavesAFailedPinnedModelPinned() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        List<java.util.concurrent.atomic.AtomicBoolean> models = new CopyOnWriteArrayList<>();
        GateCoverageTest.Stub failing = new GateCoverageTest.Stub(shared) {
            @Override protected AutoCloseable load(Found found) {
                loaded.add(found);
                var failed = new java.util.concurrent.atomic.AtomicBoolean();
                models.add(failed);
                return new FailableModel() {
                    @Override public boolean failed() { return failed.get(); }
                    @Override public void close() {}
                };
            }
        };
        try {
            gate((model, kind) -> {});
            java.util.concurrent.atomic.AtomicBoolean applied = new java.util.concurrent.atomic.AtomicBoolean(true);
            List<String> asked = new CopyOnWriteArrayList<>();
            runtime.savedPins(id -> true, id -> 0, (id, decision) -> {
                asked.add(id);
                decision.run();
                return applied.get();
            });
            ((Chat) failing.open(local)).chat(List.of(Message.user("hi")));
            assertEquals(1, runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).count(), "pinned by the call");
            models.getLast().set(true);
            applied.set(false);
            ((Chat) failing.open(local)).chat(List.of(Message.user("hi")));
            assertEquals(2, asked.size(), "decided again for the failed model: " + asked);
            assertEquals(2, failing.loaded.size(), "loaded again: " + failing.loaded);
            assertEquals(1, runtime.pool().entries().stream().filter(e -> e.pinned() && e.loaded()).count(),
                    "still pinned: " + runtime.pool().entries());
        } finally { failing.close(); }
    }

    /** A host's saved pins with any part missing are refused whole: nothing of them is set. */
    @Test void savedPinsWithAPartMissingSetsNothing() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        assertThrows(NullPointerException.class, () -> runtime.savedPins(id -> true, id -> 0, null));
        chat(local);
        assertEquals(0, runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).count(), "nothing saved as pinned");
    }

    /** A reference, and a path to its file in the Hub cache: one model, decided on alike, and loaded once. */
    @Test void twoNamesForTheSameFileShareOneLoadedModel() throws Exception {
        Path link = cachedReference();
        gate((model, kind) -> decided.add(model));
        chat(REF);
        chat(link.toString());
        assertEquals(2, decided.size());
        assertEquals(decided.get(0).identity(), decided.get(1).identity(), "the same files, decided on");
        assertEquals(1, provider.loaded.size(), "one loaded model, shared");
        assertEquals(1, runtime.pool().entries().size());
    }

    /** A file rewritten since it was loaded resolves to new content, which loads anew rather than lease the older load. */
    @Test void newContentNeverLeasesTheOlderLoad() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gateHashing();
        chat(local.toString());
        Files.write(local, InProcessDownloadTest.chatGguf(3072));
        chat(local.toString());
        assertEquals(2, provider.loaded.size(), "loaded again, for its new content");
        assertNotEquals(provider.loaded.get(0).key(), provider.loaded.get(1).key());
    }

    /** A file whose hash the gate decided on, changed before the lease, isn't leased. */
    @Test void aFileChangedBetweenItsDecisionAndItsLeaseIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gateHashing();
        Found f = runtime.forCall(local.toString(), Capability.CHAT);
        Files.write(local, InProcessDownloadTest.chatGguf(3072));
        var e = assertThrows(GateRefusedException.class, () -> runtime.load(f));
        assertTrue(e.getMessage().contains("changed"), e.getMessage());
        assertEquals(List.of(), provider.loaded);
    }

    /** With a gate, a model found around the runtime is leased by no one: not by a host's load, nor by the lookup's own lease. */
    @Test void aModelNoDecisionFoundIsNeverLeased() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gate((model, kind) -> decided.add(model));
        Found around = runtime.models().find(local.toString(), Capability.CHAT, false);
        assertThrows(GateRefusedException.class, () -> runtime.load(around));
        assertThrows(GateRefusedException.class, () -> runtime.pin(around));
        assertThrows(GateRefusedException.class, () -> runtime.models().lease(around, 0, 1, f -> (AutoCloseable) () -> {}));
        assertEquals(List.of(), decided, "nothing to decide on: it wasn't found for a decision");
        assertEquals(List.of(), provider.loaded);
    }

    /** A gate's own failure is a refusal too, so no caller takes it for something else. */
    @Test void aGatesFailureIsARefusal() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gate((model, kind) -> { throw new IllegalArgumentException("no"); });
        var e = assertThrows(GateRefusedException.class, () -> chat(local.toString()));
        assertInstanceOf(IllegalArgumentException.class, e.getCause());
        assertEquals(Gate.Kind.RUN, e.kind());
        assertEquals(403, e.status(), "a refusal, its cause carrying no status");
        assertThrows(GateRefusedException.class, () -> runtime.sizes(local.toString(), Capability.CHAT), "not UNKNOWN");
    }

    /** A text encoder in place of a model's own is decided on at each lease of the model with it, on its own file. */
    @Test void aFileInPlaceOfAModelsOwnIsDecidedOnAtEachLease() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        Path other = Files.write(dir.resolve("other.gguf"), InProcessDownloadTest.chatGguf(3072));
        gate((model, kind) -> decided.add(model));
        Found variant = runtime.forCall(local.toString(), Capability.CHAT).withFile("gguf", other);
        decided.clear();
        for (int i = 0; i < 2; i++)
            try (var lease = runtime.models().lease(variant, 0, 1, f -> (AutoCloseable) () -> {})) { assertNotNull(lease); }
        assertEquals(2, decided.size(), "one decision a lease, on the file put in place");
        assertEquals("file:" + other.toRealPath(), decided.get(0).files().getFirst().id());
        assertTrue(decided.get(0).use().isEmpty(), "a file run beside the model, decided as such");

        Path refused = other.toRealPath();
        gate((model, kind) -> { if (model.files().getFirst().onDisk().orElseThrow().equals(refused))
            throw new GateRefusedException(model, kind, "not that one"); });
        Found again = runtime.forCall(local.toString(), Capability.CHAT).withFile("gguf", other);
        assertThrows(GateRefusedException.class, () -> runtime.models().lease(again, 0, 1, f -> (AutoCloseable) () -> {}));
    }

    /** A split GGUF's later file, rewritten after its decision, is refused at the lease as its first file would be. */
    @Test void aSplitModelsLaterFileIsCheckedAtItsLease() throws Exception {
        Path first = Files.write(dir.resolve("split-00001-of-00002.gguf"), InProcessDownloadTest.chatGguf(2048));
        Path later = Files.write(dir.resolve("split-00002-of-00002.gguf"), new byte[] {1, 2, 3});
        gate((model, kind) -> decided.add(model));
        Found f = runtime.forCall(first.toString(), Capability.CHAT);
        assertEquals(2, decided.getFirst().files().size(), "both files decided on");
        Files.write(later, new byte[] {4, 5, 6, 7});
        var e = assertThrows(GateRefusedException.class, () -> runtime.load(f));
        assertTrue(e.getMessage().contains(later.getFileName().toString()), e.getMessage());
        assertEquals(List.of(), provider.loaded);
    }

    /** Files run beside a model, given to the engine by path, are the files decided on when they are given. */
    @Test void companionFilesAreCheckedWhenTheyAreGiven() throws Exception {
        var s = org.fornax4j.hub.ModelCatalog.byName("silero-vad").orElseThrow().parts().getFirst().primary();
        Path folder = dir.resolve("hf").resolve("models--" + s.repo().replace("/", "--"));
        Path copy = Files.createDirectories(folder.resolve("snapshots").resolve(s.revision())).resolve(s.file());
        Files.write(copy, "vad".getBytes());   // a copy in its snapshot, where links fail
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), s.revision());
        gateHashing();
        Resolved r = runtime.resolveCompanionForCall("silero-vad", org.fornax4j.hub.ModelSet.Kind.VAD);
        assertEquals(copy.toRealPath(), runtime.companionForCall(r).get("model").toRealPath());
        gate((model, kind) -> {});   // a gate that asks no hash: what is given is checked all the same
        Files.write(copy, "changed".getBytes());
        var e = assertThrows(GateRefusedException.class, () -> runtime.companionForCall(r));
        assertTrue(e.getMessage().contains("changed"), e.getMessage());
    }

    /** With a gate, a chat model's template is read for its traits only once INFO is decided on it: opened or listed. */
    @Test void aTemplateIsReadOnlyOnceDecidedOn() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        List<String> events = new CopyOnWriteArrayList<>();
        provider.close();
        provider = new GateCoverageTest.Stub(shared) {
            @Override public boolean readsTemplates() { return true; }
            @Override public java.util.Set<Capability> templateTraits(Path gguf) {
                events.add("read");
                return java.util.Set.of();
            }
        };
        gate((model, kind) -> events.add(kind.name()));
        provider.open(local.toString());
        assertEquals(List.of("INFO", "read"), events);

        events.clear();
        gate((model, kind) -> { throw new GateRefusedException(model, kind, "no"); });
        assertThrows(GateRefusedException.class, () -> provider.open(local.toString()));
        assertEquals(List.of(), events, "nothing read");
    }

    /**
     * A listing leaves out a chat model whose INFO the gate refuses, its template unread, and lists the rest, where the
     * provider reads templates for traits.
     */
    @Test void aListingLeavesOutAModelRefusedInfoWhereTemplatesAreRead() throws Exception {
        cachedReference();
        String other = "Some-Org/Other-GGUF";
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        ResolvedTest.cached(dir.resolve("hf"), other, "d".repeat(40), FILE, content, ResolvedTest.sha256(content));
        provider.close();
        provider = new GateCoverageTest.Stub(shared) {
            @Override public boolean readsTemplates() { return true; }
            @Override public java.util.Set<Capability> templateTraits(Path gguf) { return java.util.Set.of(); }
        };
        gate((model, kind) -> {
            if (model.files().stream().anyMatch(f -> f.repo().filter(REPO::equalsIgnoreCase).isPresent()))
                throw new GateRefusedException(model, kind, "no");
        });
        assertEquals(List.of(other + ":" + FILE), provider.models().stream().map(org.fornax4j.api.ModelInfo::id).toList());
    }

    /**
     * A listing fails with a gate that couldn't decide on a model's INFO (a 503), as a server's listing does, rather than
     * leaving the model out as one refused; a refusal its gate gives as a 403 of fornax-api's type is left out.
     */
    @Test void aListingFailsWithAGateThatCouldNotDecide() throws Exception {
        cachedReference();
        String other = "Some-Org/Other-GGUF";
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        ResolvedTest.cached(dir.resolve("hf"), other, "d".repeat(40), FILE, content, ResolvedTest.sha256(content));
        provider.close();
        provider = new GateCoverageTest.Stub(shared) {
            @Override public boolean readsTemplates() { return true; }
            @Override public java.util.Set<Capability> templateTraits(Path gguf) { return java.util.Set.of(); }
        };
        var status = new java.util.concurrent.atomic.AtomicInteger(403);
        gate((model, kind) -> {
            if (model.files().stream().anyMatch(f -> f.repo().filter(REPO::equalsIgnoreCase).isPresent()))
                throw new org.fornax4j.api.RefusedException(status.get(), "code", "no");
        });
        assertEquals(List.of(other + ":" + FILE), provider.models().stream().map(org.fornax4j.api.ModelInfo::id).toList(),
                "a refusal: left out");
        status.set(503);
        var e = assertThrows(GateRefusedException.class, () -> provider.models());
        assertTrue(e.isUndecided());
        assertEquals("code", e.code());
        assertInstanceOf(org.fornax4j.api.RefusedException.class, e.getCause());
    }

    /**
     * A model refused INFO with a download under way, by a provider that reads templates: left out of the listing, as
     * one on disk is, rather than failing it.
     */
    @Test void aListingLeavesOutADownloadRefusedInfo() throws Exception {
        fake.add(REPO, FILE, 1 << 20, true);
        fake.pauseMillis = 50;
        provider.close();
        provider = new GateCoverageTest.Stub(shared) {
            @Override public boolean readsTemplates() { return true; }
            @Override public java.util.Set<Capability> templateTraits(Path gguf) { return java.util.Set.of(); }
        };
        gate((model, kind) -> {
            if (kind == Gate.Kind.INFO) throw new GateRefusedException(model, kind, "no");
        });
        var d = runtime.download(REF);
        Exception unsettled = null;
        try {
            cachedReference();   // its file on disk by another route while the download is under way
            assertEquals(List.of(), provider.models().stream().map(org.fornax4j.api.ModelInfo::id).toList());
        } finally {
            runtime.cancel(d.set().id(), true);
            // its result settles only once the download has stopped writing, so @TempDir isn't deleted under it (#1144);
            // a wait that ends early is kept, not thrown here, so it can't replace a failed assertion above
            try {
                d.result().handle((files, failure) -> null).get(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                unsettled = e;
            }
        }
        if (unsettled != null) throw new AssertionError(unsettled instanceof InterruptedException
                ? "the wait for the cancelled download to stop was interrupted"
                : "the cancelled download didn't stop within 30 s", unsettled);
    }

    /**
     * A model's GGUF is given for its header to be read (a chat's tools checked against its template, before its call
     * is decided on) only once INFO is decided on it.
     */
    @Test void aGgufIsGivenForItsHeaderOnlyOnceDecidedOn() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> kinds.add(kind));
        assertTrue(runtime.models().gguf(local.toString(), Capability.CHAT).isPresent());
        assertEquals(List.of(Gate.Kind.INFO), kinds);

        gate((model, kind) -> { throw new GateRefusedException(model, kind, "no"); });
        assertThrows(GateRefusedException.class, () -> runtime.models().gguf(local.toString(), Capability.CHAT));
    }

    /** What is kept of decisions is bounded: decisions no lease took are let go, those of models in the pool kept. */
    @Test void decisionsKeptAreBounded() throws Exception {
        gate((model, kind) -> {});
        runtime.decisionsKept = 4;
        Path loaded = Files.write(dir.resolve("loaded.gguf"), InProcessDownloadTest.chatGguf(2048));
        chat(loaded.toString());
        Found held = runtime.forCall(loaded.toString(), Capability.CHAT);
        for (int i = 0; i < 20; i++)
            runtime.forCall(Files.write(dir.resolve("m" + i + ".gguf"), InProcessDownloadTest.chatGguf(2048 + i)).toString(),
                    Capability.CHAT);
        assertTrue(runtime.decisionsHeld() <= 4 + 1, "held " + runtime.decisionsHeld());
        runtime.load(held);   // its model is in the pool: its decision kept
    }

    /**
     * An estimate keeps nothing: a file rewritten again and again and estimated each time adds no keys, and leaves the
     * key its name leads to as it was.
     */
    @Test void anEstimateKeepsNoKeys() throws Exception {
        gate((model, kind) -> {});
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        chat(local.toString());
        String key = LocalModels.key(Capability.CHAT, local.toString());
        String leadsTo = runtime.poolKey(key);
        List<Integer> held = runtime.keysHeld();
        for (int i = 1; i <= 8; i++) {
            Files.write(local, InProcessDownloadTest.chatGguf(2048 + i));
            runtime.estimate(local.toString(), List.of(512));
            assertEquals(held, runtime.keysHeld(), "after estimate " + i);
            assertEquals(leadsTo, runtime.poolKey(key), "after estimate " + i);
        }
    }

    /**
     * The host's check ({@link LocalRuntime#loadable}) is asked of a load, a pin and an estimate, each once the gate has
     * decided on the model, and of no unpin or unload; what it throws refuses the load, with nothing loaded.
     */
    @Test void theHostsCheckIsAskedOnceTheGateDecides() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        List<String> asked = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<Found>> check =
                new java.util.concurrent.atomic.AtomicReference<>(f -> asked.add("check"));
        gate((model, kind) -> asked.add(kind.name()));
        runtime.loadable(f -> check.get().accept(f));
        runtime.manage(local, LocalProvider.Action.LOAD);
        runtime.manage(local, LocalProvider.Action.PIN);
        runtime.estimate(local, List.of(512));
        runtime.manage(local, LocalProvider.Action.UNPIN);
        runtime.manage(local, LocalProvider.Action.UNLOAD);
        assertEquals(List.of("LOAD", "check", "PIN", "check", "ESTIMATE", "check", "UNPIN", "UNLOAD"),
                asked.stream().filter(k -> !k.equals("INFO")).toList());

        check.set(f -> { throw new IllegalArgumentException("no route here runs " + f.id()); });
        var e = assertThrows(IllegalArgumentException.class, () -> runtime.manage(local, LocalProvider.Action.LOAD));
        assertTrue(e.getMessage().contains("no route here runs"), e.getMessage());
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::loaded).toList(), "nothing loaded");
    }

    /**
     * The host's check ({@link LocalRuntime#loadable}) is set once, before the runtime's first use, as a gate is: a
     * second is refused, and so is one set once the runtime has been used, with a gate or with none.
     */
    @Test void theHostsCheckIsSetOnceBeforeFirstUse() throws Exception {
        String local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString();
        assertThrows(NullPointerException.class, () -> runtime.loadable(null));
        runtime.loadable(f -> {});
        var e = assertThrows(IllegalStateException.class, () -> runtime.loadable(f -> {}));
        assertTrue(e.getMessage().contains("set already"), e.getMessage());

        for (boolean gated : new boolean[] {false, true}) {
            LocalRuntime used = runtime(runtime.settings().hub(), List.of());
            try {
                if (gated) used.gate((model, kind) -> {});
                used.forCall(local, Capability.CHAT);
                e = assertThrows(IllegalStateException.class, () -> used.loadable(f -> {}), "gated " + gated);
                assertTrue(e.getMessage().contains("used already"), e.getMessage());
            } finally { used.close(); }
        }
    }

    /** Two names sharing one loaded model: each lists it as loaded once used, and unloading either unloads it. */
    @Test void namesSharingAModelListAndUnloadItAlike() throws Exception {
        Path link = cachedReference();
        gate((model, kind) -> {});
        chat(REF);
        chat(link.toString());
        assertEquals(1, provider.loaded.size());
        assertEquals(org.fornax4j.api.ModelInfo.State.LOADED,
                runtime.info(link.toString(), Capability.CHAT, java.util.Set.of()).state(), "loaded, under its other name");
        runtime.manage(link.toString(), LocalProvider.Action.UNLOAD, 0);
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::loaded).toList(), "unloaded");
        chat(link.toString());
        runtime.manage(REF, LocalProvider.Action.UNLOAD, 0);
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::loaded).toList());
    }

    /** A file rewritten while the gate decides on it is refused: what is pinned is what the decision saw. */
    @Test void aFileRewrittenWhileDecidedOnIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gate((model, kind) -> {
            try { Files.write(local, InProcessDownloadTest.chatGguf(3072)); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        var e = assertThrows(GateRefusedException.class, () -> runtime.forCall(local.toString(), Capability.CHAT));
        assertTrue(e.getMessage().contains("changed"), e.getMessage());
    }

    /** A listing's sizes and a header read are of the files INFO was decided on: one rewritten meanwhile is refused. */
    @Test void aHeaderIsReadFromTheFilesDecidedOn() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        int[] size = {3072};
        gate((model, kind) -> {
            try { Files.write(local, InProcessDownloadTest.chatGguf(size[0]++)); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        var e = assertThrows(GateRefusedException.class, () -> runtime.sizes(local.toString(), Capability.CHAT));
        assertTrue(e.getMessage().contains("changed"), e.getMessage());
        assertThrows(GateRefusedException.class, () -> runtime.models().gguf(local.toString(), Capability.CHAT));
        assertThrows(GateRefusedException.class, () -> runtime.facts(local.toString(), Capability.CHAT));
    }

    /** A download fetches the files decided on: when the Hub offers others by then, nothing is downloaded. */
    @Test void aDownloadFetchesTheFilesDecidedOn() throws Exception {
        fake.add(REPO, FILE, InProcessDownloadTest.chatGguf(4096), true);
        gate((model, kind) -> {
            if (kind == Gate.Kind.DOWNLOAD) fake.add(REPO, FILE, InProcessDownloadTest.chatGguf(5120), true);
        });
        var e = assertThrows(org.fornax4j.hub.HubException.class, () -> runtime.download(REF));
        assertEquals(org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH, e.reason());
        assertFalse(runtime.models().downloaded(REF, Capability.CHAT), "nothing downloaded");

        gate((model, kind) -> {});   // the Hub's files as decided on: downloaded, and found by the name
        runtime.download(REF).result().get();
        assertTrue(runtime.models().downloaded(REF, Capability.CHAT));
    }

    /** A download under way is cancelled with the Hub out of reach, decided on as what its download was decided on. */
    @Test void aDownloadIsCancelledOffline() throws Exception {
        fake.add(REPO, FILE, 1 << 20, true);
        fake.hold = new java.util.concurrent.CountDownLatch(1);   // under way until cancelled: it can't fail or end first (#1447)
        List<Resolved> on = new CopyOnWriteArrayList<>();
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> {
            on.add(model);
            kinds.add(kind);
        });
        var d = runtime.download(REF);
        assertTrue(fake.held.await(10, java.util.concurrent.TimeUnit.SECONDS), "the download reached the CDN");
        fake.stopHub();
        assertSame(d, runtime.cancel(d.set().id(), true).orElseThrow());
        assertThrows(java.util.concurrent.CancellationException.class, () -> d.result().get(30, java.util.concurrent.TimeUnit.SECONDS));   // held: bounded
        assertEquals(List.of(Gate.Kind.DOWNLOAD, Gate.Kind.CANCEL), kinds);
        assertSame(on.get(0), on.get(1), "decided on what the download was decided on");
    }

    /**
     * A download that failed before its cancel, the Hub stopping before its first request, keeps its failure: the cancel
     * forgets it and returns it ({@link Downloads#cancel}), as one of a download that has stopped (#1447).
     */
    @Test void aDownloadThatFailedBeforeItsCancelKeepsItsFailure() throws Exception {
        fake.add(REPO, FILE, 1 << 20, true);
        gate((model, kind) -> {});
        runtime.downloads().listing = fake::stopHub;   // planned, listed, its thread not yet started
        var d = runtime.download(REF);
        var e = assertThrows(java.util.concurrent.CompletionException.class, () -> d.result().join());
        assertInstanceOf(org.fornax4j.hub.HubException.class, e.getCause(), e.toString());
        assertSame(d, runtime.cancel(d.set().id(), true).orElseThrow());
        assertInstanceOf(org.fornax4j.hub.HubException.class,
                assertThrows(java.util.concurrent.CompletionException.class, () -> d.result().join()).getCause());
        assertTrue(runtime.downloads().status(d.set().id()).isEmpty(), "its failure forgotten");
    }

    /**
     * An import and a cancel fetch nothing, so with a gate each is decided on the catalogue's pins without asking the Hub
     * (#1415): a pinned model not in the cache, imported with bytes that aren't its own, is refused for its bytes, and its
     * cancel (DELETE /download, which stops an import) forgets that failure, as it forgets a download's; the Hub is asked
     * nothing for either.
     */
    @Test void anImportAndItsCancelAreDecidedOnThePinsWithoutTheHub() throws Exception {
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> kinds.add(kind));
        Path wrong = Files.write(dir.resolve("all-MiniLM-L6-v2.Q8_0.gguf"), new byte[] {1, 2, 3});
        var e = assertThrows(org.fornax4j.hub.HubException.class, () -> runtime.importModel("all-minilm-l6-v2", wrong));
        assertEquals(org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH, e.reason(), e.toString());
        assertTrue(runtime.downloads().status("all-minilm-l6-v2").orElseThrow().failed(), "kept as a download's failure");
        assertTrue(runtime.cancel("all-minilm-l6-v2", true).isPresent());
        assertTrue(runtime.downloads().status("all-minilm-l6-v2").isEmpty(), "forgotten");
        assertEquals(List.of(Gate.Kind.DOWNLOAD, Gate.Kind.CANCEL), kinds);
        assertEquals(0, fake.requests(), "the Hub asked nothing");
    }

    /**
     * What a download was decided on is kept only while Downloads keeps the download: it says what the download fetches,
     * which a cancel asks the gate about.
     */
    @Test void aDownloadsDecisionIsNotKeptOnceItIsGone() throws Exception {
        fake.add(REPO, FILE, 1 << 20, true);
        fake.add("Some-Org/Other-GGUF", FILE, 4096, true);
        fake.pauseMillis = 50;
        gate((model, kind) -> {});
        var d = runtime.download(REF);
        runtime.cancel(d.set().id(), true);
        assertThrows(java.util.concurrent.CancellationException.class, () -> d.result().join());
        runtime.download("Some-Org/Other-GGUF:Q4_K_M").result().get();
        assertTrue(runtime.downloadDecisionsHeld() <= 1, "held " + runtime.downloadDecisionsHeld());
    }

    /**
     * A file in place of a model's own, rewritten where it is: leased as a model of its own, loaded from the bytes
     * decided on, never as the load of the bytes it had.
     */
    @Test void aFileInPlaceOfAModelsOwnRewrittenLoadsAnew() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        Path other = Files.write(dir.resolve("other.gguf"), InProcessDownloadTest.chatGguf(3072));
        List<String> decidedOn = new CopyOnWriteArrayList<>(), loadedFrom = new CopyOnWriteArrayList<>();
        gate((model, kind) -> { if (model.use().isEmpty()) decidedOn.add(model.files().getFirst().sha256().orElseThrow()); });
        java.util.function.Function<Found, AutoCloseable> loader = f -> {
            try { loadedFrom.add(ResolvedTest.sha256(Files.readAllBytes(f.files().get("gguf")))); }
            catch (Exception e) { throw new IllegalStateException(e); }
            return () -> {};
        };
        Found before = runtime.forCall(local.toString(), Capability.CHAT).withFile("gguf", other);
        try (var lease = runtime.models().lease(before, 0, 1, loader)) { assertNotNull(lease); }
        Files.write(other, InProcessDownloadTest.chatGguf(4096));
        Found after = runtime.forCall(local.toString(), Capability.CHAT).withFile("gguf", other);
        try (var lease = runtime.models().lease(after, 0, 1, loader)) { assertNotNull(lease); }
        assertEquals(2, decidedOn.size());
        assertNotEquals(decidedOn.get(0), decidedOn.get(1));
        assertEquals(decidedOn, loadedFrom, "each lease loaded the bytes decided on");
        try (var lease = runtime.models().lease(after, 0, 1, loader)) { assertNotNull(lease); }
        assertEquals(2, loadedFrom.size(), "the same bytes again share the load");
    }
}
