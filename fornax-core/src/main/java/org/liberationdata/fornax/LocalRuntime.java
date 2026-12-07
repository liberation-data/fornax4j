package org.liberationdata.fornax;

import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.internal.WarmListener;

import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.HubException;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelRef;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.PullListener;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
 * <p>Internal plumbing for Fornax4j's own modules (the engine providers and the server), public only because they are
 * other modules; not an API for applications, and it may change in any release.
 */
public final class LocalRuntime implements AutoCloseable {

    /**
     * The embedding models known by name, each to its {@code org/name[@revision]:file} reference: fornax-llama's
     * {@code LlamaModel.Weights.QWEN3_EMBEDDING_0_6B} and {@code BGE_M3}, which a test there pins this to. Here rather
     * than in fornax-llama, as whichever provider makes the runtime first makes its {@link LocalModels}, and that need
     * not be llama's. bge-m3's is at the commit it was checked at, so a download is that file ({@link #EMBEDDING_SHA256}
     * has its hash). In this order, so lists and messages name them the same way every run.
     */
    public static final Map<String, String> EMBEDDINGS = embeddings();

    private static Map<String, String> embeddings() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("qwen3-embedding-0.6b", "Qwen/Qwen3-Embedding-0.6B-GGUF:Qwen3-Embedding-0.6B-Q8_0.gguf");
        m.put("bge-m3", "ggml-org/bge-m3-Q8_0-GGUF@9eba04c5d75ba5a1595e45de734d36bef4e5cb98:bge-m3-q8_0.gguf");
        return Collections.unmodifiableMap(m);
    }

    /**
     * The sha256 of each file {@link #EMBEDDINGS} pins to a commit, by its reference: its first download is checked
     * against it, and the same file under another commit of the repo (a snapshot that links to the blob of that hash)
     * is it too, as a catalogue file's is. By reference rather than by name, as the hash is the file's at that commit,
     * not whatever a caller calls bge-m3.
     */
    public static final Map<String, String> EMBEDDING_SHA256 = Map.of(EMBEDDINGS.get("bge-m3"),
            "aa473d51f451a22f0fcf39ba3330c14bed38a385712b1113440f69df4047a173");

    /**
     * How models are found and kept: one record, so a server states every choice once and the defaults are in one place.
     *
     * @param hub            where models are found and downloaded
     * @param budgetBytes    the pool's memory budget ({@link ModelPool})
     * @param pinCapBytes    the most the pinned models may take of it together ({@link ModelPool#pin}): from 0 to the
     *                       budget; half of it unless given
     * @param idleTimeout    how long an unused model stays loaded; null to keep it until the budget needs the room
     * @param contextSize    a language model's context in tokens, each slot's when it has several; 0 for the model's own
     * @param parallel       chat requests a language model takes at once: its slots, each with contextSize tokens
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
                           int parallel, List<String> models, boolean allowDownloads, Loading loading,
                           Map<String, String> embeddings, Map<String, String> embeddingSha256,
                           LocalModels.Wording wording, PullListener pulls, Consumer<String> log) {

        /** The context a language model gets by default: llama.cpp's chat default, as Fornax4j Server's. */
        public static final int DEFAULT_CONTEXT = 8192;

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
         * What {@code Fornax.open()}'s providers have always had, over this hub: the server's default budget and idle
         * timeout, an 8192-token context and one slot, no models of its own, downloads on first use (logged), the
         * known embedding models, and refusals worded for an application ({@link LocalModels.Wording#IN_PROCESS}).
         */
        public static Settings defaults(FornaxHub hub) {
            System.Logger logger = System.getLogger(LocalRuntime.class.getName());
            return new Settings(hub, ModelPool.DEFAULT_BUDGET_BYTES, ModelPool.DEFAULT_IDLE_TIMEOUT, DEFAULT_CONTEXT, 1,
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
    /**
     * For each use, how the providers that run it lease a model found for it, in the order registered: what
     * {@link #warm} loads with. A use has one provider but songs, whose sets two engines run ({@link #leases(Capability,
     * Set, Leases)}).
     */
    private final Map<Capability, List<Registered>> leases = new ConcurrentHashMap<>();

    /** A provider's way to lease a use's models, for the catalogue engines it runs: all of them when empty. */
    private record Registered(Set<String> engines, Leases leases) {
        boolean runs(String engine) { return engines.isEmpty() || engine == null || engines.contains(engine); }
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

        /** Pins the model ({@link ModelPool#pin}), loading it strictly first if it isn't; {@code loads} as for a lease. */
        void pin(Found f, LoadListener loads);

        /**
         * What loading the model claims of the pool's budget, as {@link #lease} and {@link #pin} size it
         * ({@link LocalModels#sizeBytes}), worked out without loading it: what {@link #sizes} lists.
         *
         * @throws RuntimeException as the provider's sizing fails: a file gone, a header it can't read
         */
        long sizeBytes(Found f);
    }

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
    public void leases(Capability use, Set<String> engines, Leases lease) {
        Objects.requireNonNull(use, "use");
        Objects.requireNonNull(lease, "lease");
        leases.computeIfAbsent(use, u -> new CopyOnWriteArrayList<>()).add(new Registered(Set.copyOf(engines), lease));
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
            try { f = models.find(name, use, true); }
            catch (IllegalArgumentException e) {
                // a reranker its name didn't say was one, refused for chat once fetched, or a model its name called a
                // reranker, refused for reranking: its header, read then, says what it is for
                Capability now = models.use(name);
                if (now == use) throw e;
                f = models.find(name, use = now, true);
            }
            // read from the file found, as the cache alone can't say which file a branch or tag (@main) names
            Path gguf = f.set() == null ? f.files().get("gguf") : null;
            if (gguf != null) {
                Capability now = models.reread(name, gguf);
                if (now != use) f = models.find(name, use = now, true);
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
     * Loads the model found unless it is loaded, as an explicit load ({@link ModelPool.Admission#STRICT}: nothing is
     * unloaded to make room for it), through its use's provider, and leaves it in the pool, logging "loaded ... in ...s"
     * if it loaded it. A load under way is waited for; a model loaded already isn't leased, so the requests running on
     * it aren't waited for. The model must be found with its files: this downloads nothing.
     *
     * @throws NoRoomException       if it doesn't fit in the budget, or would break the free-memory floor, as things are
     * @throws IllegalStateException for a model whose use no provider here runs
     * @throws RuntimeException      as the provider's load throws
     */
    public void load(Found f) {
        var leases = leases(f.id(), f.use());
        if (pool.touchIfLoaded(f.key())) return;
        leases.lease(f, ModelPool.Admission.STRICT, loadedLog(f)).close();
    }

    /**
     * Pins the model found ({@link ModelPool#pin}), loading it first as {@link #load} does unless it is loaded: it stays
     * loaded until it is unpinned or unloaded. Pinning a pinned model does nothing.
     *
     * @throws NoRoomException       as {@link #load} throws it, or if the pinned models with it would be over the pin cap
     * @throws IllegalStateException for a model whose use no provider here runs
     */
    public void pin(Found f) { leases(f.id(), f.use()).pin(f, loadedLog(f)); }

    /**
     * Does {@code action} to the model by this name, as a Fornax4j Server's model routes and fornax-api's
     * {@code Fornax.load}, {@code unload}, {@code pin} and {@code unpin} in-process all do, so the two can't differ: a
     * load or pin takes only a model already downloaded ({@link LocalModels#findDownloaded}) that something can be asked
     * of here, checked by {@code check} first (a server's refusal of one no route of its runs, in its words), and goes
     * through {@link #load} or {@link #pin}, strictly; an
     * unload or unpin takes one in memory as well, and goes to the pool ({@link ModelPool#unload}, which waits for the
     * model's calls to finish, and {@link ModelPool#unpin}). Nothing is downloaded.
     *
     * @return the model found, for the caller to list as it lists models
     * @throws UnknownModelException  for a name that names nothing here, or a model not on disk (nor, to unload or
     *                                unpin, in memory)
     * @throws ModelRefusedException  for a model nothing can be asked of here, and for one the lookup or its
     *                                provider's load refuses (another kind, a file that isn't a GGUF, an architecture
     *                                the engine doesn't run): an {@link IllegalArgumentException} from either, as a
     *                                call's lease takes it
     * @throws NoRoomException        for a load or pin that doesn't fit as things are, or a pin over the pin cap
     * @throws IllegalStateException  for a model whose use no provider here runs
     * @throws RuntimeException       as {@code check} throws, and as the provider's load throws
     */
    public Found manage(String name, LocalProvider.Action action, Consumer<Found> check) {
        Objects.requireNonNull(action, "action");
        Capability use = models.use(name);
        try {
            Found f = switch (action) {
                case LOAD, PIN -> models.findDownloaded(name, use);
                case UNLOAD, UNPIN -> inMemoryOrDownloaded(name, use);
            };
            switch (action) {
                case LOAD -> { runnable(f, check); load(f); }
                case PIN -> { runnable(f, check); pin(f); }
                case UNLOAD -> pool.unload(f.key());
                case UNPIN -> pool.unpin(f.key());
            }
            return f;
        } catch (IllegalArgumentException e) {
            if (e instanceof org.liberationdata.fornax.api.UnknownModelException
                    || e instanceof org.liberationdata.fornax.api.ModelRefusedException) throw e;
            throw new ModelRefusedException(e);
        }
    }

    /**
     * Refuses to load a model nothing can be asked of here (an image set that edits a picture, which has no traits:
     * {@link LocalModels#traits}), as loading it would only hold memory; after {@code check}, whose refusal, if any, is
     * the caller's own wording of it.
     */
    private static void runnable(Found f, Consumer<Found> check) {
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
        return pool.entries().stream().filter(e -> e.key().equals(key)).findFirst().orElse(null);
    }

    /**
     * The model as fornax-api lists it, its state, resident bytes and pin from the pool now, and its {@link #sizes}:
     * what {@link #manage}'s callers in-process give after it.
     */
    public ModelInfo info(String id, Capability use, Set<Capability> traits) {
        return info(id, traits, entry(LocalModels.key(use, id)), sizes(id, use));
    }

    /**
     * The model as fornax-api lists it, from its pool entry ({@code null} for none: not loaded) and its {@link #sizes},
     * as a Fornax4j Server lists it too. A model loading holds its size of the budget already, as the pool counts it
     * (and a refusal names it holding it), so its resident bytes are that size, not 0.
     */
    public static ModelInfo info(String id, Set<Capability> traits, ModelPool.Entry e, Sizes sizes) {
        ModelInfo.State state = e == null ? ModelInfo.State.NOT_LOADED : e.loaded() ? ModelInfo.State.LOADED
                : e.loading() ? ModelInfo.State.LOADING : ModelInfo.State.NOT_LOADED;
        return new ModelInfo(id, traits, state, state == ModelInfo.State.NOT_LOADED ? 0 : e.sizeBytes(),
                sizes.sizeBytes(), sizes.diskBytes(), e != null && e.pinned());
    }

    /** Logs "loaded ... in ...s" once a load it is told of is done, as {@link #warm} logs each. */
    private LoadListener loadedLog(Found f) {
        return LoadListener.of(() -> {}, took -> settings.log().accept(
                String.format(Locale.ROOT, "loaded %s in %.1fs", f.id(), took.toNanos() / 1e9)));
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
        return settings.loading() == Loading.EXPLICIT ? models.findDownloaded(name, use) : models.find(name, use, true);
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
     * held to the pin cap and the strict budget, and a pin that fails fails the call. None unless set (in-process).
     */
    public void savedPins(java.util.function.Predicate<String> saved) {
        this.savedPinned = Objects.requireNonNull(saved, "saved");
    }

    /**
     * Whether a call pins the model {@link #forCall} gave it before it leases it ({@link #savedPins}): the one place
     * a call's load becomes a pin, so that every call, whatever it is for, loads such a model alike.
     */
    public boolean pinsOnCall(Found f) {
        return settings.loading() == Loading.ON_REQUEST && savedPinned.test(f.id());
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
     * use's provider sizes a load ({@link Leases#sizeBytes}), so that a client's "won't fit" agrees with a load's
     * refusal (a catalogue set by the provider for its engine, as a load is); for a model loaded, what it was sized at
     * unless its files have changed since. Only a model wholly on disk is sized ({@link LocalModels#onDiskWithFiles},
     * found as a load finds it): nothing is downloaded or loaded, and the Hub isn't asked. {@link Sizes#UNKNOWN} for
     * one that isn't (a download under way, a catalogue model not pulled), one no provider here runs, or one that can't
     * be sized (a file gone since it was found, a header the engine can't read, its library missing): a listing leaves
     * out what it can't say rather than fail or guess.
     */
    public Sizes sizes(String id, Capability use) {
        if (!leases.containsKey(use)) return Sizes.UNKNOWN;
        try {
            Found f = models.onDiskWithFiles(id, use).orElse(null);
            // by the provider a load goes to: for a catalogue set, the one that runs its engine ({@link #leases})
            return f == null ? Sizes.UNKNOWN : new Sizes(leases(f.id(), use).sizeBytes(f), LocalModels.diskBytes(f));
        } catch (RuntimeException | LinkageError e) {   // LinkageError: the engine's library, for a header, isn't here
            return Sizes.UNKNOWN;
        }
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
     * is the consent a request that quietly fetched a model wouldn't have.
     *
     * @return the download, or null when the model is on disk already (and is served from now on)
     * @throws IllegalArgumentException for a path or a URL
     * @throws UnknownModelException    for a name that names no model, or a reference that isn't on the Hub
     * @throws IOException              as the hub's plan throws: {@link HubException} for too little disk
     *                                  ({@code DISK_SPACE}), a gated repo, offline
     */
    public Downloads.Download download(String name) throws IOException {
        ModelSet set = models.downloadable(name);
        // served once on disk, before the download ends: a client following it never finds the model gone in between
        Downloads.Download d = downloads.start(set, settings.hub(), s -> models.requested(s.id()));
        if (d == null) models.requested(set.id());
        return d;
    }

    /**
     * The id a download of this name goes by ({@link #download}'s set's), without asking the Hub: a catalogue alias's
     * set's id, an embedding model's name, a reference as written canonically; else the name.
     */
    public String downloadId(String name) {
        String n = name.strip();
        var alias = ModelCatalog.byName(n);
        if (alias.isPresent()) return alias.get().id();
        if (settings.embeddings().keySet().stream().anyMatch(n::equalsIgnoreCase)) return models.canonical(n, Capability.EMBEDDING);
        return ModelRef.tryParse(n).map(ModelRef::toString).orElse(n);
    }

    /** The downloads asked for here: those under way, and the last failure of each that failed. */
    public Downloads downloads() { return downloads; }
}
