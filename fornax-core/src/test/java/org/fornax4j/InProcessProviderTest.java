package org.fornax4j;

import org.fornax4j.gpu.GpuGate;
import org.fornax4j.gpu.WorkClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.CallTiming;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Message;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.Priority;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.api.Reply;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.TranscriptionStream;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.LoadListener;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** The engine-free part of the in-process providers, with an engine that echoes: no native library, no network. */
class InProcessProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /**
     * The default settings over {@code hub}, but with a tiny embedding model known by name, downloads as given, and
     * these models to start with.
     */
    static LocalRuntime.Settings settings(FornaxHub hub, boolean allowDownloads, String... models) {
        var d = LocalRuntime.Settings.defaults(hub);
        return new LocalRuntime.Settings(hub, d.budgetBytes(), d.idleTimeout(), d.contextSize(), d.parallel(), List.of(models),
                allowDownloads, Map.of("tiny-embedding", "org/tiny-embedding-GGUF:tiny.gguf"), Map.of(), d.wording(), d.pulls(), d.log());
    }

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
    }

    /** A GGUF header with no pooling type: the name decides, and these names say chat. */
    Path chatGguf(String name) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
    }

    Path embeddingGguf(String name) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
    }

    @Test
    void opensNothingItDoesntRun() {
        try (var p = new Echo(shared, hub())) {
            assertNull(p.open("no such model"), "names nothing: not an alias, a reference or a path");
            assertNull(p.open("whisper-base.en"), "a transcription model: another engine's");
            assertNull(p.open("flux2-klein"), "an image model: another engine's");
            assertNull(p.open(dir.resolve("gone.gguf").toString()), "a path with no file there");
        }
    }

    /** A catalogue model has the traits the catalogue declares for it, any other those its kind gives. */
    @Test
    void aModelHasTheTraitsItsKindGives() throws Exception {
        try (var p = new Echo(shared, hub())) {
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS), p.open("qwen3-4b").capabilities());
            assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS), p.open("qwen3-vl-4b").capabilities());
            assertEquals(Set.of(Capability.CHAT), p.open(chatGguf("model.gguf").toString()).capabilities());
            Model e = p.open(embeddingGguf("bge-m3.gguf").toString());
            assertEquals(Set.of(Capability.EMBEDDING), e.capabilities(), "an embedding GGUF, by its header");
            assertEquals(Set.of(Capability.EMBEDDING), p.open("tiny-embedding").capabilities(), "known by name");
            var u = assertThrows(UnsupportedCapabilityException.class, () -> e.as(Chat.class));
            assertEquals(Capability.CHAT, u.asked());
            assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.EMBEDDING), p.capabilities());
        }
    }

    @Test
    void aHandleCastPastItsTraitsIsRefused() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat c = (Chat) p.open(embeddingGguf("e5-embed.gguf").toString());   // the handle implements Chat for every model
            assertThrows(UnsupportedCapabilityException.class, () -> c.chat(List.of(Message.user("hi"))));
            assertTrue(p.loaded.isEmpty(), "refused before anything loaded");
        }
    }

    /**
     * A call on a variant of the model found ({@link Found#withFile}: an image set with another text encoder, #758) is
     * leased under a key of its own: never the model loaded with its own file, the same one for the same file however it
     * is named, and left out of the listing. A refusal of the variant is the request's, thrown as it is, before anything
     * loads.
     */
    @Test
    void aVariantIsAnotherModelInThePoolByItsFile() throws Exception {
        String path = chatGguf("model.gguf").toString();
        Path other = chatGguf("other.gguf"), link = Files.createSymbolicLink(dir.resolve("link.gguf"), other);
        java.util.function.UnaryOperator<Found> withOther = f -> f.withFile("gguf", other), withLink = f -> f.withFile("gguf", link);
        Function<Engine, Engine> same = e -> e;
        try (var p = new Echo(shared, hub())) {
            Engine own = p.call(path, Capability.CHAT, same);
            Engine variant = p.call(path, Capability.CHAT, withOther, same);
            assertNotSame(own, variant);
            assertSame(variant, p.call(path, Capability.CHAT, withLink, same), "the same file, however it is named");
            assertSame(own, p.call(path, Capability.CHAT, same));
            assertEquals(2, p.loaded.size());
            String key = LocalModels.key(Capability.CHAT, path);
            assertEquals(List.of(key, key + LocalModels.VARIANT + "gguf " + other.toRealPath() + ")"),
                    p.pool().entries().stream().map(ModelPool.Entry::key).sorted().toList());
            assertEquals(List.of(path), p.models().stream().map(ModelInfo::id).toList(), "the variant has no name to list");
            var refused = new IllegalArgumentException("the request's");
            java.util.function.UnaryOperator<Found> refusing = f -> { throw refused; };
            assertSame(refused, assertThrows(IllegalArgumentException.class, () -> p.call(path, Capability.CHAT, refusing, same)),
                    "not a ModelRefusedException: the model is fine");
            var gone = assertThrows(IllegalStateException.class, () -> p.call(path, Capability.CHAT,
                    (java.util.function.UnaryOperator<Found>) f -> f.withFile("mmproj", other), same));
            assertTrue(gone.getMessage().contains("has no mmproj"), gone.getMessage());
            assertEquals(2, p.loaded.size(), "nothing more loaded");
            // unloading the model unloads its variants too: they have no name of their own to unload them by
            p.manage(path, LocalProvider.Action.UNLOAD);
            assertEquals(List.of(), p.pool().entries().stream().filter(ModelPool.Entry::loaded).map(ModelPool.Entry::key).toList());
        }
    }

    @Test
    void loadsOnceAndListsWhatIsLoaded() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            assertEquals(List.of(), p.models(), "nothing downloaded or loaded");
            Chat chat = p.open(path).as(Chat.class);
            assertEquals("hi", chat.chat(List.of(Message.user("hi"))).text());
            assertEquals("again", chat.chat(List.of(Message.user("again"))).text());
            assertEquals(1, p.loaded.size(), "kept in the pool between calls");
            var listed = p.models();
            assertEquals(List.of(path), listed.stream().map(ModelInfo::id).toList());
            assertEquals(Set.of(Capability.CHAT), listed.getFirst().capabilities());
            assertEquals(ModelInfo.State.LOADED, listed.getFirst().state());
            assertEquals(p.pool().entries().getFirst().sizeBytes(), listed.getFirst().residentBytes(), "what it holds of the budget");
            assertFalse(listed.getFirst().pinned());
        }
    }

    /**
     * A load, unload, pin or unpin goes through the runtime for a model of its uses, and answers with it as models()
     * lists it; a model of another use is null, for Fornax to ask the next provider, and a file not there is unknown. (A load
     * of a model not loaded is held to the machine's free memory, so the contract, on a made-up machine, tests that:
     * fornax-server's ModelsContract.)
     */
    @Test
    void managesTheModelsOfItsUsesAndNoOthers() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            assertNull(p.manage("kokoro", LocalProvider.Action.LOAD), "speech: not one of its uses");
            assertThrows(org.fornax4j.api.UnknownModelException.class,
                    () -> p.manage(dir.resolve("none.gguf").toString(), LocalProvider.Action.PIN), "no file there");
            p.open(path).as(Chat.class).chat(List.of(Message.user("hi")));   // loaded by a call
            ModelInfo pinned = p.manage(path, LocalProvider.Action.PIN);
            assertTrue(pinned.pinned());
            assertEquals(ModelInfo.State.LOADED, pinned.state());
            assertEquals(List.of(pinned), p.models());
            ModelInfo unloaded = p.manage(path, LocalProvider.Action.UNLOAD);
            long bytes = Files.size(Path.of(path));
            assertEquals(new ModelInfo(path, Set.of(Capability.CHAT), ModelInfo.State.NOT_LOADED, 0, bytes, bytes, false,
                    null, 8192, -1, "chat"),
                    unloaded, "unloaded, and so unpinned; its sizes as listed still");
            assertTrue(p.loaded.getFirst().closed);
            assertEquals(1, p.loaded.size(), "nothing loaded for it");
            // a size below 0, or one with an unload or unpin, is the caller's mistake: refused before anything is done
            assertEquals(IllegalArgumentException.class,
                    assertThrows(IllegalArgumentException.class, () -> p.manage(path, LocalProvider.Action.LOAD, -1))
                            .getClass());
            for (var a : List.of(LocalProvider.Action.UNLOAD, LocalProvider.Action.UNPIN))
                assertEquals(IllegalArgumentException.class,
                        assertThrows(IllegalArgumentException.class, () -> p.manage(path, a, 4096), a.toString())
                                .getClass(), a.toString());
            assertEquals(1, p.loaded.size(), "nothing loaded for them");
        }
    }

    /**
     * A call whose load doesn't fit (over a 1 GiB budget, on a made-up machine whose floor it would break) fails with
     * fornax-api's NoRoomException, by id, as from a server and as a load or pin in-process; and it is still fornax-core's,
     * so a catch of that (Studio's backend) still takes it.
     */
    @Test
    void aCallThatDoesntFitIsFornaxApisNoRoom() throws Exception {
        String path = chatGguf("model.gguf").toString();
        var d = settings(hub(), false, path);
        shared.put(LocalRuntime.class, new LocalRuntime(new LocalRuntime.Settings(d.hub(), 1L << 30, 1L << 29,
                d.idleTimeout(), d.contextSize(), d.parallel(), d.models(), d.allowDownloads(),
                LocalRuntime.Loading.ON_REQUEST, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log()),
                MadeUp.small()));
        try (var p = new Echo(shared, hub())) {
            p.extraBytes = 3L << 30;   // 6 GiB free less 3 is under the small machine's 4 GiB floor
            Chat chat = p.open(path).as(Chat.class);
            var e = assertThrows(org.fornax4j.api.NoRoomException.class, () -> chat.chat(List.of(Message.user("hi"))));
            assertInstanceOf(NoRoomException.class, e, "fornax-core's too");
            assertEquals(path, e.model(), "by id, not by pool key");
            assertFalse(e.getMessage().contains("CHAT:"), e.getMessage());
            assertTrue(e.needed() > 3L << 30, "" + e.needed());
            assertEquals(List.of(), p.loaded, "nothing loaded for it");
        }
    }

    /** A catalogue model's files in the test's Hugging Face cache, at the commits it pins: as a download leaves them. */
    void downloaded(String id) throws Exception {
        for (var part : ModelCatalog.byName(id).orElseThrow().parts()) {
            var s = part.sources().getFirst();
            cached(s.repo(), s.revision(), s.file());
        }
    }

    void cached(String repo, String commit, String file) throws Exception {
        Path r = dir.resolve("hf/models--" + repo.replace("/", "--"));
        Files.createDirectories(r.resolve("snapshots/" + commit));
        Files.createDirectories(r.resolve("refs"));
        Files.writeString(r.resolve("refs/main"), commit);
        Files.write(r.resolve("snapshots/" + commit + "/" + file), new byte[] {0});
    }

    /**
     * A model listed on disk and not loaded, of {@code bytes} (its files: nothing besides them here), of the kind its
     * traits say: an embedding model, a vision model, else a chat model.
     */
    static ModelInfo onDisk(String id, Set<Capability> traits, long bytes) {
        String kind = traits.contains(Capability.EMBEDDING) ? "embedding" : traits.contains(Capability.VISION) ? "vision"
                : "chat";
        // the default context, 8192 tokens: its file (a byte) says no trained window to cap it at
        return new ModelInfo(id, traits, ModelInfo.State.NOT_LOADED, 0, bytes, bytes, false, null, 8192, -1, kind);
    }

    /** A catalogue model {@link #downloaded} here, a byte a file, not loaded. */
    static ModelInfo onDisk(String id, Set<Capability> traits) {
        return onDisk(id, traits, ModelCatalog.byName(id).orElseThrow().parts().size());
    }

    /** What it would run without a download, with the traits a server lists them with; nothing loaded to list them. */
    @Test
    void listsTheDownloadedModelsItRunsAndTheEmbeddingsItKnowsByName() throws Exception {
        downloaded("qwen3-4b");
        downloaded("qwen3-vl-4b");
        downloaded("whisper-base.en");   // another engine's
        cached("org/tiny-embedding-GGUF", "c".repeat(40), "tiny.gguf");
        try (var p = new Echo(shared, hub())) {
            assertEquals(List.of(onDisk("qwen3-4b", Set.of(Capability.CHAT, Capability.TOOLS)),
                    onDisk("qwen3-vl-4b", Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS)),
                    onDisk("tiny-embedding", Set.of(Capability.EMBEDDING), 1)), p.models());
            assertTrue(p.loaded.isEmpty());
        }
    }

    /** A template that calls tools and thinks, by the GGUF's name: Qwen3's; any other has neither. */
    static Set<Capability> qwen3Template(Path gguf) {
        return gguf.getFileName().toString().startsWith("Qwen3-")
                ? Set.of(Capability.TOOLS, Capability.THINKING) : Set.of();
    }

    /**
     * A chat model that isn't the catalogue's lists what its template can do once its GGUF is here, as a server lists
     * it, and is opened with the same traits; nothing is loaded to read it. A catalogue model lists what the catalogue
     * declares, whatever its file's template says, and its file isn't read. A model that isn't for chat gets none of
     * it, whatever its file holds.
     */
    @Test
    void aChatModelListsWhatItsTemplateCanDo() throws Exception {
        downloaded("qwen3-0.6b");
        downloaded("qwen3-vl-4b");
        cached("org/tiny-embedding-GGUF", "c".repeat(40), "tiny.gguf");
        try (var p = new Echo(shared, hub())) {
            p.template = gguf -> Set.of();   // no file's template says anything
            var qwen = onDisk("qwen3-0.6b", Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING));
            assertEquals(List.of(qwen, onDisk("qwen3-vl-4b", Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS)),
                    onDisk("tiny-embedding", Set.of(Capability.EMBEDDING), 1)), p.models(), "as the catalogue declares");
            assertEquals(qwen.capabilities(), p.open("qwen3-0.6b").capabilities(), "opened as listed");
            assertEquals(List.of(), p.templatesRead, "a catalogue model's file isn't read");
            p.template = gguf -> Set.of(Capability.TOOLS);   // every file's template calls tools
            assertEquals(Set.of(Capability.EMBEDDING), p.open("tiny-embedding").capabilities(), "only a chat model's");
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS), p.open(chatGguf("plain.gguf").toString()).capabilities(),
                    "a path's file is read");
            assertTrue(p.loaded.isEmpty(), "read from the files, not the loaded models");
        }
    }

    /**
     * An engine that reads no chat templates (jitllm) calls no tools and doesn't think: a catalogue model is listed and
     * opened with its kind's traits alone, not the catalogue's, a path's GGUF too, and no file's template is read.
     */
    @Test
    void anEngineThatReadsNoTemplatesListsOnlyWhatAModelsKindGives() throws Exception {
        downloaded("qwen3-0.6b");
        downloaded("hy-mt3-1.8b");
        try (var p = new Echo(shared, hub())) {
            p.readsTemplates = false;
            p.template = gguf -> Set.of(Capability.TOOLS);   // every file's template calls tools
            assertEquals(List.of(onDisk("qwen3-0.6b", Set.of(Capability.CHAT)),
                    onDisk("hy-mt3-1.8b", Set.of(Capability.CHAT))), p.models());
            assertEquals(Set.of(Capability.CHAT), p.open("qwen3-0.6b").capabilities(), "opened as listed");
            assertEquals(Set.of(Capability.CHAT, Capability.VISION), p.open("qwen3-vl-4b").capabilities(), "not downloaded");
            assertEquals(Set.of(Capability.CHAT), p.open(chatGguf("plain.gguf").toString()).capabilities(), "a path's file");
            assertEquals(List.of(), p.templatesRead, "no template read");
        }
    }

    /**
     * A model is listed titled by its GGUF's own name ({@code general.name}), as a server's /v1/models titles it; one
     * whose file names it not by its id.
     */
    @Test
    void aModelIsTitledByItsFilesOwnName() throws Exception {
        String named = Files.write(dir.resolve("named.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "general.name", "Qwen3 Local", "tokenizer.ggml.model", "gpt2")).toString();
        String plain = chatGguf("plain.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            p.open(named).as(Chat.class).chat(List.of(Message.user("hi")));
            p.open(plain).as(Chat.class).chat(List.of(Message.user("hi")));
            assertEquals(Map.of(named, "Qwen3 Local", plain, plain),
                    p.models().stream().collect(java.util.stream.Collectors.toMap(ModelInfo::id, ModelInfo::title)));
            assertEquals("Qwen3 Local", p.manage(named, LocalProvider.Action.PIN).title(),
                    "a model route's answer titles it as the listing does, as a server's does");
        }
    }

    /** A model loaded by its path is listed with its template's traits too, as a downloaded catalogue model is. */
    @Test
    void aLoadedModelListsWhatItsTemplateCanDo() throws Exception {
        String path = chatGguf("Qwen3-local.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            p.template = InProcessProviderTest::qwen3Template;
            p.open(path).as(Chat.class).chat(List.of(Message.user("hi")));
            assertEquals(List.of(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING)),
                    p.models().stream().map(ModelInfo::capabilities).toList());
        }
    }

    /**
     * Qwen3 4B Instruct 2507's template takes thinking, as llama.cpp reads it, but the catalogue knows the model doesn't
     * think: listed and opened without it, its tools kept. The same file by its path isn't the catalogue's set, so it
     * keeps llama.cpp's answer.
     */
    @Test
    void theCataloguesQwen3Instruct2507IsListedWithoutThinking() throws Exception {
        downloaded("qwen3-4b");
        try (var p = new Echo(shared, hub())) {
            p.template = InProcessProviderTest::qwen3Template;
            Set<Capability> tools = Set.of(Capability.CHAT, Capability.TOOLS);
            assertEquals(List.of(onDisk("qwen3-4b", tools)), p.models());
            assertEquals(tools, p.open("qwen3-4b").capabilities(), "opened as listed");
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING),
                    p.open(chatGguf("Qwen3-4B-Instruct-2507-Q4_K_M.gguf").toString()).capabilities(), "by its path");
        }
    }

    /**
     * A chat model opened before it is downloaded has no template to read yet: a reference's traits are read again on
     * each call until its GGUF is here (its first chat downloads it), so it says TOOLS from then on, and not read after
     * that. A catalogue model has the catalogue's from the start, and nothing to read.
     */
    @Test
    void aModelOpenedBeforeItsDownloadReadsItsTemplateOnceItIsHere() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.template = InProcessProviderTest::qwen3Template;
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), p.open("qwen3-0.6b").capabilities(),
                    "a catalogue model, not downloaded: as the catalogue declares");
            Model m = p.open("org/Qwen3-Chat-GGUF:Q4_K_M");
            assertEquals(Set.of(Capability.CHAT), m.capabilities(), "not downloaded: only what its kind gives");
            assertTrue(p.templatesRead.isEmpty(), "no file to read");
            cached("org/Qwen3-Chat-GGUF", "d".repeat(40), "Qwen3-Chat-Q4_K_M.gguf");
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), m.capabilities(), "here now");
            int read = p.templatesRead.size();
            p.template = gguf -> Set.of();
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), m.capabilities(), "kept once read");
            assertEquals(read, p.templatesRead.size(), "and not read again");
        }
    }

    @Test
    void theProvidersOfOneFornaxShareOnePoolThatClosesWithIt() throws Exception {
        var a = new Echo(shared, hub());
        var b = new Echo(shared, hub());
        try (var otherFornax = new SharedState(); var other = new Echo(otherFornax, hub())) {
            assertSame(a.pool(), b.pool());
            assertNotSame(a.pool(), other.pool(), "another Fornax, another budget");
        }
        String path = chatGguf("model.gguf").toString();
        a.open(path).as(Chat.class).chat(List.of(Message.user("hi")));
        var listed = b.models();
        assertEquals(List.of(path), listed.stream().map(ModelInfo::id).toList(), "loaded by a, in the pool b lists");
        assertEquals(ModelInfo.State.LOADED, listed.getFirst().state(), "listed loaded, as it is in the pool");
        assertTrue(listed.getFirst().residentBytes() > 0, listed.toString());
        a.close();
        assertEquals("still", b.open(path).as(Chat.class).chat(List.of(Message.user("still"))).text(), "a's close stops only a");
        assertEquals(1, a.loaded.size() + b.loaded.size(), "loaded once for both");
        b.close();
        assertFalse(a.loaded.getFirst().closed, "the pool is the Fornax's: it outlives its providers");
        shared.close();
        assertTrue(a.loaded.getFirst().closed, "and unloads with it");
        assertThrows(IllegalStateException.class, () -> a.pool().acquire("k", 1, () -> () -> {}));
    }

    @Test
    void closeCutsOffACallUnderWayAndRefusesTheRest() throws Exception {
        var p = new Echo(shared, hub());
        Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
        p.blockUntilStopped = true;
        var call = CompletableFuture.supplyAsync(() -> chat.chat(List.of(Message.user("take your time"))));
        assertTrue(p.started.await(10, TimeUnit.SECONDS));
        p.close();
        var e = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
        assertEquals("this Fornax is closed", e.getCause().getMessage());
        assertTrue(p.loaded.getFirst().stopped, "the engine was told to stop");
        assertFalse(p.loaded.getFirst().closed, "unloaded by the Fornax, after its providers");
        shared.close();
        assertTrue(p.loaded.getFirst().closed);
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> chat.chat(List.of(Message.user("hi")))).getMessage());
        assertThrows(IllegalStateException.class, () -> chat.chatAsync(List.of(Message.user("hi"))));
        assertThrows(IllegalStateException.class, () -> p.open("qwen3-4b"));
        assertThrows(IllegalStateException.class, p::models);
        p.close();   // again: nothing more to do
    }

    /**
     * close() stops only the engine call under way: work that makes several (fornax-sd's images, one after another)
     * checks between them, so the rest aren't made for nothing while the Fornax's close waits for the model.
     */
    @Test
    void closeStopsWorkOfSeveralEngineCallsBetweenThem() throws Exception {
        var p = new Echo(shared, hub());
        Embedder embedder = p.open("tiny-embedding").as(Embedder.class);
        cached("org/tiny-embedding-GGUF", "c".repeat(40), "tiny.gguf");
        p.blockUntilStopped = true;
        var call = CompletableFuture.supplyAsync(() -> embedder.embed(List.of("first", "second")));
        assertTrue(p.started.await(10, TimeUnit.SECONDS));
        p.close();
        var e = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
        assertEquals("this Fornax is closed", e.getCause().getMessage());
        assertEquals(1, p.threads.size(), "the second engine call was made after close()");
    }

    /** An engine that fails to stop doesn't keep close() from stopping the others: the first failure, the rest in it. */
    @Test
    void closeStopsEveryCallPastAStopThatFails() throws Exception {
        var p = new Echo(shared, hub());
        p.blockUntilStopped = true;
        p.stopFails = true;
        List<CompletableFuture<Reply>> calls = List.of(
                p.open(chatGguf("a.gguf").toString()).as(Chat.class).chatAsync(List.of(Message.user("a"))),
                p.open(chatGguf("b.gguf").toString()).as(Chat.class).chatAsync(List.of(Message.user("b"))));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (p.threads.size() < 2 && System.nanoTime() < deadline) LockSupport.parkNanos(1_000_000);
        assertEquals(2, p.threads.size(), "both under way");
        var e = assertThrows(IllegalStateException.class, p::close);
        assertEquals("stop failed", e.getMessage());
        assertEquals(1, e.getSuppressed().length, "the other's failure, in the first");
        for (var call : calls) {
            var x = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
            assertEquals("this Fornax is closed", x.getCause().getMessage());
        }
        assertTrue(p.loaded.stream().allMatch(m -> m.stopped), "each engine was told to stop");
    }

    /** Closed while it found or loaded its model, a call fails as one closed under way does, whatever the load said. */
    @Test
    void aCallWhoseModelCouldntLoadAsTheFornaxClosedSaysItIsClosed() throws Exception {
        var p = new Echo(shared, hub());
        Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
        p.onLoad = () -> {
            p.close();
            throw new IllegalStateException("loading was cut short");
        };
        var e = assertThrows(IllegalStateException.class, () -> chat.chat(List.of(Message.user("hi"))));
        assertEquals("this Fornax is closed", e.getMessage());
        assertEquals("loading was cut short", e.getCause().getMessage());
    }

    /** The pool closes after the providers: a call in between, or one the pool refuses, says what an async one does. */
    @Test
    void aCallAfterThePoolClosedSaysTheFornaxIsClosed() throws Exception {
        var p = new Echo(shared, hub());
        Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
        shared.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class,
                () -> chat.chat(List.of(Message.user("hi")))).getMessage(), "not the pool's own \"pool is closed\"");
    }

    @Test
    void anAsyncCallRunsOffTheCallingThread() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            Reply r = chat.chatAsync(List.of(Message.user("later"))).get(10, TimeUnit.SECONDS);
            assertEquals("later", r.text());
            assertTrue(p.threads.getFirst().startsWith("fornax-in-process"), p.threads.toString());
        }
    }

    @Test
    void cancellingAnAsyncCallStopsTheEngineAndFreesTheModel() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            p.blockUntilStopped = true;
            var f = chat.chatAsync(List.of(Message.user("take your time")));
            assertTrue(p.started.await(10, TimeUnit.SECONDS));
            assertTrue(f.cancel(true));
            assertTrue(f.isCancelled());
            p.blockUntilStopped = false;
            // the lease is given back once the engine stops: another call gets the model
            assertEquals("next", chat.chatAsync(List.of(Message.user("next"))).get(10, TimeUnit.SECONDS).text());
            assertTrue(p.loaded.getFirst().stopped);
        }
    }

    @Test
    void anAsyncCallFailsWithTheExceptionItself() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            var e = assertThrows(ExecutionException.class, () -> chat.chatAsync(List.of(Message.user("fail"))).get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, e.getCause());
        }
    }

    @Test
    void anAsyncCallAfterTheFornaxClosedIsRefused() throws Exception {
        var p = new Echo(shared, hub());
        Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
        shared.close();   // the Fornax closes its shared state after its providers; this one was left open
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class,
                () -> chat.chatAsync(List.of(Message.user("hi")))).getMessage());
    }

    @Test
    void aVisionModelChatsWithImagesToo() {
        assertEquals(Set.of(Capability.CHAT, Capability.VISION), LocalModels.traits(Capability.CHAT,
                org.fornax4j.hub.ModelCatalog.byName("qwen3-vl-4b").orElseThrow()));
        assertEquals(Set.of(Capability.CHAT), LocalModels.traits(Capability.CHAT, null));
        assertEquals(Set.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE),
                LocalModels.traits(Capability.TRANSCRIPTION, null),
                "a whisper.cpp file times its words and takes a language");
        assertEquals(Set.of(Capability.EMBEDDING), LocalModels.traits(Capability.EMBEDDING, null));
    }

    /** A model of a kind its use doesn't take (a song model named for chat) can be asked nothing, as on a server. */
    @Test
    void aSetOfAKindItsUseDoesntTakeHasNoTraits() {
        var song = org.fornax4j.hub.ModelCatalog.all().stream()
                .filter(m -> m.kind() == org.fornax4j.hub.ModelSet.Kind.SONG).findFirst().orElseThrow();
        assertEquals(Set.of(), LocalModels.traits(Capability.CHAT, song));
    }

    /** A failed model's detail, as an engine's or a worker's message has it: a path and a pid a caller isn't told. */
    static final String GPU = "the model failed (rc=17): a computation failed in worker fornax-1 (pid 4242) on"
            + " /home/someone/models/m.gguf (the cause: vk::DeviceLostError)";
    static final String LOST = "the model failed (rc=17): ggml_vulkan: the GPU device was lost;"
            + " restart the application";

    /**
     * A failed model is fornax-api's ModelFailedException, with the server's short message rather than the engine's
     * (no path, no pid), and the engine's as its cause; sync, async, and the pool's refusal to load alike.
     */
    @Test
    void aFailedModelIsToldAsTheServerTellsIt() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            var e = assertThrows(org.fornax4j.api.ModelFailedException.class,
                    () -> chat.chat(List.of(Message.user("gpu"))));
            assertFalse(e instanceof ModelFailedException, "fornax-api's own, as the remote side throws");
            assertEquals(org.fornax4j.api.ModelFailedException.FAILED, e.getMessage());
            assertFalse(e.deviceLost());
            assertEquals(GPU, e.getCause().getMessage(), "the detail is the cause");

            var lost = assertThrows(org.fornax4j.api.ModelFailedException.class,
                    () -> chat.chat(List.of(Message.user("lost"))));
            assertEquals(org.fornax4j.api.ModelFailedException.DEVICE_LOST, lost.getMessage());
            assertTrue(lost.deviceLost());

            var async = assertThrows(ExecutionException.class,
                    () -> chat.chatAsync(List.of(Message.user("gpu"))).get(10, TimeUnit.SECONDS)).getCause();
            assertInstanceOf(org.fornax4j.api.ModelFailedException.class, async);
            assertFalse(async instanceof ModelFailedException);
            assertEquals(org.fornax4j.api.ModelFailedException.FAILED, async.getMessage());
        }
    }

    @Test
    void aLoadThePoolRefusesForAFailedModelIsToldTheSame() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            // not a lost device's message: the pool would note it for the whole process (Stranded.PROCESS)
            p.onLoad = () -> { throw new ModelFailedException(GPU); };
            var e = assertThrows(org.fornax4j.api.ModelFailedException.class,
                    () -> chat.chat(List.of(Message.user("hi"))));
            assertFalse(e instanceof ModelFailedException);
            assertEquals(org.fornax4j.api.ModelFailedException.FAILED, e.getMessage());
            assertEquals(GPU, e.getCause().getMessage());
        }
    }

    // ---- what the lookup refuses, and what the request does ----

    /**
     * A name of another kind is the lookup's refusal, a ModelRefusedException (a server's 400 on model), with the
     * lookup's message; sync and async alike, and before anything loads.
     */
    @Test
    void aModelTheLookupRefusesIsModelRefused() throws Exception {
        try (var p = new Echo(shared, hub())) {
            var e = assertThrows(ModelRefusedException.class, () -> p.call("kokoro", Capability.CHAT, (Engine x) -> "no"));
            assertTrue(e.getMessage().startsWith("kokoro is a"), e.getMessage());
            assertTrue(e.getMessage().contains("chat takes"), e.getMessage());
            assertInstanceOf(IllegalArgumentException.class, e.getCause());
            assertEquals(e.getMessage(), e.getCause().getMessage());
            var async = assertThrows(ExecutionException.class, () -> p.callAsync("kokoro", Capability.CHAT,
                    (Engine x, CompletableFuture<String> out) -> "no").get(10, TimeUnit.SECONDS)).getCause();
            assertInstanceOf(ModelRefusedException.class, async);
            String file = chatGguf("x.gguf").toString();
            var path = assertThrows(ModelRefusedException.class, () -> p.call(file, Capability.IMAGE,
                    (Engine x) -> "no"), "a set named by path");
            assertTrue(path.getMessage().contains("needs several files"), path.getMessage());
            assertTrue(p.loaded.isEmpty());
        }
    }

    /**
     * A GGUF that is an encoder for another model to use (#590) is the lookup's refusal when it is opened, as when it is
     * called: a ModelRefusedException saying what it is (a server's 400 on model), not a plain IllegalArgumentException.
     */
    @Test
    void anEncoderIsModelRefusedWhenOpenedAsWhenCalled() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String umt5 = Files.write(dir.resolve("umt5-xxl-encoder-Q8_0.gguf"),
                    GgufHeaderTest.gguf("general.architecture", "t5encoder")).toString();
            var open = assertThrows(ModelRefusedException.class, () -> p.open(umt5));
            assertEquals(umt5 + " is " + LocalModelsTest.T5ENCODER, open.getMessage());
            var call = assertThrows(ModelRefusedException.class, () -> p.call(umt5, Capability.CHAT, (Engine x) -> "no"));
            assertEquals(open.getMessage(), call.getMessage());
            assertTrue(p.loaded.isEmpty());
        }
    }

    /** A load the engine refuses as an IllegalArgumentException (a file it has no model for) is the model's fault too. */
    @Test
    void aLoadThatRefusesTheModelIsModelRefused() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            p.onLoad = () -> { throw new IllegalArgumentException("model.gguf: no model this engine runs"); };
            var e = assertThrows(ModelRefusedException.class, () -> chat.chat(List.of(Message.user("hi"))));
            assertEquals("model.gguf: no model this engine runs", e.getMessage());
        }
    }

    /** The request's own fault, from the work on the model, stays a plain IllegalArgumentException: not the model's. */
    @Test
    void theRequestsOwnFaultIsAPlainIllegalArgument() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            var e = assertThrows(IllegalArgumentException.class, () -> chat.chat(List.of(Message.user("fail"))));
            assertFalse(e instanceof ModelRefusedException);
            var async = assertThrows(ExecutionException.class,
                    () -> chat.chatAsync(List.of(Message.user("fail"))).get(10, TimeUnit.SECONDS)).getCause();
            assertFalse(async instanceof ModelRefusedException);
        }
    }

    /** {@link #settings}, with models loaded only when told to ({@link LocalRuntime.Loading#EXPLICIT}). */
    static LocalRuntime.Settings explicit(FornaxHub hub, boolean allowDownloads, String... models) {
        var d = settings(hub, allowDownloads, models);
        return new LocalRuntime.Settings(d.hub(), d.budgetBytes(), d.pinCapBytes(), d.idleTimeout(), d.contextSize(),
                d.parallel(), d.models(), d.allowDownloads(), LocalRuntime.Loading.EXPLICIT, d.embeddings(),
                d.embeddingSha256(), d.wording(), d.pulls(), d.log());
    }

    /**
     * Where the runtime loads models only when told to, a call for a model not loaded is refused with its size, and
     * nothing is loaded; once the runtime loads it, calls run on it, and once it is unloaded, they are refused again.
     */
    @Test
    void aRuntimeThatLoadsOnlyWhenToldRefusesACallForAModelNotLoaded() throws Exception {
        String path = chatGguf("model.gguf").toString();
        shared.put(LocalRuntime.class, new LocalRuntime(explicit(hub(), false, path)));
        try (var p = new Echo(shared, hub())) {
            LocalRuntime runtime = LocalRuntime.in(shared);
            Chat chat = p.open(path).as(Chat.class);
            var refused = assertThrows(NotLoadedException.class, () -> chat.chat(List.of(Message.user("hi"))));
            assertEquals("CHAT:" + path, refused.key());
            assertEquals(Files.size(Path.of(path)), refused.sizeBytes(), "its size: its file");
            assertTrue(refused.getMessage().contains("is not loaded; load it first"), refused.getMessage());
            // fornax-api's type, named by id as a server's 409 names it (#952): its message and model() say the path,
            // not the pool key
            org.fornax4j.api.NotLoadedException api = refused;
            assertEquals(path, api.model());
            assertEquals(Files.size(Path.of(path)), api.sizeBytes());
            assertTrue(api.getMessage().startsWith(path + " is not loaded"), api.getMessage());
            assertFalse(api.getMessage().contains("CHAT:"), api.getMessage());
            assertEquals(List.of(), p.loaded, "nothing loaded for it");
            var async = assertThrows(ExecutionException.class, () -> chat.chatAsync(List.of(Message.user("hi")))
                    .get(10, TimeUnit.SECONDS));
            assertInstanceOf(org.fornax4j.api.NotLoadedException.class, async.getCause(), "async too");
            assertEquals(path, ((org.fornax4j.api.NotLoadedException) async.getCause()).model());
            assertEquals(List.of(), p.loaded);

            // a model on disk resolves, and is found as resolved, as a call there takes it by name (#1071)
            Resolved resolved = runtime.resolveForCall(path, Capability.CHAT);
            Found byResolved = runtime.forCall(resolved);
            assertEquals(runtime.forCall(path, Capability.CHAT).key(), byResolved.key());
            assertEquals(Path.of(path).toRealPath(), byResolved.file("gguf"));
            assertEquals(List.of(), p.loaded, "nothing loaded by resolving or finding it");

            runtime.load(runtime.models().findDownloaded(path, Capability.CHAT));
            assertEquals("hi", chat.chat(List.of(Message.user("hi"))).text());
            assertEquals("again", chat.chatAsync(List.of(Message.user("again"))).get(10, TimeUnit.SECONDS).text());
            assertEquals(1, p.loaded.size(), "loaded once, by the runtime");

            assertTrue(runtime.pool().unload("CHAT:" + path));
            assertThrows(NotLoadedException.class, () -> chat.chat(List.of(Message.user("hi"))), "refused again");
            assertEquals(1, p.loaded.size());
        }
    }

    /**
     * Where the runtime loads models only when told to, a call never downloads, even with downloads allowed: a model
     * not on disk is an UnknownModelException that says to download it, and the offline Hub is never asked.
     */
    @Test
    void aRuntimeThatLoadsOnlyWhenToldNeverDownloadsForACall() {
        shared.put(LocalRuntime.class, new LocalRuntime(explicit(hub(), true)));
        try (var p = new Echo(shared, hub())) {
            for (String name : List.of("qwen3-4b", "org/model-GGUF:Q4_K_M", "tiny-embedding")) {
                Capability use = name.contains("embedding") ? Capability.EMBEDDING : Capability.CHAT;
                var e = assertThrows(UnknownModelException.class, () -> p.call(name, use, (Engine x) -> "no"), name);
                assertTrue(e.getMessage().contains("isn't downloaded"), e.getMessage());
                assertTrue(e.getMessage().contains("fornax pull"), e.getMessage());
            }
            // nor a set run beside the model (a live transcription's silero-vad, #679)
            var vad = assertThrows(UnknownModelException.class,
                    () -> LocalRuntime.in(shared).companionForCall("silero-vad", ModelSet.Kind.VAD));
            assertTrue(vad.getMessage().startsWith("no model silero-vad on disk here: it isn't downloaded")
                    && vad.getMessage().contains("fornax pull silero-vad."), vad.getMessage());
            // nor is either resolved to a download (#1071)
            var ref = assertThrows(UnknownModelException.class,
                    () -> LocalRuntime.in(shared).resolveForCall("org/model-GGUF:Q4_K_M", Capability.CHAT));
            assertTrue(ref.getMessage().contains("isn't downloaded"), ref.getMessage());
            assertThrows(UnknownModelException.class,
                    () -> LocalRuntime.in(shared).resolveCompanionForCall("silero-vad", ModelSet.Kind.VAD));
            // nor is what was resolved elsewhere, with a file not on disk, downloaded for a call
            Resolved.File missing = Resolved.File.hub("gguf", "org/model-GGUF", "c".repeat(40), "model-Q4_K_M.gguf",
                    Resolved.By.SHA256, "a".repeat(64), null, null);
            Resolved elsewhere = new Resolved("org/model-GGUF:Q4_K_M", Capability.CHAT, List.of(missing),
                    new LocalModels.Found("CHAT:org/model-GGUF:Q4_K_M", "org/model-GGUF:Q4_K_M", Capability.CHAT, Map.of(),
                            null), null, false);
            var resolved = assertThrows(UnknownModelException.class, () -> LocalRuntime.in(shared).forCall(elsewhere));
            assertTrue(resolved.getMessage().contains("isn't downloaded"), resolved.getMessage());
            Resolved vadElsewhere = new Resolved("silero-vad", null, List.of(missing.as("model")), null, null, false);
            assertThrows(UnknownModelException.class, () -> LocalRuntime.in(shared).companionForCall(vadElsewhere));
            assertEquals(List.of(), p.loaded);
        }
    }

    /**
     * With downloads off (a server's runtime), a model of its own that isn't here is an UnknownModelException (a 404),
     * not a refusal; open() says so with the runtime's wording rather than returning null, which Fornax would turn into
     * a bare "no model here". A name nothing could find is still null, for the next provider.
     */
    @Test
    void aModelNotServedIsUnknownWithTheRuntimesWording() throws Exception {
        shared.put(LocalRuntime.class, new LocalRuntime(settings(hub(), false)));
        try (var p = new Echo(shared, hub())) {
            var open = assertThrows(UnknownModelException.class, () -> p.open("qwen3-4b"));
            assertTrue(open.getMessage().contains("Download it first: fornax pull qwen3-4b"), open.getMessage());
            var embedding = assertThrows(UnknownModelException.class, () -> p.open("tiny-embedding"), "known by name, not downloaded");
            assertTrue(embedding.getMessage().contains("isn't downloaded"), embedding.getMessage());
            assertThrows(UnknownModelException.class, () -> p.open("org/model-GGUF:Q4_K_M"), "a reference");
            String path = chatGguf("other.gguf").toString();
            var file = assertThrows(UnknownModelException.class, () -> p.open(path), "a file it wasn't started with");
            assertTrue(file.getMessage().contains("isn't one this application was started with"), file.getMessage());
            assertNull(p.open("no such model"));
            var call = assertThrows(IllegalArgumentException.class, () -> p.call("qwen3-4b", Capability.CHAT, (Engine x) -> "no"));
            assertInstanceOf(UnknownModelException.class, call);
            assertFalse(call instanceof ModelRefusedException);
        }
    }

    // ---- slots, extra bytes and warming ----

    /** A model's slots and extra bytes are its lease's: two calls at once on one model, its size counting the extra. */
    @Test
    void aModelsSlotsAndExtraBytesAreItsLease() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.slots = 2;
            p.extraBytes = 1000;
            Path path = chatGguf("model.gguf");
            Chat chat = p.open(path.toString()).as(Chat.class);
            p.blockUntilStopped = true;
            var a = chat.chatAsync(List.of(Message.user("a")));
            var b = chat.chatAsync(List.of(Message.user("b")));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (p.threads.size() < 2 && System.nanoTime() < deadline) LockSupport.parkNanos(1_000_000);
            assertEquals(2, p.threads.size(), "both under way at once: one slot would hold the second back");
            assertEquals(1, p.loaded.size(), "one model, two slots");
            assertEquals(Files.size(path) + 1000, p.pool().entries().getFirst().sizeBytes());
            p.blockUntilStopped = false;
            assertEquals("a", a.get(10, TimeUnit.SECONDS).text());
            assertEquals("b", b.get(10, TimeUnit.SECONDS).text());
        }
    }

    /** By default one slot and no extra: a second call waits for the first, and the size is the file's. */
    @Test
    void byDefaultAModelTakesOneCallAndCountsItsFiles() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Path path = chatGguf("model.gguf");
            Chat chat = p.open(path.toString()).as(Chat.class);
            p.blockUntilStopped = true;
            var a = chat.chatAsync(List.of(Message.user("a")));
            var b = chat.chatAsync(List.of(Message.user("b")));
            assertTrue(p.started.await(10, TimeUnit.SECONDS));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
            assertEquals(1, p.threads.size(), "the second waits for the model");
            assertEquals(Files.size(path), p.pool().entries().getFirst().sizeBytes());
            p.blockUntilStopped = false;
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
        }
    }

    /**
     * A provider registers its uses (not its other traits) with the runtime when it is made, so the runtime's warm()
     * loads a model it was started with through it, with its hooks, and a call after finds it loaded.
     */
    @Test
    void theRuntimeWarmsAModelThroughTheProviderForItsUse() throws Exception {
        Path path = chatGguf("model.gguf");
        shared.put(LocalRuntime.class, new LocalRuntime(settings(hub(), false, path.toString())));
        try (var p = new Echo(shared, hub())) {
            p.extraBytes = 7;
            LocalRuntime r = LocalRuntime.in(shared);
            assertEquals(Set.of(Capability.CHAT, Capability.EMBEDDING), r.leasable(), "its uses: vision is a trait");
            r.warm();
            assertEquals(1, p.loaded.size());
            assertEquals(Files.size(path) + 7, p.pool().entries().getFirst().sizeBytes());
            assertEquals("hi", p.open(path.toString()).as(Chat.class).chat(List.of(Message.user("hi"))).text());
            assertEquals(1, p.loaded.size(), "loaded by warm(), not again");
        }
    }

    /**
     * A streamed call that loads its model says so before its answer, and times its answer from the load's end; one on
     * the model loaded already says nothing, and has no load time.
     */
    @Test
    void aCallThatLoadsItsModelSaysSoAndOneOnALoadedModelDoesnt() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.onLoad = () -> sleep(60);
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply cold = chat.chat(ChatRequest.of(List.of(Message.user("hi"))), deltas::add);
            assertEquals(List.of(ChatDelta.Kind.LOADING, ChatDelta.Kind.LOADED, ChatDelta.Kind.TEXT),
                    deltas.stream().map(ChatDelta::kind).toList());
            assertTrue(deltas.get(1).load().compareTo(Duration.ofMillis(60)) >= 0, "the load, as it was timed: " + deltas);
            assertTrue(cold.load().compareTo(Duration.ofMillis(60)) >= 0, cold.toString());
            assertTrue(cold.firstToken().compareTo(Duration.ofMillis(60)) < 0, "from the load's end: " + cold);

            deltas.clear();
            Reply warm = chat.chat(ChatRequest.of(List.of(Message.user("again"))), deltas::add);
            assertEquals(List.of(new ChatDelta("again", false)), deltas);
            assertEquals(Duration.ZERO, warm.load());
            assertEquals(1, p.loaded.size());
        }
    }

    /** A call that loads its model times the load apart; one on the loaded model has none; a failed one is told nothing. */
    @Test
    void aCallsTimingKeepsItsLoadApartFromTheModelsOwnTime() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.onLoad = () -> sleep(60);
            String path = chatGguf("model.gguf").toString();
            var timing = new LoadListener.Timing();
            p.call(path, Capability.CHAT, timing, (Engine e) -> { sleep(20); return null; });
            CallTiming cold = timing.get();
            assertTrue(cold.loaded().compareTo(Duration.ofMillis(60)) >= 0, cold.toString());
            assertTrue(cold.waited().compareTo(Duration.ofMillis(60)) < 0, "a load isn't a wait: " + cold);
            assertTrue(cold.ran().compareTo(Duration.ofMillis(20)) >= 0, cold.toString());

            var warm = new LoadListener.Timing();
            p.call(path, Capability.CHAT, warm, (Engine e) -> null);
            assertEquals(Duration.ZERO, warm.get().loaded(), "loaded already");

            var failed = new LoadListener.Timing();
            assertThrows(IllegalStateException.class, () -> p.call(path, Capability.CHAT, failed,
                    (Engine e) -> { throw new IllegalStateException("failed"); }));
            assertNull(failed.get(), "a failed call has no timing");
        }
    }

    /** A model its host keeps pinned is pinned by the call that loads it: that pin's load is the call's load. */
    @Test
    void aCallsPinIsItsLoad() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.runtime().savedPins(id -> true);
            p.onLoad = () -> sleep(60);
            String path = chatGguf("model.gguf").toString();
            var timing = new LoadListener.Timing();
            p.call(path, Capability.CHAT, timing, (Engine e) -> null);
            assertTrue(p.pool().entries().getFirst().pinned(), "pinned by the call");
            assertTrue(timing.get().loaded().compareTo(Duration.ofMillis(60)) >= 0, timing.get().toString());
            assertTrue(timing.get().waited().compareTo(Duration.ofMillis(60)) < 0, "a pin's load isn't a wait: " + timing.get());
        }
    }

    /** A call off the calling thread is timed as one on it is, before its future completes. */
    @Test
    void anAsyncCallIsTimedToo() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.onLoad = () -> sleep(60);
            String path = chatGguf("model.gguf").toString();
            var timing = new LoadListener.Timing();
            p.callAsync(path, Capability.CHAT, timing, (Engine e, CompletableFuture<String> out) -> "done")
                    .get(10, TimeUnit.SECONDS);
            assertTrue(timing.get().loaded().compareTo(Duration.ofMillis(60)) >= 0, timing.get().toString());
        }
    }

    /** An async call that rewrites the set it found, as fornax-sd's upsampling does, is still told its model's load. */
    @Test
    void anAsyncCallThatRewritesItsSetIsToldItsLoad() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.onLoad = () -> sleep(60);
            String path = chatGguf("model.gguf").toString();
            List<Duration> loads = new CopyOnWriteArrayList<>();
            java.util.concurrent.atomic.AtomicInteger rewrites = new java.util.concurrent.atomic.AtomicInteger();
            String answer = p.callAsync(path, Capability.CHAT, f -> { rewrites.incrementAndGet(); return f; },
                    LoadListener.of(() -> {}, loads::add), (Engine e, CompletableFuture<String> out) -> "done")
                    .get(10, TimeUnit.SECONDS);
            assertEquals("done", answer);
            assertEquals(1, rewrites.get());
            assertEquals(1, loads.size(), "the listener told the load");
        }
    }

    /** An async call's answer can carry its timing (a chat's Reply::withTiming), its listener still told the load. */
    @Test
    void anAsyncCallsAnswerIsStampedWithItsTiming() throws Exception {
        try (var p = new Echo(shared, hub())) {
            p.onLoad = () -> sleep(60);
            String path = chatGguf("model.gguf").toString();
            List<Duration> loads = new CopyOnWriteArrayList<>();
            String stamped = p.callAsync(path, Capability.CHAT, LoadListener.of(() -> {}, loads::add),
                    (Engine e, CompletableFuture<String> out) -> "done",
                    (r, timing) -> r + " in " + timing.loaded().toMillis() / 60 + "+").get(10, TimeUnit.SECONDS);
            assertEquals("done in 1+", stamped, "the load, 60 ms or more, in the answer");
            assertEquals(1, loads.size(), "the listener still told the load");
        }
    }

    /** A call that waits its turn for a model in use counts the wait apart from the model's own time, with no load. */
    @Test
    void aCallQueuedForABusyModelCountsTheWait() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String path = chatGguf("model.gguf").toString();
            p.call(path, Capability.CHAT, (Engine e) -> null);   // loaded
            var inside = new CountDownLatch(1);
            Thread busy = Thread.ofVirtual().start(() -> p.call(path, Capability.CHAT, (Engine e) -> {
                inside.countDown();
                sleep(150);
                return null;
            }));
            assertTrue(inside.await(5, TimeUnit.SECONDS));
            var timing = new LoadListener.Timing();
            p.call(path, Capability.CHAT, timing, (Engine e) -> null);
            busy.join();
            CallTiming queued = timing.get();
            assertTrue(queued.waited().compareTo(Duration.ofMillis(100)) >= 0, "waited its turn: " + queued);
            assertEquals(Duration.ZERO, queued.loaded());
            assertTrue(queued.ran().compareTo(Duration.ofMillis(100)) < 0, "the wait isn't the model's: " + queued);
        }
    }

    /**
     * A listener that throws as the load begins fails the call as a failed load, before anything is loaded; one that
     * throws once the model has loaded fails it too, and gives the model back, loaded, for the next call.
     */
    @Test
    void aLoadListenerThatThrowsFailsTheCall() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String path = chatGguf("model.gguf").toString();
            var early = new IllegalStateException("not now");
            assertSame(early, assertThrows(IllegalStateException.class, () -> p.call(path, Capability.CHAT,
                    LoadListener.of(() -> { throw early; }, took -> {}), (Engine e) -> fail("ran"))));
            assertTrue(p.loaded.isEmpty(), "nothing loaded");

            var late = new IllegalStateException("too late");
            assertSame(late, assertThrows(IllegalStateException.class, () -> p.call(path, Capability.CHAT,
                    LoadListener.of(() -> {}, took -> { throw late; }), (Engine e) -> fail("ran"))));
            assertEquals(1, p.loaded.size());
            assertEquals("hi", p.open(path).as(Chat.class).chat(List.of(Message.user("hi"))).text(), "the lease given back");
            assertEquals(1, p.loaded.size(), "kept loaded");
        }
    }

    /**
     * A load that fails once its LOADING was told fails the call with the load's failure and tells no LOADED; the pool
     * keeps nothing of it, so the next call loads the model anew, and says so.
     */
    @Test
    void aLoadThatFailsAfterItsLoadingTellsNoLoaded() throws Exception {
        try (var p = new Echo(shared, hub())) {
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            p.onLoad = () -> { throw new ModelFailedException(GPU); };
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            var e = assertThrows(org.fornax4j.api.ModelFailedException.class,
                    () -> chat.chat(ChatRequest.of(List.of(Message.user("hi"))), deltas::add));
            assertEquals(GPU, e.getCause().getMessage());
            assertEquals(List.of(ChatDelta.loading()), deltas);
            assertTrue(p.loaded.isEmpty());

            p.onLoad = null;
            deltas.clear();
            assertEquals("hi", chat.chat(ChatRequest.of(List.of(Message.user("hi"))), deltas::add).text());
            assertEquals(List.of(ChatDelta.Kind.LOADING, ChatDelta.Kind.LOADED, ChatDelta.Kind.TEXT),
                    deltas.stream().map(ChatDelta::kind).toList());
            assertEquals(1, p.loaded.size());
        }
    }

    /**
     * Of two calls at once on a model not loaded, the one that loads it is told so; the other, waiting for that load,
     * is told nothing, has no load time, and its first token's time includes the wait.
     */
    @Test
    void aCallWaitingForAnothersLoadIsToldNothingAndWaitsInItsFirstToken() throws Exception {
        try (var p = new Echo(shared, hub())) {
            var loading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            p.onLoad = () -> {
                loading.countDown();
                try { release.await(); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
            };
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            List<ChatDelta> a = new CopyOnWriteArrayList<>(), b = new CopyOnWriteArrayList<>();
            var first = chat.chatAsync(ChatRequest.of(List.of(Message.user("a"))), a::add);
            assertTrue(loading.await(10, TimeUnit.SECONDS));
            var second = chat.chatAsync(ChatRequest.of(List.of(Message.user("b"))), b::add);
            sleep(100);
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            Reply waited = second.get(10, TimeUnit.SECONDS);
            assertEquals(List.of(ChatDelta.Kind.LOADING, ChatDelta.Kind.LOADED, ChatDelta.Kind.TEXT),
                    a.stream().map(ChatDelta::kind).toList());
            assertEquals(List.of(new ChatDelta("b", false)), b, "no LOADING, and no LOADED without one");
            assertEquals(Duration.ZERO, waited.load());
            assertTrue(waited.firstToken().compareTo(Duration.ofMillis(100)) >= 0, "the wait: " + waited);
            assertEquals(1, p.loaded.size());
        }
    }

    /**
     * A streamed call cancelled while its model loads: the load still finishes, and its model is pooled and given back
     * for the next call; the cancelled one is told nothing more, and doesn't start.
     */
    @Test
    void aCallCancelledWhileItsModelLoadsLeavesItPooled() throws Exception {
        try (var p = new Echo(shared, hub())) {
            var loading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            p.onLoad = () -> {
                loading.countDown();
                try { release.await(); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
            };
            Chat chat = p.open(chatGguf("model.gguf").toString()).as(Chat.class);
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            var reply = chat.chatAsync(ChatRequest.of(List.of(Message.user("a"))), deltas::add);
            assertTrue(loading.await(10, TimeUnit.SECONDS));
            assertTrue(reply.cancel(true));
            release.countDown();

            List<ChatDelta> next = new CopyOnWriteArrayList<>();
            assertEquals("b", chat.chat(ChatRequest.of(List.of(Message.user("b"))), next::add).text(), "its lease given back");
            assertEquals(List.of(new ChatDelta("b", false)), next, "loaded already");
            assertEquals(1, p.loaded.size());
            assertEquals(List.of(ChatDelta.loading()), deltas, "nothing after the cancel");
            assertEquals(1, p.threads.size(), "the cancelled call didn't start");
        }
    }

    /**
     * A call with no future of its own to cancel (a song's), cancelled while it waits for its model: its work never
     * starts, as an engine's stop doesn't reach a run that hasn't begun, and the model is given back for the next call.
     */
    @Test
    void aStoppingCallCancelledBeforeItStartsNeverRuns() throws Exception {
        try (var p = new Echo(shared, hub())) {
            var loading = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            p.onLoad = () -> {
                loading.countDown();
                try { release.await(); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
            };
            String id = chatGguf("model.gguf").toString();
            var ran = new java.util.concurrent.atomic.AtomicInteger();
            CompletableFuture<String> f = p.callAsyncStopping(id, Capability.CHAT, (Engine e) -> "ran " + ran.incrementAndGet());
            assertTrue(loading.await(10, TimeUnit.SECONDS));
            assertTrue(f.cancel(true));
            release.countDown();
            assertEquals("next", p.call(id, Capability.CHAT, (Engine e) -> "next"), "its lease given back");
            assertEquals(0, ran.get(), "the cancelled call's work didn't start");
        }
    }

    /**
     * A call's own memory is held against the budget while its work runs, and given back after (#460); one that can't
     * fit fails the call as a load would, naming the model by its id and what the call does, its model left loaded.
     */
    @Test
    void aCallsOwnMemoryIsHeldWhileItRuns() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String id = chatGguf("model.gguf").toString();
            assertEquals(1000L, p.call(id, Capability.CHAT, (Engine e) -> p.holding(id, Capability.CHAT, "echoing", 1000,
                    () -> p.pool().workingBytes())));
            assertEquals(0, p.pool().workingBytes(), "given back");
            assertThrows(IllegalStateException.class, () -> p.call(id, Capability.CHAT, (Engine x) -> p.holding(id,
                    Capability.CHAT, "echoing", 1000, () -> { throw new IllegalStateException("the engine failed"); })));
            assertEquals(0, p.pool().workingBytes(), "given back when the work fails, or the budget would shrink for good");
            var e =assertThrows(NoRoomException.class, () -> p.call(id, Capability.CHAT, (Engine x) -> p.holding(id,
                    Capability.CHAT, "echoing an hour", 1L << 50, () -> "no")));
            assertTrue(e.getMessage().startsWith(id + " echoing an hour needs"), e.getMessage());
            assertEquals(0, p.pool().workingBytes());
            assertEquals(1, p.loaded.size(), "its model still loaded, not unloaded for it");
        }
    }

    /**
     * Where the runtime loads models only when told to, a call's own memory unloads none of the models the host loaded
     * (#460): their next calls would be refused as not loaded. One that fits only with an idle model gone is refused.
     */
    @Test
    void aCallsOwnMemoryUnloadsNothingWhereModelsLoadOnlyWhenTold() throws Exception {
        String a = chatGguf("a.gguf").toString(), b = chatGguf("b.gguf").toString();
        var d = explicit(hub(), false, a, b);
        long size = Files.size(Path.of(a)) + 1000;
        shared.put(LocalRuntime.class, new LocalRuntime(new LocalRuntime.Settings(d.hub(), 3 * size, 3 * size,
                d.idleTimeout(), d.contextSize(), d.parallel(), d.models(), d.allowDownloads(), d.loading(),
                d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log())));
        try (var p = new Echo(shared, hub())) {
            p.extraBytes = 1000;
            LocalRuntime runtime = LocalRuntime.in(shared);
            runtime.load(runtime.models().findDownloaded(a, Capability.CHAT));
            runtime.load(runtime.models().findDownloaded(b, Capability.CHAT));
            // as a request's load, a would be unloaded for it: it fits beside b alone
            var e = assertThrows(NoRoomException.class, () -> p.call(b, Capability.CHAT, (Engine x) -> p.holding(b,
                    Capability.CHAT, "echoing", 3 * size / 2, () -> "no")));
            assertTrue(e.getMessage().contains("Nothing is unloaded"), e.getMessage());
            assertTrue(p.loaded.stream().noneMatch(x -> x.closed), "a and b still loaded");
            assertEquals("yes", p.call(b, Capability.CHAT, (Engine x) -> p.holding(b, Capability.CHAT, "echoing",
                    size / 2, () -> "yes")), "within the budget as things are");
        }
    }

    /** Cancelled while its work runs, a stopping call stops the model, and the future is cancelled. */
    @Test
    void aStoppingCallCancelledWhileItRunsStopsTheModel() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String id = chatGguf("model.gguf").toString();
            var started = new CountDownLatch(1);
            CompletableFuture<String> f = p.callAsyncStopping(id, Capability.CHAT, (Engine e) -> {
                started.countDown();
                while (!e.stopped) LockSupport.parkNanos(1_000_000);
                return "stopped";
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertTrue(f.cancel(true));
            assertEquals("next", p.call(id, Capability.CHAT, (Engine e) -> "next"), "the engine stopped: its lease given back");
            assertTrue(p.loaded.getFirst().stopped);
        }
    }

    /**
     * A stopping call told of its load, its answer stamped with its timing; and, of several engine calls (a
     * transcription's pieces), given the caller's future to check between them: cancelled during one, the engine is
     * stopped and no other begins, though the stopped one returns what it had.
     */
    @Test
    void aStoppingCallOfSeveralStepsBeginsNoneAfterACancel() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String id = chatGguf("model.gguf").toString();
            List<Duration> loads = new CopyOnWriteArrayList<>();
            assertEquals("done, timed", p.callAsyncStopping(id, Capability.CHAT, LoadListener.of(() -> {}, loads::add),
                    (Engine e, CompletableFuture<String> out) -> "done",
                    (r, timing) -> r + (timing != null ? ", timed" : "")).get(10, TimeUnit.SECONDS));
            assertEquals(1, loads.size(), "told of the load");
            var started = new CountDownLatch(1);
            var steps = new java.util.concurrent.atomic.AtomicInteger();
            CompletableFuture<String> f = p.callAsyncStopping(id, Capability.CHAT, LoadListener.NONE,
                    (Engine e, CompletableFuture<String> out) -> {
                        for (int i = 0; i < 3; i++) {
                            if (out.isDone()) throw new java.util.concurrent.CancellationException("cancelled");
                            steps.incrementAndGet();
                            started.countDown();
                            while (!e.stopped) LockSupport.parkNanos(1_000_000);
                        }
                        return "all";
                    }, (r, timing) -> r);
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertTrue(f.cancel(true));
            assertEquals("next", p.call(id, Capability.CHAT, (Engine e) -> "next"), "its lease given back");
            assertEquals(1, steps.get(), "no step begun after the cancel");
        }
    }

    /**
     * A cancel that comes as a stopping call ends, or after, never stops the next call on the model: tried many times,
     * the cancel racing each call's end, the next call never finds its engine stopped while it runs.
     */
    @Test
    void aLateCancelNeverStopsTheNextCall() throws Exception {
        try (var p = new Echo(shared, hub())) {
            String id = chatGguf("model.gguf").toString();
            for (int i = 0; i < 200; i++) {
                CompletableFuture<String> f = p.callAsyncStopping(id, Capability.CHAT, (Engine e) -> {
                    e.stopped = false;
                    return "done";
                });
                Thread.ofVirtual().start(() -> f.cancel(true));
                boolean stopped = p.call(id, Capability.CHAT, (Engine e) -> {
                    e.stopped = false;
                    LockSupport.parkNanos(200_000);
                    return e.stopped;
                });
                assertFalse(stopped, "the next call was stopped, at try " + i);
                try { f.get(10, TimeUnit.SECONDS); }
                catch (java.util.concurrent.CancellationException | ExecutionException x) { /* either way */ }
            }
        }
    }

    /**
     * Waits at least {@code ms} milliseconds, for a test that times what it waited: unlike {@link LockSupport#parkNanos},
     * which returns at once on a permit left from an earlier unpark of the thread (and may return early anyway).
     */
    static void sleep(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** An engine whose chat answers with the last message, and whose embeddings are an engine call for each text. */
    static final class Echo extends InProcessProvider {
        final List<Engine> loaded = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();
        final CountDownLatch started = new CountDownLatch(1);
        volatile boolean blockUntilStopped;
        /** Whether stop() throws, once it has stopped the engine. */
        volatile boolean stopFails;
        /** Run as a model loads, before it is made: to close or fail meanwhile. */
        volatile Runnable onLoad;

        /** What {@link #slots} and {@link #extraBytes} give: the hooks' defaults unless a test sets them. */
        volatile int slots = 1;
        volatile long extraBytes;
        /** What {@link #templateTraits} reads from a GGUF, standing in for a language engine's: none unless a test says. */
        volatile Function<Path, Set<Capability>> template = gguf -> Set.of();
        /** The GGUFs it was asked to read a template from. */
        final List<Path> templatesRead = new CopyOnWriteArrayList<>();

        /** Over the runtime in {@code shared}: the one there, else one {@link #withRuntime} makes over {@code hub}. */
        Echo(Shared shared, FornaxHub hub) {
            super(withRuntime(shared, hub), EnumSet.of(Capability.CHAT, Capability.VISION, Capability.EMBEDDING));
        }

        /** {@code shared}, with a runtime of the default settings over {@code hub}, its embedding model a tiny one. */
        static Shared withRuntime(Shared shared, FornaxHub hub) {
            shared.get(LocalRuntime.class, () -> new LocalRuntime(settings(hub, true)));
            return shared;
        }

        @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

        @Override protected AutoCloseable load(Found found) {
            if (onLoad != null) onLoad.run();
            var e = new Engine();
            loaded.add(e);
            return e;
        }

        @Override protected int slots(Found found) { return slots; }

        @Override public Set<Capability> templateTraits(Path gguf) {
            templatesRead.add(gguf);
            return template.apply(gguf);
        }

        /** Whether it reads templates, as llama.cpp's provider does, unless a test says it doesn't (as jitllm's). */
        volatile boolean readsTemplates = true;

        /** As llama.cpp's provider: a catalogue chat model has what the catalogue declares. */
        @Override public boolean readsTemplates() { return readsTemplates; }

        @Override protected long extraBytes(Found found) { return extraBytes; }

        @Override protected void stop(AutoCloseable model) {
            ((Engine) model).stopped = true;
            if (stopFails) throw new IllegalStateException("stop failed");
        }

        Reply answer(Engine e, List<Message> messages) {
            threads.add(Thread.currentThread().getName());
            started.countDown();
            while (blockUntilStopped && !e.stopped) LockSupport.parkNanos(1_000_000);
            String text = messages.getLast().content();
            if (text.equals("fail")) throw new IllegalArgumentException("a request the engine refuses");
            if (text.equals("gpu")) throw new ModelFailedException(GPU);
            if (text.equals("lost")) throw new ModelFailedException(LOST);
            return new Reply(text, "stop", 1, 1);
        }

        final class Handle extends InProcessProvider.Handle implements Chat, Embedder {
            Handle(String id, Set<Capability> traits) { super(id, traits); }

            @Override public Reply chat(List<Message> messages) {
                need(Capability.CHAT);
                return call(id(), Capability.CHAT, (Engine e) -> answer(e, messages));
            }

            @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
                need(Capability.CHAT);
                return callAsync(id(), Capability.CHAT, (Engine e, CompletableFuture<Reply> out) -> {
                    out.whenComplete((r, x) -> { if (out.isCancelled()) stop(e); });
                    return answer(e, messages);
                });
            }

            /**
             * As fornax-llama's: the model's load told through the pool, then the answer, as one piece; cancelled
             * while it loads, it tells nothing more and doesn't start.
             */
            @Override public CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta) {
                var into = new ChatAssembly(onDelta);
                CompletableFuture<Reply> reply = callAsync(id(), Capability.CHAT, LoadListener.of(into::loading, into::loaded),
                        (Engine e, CompletableFuture<Reply> out) -> {
                            into.rethrow();
                            if (into.cancelled()) throw new java.util.concurrent.CancellationException("cancelled before it started");
                            into.content(answer(e, request.messages()).text());
                            into.finish("stop");
                            return into.reply();
                        });
                reply.whenComplete((r, x) -> { if (reply.isCancelled()) into.cancel(); });
                return reply;
            }

            /** An engine call for each text, as fornax-sd draws one image after another: checked open between them. */
            @Override public org.fornax4j.api.Embeddings embed(List<String> texts) {
                need(Capability.EMBEDDING);
                return call(id(), Capability.EMBEDDING, (Engine e) -> {
                    for (String t : texts) {
                        checkOpen();
                        answer(e, List.of(Message.user(t)));
                    }
                    return new org.fornax4j.api.Embeddings(new float[0][], 0);
                });
            }
        }
    }

    // ---- live transcription ----

    /** A whisper.cpp file, by its name: what the provider below finds for transcription. */
    Path whisperFile() throws Exception { return Files.writeString(dir.resolve("ggml-whisper-tiny.bin"), "x"); }

    /** A second of a loud tone, then a second of silence: one turn, at 16 kHz. */
    static float[] oneTurn() {
        float[] x = new float[32000];
        java.util.Arrays.fill(x, 0, 16000, 0.5f);
        return x;
    }

    /**
     * A stream holds its memory against the budget, named for what it does, from listen() until it closes, and reads
     * each window with the model leased for that read; what it reads comes out as its Final.
     */
    @Test
    void aLiveTranscriptionHoldsItsMemoryWhileOpen() throws Exception {
        String id = whisperFile().toString();
        try (var p = new Hears(shared, hub())) {
            var vad = new ListeningTest.FakeVad();
            var finals = new CopyOnWriteArrayList<org.fornax4j.api.ListenEvent.Final>();
            var s = ((Hears.Handle) p.open(id)).listen(ListenOptions.of(16000), e -> {
                if (e instanceof org.fornax4j.api.ListenEvent.Final f) finals.add(f);
            }, vad);
            assertEquals(1000, p.pool().workingBytes(), "held from listen()");
            assertEquals(1, p.loaded.size(), "loaded by listen()");
            s.feed(oneTurn());
            s.finish().get(20, TimeUnit.SECONDS);
            assertEquals("heard", finals.getFirst().transcription().text());
            assertEquals(1, p.loaded.size(), "each read leases the model loaded");
            s.close();
            assertEquals(0, p.pool().workingBytes(), "given back once closed");
            assertTrue(vad.closed);
        }
    }

    /**
     * A live transcription's reads, run on the stream's own thread, are decided on by a {@link Gate} with the key of
     * the caller that opened the stream bound ({@link org.fornax4j.internal.CallScope}), as its listen() was.
     */
    @Test
    void aLiveTranscriptionsReadsAreDecidedForItsCaller() throws Exception {
        String id = whisperFile().toString();
        try (var p = new Hears(shared, hub())) {
            var asker = org.fornax4j.internal.CallScope.of("test", "listener");
            List<Object> keys = new CopyOnWriteArrayList<>();
            shared.get(LocalRuntime.class, () -> null).gate((model, kind) ->
                    keys.add(java.util.Objects.requireNonNullElse(org.fornax4j.internal.CallScope.key(), "none")));
            var vad = new ListeningTest.FakeVad();
            var s = org.fornax4j.internal.CallScope.call(asker,
                    () -> ((Hears.Handle) p.open(id)).listen(ListenOptions.of(16000), e -> {}, vad));
            try (s) {
                s.feed(oneTurn());
                s.finish().get(20, TimeUnit.SECONDS);
            }
            assertTrue(keys.size() >= 2, "listen() and its read decided: " + keys);
            assertTrue(keys.stream().allMatch(k -> k == asker), keys.toString());
        }
    }

    /** Closing the provider (its Fornax) closes its streams, stopping a read under way, and gives back what they hold. */
    @Test
    void closingTheProviderClosesItsStreams() throws Exception {
        String id = whisperFile().toString();
        var p = new Hears(shared, hub());
        p.blockUntilStopped = true;
        var vad = new ListeningTest.FakeVad();
        var s = ((Hears.Handle) p.open(id)).listen(ListenOptions.of(16000), e -> {}, vad);
        s.feed(oneTurn());
        assertTrue(p.reading.await(20, TimeUnit.SECONDS), "a read started");
        p.close();
        assertTrue(p.loaded.getFirst().stopped, "the read stopped");
        assertThrows(IllegalStateException.class, () -> s.feed(oneTurn()), "the stream is closed");
        assertEquals(0, p.pool().workingBytes());
        assertTrue(vad.closed);
    }

    /**
     * A stream whose memory doesn't fit is refused by listen(), as a call's own memory is, by the model's id and what
     * it does; its voice detector is closed, and nothing is held.
     */
    @Test
    void aStreamThatDoesntFitIsRefusedByListen() throws Exception {
        String id = whisperFile().toString();
        try (var p = new Hears(shared, hub())) {
            p.bytes = 1L << 50;
            var vad = new ListeningTest.FakeVad();
            var t = (Hears.Handle) p.open(id);
            var e = assertThrows(org.fornax4j.api.NoRoomException.class,
                    () -> t.listen(ListenOptions.of(48000), ev -> {}, vad));
            assertTrue(e.getMessage().startsWith(id + " listening at 48000 Hz needs"), e.getMessage());
            assertTrue(vad.closed);
            assertEquals(0, p.pool().workingBytes());
        }
    }

    /**
     * The provider closed once listen()'s call has taken the stream's hold, before the call returns (here, by the idle
     * model unloaded to make room for the hold): listen() fails, and gives back the hold and the voice detector.
     */
    @Test
    void aProviderClosedAsListenTakesItsHoldGivesItBack() throws Exception {
        String other = Files.writeString(dir.resolve("ggml-whisper-base.bin"), "x").toString();
        String id = whisperFile().toString();
        var p = new Hears(shared, hub());
        try {
            var t = (Hears.Handle) p.open(id);
            p.call(other, Capability.TRANSCRIPTION, (Engine e) -> e.onClose = p::close);
            p.call(id, Capability.TRANSCRIPTION, (Engine e) -> null);
            ModelPool pool = p.pool();
            long loaded = pool.entries().stream().mapToLong(ModelPool.Entry::sizeBytes).sum();
            p.bytes = pool.room("listening", 0).budgetBytes() - loaded + 1;   // fits only with the idle model unloaded
            var vad = new ListeningTest.FakeVad();
            assertThrows(IllegalStateException.class, () -> t.listen(ListenOptions.of(16000), ev -> {}, vad));
            assertTrue(p.loaded.getFirst().closed, "the idle model was unloaded for the hold, closing the provider");
            assertEquals(0, pool.workingBytes(), "the hold given back");
            assertTrue(vad.closed);
        } finally { p.close(); }
    }

    /** The turn's class, as the Fornax4j class of the same name ({@link GpuClasses#of} the other way). */
    static Priority classOf(GpuGate.Turn t) { return Priority.valueOf(t.priority().name()); }

    /** What {@link Engine#bindings} records for an unbinding (a list can't hold null). */
    static final GpuGate.Turn NO_TURN = new GpuGate("none", Duration.ZERO, Duration.ZERO).enter(WorkClass.LIVE, "none");

    /**
     * Each call runs with a turn of the GPU's gate, bound to its model while it runs and unbound after: a chat's is
     * interactive, and the gate counts it as running meanwhile (#914).
     */
    @Test
    void aCallRunsWithItsGpuTurnBoundToTheModel() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            long before = GpuGate.of("0").stats().interactiveTurns();
            GpuGate.Stats[] during = new GpuGate.Stats[1];
            GpuGate.Turn[] bound = new GpuGate.Turn[1];
            CallTiming[] timing = new CallTiming[1];
            Engine e = p.call(path, Capability.CHAT, LoadListener.also(LoadListener.NONE, t -> timing[0] = t), (Engine m) -> {
                during[0] = GpuGate.of("0").stats();
                bound[0] = m.turn;
                return m;
            });
            assertEquals(Priority.INTERACTIVE, classOf(bound[0]));
            assertEquals(1, during[0].interactiveRunning());
            assertEquals(before + 1, GpuGate.of("0").stats().interactiveTurns());
            assertEquals(0, GpuGate.of("0").stats().interactiveRunning(), "given back");
            assertEquals(List.of(bound[0], NO_TURN), e.bindings, "bound for the call, unbound after");
            assertEquals(Duration.ZERO, timing[0].gpuWaited(), "interactive work never waits for the GPU");
        }
    }

    /**
     * A chat's turn reads its prompt until its first piece: the consumer {@code markingFirstOutput} makes in the call's
     * work says the call's first output at its first piece, once, whether or not its caller takes the pieces; and a
     * call that fails or is stopped before its first piece ends its reading as its turn closes. A starved batch step
     * waits for it meanwhile (#1097).
     */
    @Test
    void aChatsFirstPieceEndsItsReading() throws Exception {
        String path = chatGguf("model.gguf").toString();
        var gate = GpuGate.of("0");
        try (var p = new Echo(shared, hub())) {
            int before = gate.stats().interactiveReading();
            List<String> got = new CopyOnWriteArrayList<>();
            List<String> states = new CopyOnWriteArrayList<>();
            List<Integer> reading = new CopyOnWriteArrayList<>();
            p.call(path, Capability.CHAT, (Engine m) -> {
                Consumer<String> pieces = InProcessProvider.markingFirstOutput(got::add);
                states.add(org.fornax4j.gpu.GpuGateTesting.state(m.turn));
                reading.add(gate.stats().interactiveReading() - before);
                pieces.accept("Hel");   // its first token: from the model's thread, as a stream's pieces may come
                var other = new Thread(() -> pieces.accept("lo"));
                other.start();
                try { other.join(); } catch (InterruptedException e) { throw new AssertionError(e); }
                states.add(org.fornax4j.gpu.GpuGateTesting.state(m.turn));
                reading.add(gate.stats().interactiveReading() - before);
                return m;
            });
            assertEquals(List.of("READING", "RUNNING"), states, "reading until its first piece, streaming after");
            assertEquals(List.of(1, 0), reading);
            assertEquals(List.of("Hel", "lo"), got, "every piece goes on");

            // a caller that takes no pieces (a whole reply): its first piece still ends its reading
            states.clear();
            p.call(path, Capability.CHAT, (Engine m) -> {
                Consumer<String> mark = InProcessProvider.markingFirstOutput(null);
                mark.accept("x");
                states.add(org.fornax4j.gpu.GpuGateTesting.state(m.turn));
                return m;
            });
            assertEquals(List.of("RUNNING"), states);

            // a call made inside another's work: after it, the outer call's turn is its work's again
            String inner = chatGguf("inner.gguf").toString();
            states.clear();
            p.call(path, Capability.CHAT, (Engine m) -> {
                p.call(inner, Capability.CHAT, (Engine n) -> n);
                InProcessProvider.markingFirstOutput(null).accept("x");
                states.add(org.fornax4j.gpu.GpuGateTesting.state(m.turn));
                return m;
            });
            assertEquals(List.of("RUNNING"), states, "the outer call's first output");

            // failed before its first piece: its turn's close ends its reading
            assertThrows(RuntimeException.class, () -> p.call(path, Capability.CHAT, (Engine m) -> {
                InProcessProvider.<String>markingFirstOutput(got::add);
                reading.add(gate.stats().interactiveReading() - before);
                throw new IllegalStateException("the engine failed");
            }));
            assertEquals(1, reading.getLast(), "reading while it ran");
            assertEquals(before, gate.stats().interactiveReading(), "a failed call reads no more");

            // stopped before its first piece: the same
            var stop = new org.fornax4j.internal.Stopper();
            assertThrows(RuntimeException.class, () -> p.call(path, Capability.CHAT, LoadListener.NONE, stop,
                    (Engine m) -> {
                        InProcessProvider.<String>markingFirstOutput(got::add);
                        stop.stop();
                        throw new java.util.concurrent.CancellationException("stopped");
                    }));
            assertEquals(before, gate.stats().interactiveReading(), "a stopped call reads no more");
            assertEquals(List.of("Hel", "lo"), got);
        }
        // outside a call's work, no turn to tell: the pieces as they are
        Consumer<String> pieces = s -> {};
        assertSame(pieces, InProcessProvider.markingFirstOutput(pieces));
        assertNull(InProcessProvider.markingFirstOutput(null));
    }

    /**
     * A model on the CPU (a CPU build) takes no turn: it doesn't contend for the GPU, so batch work there mustn't park
     * for it, nor it wait for batch work (#914).
     */
    @Test
    void aModelOnTheCpuTakesNoGpuTurn() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            Engine e = p.call(path, Capability.CHAT, (Engine m) -> m);
            e.onGpu = false;
            e.bindings.clear();
            long before = GpuGate.of("0").stats().interactiveTurns();
            int[] running = {-1};
            CallTiming[] timing = new CallTiming[1];
            Consumer<String> pieces = piece -> {};
            Consumer<?>[] marking = {null};
            p.call(path, Capability.CHAT, LoadListener.also(LoadListener.NONE, t -> timing[0] = t), (Engine m) -> {
                running[0] = GpuGate.of("0").stats().interactiveRunning();
                marking[0] = InProcessProvider.markingFirstOutput(pieces);
                return m;
            });
            assertSame(pieces, marking[0], "no turn to tell of a first output");
            assertEquals(0, running[0], "no turn while it ran");
            assertEquals(before, GpuGate.of("0").stats().interactiveTurns());
            assertEquals(List.of(), e.bindings, "nothing bound");
            assertEquals(Duration.ZERO, timing[0].gpuWaited());
        }
    }

    /** A live transcription's reads are live turns, though their use is a transcription's (#914). */
    @Test
    void aLiveTranscriptionsReadsAreLiveTurns() throws Exception {
        String id = whisperFile().toString();
        try (var p = new Hears(shared, hub())) {
            var vad = new ListeningTest.FakeVad();
            List<Priority> classes = new CopyOnWriteArrayList<>();
            List<Integer> liveRunning = new CopyOnWriteArrayList<>();
            p.onRead = e -> {
                classes.add(classOf(e.turn));
                liveRunning.add(GpuGate.of("0").stats().liveRunning());
            };
            try (var s = ((Hears.Handle) p.open(id)).listen(ListenOptions.of(16000), ev -> {}, vad)) {
                s.feed(oneTurn());
                s.finish().get(20, TimeUnit.SECONDS);
            }
            assertFalse(classes.isEmpty());
            assertTrue(classes.stream().allMatch(c -> c == Priority.LIVE), classes.toString());
            assertTrue(liveRunning.stream().allMatch(n -> n >= 1), liveRunning.toString());
        }
    }

    /**
     * An open stream that hears no speech holds no turn of the gate: listen()'s own call (interactive, for the
     * stream's hold) is given back as it returns, two minutes of silence make no read, and a stream closed in the
     * middle of a read gives that read's live turn back, so nothing is left running to park batch work (#1045).
     */
    @Test
    void anIdleStreamHoldsNoTurnAndAReadCutShortGivesItsBack() throws Exception {
        String id = whisperFile().toString();
        try (var p = new Hears(shared, hub())) {
            var gate = GpuGate.of("0");
            long live = gate.stats().liveTurns();
            var s = ((Hears.Handle) p.open(id)).listen(ListenOptions.of(16000), ev -> {}, new ListeningTest.FakeVad());
            try {
                float[] silence = new float[120 * 16000];
                for (int at = 0; at < silence.length; at += 20 * 16000) {   // 20 s at a time, within its backlog
                    ListeningTest.feed((Listening) s, java.util.Arrays.copyOfRange(silence, at, at + 20 * 16000), 320);
                    s.finish().get(20, TimeUnit.SECONDS);
                }
                assertEquals(live, gate.stats().liveTurns(), "no read of silence");
                assertEquals(0, gate.stats().liveRunning());
                assertEquals(0, gate.stats().interactiveRunning(), "listen()'s own turn given back");

                p.blockUntilStopped = true;
                s.feed(oneTurn());
                assertTrue(p.reading.await(20, TimeUnit.SECONDS), "a read started");
                assertEquals(1, gate.stats().liveRunning(), "the read's turn");
            } finally { s.close(); }
            assertTrue(p.loaded.getFirst().stopped, "the read stopped");
            assertEquals(live + 1, gate.stats().liveTurns());
            assertEquals(0, gate.stats().liveRunning(), "its turn given back");
            assertEquals(0, gate.stats().interactiveRunning());
        }
    }

    /**
     * A call made where a lower class is asked for ({@link Priority#where}) runs at it: a background chat takes the
     * device's batch turn as a background call; one asking for a higher class keeps its own, as a request may only
     * lower its class (#975).
     */
    @Test
    void aCallRunsAtTheClassAskedForIfLowerNeverHigher() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            long background = GpuGate.of("0").stats().backgroundTurns();
            Priority lowered = Priority.where(Priority.BACKGROUND,
                    () -> p.call(path, Capability.CHAT, (Engine m) -> classOf(m.turn)));
            assertEquals(Priority.BACKGROUND, lowered);
            assertEquals(background + 1, GpuGate.of("0").stats().backgroundTurns(), "a background turn of the gate");
            assertEquals(Priority.INTERACTIVE, Priority.where(Priority.LIVE,
                    () -> p.call(path, Capability.CHAT, (Engine m) -> classOf(m.turn))), "not raised");
            assertEquals(Priority.INTERACTIVE, p.call(path, Capability.CHAT, (Engine m) -> classOf(m.turn)),
                    "nothing asked: its own");
        }
    }

    /**
     * An async call takes the class asked for as it is made: the pool's thread it runs on has none of its own, and
     * keeps none from one call to the next (#975).
     */
    @Test
    void anAsyncCallTakesTheClassAskedForAsItIsMade() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            CompletableFuture<Priority> lowered = Priority.where(Priority.BACKGROUND, () -> p.callAsync(path,
                    Capability.CHAT, (Engine e, CompletableFuture<Priority> out) -> classOf(e.turn)));
            assertEquals(Priority.BACKGROUND, lowered.get(20, TimeUnit.SECONDS));
            CompletableFuture<Priority> plain = p.callAsync(path, Capability.CHAT,
                    (Engine e, CompletableFuture<Priority> out) -> classOf(e.turn));
            assertEquals(Priority.INTERACTIVE, plain.get(20, TimeUnit.SECONDS), "none asked: its own");
            CompletableFuture<Priority> raised = Priority.where(Priority.LIVE, () -> p.callAsync(path,
                    Capability.CHAT, (Engine e, CompletableFuture<Priority> out) -> classOf(e.turn)));
            assertEquals(Priority.INTERACTIVE, raised.get(20, TimeUnit.SECONDS), "not raised");
        }
    }

    /**
     * A turn of the gate held for {@code ms} on a thread of its own (so a call on this one doesn't share it), entered by
     * the time this returns.
     */
    static void heldFor(WorkClass c, long ms) throws Exception {
        var entered = new CompletableFuture<Void>();
        org.fornax4j.gpu.GpuGateTesting.runOnItsOwn(() -> {
            try (var t = GpuGate.of("0").enter(c, "a chat elsewhere")) {
                entered.complete(null);
                Thread.sleep(ms);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        entered.get(5, TimeUnit.SECONDS);
    }

    /**
     * Each call adds its turn's parks to the tally of the request it runs for (CallTally), once its turn closes: a
     * background call parked at its start and at a step for interactive work elsewhere counts both parks and their
     * time; a call made inside its work shares its turn, and so adds its class but not the parks again; a call that
     * never parks adds its class alone; and an async call adds to the tally bound where it was made (#1086).
     */
    @Test
    void aCallsParksAddUpInItsRequestsTally() throws Exception {
        String path = chatGguf("model.gguf").toString(), inner = chatGguf("inner.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            var tally = new org.fornax4j.internal.CallTally();
            heldFor(WorkClass.INTERACTIVE, 100);   // parks the call at its start
            org.fornax4j.internal.CallTally.call(tally, () -> Priority.where(Priority.BACKGROUND,
                    () -> p.call(path, Capability.CHAT, (Engine m) -> {
                        try { heldFor(WorkClass.INTERACTIVE, 100); }
                        catch (Exception e) { throw new AssertionError(e); }
                        m.turn.yieldPoint(() -> false);   // parks at its step
                        p.call(inner, Capability.CHAT, (Engine n) -> n);   // shares its turn
                        return m;
                    })));
            assertEquals(2, tally.calls());
            assertEquals(Priority.BACKGROUND, tally.priority());
            assertEquals(2, tally.parks(), "at its start and at its step, counted once: " + tally);
            // each park lasts until the linger after the chat elsewhere closed, 100 ms in
            assertTrue(tally.parked().toMillis() >= 2 * 100, tally.toString());
            assertEquals(0, tally.starvedSteps());

            var plain = new org.fornax4j.internal.CallTally();
            org.fornax4j.internal.CallTally.call(plain, () -> p.call(path, Capability.CHAT, (Engine m) -> m));
            assertEquals(Priority.INTERACTIVE, plain.priority());
            assertEquals(0, plain.parks(), "interactive work never parks");
            assertEquals(Duration.ZERO, plain.parked());

            var async = new org.fornax4j.internal.CallTally();
            CompletableFuture<Engine> f = org.fornax4j.internal.CallTally.call(async, () -> Priority.where(
                    Priority.BATCH, () -> p.callAsync(path, Capability.CHAT, (Engine e, CompletableFuture<Engine> out) -> e)));
            f.get(20, TimeUnit.SECONDS);
            assertEquals(1, async.calls(), "added on the pool's thread, to the tally bound where it was made");
            assertEquals(Priority.BATCH, async.priority());
            assertEquals(1, plain.calls(), "nothing added to another request's");
        }
    }

    /**
     * Each call adds the time it held its turn of the GPU to its request's tally: its work's span, less its parks; a call
     * made inside its work shares its turn and adds none again; a call on the CPU adds none (#1143).
     */
    @Test
    void aCallAddsTheTimeItHeldTheGpuLessItsParks() throws Exception {
        String path = chatGguf("model.gguf").toString(), inner = chatGguf("inner.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            var busy = new org.fornax4j.internal.CallTally();
            long[] span = new long[2];
            org.fornax4j.internal.CallTally.call(busy, () -> p.call(path, Capability.CHAT, (Engine m) -> {
                span[0] = System.nanoTime();
                try { Thread.sleep(150); } catch (InterruptedException e) { throw new AssertionError(e); }
                p.call(inner, Capability.CHAT, (Engine n) -> {   // shares its turn
                    try { Thread.sleep(50); } catch (InterruptedException e) { throw new AssertionError(e); }
                    return n;
                });
                span[1] = System.nanoTime();
                return m;
            }));
            assertTrue(busy.held().toMillis() >= 200, "its work's span, the inner call's in it: " + busy.held());
            assertTrue(busy.held().toNanos() < span[1] - span[0] + Duration.ofMillis(100).toNanos(),
                    "counted once, not again for the inner call: " + busy.held());

            var parked = new org.fornax4j.internal.CallTally();
            long[] work = new long[2];
            org.fornax4j.internal.CallTally.call(parked, () -> Priority.where(Priority.BACKGROUND,
                    () -> p.call(path, Capability.CHAT, (Engine m) -> {
                        work[0] = System.nanoTime();
                        try { heldFor(WorkClass.INTERACTIVE, 100); }
                        catch (Exception e) { throw new AssertionError(e); }
                        m.turn.yieldPoint(() -> false);   // parks at its step
                        work[1] = System.nanoTime();
                        return m;
                    })));
            assertTrue(parked.parks() >= 1, parked.toString());   // at its step; at its start too, in a linger left
            // its park at the step, 100 ms or more inside its work's span, isn't time it held the GPU
            assertTrue(parked.held().toNanos() <= work[1] - work[0] - Duration.ofMillis(100).toNanos()
                    + Duration.ofMillis(50).toNanos(), "less its park: held " + parked.held() + ", " + parked);

            Engine e = p.call(path, Capability.CHAT, (Engine m) -> m);
            e.onGpu = false;
            var cpu = new org.fornax4j.internal.CallTally();
            org.fornax4j.internal.CallTally.call(cpu, () -> p.call(path, Capability.CHAT, (Engine m) -> {
                try { Thread.sleep(50); } catch (InterruptedException x) { throw new AssertionError(x); }
                return m;
            }));
            assertEquals(1, cpu.calls());
            assertEquals(Duration.ZERO, cpu.held(), "no turn on the CPU, so none held");
            e.onGpu = true;
        }
    }

    /**
     * An async call adds the time it held the GPU to the tally bound where it was made, not to none on the pool's
     * thread; and a call whose work throws adds the time it held it until then (#1143).
     */
    @Test
    void anAsyncOrFailedCallAddsItsHeldTimeToItsRequestsTally() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            var async = new org.fornax4j.internal.CallTally();
            CompletableFuture<Engine> f = org.fornax4j.internal.CallTally.call(async, () -> p.callAsync(path,
                    Capability.CHAT, (Engine m, CompletableFuture<Engine> out) -> {
                        try { Thread.sleep(100); } catch (InterruptedException x) { throw new AssertionError(x); }
                        return m;
                    }));
            f.get(20, TimeUnit.SECONDS);
            assertTrue(async.held().toMillis() >= 100, "added on the pool's thread, to its request's: " + async.held());

            var failed = new org.fornax4j.internal.CallTally();
            assertThrows(RuntimeException.class, () -> org.fornax4j.internal.CallTally.call(failed,
                    () -> p.call(path, Capability.CHAT, (Engine m) -> {
                        try { Thread.sleep(100); } catch (InterruptedException x) { throw new AssertionError(x); }
                        throw new IllegalStateException("its work failed");
                    })));
            assertTrue(failed.held().toMillis() >= 100, "held until it failed: " + failed.held());
        }
    }

    /**
     * An async call its caller gave up on (a client that hung up mid-draw) is under way in its request's tally until its
     * work ends: the tally isn't idle before, and by then its held time is added, all of it (#1143).
     */
    @Test
    void aCancelledAsyncCallKeepsItsTallyBusyUntilItsWorkEnds() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            var tally = new org.fornax4j.internal.CallTally();
            var working = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            CompletableFuture<Engine> f = org.fornax4j.internal.CallTally.call(tally, () -> p.callAsync(path,
                    Capability.CHAT, (Engine m, CompletableFuture<Engine> out) -> {
                        working.countDown();
                        try { finish.await(); Thread.sleep(150); } catch (InterruptedException x) { throw new AssertionError(x); }
                        return m;   // its last step, after its caller gave up
                    }));
            assertTrue(working.await(20, TimeUnit.SECONDS));
            f.cancel(true);   // its caller gives up; its work runs on to its next step
            CompletableFuture<Void> idle = tally.whenIdle();
            assertFalse(idle.isDone(), "its work is still under way");
            finish.countDown();
            idle.get(20, TimeUnit.SECONDS);
            assertTrue(tally.held().toMillis() >= 150, "idle once its held time is added, all of it: " + tally.held());
            assertTrue(tally.whenIdle().isDone(), "idle at once when none is under way");
        }
    }

    /**
     * A tally with several async calls under way is idle only once the last of them ends, each wait told then; an end
     * with none under way changes nothing, so it can't make a later call's wait end early (#1143).
     */
    @Test
    void aTallyIsIdleOnceTheLastOfItsAsyncCallsEnds() {
        var tally = new org.fornax4j.internal.CallTally();
        tally.ended();   // none under way: ignored
        tally.handedOff();
        tally.handedOff();
        CompletableFuture<Void> first = tally.whenIdle(), second = tally.whenIdle();
        tally.ended();
        assertFalse(first.isDone(), "one still under way");
        tally.ended();
        assertTrue(first.isDone() && second.isDone(), "each wait told as the last ends");
        tally.handedOff();
        assertFalse(tally.whenIdle().isDone(), "under way again");
        tally.ended();
        assertTrue(tally.whenIdle().isDone());
    }

    /**
     * A call tells its request's tally when its work starts, after its waits, and when it gives its first output, the
     * first of each kept: what a server's chat line and timings are made of. On the CPU too, where it has no turn (#1086).
     */
    @Test
    void aCallTellsItsRequestsTallyWhenItsWorkStartsAndItsFirstOutput() throws Exception {
        String path = chatGguf("model.gguf").toString();
        try (var p = new Echo(shared, hub())) {
            for (boolean onGpu : List.of(true, false)) {
                Engine e = p.call(path, Capability.CHAT, (Engine m) -> m);
                e.onGpu = onGpu;
                var tally = new org.fornax4j.internal.CallTally();
                long[] seen = new long[3];
                long before = System.nanoTime();
                org.fornax4j.internal.CallTally.call(tally, () -> p.call(path, Capability.CHAT, (Engine m) -> {
                    seen[0] = tally.startedAt();
                    seen[1] = tally.firstOutputAt();
                    Consumer<String> pieces = InProcessProvider.markingFirstOutput(null);
                    pieces.accept("Hel");
                    seen[2] = tally.firstOutputAt();
                    pieces.accept("lo");
                    return m;
                }));
                assertTrue(seen[0] >= before, "started as its work began, gpu " + onGpu);
                assertEquals(-1, seen[1], "no output yet");
                assertTrue(seen[2] >= seen[0], "its first piece");
                assertEquals(seen[2], tally.firstOutputAt(), "the first kept");
                assertEquals(Duration.ZERO, tally.loaded(), "loaded already");
                assertTrue(tally.queued().compareTo(Duration.ofSeconds(5)) < 0, tally.toString());
            }
        }
    }

    /**
     * A live transcription started where a lower class is asked for reads at it, though its reads run later, on the
     * stream's own thread (#975).
     */
    @Test
    void aLiveTranscriptionStartedAsBatchReadsAsBatch() throws Exception {
        String id = whisperFile().toString();
        try (var p = new Hears(shared, hub())) {
            var vad = new ListeningTest.FakeVad();
            List<Priority> classes = new CopyOnWriteArrayList<>();
            p.onRead = e -> classes.add(classOf(e.turn));
            try (var s = Priority.where(Priority.BATCH,
                    () -> ((Hears.Handle) p.open(id)).listen(ListenOptions.of(16000), ev -> {}, vad))) {
                s.feed(oneTurn());
                s.finish().get(20, TimeUnit.SECONDS);
            }
            assertFalse(classes.isEmpty());
            assertTrue(classes.stream().allMatch(c -> c == Priority.BATCH), classes.toString());
        }
    }

    /** A stems.cpp GGUF, by its header: a stem separation model, whose calls are batch work. */
    String stemsGguf(String name) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("stems.model", "htdemucs")).toString();
    }

    /** Waits until the process's gate has this many batch calls waiting for the batch turn. */
    static void awaitBatchWaiting(int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (GpuGate.of("0").stats().batchWaiting() != n) {
            assertTrue(System.nanoTime() < deadline, "never " + n + " waiting: " + GpuGate.of("0").stats());
            Thread.sleep(5);
        }
    }

    /** Whether the pool lends the model of this stems call to a call now. */
    static boolean inUse(InProcessProvider p, String id) {
        String key = LocalModels.key(Capability.STEMS, id);
        return p.pool().entries().stream().anyMatch(e -> e.key().equals(key) && e.inUse());
    }

    /**
     * A batch call waiting in the GPU's queue behind another gives up when its future is cancelled: it leaves the queue
     * and gives its model back, and the next batch call runs once the first is done (#914).
     */
    @Test
    void aBatchCallCancelledWhileItWaitsForTheGpuGivesUp() throws Exception {
        String a = stemsGguf("a-htdemucs.gguf"), b = stemsGguf("b-htdemucs.gguf");
        try (var p = new Separates(shared, hub())) {
            var release = new CountDownLatch(1);
            var first = p.separate(a, release);
            while (!GpuGate.of("0").stats().batchRunning()) Thread.sleep(5);
            var waiting = p.separate(b, new CountDownLatch(0));
            awaitBatchWaiting(1);
            assertTrue(waiting.cancel(true));
            awaitBatchWaiting(0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (inUse(p, b)) {
                assertTrue(System.nanoTime() < deadline, "its model never given back");
                Thread.sleep(5);
            }
            release.countDown();
            assertEquals(a, first.get(10, TimeUnit.SECONDS));
            assertEquals(b, p.separate(b, new CountDownLatch(0)).get(10, TimeUnit.SECONDS), "the next batch call runs");
            assertEquals(1, p.ran.stream().filter(b::equals).count(), "the cancelled one never ran");
        }
    }

    /**
     * A batch call waiting in the GPU's queue gives up when its provider closes, as one under way is cut off: it says
     * the Fornax is closed, leaves the queue and gives its model back, and another provider's next batch call runs (#914).
     */
    @Test
    void aBatchCallWaitingForTheGpuGivesUpWhenItsProviderCloses() throws Exception {
        String a = stemsGguf("a-htdemucs.gguf"), b = stemsGguf("b-htdemucs.gguf");
        try (var p = new Separates(shared, hub())) {
            var other = new Separates(shared, hub());
            var release = new CountDownLatch(1);
            var first = p.separate(a, release);
            while (!GpuGate.of("0").stats().batchRunning()) Thread.sleep(5);
            var waiting = other.separate(b, new CountDownLatch(0));
            awaitBatchWaiting(1);
            other.close();
            var e = assertThrows(ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS));
            assertEquals("this Fornax is closed", e.getCause().getMessage());
            assertEquals(0, GpuGate.of("0").stats().batchWaiting(), "it left the queue");
            assertFalse(inUse(p, b), "its model given back");
            release.countDown();
            assertEquals(a, first.get(10, TimeUnit.SECONDS));
            assertEquals(b, p.separate(b, new CountDownLatch(0)).get(10, TimeUnit.SECONDS), "the next batch call runs");
            assertEquals(List.of(a, b), p.ran);
            assertEquals(List.of(), other.ran, "the closed one's call never ran");
        }
    }

    /**
     * A batch call that waited in the GPU's queue says how long in its timing ({@link CallTiming#gpuWaited}), apart from
     * the model's own time ({@link CallTiming#ran}) (#914).
     */
    @Test
    void aBatchCallThatWaitedForTheGpuSaysSoInItsTiming() throws Exception {
        String a = stemsGguf("a-htdemucs.gguf"), b = stemsGguf("b-htdemucs.gguf");
        try (var p = new Separates(shared, hub())) {
            var release = new CountDownLatch(1);
            var first = p.separate(a, release);
            while (!GpuGate.of("0").stats().batchRunning()) Thread.sleep(5);
            CallTiming[] timing = new CallTiming[1];
            var second = p.separate(b, new CountDownLatch(0), LoadListener.also(LoadListener.NONE, t -> timing[0] = t));
            awaitBatchWaiting(1);
            Thread.sleep(200);
            release.countDown();
            assertEquals(a, first.get(10, TimeUnit.SECONDS));
            assertEquals(b, second.get(10, TimeUnit.SECONDS));
            assertTrue(timing[0].gpuWaited().toMillis() >= 200, "its wait for the batch turn: " + timing[0]);
            assertTrue(timing[0].ran().compareTo(timing[0].gpuWaited()) < 0, "not the model's own time: " + timing[0]);
        }
    }

    /** An engine that separates stems, batch work: each call runs once its latch opens, and says its model. */
    static final class Separates extends InProcessProvider {
        final List<String> ran = new CopyOnWriteArrayList<>();

        Separates(Shared shared, FornaxHub hub) { super(Echo.withRuntime(shared, hub), EnumSet.of(Capability.STEMS)); }

        @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits) {}; }

        @Override protected AutoCloseable load(Found found) { return new Engine(); }

        @Override protected void stop(AutoCloseable model) { ((Engine) model).stopped = true; }

        CompletableFuture<String> separate(String id, CountDownLatch go) { return separate(id, go, LoadListener.NONE); }

        CompletableFuture<String> separate(String id, CountDownLatch go, LoadListener loads) {
            return callAsync(id, Capability.STEMS, loads, (Engine e, CompletableFuture<String> out) -> {
                // timed: a test that fails before it opens doesn't hold the process's batch turn for the rest
                try { go.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException x) { throw new IllegalStateException(x); }
                ran.add(id);
                return id;
            });
        }
    }

    /** An engine that transcribes and listens: each read hears "heard", or waits to be stopped if told to. */
    static final class Hears extends InProcessProvider {
        final List<Engine> loaded = new CopyOnWriteArrayList<>();
        final CountDownLatch reading = new CountDownLatch(1);
        volatile long bytes = 1000;
        volatile boolean blockUntilStopped;

        Hears(Shared shared, FornaxHub hub) { super(Echo.withRuntime(shared, hub), EnumSet.of(Capability.TRANSCRIPTION)); }

        @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

        @Override protected AutoCloseable load(Found found) {
            var e = new Engine();
            loaded.add(e);
            return e;
        }

        @Override protected void stop(AutoCloseable model) { ((Engine) model).stopped = true; }

        /** Told of each read, with its model, if set. */
        volatile Consumer<Engine> onRead;

        WindowDecoder.Decoded read(Engine e, float[] pcm) {
            reading.countDown();
            if (onRead != null) onRead.accept(e);
            while (blockUntilStopped && !e.stopped) LockSupport.parkNanos(1_000_000);
            if (e.stopped) throw new java.util.concurrent.CancellationException("stopped");
            return new WindowDecoder.Decoded(List.of(new org.fornax4j.api.Transcription.Word("heard", 0,
                    pcm.length / 16000.0)), "en");
        }

        final class Handle extends InProcessProvider.Handle implements Transcriber {
            Handle(String id, Set<Capability> traits) { super(id, traits); }

            @Override public org.fornax4j.api.Transcription transcribe(float[] samples, int sampleRate, String language) {
                throw new UnsupportedOperationException("listening only");
            }

            TranscriptionStream listen(ListenOptions options, Consumer<org.fornax4j.api.ListenEvent> onEvent,
                                       SpeechProbabilities vad) {
                need(Capability.TRANSCRIPTION);
                return listening(id(), options, onEvent, bytes, vad, (Engine e) -> (pcm, prompt, language) -> read(e, pcm));
            }
        }
    }

    static final class Engine implements AutoCloseable, GpuWork {
        volatile boolean stopped, closed;
        /** The GPU turn bound to it now, and each bound, in order: null for an unbinding. */
        volatile GpuGate.Turn turn;
        final List<GpuGate.Turn> bindings = new CopyOnWriteArrayList<>();

        @Override public void bindTurn(GpuGate.Turn t) {
            turn = t;
            bindings.add(t == null ? NO_TURN : t);
        }
        /** What {@link #onGpu} says: false stands in for a model on the CPU. */
        volatile boolean onGpu = true;

        @Override public boolean onGpu() { return onGpu; }
        /** Run when it is closed (unloaded), if set. */
        volatile Runnable onClose;

        @Override public void close() {
            closed = true;
            if (onClose != null) onClose.run();
        }
    }
}
