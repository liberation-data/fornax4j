package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.Capability;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.http.TestHttpServers;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The state the in-process providers share, and its settings: no native library, no network. */
class LocalRuntimeTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
    }

    LocalRuntime.Settings settings(List<String> models) {
        return new LocalRuntime.Settings(hub(), 1L << 30, null, 2048, 1, models, false, LocalRuntime.EMBEDDINGS,
                LocalRuntime.EMBEDDING_SHA256, LocalModels.Wording.IN_PROCESS, PullListener.NONE, logged::add);
    }

    Path chatGguf(String name) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
    }

    /** Leases that lease with {@code lease}, whatever the admission, and never pin: what warm takes. */
    static LocalRuntime.Leases leasing(java.util.function.Function<Found, ModelPool.Lease<?>> lease) {
        return new LocalRuntime.Leases() {
            @Override public ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission,
                                                     org.fornax4j.internal.LoadListener loads) {
                return lease.apply(f);
            }

            @Override public void pin(Found f, org.fornax4j.internal.LoadListener loads) {
                throw new AssertionError("warm doesn't pin");
            }

            @Override public long sizeBytes(Found f) { return LocalModels.sizeBytes(f, 0); }
        };
    }

    /**
     * What every in-process provider had before there was a choice, and so what {@code Fornax.open()} still has: the
     * server's default budget and idle timeout, llama.cpp's chat context and one slot, no models of its own, downloads
     * on first use, the embedding model fornax-llama knows by name, and refusals worded for an application.
     */
    @Test
    void theDefaultsAreWhatTheProvidersAlwaysHad() {
        FornaxHub hub = hub();
        var d = LocalRuntime.Settings.defaults(hub);
        assertSame(hub, d.hub());
        assertEquals(Budget.ofThisMachine().bytes(), d.budgetBytes(), "this machine's, as the server's default is");
        assertEquals(d.budgetBytes() / 2, d.pinCapBytes(), "half the budget");
        assertEquals(Duration.ofMinutes(15), d.idleTimeout());
        assertEquals(8192, d.contextSize());
        assertEquals(1, d.parallel());
        assertTrue(d.fullWindowCache(), "a sliding-window model's window cache as large as its context (#1043)");
        assertEquals(List.of(), d.models());
        assertTrue(d.allowDownloads());
        assertEquals(LocalRuntime.Loading.ON_REQUEST, d.loading(), "a call loads the model it names");
        assertEquals(Map.of(
                "all-minilm-l6-v2",
                "leliuga/all-MiniLM-L6-v2-GGUF@ddf2e25d5b8530422e7b14aa39f33a657ff9aec0:all-MiniLM-L6-v2.Q8_0.gguf",
                "bge-small-en-v1.5",
                "ggml-org/bge-small-en-v1.5-Q8_0-GGUF@f2068edd9b54f2a369549ccc71f70ed273a2a801:bge-small-en-v1.5-q8_0.gguf",
                "nomic-embed-text-v1.5",
                "nomic-ai/nomic-embed-text-v1.5-GGUF@0188c9bf409793f810680a5a431e7b899c46104c:nomic-embed-text-v1.5.Q8_0.gguf",
                "qwen3-embedding-0.6b",
                "Qwen/Qwen3-Embedding-0.6B-GGUF@370f27d7550e0def9b39c1f16d3fbaa13aa67728:Qwen3-Embedding-0.6B-Q8_0.gguf",
                "bge-m3", "ggml-org/bge-m3-Q8_0-GGUF@9eba04c5d75ba5a1595e45de734d36bef4e5cb98:bge-m3-q8_0.gguf"), d.embeddings());
        assertEquals(LocalRuntime.EMBEDDING_SHA256, d.embeddingSha256());
        assertSame(LocalModels.Wording.IN_PROCESS, d.wording());
        assertEquals(FornaxHub.standard().cacheRoot(), LocalRuntime.Settings.defaults().hub().cacheRoot(), "the standard hub");
    }

    /**
     * A machine whose memory can't be read (#247): the stated 24 GB, warned of once in the process, not on every
     * {@code Fornax.open()}, each of which makes its settings anew.
     */
    @Test
    void theStatedDefaultBudgetIsWarnedOfOncePerProcess() {
        var said = new CopyOnWriteArrayList<String>();
        var log = java.util.logging.Logger.getLogger(LocalRuntime.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { said.add(r.getLevel() + " " + r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        LocalRuntime.Settings.warnedDefault.set(false);
        try {
            var unread = Budget.of(new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN));
            assertEquals(ModelPool.DEFAULT_BUDGET_BYTES, LocalRuntime.Settings.defaults(hub(), unread).budgetBytes());
            LocalRuntime.Settings.defaults(hub(), unread);
            assertEquals(List.of("WARNING " + unread.describe()), said);
            LocalRuntime.Settings.defaults(hub(), Budget.set(8L << 30));
            assertEquals(1, said.size(), "nor one that isn't the stated default");
        } finally {
            log.removeHandler(h);
        }
    }

    /** A bad setting fails when the runtime is made, as a server's flag does, not on the first request. */
    @Test
    void refusesSettingsNoModelCouldLoadWith() {
        var d = settings(List.of());
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 0, null, 2048, 1, List.of(), false,
                Map.of(), Map.of(), d.wording(), d.pulls(), d.log()), "no budget");
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, null, -1, 1, List.of(), false,
                Map.of(), Map.of(), d.wording(), d.pulls(), d.log()), "a negative context");
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, null, 2048, 0, List.of(), false,
                Map.of(), Map.of(), d.wording(), d.pulls(), d.log()), "no slots");
        var e = assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, null, 0, 2, List.of(),
                false, Map.of(), Map.of(), d.wording(), d.pulls(), d.log()));
        assertEquals("parallel needs each slot's context size: set contextSize (not 0)", e.getMessage());
        assertThrows(NullPointerException.class, () -> new LocalRuntime.Settings(null, 1, null, 2048, 1, List.of(), false,
                Map.of(), Map.of(), d.wording(), d.pulls(), d.log()));
        for (long cap : new long[] {-1, 101}) {
            var c = assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 100, cap, null, 2048,
                    1, List.of(), false, LocalRuntime.Loading.ON_REQUEST, Map.of(), Map.of(), d.wording(), d.pulls(), d.log()), "a pin cap of " + cap);
            assertEquals("pinCapBytes must be from 0 to the budget (100), not " + cap, c.getMessage());
        }
        assertEquals(100, new LocalRuntime.Settings(d.hub(), 100, 100, null, 2048, 1, List.of(), false,
                LocalRuntime.Loading.ON_REQUEST, Map.of(), Map.of(), d.wording(), d.pulls(), d.log()).pinCapBytes(),
                "all of the budget");
        var given = new LocalRuntime.Settings(d.hub(), 100, null, 2048, 1, List.of(), false, Map.of(), Map.of(),
                d.wording(), d.pulls(), d.log());
        assertEquals(50, given.pinCapBytes(), "half of it, not given");
        assertEquals(LocalRuntime.Loading.ON_REQUEST, given.loading(), "loaded on request, not given");
        assertThrows(NullPointerException.class, () -> new LocalRuntime.Settings(d.hub(), 100, 50, null, 2048, 1, List.of(),
                false, null, Map.of(), Map.of(), d.wording(), d.pulls(), d.log()), "no loading");
        var models = new java.util.ArrayList<>(List.of("qwen3-4b"));
        var s = settings(models);
        models.add("kokoro");
        assertEquals(List.of("qwen3-4b"), s.models(), "copied: the caller's list can't change it after");
    }

    /**
     * An idle timeout of zero or less would unload every model a second after its call, not keep it: refused, as the
     * server's flag is; null is the way to keep models.
     */
    @Test
    void refusesAnIdleTimeoutThatIsntPositive() {
        var d = settings(List.of());
        for (Duration idle : List.of(Duration.ZERO, Duration.ofMinutes(-1))) {
            var e = assertThrows(IllegalArgumentException.class, () -> new LocalRuntime.Settings(d.hub(), 1, idle, 2048, 1,
                    List.of(), false, Map.of(), Map.of(), d.wording(), d.pulls(), d.log()));
            assertEquals("idleTimeout must be more than 0 (null never unloads an idle model), not " + idle, e.getMessage());
        }
    }

    /** A runtime that fails to be made (an embedding that isn't a reference) leaves no pool thread running. */
    @Test
    void aRuntimeThatFailsToBeMadeLeavesNoThreads() {
        var d = settings(List.of());
        var bad = new LocalRuntime.Settings(d.hub(), 1, Duration.ofMinutes(15), 2048, 1, List.of(), false,
                Map.of("e", "not a reference"), Map.of(), d.wording(), d.pulls(), d.log());
        long before = reapers();
        assertThrows(IllegalArgumentException.class, () -> new LocalRuntime(bad));
        long deadline = System.nanoTime() + 5_000_000_000L;   // a thread shut down ends soon after, not at once
        while (reapers() > before && System.nanoTime() < deadline) Thread.onSpinWait();
        assertEquals(before, reapers(), "the pool's idle reaper was shut down");
    }

    static long reapers() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().equals("fornax-model-pool-reaper")).count();
    }

    /** The first provider makes the default one; a server's, put there before, is the one every provider gets. */
    @Test
    void aSharedStateHasOneRuntimeTheDefaultUnlessOneWasPutThere() {
        try (var fornax = new SharedState()) {
            LocalRuntime made = LocalRuntime.in(fornax);
            assertSame(made, LocalRuntime.in(fornax));
            assertEquals(LocalRuntime.Settings.DEFAULT_CONTEXT, made.settings().contextSize());
        }
        var server = new SharedState();
        var own = new LocalRuntime(settings(List.of()));
        server.put(LocalRuntime.class, own);
        assertSame(own, LocalRuntime.in(server));
        assertFalse(own.closed());
        server.close();
        assertTrue(own.closed(), "closed with the state it was put in");
        own.close();   // a server that closes it too: harmless
        assertThrows(IllegalStateException.class, () -> own.pool().acquire("k", 1, () -> () -> {}));
    }

    /** Its {@link LocalModels} has its settings: a server's runtime refuses what a server would, as it would word it. */
    @Test
    void findsModelsWithItsSettings() {
        try (var r = new LocalRuntime(settings(List.of()))) {
            var e = assertThrows(UnknownModelException.class, () -> r.models().find("qwen3-4b", Capability.CHAT, false));
            assertTrue(e.getMessage().contains("Download it first: fornax pull qwen3-4b"), e.getMessage());
            assertEquals(Capability.EMBEDDING, r.models().use("qwen3-embedding-0.6b"));
            assertEquals(Capability.EMBEDDING, r.models().use("bge-m3"), "known by name, though its name doesn't say");
            var absent = assertThrows(UnknownModelException.class, () -> r.models().find("BGE-M3", Capability.EMBEDDING, false));
            assertTrue(absent.getMessage().startsWith("no model bge-m3 here: it isn't downloaded"), absent.getMessage());
            // catalogue sets since #671, which fornax pull takes by name: the refusal gives it
            assertTrue(absent.getMessage().contains("Download it first: fornax pull bge-m3."), absent.getMessage());
            var qwen = assertThrows(UnknownModelException.class,
                    () -> r.models().find("qwen3-embedding-0.6b", Capability.EMBEDDING, false));
            assertTrue(qwen.getMessage().contains("fornax pull qwen3-embedding-0.6b."), qwen.getMessage());
            var chat = assertThrows(IllegalArgumentException.class, () -> r.models().find("qwen3-4b", Capability.EMBEDDING, false));
            assertTrue(chat.getMessage().endsWith("; embeddings take all-minilm-l6-v2, bge-small-en-v1.5, "
                    + "nomic-embed-text-v1.5, qwen3-embedding-0.6b, bge-m3,"
                    + " or an embedding GGUF by "
                    + "org/name:TAG or path"), "each, in their order: " + chat.getMessage());
        }
    }

    /** bge-m3's reference is pinned to a commit: its file there is downloaded, and found without the Hub. */
    @Test
    void thePinnedEmbeddingIsFoundInItsCommitsSnapshot() throws Exception {
        var ref = ModelRef.parse(LocalRuntime.EMBEDDINGS.get("bge-m3"));
        Path file = dir.resolve("hf/models--" + ref.repo().replace("/", "--") + "/snapshots/" + ref.revision() + "/" + ref.tag());
        Files.createDirectories(file.getParent());
        Files.write(file, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        try (var r = new LocalRuntime(settings(List.of()))) {
            assertEquals("bge-m3", r.models().find("bge-m3", Capability.EMBEDDING, false).id());
            assertEquals(file, r.models().find("bge-m3", Capability.EMBEDDING, true).file("gguf"), "offline: no Hub needed");
            assertTrue(r.models().here(Set.of(Capability.EMBEDDING)).stream().anyMatch(h -> h.id().equals("bge-m3")));
        }
    }

    /**
     * The embedding models known by name are the catalogue's embedding sets (#671), read from them: each name its set's
     * id, each reference its set's one file at the commit it pins, each hash its sha256, in the catalogue's order.
     */
    @Test
    void theKnownEmbeddingsAreTheCataloguesEmbeddingSets() throws Exception {
        Map<String, String> fromSets = new java.util.LinkedHashMap<>();
        Map<String, String> hashes = new java.util.HashMap<>();
        for (var set : ModelCatalog.of(ModelSet.Kind.EMBEDDING)) {
            var f = set.parts().getFirst().primary();
            fromSets.put(set.id(), f.repo() + "@" + f.revision() + ":" + f.file());
            hashes.put(fromSets.get(set.id()), f.sha256());
        }
        assertEquals(List.of("all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5", "qwen3-embedding-0.6b", "bge-m3"),
                List.copyOf(LocalRuntime.EMBEDDINGS.keySet()));
        assertEquals(fromSets, LocalRuntime.EMBEDDINGS);
        assertEquals(hashes, LocalRuntime.EMBEDDING_SHA256);
        try (var r = new LocalRuntime(settings(List.of()))) {
            for (String name : LocalRuntime.EMBEDDINGS.keySet()) {
                // fornax pull's and the download route's set: the catalogue's, the file a load by name finds
                assertEquals(ModelCatalog.require(name), r.models().downloadable(name.toUpperCase(Locale.ROOT)));
                assertEquals(name, r.downloadId(name.toUpperCase(Locale.ROOT)));
                assertEquals(Capability.EMBEDDING, r.models().use(name));
            }
        }
    }

    /**
     * The rerankers known by name are the catalogue's reranker sets (#745), read from them as the embedding models are:
     * each name its set's id, each reference its set's one file at the commit it pins, each hash its sha256. fornax
     * pull's and the download route's set is the catalogue's, and a load by name is for reranking alone.
     */
    @Test
    void theKnownRerankersAreTheCataloguesRerankerSets() throws Exception {
        assertEquals(Map.of("qwen3-reranker-0.6b", "ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF@a02f48bb4f057028298c21fa033da2b30d7742d5"
                + ":qwen3-reranker-0.6b-q8_0.gguf"), LocalRuntime.RERANKERS);
        assertEquals(Map.of(LocalRuntime.RERANKERS.get("qwen3-reranker-0.6b"),
                "22c9979ce4fbcdc5acdc310c6641c32797eff1aa980b8f7a2db8a8ea23429a48"), LocalRuntime.RERANKER_SHA256);
        assertEquals(Capability.RERANK, LocalModels.use("qwen3-reranker-0.6b", Map.of()));
        assertEquals("rerank", LocalModels.kind("qwen3-reranker-0.6b", Capability.CHAT), "its set's kind");
        try (var r = new LocalRuntime(settings(List.of()))) {
            assertEquals(ModelCatalog.require("qwen3-reranker-0.6b"), r.models().downloadable("Qwen3-Reranker-0.6B"));
            assertEquals("qwen3-reranker-0.6b", r.downloadId("QWEN3-RERANKER-0.6B"));
            // a fine-tune's download goes by its set's id: its base by id, its variant in lower case (#890)
            assertEquals("z-image-turbo+acme/NoSuchTune:q8_0", r.downloadId("image:z-image-turbo+acme/NoSuchTune:Q8_0"));
            assertEquals(Capability.RERANK, r.models().use("Qwen3-Reranker-0.6B"), "known by name, in any case");
            var absent = assertThrows(UnknownModelException.class,
                    () -> r.models().find("Qwen3-Reranker-0.6B", Capability.RERANK, false));
            assertTrue(absent.getMessage().startsWith("no model qwen3-reranker-0.6b here: it isn't downloaded"),
                    absent.getMessage());
            assertTrue(absent.getMessage().contains("Download it first: fornax pull qwen3-reranker-0.6b."), absent.getMessage());
            for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING)) {
                var other = assertThrows(IllegalArgumentException.class, () -> r.models().find("qwen3-reranker-0.6b", use, false));
                assertTrue(other.getMessage().startsWith("qwen3-reranker-0.6b is a reranker, which "), other.getMessage());
            }
            // the refusal of another model for reranking names the reranker known by name, as embeddings' names theirs
            var chat = assertThrows(IllegalArgumentException.class, () -> r.models().find("qwen3-4b", Capability.RERANK, false));
            assertTrue(chat.getMessage().endsWith("; reranking takes qwen3-reranker-0.6b, or a reranker GGUF by "
                    + "org/name:TAG or path"), chat.getMessage());
        }
    }

    /**
     * The catalogue's reranker, downloaded at the commit it pins, is found by name offline, keyed for reranking, and
     * listed once, as a reranker, as a downloaded embedding set is listed as an embedding model.
     */
    @Test
    void thePinnedRerankerIsFoundByNameAndListedOnce() throws Exception {
        var ref = ModelRef.parse(LocalRuntime.RERANKERS.get("qwen3-reranker-0.6b"));
        Path file = dir.resolve("hf/models--" + ref.repo().replace("/", "--") + "/snapshots/" + ref.revision() + "/" + ref.tag());
        Files.createDirectories(file.getParent());
        Files.write(file, GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L));
        try (var r = new LocalRuntime(settings(List.of()))) {
            var f = r.models().find("QWEN3-RERANKER-0.6B", Capability.RERANK, true);
            assertEquals("RERANK:qwen3-reranker-0.6b", f.key());
            assertEquals(file, f.file("gguf"), "offline: no Hub needed");
            assertEquals(Optional.of(file), r.models().fileByName("qwen3-reranker-0.6b"));
            assertTrue(r.models().downloaded("qwen3-reranker-0.6b", Capability.RERANK));
            var listed = r.models().here(LocalModels.USES).stream().filter(h -> h.id().equals("qwen3-reranker-0.6b")).toList();
            assertEquals(1, listed.size(), listed.toString());
            assertEquals(Capability.RERANK, listed.getFirst().use());
            assertEquals(Set.of(Capability.RERANK), listed.getFirst().traits());
            assertTrue(r.models().here(Set.of(Capability.CHAT, Capability.EMBEDDING)).stream()
                    .noneMatch(h -> h.id().equals("qwen3-reranker-0.6b")), "not a chat or embedding model");
        }
    }

    /**
     * Now that bge-m3 is a catalogue set too, what is said of it still says it is an embedding model: its use by name
     * alone, its kind for any use, and a chat request for it is refused, naming it one, before anything is downloaded.
     */
    @Test
    void anEmbeddingSetIsAnEmbeddingModelWhateverItIsAskedFor() {
        assertEquals(Capability.EMBEDDING, LocalModels.use("bge-m3", Map.of()));
        assertEquals(Capability.EMBEDDING, LocalModels.use("qwen3-embedding-0.6b", Optional.empty()));
        assertEquals("embedding", LocalModels.kind("bge-m3", Capability.EMBEDDING));
        assertEquals("embedding", LocalModels.kind("bge-m3", Capability.CHAT), "its set's kind");
        assertEquals(Set.of(Capability.EMBEDDING), LocalModels.traits(Capability.EMBEDDING, ModelCatalog.require("bge-m3")));
        assertEquals(Set.of(), LocalModels.traits(Capability.CHAT, ModelCatalog.require("bge-m3")), "nothing to chat with");
        try (var r = new LocalRuntime(settings(List.of()))) {
            var chat = assertThrows(IllegalArgumentException.class, () -> r.models().find("bge-m3", Capability.CHAT, false));
            assertTrue(chat.getMessage().startsWith("bge-m3 is an embedding model; chat takes qwen3-0.6b, "), chat.getMessage());
            var image = assertThrows(IllegalArgumentException.class, () -> r.models().find("BGE-M3", Capability.IMAGE, false));
            assertTrue(image.getMessage().startsWith("bge-m3 is an embedding model; image generation takes "), image.getMessage());
        }
        // a runtime that wasn't given it by name doesn't serve it, and says so, not that it is of the wrong kind
        var d = settings(List.of());
        try (var r = new LocalRuntime(new LocalRuntime.Settings(d.hub(), d.budgetBytes(), null, d.contextSize(), 1, d.models(),
                false, Map.of(), Map.of(), d.wording(), d.pulls(), d.log()))) {
            var e = assertThrows(UnknownModelException.class, () -> r.models().find("bge-m3", Capability.EMBEDDING, false));
            assertTrue(e.getMessage().startsWith("no model bge-m3 here: it isn't among the embedding models this application "
                    + "knows by name; embeddings take an embedding GGUF by org/name:TAG or path"), e.getMessage());
        }
    }

    /** A downloaded embedding set is listed once, as the embedding model it is, whatever uses are listed. */
    @Test
    void aDownloadedEmbeddingSetIsListedOnce() throws Exception {
        var ref = ModelRef.parse(LocalRuntime.EMBEDDINGS.get("bge-m3"));
        Path file = dir.resolve("hf/models--" + ref.repo().replace("/", "--") + "/snapshots/" + ref.revision() + "/" + ref.tag());
        Files.createDirectories(file.getParent());
        Files.write(file, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        try (var r = new LocalRuntime(settings(List.of()))) {
            var listed = r.models().here(LocalModels.USES).stream().filter(h -> h.id().equals("bge-m3")).toList();
            assertEquals(1, listed.size(), listed.toString());
            assertEquals(Capability.EMBEDDING, listed.getFirst().use());
            assertEquals(Set.of(Capability.EMBEDDING), listed.getFirst().traits());
            assertTrue(r.models().here(Set.of(Capability.CHAT)).stream().noneMatch(h -> h.id().equals("bge-m3")), "not a chat model");
        }
    }

    /**
     * Another commit's bge-m3 (an {@code hf download} without its revision, once main moves on) isn't the pinned file:
     * it isn't listed or served as downloaded, since loading it would fetch the pinned one.
     */
    @Test
    void anotherCommitsCopyOfThePinnedEmbeddingIsntIt() throws Exception {
        var ref = ModelRef.parse(LocalRuntime.EMBEDDINGS.get("bge-m3"));
        Path repo = dir.resolve("hf/models--" + ref.repo().replace("/", "--"));
        String other = "0".repeat(40);
        Path file = repo.resolve("snapshots/" + other + "/" + ref.tag());
        Files.createDirectories(file.getParent());
        Files.write(file, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), other);
        try (var r = new LocalRuntime(settings(List.of()))) {
            assertTrue(r.models().here(Set.of(Capability.EMBEDDING)).stream().noneMatch(h -> h.id().equals("bge-m3")));
            var e = assertThrows(UnknownModelException.class, () -> r.models().find("bge-m3", Capability.EMBEDDING, false));
            assertTrue(e.getMessage().startsWith("no model bge-m3 here: it isn't downloaded"), e.getMessage());
            assertTrue(e.getMessage().contains("fornax pull bge-m3."), "the catalogue's, the pinned one: " + e.getMessage());
        }
    }

    /**
     * Another commit's bge-m3 that links to the blob of the pinned file's sha256 is the pinned file, as a catalogue
     * file's copy is: listed, found, and served offline from that snapshot. So is Qwen3 Embedding's, pinned since #671:
     * one downloaded from its repo's main before then, at another commit, is still found, not downloaded again.
     */
    @Test
    void anotherCommitsLinkToThePinnedEmbeddingsBlobIsIt() throws Exception {
        for (String name : List.of("bge-m3", "qwen3-embedding-0.6b")) {
            String reference = LocalRuntime.EMBEDDINGS.get(name);
            var ref = ModelRef.parse(reference);
            Path repo = dir.resolve("hf/models--" + ref.repo().replace("/", "--"));
            Path blob = repo.resolve("blobs/" + LocalRuntime.EMBEDDING_SHA256.get(reference));
            Files.createDirectories(blob.getParent());
            Files.write(blob, GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
            Path file = repo.resolve("snapshots/" + "0".repeat(40) + "/" + ref.tag());
            Files.createDirectories(file.getParent());
            Files.createSymbolicLink(file, file.getParent().relativize(blob));
            try (var r = new LocalRuntime(settings(List.of()))) {
                assertTrue(r.models().here(Set.of(Capability.EMBEDDING)).stream().anyMatch(h -> h.id().equals(name)), name);
                assertEquals(Optional.of(file), r.models().fileByName(name));
                assertEquals(file, r.models().find(name, Capability.EMBEDDING, true).file("gguf"), "offline: no Hub needed");
            }
        }
    }

    /**
     * A pinned embedding model's first download is checked against its sha256, not the hash the Hub gives: a Hub (a
     * local stand-in) that gives another is refused before anything is downloaded.
     */
    @Test
    void thePinnedEmbeddingsDownloadIsCheckedAgainstItsSha256() throws Exception {
        String reference = LocalRuntime.EMBEDDINGS.get("bge-m3");
        var ref = ModelRef.parse(reference);
        String otherHash = "d".repeat(64);
        var api = TestHttpServers.loopback();
        api.createContext("/", x -> {
            x.getResponseHeaders().add("X-Repo-Commit", ref.revision());
            x.getResponseHeaders().add("X-Linked-Etag", "\"" + otherHash + "\"");
            x.getResponseHeaders().add("X-Linked-Size", "10");
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        api.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
        var d = settings(List.of());
        try (var r = new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), null, d.contextSize(), 1, d.models(),
                true, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log()))) {
            var e = assertThrows(UncheckedIOException.class, () -> r.models().find("bge-m3", Capability.EMBEDDING, true));
            var hubError = assertInstanceOf(HubException.class, e.getCause());
            assertEquals(HubException.Reason.CHECKSUM_MISMATCH, hubError.reason());
            assertTrue(e.getMessage().contains(otherHash) && e.getMessage().contains(LocalRuntime.EMBEDDING_SHA256.get(reference)),
                    e.getMessage());
            assertEquals(Optional.empty(), r.models().fileByName("bge-m3"), "nothing downloaded");
        } finally { TestHttpServers.stop(api); }
    }

    /**
     * warm() loads the models it was started with through the lease each use's provider registered, leaving them in
     * the pool, and says how long each took.
     */
    @Test
    void warmLoadsEachConfiguredModelThroughItsUsesLease() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var r = new LocalRuntime(settings(List.of(path)))) {
            List<Found> leased = new CopyOnWriteArrayList<>();
            r.leases(Capability.CHAT, leasing(f -> {
                leased.add(f);
                return r.models().lease(f, 0, 1, x -> () -> {});
            }));
            r.leases(Capability.CHAT, leasing(f -> { throw new AssertionError("the first registered for a use keeps it"); }));
            assertEquals(Set.of(Capability.CHAT), r.leasable());
            r.warm();
            assertEquals(1, leased.size());
            assertEquals(path, leased.getFirst().id());
            assertEquals(Capability.CHAT, leased.getFirst().use());
            assertTrue(r.pool().entries().getFirst().loaded(), "left loaded in the pool");
            assertTrue(logged.stream().anyMatch(s -> s.startsWith("loaded " + path + " in ")), logged.toString());
        }
    }

    /**
     * warm(listener) tells it which model loads, of how many, before its load; the fraction it is given reads what the
     * engine writes during the load, and NaN once it is loaded.
     */
    @Test
    void warmTellsItsListenerWhichModelLoadsAndHowFar() throws Exception {
        String a = chatGguf("a.gguf").toString(), b = chatGguf("b.gguf").toString();
        try (var r = new LocalRuntime(settings(List.of(a, b)))) {
            List<String> told = new CopyOnWriteArrayList<>();
            List<java.util.function.DoubleSupplier> fractions = new CopyOnWriteArrayList<>();
            List<Double> during = new CopyOnWriteArrayList<>();
            r.leases(Capability.CHAT, leasing(f -> r.models().lease(f, 0, 1, x -> {
                org.fornax4j.internal.LoadProgress.current().orElseThrow().fraction()
                        .set(java.lang.foreign.ValueLayout.JAVA_FLOAT, 0, 0.5f);   // as llama.cpp's callback does
                during.add(fractions.getLast().getAsDouble());
                return () -> {};
            })));
            r.warm((model, index, count, fraction) -> { told.add(model + " " + index + "/" + count); fractions.add(fraction); });
            assertEquals(List.of(a + " 0/2", b + " 1/2"), told);
            assertEquals(List.of(0.5, 0.5), during);
            assertTrue(Double.isNaN(fractions.getFirst().getAsDouble()), "loaded: not loading any more");
        }
    }

    /**
     * A reference on a branch, whose file the cache alone can't name: warm reads the header of the file it fetched, and
     * leases it for what that says (embeddings), not for what its name said (chat). The Hub is a local stand-in.
     */
    @Test
    void warmLeasesAReferenceForWhatItsFetchedHeaderSays() throws Exception {
        String ref = "someone/bge-m3-GGUF@main:Q8_0";
        String commit = "c".repeat(40);
        Path snapshot = dir.resolve("hf/models--someone--bge-m3-GGUF/snapshots/" + commit);
        Files.createDirectories(snapshot);
        byte[] header = GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L);
        Files.write(snapshot.resolve("bge-m3-Q8_0.gguf"), header);
        var api = TestHttpServers.loopback();
        api.createContext("/", x -> {
            byte[] body = ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"bge-m3-Q8_0.gguf\",\"size\":"
                    + header.length + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            try (x) { x.getResponseBody().write(body); }
        });
        api.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
        var d = settings(List.of(ref));
        try (var r = new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), null, d.contextSize(), 1, d.models(),
                false, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log()))) {
            assertEquals(Capability.CHAT, r.models().use(ref), "before: its name says chat");
            List<Found> leased = new CopyOnWriteArrayList<>();
            r.leases(Capability.CHAT, leasing(f -> { throw new AssertionError("leased for its name, not its header"); }));
            r.leases(Capability.EMBEDDING, leasing(f -> {
                leased.add(f);
                return r.models().lease(f, 0, 1, x -> () -> {});
            }));
            r.warm();
            assertEquals(1, leased.size());
            assertEquals(Capability.EMBEDDING, leased.getFirst().use());
            assertEquals(Capability.EMBEDDING, r.models().use(ref));
        } finally { TestHttpServers.stop(api); }
    }

    /**
     * A reranker on a branch whose name doesn't say so: the lookup refuses it for chat once its header is here, and
     * warm leases it for reranking, as that header says, rather than failing the start.
     */
    @Test
    void warmLeasesAReferenceThatTurnsOutToBeARerankerForReranking() throws Exception {
        String ref = "someone/Scorer-GGUF@main:Q8_0";
        String commit = "c".repeat(40);
        Path snapshot = dir.resolve("hf/models--someone--Scorer-GGUF/snapshots/" + commit);
        Files.createDirectories(snapshot);
        byte[] header = GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L);
        Files.write(snapshot.resolve("Scorer-Q8_0.gguf"), header);
        var api = TestHttpServers.loopback();
        api.createContext("/", x -> {
            byte[] body = ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"Scorer-Q8_0.gguf\",\"size\":"
                    + header.length + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            try (x) { x.getResponseBody().write(body); }
        });
        api.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
        var d = settings(List.of(ref));
        try (var r = new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), null, d.contextSize(), 1, d.models(),
                false, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log()))) {
            assertEquals(Capability.CHAT, r.models().use(ref), "before: its name says chat");
            List<Found> leased = new CopyOnWriteArrayList<>();
            r.leases(Capability.CHAT, leasing(f -> { throw new AssertionError("leased for its name, not its header"); }));
            r.leases(Capability.RERANK, leasing(f -> {
                leased.add(f);
                return r.models().lease(f, 0, 1, x -> () -> {});
            }));
            r.warm();
            assertEquals(1, leased.size());
            assertEquals(Capability.RERANK, leased.getFirst().use());
        } finally { TestHttpServers.stop(api); }
    }

    /**
     * The other way round: a reference whose name says "rerank" but whose header, once fetched, has no rank pooling. The
     * lookup refuses it for reranking then, and warm leases it for chat, as that header says, rather than failing the start.
     */
    @Test
    void warmLeasesAReferenceNamedForRerankingThatIsntOneForChat() throws Exception {
        String ref = "someone/Scorer-Reranker-GGUF@main:Q8_0";
        String commit = "c".repeat(40);
        Path snapshot = dir.resolve("hf/models--someone--Scorer-Reranker-GGUF/snapshots/" + commit);
        Files.createDirectories(snapshot);
        byte[] header = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        Files.write(snapshot.resolve("Scorer-Reranker-Q8_0.gguf"), header);
        var api = TestHttpServers.loopback();
        api.createContext("/", x -> {
            byte[] body = ("{\"sha\":\"" + commit + "\",\"siblings\":[{\"rfilename\":\"Scorer-Reranker-Q8_0.gguf\",\"size\":"
                    + header.length + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, body.length);
            try (x) { x.getResponseBody().write(body); }
        });
        api.start();
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(false).token(null)
                .endpoint(java.net.URI.create("http://127.0.0.1:" + api.getAddress().getPort())).build();
        var d = settings(List.of(ref));
        try (var r = new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), null, d.contextSize(), 1, d.models(),
                false, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log()))) {
            assertEquals(Capability.RERANK, r.models().use(ref), "before: its name says reranking");
            List<Found> leased = new CopyOnWriteArrayList<>();
            r.leases(Capability.RERANK, leasing(f -> { throw new AssertionError("leased for its name, not its header"); }));
            r.leases(Capability.CHAT, leasing(f -> {
                leased.add(f);
                return r.models().lease(f, 0, 1, x -> () -> {});
            }));
            r.warm();
            assertEquals(1, leased.size());
            assertEquals(Capability.CHAT, leased.getFirst().use());
            assertEquals(Capability.CHAT, r.models().use(ref), "after: its header, which has no rank pooling");
        } finally { TestHttpServers.stop(api); }
    }

    /**
     * A lookup's refusal whose model is for the use it was looked up for (a voice activity detector, which a catalogue
     * set of no use of its own is found for as chat, and refused for it) fails the start as it was thrown: warm looks
     * again only for a model it now knows is for another use, as a reranker its name didn't say was one is.
     */
    @Test
    void warmRethrowsARefusalThatLeavesTheUseAsItWas() {
        try (var r = new LocalRuntime(settings(List.of("silero-vad")))) {
            r.leases(Capability.CHAT, leasing(f -> { throw new AssertionError("refused before it is leased"); }));
            var e = assertThrows(IllegalArgumentException.class, r::warm);
            assertTrue(e.getMessage().startsWith("silero-vad is "), e.getMessage());
            assertEquals(List.of(), r.pool().entries());
        }
    }

    /**
     * Transcription's sets run on two engines' providers: a Qwen3-ASR set warms through the one registered for
     * llama.cpp's, and a whisper.cpp file through the one that runs files, whichever was registered first; and one that
     * runs no files is never given one.
     */
    @Test
    void warmLeasesATranscriptionModelFromTheProviderForItsEngine() throws Exception {
        Path whisper = Files.writeString(dir.resolve("ggml-whisper-tiny.bin"), "x");
        var set = ModelCatalog.require("qwen3-asr-0.6b");
        Path snapshot = dir.resolve("hf/models--ggml-org--Qwen3-ASR-0.6B-GGUF/snapshots")
                .resolve(set.parts().getFirst().primary().revision());
        Files.createDirectories(snapshot);
        for (var p : set.parts()) Files.writeString(snapshot.resolve(p.primary().file()), "x");
        List<String> asrLeased = new CopyOnWriteArrayList<>(), whisperLeased = new CopyOnWriteArrayList<>();
        try (var r = new LocalRuntime(settings(List.of("qwen3-asr-0.6b", whisper.toString())))) {
            r.leases(Capability.TRANSCRIPTION, Set.of("llama.cpp"), false, leasing(f -> {
                asrLeased.add(f.id());
                return r.models().lease(f, 0, 1, x -> () -> {});
            }));
            r.leases(Capability.TRANSCRIPTION, Set.of("whisper.cpp"), leasing(f -> {
                whisperLeased.add(f.id());
                return r.models().lease(f, 0, 1, x -> () -> {});
            }));
            r.warm();
            assertEquals(List.of("qwen3-asr-0.6b"), asrLeased);
            assertEquals(List.of(whisper.toString()), whisperLeased);
        }
    }

    /** A model whose use no provider here runs fails the start, rather than every request for it after. */
    @Test
    void warmRefusesAModelNoProviderHereRuns() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var r = new LocalRuntime(settings(List.of(path)))) {
            r.leases(Capability.TRANSCRIPTION, leasing(f -> { throw new AssertionError("not for chat"); }));
            var e = assertThrows(IllegalStateException.class, r::warm);
            assertEquals(path + " is for chat, which no engine module here runs", e.getMessage());
        }
    }

    /**
     * A catalogue model no provider here runs is refused before it is downloaded, not after: the hub is offline, so a
     * download would fail with an UncheckedIOException rather than say what is missing.
     */
    @Test
    void warmRefusesAModelNoProviderHereRunsBeforeDownloadingIt() {
        try (var r = new LocalRuntime(settings(List.of("kokoro")))) {
            r.leases(Capability.CHAT, leasing(f -> { throw new AssertionError("not for speech"); }));
            var e = assertThrows(IllegalStateException.class, r::warm);
            assertEquals("kokoro is for speech, which no engine module here runs", e.getMessage());
            assertEquals(List.of(), logged, "nothing downloaded");
        }
    }

    /** Nothing to warm: nothing found, nothing leased. */
    @Test
    void warmWithNoModelsDoesNothing() {
        try (var r = new LocalRuntime(settings(List.of()))) {
            r.warm();
            assertEquals(List.of(), r.pool().entries());
        }
    }

    /**
     * An explicit load leases through its use's provider as a request's load does (#733), unless the model is loaded, and
     * a pin pins through it; each logs "loaded" only when it loaded the model. A model not downloaded is found only by
     * find(), never by findDownloaded, which says so.
     */
    @Test
    void loadAndPinGoThroughTheUsesLeases() throws Exception {
        String a = chatGguf("a.gguf").toString(), b = chatGguf("b.gguf").toString();
        try (var r = new LocalRuntime(settings(List.of(a, b, "qwen3-4b")), MadeUp.small())) {   // not this machine's free memory
            List<ModelPool.Admission> admissions = new CopyOnWriteArrayList<>();
            r.leases(Capability.CHAT, new LocalRuntime.Leases() {
                @Override public ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission,
                                                         org.fornax4j.internal.LoadListener loads) {
                    admissions.add(admission);
                    return r.models().lease(f, 0, 1, admission, x -> {
                        loads.loaded(Duration.ofMillis(5));
                        return () -> {};
                    });
                }

                @Override public void pin(Found f, org.fornax4j.internal.LoadListener loads) {
                    r.models().pin(f, 0, 1, x -> {
                        loads.loaded(Duration.ofMillis(5));
                        return () -> {};
                    });
                }

                @Override public long sizeBytes(Found f) { return LocalModels.sizeBytes(f, 0); }
            });
            r.load(r.models().findDownloaded(a, Capability.CHAT));
            r.load(r.models().findDownloaded(a, Capability.CHAT));
            assertEquals(List.of(ModelPool.Admission.ON_DEMAND), admissions, "a loaded model isn't leased again, nor waited for");
            assertEquals(1, logged.stream().filter(s -> s.startsWith("loaded " + a + " in ")).count(), "loaded once: " + logged);
            r.pin(r.models().findDownloaded(b, Capability.CHAT));
            assertTrue(logged.stream().anyMatch(s -> s.startsWith("loaded " + b + " in ")), logged.toString());
            assertEquals(List.of(false, true), r.pool().entries().stream().map(ModelPool.Entry::pinned).toList());
            assertTrue(r.pool().entries().stream().allMatch(ModelPool.Entry::loaded));

            assertFalse(r.models().downloaded("qwen3-4b", Capability.CHAT));
            assertEquals(Map.of(), r.models().find("qwen3-4b", Capability.CHAT, false).files(), "started with it");
            var x = assertThrows(UnknownModelException.class, () -> r.models().findDownloaded("qwen3-4b", Capability.CHAT));
            assertTrue(x.getMessage().startsWith("no model qwen3-4b on disk here: it isn't downloaded"), x.getMessage());
        }
    }

    /**
     * An explicit load makes room as a request's load does (#733): an idle, unpinned model is unloaded for it, least
     * recently used first, and one in use never is. Here two models of 600 MiB each in a 1 GiB budget, on a machine whose
     * floor is kept: the second unloads the first, and with the first in use, the load goes over the budget beside it
     * (the floor holding) and unloads nothing.
     */
    @Test
    void anExplicitLoadMakesRoomAsARequestDoes() throws Exception {
        String a = chatGguf("a.gguf").toString(), b = chatGguf("b.gguf").toString(), c = chatGguf("c.gguf").toString();
        long big = 600L << 20;
        try (var r = new LocalRuntime(settings(List.of(a, b, c)), MadeUp.small())) {
            r.leases(Capability.CHAT, new LocalRuntime.Leases() {
                @Override public ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission,
                                                         org.fornax4j.internal.LoadListener loads) {
                    return r.models().lease(f, big, 1, admission, x -> () -> {});
                }

                @Override public void pin(Found f, org.fornax4j.internal.LoadListener loads) {
                    r.models().pin(f, big, 1, x -> () -> {});
                }

                @Override public long sizeBytes(Found f) { return LocalModels.sizeBytes(f, big); }
            });
            r.load(r.models().findDownloaded(a, Capability.CHAT));
            r.load(r.models().findDownloaded(b, Capability.CHAT));
            assertEquals(List.of(LocalModels.key(Capability.CHAT, b)), loadedKeys(r), "a, idle, was unloaded for b");

            try (var inUse = r.models().lease(r.models().findDownloaded(b, Capability.CHAT), big, 1, x -> () -> {})) {
                r.load(r.models().findDownloaded(c, Capability.CHAT));
                assertEquals(List.of(LocalModels.key(Capability.CHAT, b), LocalModels.key(Capability.CHAT, c)),
                        loadedKeys(r), "b, in use, stays: c goes over the budget beside it while the floor holds");
            }
        }
    }

    /**
     * An explicit load and a pin keep the machine's free-memory floor within the budget too (#733, "A: every load holds
     * the floor"): on a 16 GiB machine (a floor of 4 GiB) with 4 GiB and 100 MiB free, 400 MiB in the 1 GiB budget
     * (and the 512 MiB pin cap) would leave under the floor, and nothing idle can be unloaded, so each is refused and
     * nothing loads.
     */
    @Test
    void anExplicitLoadAndAPinKeepTheFloorWithinTheBudget() throws Exception {
        String a = chatGguf("a.gguf").toString();
        long big = 400L << 20;
        var tight = new MemoryReader(new MadeUp.Ram(new Memory.Room((4L << 30) + (100L << 20), 16L << 30),
                Memory.Trust.FIRM), GpuReader.UNKNOWN);
        try (var r = new LocalRuntime(settings(List.of(a)), tight)) {
            r.leases(Capability.CHAT, new LocalRuntime.Leases() {
                @Override public ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission,
                                                         org.fornax4j.internal.LoadListener loads) {
                    return r.models().lease(f, big, 1, admission, x -> () -> {});
                }

                @Override public void pin(Found f, org.fornax4j.internal.LoadListener loads) {
                    r.models().pin(f, big, 1, x -> () -> {});
                }

                @Override public long sizeBytes(Found f) { return LocalModels.sizeBytes(f, big); }
            });
            Found f = r.models().findDownloaded(a, Capability.CHAT);
            var load = assertThrows(NoRoomException.class, () -> r.load(f));
            assertTrue(load.getMessage().contains("under the 4 GB kept for the rest of it"), load.getMessage());
            var pin = assertThrows(NoRoomException.class, () -> r.pin(f));
            assertTrue(pin.getMessage().contains("under the 4 GB kept for the rest of it"), pin.getMessage());
            assertEquals(List.of(), loadedKeys(r));
        }
    }

    /** The keys of the models loaded in the runtime's pool, sorted. */
    private static List<String> loadedKeys(LocalRuntime r) {
        return r.pool().entries().stream().filter(ModelPool.Entry::loaded).map(ModelPool.Entry::key).sorted().toList();
    }

    /** The pool's pin cap is the settings': a pin past it is refused, naming the cap. */
    @Test
    void thePoolsPinCapIsTheSettings() throws Exception {
        Path a = chatGguf("a.gguf");   // a few bytes; with 100 more besides its files, over a 64-byte cap
        var d = settings(List.of());
        try (var r = new LocalRuntime(new LocalRuntime.Settings(d.hub(), 1L << 30, 64, null, 2048, 1, List.of(a.toString()), false,
                LocalRuntime.Loading.ON_REQUEST, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log()), MadeUp.small())) {
            Found f = r.models().findDownloaded(a.toString(), Capability.CHAT);
            var e = assertThrows(NoRoomException.class, () -> r.models().pin(f, 100, 1, x -> () -> {}));
            assertTrue(e.getMessage().contains("can't be pinned"), e.getMessage());
            assertEquals(List.of(), r.pool().entries().stream().filter(ModelPool.Entry::pinned).toList());
        }
    }

    /** Leases that size a model as its files and {@code extra} besides, by {@code sizing}, and lease or pin nothing. */
    static LocalRuntime.Leases sizing(java.util.function.ToLongFunction<Found> sizing) {
        return new LocalRuntime.Leases() {
            @Override public ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission,
                                                     org.fornax4j.internal.LoadListener loads) {
                throw new AssertionError("sizing loads nothing");
            }

            @Override public void pin(Found f, org.fornax4j.internal.LoadListener loads) {
                throw new AssertionError("sizing pins nothing");
            }

            @Override public long sizeBytes(Found f) { return sizing.applyAsLong(f); }
        };
    }

    /**
     * A model on disk is sized as its use's provider sizes a load (its files and what it takes besides) without being
     * loaded, and without being kept as found, so that a later load or {@code downloaded} finds it as it would have.
     * A model not on disk, one of a use nothing here runs, and one the provider can't size (a file it can't read, its
     * engine's library missing) have no sizes, rather than failing the listing that asks.
     */
    @Test
    void sizesAreWhatALoadWouldClaimForAModelOnDiskElseUnknown() throws Exception {
        Path a = chatGguf("a.gguf");
        long file = Files.size(a);
        try (var r = new LocalRuntime(settings(List.of(a.toString(), "qwen3-4b")), MadeUp.small())) {
            assertEquals(LocalRuntime.Sizes.UNKNOWN, r.sizes(a.toString(), Capability.CHAT), "no provider runs chat yet");
            java.util.concurrent.atomic.AtomicReference<RuntimeException> fails = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Error> breaks = new java.util.concurrent.atomic.AtomicReference<>();
            r.leases(Capability.CHAT, sizing(f -> {
                if (fails.get() != null) throw fails.get();
                if (breaks.get() != null) throw breaks.get();
                return LocalModels.sizeBytes(f, 1000);
            }));
            assertEquals(new LocalRuntime.Sizes(file + 1000, file), r.sizes(a.toString(), Capability.CHAT));
            assertEquals(Optional.empty(), r.models().found(Capability.CHAT, a.toString()), "sized, not kept as found");
            var listed = r.info(a.toString(), Capability.CHAT, Set.of());   // as fornax-api lists it
            assertEquals(file + 1000, listed.sizeBytes());
            assertEquals(file, listed.diskBytes());

            assertEquals(LocalRuntime.Sizes.UNKNOWN, r.sizes("qwen3-4b", Capability.CHAT), "started with it, not downloaded");
            assertEquals(LocalRuntime.Sizes.UNKNOWN, r.sizes("nobody/Nothing-GGUF:Q4_K_M", Capability.CHAT), "not served");
            fails.set(new IllegalStateException("its header can't be read"));
            assertEquals(LocalRuntime.Sizes.UNKNOWN, r.sizes(a.toString(), Capability.CHAT));
            fails.set(null);
            breaks.set(new UnsatisfiedLinkError("no fornax_llama"));
            assertEquals(LocalRuntime.Sizes.UNKNOWN, r.sizes(a.toString(), Capability.CHAT));
            breaks.set(null);
            Files.delete(a);
            assertEquals(LocalRuntime.Sizes.UNKNOWN, r.sizes(a.toString(), Capability.CHAT), "gone");
        }
    }

    /**
     * A pool's load as a report tells it (#733): the models it unloaded by id, a variant as the model it is a variant
     * of and merged with it, those the host says its caller may not know of left out, and the expected time as the pool
     * said it.
     */
    @Test
    void aLoadsReportNamesWhatItUnloadedByIdAndOnlyWhatItsCallerMayKnowOf() {
        try (var r = new LocalRuntime(settings(List.of()))) {
            var loading = new ModelPool.Loading("VIDEO:ltx", 30, List.of(
                    new ModelPool.Unloaded("CHAT:qwen3-4b", 10, java.time.Duration.ofSeconds(2)),
                    new ModelPool.Unloaded("IMAGE:flux2-klein (with llm /models/encoder.gguf)", 7, null),
                    new ModelPool.Unloaded("IMAGE:flux2-klein", 5, java.time.Duration.ofSeconds(4)),
                    new ModelPool.Unloaded("CHAT:secret", 3, null)), java.time.Duration.ofSeconds(9), true);
            r.reportsUnloaded(() -> key -> !key.equals("CHAT:secret"));
            org.fornax4j.api.LoadReport report = r.report("ltx", loading);
            assertEquals("ltx", report.model());
            assertEquals(java.time.Duration.ofSeconds(9), report.expectedLoad());
            assertEquals(List.of(
                    new org.fornax4j.api.LoadReport.Unloaded("qwen3-4b", 10, java.time.Duration.ofSeconds(2)),
                    new org.fornax4j.api.LoadReport.Unloaded("flux2-klein", 12, java.time.Duration.ofSeconds(4))),
                    report.unloaded(), "by id, the variant with its model; the hidden one left out");

            r.reportsUnloaded(() -> key -> { throw new IllegalStateException("a policy that is down, on purpose"); });
            assertEquals(List.of(), r.report("ltx", loading).unloaded(), "what can't be decided isn't told");
        }
    }
}
