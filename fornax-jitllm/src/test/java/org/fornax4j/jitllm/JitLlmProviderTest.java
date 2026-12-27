package org.fornax4j.jitllm;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.ModelRefusedException;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.Reranker;
import org.fornax4j.api.Model;
import org.fornax4j.api.Message;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.Chat;
import org.fornax4j.api.Tool;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** jitllm's provider for Fornax4j Server, without TornadoVM or a model: what it registers, refuses and maps. */
class JitLlmProviderTest {
    @TempDir Path dir;
    final SharedState shared = new SharedState();
    /** The header of a BERT embedding model, as bge-m3's GGUF has it. */
    static final byte[] BERT = GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L);

    @AfterEach
    void closeShared() { shared.close(); }

    /**
     * A runtime with this parallel, worded as a server words its refusals, put where a server puts its own; its model
     * folder is {@code models} in the test's directory.
     */
    JitLlmProvider provider(int parallel) {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf"))
                .modelFolders(new ModelFolders(List.of(dir.resolve("models")))).offline(true).token(null).build();
        var d = LocalRuntime.Settings.defaults(hub);
        var wording = new LocalModels.Wording("this server", (name, download) -> "Start it with -m " + name, "GET /v1/models lists it");
        shared.put(LocalRuntime.class, new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), d.idleTimeout(),
                2048, parallel, List.of(), true, d.embeddings(), d.embeddingSha256(), wording, d.pulls(), d.log())));
        return (JitLlmProvider) new JitLlmProvider.Factory().create(FornaxConfig.local(), shared);
    }

    /** jitllm has no fornax-api plan yet: Fornax.open() doesn't find it, and only a server makes it. */
    @Test void isNotFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().noneMatch(p -> p.type() == JitLlmProvider.Factory.class));
    }

    /** It registers chat and embeddings with its runtime, for warm(): the server's language models load through it. */
    @Test void registersChatAndEmbeddingsForWarming() {
        try (var p = provider(1)) {
            assertEquals(Set.of(Capability.CHAT, Capability.EMBEDDING), p.capabilities());
            assertEquals(Set.of(Capability.CHAT, Capability.EMBEDDING), LocalRuntime.in(shared).leasable());
        }
    }

    /** jitllm has no slots: parallel above 1 is refused before it registers anything with the runtime. */
    @Test void refusesParallelAboveOne() {
        var x = assertThrows(IllegalArgumentException.class, () -> provider(4));
        assertEquals("parallel is for llama.cpp; jitllm answers one request at a time per model", x.getMessage());
        assertEquals(Set.of(), LocalRuntime.in(shared).leasable());
    }

    /** A vision model is refused for itself (a 400 on model), images to any model for the request (on messages). */
    @Test void refusesVisionModelsAndImagesBeforeLoadingAnything() {
        try (var p = provider(1)) {
            var models = LocalRuntime.in(shared).models();
            Found chat = models.find("qwen3-4b", Capability.CHAT, false);
            p.check(chat, false);
            var images = assertThrows(IllegalArgumentException.class, () -> p.check(chat, true));
            assertFalse(images instanceof ModelRefusedException);
            assertEquals("this server's language engine (jitllm) takes no images", images.getMessage());
            Found vision = models.find("qwen3-vl-4b", Capability.CHAT, false);
            var refused = assertThrows(ModelRefusedException.class, () -> p.check(vision, false));
            assertEquals("qwen3-vl-4b is a vision model, which this server's language engine (jitllm) doesn't run", refused.getMessage());
            assertThrows(ModelRefusedException.class, () -> p.check(vision, true));
        }
    }

    /**
     * A catalogue model's own frequency penalty (MedGemma's, #835) never meets jitllm, which refuses any but 0: this
     * provider applies no catalogue default (only llama.cpp's does), and every set that has one is a model it refuses
     * to run. That matters because Studio works a model's default out itself and sends it to a server as an explicit
     * number, which a server whose language engine is jitllm can't tell from one a user typed and refuses. Should a
     * model jitllm runs get a default, this fails: Studio would first need to know the server's engine.
     */
    @Test void noModelWithItsOwnFrequencyPenaltyRunsHere() {
        try (var p = provider(1)) {
            var models = LocalRuntime.in(shared).models();
            var withDefaults = org.fornax4j.hub.ModelCatalog.all().stream().filter(s -> !s.chatDefaults().isEmpty()).toList();
            assertFalse(withDefaults.isEmpty(), "MedGemma has one");
            for (var set : withDefaults)
                assertThrows(ModelRefusedException.class, () -> p.check(models.find(set.id(), Capability.CHAT, false), false), set.id());
            // and what a user asks for is still refused, not dropped: 0 alone is taken
            Chat chat = p.open("qwen3-4b").as(Chat.class);
            var hi = ChatRequest.of(List.of(Message.user("hi")));
            assertEquals("frequency_penalty isn't supported by the jitllm engine", assertThrows(IllegalArgumentException.class,
                    () -> chat.chatAsync(hi.withFrequencyPenalty(0.3), d -> {})).getMessage());
        }
    }

    /**
     * An embedding model whose GGUF says BERT is refused for itself, by its header and not its name: by path, and
     * known by name (bge-m3) once its file is here, and by a reference whose file is in the cache. Another embedding
     * model, or one whose file isn't here, isn't.
     */
    @Test void refusesBertEmbeddingModelsByTheirHeader() throws Exception {
        try (var p = provider(1)) {
            var models = LocalRuntime.in(shared).models();
            Path bert = Files.write(dir.resolve("multi.gguf"), BERT);
            Path qwen = Files.write(dir.resolve("embed.gguf"),
                    GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L));
            var refused = assertThrows(ModelRefusedException.class,
                    () -> p.check(models.find(bert.toString(), Capability.EMBEDDING, false), false));
            assertEquals(bert + " is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", refused.getMessage());
            p.check(models.find(qwen.toString(), Capability.EMBEDDING, false), false);
            p.check(models.find("bge-m3", Capability.EMBEDDING, false), false);   // not here: the load refuses it
            Files.write(Files.createDirectories(dir.resolve("models")).resolve("bge-m3-q8_0.gguf"), BERT);
            refused = assertThrows(ModelRefusedException.class,
                    () -> p.check(models.find("bge-m3", Capability.EMBEDDING, false), false));
            assertEquals("bge-m3 is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", refused.getMessage());
            String ref = "org/x-GGUF:Q8_0";   // a reference, its file in the cache though nothing was fetched
            p.check(models.find(ref, Capability.EMBEDDING, false), false);
            String commit = "c".repeat(40);
            Path repo = dir.resolve("hf/models--org--x-GGUF");
            Files.writeString(Files.createDirectories(repo.resolve("refs")).resolve("main"), commit);
            Files.write(Files.createDirectories(repo.resolve("snapshots/" + commit)).resolve("x-Q8_0.gguf"), BERT);
            refused = assertThrows(ModelRefusedException.class,
                    () -> p.check(models.find(ref, Capability.EMBEDDING, false), false));
            assertEquals(ref + " is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", refused.getMessage());
        }
    }

    /**
     * No model takes a context size here: jitllm's KV cache can't be sized from a header, so a size couldn't be held to
     * the budget. A load, pin or estimate with one is refused before anything loads, as for a model that takes none
     * ({@code maxContextLength} -1); a saved pin's size isn't honoured, the model loading with the runtime's context,
     * which it is listed with.
     */
    @Test void aContextSizeIsRefusedAndASavedOneNotHonoured() throws Exception {
        try (var p = provider(1)) {
            var runtime = LocalRuntime.in(shared);
            String chat = Files.write(Files.createDirectories(dir.resolve("models")).resolve("chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3",
                    "qwen3.context_length", 32768, "tokenizer.ggml.model", "gpt2")).toString();
            for (var action : List.of(LocalProvider.Action.LOAD, LocalProvider.Action.PIN)) {
                var refused = assertThrows(org.fornax4j.api.ContextLengthException.class,
                        () -> p.manage(chat, action, 4096), action.toString());
                assertEquals(-1, refused.maxContextLength());
            }
            assertThrows(org.fornax4j.api.ContextLengthException.class,
                    () -> p.estimate(chat, List.of(4096)));
            runtime.savedPins(id -> true, id -> 4096);
            var found = runtime.models().find(chat, Capability.CHAT, false);
            assertEquals(new LocalRuntime.Context(2048), runtime.context(found, 0), "the runtime's, not the pin's");
            assertEquals(new LocalRuntime.Contexts(2048, 32768), runtime.contexts(chat, Capability.CHAT), "as listed");
        }
    }

    /**
     * nomic-embed-text's GGUF says {@code nomic-bert}, not {@code bert}: a BERT model all the same, which jitllm has no
     * model for, so it is refused as bge-m3 is rather than failing in jitllm's load, which blames vision (#745).
     */
    @Test void refusesNomicBertAsABertModel() throws Exception {
        try (var p = provider(1)) {
            for (String arch : org.fornax4j.hub.GgufHeader.POOLING_ARCHITECTURES) {
                Path gguf = Files.write(dir.resolve(arch + ".gguf"),
                        GgufHeaderTest.gguf("general.architecture", arch, arch + ".pooling_type", 1L));
                var refused = assertThrows(ModelRefusedException.class, () -> p.check(
                        LocalRuntime.in(shared).models().find(gguf.toString(), Capability.EMBEDDING, false), false), arch);
                assertEquals(gguf + " is a BERT model, which this server's language engine (jitllm) doesn't run; "
                        + "the llama.cpp engine does", refused.getMessage(), arch);
            }
        }
    }

    /**
     * A BERT embedding model downloaded since check() is refused when it would load, as the lookup refuses a model,
     * and not with jitllm's own refusal of the file, which blames vision.
     */
    @Test void aBertEmbeddingModelIsRefusedBeforeItLoads() throws Exception {
        try (var p = provider(1)) {
            Path bert = Files.write(dir.resolve("multi.gguf"), BERT);
            Found f = new Found("EMBEDDING:bge-m3", "bge-m3", Capability.EMBEDDING, Map.of("gguf", bert), null);
            var refused = assertThrows(IllegalArgumentException.class, () -> p.load(f));
            assertFalse(refused instanceof ModelRefusedException, "the lease makes it one, as it does the lookup's");
            assertEquals("bge-m3 is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", refused.getMessage());
        }
    }

    /**
     * A model it opens is fornax-api's Chat or Embedder, as its traits say, and refuses an interface they don't list as
     * every provider does, where it was a name and traits only and a cast failed (#567).
     */
    @Test void aModelIsTheInterfacesItsTraitsListAndNoOther() {
        try (var p = provider(1)) {
            Model chat = p.open("qwen3-4b");
            assertTrue(chat.capabilities().contains(Capability.CHAT), chat.capabilities().toString());
            assertSame(chat, chat.as(Chat.class));
            assertEquals(Capability.RERANK, assertThrows(UnsupportedCapabilityException.class, () -> chat.as(Reranker.class)).asked());
            Model embedder = p.open("qwen3-embedding-0.6b");
            assertTrue(embedder.capabilities().contains(Capability.EMBEDDING), embedder.capabilities().toString());
            assertSame(embedder, embedder.as(Embedder.class));
            assertEquals(Capability.CHAT, assertThrows(UnsupportedCapabilityException.class, () -> embedder.as(Chat.class)).asked());
            assertThrows(UnsupportedCapabilityException.class, () -> ((Chat) embedder).chat(List.of(Message.user("hi"))));
            assertThrows(UnsupportedCapabilityException.class, () -> ((Embedder) chat).embed(List.of("a")));
        }
    }

    /** A chat or embedding fornax-api asks for is refused as the server refuses it, before anything loads. */
    @Test void aHandlesRequestIsRefusedBeforeLoadingAnything() {
        var p = provider(1);
        Chat chat = p.open("qwen3-4b").as(Chat.class);
        Embedder embedder = p.open("qwen3-embedding-0.6b").as(Embedder.class);
        assertEquals("messages can't be empty",
                assertThrows(IllegalArgumentException.class, () -> chat.chatAsync(ChatRequest.of(List.of()), d -> {})).getMessage());
        assertEquals("temperature must be a number from 0 to 2", assertThrows(IllegalArgumentException.class,
                () -> chat.chat(ChatRequest.of(List.of(Message.user("hi"))).withTemperature(3), d -> {})).getMessage());
        // what jitllm can't take, with its message: not a load (offline, of a model that isn't here) first
        var hi = ChatRequest.of(List.of(Message.user("hi")));
        assertEquals("tools aren't supported by the jitllm engine", assertThrows(IllegalArgumentException.class,
                () -> chat.chatAsync(hi.withTools(List.of(new Tool("f", null, "{\"type\":\"object\"}"))), d -> {})).getMessage());
        assertEquals("json_schema isn't supported by the jitllm engine", assertThrows(IllegalArgumentException.class,
                () -> chat.chatAsync(hi.withResponseSchema("{\"type\":\"object\"}"), d -> {})).getMessage());
        assertEquals("frequency_penalty isn't supported by the jitllm engine", assertThrows(IllegalArgumentException.class,
                () -> chat.chatAsync(hi.withFrequencyPenalty(1), d -> {})).getMessage());
        assertEquals("logit_bias isn't supported by the jitllm engine", assertThrows(IllegalArgumentException.class,
                () -> chat.chatAsync(hi.withLogitBias(java.util.Map.of(15, -100.0)), d -> {})).getMessage());
        assertEquals("logprobs isn't supported by the jitllm engine", assertThrows(IllegalArgumentException.class,
                () -> chat.chatAsync(hi.withLogprobs(0), d -> {})).getMessage());
        // an embedding the server would refuse, before its model is loaded
        assertEquals("texts can't be empty", assertThrows(IllegalArgumentException.class, () -> embedder.embed(List.of())).getMessage());
        assertEquals("texts can't have an empty string: it has no tokens to embed",
                assertThrows(IllegalArgumentException.class, () -> embedder.embed(List.of("a", ""))).getMessage());
        assertEquals("texts can't have a NUL character in them",
                assertThrows(IllegalArgumentException.class, () -> embedder.embed(List.of("a\0"))).getMessage());
        p.close();
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> chat.chat(List.of(Message.user("hi")))).getMessage());
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> embedder.embed(List.of("a"))).getMessage());
    }

    /** A BERT embedding model (bge-m3) opened as an Embedder is refused for itself, as the server refuses it: jitllm has no BERT. */
    @Test void aBertModelsHandleRefusesItsEmbedding() throws Exception {
        Files.write(Files.createDirectories(dir.resolve("models")).resolve("bge-m3-q8_0.gguf"), BERT);
        try (var p = provider(1)) {
            Embedder bge = p.open("bge-m3").as(Embedder.class);
            var refused = assertThrows(ModelRefusedException.class, () -> bge.embed(List.of("a")));
            assertEquals("bge-m3 is a BERT model, which this server's language engine (jitllm) doesn't run; "
                    + "the llama.cpp engine does", refused.getMessage());
        }
    }

    /** A name that names nothing, and any call once it is closed, fail before a model is looked for or loaded. */
    @Test void callsFailAsTheProvidersDoBeforeLoading() {
        var p = provider(1);
        assertThrows(UnknownModelException.class, () -> p.chatJson("no-such-model", "{}", null, new Stopper(), LoadListener.NONE));
        p.close();
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> p.chatJson("qwen3-4b", "{}", null, new Stopper(), LoadListener.NONE)).getMessage());
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> p.embed("qwen3-embedding-0.6b", List.of("a"))).getMessage());
    }

    /** jitllm reserves an embedding model's whole context when it loads: llama.cpp's embedding default, not 8192. */
    @Test void anEmbeddingModelHasLlamaCppsEmbeddingContextAtMost() {
        assertEquals(2048, JitLlmProvider.embeddingContext(8192));
        assertEquals(2048, JitLlmProvider.embeddingContext(0));   // the model's own would reserve the most
        assertEquals(512, JitLlmProvider.embeddingContext(512));
    }

    /**
     * A file jitllm has no model for (rc=7) is refused as the lookup refuses a model, naming it; jitllm's own
     * IllegalArgumentException for a file is the engine's failure, as the server has answered it; others as they are.
     */
    @Test void aLoadsFailureIsTheRequestsOnlyForAFileJitllmHasNoModelFor() {
        Found f = new Found("CHAT:/m/vl.gguf", "/m/vl.gguf", Capability.CHAT, Map.of("gguf", Path.of("/m/vl.gguf")), null);
        var unsupported = new IllegalStateException("jitllm (rc=7): unsupported architecture qwen3vl; vision models run on llama.cpp");
        var refused = JitLlmProvider.loadError(f, unsupported);
        assertEquals(IllegalArgumentException.class, refused.getClass());
        assertEquals("/m/vl.gguf: unsupported architecture qwen3vl; vision models run on llama.cpp", refused.getMessage());
        assertSame(unsupported, refused.getCause());
        var notALanguageModel = new IllegalArgumentException("/m/vl.gguf isn't a language model jitllm can generate with");
        var engine = JitLlmProvider.loadError(f, notALanguageModel);
        assertEquals(IllegalStateException.class, engine.getClass());
        assertEquals(notALanguageModel.getMessage(), engine.getMessage());
        var memory = new IllegalStateException("jitllm ran out of GPU memory");
        assertSame(memory, JitLlmProvider.loadError(f, memory));
        // only the code jitllm writes at its message's start counts, as a server reads it: not an (rc=7) further on
        var named = new IllegalStateException("jitllm ran out of GPU memory loading /m/q (rc=7): x.gguf");
        assertSame(named, JitLlmProvider.loadError(f, named));
        var built = ChatJson.badRequest("unsupported architecture qwen3vl");
        assertEquals(IllegalArgumentException.class, JitLlmProvider.loadError(f, built).getClass());
    }

    /** A use it loads nothing for is its own fault, not the request's. */
    @Test void aUseItLoadsNothingForIsItsOwnFault() {
        try (var p = provider(1)) {
            Found f = new Found("TRANSCRIPTION:x", "x", Capability.TRANSCRIPTION, Map.of("gguf", dir.resolve("x.gguf")), null);
            assertEquals("x: jitllm loads no model for TRANSCRIPTION here",
                    assertThrows(IllegalStateException.class, () -> p.load(f)).getMessage());
        }
    }

    /** Only a failure with a code (a text longer than the context) is the request's: without it, as it is. */
    @Test void anEmbeddingsFailureIsTheRequestsOnlyWithACode() {
        var tooLong = new IllegalStateException("jitllm (rc=2): input 0 is 9000 tokens, more than the context holds");
        var e = JitLlmProvider.embedError(tooLong);
        assertEquals(IllegalArgumentException.class, e.getClass());
        assertEquals("input 0 is 9000 tokens, more than the context holds", e.getMessage());
        assertSame(tooLong, e.getCause());
        var memory = new IllegalStateException("jitllm ran out of GPU memory");
        assertSame(memory, JitLlmProvider.embedError(memory));
    }

    /**
     * A model it loads in a TornadoVM worker, as it does in a JVM without TornadoVM, chat or embeddings, has the worker
     * started with the options the provider hands it, which carry the runtime's environment
     * ({@code LocalRuntime.workerEnvironment}, #1273). A stand-in SDK, and the runtime's edit stops the start there,
     * after its environment is made and before any process.
     */
    @Test void itsWorkersAreGivenTheRuntimesEnvironment() throws Exception {
        Path sdk = Files.createDirectories(dir.resolve("sdk"));
        Files.writeString(sdk.resolve("tornado-argfile"), "-server\n");
        String home = System.setProperty("fornax.tornadovm.home", sdk.toString());
        String cache = System.setProperty("fornax.cache.dir", dir.resolve("cache").toString());
        try (var p = provider(1)) {
            var given = new java.util.concurrent.CopyOnWriteArrayList<String>();
            LocalRuntime.in(shared).workerEnvironment(env -> {
                given.add("the runtime's");
                throw new IllegalStateException(STOPPED);
            });
            Path gguf = Files.write(dir.resolve("chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3"));
            for (Capability use : List.of(Capability.CHAT, Capability.EMBEDDING)) {
                Found f = new Found(use + ":" + gguf, gguf.toString(), use, Map.of("gguf", gguf), null);
                Throwable t = assertThrows(Throwable.class, () -> p.load(f, new LocalRuntime.Context(512)));
                boolean stopped = false;
                for (Throwable c = t; c != null; c = c.getCause()) stopped |= STOPPED.equals(c.getMessage());
                assertTrue(stopped, () -> t.toString());
            }
            assertEquals(List.of("the runtime's", "the runtime's"), given);
        } finally {
            restore("fornax.tornadovm.home", home);
            restore("fornax.cache.dir", cache);
        }
    }

    static final String STOPPED = "stopped as the worker starts (#1273)";

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
