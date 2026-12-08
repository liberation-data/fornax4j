package org.liberationdata.fornax.jitllm;

import org.liberationdata.fornax.EngineFailure;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.ModelRefusedException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Embeddings;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.internal.JsonChat;
import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.internal.Stopper;
import org.liberationdata.fornax.llama.LlamaModel;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Chat and embeddings on jitllm, for Fornax4j Server started with jitllm as its language engine: the server runs them
 * through {@link JsonChat} on this provider, over its runtime, as it runs llama.cpp's on fornax-llama's
 * {@code LlamaProvider}, so the two engines share one pool, one {@code close()} and one way of finding models.
 *
 * <p>Not found through {@link java.util.ServiceLoader}: jitllm has no fornax-api plan yet, so {@code Fornax.open()}
 * doesn't run it, and a {@link #model} it opens is a name and traits only, without fornax-api's {@code Chat} or
 * {@code Embedder}. The server makes it from its {@link Factory} when its language engine is jitllm.
 *
 * <p>jitllm has no slots: a model answers one request at a time, and a runtime with {@code parallel} above 1 is
 * refused. It runs no vision models and no BERT models (bge-m3), and takes no images.
 */
public final class JitLlmProvider extends InProcessProvider implements JsonChat {

    /** Makes the provider for Fornax4j Server: not registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For the server, which names the providers it runs on. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) { return new JitLlmProvider(shared); }
    }

    /** @throws IllegalArgumentException for a runtime with {@code parallel} above 1, before it registers its uses */
    JitLlmProvider(Shared shared) { super(oneSlot(shared), EnumSet.of(Capability.CHAT, Capability.EMBEDDING)); }

    /** The state, once its runtime is known to have one slot a model: jitllm has no others. */
    private static Shared oneSlot(Shared shared) {
        if (LocalRuntime.in(shared).settings().parallel() > 1)
            throw new IllegalArgumentException("parallel is for llama.cpp; jitllm answers one request at a time per model");
        return shared;
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /** {@link #load(Found, LocalRuntime.Context)} with the context a load without a size gets. */
    @Override protected AutoCloseable load(Found f) { return load(f, runtime().context(f, 0)); }

    /**
     * A chat model with the context the runtime chose for the load, or an embedding model with {@link
     * #embeddingContext} of it. A BERT embedding model is refused first, as {@link #check} refuses it: check() can't read
     * a file not yet downloaded, and jitllm's own refusal of the file would blame vision.
     */
    @Override protected AutoCloseable load(Found f, LocalRuntime.Context c) {
        if (f.use() == Capability.EMBEDDING && bert(f.file("gguf"))) throw bertRefused(f);
        String gguf = f.file("gguf").toString();
        int context = c.size();
        try {
            return switch (f.use()) {
                case CHAT -> new JitLlmModel(gguf, context, JitLlmModel.Mode.CHAT);
                case EMBEDDING -> new JitLlmModel(gguf, embeddingContext(context), JitLlmModel.Mode.EMBED);
                default -> throw new IllegalStateException(f.id() + ": jitllm loads no model for " + f.use() + " here");
            };
        } catch (IllegalStateException | IllegalArgumentException e) { throw loadError(f, e); }
    }

    /**
     * A load's failure as the lease is to throw it. A file jitllm has no model for (a vision GGUF named by path or
     * reference, {@code rc=7}) is refused as the lookup refuses a model, an {@link IllegalArgumentException} naming
     * it, which a server answers with a 400 on {@code model}. Any other is the engine's failure, an
     * {@link IllegalStateException}, as a server has always answered it (a 500): in-process jitllm's own
     * IllegalArgumentException for a file it can't generate with too, which the lease would otherwise take for the
     * lookup's refusal.
     */
    static RuntimeException loadError(Found f, RuntimeException e) {
        if (e instanceof IllegalArgumentException) return new IllegalStateException(e.getMessage(), e);
        if (String.valueOf(e.getMessage()).contains("(rc=7)"))
            return new IllegalArgumentException(f.id() + ": " + EngineFailure.withoutCode(e), e);
        return e;
    }

    @Override protected void stop(AutoCloseable model) { ((JitLlmModel) model).cancel(); }

    /*
     * No model takes a context size of the caller's choosing here (takesContextSize stays false): a size is refused
     * with context_length_unsupported. A chosen size has to be counted in what its load is held to, and jitllm
     * reserves its KV cache by architecture (its own state class for each, some with latent or hybrid caches, and a
     * device copy under TornadoVM), which a GGUF header can't size without guessing. Each loads with the runtime's
     * context, as before.
     */

    /** An embedding model's context is {@link #embeddingContext} of the one it is loaded with; a chat model's, that one. */
    @Override protected int contextLength(Found f, int contextSize) {
        return f.use() == Capability.EMBEDDING ? embeddingContext(contextSize) : contextSize;
    }

    /**
     * The context a jitllm embedding model is loaded with: llama.cpp's embedding default (2048 tokens), or contextSize
     * if that is smaller. llama.cpp's embedding context starts at 512 tokens and grows up to contextSize when a text
     * needs it; jitllm reserves the KV cache for the whole context when the model loads, and can't grow it without
     * reloading the model, so a fixed context the size of llama.cpp's default stands in for that. 0 (the model's own,
     * 32768 tokens for Qwen3-Embedding) would reserve the most, so it gets the default too.
     */
    static int embeddingContext(int contextSize) {
        int d = LlamaModel.defaultContext(LlamaModel.Mode.EMBED);
        return contextSize > 0 ? Math.min(contextSize, d) : d;
    }

    // ---- JsonChat: the server's chat and embeddings ----

    /**
     * A vision model is refused whether or not the request has images (jitllm has no mmproj to load), and images to
     * any model; the refusals name what serves the model ("this server") as the runtime's wording does. So is an
     * embedding model whose GGUF, if it is on disk, says it is a BERT model (bge-m3): jitllm has no BERT, and its
     * header says so whatever the model is called.
     */
    @Override public void check(Found f, boolean images) {
        if (f.set() != null && f.set().kind() == Kind.VISION)
            throw new ModelRefusedException(
                    new IllegalArgumentException(f.id() + " is a vision model, which " + engine() + " doesn't run"));
        if (f.use() == Capability.EMBEDDING && runtime().models().gguf(f.id(), f.use()).filter(JitLlmProvider::bert).isPresent())
            throw new ModelRefusedException(bertRefused(f));
        if (images) throw new IllegalArgumentException(engine() + " takes no images");
    }

    /** How its refusals name it, after the runtime's wording: "this server's language engine (jitllm)". */
    private String engine() { return runtime().settings().wording().serves() + "'s language engine (jitllm)"; }

    private IllegalArgumentException bertRefused(Found f) {
        return new IllegalArgumentException(
                f.id() + " is a BERT model, which " + engine() + " doesn't run; the llama.cpp engine does");
    }

    /** Whether a GGUF's header says BERT's architecture: false for one it can't read, which the load then reports. */
    static boolean bert(Path gguf) { return "bert".equals(GgufHeader.read(gguf).get("general.architecture")); }

    /** The model's {@code cancel()} stops it: one request at a time, so it stops only this one. */
    @Override public String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop,
            LoadListener loads) {
        return call(model, Capability.CHAT, loads,
                (JitLlmModel m) -> stop.during(m::cancel, () -> m.chatJson(requestJson, onContent)));
    }

    @Override public Embeddings embed(String model, List<String> texts) {
        return call(model, Capability.EMBEDDING, (JitLlmModel m) -> {
            LlamaModel.Embeddings e;
            try { e = m.embeddings(texts); }
            catch (IllegalStateException x) { throw embedError(x); }
            return new Embeddings(e.vectors(), e.tokens());
        });
    }

    /**
     * Only a failure with a code (a text longer than the context, {@code rc=2}) is the request's: an
     * {@link IllegalArgumentException} with the message without its code, the engine's as its cause. Running out of GPU
     * memory, which has none, isn't, and stays as it is. (llama.cpp's provider takes every embedding failure but a
     * failed model for the request's: its engine has codes for all of them.)
     */
    static RuntimeException embedError(IllegalStateException e) {
        return EngineFailure.code(e).isPresent() ? new IllegalArgumentException(EngineFailure.withoutCode(e), e) : e;
    }

    /** A model by name and traits: the server runs it through the provider's {@link JsonChat}, not through a handle. */
    static final class Handle extends InProcessProvider.Handle {
        Handle(String id, Set<Capability> traits) { super(id, traits); }
    }
}
