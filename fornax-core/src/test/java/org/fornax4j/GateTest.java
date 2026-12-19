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
    /** The key the first gate set gave, which sets each one after. */
    LocalRuntime.GateKey key;

    /** {@code g} set on the runtime: the first by {@link LocalRuntime#gate(Gate)}, each after by its key. */
    void gate(Gate g) {
        if (key == null) key = runtime.gate(g);
        else runtime.gate(key, g);
    }
    GateCoverageTest.Stub provider;
    final List<Resolved> decided = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
        runtime = new LocalRuntime(new LocalRuntime.Settings(hub, 1L << 30, 1L << 29, null, 2048, 1, List.of(), true,
                LocalRuntime.Loading.ON_REQUEST, Map.of(), Map.of(), LocalModels.Wording.IN_PROCESS, PullListener.NONE,
                s -> {}), MadeUp.roomy());
        shared.get(LocalRuntime.class, () -> runtime);
        provider = new GateCoverageTest.Stub(shared);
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

        // a gate set now would find these loaded with no decision: it is refused, and nothing changes
        assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        chat(local.toString());
        assertEquals(0, runtime.models().hashes().hashed());
    }

    /**
     * A gate is set once, before the first model loads: a second is refused, and so is one replaced without the key the
     * first gave, or set again, once removed, over a model loaded meanwhile with no decision.
     */
    @Test void aGateIsSetOnceAndChangedOnlyWithItsKey() throws Exception {
        assertThrows(NullPointerException.class, () -> runtime.gate(null), "none is no gate to set");
        LocalRuntime.GateKey first = runtime.gate((model, kind) -> {});
        assertThrows(IllegalStateException.class, () -> runtime.gate((model, kind) -> {}));
        assertThrows(IllegalStateException.class, () -> runtime.gate(null, (model, kind) -> {}));
        LocalRuntime other = new LocalRuntime(LocalRuntime.Settings.defaults(runtime.settings().hub()));
        try { assertThrows(IllegalStateException.class, () -> runtime.gate(other.gate((m, k) -> {}), null), "another's key"); }
        finally { other.close(); }
        runtime.gate(first, null);
        chat(Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048)).toString());   // with no gate
        assertThrows(IllegalStateException.class, () -> runtime.gate(first, (model, kind) -> {}),
                "a model loaded with no decision would be leased under it");
    }

    /**
     * A model loaded with no gate and since unloaded, or whose load failed, leaves nothing loaded: a gate set then is
     * let in, and the next load of it is decided on.
     */
    @Test void aGateIsSetOnceModelsLoadedWithNoneAreGone() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        chat(local.toString());
        runtime.manage(local.toString(), LocalProvider.Action.UNLOAD);
        gate((model, kind) -> decided.add(model));
        chat(local.toString());
        assertFalse(decided.isEmpty(), "decided on as it loads again");
    }

    /** A gate set while a load found with none is on its way into the pool: the load is refused, not let in under it. */
    @Test void aLoadWithNoGateUnderWayAsTheGateIsSetIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        runtime.models().leasing = f -> { if (key == null) key = runtime.gate((model, kind) -> {}); };   // pool empty still
        assertThrows(GateRefusedException.class, () -> chat(local.toString()));
        assertNotNull(key);
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::loaded).toList());
    }

    /**
     * A call let in with no gate that reaches the pool once a gate is set, and finds its model loaded there by a call the
     * gate decided on, is refused rather than lent it: the gate never decided on it.
     */
    @Test void aLeaseWithNoGateFindingAModelLoadedUnderTheGateSetSinceIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        List<Resolved> on = new CopyOnWriteArrayList<>();
        runtime.models().leasing = f -> {
            runtime.models().leasing = g -> {};
            gate((model, kind) -> on.add(model));
            chat(local.toString());   // decided on, and loaded
        };
        assertThrows(GateRefusedException.class, () -> chat(local.toString()));
        assertFalse(on.isEmpty());
        assertEquals(1, provider.loaded.size(), "loaded once, by the call decided on");
    }

    /** As a lease: a pin let in with no gate that finds its model loaded under a gate set since is refused, and pins nothing. */
    @Test void aPinWithNoGateFindingAModelLoadedUnderTheGateSetSinceIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        runtime.models().leasing = f -> {
            runtime.models().leasing = g -> {};
            gate((model, kind) -> {});
            chat(local.toString());
        };
        assertThrows(GateRefusedException.class, () -> runtime.manage(local.toString(), LocalProvider.Action.PIN));
        assertEquals(1, provider.loaded.size());
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::pinned).toList(), "not pinned");
    }

    /**
     * A load let in by a gate, which is removed and set again before the load runs (the pool empty meanwhile), is
     * refused: the gate set then never decided on it.
     */
    @Test void aLoadLetInByAGateSinceRemovedAndSetAgainIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gate((model, kind) -> {});
        List<Resolved> again = new CopyOnWriteArrayList<>();
        runtime.models().leasing = f -> {
            runtime.models().leasing = g -> {};
            gate(null);
            gate((model, kind) -> again.add(model));
        };
        assertThrows(GateRefusedException.class, () -> chat(local.toString()));
        assertEquals(List.of(), again, "the gate set again decided on nothing");
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::loaded).toList());
    }

    /**
     * A call decided on by a gate replaced before its lease is refused, though the gate set since decided on the same
     * model for another (a load it lets in, where it refuses a run): that gate never decided on this call.
     */
    @Test void aCallDecidedOnByAGateReplacedBeforeItsLeaseIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gate((model, kind) -> {});
        boolean[] once = {true};
        // between the call's decision and its lease: the gate replaced by one that refuses a run, and another's load
        runtime.savedPins(id -> {
            if (once[0]) {
                once[0] = false;
                gate((model, kind) -> { if (kind == Gate.Kind.RUN) throw new GateRefusedException(model, kind, "no runs"); });
                runtime.manage(local.toString(), LocalProvider.Action.LOAD);
            }
            return false;
        });
        assertThrows(GateRefusedException.class, () -> chat(local.toString()));
        assertThrows(GateRefusedException.class, () -> chat(local.toString()), "as the gate set now decides");
        assertEquals(List.of(), runtime.pool().entries().stream().filter(ModelPool.Entry::inUse).toList(), "given back");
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
        fake.pauseMillis = 50;
        List<Resolved> on = new CopyOnWriteArrayList<>();
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> {
            on.add(model);
            kinds.add(kind);
        });
        var d = runtime.download(REF);
        fake.stopHub();
        assertSame(d, runtime.cancel(d.set().id(), true).orElseThrow());
        assertThrows(java.util.concurrent.CancellationException.class, () -> d.result().join());
        assertEquals(List.of(Gate.Kind.DOWNLOAD, Gate.Kind.CANCEL), kinds);
        assertSame(on.get(0), on.get(1), "decided on what the download was decided on");
    }

    /**
     * A download started under one gate is cancelled under the gate set after it with the Hub out of reach: decided on by
     * that gate, as what the download was decided on.
     */
    @Test void aDownloadIsCancelledOfflineUnderTheGateSetSince() throws Exception {
        fake.add(REPO, FILE, 1 << 20, true);
        fake.pauseMillis = 50;
        List<Resolved> first = new CopyOnWriteArrayList<>();
        gate((model, kind) -> first.add(model));
        var d = runtime.download(REF);
        List<Resolved> on = new CopyOnWriteArrayList<>();
        List<Gate.Kind> kinds = new CopyOnWriteArrayList<>();
        gate((model, kind) -> {
            on.add(model);
            kinds.add(kind);
        });
        fake.stopHub();
        assertSame(d, runtime.cancel(d.set().id(), true).orElseThrow());
        assertThrows(java.util.concurrent.CancellationException.class, () -> d.result().join());
        assertEquals(List.of(Gate.Kind.CANCEL), kinds);
        assertSame(first.get(0), on.get(0), "decided on what the download was decided on");
    }

    /**
     * What a download was decided on is kept only while Downloads keeps the download, whichever gate is set: it says what
     * the download fetches, which a cancel asks the gate set then about.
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
        int held = runtime.downloadDecisionsHeld();
        gate(null);
        assertEquals(held, runtime.downloadDecisionsHeld(), "kept with the download, not with the gate");
    }

    /** A gate removed or replaced takes its decisions, and which names share a model, with it. */
    @Test void aGateRemovedTakesItsStateWithIt() throws Exception {
        Path link = cachedReference();
        gate((model, kind) -> {});
        chat(REF);
        chat(link.toString());
        String key = LocalModels.key(Capability.CHAT, link.toString());
        assertNotEquals(key, runtime.poolKey(key), "shares the reference's model");
        Found f = runtime.forCall(link.toString(), Capability.CHAT);
        gate((model, kind) -> {});
        assertThrows(GateRefusedException.class, () -> runtime.load(f), "decided on by the gate before");
        gate(null);
        assertEquals(key, runtime.poolKey(key), "keyed by its name again");
        assertEquals(0, runtime.decisionsHeld());
    }

    /**
     * A gate that holds a call's decision until a test lets it go, telling the test once it is asked: a gate set while a
     * call is being decided on.
     */
    static Gate holding(java.util.concurrent.CountDownLatch asked, java.util.concurrent.CountDownLatch go) {
        return (model, kind) -> {
            asked.countDown();
            try { go.await(); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
        };
    }

    /** A gate replaced while a call is decided on is asked in its turn: the call goes as the gate set now decides. */
    @Test void aGateReplacedDuringACallIsAskedAgain() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        var asked = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        gate(holding(asked, go));
        var call = java.util.concurrent.CompletableFuture.runAsync(() -> chat(local.toString()));
        assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS));
        List<Gate.Kind> now = new CopyOnWriteArrayList<>();
        gate((model, kind) -> {
            now.add(kind);
            throw new GateRefusedException(model, kind, "not now");
        });
        go.countDown();
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> call.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertInstanceOf(GateRefusedException.class, e.getCause());
        assertEquals(List.of(Gate.Kind.RUN), now, "the gate set now was asked");
        assertEquals(List.of(), provider.loaded);
        assertEquals(0, runtime.decisionsHeld());
    }

    /** A gate removed while a call is decided on leaves the call to go as calls do without one. */
    @Test void aGateRemovedDuringACallLeavesItUngated() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        var asked = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        gate(holding(asked, go));
        var call = java.util.concurrent.CompletableFuture.runAsync(() -> chat(local.toString()));
        assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS));
        gate(null);
        go.countDown();
        call.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, provider.loaded.size());
        assertEquals(LocalModels.key(Capability.CHAT, local.toString()), provider.loaded.getFirst().key(), "keyed by its name");
        assertEquals(0, runtime.decisionsHeld());
    }

    /** A gate replaced while a listing's sizes are decided on is asked too, before anything is read. */
    @Test void aGateReplacedDuringAListingIsAskedAgain() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        var asked = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        gate(holding(asked, go));
        var sizes = java.util.concurrent.CompletableFuture.supplyAsync(() -> runtime.sizes(local.toString(), Capability.CHAT));
        assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS));
        gate((model, kind) -> { throw new GateRefusedException(model, kind, "not now"); });
        go.countDown();
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> sizes.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertInstanceOf(GateRefusedException.class, e.getCause());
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
