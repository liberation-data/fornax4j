package org.fornax4j.llama;

import org.fornax4j.Isolation;
import org.fornax4j.EngineFailure;
import org.fornax4j.ModelFailedException;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.Worker;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.DecideRequest;
import org.fornax4j.api.Decider;
import org.fornax4j.api.Decision;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Message;
import org.fornax4j.api.Model;
import org.fornax4j.api.Reply;
import org.fornax4j.api.Reranker;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToLongBiFunction;

/**
 * fornax-api's chat, decisions, embeddings and reranking in-process, through llama.cpp: with fornax-llama on the
 * classpath, {@code Fornax.open()} runs a chat or vision model (a catalogue alias, an {@code org/name:TAG} reference or
 * a GGUF's path) as a {@link Chat} and a {@link Decider}, and an embedding model ({@code all-minilm-l6-v2},
 * {@code bge-small-en-v1.5}, {@code nomic-embed-text-v1.5}, {@code qwen3-embedding-0.6b}, {@code bge-m3}, or an
 * embedding GGUF by reference or path) as an {@link Embedder}. A reranker ({@code qwen3-reranker-0.6b}, or a reranker GGUF by reference or path) is
 * opened and listed with the {@code RERANK} trait alone, as a {@link Reranker}, and Fornax4j Server reranks with it through {@link JsonChat#rerank}, which the
 * reranker's handle calls too. Models load as Fornax4j Server loads them, with its runtime's context
 * (the server's default, 8192 tokens, for {@code Fornax.open()}) and, for a chat model, its slots, so a call answers
 * and fails alike in-process and on a server ({@link InProcessProvider} has the rest: names, downloads, the pool,
 * closing).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 * Fornax4j Server makes it from its factory and runs its chat and embeddings through {@link JsonChat}, which is
 * internal.
 */
public final class LlamaProvider extends InProcessProvider implements JsonChat {

    /** A chat model's slots and their KV cache, from its runtime's context size and {@code parallel}. */
    private final ChatSlots chatSlots;

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new LlamaProvider(shared);
        }
    }

    /** What each chat model's template can do, which its traits and its tool refusal both read. */
    private final ChatTemplates templates;

    LlamaProvider(Shared shared) { this(shared, (ChatSlots.KvBytes) LlamaProvider::kvCacheBytes, ChatTemplates.SHARED); }

    /**
     * The KV cache's size, read from the GGUF's header where {@code fornax.isolation} says models run: in this JVM
     * ({@link LlamaModel#kvCacheBytes}), or with {@code process} in the helper process that reads headers
     * ({@link HeaderReader}), so that this JVM never parses a downloaded file's header. Public for a model another
     * module loads outside this provider's pool, but holds the pool's budget for (fornax-sd's prompt upsampler).
     *
     * @throws IllegalStateException if the file can't be read as a GGUF
     */
    public static long kvCacheBytes(String gguf, int contextTokens) { return kvCacheBytes(gguf, contextTokens, 1, true); }

    /**
     * {@link #kvCacheBytes(String, int)} for a context that {@code sequences} share, with or without a sliding-window
     * model's full window cache, as {@link LlamaModel#kvCacheBytes(String, int, int, boolean)} says.
     *
     * @throws IllegalStateException if the file can't be read as a GGUF
     */
    public static long kvCacheBytes(String gguf, int contextTokens, int sequences, boolean fullWindowCache) {
        return Isolation.configured() == Isolation.PROCESS
                ? HeaderReader.SHARED.kvBytes(gguf, contextTokens, sequences, fullWindowCache)
                : LlamaModel.kvCacheBytes(gguf, contextTokens, sequences, fullWindowCache);
    }

    /** With the KV cache's size worked out by {@code kvCacheBytes} (GGUF, context tokens): the engine's, but in tests. */
    LlamaProvider(Shared shared, ToLongBiFunction<String, Integer> kvCacheBytes) {
        this(shared, kvCacheBytes, ChatTemplates.SHARED);
    }

    /** With the templates read by {@code templates}: the engine's, but in tests. */
    LlamaProvider(Shared shared, ToLongBiFunction<String, Integer> kvCacheBytes, ChatTemplates templates) {
        this(shared, (gguf, tokens, sequences, full) -> kvCacheBytes.applyAsLong(gguf, tokens), templates);
    }

    /** With the KV cache's size worked out by {@code kvCacheBytes} for the slots and window cache a model loads with. */
    LlamaProvider(Shared shared, ChatSlots.KvBytes kvCacheBytes, ChatTemplates templates) {
        super(shared, EnumSet.of(Capability.CHAT, Capability.VISION, Capability.EMBEDDING, Capability.RERANK,
                Capability.DECIDE));
        var settings = runtime().settings();
        this.chatSlots = new ChatSlots(settings.parallel(), settings.fullWindowCache(), kvCacheBytes);
        this.templates = templates;
    }

    /**
     * {@code TOOLS} for a template with a tool-call format, {@code TOOLS} and {@code GENERIC_TOOLS} for one with none
     * ({@link GenericTools}), {@code THINKING} for one that can be told to think, read from the GGUF's header
     * ({@link ChatTemplates}); the server's listing and {@code Fornax.models()} both read it here.
     */
    @Override public Set<Capability> templateTraits(Path gguf) { return templates.traits(gguf); }

    /** llama.cpp reads them: a catalogue chat model lists what the catalogue declares for it. */
    @Override public boolean readsTemplates() { return true; }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /** {@link #load(Found, LocalRuntime.Context)} with the context a load without a size gets. */
    @Override protected AutoCloseable load(Found f) { return load(f, runtime().context(f, 0)); }

    /**
     * A chat model with its mmproj when it is a vision model, or with its slots when it has several, or an embedding
     * model or a reranker, all with the context the runtime chose for the load (each slot's; an embedding model's or a
     * reranker's grows to it only as a text needs it), as the server loads them. A chat model's window cache is as
     * large as its context unless the runtime's settings say otherwise ({@link LocalRuntime.Settings#fullWindowCache}).
     */
    @Override protected AutoCloseable load(Found f, LocalRuntime.Context c) {
        String gguf = f.file("gguf").toString();
        int context = c.size();
        int slots = slots(f);
        // its worker, where fornax.isolation asks for one, given the runtime's environment (#1273)
        Worker.Options worker = workerOptions();
        if (slots > 1) return LlamaModel.load(gguf, null, LlamaModel.Mode.CHAT, -1, context, slots,
                chatSlots.fullWindowCache(), worker);
        return switch (f.use()) {
            case CHAT -> LlamaModel.load(gguf, vision(f) ? f.file("mmproj").toString() : null, LlamaModel.Mode.CHAT, -1,
                    context, 1, chatSlots.fullWindowCache(), worker);
            case EMBEDDING -> LlamaModel.load(gguf, null, LlamaModel.Mode.EMBED, -1, context, 1, true, worker);
            case RERANK -> LlamaModel.load(gguf, null, LlamaModel.Mode.RERANK, -1, context, 1, true, worker);
            default -> throw new IllegalStateException(f.id() + ": llama.cpp loads no model for " + f.use() + " here");
        };
    }

    private static boolean vision(Found f) { return f.set() != null && f.set().kind() == Kind.VISION; }

    @Override protected void stop(AutoCloseable model) { ((LlamaModel) model).cancel(); }

    /** The runtime's {@code parallel} for a chat model that isn't a vision model ({@link ChatSlots#slots}), else 1. */
    @Override protected int slots(Found f) { return chatSlots.slots(f); }

    /** {@link #extraBytes(Found, LocalRuntime.Context)} at the context a load without a size gets. */
    @Override protected long extraBytes(Found f) { return extraBytes(f, runtime().context(f, 0)); }

    /**
     * The KV cache of a chat model's slots at that context, as the server counts it ({@link ChatSlots#kvBytes}), one
     * slot and the default context included. An embedding model's or a reranker's isn't: it grows only as a text needs
     * it.
     */
    @Override protected long extraBytes(Found f, LocalRuntime.Context context) {
        return f.use() == Capability.CHAT ? chatSlots.kvBytes(f, slots(f), context) : 0;
    }

    /**
     * A chat model, vision ones included, takes a context size of the caller's choosing. An embedding model's or a
     * reranker's is the runtime's, the most a text may take, which it grows to only as one needs it.
     */
    @Override protected boolean takesContextSize(Found f) { return f.use() == Capability.CHAT; }

    // ---- JsonChat: the server's chat and embeddings ----

    /** Images only to a vision model, which is loaded with its mmproj; llama.cpp runs every other chat model. */
    @Override public void check(Found f, boolean images) {
        if (images && !vision(f))
            throw new IllegalArgumentException(f.id() + " takes no images; use a vision model (" + LocalModels.ids(Kind.VISION) + ")");
    }

    /** A model whose template can't be read, once its GGUF is on disk: {@link #checkTools(String)}. */
    @Override public void checkTools(Found f) { checkTools(f.id()); }

    /** And what the generic format can't take of the request's tools: {@link #checkTools(String, String)}. */
    @Override public void checkTools(Found f, String requestJson) { checkTools(f.id(), requestJson); }

    /**
     * Refuses tools for a chat model whose template can't be read ({@link ChatTemplates#checkTools}), rather than have
     * llama.cpp drop them; one with no tool-call format calls them through {@link GenericTools}. A model not
     * downloaded yet passes: its caller checks again once it is, before the chat runs (the server after finding it, a
     * handle inside its call). Every catalogue chat model calls tools, so none would be refused here once downloaded.
     *
     * @throws IllegalArgumentException naming the model
     */
    void checkTools(String model) {
        runtime().models().gguf(model, Capability.CHAT).ifPresent(gguf -> templates.checkTools(model, gguf));
    }

    /**
     * {@link #checkTools(String)}, and what the generic format refuses ({@link GenericTools#request}: a response
     * schema or logprobs with the tools) for a model whose template has no tool-call format, before anything loads:
     * read from its GGUF, or for a catalogue model not downloaded yet, from what the catalogue declares
     * ({@code GENERIC_TOOLS}).
     */
    void checkTools(String model, String requestJson) {
        checkTools(model);
        if (runtime().models().gguf(model, Capability.CHAT).isPresent()) genericRequest(model, requestJson);
        else if (GenericTools.callsTools(requestJson) && declares(model, Capability.GENERIC_TOOLS))
            GenericTools.request(model, requestJson);   // the request it would send: refuses what the format can't take
    }

    /** Whether Fornax4j's catalogue declares this trait for the model by this name ({@link ModelCatalog#declared}). */
    private static boolean declares(String model, Capability trait) {
        return ModelCatalog.byName(model).map(m -> ModelCatalog.declared(m).contains(trait)).orElse(false);
    }

    /**
     * The request the engine is sent instead, through {@link GenericTools}, for tools to a model whose GGUF is on disk
     * and whose template has no tool-call format ({@link ChatTemplates#generic}), or for earlier calls and results
     * there in a request that calls none ({@link GenericTools#history}); else null, for the request as it is.
     *
     * @throws IllegalArgumentException for what the generic format can't take, naming the model
     */
    String genericRequest(String model, String requestJson) {
        if (!GenericTools.callsTools(requestJson) && !GenericTools.hasToolTurns(requestJson)) return null;
        return runtime().models().gguf(model, Capability.CHAT)
                .map(gguf -> GenericTools.forModel(model, gguf, templates, requestJson)).orElse(null);
    }

    /**
     * A request that calls no tools ({@code chat(messages)}) as the engine is sent it: with earlier calls and results
     * written as text for a model whose template has no tool-call format ({@link #genericRequest}), which can't render
     * them as they are; else as it is. Asked once the model is loaded, so a GGUF this call downloaded is read.
     */
    String withHistory(String model, String requestJson) {
        requestJson = forCatalogue(model, requestJson);
        String generic = genericRequest(model, requestJson);
        return generic != null ? generic : requestJson;
    }

    /**
     * The request as the model by this name is sent it, the one place a chat request meets the model's catalogue entry:
     * in-process ({@link Handle}'s chats) and from a server ({@link #chatJson(String, String, Consumer, Stopper,
     * LoadListener)}, which a Fornax4j Server's {@code /v1/chat/completions} and its clients reach) alike. With
     * {@code "thinks": false} for a catalogue model that never thinks ({@link #thinking}), and the model's own
     * sampling where the request sets none ({@link #chatDefaults}).
     *
     * <p>Public for fornax-server's tests, which check that a server's request is sent as the same request in-process
     * is (#835). <b>Not API.</b>
     */
    public static String forCatalogue(String model, String requestJson) {
        return chatDefaults(model, thinking(model, requestJson));
    }

    /**
     * The request with the model's catalogue defaults ({@link ModelCatalog#chatDefaults}) where it sets none: MedGemma's
     * frequency penalty, for a request with no {@code frequency_penalty} of its own and no schema, grammar or tools to
     * constrain its output ({@link org.fornax4j.hub.ModelSet.ChatDefaults#constrained}). An explicit value, 0 included,
     * is kept. A model without defaults, and one outside the catalogue, are sent the request as it is.
     */
    static String chatDefaults(String model, String requestJson) {
        var defaults = ModelCatalog.chatDefaults(model);
        if (defaults.isEmpty()) return requestJson;
        Map<String, Object> req = Json.map(Json.parse(requestJson));
        Map<String, Object> with = defaults.applyTo(req);
        return with == req ? requestJson : Json.write(with);
    }

    /**
     * The request with {@code "thinks": false} for a catalogue model that never thinks (no {@code THINKING} declared),
     * so the engine reads no reasoning from its reply and a request's grammar (a schema, tools) has no thinking block
     * before the answer, which such a model, kept from the token it wants, would open and never close (#618); else as
     * it is. A model outside the catalogue may think without a switch in its template, so it is left to the engine.
     */
    static String thinking(String model, String requestJson) {
        if (ModelCatalog.byName(model).isEmpty() || declares(model, Capability.THINKING)) return requestJson;
        Map<String, Object> req = new LinkedHashMap<>(Json.map(Json.parse(requestJson)));
        req.put("thinks", false);
        return Json.write(req);
    }

    /**
     * On a model with slots, the request takes one ({@link #chatInSlot}), and a stop ends only it; else the model's
     * {@code cancel()} stops it. The engine's failures are thrown as they are, not as {@link EngineFailure#typed} gives
     * them: the server reads their code. A stop asked for while the request waits (for a slot, for a serial model in
     * use, for the GPU's turn) gives it up there: it is never run, so its prompt isn't read for a client that has gone.
     */
    @Override public String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop,
            LoadListener loads) {
        return call(model, Capability.CHAT, loads, stop, (LlamaModel m) -> chatOn(m, model, requestJson, onContent, stop));
    }

    /**
     * {@link #chatJsonOn}, or through {@link GenericTools} for tools to a model whose template has no tool-call format:
     * its reply is JSON until it is complete, so the answer reaches {@code onContent} whole, at the end. A request there
     * that calls no tools but has earlier calls and results is streamed as any other, with them written as text.
     */
    private String chatOn(LlamaModel m, String model, String requestJson, Consumer<String> onContent, Stopper stop) {
        requestJson = forCatalogue(model, requestJson);
        String generic = genericRequest(model, requestJson);
        if (generic == null) return chatJsonOn(m, requestJson, onContent, stop);
        if (!GenericTools.callsTools(requestJson)) return chatJsonOn(m, generic, onContent, stop);   // history alone
        String reply = chatJsonOn(m, generic, null, stop);
        return GenericTools.reply(reply, onContent, stop.requested());
    }

    /**
     * A request on a leased model, stopped by {@code stop} alone: the server's chat and fornax-api's streamed one. Its
     * first piece tells the GPU's gate its prompt is read ({@link #markingFirstOutput}), whether or not its caller
     * takes the pieces: so a picture's starved step waits for the prompt's read, not for the whole answer (#1097).
     */
    private static String chatJsonOn(LlamaModel m, String requestJson, Consumer<String> pieces, Stopper stop) {
        Consumer<String> onContent = markingFirstOutput(pieces);
        return m.slots() > 1
                ? chatInSlot(sub -> m.chatJsonAsync(requestJson, List.of(), sub), onContent, stop)
                : stop.during(m::cancel, () -> m.chatJson(requestJson, onContent));
    }

    /** As {@link Handle#embed}, which checks the texts first: a server has checked its own, with its own messages. */
    @Override public Embeddings embed(String model, List<String> texts) {
        return call(model, Capability.EMBEDDING, (LlamaModel m) -> {
            LlamaModel.Embeddings e;
            try { e = m.embeddings(texts, LlamaModel.EmbedOptions.DEFAULT); }
            catch (IllegalStateException x) { throw pooledError(x); }
            return new Embeddings(e.vectors(), e.tokens());
        });
    }

    /**
     * {@link LlamaModel#reranking}: the scores and the tokens the engine read for the pairs. It fails as an embedding
     * does ({@link #pooledError}).
     */
    @Override public Ranking rerank(String model, String query, List<String> documents) {
        return call(model, Capability.RERANK, (LlamaModel m) -> {
            LlamaModel.Reranking r;
            try { r = m.reranking(query, documents); }
            catch (IllegalStateException x) { throw pooledError(x); }
            return new Ranking(r.scores(), r.tokens());
        });
    }

    /**
     * {@link LlamaModel#decideJson}, on the model loaded for chat, after {@link #checkDecide}: before anything is
     * downloaded; with a gate, on the model the call found once it is decided on, before it is leased. A refusal of the
     * request (rc 2) is an {@link IllegalArgumentException} with the engine's message, as {@code LlamaModel} throws it.
     */
    @Override public String decideJson(String model, String requestJson) {
        boolean gated = gated();
        if (!gated) checkDecide(runtime().models().find(model, Capability.CHAT, false));
        return call(model, Capability.CHAT, f -> {
            if (gated) checkDecide(f);
            return f;
        }, (LlamaModel m) -> m.decideJson(requestJson, List.of()));
    }

    /**
     * A chat model with several slots ({@link ChatSlots#slots}) can't decide yet: the engine scores on the sequence a
     * serial model has, and a batched model's are its slots'. Refused before it loads, rather than once it has.
     */
    @Override public void checkDecide(Found f) {
        int slots = slots(f);
        if (slots > 1)
            throw new IllegalStateException(f.id() + " runs with " + slots + " slots (parallel " + slots + "), and a "
                    + "model with slots can't decide yet: run it with parallel 1 (fornax serve --parallel 1)");
    }

    /**
     * A chat on a model with slots, where {@code cancel()} would stop every slot's request. This one is stopped through
     * its subscription instead (a stop sequence, a client that has gone): the engine then ends just this request with
     * the text so far, as {@code cancel()} ends a serial chat, so the callers see what they would there. The content
     * pieces arrive through a buffer on another thread, so this returns only once the last of them has been
     * delivered: a stream's final chunk must not overtake its content. The engine's failure is thrown as it is, as a
     * serial chat throws it.
     *
     * @param start runs the chat, streaming its content to the subscriber ({@code LlamaModel.chatJsonAsync})
     */
    static String chatInSlot(Function<Flow.Subscriber<String>, CompletableFuture<String>> start, Consumer<String> onContent,
                             Stopper stop) {
        CompletableFuture<Flow.Subscription> subscribed = new CompletableFuture<>();
        CompletableFuture<Void> delivered = new CompletableFuture<>();   // no more pieces will reach onContent
        // attached first, so a stop asked for already cancels the subscription in onSubscribe, before any piece
        stop.attach(() -> subscribed.thenAccept(s -> { s.cancel(); delivered.complete(null); }));
        try {
            var f = start.apply(new Flow.Subscriber<String>() {
                @Override public void onSubscribe(Flow.Subscription s) {
                    subscribed.complete(s);
                    s.request(Long.MAX_VALUE);
                }
                @Override public void onNext(String piece) {
                    if (onContent == null) return;
                    try { onContent.accept(piece); }
                    catch (RuntimeException | Error e) { delivered.complete(null); throw e; }   // cancels the subscription
                }
                @Override public void onError(Throwable t) { delivered.complete(null); }
                @Override public void onComplete() { delivered.complete(null); }
            });
            String reply = f.join();
            delivered.join();
            return reply;
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw e;
        } finally { stop.detach(); }
    }

    /** A subscriber taking every piece, each to {@code pieces}: for an async chat whose pieces only mark its start. */
    static Flow.Subscriber<String> subscriber(Consumer<String> pieces) {
        return new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(String piece) { pieces.accept(piece); }
            @Override public void onError(Throwable t) {}
            @Override public void onComplete() {}
        };
    }

    // ---- fornax-api ----

    /** The request {@code chatJson} takes for these messages: what the server sends it for a request with only them. */
    static String request(List<Message> messages) { return Json.write(Map.of("messages", Requests.messages(messages))); }

    /** {@code chatJson}'s reply as a {@link Reply}: its content, finish reason and usage, as the server gives them. */
    static Reply reply(String json) {
        Object r = Json.parse(json);
        Map<String, Object> usage = Json.map(Json.get(r, "usage"));
        return new Reply(Json.get(r, "message", "content") instanceof String s ? s : "",
                Json.get(r, "finish_reason") instanceof String f ? f : null,
                usage == null ? 0 : Json.whole(usage.get("prompt_tokens")), usage == null ? 0 : Json.whole(usage.get("completion_tokens")));
    }


    /**
     * The request {@code chatJson} takes for a {@link ChatRequest}: what a Fornax4j Server makes of the one fornax-api
     * sends it ({@link Requests#engineChat}), its tools' and response schema's grammars checked as the server checks
     * them, so that one the engine can't take is refused with the server's message, before anything is loaded.
     *
     * <p>Public for fornax-jitllm's handles, whose engine takes the same request (#567). <b>Not API.</b>
     *
     * @throws IllegalArgumentException for a tool's parameters or a response schema past what the grammar takes
     */
    public static String request(ChatRequest r) {
        Map<String, Object> req = Requests.engineChat(r);
        if (req.get("tools") != null) Schemas.requireBuildable(req.get("tools"), "tools");
        if (req.get("json_schema") != null) Schemas.requireBuildable(req.get("json_schema"), "response_format");
        return Json.write(req);
    }

    /**
     * The reply {@code engine} gives, its pieces streamed into {@code into} as it runs ({@link ChatRequests#demux}: the
     * reasoning's and the tool calls' apart from the answer's), then the rest of it from the engine's whole reply. A failure the request
     * caused is an {@link IllegalArgumentException} (a prompt longer than the context a {@code ContextFullException}),
     * as {@link EngineFailure#typed} has it; one that the caller's callback threw is thrown as it is, rather than what
     * the engine made of it (a slot's chat ends with the text so far). A reply
     * cancelled before it starts (while its model loaded) isn't started: a serial model's {@code cancel()} stops only
     * the generation under way, so the stop would be lost and the whole reply generated for nobody. Nor is one whose
     * callback threw for its model's load, which {@link ChatAssembly} kept until now.
     *
     * <p>Handles run it through {@link #streamedAsync}, fornax-jitllm's too, whose engine gives the same pieces and
     * reply (#567).
     *
     * <p>With {@code logprobs} (the request asked for them: {@link ChatRequest#logprobs()}) the engine's tokens
     * ({@link JsonChat#LOGPROBS_MARK}, and its reply's {@code logprobs}) go on with the pieces of the answer that
     * finish them, and the reply has them ({@link ChatAssembly#engineLogprobs}).
     *
     * @param engine runs the request, giving each piece to the consumer, and returns {@code chatJson}'s reply
     */
    static Reply streamed(ChatAssembly into, boolean logprobs, Function<Consumer<String>, String> engine) {
        into.rethrow();
        if (into.cancelled()) throw new CancellationException("cancelled before it started");
        String json;
        try {
            json = engine.apply(ChatRequests.demux(into::content, into::reasoning, into::enginePiece,
                    logprobs ? into::engineLogprobs : null));
        }
        catch (RuntimeException e) {
            into.rethrow();
            throw e instanceof IllegalStateException ise ? EngineFailure.typed(ise) : e;
        }
        into.rethrow();
        into.engineReply(json);
        return into.reply();
    }

    /** A provider's {@code callAsync} for one model's chat: the call's work on the model, told the call's loads. */
    @FunctionalInterface
    public interface ChatCall<M> {
        CompletableFuture<Reply> callAsync(LoadListener loads, BiFunction<M, CompletableFuture<Reply>, Reply> work);
    }

    /** A chat on a leased model: runs the engine's request, giving each piece to {@code onContent}, until {@code stop}. */
    @FunctionalInterface
    public interface ChatRun<M> {
        String run(M model, Consumer<String> onContent, Stopper stop);
    }

    /**
     * A handle's streamed chat, {@link #streamed} in a provider's {@code callAsync}: the model's load told to
     * {@code onDelta}, a cancelled future stopping the run through its {@link Stopper} and the assembly's
     * deliveries. llama.cpp's handles and fornax-jitllm's share it (#641). <b>Not API.</b>
     *
     * <p>{@code run} runs inside {@link #streamed}, so it is not started for a reply cancelled while its model loaded or
     * whose callback threw for the load, and fails the future as {@code streamed} throws: a refusal of its own (an
     * {@link IllegalArgumentException}, as llama.cpp's tool check once the model is downloaded) as it is.
     *
     * @param request what was asked: with {@link ChatRequest#logprobs()}, the engine's tokens go on with the pieces
     *                ({@link #streamed})
     * @param call    the provider's {@code callAsync} for the model, which is protected
     * @param run     the request on the leased model
     */
    public static <M> CompletableFuture<Reply> streamedAsync(ChatRequest request, Consumer<ChatDelta> onDelta,
                                                             ChatCall<M> call, ChatRun<M> run) {
        boolean logprobs = request.logprobs() != null;
        var into = new ChatAssembly(onDelta);
        CompletableFuture<Reply> reply = call.callAsync(LoadListener.reporting(into::loading, into::loaded), (m, out) -> {
            Stopper stop = new Stopper();
            out.whenComplete((r, e) -> { if (out.isCancelled()) stop.stop(); });
            return streamed(into, logprobs, onContent -> run.run(m, onContent, stop));
        });
        reply.whenComplete((r, e) -> { if (reply.isCancelled()) into.cancel(); });
        return reply;
    }

    /**
     * An embedding's or a reranking's failure as an {@link IllegalArgumentException} (a text longer than the context is
     * the request's fault, as on a server), with the message a server's 400 gives: the engine's without its code. A
     * model that failed ({@link ModelFailedException}: the GPU, not the request) stays as it is, for
     * {@code InProcessProvider} to tell as fornax-api's, as the server tells it with a 503.
     */
    static RuntimeException pooledError(IllegalStateException e) {
        if (e instanceof ModelFailedException failed) return failed;
        return new IllegalArgumentException(EngineFailure.withoutCode(e), e);
    }

    /**
     * A chat, embedding or reranking model: every interface llama.cpp has, its traits saying which it may be used as (a
     * reranker's, {@code RERANK} alone: a {@link Reranker}, and none of the others).
     */
    final class Handle extends InProcessProvider.Handle implements Chat, Embedder, Reranker, Decider {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        /** Its first piece tells the GPU's gate its prompt is read ({@link #markingFirstOutput}, #1097). */
        @Override public Reply chat(List<Message> messages) {
            Requests.chat(ChatRequest.of(messages), this::need);
            String request = request(messages);
            var timing = new LoadListener.Timing();
            Reply reply = call(id(), Capability.CHAT, timing, (LlamaModel m) -> {
                try { return reply(m.chatJson(withHistory(id(), request), markingFirstOutput(null))); }
                catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            });
            return reply.withTiming(timing.get());
        }

        /**
         * Cancelling the future stops the answer: the engine's own future is cancelled, as a server's request is. Its
         * first piece tells the GPU's gate its prompt is read ({@link #markingFirstOutput}, #1097).
         */
        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            Requests.chat(ChatRequest.of(messages), this::need);
            String request = request(messages);
            return callAsync(id(), Capability.CHAT, LoadListener.NONE, (LlamaModel m, CompletableFuture<Reply> out) -> {
                Consumer<String> mark = markingFirstOutput(null);   // null on the CPU: no turn to tell
                CompletableFuture<String> engine = mark == null ? m.chatJsonAsync(withHistory(id(), request))
                        : m.chatJsonAsync(withHistory(id(), request), List.of(), subscriber(mark));
                out.whenComplete((r, e) -> { if (out.isCancelled()) engine.cancel(true); });
                try { return reply(engine.join()); }
                catch (CompletionException e) {
                    if (e.getCause() instanceof IllegalStateException ise) throw EngineFailure.typed(ise);
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw e;
                }
            }, Reply::withTiming);
        }

        /**
         * The engine's own future isn't used, as {@link #chatAsync(List)} uses it: the request runs on a thread of the
         * pool's, attached to a {@link Stopper} that cancelling the future stops, which on a model with slots ends just
         * this request, as a server's client that hangs up ends it. The model's load is told to {@code onDelta} as the
         * pool runs it; cancelling while it loads tells nothing more, not even that it has loaded.
         *
         * <p>Tools on a model that can't call them ({@link #checkTools(String, String)}) are refused here, with the
         * server's message, before anything loads; for a model this call downloads, the future fails with it once it is
         * here (and loaded: the pool loads a model before its call runs). Tools to a model whose template has no
         * tool-call format go through {@link GenericTools}, whose answer comes whole, at the end.
         */
        @Override public CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta) {
            Requests.chat(request, this::need);
            String engineRequest = request(request);   // the tools' schemas first, as a server checks them first
            boolean tools = !request.tools().isEmpty();
            if (tools) checkTools(id(), engineRequest);
            return streamedAsync(request, onDelta,
                    (loads, work) -> callAsync(id(), Capability.CHAT, loads, work, Reply::withTiming),
                    (LlamaModel m, Consumer<String> onContent, Stopper stop) -> {
                        if (tools) checkTools(id(), engineRequest);   // downloaded by this call: its template is here now
                        return chatOn(m, id(), engineRequest, onContent, stop);
                    });
        }

        /** A text longer than the context is the request's fault, as on a server: every engine failure here is. */
        @Override public Embeddings embed(List<String> texts) {
            need(Capability.EMBEDDING);
            return LlamaProvider.this.embed(id(), Requests.texts(texts));
        }

        /** Checked first as a server checks it; a query or pair longer than the context is the request's fault, as there. */
        @Override public org.fornax4j.api.Ranking rerank(String query, List<String> documents) {
            need(Capability.RERANK);
            return ranking(id(), query, documents);
        }

        @Override public Decision decide(DecideRequest request) { return decide(List.of(request)).getFirst(); }

        /** Checked first as a server checks it ({@link Requests#decide}); each run of requests one engine call. */
        @Override public List<Decision> decide(List<DecideRequest> requests) {
            return decisions(id(), Requests.decide(requests, this::need));
        }
    }
}
