package org.fornax4j.jitllm;

import org.fornax4j.internal.JsonChat;
import org.fornax4j.Call;
import org.fornax4j.Isolation;
import org.fornax4j.ModelThread;
import org.fornax4j.Wire;
import org.fornax4j.Worker;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.llama.LlamaModel.Embeddings;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Result;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A GGUF language model running on the GPU through <a href="https://github.com/beehive-lab/jitllm">jitllm</a>, a
 * pure-Java inference engine whose kernels TornadoVM compiles at run time for CUDA, OpenCL or Metal. It takes the same
 * {@link Message}s and {@link Options} as {@code LlamaModel} and gives the same {@link Result}, so code written for
 * one runs on the other: {@code chat}, {@code chatJson} (what fornax-server serves), {@code embed} and
 * {@code embeddings}, streaming, the async methods and {@code cancel}. jitllm samples with temperature and top-p
 * only: {@link Options#minP()} is ignored, as is {@link Options#reasoningEffort()}, and a {@link Options#frequencyPenalty()}
 * other than 0 is refused. Images, audio, tools, JSON-schema constrained output and reranking stay with
 * {@code LlamaModel}.
 *
 * <p>jitllm needs a TornadoVM SDK ({@code TORNADOVM_HOME}) and the JVM options it lists. When this JVM was started
 * with them, {@code --add-modules jdk.incubator.vector}, {@code -Duse.tornadovm=true} and
 * {@code -Dtornado.tvm.maxbytecodesize=65536} (or more), the model loads in-process. Otherwise (a plain {@code java}
 * or {@code ./gradlew run}) it loads in a
 * {@link Worker}, a child JVM started with TornadoVM's options (see {@link TornadoJvm}), behind this same API; so does
 * every JitLlmModel with {@code -Dfornax.isolation=process}. A crash there (in the GPU driver, say) fails the call in
 * flight with a {@link org.fornax4j.WorkerCrashedException} instead of killing this JVM, and the next call
 * restarts the worker and loads the model again.
 *
 * <p>The model's path can be a file, an {@code org/name:TAG} reference or a catalogue alias, as for
 * {@code LlamaModel}: it is downloaded into the Hugging Face cache on first use.
 *
 * <p>Threads: calls run one at a time, in arrival order, from any thread; {@link #cancel()} and {@link #close()} are
 * safe from any thread. Each call starts from an empty context: the messages are the whole conversation.
 */
public final class JitLlmModel implements AutoCloseable {
    /** What a model is loaded for. */
    public enum Mode { CHAT, EMBED }

    private final Mode mode;
    private final ModelThread thread;
    private final Engine local;              // in-process, or null
    private final Worker.Instance remote;    // in a worker, or null
    private final Worker worker;
    private final int embeddingSize;
    private final boolean opensInside;       // replies start inside a think block their prompt opened

    /** A chat model with 8192 tokens of context. */
    public JitLlmModel(String ggufPath) { this(ggufPath, 8192, Mode.CHAT); }

    /** @param contextSize tokens of context (the KV cache); 0 for the model's own maximum */
    public JitLlmModel(String ggufPath, int contextSize) { this(ggufPath, contextSize, Mode.CHAT); }

    /** A chat or embedding model, in-process if this JVM has TornadoVM, else in a worker of its own. */
    public JitLlmModel(String ggufPath, int contextSize, Mode mode) {
        this(ggufPath, contextSize, mode, Worker.Options.DEFAULT);
    }

    /**
     * {@link #JitLlmModel(String, int, Mode)}, its worker, where it needs one, started with {@code worker} (and
     * TornadoVM's arguments): a runtime's, which gives it the runtime's environment
     * ({@link Worker.Options#environmentEdit}, {@code InProcessProvider.workerOptions}, #1273).
     */
    JitLlmModel(String ggufPath, int contextSize, Mode mode, Worker.Options worker) {
        this(locate(sdkFirst(ggufPath)), contextSize, mode, inProcessPossible() ? null : workerFor(ggufPath, worker), true);
    }

    /** The path as given, once a model that will need a worker has its TornadoVM SDK: said before any download. */
    private static String sdkFirst(String ggufPath) {
        checkRuntime();
        return ggufPath;
    }

    /**
     * Throws an IllegalStateException that says what to set if jitllm couldn't run here: neither this JVM has
     * TornadoVM (see {@link #inProcessPossible}) nor is there an SDK for a worker. For a caller to check before it
     * downloads a model.
     */
    public static void checkRuntime() {
        if (!inProcessPossible()) TornadoJvm.home();
    }

    /** The model in a worker process of its own, whether or not this JVM has TornadoVM. */
    public static JitLlmModel isolated(String ggufPath, int contextSize, Mode mode) {
        TornadoJvm.home();   // before any download
        return new JitLlmModel(locate(ggufPath), contextSize, mode, workerFor(ggufPath), true);
    }

    /** In this JVM whatever fornax.isolation says: what a worker loads. */
    static JitLlmModel inProcess(String ggufPath, int contextSize, Mode mode) {
        if (!tornadoJvm())
            throw new IllegalStateException("jitllm in this JVM needs TornadoVM's tornado-argfile, --add-modules "
                    + "jdk.incubator.vector, -Duse.tornadovm=true and -Dtornado.tvm.maxbytecodesize=" + MAX_BYTECODE);
        return new JitLlmModel(ggufPath, contextSize, mode, null, false);
    }

    private JitLlmModel(String ggufPath, int contextSize, Mode mode, Worker worker, boolean ownsWorker) {
        if (contextSize < 0) throw new IllegalArgumentException("contextSize must be 0 or more");
        this.mode = java.util.Objects.requireNonNull(mode, "mode");
        String name = "jitllm-" + fileName(ggufPath);
        if (worker != null) {
            Worker.Instance r;
            try {
                r = worker.open(JitLlmService.class.getName(), JitLlmService.config(ggufPath, contextSize, mode));
                Info info = Info.decode(r.invoke("info", null));
                embeddingSize = info.embeddingSize();
                opensInside = info.opensInside();
            } catch (RuntimeException e) {
                if (ownsWorker) worker.close();
                throw e;
            }
            Worker.Instance instance = r;
            this.remote = instance;
            this.local = null;
            this.worker = worker;
            thread = new ModelThread(name, () -> {
                try { instance.close(); } finally { if (ownsWorker) worker.close(); }
            }, instance::cancel, null);
            return;
        }
        this.remote = null;
        this.worker = null;
        Engine e = new Engine(Path.of(ggufPath), contextSize, mode == Mode.EMBED);
        this.local = e;
        embeddingSize = e.embeddingSize();
        opensInside = e.opensInside();
        thread = new ModelThread(name, e::close, e::cancel, null);
    }

    /** A worker's info reply: the model's embedding length (0 for chat) and whether its replies open thinking. */
    record Info(int embeddingSize, boolean opensInside) {
        /** Reads a worker's info reply, as JitLlmService.info writes it. */
        static Info decode(byte[] bytes) {
            Wire.In in = new Wire.In(bytes);
            int embeddingSize = in.integer();
            return new Info(embeddingSize, in.bool());
        }
    }

    /** Whether a reply starts inside a think block its prompt opened (DeepSeek-R1 distills). */
    boolean opensInside() { return opensInside; }

    /** Whether this model runs in a worker process. */
    public boolean isIsolated() { return remote != null; }

    /** The worker this model runs in, or null for one in-process. */
    public Worker worker() { return worker; }

    public Mode mode() { return mode; }

    /** The length of an embedding, for a model loaded in {@link Mode#EMBED}. */
    public int embeddingSize() {
        requireMode(Mode.EMBED, "embeddingSize");
        return embeddingSize;
    }

    /** Stops the call in progress, if any: it returns the text so far. */
    public void cancel() { thread.cancel(); }

    /**
     * Stops the engine's generation in progress, prompt processing included: for a worker, whose calls run on the
     * worker's own thread rather than this model's.
     */
    void cancelEngine() {
        if (local != null) local.cancel();
        else thread.cancel();
    }

    // ---- chat ----

    /**
     * Refuses messages with images or audio, which jitllm has no encoder for: they would otherwise be dropped (a
     * worker gets only the roles and text), and the model would answer as if they weren't there.
     */
    static void requireText(List<Message> messages) {
        if (messages.stream().anyMatch(m -> !m.images().isEmpty() || !m.audio().isEmpty()))
            throw new UnsupportedOperationException("jitllm runs language models only: use LlamaModel for images and audio");
    }

    /**
     * Refuses a frequency penalty other than 0, as {@code chatJson} does: jitllm samples with temperature and top-p
     * alone, and a reply without it would pass for one with it.
     */
    static void requireNoPenalty(Options o) {
        if (o.frequencyPenalty() != null && o.frequencyPenalty() != 0)
            throw ChatJson.badRequest("frequency_penalty isn't supported by the jitllm engine");
    }

    public Result chat(List<Message> messages, Options o) { return chat(messages, o, null); }

    /**
     * Formats the messages with the model's chat template and generates. onPiece (optional) streams the answer as it
     * is produced. Messages with images or audio are refused: jitllm runs language models only.
     */
    public Result chat(List<Message> messages, Options o, Consumer<String> onPiece) {
        return chat(messages, o, onPiece, null);
    }

    /**
     * {@link #chat(List, Options, Consumer)}, with the model's reasoning (a {@code <think>} block) streamed apart to
     * onReasoning (optional), as {@code LlamaModel}'s chat: the result's {@code text()} is the answer alone and its
     * {@code reasoning()} the reasoning, empty when there is none.
     */
    public Result chat(List<Message> messages, Options o, Consumer<String> onPiece, Consumer<String> onReasoning) {
        return thread.run(c -> chatOn(c, messages, o, onPiece, onReasoning));
    }

    public CompletableFuture<Result> chatAsync(List<Message> messages, Options o) {
        return thread.submit(c -> chatOn(c, messages, o, null, null));
    }

    public CompletableFuture<Result> chatAsync(List<Message> messages, Options o, Flow.Subscriber<? super String> pieces) {
        return thread.submit((Call c, Consumer<String> sink) -> chatOn(c, messages, o, sink, null), pieces);
    }

    public Flow.Publisher<String> chatStream(List<Message> messages, Options o) {
        return thread.publisher((Call c, Consumer<String> sink) -> chatOn(c, messages, o, sink, null));
    }

    Result chatOn(Call call, List<Message> messages, Options o, Consumer<String> onPiece, Consumer<String> onReasoning) {
        requireMode(Mode.CHAT, "chat");
        requireText(messages);
        requireNoPenalty(o);
        return split(opensInside, onPiece, onReasoning, pieces -> remote != null
                ? JitLlmService.decodeResult(remote(call, "chat", JitLlmService.chatArgs(messages, o, pieces != null), pieces))
                : local.chat(call, ChatJson.Request.of(messages, o), pieces).result());
    }

    /** Runs generate (fed the stream, null with no consumer) and splits answer from reasoning, live and returned. */
    static Result split(boolean opensInside, Consumer<String> onPiece, Consumer<String> onReasoning,
                        Function<ChatJson.Content, Result> generate) {
        // the engine streams the reply as generated; the answer and the reasoning are told apart here
        ChatJson.Content pieces = onPiece == null && onReasoning == null ? null
                : new ChatJson.Content(onPiece, onReasoning, opensInside);
        Result raw = generate.apply(pieces);
        if (pieces != null) pieces.finish();
        return ChatJson.result(raw, opensInside);
    }

    /** A worker's chat: the reply as generated, think block and all, for its caller to split. */
    Result rawChatOn(Call call, List<Message> messages, Options o, Consumer<String> onPiece) {
        return local.chat(call, ChatJson.Request.of(messages, o), onPiece).result();
    }

    /**
     * OpenAI-style chat, as {@code LlamaModel.chatJson}: the request's {@code messages}, {@code max_tokens} (or
     * {@code max_completion_tokens}), {@code temperature}, {@code top_p}, {@code seed}, {@code stop} and
     * {@code enable_thinking} (or {@code chat_template_kwargs}' {@code enable_thinking}; without either, a
     * {@code reasoning_effort} of "none" or "minimal" turns thinking off); the response
     * <pre>
     * {"message": {"role": "assistant", "content": "...", "reasoning_content": "..."},
     *  "finish_reason": "stop|length", "usage": {"prompt_tokens": n, "completion_tokens": n}}
     * </pre>
     * onContent (optional) streams the content. A request with tools, images, a JSON schema, a penalty other than 0, a
     * {@code logit_bias} or {@code logprobs: true} is refused.
     */
    public String chatJson(String requestJson, Consumer<String> onContent) {
        return thread.run(c -> chatJsonOn(c, requestJson, onContent));
    }

    public CompletableFuture<String> chatJsonAsync(String requestJson) {
        return thread.submit(c -> chatJsonOn(c, requestJson, null));
    }

    public CompletableFuture<String> chatJsonAsync(String requestJson, Flow.Subscriber<? super String> content) {
        return thread.submit((Call c, Consumer<String> sink) -> chatJsonOn(c, requestJson, sink), content);
    }

    String chatJsonOn(Call call, String requestJson, Consumer<String> onContent) {
        requireMode(Mode.CHAT, "chat");
        if (remote != null)
            return JitLlmService.decodeString(remote(call, "chatJson", JitLlmService.chatJsonArgs(requestJson, onContent != null), onContent));
        ChatJson.Request request = ChatJson.parse(requestJson);
        // a request that asks for marked pieces gets its content marked where it would read as one, as llama.cpp's (#687)
        Consumer<String> pieces = JsonChat.contentOnly(org.fornax4j.Json.parse(requestJson), onContent);
        ChatJson.Content content = pieces == null ? null : new ChatJson.Content(pieces, null, opensInside);
        ChatJson.Reply reply = local.chat(call, request, content);
        if (content != null) content.finish();
        return ChatJson.response(reply);
    }

    // ---- embeddings ----

    /** One embedding per text, L2-normalised. */
    public float[][] embed(List<String> texts) { return embeddings(texts).vectors(); }

    public float[] embed(String text) { return embed(List.of(text))[0]; }

    /**
     * {@link #embed(List)}, with the tokens the model ran for the texts (each text's, and the end-of-text token jitllm
     * appends), as {@code LlamaModel.embeddings} counts them for an OpenAI usage report.
     */
    public Embeddings embeddings(List<String> texts) {
        return thread.run(c -> embedOn(c, texts));
    }

    public CompletableFuture<float[][]> embedAsync(List<String> texts) {
        return thread.submit(c -> embedOn(c, texts).vectors());
    }

    Embeddings embedOn(Call call, List<String> texts) {
        requireMode(Mode.EMBED, "embed");
        if (remote != null) return JitLlmService.decodeEmbeddings(remote.invoke("embed", JitLlmService.embedArgs(texts), call, null));
        return local.embed(texts);
    }

    @Override public void close() { thread.close(); }

    // ---- plumbing ----

    private byte[] remote(Call call, String method, byte[] args, Consumer<String> onPiece) {
        return remote.invoke(method, args, call, onPiece == null ? null : b -> onPiece.accept(JitLlmService.decodeString(b)));
    }

    private void requireMode(Mode m, String what) {
        if (mode != m) throw new IllegalStateException(what + " needs a model loaded in " + m + " mode; this one is " + mode);
    }

    /**
     * Whether jitllm can run on the GPU in this JVM: it was started with TornadoVM's modules, the Vector API,
     * {@code -Duse.tornadovm=true} (without which jitllm runs on the CPU) and a bytecode buffer big enough for prompt
     * ingestion, and fornax.isolation doesn't ask for a worker. A worker itself always runs its models in-process.
     */
    static boolean inProcessPossible() {
        return Isolation.configured() == Isolation.IN_PROCESS && tornadoJvm();
    }

    /** The interpreter bytecode buffer jitllm's prompt ingestion needs: TornadoVM's default is smaller. */
    static final int MAX_BYTECODE = 65536;

    private static boolean tornadoJvm() {
        return ModuleLayer.boot().findModule("tornado.runtime").isPresent()
                && ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent()
                && Boolean.getBoolean("use.tornadovm")
                && Integer.getInteger("tornado.tvm.maxbytecodesize", 0) >= MAX_BYTECODE;
    }

    private static Worker workerFor(String ggufPath) { return workerFor(ggufPath, Worker.Options.DEFAULT); }

    private static Worker workerFor(String ggufPath, Worker.Options options) {
        return new Worker(fileName(ggufPath), options.withJvmArgs(TornadoJvm.workerArgs().toArray(String[]::new)));
    }

    private static String fileName(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf(java.io.File.separatorChar)) + 1);
    }

    /** A file as given, or the GGUF a reference or catalogue alias names, downloaded the first time. */
    private static String locate(String gguf) {
        Optional<Map<String, Path>> fetched = ModelReferences.locate(gguf, ENGINE);
        return fetched.map(files -> files.get("gguf").toString()).orElse(gguf);
    }

    private static final ModelReferences.Engine ENGINE = new ModelReferences.Engine("JitLlmModel", "language models",
            Set.of(ModelSet.Kind.CHAT), Set.of("gguf"), "a GGUF language model");
}
