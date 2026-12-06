package org.liberationdata.fornax.jitllm;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.ModelRefusedException;
import org.liberationdata.fornax.UnknownModelException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.internal.Stopper;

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

    @AfterEach
    void closeShared() { shared.close(); }

    /** A runtime with this parallel, worded as a server words its refusals, put where a server puts its own. */
    JitLlmProvider provider(int parallel) {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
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
}
