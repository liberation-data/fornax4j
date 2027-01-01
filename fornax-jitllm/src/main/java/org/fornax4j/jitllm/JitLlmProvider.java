package org.fornax4j.jitllm;

import org.fornax4j.EngineFailure;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.ModelRefusedException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Message;
import org.fornax4j.api.Model;
import org.fornax4j.api.Reply;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaProvider;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Chat and embeddings on jitllm, for Fornax4j Server started with jitllm as its language engine: the server runs them
 * through {@link JsonChat} on this provider, over its runtime, as it runs llama.cpp's on fornax-llama's
 * {@code LlamaProvider}, so the two engines share one pool, one {@code close()} and one way of finding models.
 *
 * <p>Not found through {@link java.util.ServiceLoader}: jitllm has no fornax-api plan yet, so {@code Fornax.open()}
 * doesn't run it. The server makes it from its {@link Factory} when its language engine is jitllm, and a model the
 * server's own {@code Fornax} opens on it (Studio's, say) is fornax-api's {@code Chat} and {@code Embedder}, run as the
 * server's routes run them ({@link Handle}).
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
            // its worker, where it needs one, given the runtime's environment (#1273)
            return switch (f.use()) {
                case CHAT -> new JitLlmModel(gguf, context, JitLlmModel.Mode.CHAT, workerOptions());
                case EMBEDDING -> new JitLlmModel(gguf, embeddingContext(context), JitLlmModel.Mode.EMBED, workerOptions());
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
        if (EngineFailure.code(e).orElse(-1) == ChatJson.BAD_REQUEST)   // read where the engine writes it, as a server reads it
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
     * embedding model whose GGUF, if it is on disk, says it is a BERT model (bge-m3, all-minilm-l6-v2,
     * bge-small-en-v1.5, nomic-embed-text-v1.5): jitllm has no BERT, and its header says so whatever the model is
     * called.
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

    /**
     * Whether a GGUF's header says a BERT-family architecture ({@link GgufHeader#POOLING_ARCHITECTURES}: BERT's own,
     * and nomic-bert's, nomic-embed-text's): false for one it can't read, which the load then reports.
     */
    static boolean bert(Path gguf) {
        return GgufHeader.read(gguf).get("general.architecture") instanceof String arch
                && GgufHeader.POOLING_ARCHITECTURES.contains(arch);
    }

    /**
     * The model's {@code cancel()} stops it: one request at a time, so it stops only this one. Its first piece tells
     * the GPU's gate its prompt is read, as llama.cpp's chat does ({@link #markingFirstOutput}, #1097).
     */
    @Override public String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop,
            LoadListener loads) {
        return call(model, Capability.CHAT, loads, stop,   // given up while it waits: never run
                (JitLlmModel m) -> {
                    Consumer<String> pieces = markingFirstOutput(onContent);
                    return stop.during(m::cancel, () -> m.chatJson(requestJson, pieces));
                });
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

    /**
     * A chat or embedding model, as fornax-api's {@link Chat} and {@link Embedder}: every interface jitllm has, its
     * traits saying which it may be used as. A chat goes to the engine as a server's request does, through llama.cpp's
     * handles' own request and reply ({@link LlamaProvider#request(ChatRequest)}, {@link LlamaProvider#streamedAsync}). A
     * request jitllm can't take (tools, a response schema) is refused with jitllm's message, as a server's 400 gives it,
     * but before anything is loaded or downloaded, as fornax-api's chat refuses a request (#567).
     */
    final class Handle extends InProcessProvider.Handle implements Chat, Embedder {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Reply chat(List<Message> messages) { return chat(ChatRequest.of(messages), d -> {}); }

        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            return chatAsync(ChatRequest.of(messages), d -> {});
        }

        /**
         * One request at a time: cancelling the future stops this one, through the model's {@code cancel()}, as a
         * server's client that hangs up stops it. Its load is told to {@code onDelta} as the pool runs it.
         */
        @Override public CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta) {
            Requests.chat(request, this::need);
            String engineRequest = LlamaProvider.request(request);
            try { ChatJson.parse(engineRequest); }   // what jitllm can't take, before its model is loaded for nothing
            catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            return LlamaProvider.streamedAsync(request, onDelta,
                    (loads, work) -> callAsync(id(), Capability.CHAT, loads, work, Reply::withTiming),
                    (JitLlmModel m, Consumer<String> onContent, Stopper stop)
                            -> stop.during(m::cancel, () -> m.chatJson(engineRequest, markingFirstOutput(onContent))));
        }

        /** A text longer than the context is the request's fault, as on a server ({@link #embedError}). */
        @Override public Embeddings embed(List<String> texts) {
            need(Capability.EMBEDDING);
            return JitLlmProvider.this.embed(id(), Requests.texts(texts));
        }
    }
}
