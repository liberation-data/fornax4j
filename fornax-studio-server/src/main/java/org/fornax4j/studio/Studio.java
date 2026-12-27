package org.fornax4j.studio;

import org.fornax4j.Budget;
import org.fornax4j.LocalModels;
import org.fornax4j.MemoryReader;
import org.fornax4j.ModelPool;
import org.fornax4j.VariantMismatchException;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelFacts;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.TextEncoders;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.sd.PromptUpsampler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.ToLongBiFunction;
import java.util.stream.Collectors;

/**
 * The models the studio has loaded: Fornax's {@link ModelPool} over the {@link Catalog}, each model loaded by its own
 * engine (or a stub, for the kinds named in {@code stubs}). One request uses a model at a time; others wait for it.
 * With no server, its catalogue is what the studio lists and runs ({@link ModelListing}).
 */
final class Studio implements AutoCloseable, ModelListing {
    private final Catalog catalog;
    private final ModelPool pool;
    private final long budgetBytes;
    /** The budget with where it came from, for health: set where a test or caller gave bytes. */
    private Budget budget;
    private final Set<Catalog.Kind> stubs;
    /**
     * Told the frequency penalty each stub chat here is asked with (null for one asked with none), as a server's stub
     * records its chats: a test's, which sees what an engine here is sent; nothing in Studio's own.
     */
    private final java.util.function.Consumer<Double> stubPenalties;
    private final Path outputs;
    /** The ids being loaded now, for the Models panel to say so while a load takes its time. */
    private final Set<String> loading = ConcurrentHashMap.newKeySet();
    private final Map<String, Double> loadSeconds = new ConcurrentHashMap<>();
    /**
     * Models made from the catalogue's for a request (LTX without its audio, an image model with another text encoder),
     * by id: the pool may hold them too.
     */
    private final Map<String, Catalog.Model> variants = new ConcurrentHashMap<>();
    /**
     * The GGUF of each chat and vision model leased, by id: a vision model's load answers chat too, so a chat model of
     * the same GGUF uses it while it is loaded rather than loading the weights again (#991).
     */
    private final Map<String, Catalog.Model> languageModels = new ConcurrentHashMap<>();
    /** Each GGUF's trained window ({@link ModelFacts}), by path, size and time, so a listing reads a header once. */
    private final Map<String, Integer> windows = new ConcurrentHashMap<>();
    /** Each GGUF's KV cache at a context, by path, size, time and tokens, as the engine reads it from the header. */
    private final Map<String, Long> kvBytes = new ConcurrentHashMap<>();
    /** The KV cache's size (GGUF, context tokens): the engine's ({@link LlamaModel#kvCacheBytes}), but in tests. */
    private final ToLongBiFunction<String, Integer> kvCache;
    /**
     * What a chat model's template can do ({@link LlamaModel#templateTraits}), for the traits the status lists of a chat
     * model that isn't the catalogue's ({@link Catalog#traits}); none while chat is stubbed, but in tests.
     */
    private final Function<Path, Set<Capability>> templates;
    /** What loads an image set's prompt upsampler (fornax-studio#226): llama.cpp's vision chat, or a stub. */
    private final PromptUpsampler.Loader upsamplers;
    /** The turn to run a prompt upsampler ({@link #upsampling}): one at a time, in the order asked. */
    private final UpsampleTurns upsampleTurns = new UpsampleTurns();

    Studio(Catalog catalog, long budgetBytes, Duration idleTimeout, Set<Catalog.Kind> stubs, Path outputs) throws IOException {
        this(catalog, budgetBytes, idleTimeout, stubs, outputs, LlamaModel::kvCacheBytes);
    }

    /** {@link #Studio(Catalog, long, Duration, Set, Path)} with this budget, which health says with where it came from. */
    Studio(Catalog catalog, Budget budget, Duration idleTimeout, Set<Catalog.Kind> stubs, Path outputs) throws IOException {
        this(catalog, budget.bytes(), idleTimeout, stubs, outputs);
        this.budget = budget;
    }

    /** The pool's budget, and where it came from. */
    Budget budget() { return budget; }

    /** {@link #Studio(Catalog, long, Duration, Set, Path)}, with the KV cache sized by {@code kvCache}: a test's. */
    Studio(Catalog catalog, long budgetBytes, Duration idleTimeout, Set<Catalog.Kind> stubs, Path outputs,
           ToLongBiFunction<String, Integer> kvCache) throws IOException {
        // a stub chats with no template: nothing is read, and the engine library isn't loaded to list models
        this(catalog, budgetBytes, idleTimeout, stubs, outputs, kvCache,
                stubs.contains(Catalog.Kind.chat) ? gguf -> Set.of() : LlamaModel::templateTraits);
    }

    /**
     * {@link #Studio(Catalog, long, Duration, Set, Path, ToLongBiFunction)}, with a chat model's template read by
     * {@code templates}: a test's.
     */
    Studio(Catalog catalog, long budgetBytes, Duration idleTimeout, Set<Catalog.Kind> stubs, Path outputs,
           ToLongBiFunction<String, Integer> kvCache, Function<Path, Set<Capability>> templates) throws IOException {
        // a stub image model's prompt is rewritten by a stub, so that nothing loads on the GPU for it either
        this(catalog, budgetBytes, idleTimeout, stubs, outputs, kvCache, templates,
                stubs.contains(Catalog.Kind.image) ? Engines.stubUpsampler() : PromptUpsampler.LLAMA);
    }

    /**
     * {@link #Studio(Catalog, long, Duration, Set, Path, ToLongBiFunction, Function)}, with an image set's prompt
     * upsampler loaded by {@code upsamplers} ({@link #upsamplers}): a test's.
     */
    Studio(Catalog catalog, long budgetBytes, Duration idleTimeout, Set<Catalog.Kind> stubs, Path outputs,
           ToLongBiFunction<String, Integer> kvCache, Function<Path, Set<Capability>> templates,
           PromptUpsampler.Loader upsamplers) throws IOException {
        this(catalog, budgetBytes, idleTimeout, stubs, outputs, kvCache, templates, upsamplers, penalty -> {});
    }

    /**
     * {@link #Studio(Catalog, long, Duration, Set, Path, ToLongBiFunction, Function, PromptUpsampler.Loader)}, with
     * each stub chat's frequency penalty told to {@code stubPenalties} ({@link #stubPenalties}): a test's.
     */
    Studio(Catalog catalog, long budgetBytes, Duration idleTimeout, Set<Catalog.Kind> stubs, Path outputs,
           ToLongBiFunction<String, Integer> kvCache, Function<Path, Set<Capability>> templates,
           PromptUpsampler.Loader upsamplers, java.util.function.Consumer<Double> stubPenalties) throws IOException {
        this.stubPenalties = stubPenalties;
        this.upsamplers = upsamplers;
        this.kvCache = kvCache;
        this.templates = templates;
        this.catalog = catalog;
        this.budgetBytes = budgetBytes;
        this.budget = Budget.set(budgetBytes);
        this.pool = new ModelPool(budgetBytes, idleTimeout);
        this.stubs = Set.copyOf(stubs);
        this.outputs = Files.createDirectories(outputs);
    }

    Catalog catalog() { return catalog; }

    Path outputs() { return outputs; }

    Set<Catalog.Kind> stubs() { return stubs; }

    boolean stubbed(Catalog.Kind kind) { return stubs.contains(kind); }

    /** The model, found in the catalogue, ready to load; fails with why it can't be. */
    Catalog.Model model(String id, Catalog.Kind kind) { return withFiles(known(id, kind)); }

    /** The model, found in the catalogue as this kind, whether its files are here or not: a server may run it. */
    @Override public Catalog.Model known(String id, Catalog.Kind kind) {
        Catalog.Model m = catalog.find(id).orElseThrow(() -> new IllegalArgumentException("no model " + id + " in the cache"));
        if (m.kind() != kind) throw new IllegalArgumentException(id + " is a " + m.kind() + " model, not a " + kind + " model");
        return m;
    }

    /** The model, if its files are here to load it from; fails saying which aren't. */
    static Catalog.Model withFiles(Catalog.Model m) {
        if (!m.available()) throw new IllegalArgumentException(m.id() + " is missing files: " + m.parts().stream()
                .filter(p -> !p.present()).map(p -> p.repo() + " " + p.file()).toList());
        return m;
    }

    /**
     * The model without its audio VAE, for a video asked for without sound: audio_vae_path is set when the model loads,
     * so this is a model of its own in the pool, beside the one with audio.
     */
    Catalog.Model silent(Catalog.Model m) {
        if (m.path("audio_vae") == null) return m;
        return variants.computeIfAbsent(m.id() + "+silent", id -> m.without("audio_vae", "+silent", " (no audio)"));
    }

    /**
     * The image model {@code m} with {@code encoder} in place of its own text encoder ({@code llm}), once
     * {@link TextEncoders#refusal} finds it of the shape the model was trained with, read from the headers alone, before
     * anything loads (#813). Another model to the pool, keyed as a Fornax4j Server keys it
     * ({@link LocalModels#variantKey}: the model's id and the file's real path), so a request with it and one without
     * never share a loaded model, and two with the same file, however each named it, do. That key has a path in it, so
     * it is never listed: {@link #status} lists the model it is a variant of as loaded while it is, and
     * {@link #unload(String)} of that model unloads it too.
     *
     * @throws IllegalArgumentException for a model with no text encoder of its own, a file that is no text encoder
     *                                  Fornax4j can read, or one of another shape, naming both shapes, as
     *                                  {@code fornax image --text-encoder} refuses it; or a file gone since it was found
     */
    Catalog.Model withTextEncoder(Catalog.Model m, Path encoder) {
        Path own = m.path("llm");
        if (own == null) throw new IllegalArgumentException(m.name() + " has no text encoder of its own to put another in place of");
        ModelSet set = Catalog.set(m);
        var why = TextEncoders.refusal(set != null ? set.id() : m.id(), own, encoder);
        if (why.isPresent()) throw new IllegalArgumentException(why.get());
        Path real;
        try { real = encoder.toRealPath(); }
        catch (IOException e) { throw new IllegalArgumentException(encoder.getFileName() + " is gone from the cache"); }
        return variants.computeIfAbsent(LocalModels.variantKey(m.id(), "llm", real),
                key -> m.with(catalog.part("llm", encoder), key));
    }

    /**
     * The files of the models the pool holds, loaded or loading, by repo and path: the files view doesn't delete these
     * ({@link CachedFiles#delete}).
     */
    Set<CachedFiles.RepoFile> filesInUse() {
        Set<CachedFiles.RepoFile> out = new HashSet<>();
        Map<String, Catalog.Model> listed = null;   // the catalogue, scanned once, and only if a held model isn't a variant
        for (var e : pool.entries()) {
            if (!e.loaded() && !e.loading() && !e.inUse()) continue;   // unloaded: its slot stays, its files are free
            Catalog.Model m = variants.get(e.key());
            if (m == null) {
                if (listed == null) listed = catalog.models().stream().collect(Collectors.toMap(Catalog.Model::id, x -> x, (a, b) -> a));
                m = listed.get(e.key());
            }
            // a text encoder from elsewhere than the cache (repo null) is no file the files view lists
            if (m != null) m.parts().stream().filter(p -> p.repo() != null)
                    .forEach(p -> out.add(new CachedFiles.RepoFile(p.repo(), p.file())));
        }
        return out;
    }

    /** Whether the pool holds the model {@code id} loaded: a chat model a vision model answers for isn't, itself. */
    boolean isLoaded(String id) {
        return pool.entries().stream().anyMatch(e -> e.key().equals(id) && e.loaded());
    }

    /**
     * Whether using the model now would load it first (so a request can say it is loading): not for a chat model a loaded
     * vision model answers for (#991).
     */
    boolean isLoaded(Catalog.Model m) {
        return isLoaded(m.id()) || answered(m);
    }

    /** Whether {@code m} is a chat model a loaded vision model of its GGUF answers for (#991). */
    private boolean answered(Catalog.Model m) {
        return m.kind() == Catalog.Kind.chat && m.path("gguf") != null && !sharers(m.id(), m.path("gguf"), Catalog.Kind.chat).isEmpty();
    }

    /** The context the model is loaded with in the pool, or 0 when it isn't loaded (or takes none). */
    private int heldContext(String id) {
        for (var e : pool.entries())
            if (e.key().equals(id) && e.loaded() && e.variant() instanceof Integer n) return n;
        return 0;
    }

    /**
     * Borrows the model, loading it first if it isn't loaded, a language model with the context a load without a size
     * gives it ({@link #defaultContext}). Close the lease to give it back; it stays loaded. A chat model is lent the
     * loaded vision model of its GGUF, if there is one of the context its own copy has (or any, with no copy), so the
     * weights aren't loaded twice (#991); the lease is then that vision model's.
     */
    <M extends AutoCloseable> ModelPool.Lease<M> lease(Catalog.Model m, Class<M> type) { return lease(m, type, 0); }

    /**
     * {@link #lease(Catalog.Model, Class)}, loading a language model, if this loads it, with {@code contextLength} (0: the
     * default). The context is the model's variant in the pool ({@link ModelPool.Entry#variant}), so the pool keeps the
     * size it has: a size asked for ({@code contextLength} above 0) must be the one it has, if it is loaded or loading
     * ({@link VariantMismatchException}); without one, it is lent with whatever it has.
     */
    private <M extends AutoCloseable> ModelPool.Lease<M> lease(Catalog.Model m, Class<M> type, int contextLength) {
        Path gguf = m.kind() == Catalog.Kind.chat || m.kind() == Catalog.Kind.vision ? m.path("gguf") : null;
        if (gguf != null) languageModels.put(m.id(), m);
        if (m.kind() == Catalog.Kind.chat && gguf != null) {
            // a chat copy loaded with another context than the vision model's was asked for so: it is used, and kept
            var shared = visionLoad(m, gguf, contextLength > 0 ? contextLength : heldContext(m.id()));
            if (shared != null) {
                @SuppressWarnings("unchecked") ModelPool.Lease<M> lent = (ModelPool.Lease<M>) shared;
                unloadIdle(m.id());   // its own copy, if one was loaded before the vision model was
                return lent;
            }
        }
        // A stub loads nothing, so it holds nothing of the budget; a language model holds its KV cache besides its weights.
        int context = takesContext(m) ? (contextLength > 0 ? contextLength : defaultContext(m)) : 0;
        // a header that can't be read for it counts no KV cache, as before sizes: the engine's load then says what is wrong
        long size = stubbed(m.kind()) ? 0 : m.sizeBytes() + (context > 0 ? Math.max(0, kvOrNone(m, context)) : 0);
        var lease = pool.acquire(m.id(), size, 1, ModelPool.Admission.ON_DEMAND, context > 0 ? context : null,
                contextLength > 0, () -> type.cast(load(m, context)));
        // the vision model answers chat now, so a chat model's copy of the same weights is let go once it is idle; not
        // one loaded with another context, which a chat request then still uses (visionLoad)
        if (m.kind() == Catalog.Kind.vision && gguf != null)
            for (String chat : sharers(m.id(), gguf, Catalog.Kind.vision))
                if (heldContext(chat) == heldContext(m.id())) unloadIdle(chat);
        return lease;
    }

    /**
     * A lease of the loaded vision model of {@code chat}'s GGUF, which answers chat too (#991); null when none is loaded,
     * it is stubbed and the chat model isn't (or the other way round), or it has another context than {@code contextLength}
     * (0: any).
     * Loads nothing: a chat model alone loads without the vision model's projector.
     */
    private ModelPool.Lease<Engines.Chat> visionLoad(Catalog.Model chat, Path gguf, int contextLength) {
        for (String vision : sharers(chat.id(), gguf, Catalog.Kind.chat)) {
            try {
                return pool.acquire(vision, 0, 1, ModelPool.Admission.EXISTING, contextLength > 0 ? contextLength : null,
                        contextLength > 0, () -> { throw new IllegalStateException("not loaded"); });
            } catch (org.fornax4j.NotLoadedException | VariantMismatchException e) {
                // unloaded since, or of another context than the one asked for: the chat model loads its own
            }
        }
        return null;
    }

    /**
     * The other models leased of the same GGUF as {@code id}: the vision ones, for a chat model ({@code kind} chat), or
     * the chat ones, for a vision model; of those the pool holds loaded, stubbed as {@code id}'s kind is or isn't.
     */
    private List<String> sharers(String id, Path gguf, Catalog.Kind kind) {
        Catalog.Kind other = kind == Catalog.Kind.chat ? Catalog.Kind.vision : Catalog.Kind.chat;
        if (stubbed(kind) != stubbed(other)) return List.of();
        Set<String> loaded = pool.entries().stream().filter(ModelPool.Entry::loaded).map(ModelPool.Entry::key).collect(Collectors.toSet());
        return languageModels.values().stream()
                .filter(m -> !m.id().equals(id) && m.kind() == other && gguf.equals(m.path("gguf")) && loaded.contains(m.id()))
                .map(Catalog.Model::id).sorted().toList();
    }

    /** Unloads the model if it is loaded and not in use; one in use stays until it is idle, and the pool's reaper unloads it. */
    private void unloadIdle(String id) {
        if (pool.entries().stream().anyMatch(e -> e.key().equals(id) && e.loaded() && !e.inUse())) pool.unload(id);
    }

    /** Seconds the model's last load took, or null if this run hasn't loaded it. */
    Double loadSeconds(String id) { return loadSeconds.get(id); }

    /**
     * Holds {@code bytes} of the budget for a request's own memory while it runs ({@link ModelPool#hold}): a
     * transcription's copies of its audio (#670), counted as a server counts them (#460), so a load meanwhile
     * finds them taken. Admitted as a request's load is, unloading unused models to make room; refused with a
     * {@link org.fornax4j.NoRoomException} naming {@code what} when there is none. Close it when done.
     */
    ModelPool.Hold hold(String what, long bytes) { return pool.hold(what, bytes); }

    /**
     * What loads an image set's prompt upsampler ({@link PromptUpsampler#LLAMA}, or with image models stubbed a stub):
     * it isn't one of the pool's models, as it is loaded, asked and freed within a request, but its memory is held
     * from the pool's budget meanwhile, one request at a time ({@link #upsampling}).
     */
    PromptUpsampler.Loader upsamplers() { return upsamplers; }

    /**
     * The studio's turn to run a prompt upsampler of about {@code bytes} ({@link #upsamplers}), its memory held from
     * the pool's budget for the turn ({@link #hold}); closing it gives both back. One request upsamples at a time, the
     * others waiting in the order they asked ({@link UpsampleTurns}), so that two requests never load two copies of a
     * model larger than the image model's own files. A waiting request asks {@code wanted} each second, and once more
     * when its turn comes, and gives up once it says no (the page has gone: a stream sees that within about a tenth of
     * a second on Linux and macOS, {@link Sse#open}). The hold is not waited for: with no room for it once the turn
     * comes, as when another request's image model is drawing and can't be unloaded, it is refused, as the pool
     * refuses a hold.
     *
     * @throws CancellationException once {@code wanted} says no, or the wait is interrupted (the interrupt kept)
     * @throws org.fornax4j.NoRoomException with no room for the hold
     */
    ModelPool.Hold upsampling(String what, long bytes, BooleanSupplier wanted) {
        Runnable giveBack = upsampleTurns.take(wanted);
        ModelPool.Hold held;
        try {
            held = pool.hold(what, bytes);
        } catch (RuntimeException | Error e) {
            giveBack.run();
            throw e;
        }
        var given = new AtomicBoolean();
        return () -> {
            if (!given.compareAndSet(false, true)) return;
            try { held.close(); } finally { giveBack.run(); }
        };
    }

    /** Requests waiting their turn to upsample now ({@link #upsampling}). */
    int upsamplesWaiting() { return upsampleTurns.waiting(); }

    /** What requests hold of the pool's budget now of their own ({@link #hold}, {@link #upsampling}). */
    long workingBytes() { return pool.workingBytes(); }

    /**
     * Unloads the model, and its variants with another text encoder ({@link #withTextEncoder}), which no listing names
     * and so nothing else unloads: an unload is how the person gets the model's memory back. A variant made otherwise
     * (LTX without its audio) is listed, and unloaded, by its own id. A chat model a loaded vision model answers for is
     * listed as loaded in that model's memory (#991), so its unload unloads that vision model too; not one of another
     * context than the chat model's own copy, which answers no chat request while that copy is loaded.
     */
    boolean unload(String id) {
        int had = heldContext(id);   // its own copy's, before it goes: 0 when the row is the vision model's alone
        boolean unloaded = pool.unload(id);
        for (var e : pool.entries())
            if (!e.key().equals(id) && LocalModels.variantOf(e.key()).equals(id)) unloaded |= pool.unload(e.key());
        Catalog.Model chat = languageModels.containsKey(id) ? languageModels.get(id) : catalog.find(id).orElse(null);
        if (chat != null && answered(chat))
            for (String vision : sharers(id, chat.path("gguf"), Catalog.Kind.chat))
                if (had == 0 || heldContext(vision) == had) unloaded |= pool.unload(vision);
        return unloaded;
    }

    /** Every model not in use; pinned ones only with {@code includePinned}, as {@link ModelPool#unloadAll(boolean)}. */
    void unloadAll(boolean includePinned) { pool.unloadAll(includePinned); }

    /**
     * Loads the catalogue's model {@code id} into the pool, unless it is loaded: its files must be here. A language model
     * is loaded with {@code contextLength} tokens, or for 0 the default; one loaded already with another size keeps it,
     * and a size asked for is then refused, as a server refuses it.
     *
     * @throws ModelListing.ContextRefusal a size past the model's window, for a model that takes none, or other than it has
     */
    @Override public Map<String, Object> load(String id, int contextLength) {
        var m = model(id, catalog.find(id).orElseThrow(() -> new IllegalArgumentException("no model " + id)).kind());
        if (contextLength > 0) checkSize(m, contextLength);
        try (var lease = lease(m, AutoCloseable.class, contextLength)) {
            lease.model();
        } catch (VariantMismatchException e) {   // loaded, or loading, with another size: it keeps it
            Object has = e.held();
            throw new ModelListing.ContextRefusal(m.name() + " is loaded with a context of " + has + " tokens, not "
                    + contextLength + ": unload it first to load it with another", 409, Placement.REFUSED_CONTEXT_MISMATCH,
                    has instanceof Integer n ? Json.obj("contextLength", n) : Map.of());
        }
        return Json.obj("id", id, "loaded", true, "loadSeconds", loadSeconds(id));
    }

    /** A size asked for the model: refused for one that takes none, and past the window it was trained for. */
    private void checkSize(Catalog.Model m, int contextLength) {
        requireTakesContext(m);
        int window = window(m);
        if (window > 0 && contextLength > window)
            throw new ModelListing.ContextRefusal(m.name() + " was trained for a context of at most " + window + " tokens, not "
                    + contextLength, 400, Placement.REFUSED_CONTEXT_TOO_LARGE, Json.obj("maxContextLength", window));
    }

    /** Refuses a size for a model that takes none, as a server does: an image model's memory doesn't depend on one. */
    private void requireTakesContext(Catalog.Model m) {
        if (!takesContext(m))
            throw new ModelListing.ContextRefusal(m.name() + " takes no context size: it is loaded with its own", 400,
                    Placement.REFUSED_CONTEXT_UNSUPPORTED, Map.of());
    }

    /**
     * What loading the model with each size would take here, and whether the pool would let it in now (a strict load's
     * check, the model itself counted unloaded: {@link ModelPool#room}), as {@link ModelListing#estimate} gives it.
     */
    @Override public List<Map<String, Object>> estimate(String id, List<Integer> contextLengths) {
        int[] sizes = ModelListing.sizes(contextLengths);
        var m = model(id, catalog.find(id).orElseThrow(() -> new IllegalArgumentException("no model " + id)).kind());
        requireTakesContext(m);
        int window = window(m);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int n : sizes) {
            // a stub holds nothing, as its lease takes nothing
            long memory = stubbed(m.kind()) ? 0 : kvOrNone(m, n);
            if (memory >= 0 && !stubbed(m.kind())) memory += m.sizeBytes();
            var room = pool.room(id, stubbed(m.kind()) ? 0 : Math.max(memory, m.sizeBytes()));
            boolean tooLarge = window > 0 && n > window;
            boolean fits = !tooLarge && room.fits();
            out.add(Json.obj("contextLength", n, "memoryBytes", memory, "fits", fits, "budgetBytes", room.budgetBytes(),
                    "availableBytes", room.freeBytes(), "reason", fits ? null
                            : tooLarge ? Placement.REFUSED_CONTEXT_TOO_LARGE : Placement.REFUSED_NO_ROOM));
        }
        return out;
    }

    /**
     * Whether a load of the model may choose its context: a language model's (chat, or vision) from a GGUF. A stub's too,
     * which keeps the size it was loaded with as the engine would, and holds no memory for it.
     */
    boolean takesContext(Catalog.Model m) {
        return (m.kind() == Catalog.Kind.chat || m.kind() == Catalog.Kind.vision) && m.path("gguf") != null;
    }

    /**
     * The context a load without a size gives the model: its defaults' {@code contextSize} (8192 where it says none),
     * capped at the window it was trained for, as a context past it is one the model doesn't know what to do with.
     */
    int defaultContext(Catalog.Model m) {
        int set = (int) Json.num(m.defaults(), "contextSize", 8192), window = window(m);
        return window > 0 ? Math.min(set, window) : set;
    }

    /** The longest context the model's GGUF says it was trained for, in tokens; 0 where it doesn't say, or isn't here. */
    int window(Catalog.Model m) {
        Path gguf = m.path("gguf");
        if (gguf == null || !Files.isRegularFile(gguf)) return 0;
        return windows.computeIfAbsent(stamp(gguf), k -> {
            Integer n = ModelFacts.of(gguf, false).contextLength();
            return n == null ? 0 : n;
        });
    }

    /**
     * The KV cache the model holds at {@code contextLength} tokens, rounded up to 256 as llama.cpp loads it (one slot, as
     * the studio runs one request at a time on a model).
     *
     * @throws IllegalStateException where the GGUF's header can't be read for it
     */
    private long kv(Catalog.Model m, int contextLength) {
        Path gguf = m.path("gguf");
        int tokens = (int) Math.min(Integer.MAX_VALUE, (contextLength + 255L) / 256 * 256);
        return kvBytes.computeIfAbsent(stamp(gguf) + ":" + tokens, k -> kvCache.applyAsLong(gguf.toString(), tokens));
    }

    /**
     * {@link #kv}, or -1 where it can't be told: a header that can't be read, or no engine library here to read it with
     * (its {@link LinkageError}). An estimate then says so rather than failing every size, and a load counts its weights.
     */
    private long kvOrNone(Catalog.Model m, int contextLength) {
        try { return kv(m, contextLength); }
        catch (RuntimeException | LinkageError e) { return -1; }
    }

    /** A file by its path, size and time: read again once it changes. */
    private static String stamp(Path file) {
        try { return file + ":" + Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis(); }
        catch (IOException e) { return file.toString(); }
    }

    /** {@code "*"}: every model not in use, as {@link #unloadAll}; else that one, whether it was loaded. */
    @Override public Map<String, Object> unload(String id, boolean includePinned) {
        if (id.equals("*")) {
            unloadAll(includePinned);
            return Json.obj("id", id, "unloaded", true, "includePinned", includePinned);
        }
        return Json.obj("id", id, "unloaded", unload(id));
    }

    /** Studio pins no model on this computer: a model here stays loaded while there is room for it, or until it is idle. */
    @Override public Map<String, Object> pin(String id, boolean pinned, int contextLength) {
        throw new IllegalArgumentException("Studio pins models on a Fornax4j Server only, not on this computer");
    }

    /** Loads the model with its engine; a language model with {@code context} tokens. */
    private AutoCloseable load(Catalog.Model m, int context) {
        loading.add(m.id());
        long t0 = System.nanoTime();
        try {
            AutoCloseable model = switch (m.kind()) {
                case chat -> stubbed(m.kind()) ? Engines.stubChat(stubPenalties)
                        : Engines.llama(m, context);
                case image -> stubbed(m.kind()) ? Engines.stubPainter() : Engines.diffusion(m);
                case song -> stubbed(m.kind()) ? Engines.stubSinger()
                        : m.engine().equals("yue2.cpp") ? Engines.yue2(m) : Engines.aceStep(m);
                case video -> stubbed(m.kind()) ? Engines.stubFilmmaker(m.path("audio_vae") != null) : Engines.ltx(m);
                case vision -> stubbed(m.kind()) ? Engines.stubSeer(stubPenalties)
                        : Engines.vision(m, context);
                case transcription -> stubbed(m.kind()) ? Engines.stubScribe(Json.bool(m.defaults(), "words", true))
                        : m.engine().equals("whisper.cpp") ? Engines.whisper(m) : Engines.qwen3Asr(m);
                // no catalogue model here is one (known finds none): each is a server's, for its other clients
                case embedding, speech, stems, rerank -> throw new IllegalArgumentException(
                        m.id() + " is a server's " + m.kind() + " model: Studio runs none here");
            };
            loadSeconds.put(m.id(), (System.nanoTime() - t0) / 1e9);
            return model;
        } finally {
            loading.remove(m.id());
        }
    }

    /** The Models panel's view: every model in the catalogue, what the pool holds of it, and the memory in use. */
    @Override public Map<String, Object> status() {
        List<Catalog.Unreadable> unreadable = new ArrayList<>();
        List<Object> models = listed(catalog.models(unreadable));   // one scan for both lists
        var status = memory();
        status.put("cacheRoot", catalog.root().toString());
        status.put("models", models);
        status.put("unreadable", unreadable.stream().map(u -> Json.obj("repo", u.repo(), "file", u.file(),
                "path", u.path().toString(), "reason", u.reason())).toList());
        return status;
    }

    /**
     * This computer's video models, the presets and the fine-tunes of them kept here, each as {@link #status} lists it:
     * available by its files here, with its parts and size. {@link ServerModels} lists them with the shared server, where
     * Studio makes no video yet, so that the models downloaded here are seen there, not run (#1395).
     */
    List<Object> videoModels() {
        List<Catalog.Model> videos = new ArrayList<>(catalog.videoPresets());
        videos.addAll(catalog.fineTunePresets(List.copyOf(videos)));
        return listed(videos);
    }

    /** The models {@code all} (a list this may add to) in the status's shape, with what the pool holds of each. */
    private List<Object> listed(List<Catalog.Model> all) {
        Map<String, ModelPool.Entry> entries = new java.util.HashMap<>();
        for (var e : pool.entries()) entries.put(e.key(), e);
        List<Object> models = new ArrayList<>();
        Set<Catalog.Kind> kinds = all.stream().map(Catalog.Model::kind).collect(Collectors.toSet());
        // A variant is listed while the pool holds it, so it can be seen, and unloaded, as any other model; but not one
        // with another text encoder, whose id has the encoder's path in it: its model is listed as loaded, and in use,
        // while it is, and unloading that model unloads it (#813).
        Set<String> variantLoaded = new HashSet<>(), variantInUse = new HashSet<>();
        for (var e : entries.values()) {
            String of = LocalModels.variantOf(e.key());
            if (of.equals(e.key()) || !e.loaded()) continue;
            variantLoaded.add(of);
            if (e.inUse()) variantInUse.add(of);
        }
        Set<String> loadingNow = loading.stream().map(LocalModels::variantOf).collect(Collectors.toSet());   // as loaded
        // what each model holds of the pool's memory while loading or loaded, its variants with another text encoder in it
        Map<String, Long> resident = new java.util.HashMap<>();
        for (var e : entries.values())
            if (e.loaded() || e.loading()) resident.merge(LocalModels.variantOf(e.key()), e.sizeBytes(), Long::sum);
        for (var v : variants.values())
            if (!v.id().contains(LocalModels.VARIANT) && kinds.contains(v.kind()) && entries.containsKey(v.id())
                    && entries.get(v.id()).loaded()) all.add(v);
        // a chat model whose GGUF a loaded vision model answers for is loaded too, in that model's memory (#991)
        // in the context that model has (#991), unless the chat model is loaded on its own too
        Map<String, Object> sharedLoad = new java.util.HashMap<>();
        for (Catalog.Model m : all)
            if (m.kind() == Catalog.Kind.chat && m.path("gguf") != null) {
                var by = sharers(m.id(), m.path("gguf"), Catalog.Kind.chat);
                if (!by.isEmpty()) {   // loaded since the snapshot above: its context, then, is the default's
                    var v = entries.get(by.getFirst());
                    sharedLoad.put(m.id(), v == null ? null : v.variant());
                }
            }
        for (Catalog.Model m : all) {
            var e = entries.get(m.id());
            boolean loaded = e != null && e.loaded() || variantLoaded.contains(m.id()) || sharedLoad.containsKey(m.id());
            Object held = e != null && e.loaded() ? e.variant() : sharedLoad.containsKey(m.id()) ? sharedLoad.get(m.id()) : e != null ? e.variant() : null;
            List<Object> parts = new ArrayList<>();
            for (var p : m.parts()) parts.add(Json.obj("role", p.role(), "repo", p.repo(), "file", p.file(), "present", p.present()));
            models.add(Json.obj(
                    "id", m.id(), "kind", m.kind().name(), "name", m.name(), "engine", m.engine(),
                    "available", m.available(), "sizeBytes", m.sizeBytes(), "parts", parts, "defaults", m.defaults(),
                    "loaded", loaded, "inUse", e != null && e.inUse() && e.loaded() || variantInUse.contains(m.id()), "loading", loadingNow.contains(m.id()),
                    "lastUsed", e == null ? null : e.lastUsed().toString(), "loadSeconds", loadSeconds.get(m.id()),
                    "stub", stubbed(m.kind()), "license", m.license(), "residentBytes", resident.getOrDefault(m.id(), 0L),
                    // a chat model whose card says it is a text encoder for image models: which presets take it (#758)
                    "textEncoderFor", catalog.textEncoderFor(m),
                    "capabilities", Catalog.wire(Catalog.traits(m, templates)), "takesContext", takesContext(m),
                    "contextLength", takesContext(m) ? (held instanceof Integer n ? n : defaultContext(m)) : null,
                    "maxContextLength", takesContext(m) && window(m) > 0 ? window(m) : null));
        }
        return models;
    }

    /** This computer's memory, as the status gives it: the pool's budget and what it holds, the GPU's, and the stubs. */
    Map<String, Object> memory() {
        return Json.obj("budgetBytes", budgetBytes, "loadedBytes", pool.loadedBytes(), "gpu", gpu(MemoryReader.thisMachine()),
                "stubs", stubs.stream().map(Enum::name).sorted().toList());
    }

    /**
     * The GPU memory the whole system is using, where the driver tells it (amdgpu's): VRAM, and GTT, the system memory
     * the GPU maps, which is most of it on an APU such as Strix Halo. Elsewhere, an empty list. This is every process's
     * use, not only the studio's: the pool's own estimate is beside it in the status.
     */
    static List<Object> gpu(MemoryReader reader) {
        List<Object> out = new ArrayList<>();
        for (var c : reader.gpus()) {
            if (c.vramTotal() == null && c.gttTotal() == null) continue;   // used without a total says nothing to the meter
            out.add(Json.obj("card", c.card(), "vramUsed", c.vramUsed(), "vramTotal", c.vramTotal(), "gttUsed", c.gttUsed(), "gttTotal", c.gttTotal()));
        }
        return out;
    }

    @Override public void close() { pool.close(); }

    /**
     * Unloads every model, waiting at most {@code timeout} for the loads and requests under way
     * ({@link ModelPool#close(Duration)}): the server's shutdown, so a stuck load doesn't keep it from exiting.
     *
     * @return the models still loading or in use when the time ran out
     */
    List<ModelPool.Entry> close(Duration timeout) { return pool.close(timeout); }
}
