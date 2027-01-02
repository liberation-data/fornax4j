package org.fornax4j;

import org.fornax4j.internal.CatalogueFigures;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.WarmListener;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.ContextLengthException;
import org.fornax4j.api.ContextMismatchException;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.Voice;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ImportResult;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFacts;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * What the in-process providers ({@link InProcessProvider}) of one {@code Fornax}, or of one Fornax4j Server, share:
 * one {@link ModelPool} with its budget, the threads their async calls wait on, and one {@link LocalModels}, made from
 * one {@link Settings}. Kept in the providers' {@link LocalProvider.Shared} state, so it is made once and closed after
 * every provider.
 *
 * <p>{@code Fornax.open()} gives no settings: the first provider to ask makes one with {@link Settings#defaults()}, the
 * settings every provider had before there was a choice. A server has its own (its hub, budget, {@code -m} models, no
 * downloads, its wording), so it makes one, puts it in a fresh {@code SharedState} before any provider is made
 * ({@code SharedState.put}), and makes the providers from their factories over that state: they then find models, and
 * keep them, as the server's own routes do.
 *
 * <p>Whoever embeds it may set a {@link Gate} ({@link #gate(Gate)}), which then decides on every model before it is
 * downloaded, leased or described through this API; each lease is checked against its decision. None by default.
 *
 * <p>Internal plumbing for Fornax4j's own modules (the engine providers and the server), public only because they are
 * other modules; not an API for applications, and it may change in any release.
 */
public final class LocalRuntime implements AutoCloseable {

    /**
     * The embedding models known by name, each to its {@code org/name@revision:file} reference: the catalogue's
     * embedding sets ({@link ModelCatalog#of} {@link ModelSet.Kind#EMBEDDING}), read from it so the two can't drift
     * apart, each at the commit its set pins, so a download is that file ({@link #EMBEDDING_SHA256} has its hash).
     * fornax-llama's {@code LlamaModel.Weights} of the same names ({@code ALL_MINILM_L6_V2}, {@code BGE_SMALL_EN_V1_5},
     * {@code NOMIC_EMBED_TEXT_V1_5}, {@code QWEN3_EMBEDDING_0_6B} and {@code BGE_M3}) are the same files, which a test
     * there pins this to. Here rather than in fornax-llama, as whichever provider makes the runtime first makes its
     * {@link LocalModels}, and that need not be llama's. In the catalogue's order, so lists and messages name them the
     * same way every run.
     */
    public static final Map<String, String> EMBEDDINGS = byName(ModelSet.Kind.EMBEDDING);

    /**
     * The rerankers known by name, each to its {@code org/name@revision:file} reference, as {@link #EMBEDDINGS} are:
     * the catalogue's reranker sets ({@link ModelSet.Kind#RERANK}), at the commit each pins ({@link #RERANKER_SHA256}
     * has its hash), in the catalogue's order. fornax-llama's {@code LlamaModel.Weights} of the same names
     * ({@code QWEN3_RERANKER_0_6B}) are the same files, which a test there pins this to. Every {@link LocalModels}
     * knows them: unlike the embedding models, they are no setting of the runtime's, as no caller has others.
     */
    public static final Map<String, String> RERANKERS = byName(ModelSet.Kind.RERANK);

    /** The catalogue's sets of a kind found by name, each to its pinned reference, in the catalogue's order. */
    private static Map<String, String> byName(ModelSet.Kind kind) {
        Map<String, String> m = new LinkedHashMap<>();
        for (ModelSet s : ModelCatalog.of(kind)) m.put(s.id(), reference(s));
        return Collections.unmodifiableMap(m);
    }

    /** An embedding or reranker set's one file as a reference, at the commit the catalogue pins it to. */
    private static String reference(ModelSet s) {
        ModelSet.Source f = s.parts().getFirst().primary();
        return new ModelRef(f.repo(), f.revision(), f.file()).toString();
    }

    /**
     * The sha256 of each file {@link #EMBEDDINGS} pins to a commit, by its reference: its first download is checked
     * against it, and the same file under another commit of the repo (a snapshot that links to the blob of that hash)
     * is it too, as a catalogue file's is. By reference rather than by name, as the hash is the file's at that commit,
     * not whatever a caller calls bge-m3.
     */
    public static final Map<String, String> EMBEDDING_SHA256 = sha256(ModelSet.Kind.EMBEDDING);

    /** The sha256 of each file {@link #RERANKERS} pins to a commit, by its reference, as {@link #EMBEDDING_SHA256}. */
    public static final Map<String, String> RERANKER_SHA256 = sha256(ModelSet.Kind.RERANK);

    /** The sha256 of each of the catalogue's sets of a kind found by name, by its pinned reference. */
    private static Map<String, String> sha256(ModelSet.Kind kind) {
        return ModelCatalog.of(kind).stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                LocalRuntime::reference, s -> s.parts().getFirst().primary().sha256()));
    }

    /**
     * How models are found and kept: one record, so a server states every choice once and the defaults are in one place.
     *
     * @param hub            where models are found and downloaded
     * @param budgetBytes    the pool's memory budget ({@link ModelPool})
     * @param pinCapBytes    the most the pinned models may take of it together ({@link ModelPool#pin}): from 0 to the
     *                       budget; half of it unless given
     * @param idleTimeout    how long an unused model stays loaded; null to keep it until the budget needs the room
     * @param contextSize    a language model's context in tokens, each slot's when it has several; 0 for the model's own.
     *                       A load or pin may ask for another ({@link #manage(String, LocalProvider.Action, int)}),
     *                       and a host's saved pin may have its own ({@link #savedPins(java.util.function.Predicate,
     *                       java.util.function.ToIntFunction)}); either way capped at the model's trained window
     *                       ({@link #context})
     * @param parallel       chat requests a language model takes at once: its slots, each with contextSize tokens
     * @param fullWindowCache whether a sliding-window language model (gpt-oss, Gemma 2 to 4) is loaded with its window
     *                       cache as large as its context, as other layers' are, so that a chat keeps the start of its
     *                       prompt the last one shared and reads only the rest: true unless given. False gives it the
     *                       window's size, as llama-server's default: less memory (about 1.6 GB less for gpt-oss-20b at
     *                       64K tokens), and every prompt read whole. The budget counts either. Other models are the
     *                       same either way
     * @param models         the models it was started with ({@code -m}), which may be named whether or not they are
     *                       downloaded, and which {@link #warm} loads
     * @param allowDownloads whether a name not among them, and not downloaded, may be: it is downloaded on first use
     *                       (but never by a call when models load only when told to: {@link Loading#EXPLICIT})
     * @param loading        whether a call loads a model it names that isn't loaded ({@link Loading})
     * @param embeddings     the embedding models known by name ({@link #EMBEDDINGS})
     * @param embeddingSha256 the sha256 of each of their references pinned to a commit ({@link #EMBEDDING_SHA256})
     * @param wording        how refusals name what serves the models ({@link LocalModels.Wording})
     * @param pulls          told each download's progress
     * @param log            where "downloading ...", "loading ..." and "loaded ..." go
     */
    public record Settings(FornaxHub hub, long budgetBytes, long pinCapBytes, Duration idleTimeout, int contextSize,
                           int parallel, boolean fullWindowCache, List<String> models, boolean allowDownloads,
                           Loading loading, Map<String, String> embeddings, Map<String, String> embeddingSha256,
                           LocalModels.Wording wording, PullListener pulls, Consumer<String> log) {

        /** The context a language model gets by default: llama.cpp's chat default, as Fornax4j Server's. */
        public static final int DEFAULT_CONTEXT = 8192;

        /** Whether {@link #defaults(FornaxHub, Budget)} has warned of the stated default budget in this process. Tests reset it. */
        static final java.util.concurrent.atomic.AtomicBoolean warnedDefault = new java.util.concurrent.atomic.AtomicBoolean();

        /**
         * Checked here rather than on a model's first load, where a bad setting would fail a request instead of the
         * start: as the server's flags are.
         *
         * @throws IllegalArgumentException for a budget or idle timeout that isn't positive, a pin cap that is negative or
         *                                  over the budget, a negative context, parallel below 1, or parallel above 1
         *                                  with the model's own context (0), which slots can't split
         */
        public Settings {
            Objects.requireNonNull(hub, "hub");
            Objects.requireNonNull(wording, "wording");
            Objects.requireNonNull(pulls, "pulls");
            Objects.requireNonNull(log, "log");
            Objects.requireNonNull(loading, "loading");
            if (budgetBytes <= 0) throw new IllegalArgumentException("budgetBytes must be positive: " + budgetBytes);
            if (pinCapBytes < 0 || pinCapBytes > budgetBytes)   // pinned models are kept within the budget
                throw new IllegalArgumentException("pinCapBytes must be from 0 to the budget (" + budgetBytes + "), not "
                        + pinCapBytes);
            if (idleTimeout != null && !idleTimeout.isPositive())   // the pool would unload each model a second after use
                throw new IllegalArgumentException("idleTimeout must be more than 0 (null never unloads an idle model), not "
                        + idleTimeout);
            if (contextSize < 0) throw new IllegalArgumentException("contextSize can't be negative: " + contextSize);
            if (parallel < 1) throw new IllegalArgumentException("parallel must be at least 1: " + parallel);
            if (parallel > 1 && contextSize == 0)
                throw new IllegalArgumentException("parallel needs each slot's context size: set contextSize (not 0)");
            models = List.copyOf(models);
            embeddings = Collections.unmodifiableMap(new LinkedHashMap<>(embeddings));
            embeddingSha256 = Map.copyOf(embeddingSha256);
        }

        /** These settings with a sliding-window model's window cache as large as its context ({@link #fullWindowCache}). */
        public Settings(FornaxHub hub, long budgetBytes, long pinCapBytes, Duration idleTimeout, int contextSize,
                        int parallel, List<String> models, boolean allowDownloads, Loading loading,
                        Map<String, String> embeddings, Map<String, String> embeddingSha256,
                        LocalModels.Wording wording, PullListener pulls, Consumer<String> log) {
            this(hub, budgetBytes, pinCapBytes, idleTimeout, contextSize, parallel, true, models, allowDownloads, loading,
                    embeddings, embeddingSha256, wording, pulls, log);
        }

        /**
         * These settings with a pin cap of half the budget, and models loaded on request ({@link Loading#ON_REQUEST}):
         * what they were before either could be given.
         */
        public Settings(FornaxHub hub, long budgetBytes, Duration idleTimeout, int contextSize, int parallel,
                        List<String> models, boolean allowDownloads, Map<String, String> embeddings,
                        Map<String, String> embeddingSha256, LocalModels.Wording wording, PullListener pulls,
                        Consumer<String> log) {
            this(hub, budgetBytes, budgetBytes / 2, idleTimeout, contextSize, parallel, models, allowDownloads,
                    Loading.ON_REQUEST, embeddings, embeddingSha256, wording, pulls, log);
        }

        /** {@link #defaults(FornaxHub)} with the standard hub: what {@code Fornax.open()} runs with. */
        public static Settings defaults() { return defaults(FornaxHub.standard()); }

        /**
         * What {@code Fornax.open()}'s providers have always had, over this hub: the server's default budget (this
         * machine's, {@link Budget#of}) and idle
         * timeout, an 8192-token context and one slot, no models of its own, downloads on first use (logged), the
         * known embedding models, and refusals worded for an application ({@link LocalModels.Wording#IN_PROCESS}).
         */
        public static Settings defaults(FornaxHub hub) { return defaults(hub, Budget.ofThisMachine()); }

        /**
         * Where the budget is the stated default (the machine's memory couldn't be read, as on Windows), said as the
         * server says it, but once per process ({@link #warnedDefault}): each {@code Fornax.open()} makes its settings
         * anew, and would otherwise warn on every open, as {@link ModelPool}'s own warning is kept from doing.
         */
        static Settings defaults(FornaxHub hub, Budget budget) {
            System.Logger logger = System.getLogger(LocalRuntime.class.getName());
            if (budget.source() == Budget.Source.DEFAULT && warnedDefault.compareAndSet(false, true))
                logger.log(System.Logger.Level.WARNING, budget.describe());
            return new Settings(hub, budget.bytes(), ModelPool.DEFAULT_IDLE_TIMEOUT, DEFAULT_CONTEXT, 1,
                    List.of(), true, EMBEDDINGS, EMBEDDING_SHA256, LocalModels.Wording.IN_PROCESS,
                    PullListener.logging(), s -> logger.log(System.Logger.Level.INFO, s));
        }
    }

    /** When a model is loaded: whenever a call names it, or only when told to ({@link Settings#loading}). */
    public enum Loading {
        /**
         * A call that names a model not loaded loads it, downloading it first where downloads are allowed: the default,
         * as it has always been.
         */
        ON_REQUEST,
        /**
         * Only {@link LocalRuntime#load}, {@link LocalRuntime#pin} and {@link LocalRuntime#warm} load a model: a call
         * that names one not loaded is refused with {@link NotLoadedException}, and nothing is downloaded or loaded for
         * it ({@link LocalRuntime#forCall}). A call for a
         * model being loaded waits for that load, and is refused if it fails. For a host sharing the machine with other
         * work (a desktop app), so that no caller quietly loads a large model.
         */
        EXPLICIT
    }

    private final Settings settings;
    private final ModelPool pool;
    private final LocalModels models;
    /** The downloads asked for ({@link #download}), into its hub's cache. */
    private final Downloads downloads = new Downloads(Downloads.DEFAULT_AT_ONCE);
    /**
     * What each set's last download started with a gate was decided on, by the set's id: what the download fetches, which
     * a cancel of it is decided on by the gate. Kept while {@link #downloads} keeps the download (under way, or failed).
     */
    private final Map<String, Resolved> downloading = new ConcurrentHashMap<>();
    /**
     * Platform threads: one waits for a lease (the model may be loading, or in another call) and then for the engine,
     * and on JDK 22 and 23 a virtual thread waiting on a monitor pins its carrier.
     */
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fornax-in-process");
        t.setDaemon(true);
        return t;
    });
    /** Which models a call's load pins ({@link #savedPins}): none unless its host says. */
    private volatile java.util.function.Predicate<String> savedPinned = id -> false;
    /** The context each model its host keeps pinned was pinned with ({@link #savedPins}), by id; 0 for none. */
    private volatile java.util.function.ToIntFunction<String> savedContext = id -> 0;
    /** How a call's pin of such a model is decided ({@link #savedPins}): by default as the call's own, and so pinned. */
    private volatile java.util.function.BiPredicate<String, Runnable> savedPinDecided = (id, decision) -> {
        decision.run();
        return true;
    };
    /**
     * What decides on each model before it is used ({@link #gate(Gate)}): {@link #UNSET} until it is set or the runtime
     * is first asked anything, then the gate set, or {@link #NONE}, for good. Read through {@link #gating()}.
     */
    private final java.util.concurrent.atomic.AtomicReference<Gating> gating = new java.util.concurrent.atomic.AtomicReference<>(UNSET);
    /**
     * With a gate: each model found for a decision that lets it be leased (to run, load or pin it), with what was
     * decided, which {@link #admit} checks a lease against, the least recently used first ({@link #prune}). By value:
     * the same files under the same key are the same model. Its lock guards the maps below too.
     */
    private final Map<Found, Decided> decided = new LinkedHashMap<>(16, 0.75f, true);
    /**
     * With a gate: the pool key of each model by its contents ({@link #keyed}), the contents of each key, and the key
     * a name's own key leads to where that is another's ({@link #poolKey}).
     */
    private final Map<String, String> keys = new java.util.HashMap<>(), identities = new java.util.HashMap<>(),
            shared = new java.util.HashMap<>();
    /** How many decisions no pooled model holds are kept at most ({@link #prune}). */
    volatile int decisionsKept = 256;
    /** Numbers the keys of a name's models resolved to other content than the first ({@link #keyed}). */
    private final java.util.concurrent.atomic.AtomicInteger contents = new java.util.concurrent.atomic.AtomicInteger();
    /** Told of each model served as requested ({@link #requested}): nothing unless its host says. */
    private volatile Consumer<String> onRequested = id -> {};
    /**
     * Each GGUF's facts ({@link ModelFacts}), by use, file and {@link LocalModels#stamp}: a file is read again only once
     * it changes.
     */
    private final Map<String, ModelFacts> facts = new ConcurrentHashMap<>();
    /**
     * For each use, how the providers that run it lease a model found for it, in the order registered: what
     * {@link #warm} loads with. A use has one provider but songs and transcription, whose sets two engines run
     * ({@link #leases(Capability, Set, Leases)}).
     */
    private final Map<Capability, List<Registered>> leases = new ConcurrentHashMap<>();

    /**
     * A provider's way to lease a use's models, for the catalogue engines it runs (all of them when empty), and for a
     * model named by reference or path, which has no catalogue set, if {@code files}.
     */
    private record Registered(Set<String> engines, boolean files, Leases leases) {
        boolean runs(String engine) { return engine == null ? files : engines.isEmpty() || engines.contains(engine); }
    }

    /**
     * How a provider leases and pins the models it runs, with its own loader, size and slots for each: what
     * {@link #warm}, {@link #load} and {@link #pin} go through, so a model loads the same way whoever asks.
     */
    public interface Leases {
        /**
         * The model from the pool, loaded first if it isn't, as {@code admission} allows; {@code loads} is told of a load
         * this call runs.
         */
        ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission, LoadListener loads);

        /**
         * Pins the model ({@link ModelPool#pin}), loading it first if it isn't, making room as a lease does;
         * {@code loads} as for a lease.
         */
        void pin(Found f, LoadListener loads);

        /**
         * What loading the model claims of the pool's budget, as {@link #lease} and {@link #pin} size it
         * ({@link LocalModels#sizeBytes}), worked out without loading it: what {@link #sizes} lists.
         *
         * @throws RuntimeException as the provider's sizing fails: a file gone, a header it can't read
         */
        long sizeBytes(Found f);

        /**
         * Whether a load or pin of the model may ask for a context size of its own ({@link #manage(String,
         * LocalProvider.Action, int)}): a language model's, which its engine loads with that context. False
         * by default, for an engine where a size means nothing (an image model), or where the context isn't the
         * caller's to choose.
         */
        default boolean takesContextSize(Found f) { return false; }

        /**
         * {@link #lease(Found, ModelPool.Admission, LoadListener)}, loading it with {@code context} if it loads it: the
         * pool's variant for it ({@link ModelPool#acquire(String, long, int, ModelPool.Admission, Object, boolean,
         * java.util.function.Supplier)}). With {@code exact} (a size asked for), a model loaded or loading with another
         * isn't lent ({@link VariantMismatchException}); without, it is lent with whatever it has.
         */
        default ModelPool.Lease<?> lease(Found f, Context context, boolean exact, ModelPool.Admission admission,
                                         LoadListener loads) {
            return lease(f, admission, loads);
        }

        /**
         * {@link #pin(Found, LoadListener)}, loading it with {@code context} if it loads it, and with {@code exact} not
         * pinning a model loaded or loading with another, as {@link #lease(Found, Context, boolean, ModelPool.Admission,
         * LoadListener)} doesn't lend one.
         */
        default void pin(Found f, Context context, boolean exact, LoadListener loads) { pin(f, loads); }

        /** {@link #sizeBytes(Found)} for a load with {@code context}: what that load would claim of the budget. */
        default long sizeBytes(Found f, Context context) { return sizeBytes(f); }

        /**
         * The context, in tokens, the model has once loaded with a context of {@code contextSize} tokens: what a listing
         * says of it. {@code contextSize} itself by default; less where the engine loads a model with less (jitllm's
         * embedding models).
         */
        default int contextLength(Found f, int contextSize) { return contextSize; }

        /**
         * A speech model's own voices, as its files say them without loading it: what {@link LocalRuntime#voices}
         * lists. None by default, for a model that isn't a speech model, or whose voices aren't known until it is
         * loaded. Listings call it for every model on disk, so it must be cheap once worked out (cached by file) and
         * start no engine.
         *
         * @throws RuntimeException as the provider's reading fails: a file gone, a header it can't read
         */
        default List<Voice> voices(Found f) { return List.of(); }
    }

    /**
     * A context a model is loaded with: its {@code size} in tokens (each slot's), 0 for the model's own where its header
     * doesn't say how long that is. Its KV cache, and so what the model takes, depends on the size alone, however it
     * was come by: a size asked for, a saved pin's or the default. It is the pool's variant of the model
     * ({@link ModelPool.Entry#variant}), so the pool says what a model is loaded, or loading, with.
     */
    public record Context(int size) {}

    /**
     * A model's contexts as fornax-api's {@link ModelInfo} and the server's {@code /v1/models} list them, each -1 where
     * not known: the context it has ({@code context_length}: loaded with, or that a load without a size would give it),
     * and the longest it was trained for ({@code max_context_length}).
     */
    public record Contexts(int contextLength, int maxContextLength) {
        /** For a model not wholly on disk, one with no context (an image model), or one whose header says nothing. */
        public static final Contexts UNKNOWN = new Contexts(-1, -1);
    }

    /**
     * The uses whose models have a context: a language model's (one GGUF), as {@link ModelFacts} reads it. Not a song
     * set's, though some have a language model: its context is the engine's, shared with what that model writes and the
     * song's own tokens, so no length a caller could hold a request to; a song too long for it is refused naming it
     * ({@code SongProvider.contextLimit}, #557).
     */
    private static final Set<Capability> CONTEXT_USES =
            EnumSet.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK);

    /**
     * A model's sizes as fornax-api's {@link ModelInfo} and the server's {@code /v1/models} list them, each -1 where not
     * known: what loading it claims of the budget ({@link Leases#sizeBytes}) and its files' bytes.
     */
    public record Sizes(long sizeBytes, long diskBytes) {
        /** For a model not wholly on disk, or one whose size can't be worked out: neither is listed. */
        public static final Sizes UNKNOWN = new Sizes(-1, -1);
    }

    /**
     * Its pool, its threads and its {@link LocalModels}, made now; nothing is loaded or downloaded.
     *
     * @throws IllegalArgumentException for an embedding reference that doesn't name its file, or a sha256 that isn't
     *                                  one, is for a reference that isn't at a commit, or is for none of the references
     */
    public LocalRuntime(Settings settings) { this(settings, MemoryReader.thisMachine()); }

    /**
     * {@link #LocalRuntime(Settings)}, with its pool's free-memory floor held against the machine {@code memory} reads,
     * and that machine's default floor ({@link ModelPool#defaultFloorBytes}): a test's made-up machine
     * ({@link MemoryReader#linux}), so that what an explicit load or a pin does doesn't hang on the memory free where
     * the test runs.
     *
     * @throws IllegalArgumentException as {@link #LocalRuntime(Settings)} throws it
     */
    public LocalRuntime(Settings settings, MemoryReader memory) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.pool = new ModelPool(settings.budgetBytes(), settings.idleTimeout(), settings.pinCapBytes(),
                Objects.requireNonNull(memory, "memory"));
        try {
            this.models = new LocalModels(settings.hub(), pool, settings.models(), settings.allowDownloads(),
                    settings.embeddings(), settings.embeddingSha256(), settings.pulls(), settings.log(),
                    settings.wording());
        } catch (RuntimeException e) {   // an embedding or hash LocalModels refuses: nobody else could stop the reaper
            close();
            throw e;
        }
        // every lease and pin through its models, the runtime's own or a host's, is a use (admit); reading a header is
        // none, and reads as LocalModels does with no gate until one is set (readable)
        models.admit = this::admit;
        models.readable = this::readable;
    }

    /**
     * The runtime in this shared state: the one put there (a server's), else one with {@link Settings#defaults()},
     * made by the first provider to ask.
     */
    public static LocalRuntime in(LocalProvider.Shared shared) {
        return shared.get(LocalRuntime.class, () -> new LocalRuntime(Settings.defaults()));
    }

    public Settings settings() { return settings; }

    /** The pool its providers' models are kept in. */
    public ModelPool pool() { return pool; }

    /** Its providers' models by name: one, so the server's routes and its providers find a name alike, once. */
    public LocalModels models() { return models; }

    /**
     * Has {@code gate} decide on every model before it is used through this runtime's API, for the rest of its life.
     * With none set (the default) nothing is decided, resolved, hashed or asked of the Hub for it, and the runtime works
     * as it did before there was a gate. Set once, by whoever embeds the runtime, before its first call: it is never
     * replaced or removed (a runtime with another gate, or none, is another runtime), and once anything has been asked
     * of the runtime with no gate (a lease or pin through {@link #models()} among what is asked), none is set, so that
     * nothing found, decided or loaded without a gate is ever used under one. Reading what a model's header says
     * ({@link #facts}, {@link LocalModels#gguf}, a model opened, sizes for a use no provider here runs) asks nothing of
     * it: a gate set after decides on the model before it is read again.
     * See {@link Gate} for what it covers.
     *
     * @throws NullPointerException  for no gate
     * @throws IllegalStateException for a gate set already, or a runtime used already with none
     */
    public void gate(Gate gate) {
        Objects.requireNonNull(gate, "gate");
        synchronized (decided) {   // one gate() at a time: a second sees the first's gate
            // one step from unset to set, which no use can come between: a use that saw none set made it none first
            if (!gating.compareAndSet(UNSET, new Gating(gate))) throw notSet();
        }
    }

    /** Why a gate isn't set: one set already, or a runtime used with none ({@link #gate(Gate)}). */
    private IllegalStateException notSet() {
        return new IllegalStateException(gating.get().gate() != null ? "this runtime's gate is set already: it is set once"
                : "this runtime has been used with no gate: a gate is set before its first call");
    }

    /**
     * The gate set, read by everything the runtime is asked: a runtime asked anything with none set is one with no gate
     * from then on ({@link #gate(Gate)}). Nothing changes it after.
     */
    private Gating gating() {
        if (loadable.get() == UNCHECKED) loadable.compareAndSet(UNCHECKED, NO_CHECK);   // a use: no host's check is set after
        Gating g = gating.get();
        if (g != UNSET) return g;
        gating.compareAndSet(UNSET, NONE);
        return gating.get();
    }

    /** Whether a gate is set ({@link #gate(Gate)}). */
    boolean gated() { return gating().gate() != null; }

    /** The threads async calls run on. */
    ExecutorService executor() { return executor; }

    /** Whether it is closed: its pool takes no more leases. */
    public boolean closed() { return executor.isShutdown(); }

    /**
     * How models found for {@code use} are leased (and so loaded), for {@link #warm}: each provider registers its own
     * uses when it is made. The first provider made for a use keeps it, as {@code Fornax.open} asks the first that
     * opens a name.
     */
    public void leases(Capability use, Leases lease) { leases(use, Set.of(), lease); }

    /**
     * {@link #leases(Capability, Leases)} for the catalogue sets of these engines alone ({@link ModelSet#engine}, such
     * as {@code acestep.cpp}): a use two engine modules run, each its own sets, as songs are. The first provider made
     * for an engine keeps it; an empty set is every engine, as {@link #leases(Capability, Leases)} is.
     */
    public void leases(Capability use, Set<String> engines, Leases lease) { leases(use, engines, true, lease); }

    /**
     * {@link #leases(Capability, Set, Leases)}, and for a model named by reference or path only if {@code files}: false
     * for a provider that runs its engines' catalogue sets alone, as Qwen3-ASR's (llama.cpp) transcription does, so that
     * a whisper.cpp file named for transcription goes to the provider that runs those.
     */
    public void leases(Capability use, Set<String> engines, boolean files, Leases lease) {
        Objects.requireNonNull(use, "use");
        Objects.requireNonNull(lease, "lease");
        leases.computeIfAbsent(use, u -> new CopyOnWriteArrayList<>()).add(new Registered(Set.copyOf(engines), files, lease));
    }

    /**
     * Whether some provider here has registered to lease {@code use}'s models of this catalogue engine ({@link #leases}),
     * or, for a null engine, a model named by reference or path: so that a provider that doesn't run a model can tell
     * whether one here does, whichever was made first.
     */
    public boolean runs(Capability use, String engine) {
        return leases.getOrDefault(use, List.of()).stream().anyMatch(r -> r.runs(engine));
    }

    /** The uses some provider has registered a way to lease models for ({@link #leases}): the ones {@link #warm} loads. */
    public Set<Capability> leasable() {
        Set<Capability> out = EnumSet.noneOf(Capability.class);
        out.addAll(leases.keySet());
        return Collections.unmodifiableSet(out);
    }

    /**
     * Loads, downloading first if need be, each model it was started with ({@link Settings#models}), for what
     * {@link LocalModels#use} says it is, and leaves it in the pool, so the first request doesn't wait for it: as a
     * server does before it answers. A reference just downloaded has a header to read, which may say otherwise.
     *
     * @throws IllegalStateException for a model whose use no provider here runs, before it is downloaded (but after,
     *         for a reference whose header, read once downloaded, names a use no provider here runs)
     * @throws RuntimeException      as {@link LocalModels#find} and the provider's lease throw, for a model that won't
     *                               download or load
     */
    public void warm() { warm(WarmListener.NONE); }

    /** {@link #warm()}, telling {@code listener} which model loads next, and how far its load has got. */
    public void warm(WarmListener listener) {
        List<String> names = settings.models();
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            Capability use = models.use(name);
            leases(name, use);   // before the download: a model nothing here runs isn't fetched only to be refused
            Found f;
            try { f = warmFind(name, use); }
            catch (IllegalArgumentException e) {
                // a reranker its name didn't say was one, refused for chat once fetched, or a model its name called a
                // reranker, refused for reranking: its header, read then, says what it is for
                Capability now = models.use(name);
                if (now == use) throw e;
                f = warmFind(name, use = now);
            }
            // read from the file found, as the cache alone can't say which file a branch or tag (@main) names
            Path gguf = f.set() == null ? f.files().get("gguf") : null;
            if (gguf != null) {
                Capability now = models.reread(name, gguf);
                if (now != use) f = warmFind(name, use = now);
            }
            var lease = leases(name, use);
            String key = f.key();
            listener.loading(f.id(), i, names.size(), () -> pool.entries().stream().filter(e -> e.key().equals(key) && e.loading())
                    .mapToDouble(ModelPool.Entry::loadFraction).findFirst().orElse(Double.NaN));
            long t0 = System.nanoTime();
            lease.lease(f, ModelPool.Admission.ON_DEMAND, LoadListener.NONE).close();   // loaded, and left in the pool
            settings.log().accept(String.format(Locale.ROOT, "loaded %s in %.1fs", f.id(), (System.nanoTime() - t0) / 1e9));
        }
    }

    /**
     * Loads the model found unless it is loaded, through its use's provider, making room as a request's load does
     * ({@link ModelPool.Admission#ON_DEMAND}: idle unpinned models are unloaded for it, least recently used first, never
     * one in use), and leaves it in the pool, logging "unloaded ... to make room for ..." for each model it unloaded and
     * "loaded ... in ...s" if it loaded it. A load under way is waited for; a model loaded already isn't leased, so the
     * requests running on it aren't waited for. The model must be found with its files: this downloads nothing.
     *
     * @throws NoRoomException       as a request's load is refused: if, even with the idle unpinned models unloaded, it
     *                               would break the free-memory floor, within the budget or over it (on a Mac, only over it),
     *                               or at all while macOS says its memory is under pressure
     * @throws IllegalStateException for a model whose use no provider here runs
     * @throws RuntimeException      as the provider's load throws
     */
    public void load(Found f) {
        decideFor(f, Gate.Kind.LOAD);
        load(f, context(f, 0), false);
    }

    /**
     * {@link #load(Found)} with this context, if it loads it ({@link #context}); with {@code exact}, refused for a model
     * loaded or loading with another ({@link VariantMismatchException}), else left with the one it has.
     */
    void load(Found f, Context context, boolean exact) {
        var leases = leases(f.id(), f.use());
        if (pool.touchIfLoaded(f.key(), context, exact)) return;
        leases.lease(f, context, exact, ModelPool.Admission.ON_DEMAND, loadedLog(f)).close();
    }

    /**
     * Pins the model found ({@link ModelPool#pin}), loading it first as {@link #load} does unless it is loaded, making
     * room as it does: it stays loaded until it is unpinned or unloaded. Pinning a pinned model does nothing.
     *
     * @throws NoRoomException       as {@link #load} throws it, or if the pinned models with it would be over the pin cap
     * @throws IllegalStateException for a model whose use no provider here runs
     */
    public void pin(Found f) {
        decideFor(f, Gate.Kind.PIN);
        pin(f, context(f, 0), false);
    }

    /** {@link #pin(Found)} with this context, if it loads it, and {@code exact} as {@link #load(Found, Context, boolean)}. */
    void pin(Found f, Context context, boolean exact) { leases(f.id(), f.use()).pin(f, context, exact, loadedLog(f)); }

    /** No host's check set yet ({@link #loadable}), and the runtime not used. */
    private static final Consumer<Found> UNCHECKED = f -> {};
    /** No host's check, for good: the runtime was used with none set ({@link #gating()}). */
    private static final Consumer<Found> NO_CHECK = f -> {};
    /**
     * What a host refuses a load, pin or estimate of ({@link #loadable(Consumer)}): {@link #UNCHECKED} until it is set or
     * the runtime is first used, then the check set, or {@link #NO_CHECK}, for good, as the gate is.
     */
    private final java.util.concurrent.atomic.AtomicReference<Consumer<Found>> loadable =
            new java.util.concurrent.atomic.AtomicReference<>(UNCHECKED);

    /**
     * Has {@code check} refuse, in its host's words, a model a load, pin or estimate ({@link #manage},
     * {@link #estimate}) finds, by throwing, before the runtime's own check: a server's refusal of one no route of its
     * runs. Asked once the model is decided on, where there is a gate. Set once, by whoever embeds the runtime, before
     * its first use, as {@link #gate(Gate)} is: it is never replaced, and once the runtime has been used with none, none
     * is set.
     *
     * @throws NullPointerException  for no check
     * @throws IllegalStateException for a check set already, or a runtime used already
     */
    public void loadable(Consumer<Found> check) {
        Objects.requireNonNull(check, "check");
        if (!loadable.compareAndSet(UNCHECKED, check))
            throw new IllegalStateException(loadable.get() != NO_CHECK ? "this runtime's load check is set already: it is set once"
                    : "this runtime has been used already: its load check is set before its first call");
    }

    /**
     * What makes the environment of each {@link Worker} a load of this runtime's starts its own; null for nothing.
     * Set by its host ({@link #workerEnvironment}).
     */
    private volatile Consumer<Map<String, String>> workerEnvironment;

    /**
     * Has each worker process one of this runtime's loads starts (an engine's, run in a {@link Worker} as
     * {@code fornax.isolation=process} asks) given {@code edit} of its environment, after the variables every worker
     * is given and before its engine's own ({@link Worker.Options#environmentEdit}): how the shared server gives its
     * workers its model cache and model folders, and none of its caller's cache, Hub or folder variables, rather than
     * the environment of whatever started it (#1273). Its providers hand it to each engine they load
     * ({@code InProcessProvider.workerOptions}), so only this runtime's: an app's own runtime in the same JVM gives its
     * workers its own, and a worker the JVM shares (the GGUF header reader's, the audio decoder's) none. Set by whoever
     * embeds the runtime, before its first load; null for nothing (the default).
     */
    public void workerEnvironment(Consumer<Map<String, String>> edit) { this.workerEnvironment = edit; }

    /**
     * The options each worker one of this runtime's loads starts begins from: the defaults, with
     * {@link #workerEnvironment} as their {@link Worker.Options#environmentEdit}.
     */
    Worker.Options workerOptions() { return Worker.Options.DEFAULT.withEnvironmentEdit(workerEnvironment); }

    /**
     * Does {@code action} to the model by this name, as a Fornax4j Server's model routes and fornax-api's
     * {@code Fornax.load}, {@code unload}, {@code pin} and {@code unpin} in-process all do, so the two can't differ: a
     * load or pin takes only a model already downloaded ({@link LocalModels#findDownloaded}) that something can be asked
     * of here, checked by the host's check first ({@link #loadable}: a server's refusal of one no route of its runs, in
     * its words), and goes
     * through {@link #load} or {@link #pin}, which make room as a request's load does; an
     * unload or unpin takes one in memory as well, and goes to the pool ({@link ModelPool#unload}, which waits for the
     * model's calls to finish, and {@link ModelPool#unpin}); an unload takes the model's variants with it
     * ({@link LocalModels.Found#withFile}). Nothing is downloaded.
     *
     * @return the model found, for the caller to list as it lists models
     * @throws UnknownModelException  for a name that names nothing here, or a model not on disk (nor, to unload or
     *                                unpin, in memory)
     * @throws ModelRefusedException  for a model nothing can be asked of here, and for one the lookup or its
     *                                provider's load refuses (another kind, a file that isn't a GGUF, an architecture
     *                                the engine doesn't run): an {@link IllegalArgumentException} from either, as a
     *                                call's lease takes it
     * @throws NoRoomException        for a load or pin that doesn't fit even with the idle unpinned models unloaded
     *                                ({@link #load}), or a pin over the pin cap
     * @throws IllegalStateException  for a model whose use no provider here runs
     * @throws RuntimeException       as the host's check throws ({@link #loadable}), and as the provider's load throws
     */
    public Found manage(String name, LocalProvider.Action action) {
        return manage(name, action, 0);
    }

    /**
     * {@link #manage(String, LocalProvider.Action)}, a load or a pin with a context of {@code contextSize}
     * tokens (each slot's), or with the default for 0 ({@link #context}): only a model whose provider takes a size
     * ({@link Leases#takesContextSize}), and at most its trained window. A model loaded already (or loading) with that
     * size is left as it is, as a load of a loaded model is; one loaded with another size is refused (unless it has
     * failed, and is loaded anew with the size asked), and kept as it is:
     * its context is fixed while it is loaded, and reloading it would hold up or cut off every other caller's calls on
     * it, so the caller who wants another size unloads it first. The pool holds the size a model is loaded or loading
     * with ({@link ModelPool.Entry#variant}), from before its loader runs, so a load asking for another while the first
     * is under way is refused too, and the model kept as the first loads it; a load or a call without a size takes the
     * model with whatever size it has. Its KV cache for the size counts in its size
     * ({@link Leases#sizeBytes(Found, Context)}), so a size that doesn't fit is refused as any load that doesn't is.
     *
     * @throws ContextLengthException   for a size past the model's trained window, or for a model that takes none
     * @throws ContextMismatchException for a size other than the one the model is loaded, or loading, with
     * @throws IllegalArgumentException for a negative size, or a size with an unload or unpin
     */
    public Found manage(String name, LocalProvider.Action action, int contextSize) {
        Objects.requireNonNull(action, "action");
        if (contextSize < 0) throw new IllegalArgumentException("contextSize can't be negative: " + contextSize);
        if (contextSize > 0 && (action == LocalProvider.Action.UNLOAD || action == LocalProvider.Action.UNPIN))
            throw new IllegalArgumentException("only a load or a pin takes a context size, not " + action);
        Capability use = models.use(name);
        Gating g = gating();
        try {
            Found f = switch (action) {
                case LOAD, PIN -> g.gate() == null ? models.findDownloaded(name, use) : decideAndFind(g,
                        models.resolve(name, use, false), action == LocalProvider.Action.LOAD ? Gate.Kind.LOAD : Gate.Kind.PIN, true);
                case UNLOAD, UNPIN -> g.gate() == null ? inMemoryOrDownloaded(name, use) : releasing(g, name, use, action);
            };
            switch (action) {
                case LOAD, PIN -> {
                    runnable(f, loadable.get());
                    Context c = asked(f, contextSize);
                    boolean exact = contextSize > 0;
                    // at once, rather than once the load under way is done: the pool's check below is the one that holds.
                    // Not a model that failed: the pool loads it anew with the size asked
                    Context has = exact && !pool.failed(f.key()) ? loadedWith(f.key()) : null;
                    if (has != null && !has.equals(c)) throw mismatch(f, has, c);
                    try {
                        if (action == LocalProvider.Action.LOAD) load(f, c, exact);
                        else pin(f, c, exact);
                    } catch (VariantMismatchException e) {
                        throw mismatch(f, e.held() instanceof Context held ? held : new Context(0), c);
                    } catch (NoRoomException e) {   // the window, for a caller to weigh a smaller size against
                        throw takesContext(f) ? e.withMaxContextLength(window(f)) : e;
                    }
                }
                case UNLOAD -> {
                    // with a gate, the model its name loaded and the one its contents now share with another name
                    // (poolKey): names that share a model unload it alike
                    for (String k : new java.util.LinkedHashSet<>(List.of(f.key(), poolKey(f.key())))) {
                        pool.unload(k);
                        // and its variants (LocalModels.VARIANT: an image set with another text encoder), which no listing
                        // names and so nothing else unloads: an unload is how a host gets the model's memory back
                        for (ModelPool.Entry e : pool.entries())
                            if (!e.key().equals(k) && LocalModels.variantOf(e.key()).equals(k)) pool.unload(e.key());
                    }
                }
                case UNPIN -> {
                    pool.unpin(f.key());
                    if (!poolKey(f.key()).equals(f.key())) pool.unpin(poolKey(f.key()));
                }
            }
            return f;
        } catch (IllegalArgumentException e) { throw refused(e); }
    }

    /**
     * What {@link #manage(String, LocalProvider.Action, int)} and {@link #estimate} throw for a refusal of
     * the model's lookup, its check or its load: as it is where it already says why (no such model, a model refused, a
     * context size it can't have), else a {@link ModelRefusedException} of it.
     */
    private static IllegalArgumentException refused(IllegalArgumentException e) {
        return e instanceof org.fornax4j.api.UnknownModelException
                || e instanceof org.fornax4j.api.ModelRefusedException
                || e instanceof ContextLengthException ? e : new ModelRefusedException(e);
    }

    /**
     * The context a load or pin of the model gets for {@code contextSize} asked (0 for none), checked as
     * {@link #manage(String, LocalProvider.Action, int)} says: a size for a model that takes none, or past its
     * window, refused.
     */
    private Context asked(Found f, int contextSize) {
        if (contextSize > 0 && !leases(f.id(), f.use()).takesContextSize(f))
            throw new ContextLengthException(f.id() + " takes no context size: only a language model is loaded with a "
                    + "context of the caller's choosing. Load it without one",
                    ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED, -1);
        return context(f, contextSize);
    }

    /** The refusal of a size {@code asked} for a model loaded, or loading, with {@code has}: it is kept as it is. */
    private static ContextMismatchException mismatch(Found f, Context has, Context asked) {
        return new ContextMismatchException(f.id() + " is loaded with a context of " + has.size() + " tokens, not "
                + asked.size() + ": unload it first, then load it with the new size", f.id(), has.size());
    }

    /**
     * The context a load of the model found gets, asked for {@code contextSize} tokens (0 for none): that size; else,
     * for a model pinned that failed, the one it was pinned with, which its pin holds of the pin cap
     * ({@link ModelPool.Entry#variant}); else the size its host saved with its pin ({@link #savedPins(java.util.function.Predicate,
     * java.util.function.ToIntFunction)}), if its provider takes a size; else the settings' {@link Settings#contextSize}, 0 meaning the model's own
     * window. Capped at the window its header says it was trained for, as a context past it is one the model doesn't
     * know what to do with (and a KV cache the size of one it will never fill); 0 where neither says.
     *
     * @throws ContextLengthException for a size asked for past the window
     */
    public Context context(Found f, int contextSize) {
        int window = window(f);
        if (contextSize > 0) {
            if (window > 0 && contextSize > window)
                throw new ContextLengthException(f.id() + " was trained for a context of at most " + window + " tokens, not "
                        + contextSize, ContextLengthException.Reason.CONTEXT_TOO_LARGE, window);
            return new Context(contextSize);
        }
        // pinned, and failed since: loaded again as it was pinned, whether or not its host saved that size
        ModelPool.Entry e = entry(f.key());
        if (e != null && e.pinned() && e.variant() instanceof Context c) return c;
        // a saved pin's size, where its provider takes one: one saved under another engine is kept, and not honoured here
        int saved = takesContext(f) ? savedContext.applyAsInt(f.id()) : 0;
        if (saved > 0) return new Context(window > 0 ? Math.min(saved, window) : saved);
        return defaultContext(f);
    }

    /**
     * The context a load of the model found gets when neither the caller nor a saved pin says one: the settings'
     * {@link Settings#contextSize}, 0 meaning the model's own window, capped at that window. What a host weighs a
     * loaded model's size against to tell whether it was chosen for it, to remember with a pin.
     */
    public Context defaultContext(Found f) {
        int window = window(f), set = settings.contextSize();
        return new Context(set == 0 ? window : window > 0 ? Math.min(set, window) : set);
    }

    /** Whether the model's provider, if one here runs its use, loads it with a context of the caller's choosing. */
    private boolean takesContext(Found f) {
        return leasable().contains(f.use()) && leases(f.id(), f.use()).takesContextSize(f);
    }

    /** The longest context the model's GGUF says it was trained for, in tokens; 0 where it doesn't say. */
    private int window(Found f) {
        if (!CONTEXT_USES.contains(f.use())) return 0;
        Path gguf = f.files().get("gguf");
        Integer n = gguf == null ? null : facts(gguf, f.use()).contextLength();
        return n == null ? 0 : n;
    }

    /**
     * What a language, embedding or reranking model's GGUF says of it ({@link ModelFacts}), if it is here (nothing is
     * fetched): its width, its trained window and its own name. Each file is read once, and again once it changes. A reranker's
     * dimensions aren't given: it scores, and makes no vectors.
     */
    public ModelFacts facts(String id, Capability use) {
        if (!CONTEXT_USES.contains(use)) return ModelFacts.NONE;
        return models.gguf(id, use).map(p -> facts(p, use)).orElse(ModelFacts.NONE);   // INFO decided first (LocalModels#gguf)
    }

    private ModelFacts facts(Path gguf, Capability use) {
        return facts.computeIfAbsent(use + ":" + gguf + ":" + LocalModels.stamp(gguf),
                k -> ModelFacts.of(gguf, use == Capability.EMBEDDING));
    }

    /**
     * The context the model under {@code key} is loaded, or loading, with, as its pool entry has it
     * ({@link ModelPool.Entry#variant}); else null.
     */
    private Context loadedWith(String key) {
        ModelPool.Entry e = entry(key);
        return e != null && (e.loaded() || e.loading()) && e.variant() instanceof Context c ? c : null;
    }

    /** The context the model has now: the one it was loaded with, or, not loaded, the one a load would give it. */
    private Context contextNow(Found f) {
        Context c = loadedWith(f.key());
        return c != null ? c : context(f, 0);
    }

    /**
     * What loading the model by this name with each context size would claim of the budget, and whether each would be
     * let in now, as a load and as a pin, as {@link #manage(String, LocalProvider.Action, int)} would load,
     * pin or refuse it: sized by the provider a load goes to ({@link Leases#sizeBytes(Found, Context)}) and weighed by
     * the pool as a load and a pin are ({@link ModelPool#room}: the idle unpinned models they would unload counted
     * free), the model's own memory counted as free if it is loaded, and its own pin if it is pinned. A size past its
     * window doesn't fit, for that reason. Only a model that something here runs (the host's check first, as for a
     * load); nothing is loaded or downloaded.
     *
     * <p>A catalogue model not wholly on disk is sized from the catalogue instead ({@link CatalogueFigures}: its
     * measured peak, else its estimate), whether or not this runtime would download it, and weighed as one on disk is;
     * with a gate, decided on as the files its download would fetch, as the catalogue pins them, the Hub asked nothing
     * ({@link LocalModels#resolvePinned}). That figure covers up to
     * {@link CatalogueFigures#CONTEXT} tokens over all of the model's slots, so a size past that is answered as one too
     * large to size ({@code memoryBytes} -1, {@link ContextEstimate.Reason#CONTEXT_TOO_LARGE}). Each estimate says how
     * it was sized ({@link ContextEstimate#sized}), and what its download still takes of the hub's disk and whether that
     * has room ({@link FornaxHub#toDownload}, {@link FornaxHub#hasRoom}).
     *
     * @throws UnknownModelException  for a name that names nothing here, or a model not on disk that isn't a catalogue
     *                                language model the catalogue has figures for
     * @throws ModelRefusedException  as {@link #manage(String, LocalProvider.Action, int)} refuses a model, and
     *                                for one whose files can't be sized (a header its engine can't read)
     * @throws ContextLengthException for a model that takes no context size
     */
    public List<ContextEstimate> estimate(String name, List<Integer> contextSizes) {
        Capability use = models.use(name);
        Found f;
        Gating g = gating();
        CatalogueFigures.Memory catalogue = null;
        long download = 0;
        try {
            try {
                f = g.gate() == null ? models.findDownloaded(name, use)
                        : decideAndFind(g, models.resolve(name, use, false), Gate.Kind.ESTIMATE, false);
            } catch (org.fornax4j.api.UnknownModelException e) {   // not on disk: a catalogue model, by the catalogue
                f = models.notDownloaded(name, use).orElseThrow(() -> e);
                OptionalLong toDownload = settings.hub().toDownload(f.set());
                catalogue = CatalogueFigures.memory(f.id()).orElse(null);
                if (catalogue == null || toDownload.isEmpty()) throw e;
                download = toDownload.getAsLong();
                if (g.gate() != null)   // decided on as the files its download would fetch, as the catalogue pins them
                    decide(g.gate(), models.resolvePinned(f.set(), use).orElseThrow(() -> e), Gate.Kind.ESTIMATE);
            }
            runnable(f, loadable.get());
        } catch (IllegalArgumentException e) { throw refused(e); }
        Leases leases = leases(f.id(), use);
        if (!leases.takesContextSize(f))
            throw new ContextLengthException(f.id() + " takes no context size: only a language model's memory depends on "
                    + "one", ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED, -1);
        ContextEstimate.Sizing sized = catalogue == null ? ContextEstimate.Sizing.FILES
                : catalogue.measured() ? ContextEstimate.Sizing.MEASURED : ContextEstimate.Sizing.ESTIMATED;
        long diskFree = settings.hub().freeBytes();
        boolean diskFits = settings.hub().hasRoom(download);
        int window = window(f);
        List<ContextEstimate> out = new ArrayList<>();
        for (int n : contextSizes) {
            if (n < 1) throw new IllegalArgumentException("a context size must be 1 or more, not " + n);
            // the catalogue's figure covers so many tokens over all the slots, and no more
            boolean tooLarge = catalogue != null ? (long) n * settings.parallel() > CatalogueFigures.CONTEXT
                    : window > 0 && n > window;
            long bytes;
            if (catalogue != null) bytes = tooLarge ? -1 : catalogue.bytes();
            else try { bytes = leases.sizeBytes(f, new Context(n)); }
            catch (RuntimeException e) {   // a file gone, a header the engine can't size a KV cache from
                // past the window, so many tokens in all its slots that no engine takes them: not a fault of the model's,
                // and refused for its size alone
                if (tooLarge) bytes = -1;
                else throw new ModelRefusedException(
                        new IllegalArgumentException(f.id() + " can't be sized: " + e.getMessage(), e));
            }
            ModelPool.Room room = pool.room(f.key(), Math.max(0, bytes));
            ContextEstimate.Reason why = tooLarge ? ContextEstimate.Reason.CONTEXT_TOO_LARGE
                    : room.fits() ? null : ContextEstimate.Reason.INSUFFICIENT_MEMORY;
            // in the order a pin checks: its size (manage), then the pin cap, then the memory (ModelPool#pin)
            ContextEstimate.Reason pinWhy = tooLarge ? ContextEstimate.Reason.CONTEXT_TOO_LARGE
                    : !room.inPinCap() ? ContextEstimate.Reason.PIN_CAP_EXCEEDED
                    : room.fits() ? null : ContextEstimate.Reason.INSUFFICIENT_MEMORY;
            out.add(new ContextEstimate(n, bytes, why == null, room.budgetBytes(), room.freeBytes(), why,
                    pinWhy == null, pinWhy, room.pinCapBytes(), room.pinnedBytes(), sized, download, diskFree, diskFits));
        }
        return List.copyOf(out);
    }

    /**
     * Refuses to load a model nothing can be asked of here (one with no traits for its use: {@link LocalModels#traits}),
     * as loading it would only hold memory; after {@code check}, whose refusal, if any, is the caller's own wording of
     * it.
     */
    private static void runnable(Found f, Consumer<Found> check) {
        // after the decision on it, where there is a gate: the host's check reads what the model's files say
        check.accept(f);
        if (LocalModels.traits(f.use(), f.set()).isEmpty())
            throw new IllegalArgumentException(f.id() + " can't be asked for anything here, so loading it would only hold memory");
    }

    /** The model, if it is loaded, loading or pinned; else only if it is on disk ({@link LocalModels#findDownloaded}). */
    private Found inMemoryOrDownloaded(String name, Capability use) {
        Found f = models.find(name, use, false);
        ModelPool.Entry e = entry(f.key());
        return e != null && (e.loaded() || e.loading() || e.pinned()) ? f : models.findDownloaded(name, use);
    }

    /** The pool's entry for this key, or null if it isn't there (not loaded). */
    private ModelPool.Entry entry(String key) {
        String k = poolKey(key);
        return pool.entries().stream().filter(e -> e.key().equals(k)).findFirst().orElse(null);
    }

    /**
     * The model as fornax-api lists it, its state, resident bytes and pin from the pool now, and its {@link #sizes}:
     * what {@link #manage}'s callers in-process give after it, titled by its {@link #facts} as the listing titles it.
     */
    public ModelInfo info(String id, Capability use, Set<Capability> traits) {
        return info(id, use, traits, entry(LocalModels.key(use, id)), sizes(id, use), contexts(id, use),
                facts(id, use).name(), voices(id, use));
    }

    /**
     * The model as fornax-api lists it, from its pool entry ({@code null} for none: not loaded) and its {@link #sizes},
     * as a Fornax4j Server lists it too. A model loading holds its size of the budget already, as the pool counts it
     * (and a refusal names it holding it), so its resident bytes are that size, not 0.
     */
    public static ModelInfo info(String id, Set<Capability> traits, ModelPool.Entry e, Sizes sizes) {
        return info(id, traits, e, sizes, Contexts.UNKNOWN, null);
    }

    /**
     * {@link #info(String, Set, ModelPool.Entry, Sizes)}, with its {@link #contexts} and its kind by {@code use}
     * ({@link LocalModels#kind}).
     */
    public static ModelInfo info(String id, Capability use, Set<Capability> traits, ModelPool.Entry e, Sizes sizes,
            Contexts contexts) {
        return info(id, use, traits, e, sizes, contexts, null);
    }

    /**
     * {@link #info(String, Capability, Set, ModelPool.Entry, Sizes, Contexts)}, titled with the model's own name
     * ({@link ModelFacts#name}), where its file gives one (null for its id).
     */
    public static ModelInfo info(String id, Capability use, Set<Capability> traits, ModelPool.Entry e, Sizes sizes,
            Contexts contexts, String title) {
        return info(id, use, traits, e, sizes, contexts, title, List.of());
    }

    /**
     * {@link #info(String, Capability, Set, ModelPool.Entry, Sizes, Contexts, String)}, with a speech model's
     * {@link #voices}.
     */
    public static ModelInfo info(String id, Capability use, Set<Capability> traits, ModelPool.Entry e, Sizes sizes,
            Contexts contexts, String title, List<Voice> voices) {
        return info(id, traits, e, sizes, contexts, LocalModels.kind(id, use), title, voices);
    }

    private static ModelInfo info(String id, Set<Capability> traits, ModelPool.Entry e, Sizes sizes, Contexts contexts,
            String kind) {
        return info(id, traits, e, sizes, contexts, kind, null, List.of());
    }

    private static ModelInfo info(String id, Set<Capability> traits, ModelPool.Entry e, Sizes sizes, Contexts contexts,
            String kind, String title, List<Voice> voices) {
        ModelInfo.State state = e == null ? ModelInfo.State.NOT_LOADED : e.loaded() ? ModelInfo.State.LOADED
                : e.loading() ? ModelInfo.State.LOADING : ModelInfo.State.NOT_LOADED;
        return new ModelInfo(id, traits, state, state == ModelInfo.State.NOT_LOADED ? 0 : e.sizeBytes(),
                sizes.sizeBytes(), sizes.diskBytes(), e != null && e.pinned(), null, contexts.contextLength(),
                contexts.maxContextLength(), kind, title, voices, runsOn(e));
    }

    /** Where a loaded model runs ({@link ModelInfo#runsOn}): null for one not loaded, or still loading. */
    static String runsOn(ModelPool.Entry e) {
        if (e == null || !e.loaded()) return null;
        return e.onCpu() ? ModelInfo.CPU : ModelInfo.GPU;
    }

    /**
     * Logs "unloaded ... to make room for ..." for each model its load's report names ({@link #report}: those the call
     * may know of), as the load begins, and "loaded ... in ...s" once it is done, as {@link #warm} logs each: what an
     * explicit load or pin says of itself.
     */
    private LoadListener loadedLog(Found f) {
        return LoadListener.reporting(report -> {
            if (report != null)
                for (var u : report.unloaded())
                    settings.log().accept("unloaded " + u.model() + " to make room for " + f.id());
        }, took -> settings.log().accept(String.format(Locale.ROOT, "loaded %s in %.1fs", f.id(), took.toNanos() / 1e9)));
    }

    /**
     * The model a call names, for use, as the call takes it: with its files, downloaded first if need be
     * ({@link LocalModels#find}); or, when models load only when told to ({@link Loading#EXPLICIT}), only if it is on
     * disk already ({@link LocalModels#findDownloaded}), as such a call loads nothing, so has nothing to download.
     *
     * @throws UnknownModelException    as {@link LocalModels#find} throws it, or, when models load only when told to, for
     *                                  a model that isn't downloaded
     * @throws IllegalArgumentException as {@link LocalModels#find} throws it
     */
    public Found forCall(String name, Capability use) {
        if (gating().gate() != null) return forCall(resolveForCall(name, use));
        return settings.loading() == Loading.EXPLICIT ? models.findDownloaded(name, use) : models.find(name, use, true);
    }

    /**
     * The files of a catalogue set a call runs beside its model ({@link LocalModels#companion}), as {@link #forCall}
     * finds a model: downloaded first if need be, where downloads are allowed; when models load only when told to
     * ({@link Loading#EXPLICIT}), only if it is on disk already.
     *
     * @throws UnknownModelException as {@link LocalModels#companion} throws it
     */
    public Map<String, Path> companionForCall(String id, ModelSet.Kind kind) {
        if (gating().gate() != null) return companionForCall(resolveCompanionForCall(id, kind));
        return models.companion(id, kind, settings.loading() != Loading.EXPLICIT);
    }

    /**
     * The model a call names, for use, resolved to its files ({@link LocalModels#resolve}) before anything is
     * downloaded or loaded: what a caller that decides on a model, whatever name it is given by, decides on; then
     * {@link #forCall(Resolved)} finds it. Refused as {@link #forCall(String, Capability)} refuses the name, and, when
     * models load only when told to ({@link Loading#EXPLICIT}), resolved only if it is on disk already.
     *
     * @throws UnknownModelException    as {@link LocalModels#resolve} throws it
     * @throws IllegalArgumentException as {@link LocalModels#resolve} throws it
     */
    public Resolved resolveForCall(String name, Capability use) {
        return models.resolve(name, use, settings.loading() != Loading.EXPLICIT);
    }

    /**
     * The model {@link #resolveForCall} resolved, as the call takes it: with the files it was resolved to, those not on
     * disk downloaded first and checked against what was resolved ({@link LocalModels#find(Resolved)}); or, when models
     * load only when told to ({@link Loading#EXPLICIT}), only if every file is on disk already, as such a call downloads
     * nothing, whatever resolved it. The {@link Found} carries the files resolved, but its key in the pool is the one
     * its name has ({@link LocalModels#find(Resolved)}): without a gate the pool keys models by name, not by what was
     * resolved, so a lease of it may share a model loaded by that name from other files (at an older commit). With a
     * {@link Gate} ({@link #gate(Gate)}), it is decided on as a run first, and keyed by what it resolved to: the same
     * files share one loaded model whatever named them, and other files never lease another's load.
     *
     * @throws UnknownModelException    when models load only when told to, for a model not wholly on disk
     * @throws IllegalArgumentException as {@link LocalModels#find(Resolved)} throws it
     * @throws GateRefusedException     as the gate refuses it
     */
    public Found forCall(Resolved model) {
        Gating g = gating();
        return g.gate() == null ? models.find(fetchable(model)) : decideAndFind(g, fetchable(model), Gate.Kind.RUN, true);
    }

    /**
     * The files of a catalogue set a call runs beside its model, resolved ({@link LocalModels#resolveCompanion}) as
     * {@link #resolveForCall} resolves a model, and as {@link #companionForCall(String, ModelSet.Kind)} finds them.
     *
     * @throws UnknownModelException as {@link LocalModels#resolveCompanion} throws it
     */
    public Resolved resolveCompanionForCall(String id, ModelSet.Kind kind) {
        return models.resolveCompanion(id, kind, settings.loading() != Loading.EXPLICIT);
    }

    /**
     * The files {@link #resolveCompanionForCall} resolved, by role, those not on disk downloaded first and checked
     * against what was resolved ({@link LocalModels#files(Resolved)}); when models load only when told to, only if they
     * are on disk already, as {@link #forCall(Resolved)} finds a model.
     *
     * @throws UnknownModelException when models load only when told to, for files not all on disk
     */
    public Map<String, Path> companionForCall(Resolved companion) {
        Gating g = gating();
        if (g.gate() == null) return models.files(fetchable(companion));
        Map<Path, Pinned> before = before(fetchable(companion));
        decide(g.gate(), companion, Gate.Kind.RUN);
        Map<String, Path> files = models.files(companion);
        Resolved on = onDisk(g.gate(), companion, Gate.Kind.RUN, files);
        same(on, before, pins(on, files));   // what is given is what was decided on
        return files;
    }

    /**
     * Files a call runs beside its model, as {@link #groupForCall} gives them: by role, and {@code check}, which its
     * caller runs just before its engine opens them, refusing ({@link GateRefusedException}) a file that isn't the one
     * decided on any more; nothing without a gate.
     */
    public record Beside(Map<String, Path> files, Runnable check) {}

    /**
     * The files of a catalogue set's optional group that a call runs beside its model ({@link ModelSet#group}: an
     * image set's prompt upsampler), which its caller found on disk ({@code found}, by role): never downloaded for a
     * call. Without a gate, {@code found} as it is, with nothing to check. With one, the group resolved from the disk
     * ({@link LocalModels#resolveGroup}), decided on as files run beside a model ({@link Gate.Kind#RUN}, no use), each
     * pinned to its contents, and given as decided on, with a check that each is still the file decided on, as a lease
     * checks a model's files.
     *
     * @throws GateRefusedException     as the gate refuses them, or for a file changed while they were decided on
     * @throws UnknownModelException    with a gate, for a group not all on disk
     * @throws IllegalArgumentException with a gate, for an id that is no catalogue set with the group
     */
    public Beside groupForCall(String id, String group, Map<String, Path> found) {
        Gating g = gating();
        if (g.gate() == null) return new Beside(found, () -> {});
        Resolved r = models.resolveGroup(id, group);
        Map<Path, Pinned> before = before(r);
        decide(g.gate(), r, Gate.Kind.RUN);
        Map<String, Path> files = models.files(r);   // all on disk: nothing downloads
        Decided d = new Decided(r, same(r, before, pins(r, files)));
        return new Beside(files, () -> check(d));
    }

    /**
     * {@code f}, found for a call ({@link #forCall}), with {@code file} in {@code role} in place of its own
     * ({@link Found#withFile}: an image set with another text encoder). Without a gate, as {@link Found#withFile} gives
     * it. With one, the file is decided on first, as a file run beside the model ({@link Gate.Kind#RUN}, no use), before
     * anything reads it, and pinned to its contents with the model's other files: its key in the pool has its contents
     * as well as its path ({@link LocalModels#variantKey(String, String, Path, String)}), so the file rewritten where it
     * is loads anew, and its lease is checked against what was decided here.
     *
     * @throws GateRefusedException  as the gate refuses the file, for a model no decision found, or for a file changed
     *                               while it was decided on
     * @throws IllegalStateException for a role this model has no file in
     * @throws java.io.UncheckedIOException when the file's real path can't be read (it is gone)
     */
    public Found withFile(Found f, String role, Path file) {
        Gating g = gating();
        Found v = f.withFile(role, file);
        if (g.gate() == null) return v;
        Decided base;
        synchronized (decided) { base = decided.get(f); }
        if (base == null) throw notDecided(f);
        Path real = v.files().get(role);
        Resolved beside = models.resolveFile(role, real);
        Map<Path, Pinned> before = before(beside);
        decide(g.gate(), beside, Gate.Kind.RUN);
        Map<Path, Pinned> pinned = same(beside, before, pins(beside, Map.of(role, real)));
        Pinned p = pinned.get(real);
        Found keyed = new Found(LocalModels.variantKey(f.key(), role, p.real(), p.sha256()), v.id(), v.use(), v.files(),
                v.set());
        synchronized (decided) {   // kept only with the model's own decision still held
            Decided now = decided.get(f);
            if (now == null) throw notDecided(f);   // pruned meanwhile: a call finds it again
            Map<Path, Pinned> files = new LinkedHashMap<>(now.files());
            files.remove(f.files().get(role));
            files.putAll(pinned);
            decided.put(keyed, new Decided(now.model(), files));
            prune();
            return keyed;
        }
    }

    /** What was resolved, refused when models load only when told to and it isn't wholly on disk: a call downloads nothing then. */
    private Resolved fetchable(Resolved r) {
        if (settings.loading() == Loading.EXPLICIT) models.requireOnDisk(r);
        return r;
    }

    /**
     * How a call leases the model {@link #forCall} gave it: loaded on demand ({@link ModelPool.Admission#ON_DEMAND}),
     * or, when models load only when told to, only if it is loaded already ({@link ModelPool.Admission#EXISTING}), so
     * that a model unloaded since it was found isn't loaded again by the call.
     */
    public ModelPool.Admission callAdmission() {
        return settings.loading() == Loading.EXPLICIT ? ModelPool.Admission.EXISTING : ModelPool.Admission.ON_DEMAND;
    }

    /**
     * The models its host keeps pinned, by id ({@link Found#id}), even when not pinned now: Fornax4j Server's saved
     * pins, one kept from a start that couldn't honour it. A call that leases one, where calls load models
     * ({@link Loading#ON_REQUEST}), pins it first ({@link #pinsOnCall}), downloaded first if need be: its load is a pin,
     * held to the pin cap and the budget, making room as any load does, and a pin that fails those fails the call. With a gate, the pin is
     * decided as the call's own unless its host decides it otherwise ({@link #savedPins(java.util.function.Predicate,
     * java.util.function.ToIntFunction, java.util.function.BiPredicate)}). None unless set (in-process).
     */
    public void savedPins(java.util.function.Predicate<String> saved) { savedPins(saved, id -> 0); }

    /**
     * {@link #savedPins(java.util.function.Predicate)}, with the context each was pinned with ({@code contextSize}, by
     * id; 0 for none): a load of such a model without a size of its own, a call's or the listing's, gets that one
     * ({@link #context}).
     */
    public void savedPins(java.util.function.Predicate<String> saved,
            java.util.function.ToIntFunction<String> contextSize) {
        this.savedPinned = Objects.requireNonNull(saved, "saved");
        this.savedContext = Objects.requireNonNull(contextSize, "contextSize");
    }

    /**
     * {@link #savedPins(java.util.function.Predicate, java.util.function.ToIntFunction)}, with how a call's pin of such
     * a model is decided ({@link #pinsOnCall}): the pin is its host's setting being carried out, not the caller's choice,
     * so the host may decide it as its own work. {@code decided} is given the model's id ({@link Found#id}) and the
     * decision ({@link Gate.Kind#PIN} on the model, by the gate) on the call's thread, to run as it likes (with its own {@link org.fornax4j.internal.CallScope}
     * bound, say), and answers whether the model is pinned: true once the decision has let it through, false for a pin
     * not applied (one the gate refused), when the call loads the model without pinning it. What it throws fails the call. The
     * call's own use of the model is decided as the caller's, as ever. By default the decision is the call's own, and
     * a refusal fails the call.
     */
    public void savedPins(java.util.function.Predicate<String> saved,
            java.util.function.ToIntFunction<String> contextSize,
            java.util.function.BiPredicate<String, Runnable> decided) {
        Objects.requireNonNull(saved, "saved");
        Objects.requireNonNull(contextSize, "contextSize");
        this.savedPinDecided = Objects.requireNonNull(decided, "decided");
        savedPins(saved, contextSize);
    }

    /**
     * Whether a call pins the model {@link #forCall} gave it before it leases it ({@link #savedPins}): the one place
     * a call's load becomes a pin, so that every call, whatever it is for, loads such a model alike. Decided on each
     * such call that would pin it, as its host has it decided ({@link #savedPins(java.util.function.Predicate,
     * java.util.function.ToIntFunction, java.util.function.BiPredicate)}): false for a pin not applied, which the call's
     * load is then not, and which the next such call decides again; and false, with nothing decided, for a model
     * pinned, loaded and well already, which a pin would leave as it is.
     */
    public boolean pinsOnCall(Found f) {
        if (settings.loading() != Loading.ON_REQUEST || !savedPinned.test(f.id())) return false;
        ModelPool.Entry e = entry(f.key());
        if (e != null && e.pinned() && e.loaded() && !pool.failed(poolKey(f.key()))) return false;
        return savedPinDecided.test(f.id(), () -> decideFor(f, Gate.Kind.PIN));
    }

    /**
     * How {@code name}'s models are leased for {@code use}: by the first provider registered for it that runs its
     * catalogue set's engine; or {@link #warm}'s refusal if no provider here runs it.
     */
    private Leases leases(String name, Capability use) {
        String engine = ModelCatalog.byName(name).map(ModelSet::engine).orElse(null);
        for (Registered r : leases.getOrDefault(use, List.of()))
            if (r.runs(engine)) return r.leases();
        if (engine != null && leases.containsKey(use))   // the use is run here, by another engine than this set's
            throw new IllegalStateException(name + " runs on " + engine + ", which no engine module here has");
        throw new IllegalStateException(name + " is for " + use.name().toLowerCase(Locale.ROOT) + ", which no engine module here runs");
    }

    /**
     * What the model by this name would claim of the budget if loaded for {@code use}, and its files' bytes, as its
     * use's provider sizes a load ({@link Leases#sizeBytes(Found, Context)}), so that a client's "won't fit" agrees with
     * a load's refusal (a catalogue set by the provider for its engine, as a load is), with the context a load without
     * a size would give it ({@link #context}); for a model loaded, what it was sized at, with the context it was loaded
     * with, unless its files have changed since. Only a model wholly on disk is sized ({@link LocalModels#onDiskWithFiles},
     * found as a load finds it): nothing is downloaded or loaded, and the Hub isn't asked. {@link Sizes#UNKNOWN} for
     * one that isn't (a download under way, a catalogue model not pulled), one no provider here runs, or one that can't
     * be sized (a file gone since it was found, a header the engine can't read, its library missing): a listing leaves
     * out what it can't say rather than fail or guess.
     */
    public Sizes sizes(String id, Capability use) {
        if (!leases.containsKey(use)) return Sizes.UNKNOWN;
        try {
            Found f = informed(id, use);
            // by the provider a load goes to: for a catalogue set, the one that runs its engine ({@link #leases})
            return f == null ? Sizes.UNKNOWN
                    : new Sizes(leases(f.id(), use).sizeBytes(f, contextNow(f)), LocalModels.diskBytes(f));
        } catch (GateRefusedException e) { throw e;   // refused: not "not known"
        } catch (RuntimeException | LinkageError e) {   // LinkageError: the engine's library, for a header, isn't here
            return Sizes.UNKNOWN;
        }
    }

    /**
     * A speech model's own voices, as its provider reads them from its files without loading it
     * ({@link Leases#voices}): what a listing gives, in-process and from a Fornax4j Server. As for {@link #sizes}, only
     * for a model wholly on disk, found as a load finds it, that a provider here runs; nothing is downloaded or loaded.
     * Empty for any other, and for one whose files can't be read (a file gone since it was found, a damaged header):
     * a listing leaves out what it can't say rather than fail or guess.
     */
    public List<Voice> voices(String id, Capability use) {
        if (!leases.containsKey(use)) return List.of();
        try {
            Found f = informed(id, use);
            return f == null ? List.of() : List.copyOf(leases(f.id(), use).voices(f));
        } catch (GateRefusedException e) { throw e;   // refused: not "none"
        } catch (RuntimeException | LinkageError e) {   // as sizes: what can't be read is not known
            return List.of();
        }
    }

    /**
     * The model's contexts as a listing gives them ({@link Contexts}): the one it was loaded with, if it is loaded or
     * loading, else the one a load without a size would give it now ({@link #context}), as its provider says a model
     * loaded with it has it ({@link Leases#contextLength}); and its trained window. Only for a language, embedding or
     * reranking model wholly on disk, as {@link #sizes} says its sizes: {@link Contexts#UNKNOWN} for any other, and -1
     * for what its header doesn't say.
     */
    public Contexts contexts(String id, Capability use) { return contexts(id, use, this::contextNow); }

    /**
     * The {@link Contexts#contextLength} a load of the model without a size, and without a saved pin's, would give it
     * ({@link #defaultContext}), as {@link #contexts} lists one: what a host compares a model's listed context with, to
     * remember with a pin only a size chosen for it. -1 as {@link #contexts} has it.
     */
    public int defaultContextLength(String id, Capability use) {
        return contexts(id, use, this::defaultContext).contextLength();
    }

    private Contexts contexts(String id, Capability use, java.util.function.Function<Found, Context> context) {
        if (!CONTEXT_USES.contains(use) || !leases.containsKey(use)) return Contexts.UNKNOWN;
        try {
            Found f = informed(id, use);
            if (f == null) return Contexts.UNKNOWN;
            int window = window(f), size = context.apply(f).size();
            int has = size > 0 ? leases(f.id(), use).contextLength(f, size) : 0;
            return new Contexts(has > 0 ? has : -1, window > 0 ? window : -1);
        } catch (GateRefusedException e) { throw e;   // refused: not "not known"
        } catch (RuntimeException e) {
            return Contexts.UNKNOWN;
        }
    }

    // ---- the gate ----

    /** How many decisions are kept now: for tests. */
    int decisionsHeld() { synchronized (decided) { return decided.size(); } }

    /** How many keys by contents, contents by key, and names sharing a key are kept ({@link #keyed}): for tests. */
    List<Integer> keysHeld() { synchronized (decided) { return List.of(keys.size(), identities.size(), shared.size()); } }

    /** How many downloads' decisions are kept ({@link #downloading}): for tests. */
    int downloadDecisionsHeld() { return downloading.size(); }

    /**
     * What a decision let be leased: the model decided on, and each file that loads for it (a split GGUF's later files
     * among them) by the path it is opened by, with what {@link #admit} checks it against.
     */
    private record Decided(Resolved model, Map<Path, Pinned> files) {}

    /** The gate set ({@link #gate(Gate)}), null for none. */
    private record Gating(Gate gate) {}

    /** No gate set, and nothing asked of the runtime yet: a gate may still be set. Told apart from {@link #NONE} by identity. */
    private static final Gating UNSET = new Gating(null);
    /** No gate, for good: the runtime was asked something before one was set. */
    private static final Gating NONE = new Gating(null);

    /**
     * A file as it was decided on: its real path then, and the SHA-256 it has ({@link Resolved.File#contentId()});
     * {@code always}, hashed again at every lease (kept by {@link FileHashes} while the file is unchanged), for any file
     * but a blob of the Hub cache, named for its SHA-256, which is checked by where its path leads.
     */
    private record Pinned(Path real, String sha256, boolean always) {}

    /** {@code kind} decided on {@code model} by {@code g}, any failure of its a refusal. */
    private static void decide(Gate g, Resolved model, Gate.Kind kind) {
        try { g.check(model, kind); }
        catch (GateRefusedException e) { throw e; }
        catch (RuntimeException e) { throw new GateRefusedException(model, kind, e); }
    }

    /**
     * {@code kind} decided on {@code r}, then the model found with the files resolved ({@link LocalModels#find(Resolved)},
     * downloading those not on disk; decided on again once on disk where a file had no SHA-256 before: {@link #onDisk}),
     * each file that loads pinned to its contents ({@link #pins}: those on disk already, before the decision, so that
     * what the gate decided on is what is pinned, {@link #same}), under its contents' key ({@link #keyed}); and, if a
     * lease follows, kept as what was decided ({@link #decided}).
     */
    private Found decideAndFind(Gating g, Resolved r, Gate.Kind kind, boolean leases) {
        Map<Path, Pinned> before = before(r);
        decide(g.gate(), r, kind);
        Found f = models.find(r);
        Map<String, Path> at = loadsFrom(f, r);
        Resolved on = onDisk(g.gate(), r, kind, at);
        Map<Path, Pinned> pins = same(on, before, pins(on, at));
        StringBuilder identity = new StringBuilder(f.use().toString());
        on.files().forEach(x -> identity.append(' ').append(x.role()).append('=').append(pins.get(at.get(x.role())).sha256()));
        synchronized (decided) {
            Found k = keyed(f, identity.toString(), leases);
            if (leases) {
                decided.put(k, new Decided(on, pins));
                prune();
            }
            return k;
        }
    }

    /** {@code r}'s files pinned ({@link #pins}) before the decision on it, if all are on disk; else none. */
    private Map<Path, Pinned> before(Resolved r) {
        if (!r.onDisk()) return Map.of();
        Map<String, Path> at = new LinkedHashMap<>();
        r.files().forEach(x -> at.put(x.role(), x.onDisk().orElseThrow()));
        return pins(r, at);
    }

    /**
     * {@code after}, once each file pinned {@code before} the decision has the SHA-256 it had then: a file rewritten
     * while it was decided on is refused, not pinned to contents no decision saw.
     */
    private static Map<Path, Pinned> same(Resolved r, Map<Path, Pinned> before, Map<Path, Pinned> after) {
        before.forEach((p, pin) -> {
            Pinned now = after.get(p);
            if (now == null || !now.sha256().equals(pin.sha256())) throw changed(r, p);
        });
        return after;
    }

    /**
     * Where each file of {@code r} loads from, by role: the model found's own files, and a split GGUF's later files
     * beside its first, by name, where its engine opens them.
     */
    private static Map<String, Path> loadsFrom(Found f, Resolved r) {
        Map<String, Path> at = new LinkedHashMap<>();
        Path main = f.files().get(r.files().getFirst().role());
        for (Resolved.File file : r.files()) {
            Path p = f.files().get(file.role());
            at.put(file.role(), p != null ? p : main.resolveSibling(Path.of(file.path().orElse(file.role())).getFileName()));
        }
        return at;
    }

    /**
     * {@code r} with each file downloaded since it was resolved on disk, where {@code at} has it; decided on again, before
     * any is opened, when one of them had no SHA-256 until then (a file the Hub keeps in git: decided on before by its
     * repo, commit and path), so that a rule on contents ({@link Resolved.File#contentId()}) holds for it too.
     */
    private static Resolved onDisk(Gate g, Resolved r, Gate.Kind kind, Map<String, Path> at) {
        if (r.onDisk()) return r;
        Resolved now = r.downloaded(at);
        if (r.files().stream().anyMatch(x -> x.contentId().isEmpty())) decide(g, now, kind);
        return now;
    }

    /**
     * Each file of {@code r}, all on disk, by the path it loads from: its contents' SHA-256 ({@link Resolved.File#sha256()},
     * which checks a git-kept file's git hash, and a copy's bytes against its id, in the read), and, for a file whose
     * SHA-256 was known without reading it but that isn't the blob named for it, its bytes checked against that SHA-256.
     *
     * @throws GateRefusedException for a file that isn't what was resolved: changed since
     */
    private Map<Path, Pinned> pins(Resolved r, Map<String, Path> at) {
        Map<Path, Pinned> out = new LinkedHashMap<>();
        for (Resolved.File file : r.files()) {
            Path p = at.get(file.role());
            String sha;
            try { sha = file.sha256().orElseThrow(); }
            catch (java.io.UncheckedIOException e) {
                if (e.getCause() instanceof HubException h && h.reason() == HubException.Reason.CHECKSUM_MISMATCH)
                    throw changed(r, p);
                throw e;
            }
            Path real = real(p);
            boolean blob = sha.equals(file.knownSha256()) && real.getFileName().toString().equals(sha);
            if (!blob && !models.hashes().sha256(p).equals(sha)) throw changed(r, p);
            out.put(p, new Pinned(real, sha, !blob));
        }
        return out;
    }

    /** {@link #warm}'s find of a model it was started with: decided on as a load first, where there is a gate. */
    private Found warmFind(String name, Capability use) {
        Gating g = gating();
        return g.gate() == null ? models.find(name, use, true)
                : decideAndFind(g, models.resolve(name, use, true), Gate.Kind.LOAD, true);
    }

    /**
     * With a gate, {@code kind} decided again on what the model found was decided on when it was found: a host's
     * {@link #load(Found)} and {@link #pin(Found)}, and a call's pin ({@link #pinsOnCall}). A model no decision found
     * is refused.
     */
    private void decideFor(Found f, Gate.Kind kind) {
        Gate g = gating().gate();
        if (g == null) return;
        Decided d;
        synchronized (decided) { d = decided.get(f); }
        if (d == null) throw notDecided(f);
        decide(g, d.model(), kind);
    }

    /**
     * The model by this name, with its files, if they are on disk, for what they say of it to be read (its sizes, voices,
     * contexts, facts, its GGUF's header): without a gate, as {@link LocalModels#onDiskWithFiles} finds it; with one,
     * resolved, INFO decided on it, and found with exactly the files decided on, each checked as a lease checks it
     * ({@link #same}): null where it can't be resolved, or isn't wholly on disk, and so has nothing to say of it.
     *
     * @throws GateRefusedException as the gate refuses it, or for a file changed while it was decided on
     */
    private Found informed(String id, Capability use) {
        Gating g = gating();
        if (g.gate() == null) return models.onDiskWithFiles(id, use).orElse(null);
        Resolved r;
        Map<Path, Pinned> before;
        try {
            r = models.resolve(id, use, false);
            if (!r.onDisk()) return null;
            before = before(r);
        } catch (GateRefusedException e) { throw e;
        } catch (RuntimeException e) { return null; }
        decide(g.gate(), r, Gate.Kind.INFO);
        same(r, before, before(r));
        return models.foundOnDisk(r);
    }

    /**
     * Whether what the pool holds under this pool key may be told of: with a gate, INFO decided on the model as it was
     * decided on when it was found (the model kept for the key, as it was resolved, by the name the key is told by,
     * {@link NoRoomException#told}), so that the answer doesn't hang on its files still being there; true without a
     * gate. For a host that names the pool's models to a caller beyond what it asked for (a refusal's holders): false
     * where no model is kept for the key, so that a model is told of only when the gate has said it may be.
     *
     * @throws GateRefusedException as the gate refuses it, or fails to decide
     */
    public boolean mayInform(String poolKey) {
        Gate g = gating().gate();
        if (g == null) return true;
        String id = NoRoomException.id(LocalModels.variantOf(poolKey));
        Resolved r;
        synchronized (decided) {
            r = decided.entrySet().stream().filter(d -> d.getKey().key().equals(poolKey) && d.getKey().id().equals(id))
                    .map(d -> d.getValue().model()).findFirst().orElse(null);
        }
        if (r == null) return false;
        decide(g, r, Gate.Kind.INFO);
        return true;
    }

    /**
     * What gives, for each load's report, what tells whether it may name a model the load unloaded to the call's
     * caller, by its pool key: by default, {@link #mayInform}, a gate's refusal or failure to decide a no
     * ({@link #reportsUnloaded}).
     */
    private volatile java.util.function.Supplier<? extends java.util.function.Predicate<String>> tellsUnloaded =
            () -> this::mayInform;

    /**
     * Sets what gives, for each load's report ({@link #report}), what tells whether it may name a model the load
     * unloaded to the caller of the call bound on the thread, by its pool key: a host that keeps its own account of what
     * its callers may know of (Fornax4j Server, as its errors name holders), so that a report names the models a refusal
     * would. Asked once a report, on the call's thread, and only for a load that unloaded something; the predicate it
     * gives is asked of each model in the order unloaded, so that one that stops deciding after a failure (a policy that
     * is down) holds the load up once, not once a model. A model it says no to is left out; once it throws, so are the
     * rest, unasked. By default {@link #mayInform}: every model without a gate.
     */
    public void reportsUnloaded(java.util.function.Supplier<? extends java.util.function.Predicate<String>> perReport) {
        this.tellsUnloaded = Objects.requireNonNull(perReport, "perReport");
    }

    /**
     * The report of a load the pool has begun for the model {@code id} ({@link ModelPool.Loading}), as fornax-api's
     * callers are told it, in-process and by a server alike: the models it unloaded by id ({@link NoRoomException#told}
     * names them so), a variant by the model it is a variant of, and two of the same model as one, its bytes summed;
     * those its caller may not know of left out ({@link #reportsUnloaded}). The one place a pool's load becomes a
     * {@link org.fornax4j.api.LoadReport}, for every request that loads.
     */
    public org.fornax4j.api.LoadReport report(String id, ModelPool.Loading loading) {
        Map<String, org.fornax4j.api.LoadReport.Unloaded> byId = new LinkedHashMap<>();
        java.util.function.Predicate<String> tells = null;
        for (ModelPool.Unloaded u : loading.unloaded()) {
            boolean told;
            try {
                if (tells == null) tells = tellsUnloaded.get();
                told = tells.test(u.key());
            } catch (RuntimeException e) {
                break;   // what can't be decided isn't told, nor anything after it: each would wait as long
            }
            if (!told) continue;
            String model = NoRoomException.id(LocalModels.variantOf(u.key()));
            byId.merge(model, new org.fornax4j.api.LoadReport.Unloaded(model, u.bytes(), u.lastLoad()),
                    (a, b) -> new org.fornax4j.api.LoadReport.Unloaded(model, a.bytes() + b.bytes(),
                            a.reload() != null ? a.reload() : b.reload()));
        }
        return new org.fornax4j.api.LoadReport(id, List.copyOf(byId.values()), loading.expectedLoad());
    }

    /** {@link LocalModels#gguf} with a gate: the GGUF of the files {@link #informed} decided on, or empty. */
    private Optional<Path> readable(String id, Capability use) {
        if (gating.get().gate() == null) return models.onDiskGguf(id, use);   // no gate (yet): no use, as without one
        Found f = informed(id, use);
        if (f == null) return Optional.empty();
        return Optional.ofNullable(f.set() == null ? f.files().values().iterator().next() : f.files().get("gguf"));
    }

    /**
     * The model to unload or unpin, decided on as what it resolves to on disk; or, gone from disk while in memory, as
     * what it was decided on when it was found. Keyed by its name, as the unload takes every model of the name.
     */
    private Found releasing(Gating g, String name, Capability use, LocalProvider.Action action) {
        Found f = inMemoryOrDownloaded(name, use);
        Resolved r;
        try { r = models.resolve(name, use, false); }
        catch (RuntimeException e) {
            String key = poolKey(f.key());
            synchronized (decided) {
                r = decided.entrySet().stream().filter(d -> d.getKey().key().equals(key)).map(d -> d.getValue().model())
                        .findFirst().orElseThrow(() -> e);
            }
        }
        Gate.Kind kind = action == LocalProvider.Action.UNLOAD ? Gate.Kind.UNLOAD : Gate.Kind.UNPIN;
        decide(g.gate(), r, kind);
        return f;
    }

    /**
     * The model found, under the pool key of its contents ({@code identity}: its use and each file's SHA-256): the key
     * of the first name it was found by, so that two names for the same files share one loaded model (the other name
     * then lists and unloads it by that key: {@link #poolKey}); and for a name found before for other contents (a new
     * commit, a file rewritten), a key of its own after the name's ({@link LocalModels#VARIANT}), so that it never
     * leases the older load. Only with a gate: without, a model is keyed by its name, as it always was. Kept only if
     * {@code keep} (a lease follows): else the keys are looked up, and a key not there yet is worked out as it would be
     * and not kept, the key the name leads to left as it is (an estimate's, which leases nothing). Under
     * {@link #decided}'s lock.
     */
    private Found keyed(Found f, String identity, boolean keep) {
        String key;
        if (keep) {
            key = keys.computeIfAbsent(identity, i -> {
                String k = identities.putIfAbsent(f.key(), i) == null ? f.key()
                        : f.key() + LocalModels.VARIANT + "content " + contents.incrementAndGet() + ")";
                identities.putIfAbsent(k, i);
                return k;
            });
            if (key.equals(f.key())) shared.remove(f.key());
            else shared.put(f.key(), key);
        } else {
            key = keys.get(identity);
            if (key == null)   // contents no key has: the name's own key if no contents have it, else one nothing has
                key = !identities.containsKey(f.key()) ? f.key() : f.key() + LocalModels.VARIANT + "content not kept)";
        }
        return key.equals(f.key()) ? f : new Found(key, f.id(), f.use(), f.files(), f.set());
    }

    /**
     * The pool key a model's own key ({@link LocalModels#key}) leads to: with a gate, the key of the contents its name
     * was last found with ({@link #keyed}), which another name may have loaded; else, and without a gate, the key itself.
     * What a host looks a model up in the pool by ({@link ModelPool#entries}), to find the one its name shares.
     */
    public String poolKey(String key) {
        synchronized (decided) { return shared.getOrDefault(key, key); }
    }

    /**
     * Keeps what is kept of decisions bounded, under {@link #decided}'s lock: past {@link #decisionsKept}, those of
     * models not in the pool go first, the least recently used first (a model found and not leased since is found again
     * by its next call); past twice as many, any. The keys, and names sharing them, go with the last decision and pool
     * entry that holds them.
     */
    private void prune() {
        if (decided.size() <= decisionsKept) return;
        Set<String> live = new java.util.HashSet<>();
        pool.entries().forEach(e -> live.add(e.key()));
        for (var it = decided.keySet().iterator(); decided.size() > decisionsKept && it.hasNext(); )
            if (!live.contains(it.next().key())) it.remove();
        for (var it = decided.keySet().iterator(); decided.size() > 2 * decisionsKept && it.hasNext(); ) {
            it.next();
            it.remove();
        }
        Set<String> names = new java.util.HashSet<>();
        decided.keySet().forEach(x -> {
            live.add(x.key());
            names.add(LocalModels.key(x.use(), x.id()));
        });
        identities.keySet().retainAll(live);
        keys.values().retainAll(live);
        shared.values().retainAll(live);
        shared.keySet().retainAll(names);
    }

    /**
     * The lease's check ({@link LocalModels#admit}), of every lease and pin through {@link #models()}: a use, so that no
     * gate is set after it ({@link #gating()}). With a gate, the model was found for a decision here, or is a variant of
     * one ({@link #variant}), and each file that loads is the one decided on ({@link #check}); with none, nothing.
     *
     * @throws GateRefusedException for a model no decision found, or a file that isn't the one decided on
     */
    private Found admit(Found f) {
        Gate g = gating().gate();
        if (g == null) return f;
        Decided d;
        synchronized (decided) { d = decided.get(f); }
        Found leased = f;
        if (d == null) {
            Variant v = variant(g, f);
            if (v != null) {
                d = v.decided();
                leased = v.found();
            }
        }
        if (d == null) throw notDecided(f);
        check(d);
        return leased;
    }

    /**
     * Each file decided on is the one decided on still: by where its path leads, for a blob of the Hub cache, and by its
     * SHA-256 for any other, hashed again only if it has changed since (as {@link FileHashes} tells), as for a blob
     * whose path now leads elsewhere.
     */
    private void check(Decided d) {
        for (var e : d.files().entrySet()) {
            Pinned p = e.getValue();
            if (!p.always() && real(e.getKey()).equals(p.real())) continue;
            if (!models.hashes().sha256(e.getKey()).equals(p.sha256())) throw changed(d.model(), e.getKey());
        }
    }

    /** What {@link #variant} decided: the variant's files as pinned, and the variant as it is leased. */
    private record Variant(Decided decided, Found found) {}

    /**
     * What was decided for a variant of a model decided on ({@link Found#withFile}: an image set with another text
     * encoder): the file in place of the model's own decided on now by {@code g}, at this lease, as a file run beside the
     * model ({@link Gate.Kind#RUN}, no use), and pinned to its contents with the model's other files; with the variant
     * keyed by those contents too ({@link LocalModels#variantKey(String, String, Path, String)}), so that the file
     * rewritten where it is loads anew rather than lease the load of what it was. Null for no such model.
     */
    private Variant variant(Gate g, Found f) {
        int at = f.key().lastIndexOf(LocalModels.VARIANT);
        if (at < 0) return null;
        String base = f.key().substring(0, at);
        Found of = null;
        Decided d = null;
        synchronized (decided) {
            for (var e : decided.entrySet()) {
                Found b = e.getKey();
                if (b.key().equals(base) && b.id().equals(f.id()) && b.files().keySet().equals(f.files().keySet())
                        && b.files().entrySet().stream().filter(x -> !x.getValue().equals(f.files().get(x.getKey()))).count() == 1) {
                    of = b;
                    d = e.getValue();
                    break;
                }
            }
        }
        if (d == null) return null;
        Found model = of;
        String role = f.files().keySet().stream().filter(k -> !model.files().get(k).equals(f.files().get(k))).findFirst().orElseThrow();
        Path file = f.files().get(role);
        Resolved beside = models.resolveFile(role, file);
        decide(g, beside, Gate.Kind.RUN);
        Map<Path, Pinned> pinned = pins(beside, Map.of(role, file));
        Map<Path, Pinned> files = new LinkedHashMap<>(d.files());
        files.remove(model.files().get(role));
        files.putAll(pinned);
        Pinned p = pinned.get(file);
        return new Variant(new Decided(d.model(), files), new Found(LocalModels.variantKey(base, role, p.real(), p.sha256()),
                f.id(), f.use(), f.files(), f.set()));
    }

    private static GateRefusedException notDecided(Found f) {
        return new GateRefusedException(null, null, f.id() + " wasn't found for a decision here: find it through the "
                + "runtime (a call, forCall, manage) before it is leased");
    }

    private static GateRefusedException changed(Resolved r, Path file) {
        return new GateRefusedException(r, null, r.name() + ": " + file + " isn't the file decided on: it has changed since");
    }

    private static Path real(Path p) {
        try { return p.toRealPath(); }
        catch (IOException e) { throw new java.io.UncheckedIOException(p + ": " + e.getMessage(), e); }
    }

    /** Unloads every model, once the calls holding them (which their providers stopped) give them back. */
    @Override public void close() {
        downloads.close();
        executor.shutdownNow();
        pool.close();
    }

    /**
     * {@link #close()}, but waiting at most {@code timeout} for the calls and loads under way
     * ({@link ModelPool#close(Duration)}): for a server about to exit.
     *
     * @return the models still loading or in use when the time ran out; empty when every model was unloaded
     */
    public List<ModelPool.Entry> close(Duration timeout) {
        downloads.close();
        executor.shutdownNow();
        return pool.close(timeout);
    }

    // ---- downloads asked for ----

    /**
     * Downloads the model a name names into its hub's cache, in the background, without loading it ({@link Downloads}):
     * a catalogue alias, an embedding model known by name, or an {@code org/name[@revision][:TAG]} reference, by
     * {@code fornax pull}'s rules ({@link LocalModels#downloadable}); or joins its download under way. Once on disk, the
     * model is served as if this were started with it ({@link LocalModels#requested}), downloads allowed or not: asking
     * is the consent a request that quietly fetched a model wouldn't have. With a {@link Gate}, decided on first, and
     * downloaded at the commit and files decided on ({@link LocalModels#pinned}): a file the Hub gives with another hash
     * by then is refused ({@link HubException} of {@code CHECKSUM_MISMATCH}), as is a download under way of other files.
     *
     * @return the download, or null when the model is on disk already (and is served from now on)
     * @throws IllegalArgumentException for a path or a URL
     * @throws UnknownModelException    for a name that names no model, or a reference that isn't on the Hub
     * @throws IOException              as the hub's plan throws: {@link HubException} for too little disk
     *                                  ({@code DISK_SPACE}), a gated repo, offline
     * @throws java.io.UncheckedIOException with a gate, when the Hub or the disk fails resolving it for the gate
     * @throws GateRefusedException     as the gate refuses it
     */
    public Downloads.Download download(String name) throws IOException {
        ModelSet set = models.downloadable(name);
        Gate g = gating().gate();
        Resolved r = null;
        if (g != null) {
            r = models.resolveDownload(set, models.use(name));
            decide(g, r, Gate.Kind.DOWNLOAD);
            set = models.pinned(r);   // the commit and files decided on, however the name's revision moves since
        }
        // served once on disk, before the download ends: a client following it never finds the model gone in between
        Downloads.Download d = downloads.start(set, settings.hub(), s -> requested(s.id()));
        if (d == null) requested(set.id());
        else if (g != null && !d.set().equals(set))   // joined one under way, of other files than those decided on
            throw new GateRefusedException(r, Gate.Kind.DOWNLOAD, name + " is being downloaded already, at other files "
                    + "than those decided on");
        if (g != null && d != null) {   // kept while Downloads keeps the download: under way, or failed
            downloading.keySet().removeIf(id -> downloads.status(id).isEmpty());
            downloading.put(set.id(), r);
        }
        return d;
    }

    /**
     * Serves a model on disk as one downloaded here when asked ({@link LocalModels#requested}): requests may name it,
     * and it is listed, downloads allowed or not; then tells its host ({@link #onRequested}), which may keep it for its
     * next start, as Fornax4j Server keeps a model named by reference in its data directory. What {@link #download}
     * does once its model is on disk, and what a host does for a model it kept, or one loaded by its own route.
     */
    public void requested(String id) {
        models.requested(id);
        onRequested.accept(id.strip());
    }

    /**
     * Who is told of each model served as requested ({@link #requested}), after it is: from a download's thread for one
     * that just finished, so it must not throw or block for long. One listener, the last set; none unless set (in-process).
     */
    public void onRequested(Consumer<String> listener) { this.onRequested = Objects.requireNonNull(listener, "listener"); }

    /**
     * The id a download of this name goes by ({@link #download}'s set's), without asking the Hub: a catalogue alias's
     * set's id, an embedding model's name, a fine-tune's reference with its base's id (as its set's id has it), a
     * reference as written canonically; else the name.
     */
    public String downloadId(String name) {
        String n = name.strip();
        var alias = ModelCatalog.byName(n);
        if (alias.isPresent()) return alias.get().id();
        var tune = FineTuneRef.tryParse(n);
        if (tune.isPresent()) return ModelCatalog.byName(tune.get().base()).map(b -> tune.get().withBase(b.id()).toString()).orElse(n);
        if (settings.embeddings().keySet().stream().anyMatch(n::equalsIgnoreCase)) return models.canonical(n, Capability.EMBEDDING);
        return ModelRef.tryParse(n).map(ModelRef::toString).orElse(n);
    }

    /**
     * Cancels the download of this id under way ({@link Downloads#cancel}), as a host's cancel and fornax-api's
     * {@code Download.cancel} ask; with a gate, decided on first, as what a download of the id fetches: what its
     * {@link #download} was decided on, without asking the Hub; else (a download it no longer keeps) what the id names
     * now, resolved as {@link #download} resolves it.
     *
     * @return the download cancelled; empty for none under way
     * @throws IOException as {@link #download} throws it, resolving what the id names for the gate; an
     *                     {@link java.io.UncheckedIOException} for the Hub or the disk failing then, as there
     */
    public Optional<Downloads.Download> cancel(String id, boolean discardPartial) throws IOException {
        Gating g = gating();
        if (g.gate() != null) {
            Resolved r = downloading.get(id);   // before whether it is under way: one ending meanwhile is decided on so
            var active = downloads.active(id);
            if (r == null || active.isPresent() && !active.get().set().equals(models.pinned(r))) {
                ModelSet set = active.isPresent() ? active.get().set() : models.downloadable(id);
                r = models.resolveDownload(set, models.use(id), true);   // a cancel fetches nothing: the pins, not the Hub
            }
            decide(g.gate(), r, Gate.Kind.CANCEL);
        }
        return downloads.cancel(id, discardPartial);
    }

    /** The downloads asked for here: those under way, and the last failure of each that failed. */
    public Downloads downloads() { return downloads; }

    // ---- imports ----

    /**
     * Imports a model file the caller has on disk into its hub's cache ({@link FornaxHub#importFile}): a catalogue id,
     * or a pinned reference to one of the catalogue's files ({@link FornaxHub#importable}), whose pin alone says what
     * the file must be. Listed as the model's download while it places bytes, its failure kept as a download's is
     * ({@link Downloads#importing}). Once the cache has the model ({@code WRITTEN} or {@code PRESENT}), it is served as
     * one downloaded here is ({@link #requested}). With a {@link Gate}, decided on first, before the file is looked at,
     * as a download of it is ({@link Gate.Kind#DOWNLOAD}): it fills the cache as one does. Decided on the catalogue's
     * pins alone, never asking the Hub, so an offline machine imports too. Nothing is loaded.
     *
     * @throws IllegalArgumentException as {@link FornaxHub#importable} and {@link FornaxHub#importFile} refuse a name or
     *                                  a file
     * @throws IOException              as {@link FornaxHub#importFile} throws: {@link HubException} for bytes that
     *                                  aren't the catalogue's, a linked folder in the cache, or too little disk
     * @throws GateRefusedException     as the gate refuses it
     */
    public ImportResult importModel(String name, Path file) throws IOException {
        ModelSet set = settings.hub().importable(name);
        Gate g = gating().gate();
        if (g != null) decide(g, models.resolveDownload(set, models.use(set.id()), true), Gate.Kind.DOWNLOAD);   // the pins alone
        long size = -1;
        try { if (file != null && file.isAbsolute()) size = java.nio.file.Files.size(file); }
        catch (IOException e) { /* the import says what is wrong with it */ }
        ImportResult r = downloads.importing(set, settings.hub(), size, placed -> settings.hub().importFile(set, file, placed));
        if (r.outcome() == org.fornax4j.api.ModelImport.Outcome.WRITTEN || r.outcome() == org.fornax4j.api.ModelImport.Outcome.PRESENT)
            requested(set.id());
        return r;
    }
}
