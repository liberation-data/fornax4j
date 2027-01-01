package org.fornax4j.server;

import org.fornax4j.Audio;
import org.fornax4j.ContextFullException;
import org.fornax4j.Downloads;
import org.fornax4j.EngineFailure;
import org.fornax4j.Gate;
import org.fornax4j.GateRefusedException;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.MemoryReader;
import org.fornax4j.ModelFailedException;
import org.fornax4j.ModelPool;
import org.fornax4j.ModelRefusedException;
import org.fornax4j.NotLoadedException;
import org.fornax4j.Resolved;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.ContextLengthException;
import org.fornax4j.api.ContextMismatchException;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.Progress;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.acestep.AceStepProvider;
import org.fornax4j.demucs.DemucsProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.demucs.internal.Separations;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.TextEncoders;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.WarmListener;
import org.fornax4j.internal.Stopper;
import org.fornax4j.jitllm.JitLlmProvider;
import org.fornax4j.llama.Devices;
import org.fornax4j.llama.LlamaProvider;
import org.fornax4j.llama.SpeechRecognitionProvider;
import org.fornax4j.onnx.OnnxProvider;
import org.fornax4j.onnx.internal.ObjectDetections;
import org.fornax4j.onnx.vision.Rgb;
import org.fornax4j.sd.DiffusionProvider;
import org.fornax4j.sd.ImageGeneration;
import org.fornax4j.sd.Mp4;
import org.fornax4j.sd.PromptUpsampler;
import org.fornax4j.sd.VideoGeneration;
import org.fornax4j.sd.VideoProvider;
import org.fornax4j.sd.internal.ImageEdits;
import org.fornax4j.tts.TtsProvider;
import org.fornax4j.whisper.Transcript;
import org.fornax4j.whisper.WhisperProvider;
import org.fornax4j.whisper.internal.Transcripts;
import org.fornax4j.yue2.Yue2Provider;

import java.awt.image.BufferedImage;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The server's engines, on the in-process providers a Java caller gets through fornax-api ({@code Fornax.open()}), so
 * each capability has one implementation: chat and embeddings run on fornax-llama's provider (or fornax-jitllm's, when
 * jitllm is the language engine), reranking and deciding on fornax-llama's (jitllm does neither), images and their
 * edits, speech, transcription and stem separation on fornax-sd's, fornax-tts's, fornax-whisper's and fornax-demucs'
 * (and Qwen3-ASR's transcription on fornax-llama's), songs on fornax-acestep's and fornax-yue2's (each its own engine's
 * sets), video on fornax-sd's {@link VideoProvider}, and detection on fornax-onnx's, all made here over one
 * {@link LocalRuntime} with the server's settings. Nothing is loaded here: the providers load
 * their own models. What stays is the server's: each request's model looked up first (a name that names nothing is a
 * 404 before anything is downloaded), what the providers throw as HTTP errors, and the listing.
 *
 * <p>A model named by a request is found with the runtime's {@link LocalModels} (downloaded the first time, when
 * downloads are allowed; otherwise it must be one the server was started with, or a catalogue model already
 * downloaded), and kept loaded in its {@link ModelPool}, one for every model of every kind, which unloads the least
 * recently used to stay within its budget, and idle ones after its timeout. A model has one request at a time; others
 * wait for it. With {@code parallel} above 1, a llama.cpp language model is loaded with that many slots and has that
 * many requests at once, its KV cache counted in its size (fornax-llama's provider does both). What LocalModels and the
 * providers refuse becomes an HTTP error here, in one place ({@link #apiError}, {@link #provided}, {@link #engineError}).
 *
 * <p>A name is a catalogue alias ({@code qwen3-4b}, {@code flux2-klein}, {@code kokoro}, {@code whisper-base.en}), an
 * {@code org/name[:TAG]} reference to one GGUF (or whisper.cpp) file, or a path to one. Embeddings take
 * the embedding models known by name ({@link LocalRuntime#EMBEDDINGS}: {@link #EMBEDDING}, {@code bge-m3}), or a
 * reference or path to an embedding GGUF; reranking, the rerankers known by name ({@link LocalRuntime#RERANKERS}:
 * {@code qwen3-reranker-0.6b}), or a reference or path to a reranker GGUF, and stem separation, one to a stems.cpp
 * GGUF, each of which is for nothing else.
 */
final class ProviderEngines implements Engines {
    /** The embedding model a request that names none gets. */
    static final String EMBEDDING = "qwen3-embedding-0.6b";
    /**
     * The reranker a request that names none gets, as {@link #EMBEDDING} is for embeddings: known by name
     * ({@link LocalRuntime#RERANKERS}), so, like it, served only once downloaded or where downloads are allowed.
     */
    static final String RERANK = "qwen3-reranker-0.6b";

    /**
     * The providers the server runs transcription, images, speech, stem separation, songs, video and detection on, made from their factories
     * rather than found with {@link java.util.ServiceLoader}: the server depends on these engine modules, and a provider
     * found on the classpath besides would serve a route the server's own code doesn't.
     */
    static final List<LocalProvider.Factory> PROVIDERS = List.of(new WhisperProvider.Factory(),
            new SpeechRecognitionProvider.Factory(), new DiffusionProvider.Factory(), new TtsProvider.Factory(),
            new DemucsProvider.Factory(), new AceStepProvider.Factory(), new Yue2Provider.Factory(),
            new VideoProvider.Factory(), new OnnxProvider.Factory());

    /**
     * The language engine's provider, for chat and embeddings, then {@link #PROVIDERS}: fornax-llama's, or fornax-jitllm's
     * for jitllm, which only the server makes (it has no {@code Fornax.open()} plan yet).
     */
    static List<LocalProvider.Factory> providers(FornaxServer.LanguageEngine languageEngine) {
        LocalProvider.Factory language = languageEngine == FornaxServer.LanguageEngine.JITLLM
                ? new JitLlmProvider.Factory() : new LlamaProvider.Factory();
        return Stream.concat(Stream.of(language), PROVIDERS.stream()).toList();
    }

    private final LocalRuntime runtime;
    /** The providers' shared state, with {@link #runtime} put in it first: closed after them, which closes the runtime. */
    private final SharedState state;
    /** In the order made, closed first ({@link #close}): that stops the calls under way before the pool unloads. */
    private final List<LocalProvider> providers;
    private final LocalProvider imageProvider, speechProvider;
    /** The image provider, which edits images too ({@link ImageEdits}), in the pool it draws them in. */
    private final ImageEdits edits;
    /** The provider of whole transcripts, with times: fornax-whisper's, for its sets and models named by file. */
    private final Transcripts transcripts;
    /**
     * The providers that transcribe, in the order made: a set that transcribes as text alone ({@link LocalModels#textOnly},
     * Qwen3-ASR) goes to the first that opens it, through fornax-api's {@link Transcriber} (fornax-llama's).
     */
    private final List<LocalProvider> transcribers;
    private final Separations separations;
    /** The providers that make songs, each for its own engines' sets ({@link Songs#engines}): ACE-Step's and YuE2's. */
    private final List<Songs> songs;
    /** The provider that makes video, as fornax-api's {@link VideoMaker}; null where none does (a test's providers). */
    private final LocalProvider videoProvider;
    /**
     * The provider that detects objects, through {@link ObjectDetections}: fornax-onnx's; null where none does (a test's
     * providers). Made whether ONNX Runtime's library is here or not: it says which ({@link ObjectDetections#unavailable}).
     */
    private final ObjectDetections detector;
    /** The ffmpeg that writes a clip's mp4, looked for at each check ({@link Mp4#find}), as the provider looks: null for none. */
    private volatile Supplier<String> ffmpeg = () -> Mp4.find(null);
    private final JsonChat chats, embedder;
    /** The provider that reranks, through {@link JsonChat#rerank}; null where none does (jitllm). */
    private final JsonChat reranker;
    /** The provider that decides, through {@link JsonChat#decideJson}; null where none does (jitllm). */
    private final JsonChat decider;
    private final ModelPool pool;
    private final List<String> configured;
    /** How the server's refusals read: its operator serves another model by restarting it with -m or --allow-downloads. */
    static final LocalModels.Wording WORDING = new LocalModels.Wording("this server",
            (name, download) -> "Start it with -m " + name + ", or with --allow-downloads to let requests name any model "
                    + "(downloaded on first use)",
            "GET /v1/models lists what is here");
    /**
     * {@link #WORDING} for a server that loads models only when told to ({@code --load explicit}), where no request
     * downloads or loads one: a catalogue model, an embedding model known by name or a reference is pulled and then
     * loaded or pinned, as one in the cache is served (#747); a path is named at start, or let in by --allow-downloads
     * to be loaded.
     */
    static final LocalModels.Wording EXPLICIT_WORDING = new LocalModels.Wording(WORDING.serves(),
            (name, download) -> ModelReferences.isPath(name)
                    ? "Start it with -m " + name + " (loaded at start), or with --allow-downloads to let one on disk be "
                    + "loaded or pinned: POST /v1/models/{id}/load or /pin"
                    : "Download it first (fornax pull " + download + "), then load or pin it: "
                    + "POST /v1/models/{id}/load or /pin",
            WORDING.whereListed());

    /** How the refusals of a server that loads models as {@code loading} says read. */
    static LocalModels.Wording wording(LocalRuntime.Loading loading) {
        return loading == LocalRuntime.Loading.EXPLICIT ? EXPLICIT_WORDING : WORDING;
    }

    private final LocalModels models;
    private final boolean jitllm;   // language and embedding models run on jitllm, not llama.cpp

    /** Over a runtime made with these settings ({@link FornaxServer.Builder}'s), with the providers of {@link #providers}. */
    ProviderEngines(LocalRuntime.Settings settings, FornaxServer.LanguageEngine languageEngine) {
        this(settings, languageEngine, providers(languageEngine));
    }

    /**
     * Makes the runtime, puts it in a fresh state and makes the providers over it, so they find and keep models as the
     * routes here do; each registers its uses with the runtime, for {@link #warm}.
     *
     * @param languageEngine what the listing says a vision model can do: nothing on jitllm, which doesn't run one
     * @param factories      the providers' factories, among them one for each of chat, embeddings, images, speech,
     *                       transcription and stem separation (chat's and embeddings' a {@link JsonChat},
     *                       transcription's a {@link Transcripts}, stem separation's a {@link Separations}):
     *                       {@link #providers}, or a test's
     * @throws IllegalArgumentException as {@link LocalRuntime.Settings} refuses settings, and for parallel above 1 on
     *                                  jitllm (its provider's refusal; the runtime made is closed again)
     */
    ProviderEngines(LocalRuntime.Settings settings, FornaxServer.LanguageEngine languageEngine,
                    List<LocalProvider.Factory> factories) {
        this(settings, languageEngine, factories, MemoryReader.thisMachine());
    }

    /**
     * {@link #ProviderEngines(LocalRuntime.Settings, FornaxServer.LanguageEngine, List)} on the machine {@code memory}
     * reads ({@link LocalRuntime#LocalRuntime(LocalRuntime.Settings, MemoryReader)}): a test's, so that its explicit
     * loads and pins don't hang on the memory free where it runs.
     */
    ProviderEngines(LocalRuntime.Settings settings, FornaxServer.LanguageEngine languageEngine,
                    List<LocalProvider.Factory> factories, MemoryReader memory) {
        this.jitllm = languageEngine == FornaxServer.LanguageEngine.JITLLM;
        this.configured = settings.models();
        this.runtime = new LocalRuntime(settings, memory);
        this.pool = runtime.pool();
        runtime.loadable(this::runnable);   // a load, pin or estimate of a model no route here runs: refused in its words
        this.models = runtime.models();
        this.state = new SharedState();
        List<LocalProvider> made = new ArrayList<>();
        try {
            state.put(LocalRuntime.class, runtime);
            for (LocalProvider.Factory f : factories) made.add(f.create(FornaxConfig.local(), state));
            this.providers = List.copyOf(made);
            this.chats = jsonChat(Capability.CHAT);
            this.embedder = jsonChat(Capability.EMBEDDING);
            this.reranker = providers.stream().anyMatch(p -> p.capabilities().contains(Capability.RERANK))
                    ? jsonChat(Capability.RERANK) : null;
            this.decider = providers.stream().anyMatch(p -> p.capabilities().contains(Capability.DECIDE))
                    ? jsonChat(Capability.DECIDE) : null;
            this.imageProvider = provider(Capability.IMAGE);
            this.speechProvider = provider(Capability.SPEECH);
            this.transcribers = providers.stream().filter(p -> p.capabilities().contains(Capability.TRANSCRIPTION)).toList();
            this.transcripts = transcribers.stream().filter(p -> p instanceof Transcripts).map(p -> (Transcripts) p)
                    .findFirst().orElseThrow(() -> new IllegalStateException(
                            "no transcription provider gives whole transcripts (Transcripts)"));
            if (!(provider(Capability.STEMS) instanceof Separations s))
                throw new IllegalStateException("the stem separation provider gives no stems (Separations)");
            this.separations = s;
            this.songs = providers.stream().filter(p -> p.capabilities().contains(Capability.SONG))
                    .map(p -> p instanceof Songs g ? g : null).toList();
            if (songs.contains(null)) throw new IllegalStateException("a song provider gives no songs (Songs)");
            if (!(imageProvider instanceof ImageEdits e))
                throw new IllegalStateException("the image provider edits no images (ImageEdits)");
            this.edits = e;
            this.videoProvider = providers.stream().filter(p -> p.capabilities().contains(Capability.VIDEO)).findFirst()
                    .orElse(null);
            LocalProvider detecting = providers.stream().filter(p -> p.capabilities().contains(Capability.DETECTION))
                    .findFirst().orElse(null);
            if (detecting != null && !(detecting instanceof ObjectDetections))
                throw new IllegalStateException("the detection provider gives no detections (ObjectDetections)");
            this.detector = (ObjectDetections) detecting;
        } catch (RuntimeException e) {   // nobody else could close what was made: the runtime's pool has a reaper thread
            RuntimeException c = state.closeAfter(made);
            if (c != null) e.addSuppressed(c);
            throw e;
        }
    }

    /** The first provider made for this capability. */
    private LocalProvider provider(Capability c) {
        return providers.stream().filter(p -> p.capabilities().contains(c)).findFirst()
                .orElseThrow(() -> new IllegalStateException("no provider here runs " + c));
    }

    /** The first provider made for this use, which must run it as the server's routes do: through {@link JsonChat}. */
    private JsonChat jsonChat(Capability use) {
        if (!(provider(use) instanceof JsonChat c))
            throw new IllegalStateException("the " + use.name().toLowerCase(Locale.ROOT) + " provider has no JSON chat (JsonChat)");
        return c;
    }

    /** The runtime its providers share: one pool, one budget, one {@link LocalModels}. */
    LocalRuntime runtime() { return runtime; }

    /** The gate the server set on its runtime ({@link #gate}); null for none. */
    private volatile Gate gate;
    /**
     * What decides on many models at once for the call bound ({@link Access#decideAll}), with the gate; null for
     * none.
     */
    private volatile BiConsumer<List<Resolved>, Gate.Kind> decidesAll;
    /**
     * The models a listing on this thread is gathering to ask {@code info} of all at once, before it lists
     * ({@link #models}); null while none is.
     */
    private final ThreadLocal<List<Resolved>> gathering = new ThreadLocal<>();
    /** What the gate throws, while a listing gathers, for a model's {@code info}: asked later, so read nothing now. */
    private static final RuntimeException GATHERED = new RuntimeException("gathered, to be decided on with the rest",
            null, false, false) {};

    /**
     * Sets the runtime's gate ({@link LocalRuntime#gate(Gate)}), and keeps it, to decide on a call the server takes
     * now and runs later ({@link #checkVideo}) as it is taken. The runtime's refusal of the server's error carries its
     * status and code ({@link #refusal}), so that an in-process caller seeing fornax-api alone (a plugin) can tell a
     * refusal from a gate that couldn't decide; the error stays its cause, which the server's answers are made from.
     * With {@code decidesAll}, many models are decided on at once for the call bound, as a listing does
     * ({@link #models}); null for none, when each is decided on as the gate is asked about it.
     */
    void gate(Gate gate, BiConsumer<List<Resolved>, Gate.Kind> decidesAll) {
        runtime.gate((model, kind) -> {
            List<Resolved> gathered = gathering.get();
            if (gathered != null && kind == Gate.Kind.INFO) {
                gathered.add(model);
                throw new GateRefusedException(model, kind, GATHERED);
            }
            try { gate.check(model, kind); }
            catch (ApiError a) { throw refusal(model, kind, a); }
        });
        this.decidesAll = decidesAll;
        this.gate = gate;
    }

    /** {@code a}, the server's gate's error, as the runtime's refusal it is: a 403's or a 503's status, and its code. */
    static GateRefusedException refusal(Resolved model, Gate.Kind kind, ApiError a) {
        return new GateRefusedException(model, kind, a, a.status, a.code != null ? a.code : a.type);
    }

    @Override public List<LocalProvider> providers() { return providers; }

    /**
     * Loads (downloading first if need be) each model the server was started with, for what {@link LocalModels#use}
     * says it is: {@link LocalRuntime#warm}, through the provider for that use, which logs each "loaded ... in ...s". A
     * chat, embedding or reranking model this server's language engine can't run (a vision model on jitllm, a BERT model
     * whose file is here, or a reranker on jitllm), a detector where ONNX Runtime can't run ({@link #checkDetection}),
     * and a catalogue set of a kind no route here runs ({@link #requireRoute}), fails first, before anything is
     * downloaded. What the lookup refuses fails as the HTTP
     * error a request would get ({@link #apiError}), which {@link FornaxServer#start} reports by its message.
     */
    void warm() { warm(WarmListener.NONE); }

    /** {@link #warm()}, telling {@code listener} which model loads next ({@link FornaxServer.Preloading}). */
    void warm(WarmListener listener) {
        for (String name : configured) {
            requireRoute(name);   // refused as a load is, not as a use no engine module here runs
            Capability use = models.use(name);
            if (use == Capability.CHAT) checkChat(name, false, false);
            else if (use == Capability.EMBEDDING) checkEmbedding(find(name, use, false));
            else if (use == Capability.RERANK) checkReranker(find(name, use, false).id());
            else if (use == Capability.DETECTION) checkDetection();   // a server started with a detector it can't run
        }
        try { runtime.warm(listener); }
        catch (IllegalArgumentException | UncheckedIOException e) { throw apiError(e); }
    }

    /**
     * {@code --warm-up} (#1001): after {@link #warm} has loaded them, runs one small request on each model the server was
     * started with, then on each of {@code pinned} (the saved pins pinned again at this start) not among them, through
     * the methods its routes call, so that the first client's request doesn't pay the engine's
     * first-run costs (the GPU's pipelines built, its first buffers allocated), which a load alone doesn't: the native
     * wrappers switch llama.cpp's own warm-up off. Each kind gets the smallest request of its own
     * ({@link WarmUp#run}); songs, video, image edits, stems and detectors get none, logged as such, as the smallest
     * of theirs is no small request; nor does one the start has unloaded again to make room for a later one, which a
     * warm-up would load again, unloading another. Each is logged with its time.
     *
     * @throws IllegalStateException naming the model, for a warm-up that fails: a model that can't answer this
     *                               can't answer a client either, so the start fails
     */
    void warmUp(List<String> pinned, Consumer<String> log) {
        Set<String> done = new java.util.HashSet<>();
        List<String> names = new ArrayList<>(configured);
        names.addAll(pinned);
        for (String name : names) {
            String id = canonical(name);
            if (!done.add(id)) continue;
            Capability use = models.use(name);
            ModelPool.Entry entry = pooled().get(runtime.poolKey(LocalModels.key(use, id)));   // one sharing another's load
            if (entry == null || !entry.loaded()) {   // run, it would load again, unloading another (under explicit, refused)
                log.accept("no warm-up for " + id + " (not loaded: the start unloaded it to make room for another)");
                continue;
            }
            boolean draws = use == Capability.IMAGE && serves(name, Capability.IMAGE);
            long t0 = System.nanoTime();
            boolean ran;
            try { ran = WarmUp.run(this, id, use, draws); }
            catch (RuntimeException e) {
                throw new IllegalStateException("warming up " + id + " failed: " + (e.getMessage() == null ? e : e.getMessage()), e);
            }
            log.accept(ran ? String.format(Locale.ROOT, "warmed up %s in %.1fs", id, (System.nanoTime() - t0) / 1e9)
                    : "no warm-up for " + id + " (" + WarmUp.none(use) + ")");
        }
    }

    /** What a model is for: {@link LocalModels#use(String)}. */
    Capability use(String name) { return models.use(name); }

    // ---- chat ----

    @Override public void checkChat(String model, boolean images, boolean tools) {
        check(find(model, Capability.CHAT, false), images, tools, null);
    }

    /**
     * The language engine's refusal: a model it doesn't run a 400 on {@code model}, images it can't take on
     * {@code messages}, and tools for a model that can't call them ({@link JsonChat#checkTools}) on {@code tools}, with
     * what it can't take of the request's tools when it is given ({@code requestJson}, else null).
     */
    private void check(Found f, boolean images, boolean tools, String requestJson) {
        try { chats.check(f, images); }
        catch (RuntimeException e) { throw provided(e, "messages"); }
        if (!tools) return;
        try {
            if (requestJson == null) chats.checkTools(f);
            else chats.checkTools(f, requestJson);
        }
        catch (RuntimeException e) { throw provided(e, "tools"); }
    }

    /**
     * The language engine's provider's {@link JsonChat}: on a model with slots, the request has one, and a stop ends
     * only it. The engine's failures come back with their code, which {@link #engineError} reads.
     */
    @Override public String chat(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent,
            Stopper stop, LoadListener loads) {
        Found f = find(model, Capability.CHAT, true);
        check(f, images, tools, requestJson);   // again, now that its GGUF is here: a model downloaded just now has its template to read
        try { return chats.chatJson(f.id(), requestJson, onContent, stop, loads); }
        catch (RuntimeException e) {
            RuntimeException told = provided(e, null);
            throw told instanceof IllegalStateException ise ? engineError(ise) : told;
        }
    }

    /**
     * A failure the request caused (rc 2: the prompt is longer than the context; 6: a bad schema; 7: bad input) as a
     * 400; a prompt too long has OpenAI's {@code context_length_exceeded} code, which clients check to trim a conversation.
     * The codes are read once, by {@link EngineFailure#typed}, as an in-process caller gets them. A model's reply the
     * engine couldn't read (rc 18, {@link EngineFailure#REPLY_UNREADABLE}) is the server's failure, not the client's: a
     * 500 with the code {@code model_reply_unreadable} ({@link ApiError#replyUnreadable}, #1059).
     */
    static RuntimeException engineError(IllegalStateException e) {
        if (EngineFailure.replyUnreadable(e)) return ApiError.replyUnreadable(EngineFailure.withoutCode(e));
        RuntimeException typed = EngineFailure.typed(e);
        if (typed instanceof ContextFullException) return ApiError.contextLengthExceeded(typed.getMessage(), "messages");
        return typed instanceof IllegalArgumentException ? ApiError.badRequest(typed.getMessage(), null) : e;
    }

    // ---- embeddings ----

    /** The language engine's refusal of an embedding model (a BERT model on jitllm): a 400 on {@code model}. */
    private void checkEmbedding(Found f) {
        try { embedder.check(f, false); }
        catch (RuntimeException e) { throw provided(e, "model"); }
    }

    /**
     * The language engine's provider's embeddings. A text it refuses (one longer than the context) is a 400 on
     * {@code input}, with the engine's message without its code; the code goes to the server's log.
     */
    @Override public Embeddings embed(String model, List<String> texts) {
        Found f = find(model, Capability.EMBEDDING, true);
        return pooled("embeddings", refused -> "input", () -> embedder.embed(f.id(), texts));
    }

    /**
     * An embedding's or a reranking's call: a text the engine refused (an {@link IllegalArgumentException} caused by
     * its own exception) is a 400 on the field {@code param} names for the refusal, its code logged as
     * "{what} refused: ..."; any other failure as {@link #provided} tells it.
     */
    private <T> T pooled(String what, Function<RuntimeException, String> param, Supplier<T> call) {
        try { return call.get(); }
        catch (RuntimeException e) {
            if (e instanceof IllegalArgumentException && e.getCause() instanceof IllegalStateException engine)
                runtime.settings().log().accept(what + " refused: " + engine.getMessage());
            throw provided(e, param.apply(e));
        }
    }

    // ---- reranking ----

    /** A reranker where no provider reranks (the language engine is jitllm): a 400 on {@code model}. */
    private void checkReranker(String id) {
        if (reranker == null)
            throw ApiError.badRequest(id + " is a reranker, and this server's language engine doesn't rerank; "
                    + "reranking runs on llama.cpp", "model");
    }

    /**
     * The reranking provider's scores, found and leased as every route's model is ({@link #find}, through the
     * runtime's {@link LocalRuntime#forCall}): a model of another kind is a 400 on {@code model}, one not loaded where
     * models load only when told to a 409. A pair the engine refuses (one longer than the context) is a 400 on
     * {@code documents}, and a query it refuses (too long for the context with the template, whatever the document:
     * fornax-llama checks it before any document) a 400 on {@code query}, each with the engine's message without its
     * code; the code goes to the server's log.
     */
    @Override public JsonChat.Ranking rerank(String model, String query, List<String> documents) {
        if (reranker == null) checkReranker(find(model, Capability.RERANK, false).id());   // before anything is downloaded
        Found f = find(model, Capability.RERANK, true);
        return pooled("rerank", refused -> String.valueOf(refused.getMessage()).startsWith(QUERY_REFUSED) ? "query" : "documents",
                () -> reranker.rerank(f.id(), query, documents));
    }

    /** How fornax-llama's refusal of a rerank's query starts, where one of a pair names its input. */
    static final String QUERY_REFUSED = "query has ";

    // ---- deciding ----

    /**
     * The deciding provider's reply, the model found and leased as a chat's is ({@link #find}): a model of another kind
     * is a 400 on {@code model}, as is any where nothing decides (jitllm) and one the engine can't decide with as it
     * loads it ({@link JsonChat#checkDecide}: slots), and images to a model that takes none a 400 on {@code inputs},
     * each before anything is downloaded. A request the engine refuses is a 400 with its message.
     */
    @Override public String decide(String model, String requestJson, boolean images) {
        Found found = find(model, Capability.CHAT, false);
        if (decider == null)
            throw ApiError.badRequest(found.id() + " can't decide here: this server's language engine doesn't; deciding "
                    + "runs on llama.cpp", "model");
        try { chats.check(found, images); }
        catch (RuntimeException e) { throw provided(e, "inputs"); }
        try { decider.checkDecide(found); }
        catch (IllegalStateException e) { throw ApiError.badRequest(e.getMessage(), "model"); }
        Found f = find(model, Capability.CHAT, true);
        try { return decider.decideJson(f.id(), requestJson); }
        catch (RuntimeException e) {
            RuntimeException told = provided(e, null);
            if (told == e && e instanceof IllegalArgumentException) throw ApiError.badRequest(e.getMessage(), null);
            throw told;
        }
    }

    // ---- images ----

    /**
     * fornax-sd's {@link ImageMaker}, with the job's seed (the route picks one when the request names none). A set that
     * edits an image is refused first, as the maker would refuse it without saying what to use instead; a prompt that
     * names a file is refused by the maker before the set loads, a 400 on {@code prompt}. A text encoder the job names
     * is checked here first ({@link #textEncoder}, {@link #withTextEncoder}), so its refusals are on
     * {@code text_encoder}; the maker loads the set with it. So is the prompt upsampler a job asks for
     * ({@link #checkUpsampler}), its refusals on {@code upsample}; the maker loads it once the set is here, asks it,
     * and frees it before the set loads, and each image carries its caption ({@link Image#revisedPrompt}).
     */
    @Override public List<Image> images(String model, ImageJob job, Consumer<Progress> progress, Stopper stop) {
        Path encoder = null;
        if (job.textEncoder() != null || job.upsample()) {   // the set's name first, then the rest: nothing downloads
            Found named = checkImage(find(model, Capability.IMAGE, false));
            if (job.upsample()) checkUpsampler(named);
            if (job.textEncoder() != null) encoder = textEncoder(job.textEncoder());
        }
        Found f = checkImage(find(model, Capability.IMAGE, true));
        if (encoder != null) withTextEncoder(f, encoder);
        var request = new ImageRequest(job.prompt(), job.width(), job.height(), job.n(), job.steps(), job.cfg(), job.seed(),
                encoder == null ? null : encoder.toString(), job.upsample());
        // stopped as its set was found: not drawn for a client that has gone (a stop before stop.during isn't heard)
        if (stop.requested()) throw new CancellationException("stopped before the drawing began");
        CompletableFuture<List<Image>> run;
        try { run = opened(imageProvider, f.id(), ImageMaker.class).generateAsync(request, progress); }
        catch (RuntimeException e) { throw upsampled(e); }
        return drawn(run, stop);
    }

    /** The images {@code run} draws, waited for as {@link #awaited} waits, its failures as {@link #upsampled} has them. */
    private static List<Image> drawn(CompletableFuture<List<Image>> run, Stopper stop) {
        return awaited(run, stop, "the images were drawn", ProviderEngines::upsampled);
    }

    /**
     * What {@code run} gives, a draw's or a clip's, waited for with {@code stop} attached: a stop cancels it, which stops
     * the engine at its next step, and the wait ends in a CancellationException, as an interrupt's does ({@code what}
     * is what was under way). What it fails with is thrown as {@code failed} has it, as a call on this thread would
     * throw it.
     */
    private static <T> T awaited(CompletableFuture<T> run, Stopper stop, String what,
                                 java.util.function.UnaryOperator<RuntimeException> failed) {
        return stop.during(() -> run.cancel(true), () -> {
            try { return run.get(); }
            catch (InterruptedException x) {
                Thread.currentThread().interrupt();
                run.cancel(true);
                throw new CancellationException("interrupted while " + what);
            } catch (ExecutionException x) {
                if (x.getCause() instanceof RuntimeException r) throw failed.apply(r);
                if (x.getCause() instanceof Error err) throw err;
                throw new IllegalStateException(x.getCause());
            }
        });
    }

    /**
     * The prompt upsampler of the set a request names, which it asks for ({@code upsample}), on disk already
     * ({@link PromptUpsampler#files}): a set without one is a 400 on {@code upsample} naming the sets that have one,
     * and one whose upsampler isn't all downloaded a 404 there, saying how to pull it; nothing is downloaded for it,
     * whether or not this server downloads models, as it can be larger than the image set.
     */
    private void checkUpsampler(Found f) {
        try { PromptUpsampler.files(f.set() != null ? f.set().id() : f.id(), runtime.settings().hub()); }
        catch (UnknownModelException e) {
            throw ApiError.noSuchModel(e.getMessage() + ", or leave upsample out: a request never downloads it", "upsample");
        }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), "upsample"); }
    }

    /**
     * What an image call threw, as {@link #provided} gives it for {@code prompt}; but an upsampler's caption too long to
     * draw ({@link PromptUpsampler.TooLongException}) is {@link ApiError#upsampledTooLong}: the model's answer, not the
     * request, was at fault.
     */
    private static RuntimeException upsampled(RuntimeException e) {
        if (e instanceof PromptUpsampler.TooLongException tooLong) return ApiError.upsampledTooLong(tooLong.getMessage());
        return provided(e, "prompt");
    }

    /**
     * The text encoder an image request names ({@code text_encoder}), on disk already
     * ({@link ImageGeneration#cachedTextEncoder}): one that isn't is a 404 on {@code text_encoder}, and nothing is
     * downloaded for it, whether or not this server downloads models, and however it loads them; a catalogue model of
     * another kind named for it is a 400 there. Anything but a reference or an alias (a path) is a 400 too, whether or
     * not a file is there, the disk never looked at for it: a client names a model in this server's cache, never a file
     * on its disk, so that a request can't learn which files the server's machine has (fornax-api's in-process
     * {@code ImageRequest} takes a path: its caller is the machine's own). The file found is what the provider is
     * given, by its path, so that it loads the file checked here.
     */
    private Path textEncoder(String name) {
        if (!TextEncoders.namesCachedModel(name))
            throw ApiError.badRequest("text_encoder names a model in this server's cache, by org/name:TAG or a chat model's "
                    + "alias, not a path: " + name, "text_encoder");
        try { return ImageGeneration.cachedTextEncoder(name, runtime.settings().hub()); }
        catch (UnknownModelException e) { throw ApiError.noSuchModel(e.getMessage(), "text_encoder"); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), "text_encoder"); }
    }

    /**
     * The set found, with its files, checked against the text encoder its request names
     * ({@link ImageGeneration#withTextEncoder}), from the headers alone, before anything loads: a file that is no text
     * encoder Fornax4j can read, or one of another shape than the set's own, is a 400 on {@code text_encoder} in the
     * words {@code fornax image --text-encoder} refuses it with.
     */
    private void withTextEncoder(Found f, Path encoder) {
        checkField("text_encoder", () -> ImageGeneration.withTextEncoder(runtime, f, encoder));
    }

    /**
     * The image model, unless it is a set that needs an image to edit, which {@code /v1/images/edits} takes: a 400 on
     * {@code model} that names the sets that draw from a prompt.
     */
    private static Found checkImage(Found f) {
        if (f.set() != null && ModelCatalog.needsRefImage(f.set()))
            throw ApiError.badRequest(f.set().id() + " edits an image, which /v1/images/generations doesn't take (POST "
                    + "/v1/images/edits does); use " + String.join(", ", ModelCatalog.of(Kind.IMAGE).stream()
                    .filter(m -> !ModelCatalog.needsRefImage(m)).map(ModelSet::id).toList()), "model");
        return f;
    }

    // ---- image edits ----

    /**
     * fornax-sd's provider, through {@link ImageEdits}: the set found and leased under {@link Capability#IMAGE} as a
     * draw's is ({@link #find}), so one loaded set draws and edits alike, and a model not loaded where models load only
     * when told to is a 409. A prompt too long ({@link Requests#imagePrompt}) is a 400 on {@code prompt} before any
     * model is looked up; the rest is refused before anything is downloaded or loaded ({@link #checkEdit}); the images
     * are decoded only then, but before the set is downloaded, so a file that doesn't decode fetches nothing; and a
     * request the provider refuses is a 400 on {@code prompt}, as a draw's is. A text encoder the job names is looked
     * up on disk before the set is fetched, and checked against the set's own once it is, as a draw's is
     * ({@link #images}); a prompt upsampler it asks for is looked up on disk in {@link #checkEdit}, and asked with the
     * images as its references.
     */
    @Override public List<Image> edit(String model, EditJob job, Consumer<Progress> progress, Stopper stop) {
        checkEdit(model, job);
        List<BufferedImage> images = new ArrayList<>();
        for (ImageFile i : job.images()) images.add(i.decode());   // before the set is fetched: a 400 needs no download
        Path encoder = job.image().textEncoder() == null ? null : textEncoder(job.image().textEncoder());
        Found f = find(model, Capability.IMAGE, true);
        if (encoder != null) withTextEncoder(f, encoder);
        ImageJob j = job.image();
        var request = new ImageRequest(j.prompt(), j.width(), j.height(), j.n(), j.steps(), j.cfg(), j.seed(),
                encoder == null ? null : encoder.toString(), j.upsample());
        if (stop.requested()) throw new CancellationException("stopped before the edit began");   // as a draw's
        CompletableFuture<List<Image>> run;
        try { run = edits.editAsync(f.id(), request, images, progress); }
        catch (RuntimeException e) { throw upsampled(e); }
        return drawn(run, stop);
    }

    /**
     * The prompt, then the model's name checked as {@link #edit} finds it, but with nothing downloaded; then the job,
     * and the prompt upsampler it asks for ({@link #checkUpsampler}: a 400 on {@code upsample} for a set without one,
     * a 404 there for one not on disk), and the text encoder it names, if any, on disk ({@link #textEncoder}: a 404 on
     * {@code text_encoder} for one that isn't). Its shape is checked once the set is found with its files, in
     * {@link #edit}.
     */
    @Override public void checkEdit(String model, EditJob job) {
        checkField("prompt", () -> Requests.imagePrompt(job.image().prompt()));
        Found f = find(model, Capability.IMAGE, false);
        checkEdit(f, job);
        if (job.image().upsample()) checkUpsampler(f);
        if (job.image().textEncoder() != null) textEncoder(job.image().textEncoder());
    }

    /**
     * A set that edits nothing is a 400 on {@code model}; more images than it takes ({@link ModelCatalog#maxRefImages})
     * on {@code image}; and a mask on {@code mask}, as none of the catalogue's sets takes one: they edit from reference
     * images, as their prompt says, and stable-diffusion.cpp's mask marks what to repaint of an init image, which they
     * don't start from, so it would be dropped unread.
     */
    private static void checkEdit(Found f, EditJob job) {
        if (f.set() == null)
            throw ApiError.badRequest(f.id() + " isn't a catalogue image set: none other edits", "model");
        checkField("model", () -> ImageGeneration.checkEdits(f.set()));
        checkField("image", () -> ImageGeneration.checkRefImages(f.set(), job.images().size()));
        if (job.mask() != null)
            throw ApiError.badRequest(f.set().id() + " takes no mask: it edits the whole image as the prompt says, so say "
                    + "there what to change", "mask");
    }

    // ---- speech ----

    /**
     * fornax-tts's {@link Speaker}: its speech is the engine's audio on the 16-bit grid of the WAV the route sends
     * ({@link org.fornax4j.api.internal.Wav#stereo16}), and a voice the model hasn't is a 400.
     */
    @Override public Speech speak(String model, String text, String voice, float speed) {
        checkField("voice", () -> Requests.voice(voice));   // before anything is looked up, downloaded or loaded
        Found f = find(model, Capability.SPEECH, true);
        try { return opened(speechProvider, f.id(), Speaker.class).speak(text, voice, speed); }
        catch (RuntimeException e) { throw provided(e, "voice"); }
    }

    /** What {@code check} gives, its refusal ({@link Requests}' IllegalArgumentException) a 400 for this field. */
    static <T> T checkedField(String param, java.util.function.Supplier<T> check) {
        try { return check.get(); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), param); }
    }

    /** {@link #checkedField} for a check that gives nothing back. */
    static void checkField(String param, Runnable check) {
        checkedField(param, () -> { check.run(); return null; });
    }

    /**
     * A check whose refusals each begin with the name of the field they refuse, as {@code Requests}' detection checks
     * and the detection provider's do ("threshold must be ..."): a 400 on that field, for a check of several fields.
     */
    static void checkNamedFields(Runnable check) {
        try { check.run(); }
        catch (IllegalArgumentException e) {
            String m = e.getMessage();
            throw ApiError.badRequest(m, m.substring(0, m.indexOf(' ')));
        }
    }

    // ---- transcription ----

    /**
     * Whether the model transcribes as text alone ({@link LocalModels#textOnly}: a Qwen3-ASR set), found as
     * {@link #transcribe} finds it but with nothing downloaded or loaded, its refusals the same.
     */
    @Override public boolean textOnly(String model) {
        Found f = find(model, Capability.TRANSCRIPTION, false);
        return f.set() != null && LocalModels.textOnly(f.set());
    }

    /**
     * fornax-whisper's provider, through {@link Transcripts} for the whole transcript; or, for a set that gives text
     * alone (Qwen3-ASR), the provider that opens it, through fornax-api's {@link Transcriber}, as an in-process caller
     * transcribes with it: the audio mixed down to mono, and a transcript with no segments, nor a language. Either way the
     * model is found and leased as every route's is ({@link #find}), so one not loaded where models load only when told
     * to is a 409; its progress is told as the provider tells it, and the run waited for as a draw's ({@link #awaited}),
     * so a stop cancels it. The engines' own refusals (a language, audio that is no sound) are thrown as they are, for
     * the route to place.
     */
    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt,
                                           Consumer<Progress> progress, Stopper stop) {
        Found f = find(model, Capability.TRANSCRIPTION, true);
        // stopped as its model was found: not transcribed for a client that has gone, as a draw isn't
        if (stop.requested()) throw new CancellationException("stopped before the transcription began");
        String what = "the audio was transcribed";
        try {
            if (f.set() == null || !LocalModels.textOnly(f.set()))
                return awaited(transcripts.transcriptAsync(f.id(), audio, language, prompt, progress), stop, what,
                        e -> e);
            Transcriber t = transcribers.stream().map(p -> p.open(f.id())).filter(java.util.Objects::nonNull).findFirst()
                    .map(Transcriber.class::cast).orElseThrow(() -> new IllegalStateException(
                            f.id() + " runs on " + f.set().engine() + ", which no transcription provider here has"));
            var heard = awaited(t.transcribeAsync(audio.mono(), audio.sampleRate(), language, progress), stop, what,
                    e -> e);
            return new Transcript(heard.text(), heard.language(), List.of());
        }
        catch (RuntimeException e) { throw provided(e, null); }
    }

    // ---- stem separation ----

    /**
     * fornax-demucs' provider, through {@link Separations}: the model found and leased as every route's is
     * ({@link #find}, through the runtime's {@link LocalRuntime#forCall}), so a model of another kind is a 400 on
     * {@code model}, and one not loaded where models load only when told to a 409. Audio the engine refuses is a 400 on
     * {@code file}.
     */
    @Override public Stems separate(String model, Audio audio) {
        Found f = find(model, Capability.STEMS, true);
        try { return separations.stems(f.id(), audio); }
        catch (RuntimeException e) { throw provided(e, "file"); }
    }

    // ---- songs ----

    /**
     * The provider for the set's engine, fornax-acestep's or fornax-yue2's, through {@link Songs}: the model found and
     * leased as every route's is ({@link #find}), so a model of another kind is a 400 on {@code model}, and one not
     * loaded where models load only when told to a 409. A request the engine refuses is a 400; one whose prompt and
     * lyrics its LM's context can't hold ({@link ContextFullException}) has OpenAI's {@code context_length_exceeded}
     * code, as chat's prompt too long has ({@link #songError}).
     */
    @Override public Audio song(String model, Songs.Request request) {
        checkSong(model, request);   // before the find below downloads the set
        Found f = find(model, Capability.SONG, true);
        try { return songProvider(f).song(f.id(), request); }
        catch (RuntimeException e) {
            throw songError(provided(e, null));   // the engine's refusal of the request: no one field's
        }
    }

    /** The model's name checked as {@link #song} finds it, but with nothing downloaded; then its provider's check. */
    @Override public void checkSong(String model, Songs.Request request) {
        Songs provider = songProvider(find(model, Capability.SONG, false));
        try { provider.checkRequest(request); }
        catch (RuntimeException e) { throw songError(provided(e, null)); }
    }

    /** The song provider for the set's engine. */
    private Songs songProvider(Found f) {
        String engine = f.set().engine();
        return songs.stream().filter(g -> g.engines().isEmpty() || g.engines().contains(engine)).findFirst()
                .orElseThrow(() -> new IllegalStateException(f.id() + " runs on " + engine + ", which no provider here has"));
    }

    /**
     * The song engine's refusal of a request as a 400, on no one field: a prompt and lyrics longer than its LM's context
     * ({@link ContextFullException}) with {@code context_length_exceeded} and the provider's message as it is, which
     * names the limit (its LM's context in tokens and what shares it: {@code SongProvider.contextLimit}), so that a
     * client of the server reads what one in-process does; another refusal (an {@link IllegalArgumentException}) plain.
     * Any other failure is the engine's own.
     */
    static RuntimeException songError(RuntimeException e) {
        if (e instanceof ContextFullException full) return ApiError.contextLengthExceeded(full.getMessage(), null);
        return e instanceof IllegalArgumentException ? ApiError.badRequest(e.getMessage(), null) : e;
    }

    /**
     * The provider's model by the id {@link #find} gave it for the provider's use (a catalogue alias as its id, a
     * reference or path as given), so the provider finds the same model, under the same key, in the same
     * {@link LocalModels}.
     */
    private static <T extends Model> T opened(LocalProvider provider, String model, Class<T> as) {
        Model m = provider.open(model);
        if (m == null) throw new IllegalStateException(model + ": the server has no " + as.getSimpleName() + " for it");
        return as.cast(m);
    }

    /**
     * What a provider's call threw, as the HTTP error the server gave when it ran the engines itself: the lookup's
     * refusals as {@link #apiError} gives them (a name of the wrong kind, now a {@link ModelRefusedException}, still a
     * 400 on {@code model}); a model that failed as the engine's own exception, which the provider wraps in fornax-api's
     * with the same message, so that the server's log keeps the detail; and a plain IllegalArgumentException, the
     * request's fault, a 400 on {@code param} (null: as it is, for the route to place). Anything else as it is.
     */
    static RuntimeException provided(RuntimeException e, String param) {
        if (e instanceof UnknownModelException || e instanceof ModelRefusedException || e instanceof UncheckedIOException)
            return apiError(e);
        if (e instanceof org.fornax4j.api.ModelFailedException told
                && told.getCause() instanceof ModelFailedException engine) return engine;
        if (param != null && e instanceof IllegalArgumentException) return ApiError.badRequest(e.getMessage(), param);
        return e;
    }

    // ---- detection ----

    /**
     * Why this server can't detect objects, or null where it can: no provider detects (a test's providers), or
     * fornax-onnx's can't, as ONNX Runtime's library wasn't found or didn't load. The reason, which can name the server's
     * own paths, goes to the server's log once; a client is told what to do ({@link #UNAVAILABLE}).
     */
    private String detectionUnavailable() {
        if (detector == null) return "no engine of this server detects objects";
        String why = detector.unavailable();
        if (why != null && !toldWhy) {
            toldWhy = true;
            runtime.settings().log().accept("detection can't run: " + why);
        }
        return why;
    }

    /** Whether the reason detection can't run has gone to the log: once, whenever it is first asked. */
    private volatile boolean toldWhy;

    /** What a request for a detection is told where ONNX Runtime can't run: a 400, as video without ffmpeg is. */
    static final String UNAVAILABLE = "this server can't detect objects: detection runs on ONNX Runtime, whose library "
            + "wasn't found where the server runs, or didn't load (the server's log says which). Give the server the "
            + "fornax-onnxruntime natives jar for its platform, or name the library with -Dfornax.onnxruntime.lib";

    @Override public boolean detects() { return detectionUnavailable() == null; }

    /**
     * Refuses a detection where none can run: a 400 on {@code model}, {@code onnxruntime_unavailable}, before the model
     * is downloaded or loaded, as a clip without ffmpeg is refused ({@link #checkVideo}).
     */
    private void checkDetection() {
        if (detector == null) throw ApiError.badRequest("no engine of this server detects objects", "model");
        if (detectionUnavailable() != null)
            throw new ApiError(400, "invalid_request_error", UNAVAILABLE, "model", "onnxruntime_unavailable");
    }

    /**
     * fornax-onnx's provider, through {@link ObjectDetections}: the model found with nothing downloaded or loaded, then
     * refused where detection can't run here ({@link #checkDetection}), then found and leased as every route's is
     * ({@link #find}, through the runtime's {@link LocalRuntime#forCall}), so a model of another kind is a 400 on
     * {@code model}, and one not loaded where models load only when told to a 409. What the model can't use of the
     * request is a 400 on its field before that ({@link #checkDetect}). An image whose header reads but which doesn't
     * decode is a 400 on {@code image} ({@link Rgb.Refused}); a label the model's tokenizer can't read as one (a '.' in
     * it), a 400 on {@code labels}. The call's timing is the pool's, as in-process.
     */
    @Override public Detected detect(String model, DetectRequest request) {
        checkDetect(model, request);
        Found f = find(model, Capability.DETECTION, true);
        var timing = new LoadListener.Timing();
        try { return new Detected(f.id(), detector.detect(f.id(), request, timing), timing.get()); }
        catch (RuntimeException e) { throw provided(e, e instanceof Rgb.Refused ? "image" : "labels"); }
    }

    /**
     * {@link #detect}'s refusals that come before the model is downloaded or loaded: the lookup's, {@link #checkDetection},
     * then what the model can't use of the request ({@link ObjectDetections#check}), a 400 on the field it names.
     */
    @Override public void checkDetect(String model, DetectRequest request) {
        Found f = find(model, Capability.DETECTION, false);
        checkDetection();
        checkNamedFields(() -> detector.check(f.id(), request));
    }

    // ---- video ----

    /** Where the ffmpeg is looked for at each check: for tests, which run with a stand-in engine and no ffmpeg, or none. */
    void ffmpeg(Supplier<String> find) { this.ffmpeg = Objects.requireNonNull(find, "find"); }

    @Override public boolean makesVideo() { return videoProvider != null && ffmpeg.get() != null; }

    /**
     * The model found as {@link #video} finds it, with nothing downloaded or loaded ({@link #find}), then the set's recipe
     * ({@link VideoGeneration#check}: the distilled set takes a cfg scale of 1 alone, a 400 on {@code cfg_scale}), then
     * an ffmpeg (a 400, {@code ffmpeg_not_found}), and, where models load only when told to, the set loaded or loading
     * (a 409, {@link ApiError#notLoaded}, with what loading it takes as the listing says it); then the seed, picked where
     * the request named none, and the clip's size by the recipe ({@link VideoGeneration#clipSide}).
     */
    @Override public VideoJob checkVideo(String model, VideoRequest request) {
        Found f = find(model, Capability.VIDEO, false);
        if (f.set() == null)
            throw ApiError.badRequest(f.id() + " isn't a catalogue video set, which alone make video", "model");
        VideoGeneration.Defaults d = VideoGeneration.defaults(f.set());
        double cfg = request.cfgScale() != null ? request.cfgScale() : d.cfg();
        checkField("cfg_scale", () -> VideoGeneration.check(f.set().title(), d.twoStage(), d.cfgFixed(), d.twoStage(), cfg));
        if (videoProvider == null) throw ApiError.badRequest("no engine of this server makes video", "model");
        if (ffmpeg.get() == null)
            throw new ApiError(400, "invalid_request_error", "this server can't make video: a clip's mp4 is written by "
                    + "ffmpeg, and none was found where the server runs. Install ffmpeg there, on the server's PATH",
                    null, "ffmpeg_not_found");
        String key = LocalModels.key(Capability.VIDEO, f.id());
        ModelPool.Entry e = pooled().get(runtime.poolKey(key));
        if (runtime.settings().loading() == LocalRuntime.Loading.EXPLICIT && (e == null || !e.loaded() && !e.loading()))
            throw ApiError.notLoaded(new NotLoadedException(key, runtime.sizes(f.id(), Capability.VIDEO).sizeBytes()));
        // with a gate, decided on as the run it will be, now: a refused clip is no job, rather than one that fails later
        Gate g = gate;
        if (g != null) {
            Resolved resolved;
            try { resolved = runtime.resolveForCall(model, Capability.VIDEO); }
            catch (RuntimeException x) { throw apiError(x); }
            g.check(resolved, Gate.Kind.RUN);
        }
        VideoRequest r = request.withSeed(request.seed() != null ? request.seed() : ImageGeneration.randomSeed());
        return new VideoJob(f.id(), r, VideoGeneration.clipSide(r.width(), d.twoStage()),
                VideoGeneration.clipSide(r.height(), d.twoStage()), d.twoStage() ? 2 : 1);
    }

    /**
     * fornax-sd's {@link VideoMaker}, its async clip waited for here: the set found and leased as every route's model
     * is ({@link #find}), so that one unloaded meanwhile where models load only when told to fails with a 409's
     * {@code model_not_loaded}, and one that doesn't fit with {@code insufficient_memory}. {@code progress} is told first
     * whether the set loads, then what the provider tells. A stop while the set is found stops its download
     * ({@link #found}); after, it cancels the provider's future, which stops the engine
     * between its steps; this then waits for the set to be given back ({@link #givenBack}), so that the next clip doesn't
     * load beside one still finishing its step.
     */
    @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
        if (videoProvider == null) throw new IllegalStateException("no engine of this server makes video");
        Found f = found(job.model(), stop);
        // stopped as its set was found: not loaded for a clip no one waits for. Every early exit added before the set is
        // opened must check stop.requested() as this does: a stop before stop.during isn't heard, and VideoJobs keeps
        // nothing of a job deleted only when its clip ends in a CancellationException with a stop requested.
        if (stop.requested()) throw new CancellationException("stopped before the clip began");
        String key = LocalModels.key(Capability.VIDEO, f.id());
        ModelPool.Entry e = pooled().get(runtime.poolKey(key));
        progress.accept(new VideoProgress(e != null && e.loaded() ? VideoProgress.Phase.GENERATING
                : VideoProgress.Phase.LOADING, 0, 0, 0, 1, job.stages(), 0));
        CompletableFuture<Video> run;
        try { run = opened(videoProvider, f.id(), VideoMaker.class).videoAsync(job.request(), progress); }
        catch (RuntimeException x) { throw provided(x, null); }
        try {
            return awaited(run, stop, "the clip was made", r -> provided(r, null));
        } finally {
            if (run.isCancelled()) givenBack(key);
        }
    }

    /**
     * The clip's set, found as {@link #find} finds it for a call, its download stopped by {@code stop} (#605): the stop
     * interrupts this thread, the clips' maker, which the Hub's pull takes as a cancel, keeping what it has downloaded
     * for the next pull of the set. Without it, a job deleted while its set downloads would hold the line behind it until
     * the download ended. A pull of the same set by another caller isn't stopped: it waits on this one's lock on each
     * file, and takes it over. The interrupt is this stop's alone, so it is cleared before the maker goes on to the next
     * clip.
     */
    private Found found(String model, Stopper stop) {
        try { return stop.during(Thread.currentThread()::interrupt, () -> find(model, Capability.VIDEO, true)); }
        catch (RuntimeException e) {
            if (stop.requested()) throw new CancellationException("stopped while its set was found");   // however it ended
            throw e;
        } finally {
            if (stop.requested()) Thread.interrupted();
        }
    }

    /** How long a clip stopped between steps may take to give its set back: an LTX step at a large size takes minutes. */
    static final Duration GIVEN_BACK = Duration.ofMinutes(10);

    /**
     * Waits until the pool's model by this key is neither in use nor loading (or gone), for at most {@link #GIVEN_BACK}:
     * a call cancelled returns its future at once, while its engine runs on to the end of its step.
     */
    private void givenBack(String key) {
        long until = System.nanoTime() + GIVEN_BACK.toNanos();
        while (System.nanoTime() < until) {
            ModelPool.Entry e = pooled().get(runtime.poolKey(key));
            if (e == null || !e.inUse() && !e.loading()) return;
            try { Thread.sleep(20); }
            catch (InterruptedException x) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---- models ----

    /** ggml's devices, read where {@code fornax.isolation} says engines run ({@link Devices#list}). */
    @Override public List<Devices.Device> devices() { return Devices.list(); }

    /** Its pool's ({@link ModelPool#onChange}): told of every load and unload, a request's, a route's or the reaper's. */
    @Override public void onLoadsChanged(Runnable listener) { pool.onChange(listener); }

    /**
     * The models it was started with, then what is here ({@link LocalModels#here}): those loaded or loading, the
     * catalogue's downloaded models and the embedding models known by name that are downloaded, as fornax-api's
     * in-process providers list theirs, but only those a route here runs ({@link #hasRoute}), so that a model listed is
     * one {@code GET /v1/models/{id}}, a load and a download all take. With a policy that decides on many models at
     * once ({@link #gate(Gate, BiConsumer)}), it is asked once for the {@code info} of all of them, found first as the
     * listing would ask, then listed as decided; with no call bound, which it would decide for, each as the gate is
     * asked about it. The listing's own work then runs twice, once to gather and once to list: what
     * resolving a model and pinning its files read is cached, but the download statuses and the pool are read, and the
     * models here walked, in each pass. A model the first pass missed, or one changed since, is decided on alone as the
     * second reaches it.
     */
    @Override public List<Listed> models() {
        var all = decidesAll;
        if (all != null && gathering.get() == null && Access.current() != null) {
            // the models to ask info of first, each as the listing below reaches the gate for it, and nothing read of
            // them: then decided on all at once, so the listing below finds each decided (Access#decideAll), and a
            // policy is asked once for it, rather than once for each model it lists
            List<Resolved> asked = gathered(this::listing);
            if (!asked.isEmpty()) all.accept(asked, Gate.Kind.INFO);
        }
        return listing();
    }

    /**
     * The models {@code pass} asks the gate the {@code info} of on this thread, gathered rather than decided on,
     * nothing read of them ({@link #models}); those reached where it throws, which the listing then fails or lists as
     * it does. The thread is gathering for no one after, however it ended.
     */
    List<Resolved> gathered(Runnable pass) {
        List<Resolved> asked = new ArrayList<>();
        gathering.set(asked);
        try { pass.run(); }
        catch (RuntimeException e) { /* the listing after fails as it does, or lists what this didn't reach */ }
        finally { gathering.remove(); }
        return List.copyOf(asked);
    }

    /** {@link #models}, each model decided on as the gate is asked about it. */
    private List<Listed> listing() {
        // the downloads before what is here: a download marks its model served before it stops being under way, so
        // read in the other order a model that finishes between the two reads would be in neither, and a client
        // following it (GET /v1/models/{id}) would take the 404 for a cancel
        List<Downloads.Status> downloads = runtime.downloads().statuses();
        Map<String, Listed> out = new LinkedHashMap<>();
        Map<String, ModelPool.Entry> pooled = pooled();
        for (String name : configured) {
            Capability use = models.use(name);
            if (models.noUseOf(name).isPresent()) continue;   // no use to list it for, as LocalModels.here has it
            String id = models.canonical(name, use);
            if (!out.containsKey(id)) listedUnlessRefused(out, id, use, pooled);
        }
        for (LocalModels.Here h : models.here(LocalModels.USES))
            if (hasRoute(h.id()) && !out.containsKey(h.id())) listedUnlessRefused(out, h.id(), h.use(), pooled);
        // the downloads asked for: under way (a model not on disk yet is listed as downloading), or the last that failed,
        // while its model isn't on disk: once it is, by another download or another route, the failure no longer says
        // anything about it (#489)
        for (Downloads.Status d : downloads) {
            if (!hasRoute(d.id())) continue;   // by the one rule, as what is here is
            if (d.failed() && models.downloaded(d.id(), models.use(d.id()))) continue;
            Listed l = out.get(d.id());
            if (l == null && (l = listedUnlessRefused(out, d.id(), models.use(d.id()), pooled)) == null) continue;
            out.put(d.id(), l.with(state(d, l.state())));
        }
        return List.copyOf(out.values());
    }

    /**
     * The model listed into {@code out}, and given; or, where the runtime's gate refuses to have its files read for
     * the caller (INFO), left out of the listing and null: a caller's listing has only the models it may know of, and
     * one refused doesn't fail the rest. Asked for by id ({@code GET /v1/models/{id}}), it is a 404, as one not here. A
     * gate that fails to decide (a 503) fails the listing, as it fails any request.
     */
    private Listed listedUnlessRefused(Map<String, Listed> out, String id, Capability use, Map<String, ModelPool.Entry> pooled) {
        try {
            Listed l = listed(id, use, pooled);
            out.put(id, l);
            return l;
        } catch (GateRefusedException e) {
            if (e.getCause() instanceof ApiError a && a.status != 403) throw a;   // not decided: no refusal to leave out
            return null;
        }
    }

    /**
     * Sets what gives, for each load's report, what tells whether it may name a model the load unloaded, by its pool
     * key ({@link LocalRuntime#reportsUnloaded}).
     */
    void reportsUnloaded(java.util.function.Supplier<? extends java.util.function.Predicate<String>> perReport) {
        runtime.reportsUnloaded(perReport);
    }

    /**
     * Whether the caller of the call bound on this thread may know of the model the pool holds under this pool key
     * ({@link LocalModels#key}: its use, a colon, its id), as {@link #models} decides it to list the model: INFO decided
     * on it through the runtime's gate ({@link LocalRuntime#mayInform}) and recorded as any other decision, on the
     * model as it was decided on when loaded, so that a model whose files are gone since is decided on still: the same
     * action a listing asks of the policy, so one already decided on in the call is answered from what the call kept
     * ({@link Access#check}). A variant ({@link LocalModels#VARIANT}) is decided on as its set, by which a body names
     * it. True only for the gate's yes: false where it refuses it, or where no model is kept for the key (a key the
     * pool doesn't hold); a failure to decide (a 503) is thrown, for {@link Access#knowing} to decide on no more. True
     * with no gate.
     */
    boolean mayKnow(String poolKey) {
        try {
            return runtime.mayInform(poolKey);
        } catch (GateRefusedException e) {
            if (e.getCause() instanceof ApiError a && a.status != 403) throw a;   // not decided: no refusal
            return false;
        }
    }

    /** A model's state with its download's: downloading, unless loaded or loading; or saying why its last one failed. */
    private static State state(Downloads.Status d, State pooled) {
        if (d.failed()) {
            ApiError why = ApiError.download(d.cause());
            return pooled.failed(new Failure(why.code, why.getMessage()));
        }
        if (pooled.status() != Status.NOT_LOADED) return pooled;
        return State.downloading(d.progress(), d.downloadedBytes(), d.totalBytes());
    }

    // ---- download ----

    /**
     * Through the runtime ({@link LocalRuntime#download}), by {@code fornax pull}'s rules, but only a model a route
     * here serves: a catalogue set of a kind no endpoint takes ({@link #requireRoute}), or a reranker by reference or by its
     * catalogue name (named as {@link #rerank} refuses one) where nothing reranks, is a 400 before anything is downloaded. What the
     * lookup refuses is a 404 or a 400 ({@link #apiError}); the Hub's and the disk's refusals as
     * {@link ApiError#download} says.
     */
    @Override public Download download(String model) {
        requireFillable(model);
        Downloads.Download d;
        try { d = runtime.download(model); }
        catch (IllegalArgumentException e) { throw apiError(e); }
        catch (java.io.IOException e) { throw ApiError.download(e); }
        catch (UncheckedIOException e) { throw ApiError.download(e.getCause()); }   // the Hub, resolving it for the gate
        String id = d != null ? d.set().id() : runtime.downloadId(model);
        Listed l = listedNow(id);
        if (l == null) {   // not listed yet: a reference downloaded meanwhile, before the runtime marked it requested
            Capability use = models.use(id);
            l = listed(id, use, pooled());
        }
        return new Download(l, d != null);
    }

    /**
     * Refuses a model no route here serves, before anything fills the cache with it, a download's or an import's: a
     * catalogue set of a kind no endpoint takes ({@link #requireRoute}), or a reranker by reference or by its catalogue
     * name where nothing reranks ({@link #checkReranker}), a 400 on {@code model}.
     */
    private void requireFillable(String model) {
        requireRoute(model);
        if (reranker == null && models.use(model.strip()) == Capability.RERANK
                && (ModelRef.tryParse(model.strip()).isPresent() || ModelCatalog.byName(model.strip()).isPresent()))
            checkReranker(ModelCatalog.byName(model.strip()).map(ModelSet::id).orElse(model.strip()));
    }

    /**
     * A path is a 400, as its download is: nothing downloads to one, and its file isn't read to answer. So is a catalogue
     * set of a kind no route here runs ({@link #requireRoute}), as its download is: none of it was started here, and
     * answering with it would list a model {@code GET /v1/models/{id}} says isn't here.
     */
    @Override public Listed cancelDownload(String model) {
        if (ModelReferences.isPath(model.strip()))
            throw ApiError.badRequest(model + " is a path: only a catalogue alias or an org/name:TAG reference is downloaded", "model");
        requireRoute(model);
        String id = runtime.downloadId(model);
        java.util.Optional<Downloads.Download> stopped;
        try { stopped = runtime.cancel(id, true); }   // through the runtime: its gate, if set, decides on it
        catch (java.io.IOException e) { throw ApiError.download(e); }
        catch (UncheckedIOException e) { throw ApiError.download(e.getCause()); }   // the Hub, resolving it for the gate
        if (stopped.isPresent()) {
            try { stopped.get().result().handle((files, e) -> null).get(30, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) { /* listed as it is */ }
        }
        Listed l = listedNow(id);
        return l != null ? l : listed(id, models.use(id), pooled());   // not on disk: as one not loaded
    }

    /**
     * Through the runtime ({@link LocalRuntime#importModel}), but only a model a route here serves ({@link #requireFillable}),
     * as a download is; its gate decides before the file is looked at. What the import refuses is a 400: a name the catalogue doesn't pin {@code model_not_importable},
     * a file it can't read {@code invalid_path}, bytes that aren't the catalogue's {@code checksum_mismatch}, each on
     * {@code path} but the first; the disk's and the cache's refusals as {@link ApiError#download} says (a 409
     * {@code insufficient_disk}, a 500 {@code cache_not_writable}).
     */
    @Override public Imported importModel(String model, java.nio.file.Path file) {
        requireFillable(model);
        org.fornax4j.hub.ImportResult r;
        try { r = runtime.importModel(model, file); }
        catch (org.fornax4j.hub.FornaxHub.ImportPathException e) {   // looked at only once the gate let it through
            throw new ApiError(400, "invalid_request_error", e.getMessage(), "path", FornaxServer.INVALID_PATH);
        } catch (IllegalArgumentException e) {
            throw new ApiError(400, "invalid_request_error", e.getMessage(), null, NOT_IMPORTABLE);
        } catch (org.fornax4j.hub.HubException e) {
            if (e.reason() == org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH)
                throw new ApiError(400, "invalid_request_error", e.getMessage(), "path", "checksum_mismatch");
            throw ApiError.download(e);
        } catch (java.io.IOException e) { throw ApiError.download(e); }
        catch (UncheckedIOException e) { throw ApiError.download(e.getCause()); }   // the disk, resolving it for the gate
        String id = r.set().id();
        Listed l = listedNow(id);
        return new Imported(l != null ? l : listed(id, models.use(id), pooled()), r.outcome(), r.message());
    }

    /** The model by id as {@link #models} lists it now, or null. */
    private Listed listedNow(String id) {
        for (Listed l : models()) if (l.id().equals(id)) return l;
        return null;
    }

    /**
     * The pool's models loading ({@code load}) or in use (the use's kind, {@link #kind}), and the downloads running
     * ({@code download}), by their models' ids: what a stop waiting for idle waits for besides the server's requests.
     */
    @Override public List<Underway> underway() {
        List<Underway> out = new ArrayList<>();
        for (ModelPool.Entry e : pool.entries()) {
            if (!e.loading() && !e.inUse()) continue;
            String key = e.key();
            int colon = key.indexOf(':');
            String use = colon < 0 ? "" : key.substring(0, colon), id = key.substring(colon + 1);
            out.add(new Underway(e.loading() ? "load" : kind(use), id));
        }
        for (Downloads.Status d : runtime.downloads().statuses())
            if (!d.failed()) out.add(new Underway("download", d.id()));
        return out;
    }

    /** What {@code waiting_for} calls a call on a model pooled for {@code use} (a {@link Capability}'s name). */
    static String kind(String use) {
        return switch (use) {
            case "EMBEDDING" -> "embed";
            case "IMAGE" -> "image";
            case "IMAGE_EDIT" -> "image_edit";
            case "TRANSCRIPTION" -> "transcription";
            case "SONG" -> "song";
            case "DETECTION" -> "detection";
            case "DECIDE" -> "decide";
            default -> use.toLowerCase(Locale.ROOT);   // chat, rerank, speech, stems, video
        };
    }

    /** The pool's models by key: one that isn't there is not loaded. */
    private Map<String, ModelPool.Entry> pooled() {
        Map<String, ModelPool.Entry> out = new java.util.HashMap<>();
        for (var e : pool.entries()) out.put(e.key(), e);
        return out;
    }

    /**
     * The model as listed: its state, its resident bytes and its pin from the pool's entry for it, its sizes as a load
     * would claim them ({@link LocalRuntime#sizes}) and its contexts ({@link LocalRuntime#contexts}), as fornax-api's
     * in-process providers list them ({@link LocalRuntime#info}), its facts ({@link LocalRuntime#facts}), a speech
     * model's voices ({@link LocalRuntime#voices}), and how far a load under way has got.
     */
    private Listed listed(String id, Capability use, Map<String, ModelPool.Entry> pooled) {
        ModelPool.Entry e = pooled.get(runtime.poolKey(LocalModels.key(use, id)));   // a name sharing another's load
        var info = LocalRuntime.info(id, use, Set.of(), e, runtime.sizes(id, use), runtime.contexts(id, use));
        State state = switch (info.state()) {
            case LOADED -> State.LOADED;
            case LOADING -> State.loading(e.loadFraction());
            case NOT_LOADED, DOWNLOADING -> State.NOT_LOADED;   // the pool's: a download is told apart in models()
        };
        return new Listed(id, info.kind(), state, runtime.facts(id, use), capabilities(id, use), info.residentBytes(),
                info.sizeBytes(), info.diskBytes(), info.pinned(), info.contextLength(), runtime.voices(id, use),
                info.runsOn());
    }

    // ---- load, unload, pin ----

    /**
     * Through the runtime ({@link LocalRuntime#manage}), as fornax-api's {@code Fornax.load} and the rest do in-process:
     * a model loads as a request's load does (its provider's loader, size and slots, its "loading" state and log lines),
     * making room as it does (idle unpinned models unloaded, least recently used first), and only if it is on disk and
     * a route here runs it
     * ({@link #runnable}). What the lookup or the load refuses is a 404 or a 400, as for a request ({@link #apiError}).
     * A model named by Hub reference that loads or pins, and that the server wasn't started with, is served from then on
     * as one downloaded by the route is ({@link LocalRuntime#requested}): listed once unloaded, and kept for the next
     * start where there is a data directory ({@link SavedRequested}).
     */
    @Override public Listed manage(String model, LocalProvider.Action action, int contextLength) {
        requireRoute(model);
        Found f;
        try { f = runtime.manage(model, action, contextLength); }
        catch (IllegalArgumentException | ContextMismatchException e) { throw apiError(e); }
        if ((action == LocalProvider.Action.LOAD || action == LocalProvider.Action.PIN) && SavedRequested.keeps(f.id())
                && !startedWith(f.id()))
            runtime.requested(f.id());
        return listed(f.id(), f.use(), pooled());
    }

    /**
     * Whether the server was started with this model ({@code -m}), by its id as listed: served whenever it is given and
     * only then, so neither a load nor a download of it is kept for the next start ({@link SavedRequested}).
     */
    boolean startedWith(String id) {
        return configured.stream().anyMatch(n -> models.canonical(n, models.use(n)).equals(id));
    }

    /**
     * Through the runtime ({@link LocalRuntime#estimate}), as fornax-api's {@code Fornax.estimate} does in-process, for
     * a model on disk that a route here runs ({@link #runnable}), its refusals as {@link #apiError} gives them.
     */
    @Override public List<ContextEstimate> estimate(String model, List<Integer> contextLengths) {
        requireRoute(model);
        try { return runtime.estimate(model, contextLengths); }
        catch (IllegalArgumentException e) { throw apiError(e); }
    }

    @Override public int defaultContextLength(String model) {
        try {
            Capability use = models.use(model);
            return runtime.defaultContextLength(models.canonical(model, use), use);
        } catch (GateRefusedException e) { throw e;   // refused: not "no context"
        } catch (RuntimeException e) { return -1; }   // a name that names nothing has no context
    }

    @Override public boolean pinned(String model) {
        ModelPool.Entry e = pooled(model);
        return e != null && e.pinned();
    }

    @Override public boolean loaded(String model) {
        ModelPool.Entry e = pooled(model);
        return e != null && (e.loaded() || e.loading());
    }

    /**
     * The pool's entry for the model, by its use and canonical id, as {@link #pinned} and {@link #loaded} look it up:
     * nothing listed or decided. Null for one the pool hasn't, and for a name that names nothing.
     */
    private ModelPool.Entry pooled(String model) {
        try {
            Capability use = models.use(model);
            return pooled().get(runtime.poolKey(LocalModels.key(use, models.canonical(model, use))));
        } catch (RuntimeException e) { return null; }   // a name that names nothing isn't pooled
    }

    @Override public String canonical(String model) {
        try { return models.canonical(model, models.use(model)); }
        catch (RuntimeException e) { return model; }   // a name that names nothing is its own id
    }

    /**
     * The model, if a route here runs it: a chat or embedding model the language engine refuses, or a reranker where none
     * reranks, is a 400 on {@code model}. Every catalogue image set is run: one that edits by {@code /v1/images/edits}.
     */
    private void runnable(Found f) {
        if (f.set() != null) requireRoute(f.set().id());
        if (f.use() == Capability.CHAT) {
            try { chats.check(f, false); }
            catch (RuntimeException e) { throw provided(e, "model"); }
        } else if (f.use() == Capability.EMBEDDING) checkEmbedding(f);
        else if (f.use() == Capability.RERANK) checkReranker(f.id());
        else if (f.use() == Capability.DETECTION) checkDetection();
    }

    /**
     * Whether a route here runs the model: anything but a catalogue set of a kind the server has no endpoint for
     * ({@link ModelCatalog#hasServerEndpoint}). The one rule the listing, a model's capabilities, a load, pin, estimate,
     * download and a download's cancel all go by, whatever the kind; what else a route refuses (a reranker where nothing
     * reranks, a vision model on jitllm) it checks itself.
     */
    private static boolean hasRoute(String model) {
        return ModelCatalog.byName(model.strip()).map(set -> ModelCatalog.hasServerEndpoint(set.kind())).orElse(true);
    }

    /**
     * A model no route here runs ({@link #hasRoute}) is a 400 on {@code model}, whether it is on disk or not: before it
     * is looked for, so that one not downloaded isn't sent to a download the server refuses, and nothing of it is
     * downloaded.
     */
    private static void requireRoute(String model) {
        if (hasRoute(model)) return;
        ModelSet set = ModelCatalog.byName(model.strip()).orElseThrow();
        throw ApiError.badRequest(set.id() + " is a " + set.kind().name().toLowerCase(Locale.ROOT) + " model, "
                + "which no route of this server runs", "model");
    }

    /**
     * What a request can ask of the model here: its traits ({@link LocalModels#traits}), as fornax-api's in-process
     * providers give them ({@code image_edit} for an image set that edits, which {@link #edit} runs), with what a
     * catalogue chat model declares, or what any other chat model's template can do once its GGUF is on disk
     * ({@link JsonChat#templateTraits}: {@code tools}, {@code thinking}), where the language engine reads templates
     * ({@link JsonChat#readsTemplates}), but nothing of a vision model when jitllm, which check() refuses it for, runs
     * the language models, nor of a reranker where nothing reranks, nor of a detector where detection can't run, nor
     * {@code decide} where nothing decides.
     */
    private List<String> capabilities(String id, Capability use) {
        // a model known by name is no set here, as LocalModels lists it
        ModelSet set = use == Capability.EMBEDDING || use == Capability.RERANK ? null : ModelCatalog.byName(id).orElse(null);
        if (!hasRoute(id)) return List.of();   // as a load of it is refused
        Set<Capability> traits = models.traits(id, use, set, chats.readsTemplates() ? chats::templateTraits : null);
        if (traits.contains(Capability.VISION) && jitllm) return List.of();   // as check() refuses
        if (traits.contains(Capability.RERANK) && reranker == null) return List.of();   // as checkReranker() refuses
        if (traits.contains(Capability.DETECTION) && detectionUnavailable() != null) return List.of();   // as checkDetection()
        return traits.stream().filter(c -> c != Capability.DECIDE || decider != null)   // as decide() refuses
                .map(c -> c.name().toLowerCase(Locale.ROOT)).toList();
    }

    /**
     * The first model the server was started with for that use, else Fornax's usual one (none for chat, images, image
     * edits, stem separation, songs or video: no stems, song or video model is downloaded by default). An image
     * set is the default for what it does: drawing unless it needs an image to edit, editing if it takes one.
     */
    @Override public String defaultModel(Capability use) {
        return configured.stream().filter(n -> serves(n, use)).findFirst().orElse(switch (use) {
            case EMBEDDING -> EMBEDDING;
            case RERANK -> RERANK;
            case SPEECH -> "kokoro";
            case TRANSCRIPTION -> "whisper-base.en";
            default -> null;
        });
    }

    /** Whether the model by this name, as started with, does {@code use}: an image set by its catalogue traits. */
    private boolean serves(String name, Capability use) {
        Capability found = models.use(name);
        if (found != Capability.IMAGE) return found == use;
        return LocalModels.traits(found, ModelCatalog.byName(name).orElse(null)).contains(use);
    }

    /**
     * Closes the providers, which stops the chat, embedding, image, transcription, separation or song each is running (speech,
     * which the engine decodes in one go, finishes first), and then the state, which closes the runtime: its pool unloads every
     * model.
     */
    @Override public void close() {
        RuntimeException first = state.closeAfter(providers);
        if (first != null) throw first;
    }

    /**
     * {@link #close()}, but the pool waits at most {@code timeout} for the loads and calls under way
     * ({@link LocalRuntime#close(Duration)}). The runtime is closed between the providers and the state, which then
     * finds it closed already and doesn't wait again.
     */
    @Override public List<ModelPool.Entry> close(Duration timeout) {
        List<ModelPool.Entry> stuck = new ArrayList<>();
        RuntimeException first = state.closeAfter(providers, () -> stuck.addAll(runtime.close(timeout)));
        if (first != null) throw first;
        return stuck;
    }

    // ---- finding ----

    /**
     * The model a request names, for use ({@link LocalModels#find}), its refusals as the HTTP errors they are: a name
     * that names nothing here a 404, a request about a model that is there a 400, the Hub or the disk failing a 500.
     * With {@code fetch}, its files as the request's call takes them ({@link LocalRuntime#forCall}): downloaded first if
     * need be, or, where models load only when told to, only if on disk already (else a 404), the call then refused if
     * the model isn't loaded ({@link ApiError#notLoaded}).
     */
    Found find(String model, Capability use, boolean fetch) {
        try { return fetch ? runtime.forCall(model, use) : models.find(model, use, false); }
        catch (RuntimeException e) { throw apiError(e); }
    }

    /** What {@link LocalModels} throws, as the server's error: the one place its exceptions become HTTP statuses. */
    static RuntimeException apiError(RuntimeException e) {
        if (e instanceof UnknownModelException) return ApiError.noSuchModel(e.getMessage());
        if (e instanceof ContextLengthException c) return ApiError.contextLength(c);
        if (e instanceof ContextMismatchException c) return ApiError.contextMismatch(c);
        if (e instanceof IllegalArgumentException) return ApiError.badRequest(e.getMessage(), "model");
        if (e instanceof GateRefusedException) return e;   // a refusal, as it is: an IllegalStateException, but no fault
        if (e instanceof UncheckedIOException || e instanceof IllegalStateException) return ApiError.server(e);
        return e;
    }
}
