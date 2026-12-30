package org.fornax4j;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.CallTiming;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Download;
import org.fornax4j.api.DownloadProgress;
import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.Priority;
import org.fornax4j.api.TranscriptionStream;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.Voice;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.internal.CallTally;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The part of an engine module's in-process provider ({@link LocalProvider}, for fornax-api's {@code Fornax}) that
 * doesn't depend on the engine, so each engine's provider is only how it loads, calls and stops its model: finding a
 * model by name with {@link LocalModels}, which models it opens and lists, the pool they share, calls cut off by
 * {@code close()}, and async calls off the caller's thread.
 *
 * <p><b>One pool per {@code Fornax}.</b> The providers of one {@code Fornax} keep their models in one {@link ModelPool},
 * so a chat model and a whisper model loaded side by side count against one budget, and the least recently used of
 * either is unloaded to make room. The pool is the {@link LocalRuntime} in the state the {@code Fornax} owns
 * ({@link LocalProvider.Shared}): made by the first provider to ask, given to the others, and closed by the
 * {@code Fornax} after every provider, which unloads the models. Another {@code Fornax}, even with the same
 * configuration, has its own. {@code Fornax.open()}'s has {@link LocalRuntime.Settings#defaults()}: the server's
 * default budget and idle timeout. A server puts its own runtime in the state first, so its providers find and keep
 * models with its settings.
 *
 * <p><b>Downloads.</b> A model not downloaded is downloaded on its first call, as an engine's constructor does for a
 * catalogue alias or a reference ({@code new LlamaModel("qwen3-4b")}): {@code Fornax.open} names models the same way,
 * so it fetches them the same way, logging the download to {@code System.Logger} {@code org.fornax4j.hub}.
 * Opening one fetches nothing. A runtime whose settings allow no downloads refuses such a model instead.
 *
 * <p>Its failures are fornax-api's: a name it doesn't run is {@code open} returning null (for {@code Fornax} to try the
 * next provider), a model the lookup refuses for a call (another kind, a file that isn't a GGUF) a
 * {@link ModelRefusedException}, a name that names nothing here an {@link UnknownModelException}, a fault in the rest
 * of the request a plain {@link IllegalArgumentException} (all three are one to a caller that wants only "bad input"),
 * the Hub or the disk failing an {@link java.io.UncheckedIOException}, a call after {@code close()}, or one it cut off,
 * an {@link IllegalStateException}, and a model that failed (an engine's or the pool's {@link ModelFailedException},
 * with the detail) fornax-api's {@link org.fornax4j.api.ModelFailedException}, with the message a server
 * gives, so the two sides can't differ: the pool loads the model again on the next call, as a server's does.
 */
public abstract class InProcessProvider implements LocalProvider {

    private final LocalRuntime runtime;
    private final LocalModels models;
    private final Set<Capability> capabilities;
    /** What it finds models for: its traits that are {@link LocalModels#USES}. */
    private final Set<Capability> uses;
    /** The catalogue engines whose sets it runs ({@link ModelSet#engine}): every one when empty. */
    private final Set<String> engines;
    /** Whether it runs a model named by reference or path, which has no catalogue set. */
    private final boolean files;
    /** For each call under way, what stops it: {@link #close} runs them all. */
    private final Set<Runnable> running = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /**
     * Registers how it leases its uses' models with the runtime, for {@link LocalRuntime#warm}: a reference to this
     * provider before its subclass is made, which is safe because the runtime calls it only from {@code warm}, once
     * the providers are made.
     *
     * @param shared       its {@code Fornax}'s shared state ({@link Factory#create}): its providers share one
     *                     {@link LocalRuntime}, the one put there or else one with the default settings
     * @param capabilities every trait it can run, whatever the model ({@link LocalProvider#capabilities})
     */
    protected InProcessProvider(Shared shared, Set<Capability> capabilities) { this(shared, capabilities, Set.of()); }

    /**
     * {@link #InProcessProvider(Shared, Set)} for the catalogue sets of these engines alone ({@link ModelSet#engine},
     * such as {@code acestep.cpp}): for a use whose sets two engine modules run, as songs' are, so that each opens,
     * lists, loads and calls its own, and leaves the other's to the provider that runs them.
     *
     * @param engines the engines whose sets it runs; empty for every one
     */
    protected InProcessProvider(Shared shared, Set<Capability> capabilities, Set<String> engines) {
        this(shared, capabilities, engines, true);
    }

    /**
     * {@link #InProcessProvider(Shared, Set, Set)}, and a model named by reference or path (which has no catalogue set)
     * only if {@code files}: false for an engine that runs its catalogue sets alone, as Qwen3-ASR's transcription
     * through llama.cpp does, so that it opens, lists, loads and calls none of the whisper.cpp files that the provider
     * for those runs.
     */
    @SuppressWarnings("this-escape")
    protected InProcessProvider(Shared shared, Set<Capability> capabilities, Set<String> engines, boolean files) {
        this.engines = Set.copyOf(engines);
        this.files = files;
        this.capabilities = Collections.unmodifiableSet(EnumSet.copyOf(capabilities));
        EnumSet<Capability> u = EnumSet.copyOf(capabilities);
        u.retainAll(LocalModels.USES);
        this.uses = Collections.unmodifiableSet(u);
        this.runtime = LocalRuntime.in(shared);
        this.models = runtime.models();
        LocalRuntime.Leases leases = new LocalRuntime.Leases() {
            @Override public ModelPool.Lease<?> lease(Found f, ModelPool.Admission admission, LoadListener loads) {
                return InProcessProvider.this.lease(f, admission, loads);
            }

            @Override public ModelPool.Lease<?> lease(Found f, LocalRuntime.Context context, boolean exact,
                                                      ModelPool.Admission admission, LoadListener loads) {
                return InProcessProvider.this.lease(f, context, exact, admission, loads);
            }

            @Override public void pin(Found f, LoadListener loads) {
                InProcessProvider.this.pin(f, runtime.context(f, 0), false, loads);
            }

            @Override public void pin(Found f, LocalRuntime.Context context, boolean exact, LoadListener loads) {
                InProcessProvider.this.pin(f, context, exact, loads);
            }

            @Override public long sizeBytes(Found f) { return sizeBytes(f, runtime.context(f, 0)); }

            @Override public long sizeBytes(Found f, LocalRuntime.Context context) {
                return LocalModels.sizeBytes(f, extraBytes(f, context));
            }

            @Override public boolean takesContextSize(Found f) { return InProcessProvider.this.takesContextSize(f); }

            @Override public int contextLength(Found f, int contextSize) {
                return InProcessProvider.this.contextLength(f, contextSize);
            }

            @Override public List<Voice> voices(Found f) { return InProcessProvider.this.voices(f); }
        };
        for (Capability use : uses) runtime.leases(use, this.engines, files, leases);
    }

    // ---- what the engine module provides ----

    /** The handle for a model this provider runs, by the name it was opened with, with these traits ({@link LocalModels#traits}). */
    protected abstract Model model(String id, Set<Capability> traits);

    /** Loads a model found for its use ({@link Found#use()}): {@link LocalModels#lease} calls it, at most once a key. */
    protected abstract AutoCloseable load(Found found);

    /** Stops what {@code model} is doing, from another thread: {@link #close} calls it for each call under way. */
    protected abstract void stop(AutoCloseable model);

    /**
     * The requests a model found for its use takes at once: its lease's slots in the pool, and what {@link #load}
     * loads it with. 1, one call at a time, unless the engine batches (a language model with slots).
     */
    protected int slots(Found found) { return 1; }

    /**
     * What loading a model takes besides its files, counted in its size in the pool's budget: a language model's KV
     * cache for its slots, or a song set's working memory (its LM's KV cache, activations, the VAE's tile), which only
     * the engine module can work out. 0 by default. The listings call it too, for every
     * model on disk ({@link LocalRuntime#sizes}), without loading it, so it must be cheap once worked out (cached by
     * file) and start no engine.
     */
    protected long extraBytes(Found found) { return 0; }

    /**
     * Whether a load or pin of a model found for its use may ask for a context size of its own
     * ({@link LocalRuntime#manage(String, Action, int)}): false by default. An engine that loads a language
     * model with a context of the caller's choosing says true for it, and loads and sizes it with that context
     * ({@link #load(Found, LocalRuntime.Context)}, {@link #extraBytes(Found, LocalRuntime.Context)}).
     */
    protected boolean takesContextSize(Found found) { return false; }

    /**
     * {@link #load(Found)} with {@code context}, the one the runtime chose for this load ({@link LocalRuntime#context}):
     * {@code load(found)} by default, for an engine that has no context, or reads its own from the runtime's settings.
     */
    protected AutoCloseable load(Found found, LocalRuntime.Context context) { return load(found); }

    /**
     * {@link #extraBytes(Found)} for a load with {@code context}: {@code extraBytes(found)} by default. An engine whose
     * models take a context size counts its KV cache for it here, so that a load with a larger one is held to its cost.
     */
    protected long extraBytes(Found found, LocalRuntime.Context context) { return extraBytes(found); }

    /**
     * The context, in tokens, a model found for its use has once loaded with {@code contextSize}: what the listings say
     * ({@link LocalRuntime#contexts}). {@code contextSize} by default.
     */
    protected int contextLength(Found found, int contextSize) { return contextSize; }

    /**
     * A speech model's own voices, as its files say them without loading it, in the order the loaded model has them:
     * what the listings give ({@link LocalRuntime#voices}, {@link ModelInfo#voices}). None by default, for an engine
     * whose models have none, or whose voices aren't known until the model is loaded. Called for every model on disk,
     * so it must be cheap once worked out (cached by file) and start no engine.
     */
    protected List<Voice> voices(Found found) { return List.of(); }

    /**
     * What the chat template in a chat model's GGUF can do beyond chat ({@code TOOLS}, {@code GENERIC_TOOLS},
     * {@code THINKING}), read without loading the model, for the traits {@link #open} and {@link #models} give: the
     * language engine's to say, as {@code JsonChat.templateTraits}, which this overrides alike, so a model lists the
     * same traits in-process as on a server. Asked only where {@link #readsTemplates} is true, and never for a
     * catalogue chat model, whose traits the catalogue declares. None by default.
     */
    public Set<Capability> templateTraits(Path gguf) { return Set.of(); }

    /**
     * Whether it runs this catalogue set: every set, unless it was made for some engines; and a file or reference (null)
     * unless it was made for catalogue sets alone.
     */
    private boolean runs(ModelSet set) { return set == null ? files : engines.isEmpty() || engines.contains(set.engine()); }

    /**
     * The catalogue engines whose sets it runs ({@link ModelSet#engine}), as it was made with them; empty for every
     * one. Public so that a song provider's {@code internal.Songs#engines} is this, never a second list to keep in step.
     */
    public Set<String> engines() { return engines; }

    /**
     * Whether this provider's engine reads chat templates as llama.cpp does ({@link #templateTraits}), so a catalogue
     * chat model has the traits the catalogue declares for it ({@link LocalModels#declares}). False by default: an
     * engine that reads none (jitllm) calls no tools and doesn't think, and its models have only their kind's traits.
     */
    public boolean readsTemplates() { return false; }

    /** {@link #templateTraits}, or null where the engine reads no templates ({@link #readsTemplates}). */
    private Function<Path, Set<Capability>> templateReader() { return readsTemplates() ? this::templateTraits : null; }

    /** The runtime its providers share: its settings say how models are loaded (a language model's context, slots). */
    protected final LocalRuntime runtime() { return runtime; }

    /**
     * Whether its runtime has a gate ({@link LocalRuntime#gate}): with one, a check of a model's own goes after the call
     * is decided on (a {@code call}'s {@code as}), not before it, which reads the model first.
     */
    protected final boolean gated() { return runtime.gated(); }

    // ---- LocalProvider ----

    @Override public final Set<Capability> capabilities() { return capabilities; }

    /**
     * The model by this name if it is one of the uses this provider runs, else null: a name that names nothing here
     * (a path with no file there too), or something another engine runs. Nothing is loaded or downloaded: only a
     * catalogue alias, a reference's form and a path's file (its header, for what it is) are looked at, and the chat
     * template of a chat model that isn't the catalogue's, once its GGUF is on disk ({@link #templateTraits}).
     *
     * @throws ModelRefusedException   for a model of its kind that the lookup refuses ({@link LocalModels#find}), as
     *                                  a call refuses it: an encoder for another model to use, say
     * @throws UnknownModelException    for a model of its kind its runtime doesn't serve (one not downloaded, when the
     *                                  runtime allows no downloads), with the runtime's wording of what to do about it
     * @throws IllegalStateException    for a model of its use that another engine's module runs, when no provider here
     *                                  does: naming that module, as {@code Fornax} names one for a use none here has
     */
    @Override public final Model open(String id) {
        Capability use = ownUse(id);
        if (use == null) return null;
        Found f;
        try { f = models.find(id, use, false); }
        catch (UnknownModelException e) {
            if (namesNothing(id)) return null;   // for the next provider, and else Fornax's own "no model here"
            throw e;   // one of its own it won't serve: the refusal says how to serve it, which "no model here" wouldn't
        }
        catch (IllegalArgumentException refused) { throw new ModelRefusedException(refused); }   // as a call says it
        ModelSet set = f.set();
        Function<Path, Set<Capability>> read = templateReader();
        // the catalogue's declared traits need no template
        Optional<Set<Capability>> template = LocalModels.declares(use, set) ? Optional.of(Set.of()) : models.template(id, use, read);
        Model m = model(id, own(LocalModels.traits(use, set, template.orElse(Set.of()), read != null)));
        // its GGUF not downloaded yet: its template's traits are read on each call until the first chat downloads it
        if (template.isEmpty() && m instanceof Handle h)
            h.pending = () -> models.template(id, use, read).map(t -> own(LocalModels.traits(use, set, t, true)));
        return m;
    }

    /**
     * Whether a name is nothing {@link LocalModels} could find: not a catalogue alias, a reference, a path or an
     * embedding model known by name.
     */
    private boolean namesNothing(String id) {
        return !ModelReferences.isPath(id) && ModelCatalog.byName(id).isEmpty() && ModelRef.tryParse(id).isEmpty()
                && runtime.settings().embeddings().keySet().stream().noneMatch(id::equalsIgnoreCase);
    }

    /**
     * The models it would run without a download: those loaded now or loading, the catalogue's downloaded models for
     * its uses, and its embedding models known by name that are downloaded, as Fornax4j Server lists its own, with the
     * same traits, a chat model's template's among them ({@link #templateTraits}), and the same sizes
     * ({@link LocalRuntime#sizes}): none for a model being downloaded, as its files aren't all here yet. Also, as a
     * server does, a model being downloaded, and one whose last download failed while it isn't on disk: not loaded,
     * with why ({@link ModelInfo#downloadError}). A model whose {@code INFO} its runtime's {@link Gate} refuses (a 403)
     * is left out, its template unread; one the gate couldn't decide on (a 503, {@link GateRefusedException#isUndecided})
     * fails the listing with that, as a server's listing fails: a gate that is down isn't answered as fewer models.
     */
    @Override public List<ModelInfo> models() {
        checkOpen();
        Map<String, ModelPool.Entry> pooled = new HashMap<>();
        for (ModelPool.Entry e : pool().entries()) pooled.put(e.key(), e);
        // the downloads before what is here: a download marks its model served before it stops being under way, so
        // read in the other order a model that finishes between the two reads would be in neither
        List<Downloads.Status> downloads = runtime.downloads().statuses();
        Map<String, ModelInfo> out = new LinkedHashMap<>();
        for (LocalModels.Here h : models.here(uses)) {   // traits read below, where a refusal leaves the model out
            if (!runs(ModelCatalog.byName(h.id()).orElse(null))) continue;   // another engine's set, its provider's to list
            try {
                out.put(h.id(), LocalRuntime.info(h.id(), h.use(), traits(h.id(), h.use()), pooled.get(runtime.poolKey(LocalModels.key(h.use(), h.id()))),
                        runtime.sizes(h.id(), h.use()), runtime.contexts(h.id(), h.use()), runtime.facts(h.id(), h.use()).name(),
                        runtime.voices(h.id(), h.use())));
            } catch (GateRefusedException e) {   // the gate refuses INFO: left out, so the rest are listed
                if (e.isUndecided()) throw e;   // not decided: no refusal to leave out
            }
        }
        // a download under way of one of its uses' models: listed as downloading, unless it is loaded or loading; and
        // one that failed, of a model not on disk, as not loaded with why (a server's state.error), until the next starts
        for (Downloads.Status d : downloads) {
            Capability use = models.use(d.id());
            if (use == null || !uses.contains(use) || !runs(ModelCatalog.byName(d.id()).orElse(null))
                    || models.noUseOf(d.id()).isPresent()) continue;   // no use to list it for, as above
            ModelInfo m = out.get(d.id());
            try {
                if (d.failed()) {   // once its model is on disk, by whatever route, the failure says nothing of it
                    if (m == null && !models.downloaded(d.id(), use))
                        out.put(d.id(), new ModelInfo(d.id(), traits(d.id(), use), ModelInfo.State.NOT_LOADED, 0, -1, -1,
                                false, Downloads.error(d.cause()), -1, -1, LocalModels.kind(d.id(), use)));
                } else if (m == null || m.state() == ModelInfo.State.NOT_LOADED)
                    out.put(d.id(), new ModelInfo(d.id(), m != null ? m.capabilities() : traits(d.id(), use),
                            ModelInfo.State.DOWNLOADING, 0, -1, -1, m != null && m.pinned(), null, -1, -1,
                            LocalModels.kind(d.id(), use), m != null ? m.title() : null));   // its title kept, as a server's is
            } catch (GateRefusedException e) {   // the gate refuses INFO: left out, as above
                if (e.isUndecided()) throw e;
            }
        }
        return List.copyOf(out.values());
    }

    /** A model's traits as {@link #models} lists them: by its catalogue set, if any, and its template once on disk. */
    private Set<Capability> traits(String id, Capability use) {
        return own(models.traits(id, use, ModelCatalog.byName(id).orElse(null), templateReader()));
    }

    /**
     * A model's traits less {@code DECIDE} where this provider doesn't decide: {@link LocalModels#traits} gives it to
     * every chat model of an engine that reads templates, as llama.cpp's does, and a provider that reads them without
     * deciding (a test's stand-in) mustn't list what its handle can't do, as a server over it doesn't.
     */
    private Set<Capability> own(Set<Capability> traits) {
        if (!traits.contains(Capability.DECIDE) || capabilities.contains(Capability.DECIDE)) return traits;
        EnumSet<Capability> t = EnumSet.copyOf(traits);
        t.remove(Capability.DECIDE);
        return Collections.unmodifiableSet(t);
    }

    /**
     * Downloads the model through its runtime ({@link LocalRuntime#download}), as a Fornax4j Server's
     * {@code POST /v1/models/{id}/download} does, if it is one of the uses this provider runs; else null, as
     * {@link #open} gives. Its failures are fornax-api's, as a server's are, by the same codes
     * ({@link Downloads#code}): a disk without room a {@link org.fornax4j.api.NoDiskSpaceException}, a
     * file the Hub hasn't an {@link UnknownModelException}, a gated or private repo the token can't read a
     * {@link org.fornax4j.api.HubAccessDeniedException}, the Hub's other refusals an
     * {@link IllegalStateException}.
     *
     * @throws IllegalStateException if this provider is closed
     */
    @Override public final Download download(String id, Consumer<DownloadProgress> progress) {
        checkOpen();
        Capability use = models.use(id);
        if (!uses.contains(use)) return null;
        if (!runs(ModelCatalog.byName(id).orElse(null), use, id)) return null;   // another engine's, for the provider that runs it
        Downloads.Download d;
        try { d = runtime.download(id); }
        catch (java.io.IOException e) { throw Downloads.error(e).failure(runtime.downloadId(id)); }
        catch (java.io.UncheckedIOException e) {   // the Hub, resolving it for the gate
            throw Downloads.error(e.getCause()).failure(runtime.downloadId(id));
        }
        String setId = d != null ? d.set().id() : runtime.downloadId(id);
        if (d == null) return Download.done(runtime.info(setId, use, traits(setId, use)));
        PullListener told = p -> progress.accept(new DownloadProgress(setId, p.setBytesDone(), p.setBytesTotal()));
        d.listen(told);
        var result = new CompletableFuture<ModelInfo>();
        var asker = org.fornax4j.internal.CallScope.bound();   // listed for its caller, on the download's thread
        d.result().whenComplete((files, e) -> {
            d.unlisten(told);
            if (e == null) {
                // its use again, now its file is on disk: a reference's name only guessed it, its header says
                try {
                    Capability now = models.use(setId);
                    result.complete(org.fornax4j.internal.CallScope.call(asker, () -> runtime.info(setId, now, traits(setId, now))));
                } catch (RuntimeException x) { result.completeExceptionally(x); }
                return;
            }
            Throwable c = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
            result.completeExceptionally(c instanceof java.util.concurrent.CancellationException ? c
                    : Downloads.error(c).failure(setId));
        });
        return new Download(setId, result, () -> {
            try { runtime.cancel(setId, true); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
    }

    /**
     * Imports a file into the cache through its runtime ({@link LocalRuntime#importModel}), as a Fornax4j Server's
     * {@code POST /v1/models/{id}/import} does, if the model is one of the uses this provider runs; else null, as
     * {@link #open} gives. Then pins it where {@code pin} asks ({@link #manage(String, Action, int)}), whatever the
     * import found. A file whose bytes aren't the catalogue's is an {@link IllegalArgumentException}, as a file that
     * isn't one is; the disk without room a {@link org.fornax4j.api.NoDiskSpaceException}; the cache's other
     * refusals an {@link IllegalStateException}, by the codes a download's are ({@link Downloads#code}).
     *
     * @throws IllegalStateException if this provider is closed
     */
    @Override public final org.fornax4j.api.ModelImport importModel(String id, java.nio.file.Path file, boolean pin) {
        Capability use = ownUse(id);
        if (use == null) return null;
        org.fornax4j.hub.ImportResult r;
        try { r = runtime.importModel(id, file); }
        catch (org.fornax4j.hub.HubException e) {
            if (e.reason() == org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH) throw new IllegalArgumentException(e.getMessage(), e);
            throw Downloads.error(e).failure(runtime.downloadId(id));
        } catch (java.io.IOException e) { throw Downloads.error(e).failure(runtime.downloadId(id)); }
        catch (java.io.UncheckedIOException e) {   // the disk, resolving it for the gate, as download() has it
            throw Downloads.error(e.getCause()).failure(runtime.downloadId(id));
        }
        String setId = r.set().id();
        ModelInfo m = pin ? manage(setId, Action.PIN, 0) : runtime.info(setId, models.use(setId), traits(setId, models.use(setId)));
        return new org.fornax4j.api.ModelImport(setId, r.outcome(), m, r.message());
    }

    /**
     * Loads, unloads, pins or unpins the model through its runtime ({@link LocalRuntime#manage}), as a Fornax4j Server's
     * model routes do, if it is one of the uses this provider runs; else null, as {@link #open} gives. Its failures are
     * fornax-api's, as a server's are: a model not on disk an {@link UnknownModelException}, one refused a
     * {@link ModelRefusedException}, one that doesn't fit and a model that failed as a call's are ({@link #told}).
     *
     * @throws IllegalStateException if this provider is closed, or closes meanwhile
     */
    @Override public final ModelInfo manage(String id, Action action) { return manage(id, action, 0); }

    /**
     * {@link #manage(String, Action)}, a load or pin with a context of {@code contextLength} tokens (0 for the default),
     * through its runtime ({@link LocalRuntime#manage(String, Action, int)}), as a Fornax4j Server's routes
     * take {@code context_length}: refused as the runtime refuses a size, with fornax-api's
     * {@link org.fornax4j.api.ContextLengthException} and
     * {@link org.fornax4j.api.ContextMismatchException}.
     */
    @Override public final ModelInfo manage(String id, Action action, int contextLength) {
        Capability use = ownUse(id);
        if (use == null) return null;
        Found f;
        try { f = runtime.manage(id, action, contextLength); }
        catch (RuntimeException e) {
            if (closed || runtime.closed()) throw closed(e);
            throw told(e);
        }
        return runtime.info(f.id(), use, traits(f.id(), use));   // as models() lists a model in the pool
    }

    /**
     * The use the model by this name is found for, if this provider runs it (open): one of its uses, and not a set
     * another engine runs; else null, for {@link #open}, {@link #manage(String, Action, int)} and {@link #estimate} to
     * leave it to the provider that does. A path with no file there names nothing.
     */
    private Capability ownUse(String id) {
        checkOpen();
        if (ModelReferences.isPath(id) && models.onDisk(id).isEmpty()) return null;   // no file there: names nothing
        Capability use = models.use(id);
        if (!uses.contains(use)) return null;
        if (!runs(ModelCatalog.byName(id).orElse(null), use, id)) return null;   // another engine's, for the provider that runs it
        return use;
    }

    /**
     * {@link #runs(ModelSet)} for a model of one of its uses, false when another provider here runs it instead; but when
     * none here does, the module to add, as {@code Fornax} says it for a use no engine here has, rather than "no model
     * here": a use split between modules by engine (transcription: fornax-whisper's Whisper and fornax-llama's Qwen3-ASR,
     * #553; songs: fornax-acestep and fornax-yue2, #580) with only one of them on the classpath, asked for the other's
     * set ({@link ModelSet#module}). A model named by reference or path, which has no set, is transcription's alone to
     * name: a whisper.cpp file, which only fornax-whisper's provider takes.
     *
     * @throws IllegalStateException naming the module that runs it, when no provider here does
     */
    private boolean runs(ModelSet set, Capability use, String id) {
        if (runs(set)) return true;
        String engine = set == null ? null : set.engine();
        if (runtime.runs(use, engine)) return false;   // another provider here runs it
        String module = set != null ? set.module() : use == Capability.TRANSCRIPTION ? use.module() : null;
        if (module == null) return false;
        throw new IllegalStateException("No local provider for " + use + (engine == null ? " of a model named by "
                + "reference or path" : " on " + engine) + " (" + id + "): add org.fornax4j:" + module
                + " (or org.fornax4j:fornax, every engine), or set fornax.server to use a Fornax4j Server");
    }

    /**
     * What loading the model with each context size would take, through its runtime ({@link LocalRuntime#estimate}),
     * as a Fornax4j Server's {@code GET /v1/models/{id}/estimate} answers, if it is one of the uses this provider runs;
     * else null, as {@link #open} gives.
     */
    @Override public final List<org.fornax4j.api.ContextEstimate> estimate(String id,
            List<Integer> contextLengths) {
        Capability use = ownUse(id);
        if (use == null) return null;
        return runtime.estimate(id, contextLengths);
    }

    /** The pool's ({@link LocalRuntime.Settings#idleTimeout}), which a Fornax4j Server's {@code /health} says too. */
    @Override public final Optional<Duration> idleTimeout() { return Optional.ofNullable(runtime.settings().idleTimeout()); }

    /**
     * Cuts off the calls under way, as a server's connections are; the pool, and the models in it, close with the
     * {@code Fornax}, after every provider. Calls after it, and those it cut off, fail with "this Fornax is closed".
     */
    @Override public final void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        RuntimeException first = null;
        for (Runnable stop : running) {
            try { stop.run(); }
            catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
        }
        if (first != null) throw first;
    }

    // ---- for the handles ----

    /**
     * {@code work} on the model by this name, found for {@code use} (downloaded first if it isn't yet) and leased from
     * the pool (loaded first if it isn't), on the calling thread; or, where the runtime loads models only when told to
     * ({@link LocalRuntime.Loading#EXPLICIT}), only a model on disk and loaded already: one that isn't loaded is refused
     * with a {@link NotLoadedException}, and nothing is downloaded or loaded for it. A model its host keeps pinned
     * ({@link LocalRuntime#pinsOnCall}) is pinned first, and a pin that fails (the pin cap, the strict budget) fails the
     * call; one its host doesn't apply (a pin the gate refused, where the host has it so) is left out, and the model
     * loads without it. A call {@link #close}
     * cuts off fails with "this Fornax is closed", whatever the engine gave back; a model that failed fails it with
     * fornax-api's {@link org.fornax4j.api.ModelFailedException}, with the engine's as its cause.
     *
     * @throws ModelRefusedException if the lookup refuses the model for this use (another kind, a file that isn't a
     *                               GGUF): what {@link LocalModels#find} or the lease throws as an
     *                               {@link IllegalArgumentException}, but for an {@link UnknownModelException}, which
     *                               is thrown as it is; an {@code IllegalArgumentException} from {@code work} (the
     *                               request's fault) is thrown as it is
     * @throws IllegalStateException if this provider is closed, or closes during the call
     */
    protected final <M extends AutoCloseable, R> R call(String id, Capability use, Function<? super M, ? extends R> work) {
        return call(id, use, LoadListener.NONE, work);
    }

    /**
     * {@link #call(String, Capability, Function)}, telling {@code loads} when the call loads its model: for a call
     * that streams to a caller who waits, so that it can say why nothing comes yet, and time the generation apart from
     * the load. An exception {@code loads} throws fails the call as a load that failed would; one from
     * {@link LoadListener#loaded} gives the model back first, loaded, for the next call. Once {@code work} returns,
     * {@code loads} is told where the call's time went ({@link LoadListener#timed}), from when it asks the pool for the
     * model: its wait for the model is the time taken to lease it (and pin it, if its host keeps it pinned), less this
     * call's own load, so it includes the pool making room for that load; a download before it isn't counted at all.
     */
    protected final <M extends AutoCloseable, R> R call(String id, Capability use, LoadListener loads,
            Function<? super M, ? extends R> work) {
        return call(id, use, UnaryOperator.identity(), loads, work);
    }

    /**
     * {@link #call(String, Capability, Function)} on the model {@code as} makes of the one found: for a request that
     * loads a variant of it ({@link Found#withFile}: an image set with another text encoder), which the pool keeps apart
     * from the model itself, by its key. {@code as} runs once the model is found (downloaded, where it may be), before
     * anything is leased or loaded; an {@link IllegalArgumentException} from it is the request's fault, thrown as it is,
     * as one from {@code work} is. A variant is never pinned for its host's saved pins ({@link LocalRuntime#pinsOnCall}):
     * those are the model's own.
     */
    protected final <M extends AutoCloseable, R> R call(String id, Capability use, UnaryOperator<Found> as,
            Function<? super M, ? extends R> work) {
        return call(id, use, as, LoadListener.NONE, work);
    }

    /**
     * {@link #call(String, Capability, LoadListener, Function)}, given up once {@code stop} is asked to stop (a client
     * that has gone): for a call that streams to a caller who may leave, a server's chat. A stop asked for while it
     * waits for the GPU's batch turn ends that wait ({@link GpuGate#enter}); one asked for before it leases its model,
     * or while it waits for the model's turn or slot, which goes on, means {@code work} never starts: the model is
     * given back as it was, with nothing read, rather than run for no one, as a serial model's {@code cancel()} stops
     * only work under way. Either way the call throws a {@link CancellationException}.
     */
    protected final <M extends AutoCloseable, R> R call(String id, Capability use, LoadListener loads, Stopper stop,
            Function<? super M, ? extends R> work) {
        return call(id, use, UnaryOperator.identity(), loads, work, Priority.forCall(GpuClasses.priority(use)),
                stop::requested);
    }

    private <M extends AutoCloseable, R> R call(String id, Capability use, UnaryOperator<Found> as, LoadListener loads,
            Function<? super M, ? extends R> work) {
        return call(id, use, as, loads, work, Priority.forCall(GpuClasses.priority(use)), () -> false);
    }

    /**
     * The call itself, its work run with a turn of the GPU's gate ({@link GpuGate}) of class {@code priority}: its
     * kind's ({@link GpuClasses#priority}), lowered to the one its caller asked for ({@link Priority#forCall}) on the
     * thread that made the call (an async call's caller's, taken as it is made: the pool's thread that runs it has
     * none), never raised. Taken once the model is leased (memory first: a call waiting for its model or for room holds
     * no turn, so it holds up no batch work for nothing), and bound to the model meanwhile ({@link GpuWork}), where the
     * engine's yield points find it. A batch or background call waiting for the device's batch turn, or parked at its
     * start, gives up when {@code cancelled} says so, or this provider closes. A call {@code cancelled} before its lease,
     * or by the time it has its model and its turn, never runs {@code work}: the pool's wait for a model in use takes no
     * stop, so a call given up there waits its turn, and then gives the model back untouched. A model on the CPU
     * ({@link GpuWork#onGpu}) takes no turn.
     */
    private <M extends AutoCloseable, R> R call(String id, Capability use, UnaryOperator<Found> as, LoadListener loads,
            Function<? super M, ? extends R> work, Priority priority, java.util.function.BooleanSupplier cancelled) {
        checkOpen();
        ModelPool.Lease<AutoCloseable> leased;
        long[] took = {0};
        LoadListener counted = counting(loads, took);
        long leasing, leasedAt;
        IllegalArgumentException[] requests = {null};   // as's refusal: the request's, not the model's
        // as the runtime's loading allows: a model not loaded is refused, not downloaded or loaded, when it loads none
        try {
            ModelSet set = ModelCatalog.byName(id).orElse(null);
            // another engine's set for this use, refused before it is downloaded: this provider's load can't load it (a
            // set of another kind is refused by the lookup, for its kind)
            String mine = String.join(" or ", new java.util.TreeSet<>(engines));
            if (!runs(set) && models.use(id) == use)
                throw new IllegalArgumentException(set == null ? id + " isn't a catalogue set, and " + mine
                        + " runs only those here" : set.id() + " runs on " + set.engine() + ", not on " + mine);
            Found own = runtime.forCall(id, use), found;
            try { found = as.apply(own); }
            catch (IllegalArgumentException e) { throw requests[0] = e; }
            // given up while it was found (downloaded): nothing loaded for it
            if (cancelled.getAsBoolean()) throw new CancellationException("stopped before its model was leased");
            leasing = System.nanoTime();
            // its host keeps it pinned: its load is a pin
            if (found.key().equals(own.key()) && runtime.pinsOnCall(found))
                pin(found, runtime.context(found, 0), false, counted);
            leased = lease(found, runtime.callAdmission(), counted);
            leasedAt = System.nanoTime();
        }
        catch (RuntimeException e) {   // the Fornax closed while it downloaded: its pool refuses the lease
            if (closed || runtime.closed()) throw closed(e);
            if (e == requests[0]) throw e;
            if (e instanceof IllegalArgumentException refused && !(e instanceof UnknownModelException))
                throw new ModelRefusedException(refused);
            throw told(e);   // the pool refusing a load: a lost device, failed models' kept memory
        }
        try (ModelPool.Lease<AutoCloseable> lease = leased) {
            @SuppressWarnings("unchecked") M model = (M) lease.model();
            Runnable stop = () -> stop(model);
            running.add(stop);
            try {
                checkOpen();   // closed while it loaded: close() stopped only what was running then
                R r;
                Duration gpuWaited;
                GpuWork bound = model instanceof GpuWork w ? w : null;
                GpuGate.Turn outerTurn = WORKING.get();   // a call made inside another's work: its turn again after
                GpuGate.Turn[] entered = {null};
                // a model on the CPU takes no turn (null: none to close): it doesn't contend for the GPU
                try (GpuGate.Turn turn = bound != null && !bound.onGpu() ? null : GpuGate.of(DEVICE).enter(GpuClasses.of(priority),
                        LocalModels.key(use, id), () -> closed || runtime.closed() || cancelled.getAsBoolean())) {
                    entered[0] = turn;
                    // given up while it waited for the model's turn (the pool's wait goes on), or as it loaded: not
                    // started, so nothing is read for no one, as a serial model's stop reaches only work under way
                    if (cancelled.getAsBoolean()) throw new CancellationException("stopped before it started");
                    if (bound != null && turn != null) bound.bindTurn(turn);
                    WORKING.set(turn);   // for its work's firstOutput (markingFirstOutput); null on the CPU
                    CallTally starting = CallTally.current();   // its request's: its work starts now, after its waits
                    if (starting != null)
                        starting.started(Duration.ofNanos(Math.max(0, leasedAt - leasing - took[0])
                                + (turn == null ? 0 : turn.waited().toNanos())), Duration.ofNanos(took[0]));
                    try { r = work.apply(model); }
                    finally {
                        if (outerTurn != null) WORKING.set(outerTurn);
                        else WORKING.remove();
                        if (bound != null && turn != null) bound.bindTurn(null);
                    }
                    gpuWaited = turn == null ? Duration.ZERO : turn.waited();
                } finally {
                    // for the request that made it, once its turn is closed, failed or not (CallTally): a call made
                    // inside another's work shares that one's turn, whose close adds them once
                    CallTally tally = CallTally.current();
                    if (tally != null) tally.add(priority, entered[0] == null || outerTurn != null ? null : entered[0].job());
                }
                checkOpen();   // stopped by close(): what it gave back is cut short
                long done = System.nanoTime();
                // from the lease, not the call's start: a download first is neither the model's time nor its load. The
                // load is timed inside the lease, so the wait is never negative
                long waited = Math.max(0, leasedAt - leasing - took[0]);
                loads.timed(new CallTiming(Duration.ofNanos(waited), Duration.ofNanos(took[0]),
                        Duration.ofNanos(done - leasing), gpuWaited));
                return r;
            } catch (RuntimeException e) {
                if (closed) throw closed(e);
                throw told(e);
            } finally { running.remove(stop); }
        }
    }

    /** The GPU turn of the call whose work runs on this thread, if any: {@link #markingFirstOutput}'s. */
    private static final ThreadLocal<GpuGate.Turn> WORKING = new ThreadLocal<>();

    /**
     * {@code pieces}, telling the GPU's gate at the first piece that the call whose work runs on this thread gave its
     * first output ({@link GpuGate.Turn#firstOutput}): an interactive call is reading its input until then, and a
     * starved batch call's step waits for it, up to {@link GpuGate#FIRST_OUTPUT_CEILING} (#1097). For a chat's stream
     * of tokens, so the gate knows when its prompt is read. Made in a call's work, on the thread that runs it, as
     * {@code call} gives it; it may be fed from any thread. Its pieces after the first go straight on, without the
     * gate's lock. With no turn (a model on the CPU, or not in a call's work) it is {@code pieces}; with a turn and
     * no {@code pieces}, a consumer that only marks, so a chat whose caller takes no pieces (a whole reply) still says
     * when its prompt is read, and so doesn't hold a picture's step while it answers. Its first piece is the engine's
     * first: a thinking model's reasoning is one only where the request streams it, else its answer's first token is. A
     * call that never gives a piece (stopped or failed before it) ends its reading as its turn closes. The request's
     * tally, if one is bound ({@link CallTally}), is told the first piece too, on the CPU as well.
     */
    protected static <T> Consumer<T> markingFirstOutput(Consumer<T> pieces) {
        GpuGate.Turn turn = WORKING.get();
        CallTally tally = CallTally.current();   // and its request's, for its time to first output
        if (turn == null && tally == null) return pieces;
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        return piece -> {
            if (first.get() && first.getAndSet(false)) {
                if (turn != null) turn.firstOutput();
                if (tally != null) tally.firstOutput();
            }
            if (pieces != null) pieces.accept(piece);
        };
    }

    /**
     * {@link #call} off the calling thread, on a thread of the pool's own, at the class asked for on the calling thread
     * ({@link Priority#where}) as the call is made, as the pool's thread has none. A future cancelled before the call
     * starts loads nothing; {@code work} gets the future too, to stop the engine when it is cancelled during the call.
     * The future fails as {@link #call} does, with the exception itself rather than a {@code CompletionException}.
     *
     * @throws IllegalStateException if this provider is closed
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use,
            BiFunction<? super M, CompletableFuture<R>, ? extends R> work) {
        return callAsync(id, use, LoadListener.NONE, work);
    }

    /**
     * {@link #callAsync(String, Capability, BiFunction)}, telling {@code loads} when the call loads its model, as
     * {@link #call(String, Capability, LoadListener, Function)} does.
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use,
            LoadListener loads, BiFunction<? super M, CompletableFuture<R>, ? extends R> work) {
        return callAsync(id, use, loads, work, (r, timing) -> r);
    }

    /**
     * {@link #callAsync(String, Capability, LoadListener, BiFunction)}, its answer completed with where the call's time
     * went ({@link LoadListener#timed}): a chat's {@code Reply::withTiming}, so the future's answer carries it.
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use,
            LoadListener loads, BiFunction<? super M, CompletableFuture<R>, ? extends R> work,
            BiFunction<? super R, CallTiming, ? extends R> stamp) {
        return callAsync(id, use, UnaryOperator.identity(), loads, work, stamp);
    }

    /**
     * {@link #callAsync(String, Capability, BiFunction)} on the model {@code as} makes of the one found, as
     * {@link #call(String, Capability, UnaryOperator, Function)} has it.
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use,
            UnaryOperator<Found> as, BiFunction<? super M, CompletableFuture<R>, ? extends R> work) {
        return callAsync(id, use, as, LoadListener.NONE, work, (r, timing) -> r);
    }

    /**
     * {@link #callAsync(String, Capability, UnaryOperator, BiFunction)}, telling {@code loads} when the call waits its
     * turn for its model and loads it, as {@link #callAsync(String, Capability, LoadListener, BiFunction)} does.
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use,
            UnaryOperator<Found> as, LoadListener loads, BiFunction<? super M, CompletableFuture<R>, ? extends R> work) {
        return callAsync(id, use, as, loads, work, (r, timing) -> r);
    }

    private <M extends AutoCloseable, R> CompletableFuture<R> callAsync(String id, Capability use, UnaryOperator<Found> as,
            LoadListener loads, BiFunction<? super M, CompletableFuture<R>, ? extends R> work,
            BiFunction<? super R, CallTiming, ? extends R> stamp) {
        checkOpen();
        CompletableFuture<R> out = new CompletableFuture<>();
        Priority priority = Priority.forCall(GpuClasses.priority(use));   // here: the pool's thread has no class asked for
        try {
            // with who it is for bound, as on the calling thread: a gate decides on it for its caller (CallScope)
            // and the request's tally, which its parks are added to (CallTally)
            runtime.executor().execute(CallTally.wrap(org.fornax4j.internal.CallScope.wrap(() -> {
                if (out.isDone()) return;   // cancelled before it started
                CallTiming[] timing = {null};
                LoadListener timed = LoadListener.also(loads, t -> timing[0] = t);
                try {
                    R r = this.<M, R>call(id, use, as, timed, m -> work.apply(m, out), priority, out::isDone);
                    out.complete(stamp.apply(r, timing[0]));
                }
                catch (Throwable t) { out.completeExceptionally(t); }
            })));
        } catch (RejectedExecutionException e) { throw closed(e); }   // the Fornax closed since checkOpen
        return out;
    }

    /** {@code loads}, adding each load it is told of to {@code took[0]}, in nanoseconds. */
    private static LoadListener counting(LoadListener loads, long[] took) {
        return new LoadListener.Forwarding(loads) {
            @Override public void loaded(Duration d) {
                took[0] += d.toNanos();
                super.loaded(d);
            }
        };
    }

    /**
     * {@link #callAsync(String, Capability, BiFunction)} for an engine call that has no future of its own to cancel (a
     * song's): cancelling the future stops the model ({@link #stop}) while {@code work} runs on it, and only then, so a
     * cancel that comes as it returns can't stop the next call's work on the model. A future cancelled while the call
     * waited for its model never starts {@code work}: an engine's stop doesn't reach a run that hasn't begun.
     *
     * @throws IllegalStateException if this provider is closed
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsyncStopping(String id, Capability use,
            Function<? super M, ? extends R> work) {
        return callAsync(id, use, (M m, CompletableFuture<R> out) -> stopping(m, out, work));
    }

    /**
     * {@link #callAsyncStopping(String, Capability, Function)}, telling {@code loads} when the call waits its turn for
     * its model and loads it, its answer completed with where the call's time went ({@code stamp}), as
     * {@link #callAsync(String, Capability, LoadListener, BiFunction, BiFunction)} has them. {@code work} gets the
     * future too: work of several engine calls (a transcription's pieces) checks it between them, as the stop reaches
     * only the engine call under way.
     */
    protected final <M extends AutoCloseable, R> CompletableFuture<R> callAsyncStopping(String id, Capability use,
            LoadListener loads, BiFunction<? super M, CompletableFuture<R>, ? extends R> work,
            BiFunction<? super R, CallTiming, ? extends R> stamp) {
        return callAsync(id, use, loads, (M m, CompletableFuture<R> out) -> stopping(m, out, x -> work.apply(x, out)),
                stamp);
    }

    /**
     * {@code work} on {@code m}, stopped ({@link #stop}) if {@code cancel} is cancelled while it runs, and only then;
     * not started if it was cancelled before: {@link #callAsyncStopping}'s guard, and a live transcription's for each
     * of its decodes.
     */
    private <M extends AutoCloseable, R> R stopping(M m, CompletableFuture<?> cancel, Function<? super M, ? extends R> work) {
        Object lock = new Object();
        boolean[] running = {true};
        cancel.whenComplete((r, e) -> {
            if (cancel.isCancelled()) synchronized (lock) { if (running[0]) stop(m); }
        });
        if (cancel.isCancelled()) throw new CancellationException("cancelled before it started");
        try { return work.apply(m); }
        finally { synchronized (lock) { running[0] = false; } }
    }

    /**
     * A failed model as fornax-api's callers are told it, in-process as by a server: the short fixed message of
     * {@link org.fornax4j.api.ModelFailedException#of}, with the engine's (which may name a path or a
     * worker's pid) as its cause; a refusal for want of memory, or of a model not loaded, with the models named by id
     * ({@link NoRoomException#told}, {@link NotLoadedException#told}), fornax-core's and fornax-api's type still. Any
     * other failure as it is.
     */
    static RuntimeException told(RuntimeException e) {
        if (e instanceof NoRoomException n) return n.told();
        if (e instanceof NotLoadedException n) return n.told();
        return e instanceof ModelFailedException ? org.fornax4j.api.ModelFailedException.of(e) : e;
    }

    /**
     * Refuses a call once {@link #close} has run. For work that makes several engine calls (one image after another):
     * {@code close()} stops only the engine call under way, so the work checks between them, or it would go on to the
     * next, and the {@code Fornax}'s close would wait for them all.
     *
     * @throws IllegalStateException "this Fornax is closed"
     */
    protected final void checkOpen() {
        if (closed || runtime.closed()) throw new IllegalStateException("this Fornax is closed");
    }

    private static IllegalStateException closed(Exception cause) {
        if (cause instanceof IllegalStateException e && "this Fornax is closed".equals(e.getMessage())) return e;
        return new IllegalStateException("this Fornax is closed", cause);
    }

    /**
     * {@code work}, holding {@code bytes} of the pool's budget meanwhile for the call's own memory ({@link
     * ModelPool#hold}): what the model it runs on makes, which no model's size counts. Called within {@link #call}'s
     * work, once the model is leased, so that it isn't unloaded for its own call's memory. A hold that doesn't fit
     * fails the call as a load that doesn't would, with a {@link NoRoomException} naming the model and what it does.
     * Where calls load nothing ({@link LocalRuntime.Loading#EXPLICIT}) nothing is unloaded for it either: the models
     * the host loaded stay loaded for its other calls.
     *
     * @param doing what the call does, for the refusal: "separating 180 s of audio"
     */
    protected final <R> R holding(String id, Capability use, String doing, long bytes, java.util.function.Supplier<R> work) {
        try (ModelPool.Hold held = hold(id, use, doing, bytes)) {
            return work.get();
        }
    }

    /**
     * The options a worker this provider's engine loads a model in starts with (where {@code fornax.isolation=process}
     * asks for one): the defaults, with the runtime's environment as their {@link Worker.Options#environmentEdit}
     * ({@link LocalRuntime#workerEnvironment}), as the shared server gives its workers its locations (#1273). A load
     * hands them to its engine, as does a model a call makes beside the one it leases (a set's prompt upsampler). A
     * worker the JVM shares among runtimes (the GGUF header reader's) takes the defaults instead.
     */
    protected final Worker.Options workerOptions() { return runtime.workerOptions(); }

    /**
     * {@code bytes} of the pool's budget held for work on the model by this name until the hold is closed, admitted as
     * {@link #holding} admits it: for memory that outlives one call, as a live transcription's window does. Taken within
     * {@link #call}'s work, as {@code holding} is, so that the model isn't unloaded for it.
     *
     * @param doing what it is held for, for the refusal: "listening at 48000 Hz"
     * @throws NoRoomException if it doesn't fit
     */
    protected final ModelPool.Hold hold(String id, Capability use, String doing, long bytes) {
        var admission = runtime.callAdmission() == ModelPool.Admission.ON_DEMAND
                ? ModelPool.Admission.ON_DEMAND : ModelPool.Admission.STRICT;
        return pool().hold(LocalModels.key(use, id) + " " + doing, bytes, admission);
    }

    /**
     * The audio, in frames at {@code sampleRate}, that a live transcription ({@link #listening}) holds at most: its
     * window, and the audio it may fall behind by. For the engine to size what it holds with, as it sizes a whole
     * transcription's working memory by its frames.
     */
    protected static long listeningFrames(int sampleRate) { return Listening.heldFrames(sampleRate); }

    /**
     * The device whose {@link GpuGate} calls enter: the one device engines open on today. Once models are placed on
     * devices of their own, the key comes from the model's.
     */
    static final String DEVICE = "0";

    /** Numbers the live transcriptions' threads. */
    private static final java.util.concurrent.atomic.AtomicInteger LISTENINGS = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * A live transcription ({@link org.fornax4j.api.Transcriber#listen}) on the model by this name, found
     * for {@link Capability#TRANSCRIPTION}: everything but the engine's reading of a window, which {@code decoder} gives
     * for the model leased. Done before it returns, so that its failures are thrown here: the model is loaded (downloaded
     * first, if need be) by one call, which takes {@code bytes} of the budget for the stream ({@link #hold}) and keeps it
     * once the call returns, until the stream is done. Each decode after is a call of its own, so another call can use
     * the model between them, and the pool may unload it while the stream is quiet; closing the stream stops only its own
     * decode ({@link #stop}, as {@link #callAsyncStopping} does). Closing this provider closes the stream.
     *
     * @param bytes   what the stream holds of the budget: the engine's working memory over {@link #listeningFrames} at
     *                the options' rate, and its voice detector's
     * @param vad     the stream's voice detector, made for it, and closed with it (or here, if this fails)
     * @param decoder the engine's reading of a window, with the model leased for that decode
     * @throws NoRoomException       if the model, or the stream's memory, doesn't fit
     * @throws IllegalStateException if this provider is closed
     */
    protected final <M extends AutoCloseable> TranscriptionStream listening(String id, ListenOptions options,
            Consumer<ListenEvent> onEvent, long bytes, SpeechProbabilities vad,
            Function<? super M, ? extends WindowDecoder> decoder) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(onEvent, "onEvent");
        Objects.requireNonNull(vad, "vad");
        Objects.requireNonNull(decoder, "decoder");
        Capability use = Capability.TRANSCRIPTION;
        // its decodes are live, or the class asked for here if lower: they run on the stream's thread, which has none
        Priority decoding = Priority.forCall(Priority.LIVE);
        var asker = org.fornax4j.internal.CallScope.bound();   // and who they are for, as for the class
        ModelPool.Hold[] taken = new ModelPool.Hold[1];   // given back if the call fails once it is taken: closed meanwhile
        ModelPool.Hold held;
        try {
            held = this.<M, ModelPool.Hold>call(id, use,
                    m -> taken[0] = hold(id, use, "listening at " + options.sampleRate() + " Hz", bytes));
        } catch (RuntimeException | Error e) {
            try { if (taken[0] != null) taken[0].close(); }
            finally { vad.close(); }
            throw e;
        }
        Listening.Decoder decodes = new Listening.Decoder() {
            private CompletableFuture<Void> current;   // guarded by this: the decode under way's, to cancel it
            private boolean stopped;                   // guarded by this

            @Override public WindowDecoder.Decoded decode(float[] pcm16k, String prompt, String language) {
                CompletableFuture<Void> cancel = new CompletableFuture<>();
                synchronized (this) {
                    if (stopped) throw new CancellationException("the transcription stream was stopped");
                    current = cancel;
                }
                try {
                    // live: each decode of a live transcription runs before batch work (GpuGate), unless lowered
                    return org.fornax4j.internal.CallScope.call(asker, () -> InProcessProvider.this.<M, WindowDecoder.Decoded>call(
                            id, use, UnaryOperator.identity(), LoadListener.NONE,
                            m -> stopping(m, cancel, x -> decoder.apply(x).decode(pcm16k, prompt, language)),
                            decoding, cancel::isDone));
                } finally {
                    synchronized (this) { current = null; }
                }
            }

            @Override public synchronized void stop() {
                stopped = true;
                if (current != null) current.cancel(false);
            }
        };
        Runnable[] closing = new Runnable[1];
        Listening stream;
        try {
            stream = new Listening("fornax-listen-" + id + "-" + LISTENINGS.incrementAndGet(), decodes, vad, options,
                    onEvent, () -> {
                        held.close();
                        running.remove(closing[0]);
                    });
        } catch (RuntimeException | Error e) {
            held.close();
            vad.close();
            throw e;
        }
        closing[0] = stream::close;
        running.add(closing[0]);
        stream.start();
        if (closed) {   // closed meanwhile: close() may have missed it
            stream.close();
            checkOpen();
        }
        return stream;
    }

    /** The pool its models are kept in: shared by the providers of its {@code Fornax}. */
    final ModelPool pool() { return runtime.pool(); }

    /**
     * The model from the pool, loaded with {@link #load} as {@code admission} allows unless it already is, with its
     * {@link #slots} and its {@link #extraBytes} counted in its size: what calls (as the runtime's
     * {@link LocalRuntime#callAdmission} allows), and the runtime's warm, load and pin ({@link LocalRuntime.Leases}),
     * lease through. {@code loads} is told when {@link #load} runs for it: the pool runs the loader only for a model not
     * loaded, and only for the one call that loads it, so this tells no one of a load that doesn't happen. It is told
     * too, before, if the model is in use and the lease waits its turn ({@link LoadListener#waiting}).
     * {@link LoadListener#loaded} is told once the lease is held, outside the pool's loader: a listener that throws
     * then gives back a model that has loaded, rather than leave the pool with a load it can't account for.
     */
    private ModelPool.Lease<AutoCloseable> lease(Found found, ModelPool.Admission admission, LoadListener loads) {
        return lease(found, runtime.context(found, 0), false, admission, loads);
    }

    /**
     * {@link #lease(Found, ModelPool.Admission, LoadListener)}, loaded with {@code context} if it loads it: the pool's
     * variant for the model, so the pool says what it was loaded with. With {@code exact} (a size asked for), a model
     * loaded or loading with another isn't lent; without (a call's, a load without a size), it is lent with whatever it
     * has, which {@code context} only sized in case it loaded it.
     */
    private ModelPool.Lease<AutoCloseable> lease(Found found, LocalRuntime.Context context, boolean exact,
                                                 ModelPool.Admission admission, LoadListener loads) {
        long[] took = {-1};
        ModelPool.Lease<AutoCloseable> lease = models.lease(found, extraBytes(found, context), slots(found), admission,
                context, exact, loads::waiting, reported(found, loads), timed(took, context));
        if (took[0] >= 0) {
            try { loads.loaded(Duration.ofNanos(took[0])); }
            catch (RuntimeException | Error e) {
                lease.close();
                throw e;
            }
        }
        return lease;
    }

    /**
     * Pins the model ({@link LocalModels#pin}), loading it with {@code context} as {@link #lease} does unless it is
     * loaded, and with {@code exact} as a lease has it, telling {@code loads}.
     */
    private void pin(Found found, LocalRuntime.Context context, boolean exact, LoadListener loads) {
        long[] took = {-1};
        models.pin(found, extraBytes(found, context), slots(found), context, exact, reported(found, loads),
                timed(took, context));
        if (took[0] >= 0) loads.loaded(Duration.ofNanos(took[0]));
    }

    /**
     * What tells {@code loads} that the pool has begun to load the model, once it has made room and before its loader
     * runs: {@link LoadListener#loading(java.util.function.Supplier)}, the report of what was unloaded for it and about
     * how long it will take ({@link LocalRuntime#report}) made only if the listener asks it, and once.
     */
    private java.util.function.Consumer<ModelPool.Loading> reported(Found found, LoadListener loads) {
        return loading -> {
            org.fornax4j.api.LoadReport[] made = {null};   // asked on the loading thread, as the listener is told
            loads.loading(() -> made[0] != null ? made[0] : (made[0] = runtime.report(found.id(), loading)));
        };
    }

    /** {@link #load(Found, LocalRuntime.Context)}, putting how long it took in {@code took[0]}. */
    private Function<Found, AutoCloseable> timed(long[] took, LocalRuntime.Context context) {
        return f -> {
            long t0 = System.nanoTime();
            AutoCloseable model = load(f, context);
            took[0] = System.nanoTime() - t0;
            return model;
        };
    }

    /**
     * A model as a provider's {@link #model} gives it: its name and traits, for the engine's handle to extend with the
     * capability interfaces it implements.
     */
    protected abstract static class Handle implements Model {
        private final String id;
        private volatile Set<Capability> traits;
        /**
         * Its traits again, once its GGUF is on disk, for a chat model opened before it was downloaded: its template's
         * ({@link #templateTraits}) can't be read until then, and the first chat downloads it. Null once they are known.
         */
        private volatile Supplier<Optional<Set<Capability>>> pending;

        protected Handle(String id, Set<Capability> traits) {
            this.id = Objects.requireNonNull(id, "id");
            this.traits = copy(traits);
        }

        /** copyOf refuses an empty set, which a model may have. */
        private static Set<Capability> copy(Set<Capability> traits) {
            EnumSet<Capability> t = EnumSet.noneOf(Capability.class);
            t.addAll(traits);
            return Collections.unmodifiableSet(t);
        }

        @Override public final String id() { return id; }

        /** Its traits; for a chat model not downloaded when it was opened, read again until it is ({@link #pending}). */
        @Override public final Set<Capability> capabilities() {
            Supplier<Optional<Set<Capability>>> again = pending;
            if (again != null) again.get().ifPresent(t -> {
                traits = copy(t);
                pending = null;
            });
            return traits;
        }

        /**
         * Refuses a call its traits don't allow, as {@link Model#as} refuses the interface: for a handle cast rather
         * than given by {@code as}, as it implements every interface its engine has.
         */
        protected final void need(Capability c) {
            Set<Capability> t = capabilities();
            if (!t.contains(c)) throw new UnsupportedCapabilityException(id, c, t);
        }

        @Override public String toString() {
            return getClass().getSimpleName() + "[" + id + ", " + capabilities() + "]";
        }
    }
}
