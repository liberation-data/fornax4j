package org.fornax4j;

import org.fornax4j.internal.LoadEstimate;
import org.fornax4j.internal.LoadProgress;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Keeps models loaded between uses, the way ComfyUI does, within a memory budget.
 *
 * <pre>{@code
 * var pool = new ModelPool(96L << 30, Duration.ofMinutes(10));   // 96 GB budget, unload after 10 idle minutes
 * try (var lease = pool.acquire("qwen3-4b", ModelPool.sizeOf(gguf), () -> new LlamaModel(gguf.toString()))) {
 *     lease.model().chat(...);
 * }
 * }</pre>
 *
 * <ul>
 *   <li>A model loads on first {@link #acquire} and stays loaded after its lease closes.</li>
 *   <li>Loading a model that would exceed the budget first unloads idle models, least recently used first. Models in
 *       use are never unloaded, nor are pinned ones ({@link #pin}): only {@link #unpin}, {@link #unload} or
 *       {@link #unloadAll(boolean) unloadAll(true)} lets one go. A model counts against the budget from the moment its
 *       load starts, so two loads at once make room for both.</li>
 *   <li>Every load keeps the machine's free-memory floor ({@link #defaultFloorBytes}), within the budget too: its free
 *       memory, less the model, must be at least that. Idle unpinned models are unloaded to keep it as they are to fit
 *       the budget, least recently used first. If what is left still doesn't fit in the budget, the load may go over it
 *       while the floor holds. Otherwise, and past the budget where free memory can't be read, {@code acquire} throws
 *       {@link NoRoomException}, naming the models that hold the budget. Where free memory can't be read, the budget
 *       alone decides. On a Mac, where what reads as free may read low while a model's file is mapped
 *       ({@link Memory.Trust#MAY_READ_LOW}), the floor holds only a load over the budget: one within it is let in, with
 *       a warning in the log where the reading says it would break the floor (#1440). While macOS says its memory is
 *       under pressure ({@code kern.memorystatus_vm_pressure_level} at warning or critical), no load is let in, within
 *       the budget or over it (#1441). The budget alone is an estimate, from file sizes; the floor is what keeps the machine usable. A
 *       budget over the machine's memory less the floor is allowed, with a warning in the log: the floor, not the
 *       budget, then refuses loads first.</li>
 *   <li>An explicit load and a pin make room as a request's load does, a pin within the pin cap besides ({@link #pin}):
 *       there is one way a model is let in ({@link Admission#ON_DEMAND}). {@link Admission#EXISTING} loads nothing: it
 *       lends a model only if it is loaded already.</li>
 *   <li>Models idle longer than {@code idleTimeout} are unloaded in the background ({@code null} = never), pinned ones
 *       aside.</li>
 *   <li>Each model's loads are timed and counted, and its unloads counted by why ({@link Churn}, in its
 *       {@link Entry}), for as long as the pool lasts: counts and times only. A load can be told, as it begins, which
 *       models were unloaded to make room for it and about how long it will take ({@link Loading}).</li>
 *   <li>A model has one user at a time (engine instances aren't thread-safe): {@code acquire} waits for it. One
 *       that serves several requests at once (a language model with slots) is acquired with its concurrency, and
 *       has that many users at once; it is unloaded only once all of them are done with it.</li>
 *   <li>A model that has failed ({@link FailableModel}) isn't lent again: it is closed, which gives its memory back, and
 *       the next {@code acquire} loads it anew. Should its close keep its memory (it failed part-way too, as when the
 *       device is lost), that memory lasts until the process ends: it counts against the budget of every pool, and while
 *       there is any, no load goes past the budget. A key whose close kept its memory twice, or failed models keeping
 *       memory past a quarter of the budget (two or more), or four of them, make {@code acquire} throw
 *       {@link ModelFailedException}: restart the process.</li>
 *   <li>A failure that says the device was lost ({@link ModelFailedException#deviceLost()}) stops every load in the
 *       process: from then on, an {@code acquire} that would load throws a {@link ModelFailedException} with that
 *       message, without trying. Models still loaded and well are lent as before.</li>
 * </ul>
 *
 * Sizes are the caller's estimate of memory used, usually the size of the weight files ({@link #sizeOf}).
 */
public final class ModelPool implements AutoCloseable {

    /**
     * The budget where the machine's memory can't be read ({@link Budget#of}). Elsewhere a pool whose owner doesn't
     * choose one gets the machine's: Fornax4j Server's default, Studio's and the in-process providers'
     * ({@link InProcessProvider}), so a model fits the same way in each.
     */
    public static final long DEFAULT_BUDGET_BYTES = 24L << 30;

    /** How long an unused model stays loaded when its owner doesn't choose: the server's and the providers' default. */
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofMinutes(15);

    /**
     * How {@link #acquire} may get a model that isn't loaded. The checks are made under the model's own loading lock and
     * the pool's accounting lock, so a request that waited behind an {@link #unload} is checked as things are then.
     */
    public enum Admission {
        /**
         * A load, whoever asks for it (a request, an explicit load, a pin): idle unpinned models are unloaded, least
         * recently used first, to fit it in the budget and keep the machine's free-memory floor, and if it still
         * doesn't fit in the budget, it goes over it only while the floor holds; a load that can't keep the floor is
         * refused ({@link NoRoomException}), though on a reading that may be low (a Mac's) only over the budget.
         */
        ON_DEMAND,
        /** Only a model already loaded is lent; one that isn't throws {@link NotLoadedException}, and nothing loads. */
        EXISTING
    }

    /** A model borrowed from the pool. Close it to give the model back (it stays loaded). */
    public interface Lease<M> extends AutoCloseable {
        M model();

        @Override void close();
    }

    /**
     * A snapshot of one pooled model. {@code loading} while its loader runs, with {@code loadFraction} from 0 to 1 where
     * the engine reports how far it has got ({@link LoadProgress}), else NaN. {@code pinned} when {@link #pin} keeps it
     * loaded: it is never unloaded to make room or for being idle. {@code variant} is what its owner loaded it as, or is
     * loading it as ({@link #acquire(String, long, int, Admission, Object, boolean, Supplier)}), or, pinned, what it was
     * loaded as before it failed (a pin outlasts that, so its owner can load it again as it was); null while it is none
     * of these, or for none: the pool compares it and nothing more. {@code churn} is how often it has loaded and been
     * unloaded, and how long its loads took ({@link Churn}). {@code onCpu} is whether the model loaded runs on the CPU, as
     * it says ({@link GpuWork#onCpu}, #1436): false while it isn't loaded, and for a model that isn't a {@code GpuWork}.
     */
    public record Entry(String key, long sizeBytes, boolean loaded, boolean inUse, Instant lastUsed, boolean loading,
                        double loadFraction, boolean pinned, Object variant, Churn churn, boolean onCpu) {
        /** Its churn never null: {@link Churn#NONE} for none. */
        public Entry {
            if (churn == null) churn = Churn.NONE;
        }

        /** An entry of a model not on the CPU: as before {@link #onCpu} was added. */
        public Entry(String key, long sizeBytes, boolean loaded, boolean inUse, Instant lastUsed, boolean loading,
                     double loadFraction, boolean pinned, Object variant, Churn churn) {
            this(key, sizeBytes, loaded, inUse, lastUsed, loading, loadFraction, pinned, variant, churn, false);
        }

        /** An entry with no churn counted: as before {@link #churn} was added. */
        public Entry(String key, long sizeBytes, boolean loaded, boolean inUse, Instant lastUsed, boolean loading,
                     double loadFraction, boolean pinned, Object variant) {
            this(key, sizeBytes, loaded, inUse, lastUsed, loading, loadFraction, pinned, variant, Churn.NONE);
        }

        /** An entry of no variant. */
        public Entry(String key, long sizeBytes, boolean loaded, boolean inUse, Instant lastUsed, boolean loading,
                     double loadFraction, boolean pinned) {
            this(key, sizeBytes, loaded, inUse, lastUsed, loading, loadFraction, pinned, null);
        }
    }

    /**
     * How often a pooled model has loaded and been unloaded, and how long its loads took, since the pool was made: counts
     * and times only, nothing of the requests that loaded it. Kept while the pool lasts, the model loaded or not.
     *
     * @param loads          the loads that finished, the first and each since
     * @param reloads        of those, the loads after the first: each a load of a model loaded before and unloaded since
     * @param unloadsForRoom unloads to make room for another model's load, or for a request's own memory ({@link #hold})
     * @param unloadsIdle    unloads for being idle past the pool's timeout
     * @param unloadsAsked   unloads asked for ({@link #unload}, {@link #unloadAll})
     * @param recentLoads    how long its last loads took, oldest first: at most {@link #RECENT_LOADS}
     */
    public record Churn(long loads, long reloads, long unloadsForRoom, long unloadsIdle, long unloadsAsked,
                        List<Duration> recentLoads) {
        /** How many load times are kept: enough for {@link #expectedLoad} to pass over one load that was slow. */
        public static final int RECENT_LOADS = 5;

        /** A model never loaded nor unloaded. */
        public static final Churn NONE = new Churn(0, 0, 0, 0, 0, List.of());

        /** @throws IllegalArgumentException for a negative count */
        public Churn {
            recentLoads = recentLoads == null ? List.of() : List.copyOf(recentLoads);
            if (loads < 0 || reloads < 0 || unloadsForRoom < 0 || unloadsIdle < 0 || unloadsAsked < 0)
                throw new IllegalArgumentException("counts can't be negative");
        }

        /** Its unloads, whatever for: to make room, for being idle, or asked for. */
        public long unloads() { return unloadsForRoom + unloadsIdle + unloadsAsked; }

        /** How long its last load took; null if it hasn't loaded. */
        public Duration lastLoad() { return recentLoads.isEmpty() ? null : recentLoads.getLast(); }

        /**
         * About how long its next load will take: the median of its {@link #recentLoads} (of an even number, the
         * shorter of the middle two), so that one load slower than the rest (its files not in the page cache yet)
         * doesn't decide it; null if it hasn't loaded.
         */
        public Duration expectedLoad() {
            if (recentLoads.isEmpty()) return null;
            List<Duration> sorted = new ArrayList<>(recentLoads);
            sorted.sort(null);
            return sorted.get((sorted.size() - 1) / 2);
        }
    }

    /**
     * A model unloaded to make room for a load ({@link Loading}).
     *
     * @param key      its pool key
     * @param bytes    what it held of the budget
     * @param lastLoad how long it took to load, last it loaded; null where it wasn't timed
     */
    public record Unloaded(String key, long bytes, Duration lastLoad) {}

    /**
     * A load beginning, as {@link #acquire(String, long, int, Admission, Object, boolean, Runnable, Consumer, Supplier)}
     * tells it, before its loader runs: the models unloaded to make room for it, least recently used first (none where
     * there was room), and about how long it will take: for a request's load, an explicit one and a pin alike.
     *
     * @param key          the pool key of the model loading
     * @param bytes        what it is held to of the budget
     * @param unloaded     the models unloaded for it, in the order unloaded
     * @param expectedLoad its own loads' {@link Churn#expectedLoad} where it has loaded before in this pool, else
     *                     {@link LoadEstimate} from its size
     * @param measured     whether {@code expectedLoad} is from its own loads rather than its size
     */
    public record Loading(String key, long bytes, List<Unloaded> unloaded, Duration expectedLoad, boolean measured) {
        public Loading { unloaded = List.copyOf(unloaded); }
    }

    /** Why a model is unloaded, as its {@link Churn} counts it: closing the pool counts as none. */
    private enum Why { ROOM, IDLE, ASKED, CLOSING }

    private final class Slot {
        final String key;
        /** How many leases at once. Unloading takes them all, so a model in use by anyone is never unloaded. */
        final int concurrency;
        // Not a ReentrantLock: a thread holding this model must not be able to "re-lock" it from makeRoom and evict it.
        final Semaphore use;
        /**
         * Held while the model loads, so of several leases taken at once, only the first loads it. A lock, not a
         * monitor: the others wait on it for the whole load, and on JDK 22 and 23 a virtual thread waiting for a
         * monitor pins its carrier.
         */
        final ReentrantLock loading = new ReentrantLock();
        volatile AutoCloseable model;
        volatile long size;
        /** The size of the model while its loader runs, held against the budget so a concurrent load counts it. */
        volatile long reserved;
        volatile Instant lastUsed = Instant.now();
        /** The load under way, while its loader runs. */
        volatile LoadProgress progress;
        /**
         * Kept loaded: never unloaded to make room or for being idle. Set and cleared under budgetLock, so that the
         * pin cap and makeRoom see it at one with the model. A model that fails keeps it, and is pinned once reloaded.
         */
        volatile boolean pinned;
        /**
         * What the model was loaded as, or is loading as: set under budgetLock with {@link #reserved} before its loader
         * runs, so that a lease asking for another sees it from then on; cleared when that load fails, but for a model
         * pinned, which keeps the one it was pinned as, to be loaded again as it was.
         */
        volatile Object variant;
        /**
         * Its {@link Churn}'s counts and load times, under its own monitor: a listing reads them without waiting for the
         * pool's accounting.
         */
        long loads, reloads, unloadsForRoom, unloadsIdle, unloadsAsked;
        final ArrayDeque<Duration> recentLoads = new ArrayDeque<>();

        Slot(String key, int concurrency) {
            this.key = key;
            this.concurrency = concurrency;
            this.use = new Semaphore(concurrency, true);
        }

        boolean tryAcquireAll() { return use.tryAcquire(concurrency); }
        void acquireAll() { use.acquireUninterruptibly(concurrency); }
        void releaseAll() { use.release(concurrency); }

        /** Its churn now. */
        synchronized Churn churn() {
            return new Churn(loads, reloads, unloadsForRoom, unloadsIdle, unloadsAsked, List.copyOf(recentLoads));
        }

        /** A load that finished, in {@code took}. */
        synchronized void loaded(Duration took) {
            if (loads > 0) reloads++;
            loads++;
            if (recentLoads.size() == Churn.RECENT_LOADS) recentLoads.removeFirst();
            recentLoads.addLast(took);
        }

        /** Its model dropped, for {@code why}. */
        synchronized void unloaded(Why why) {
            switch (why) {
                case ROOM -> unloadsForRoom++;
                case IDLE -> unloadsIdle++;
                case ASKED -> unloadsAsked++;
                case CLOSING -> {}
            }
        }

        /** What a load of {@code bytes} of it is told it will take ({@link Loading#expectedLoad}), from {@code churn}. */
        static Duration expectedLoad(Churn churn, long bytes) {
            Duration own = churn.expectedLoad();
            return own != null ? own : LoadEstimate.of(bytes);
        }
    }

    private final long budget;
    private final Duration idleTimeout;
    /**
     * The machine's free memory a load over the budget must leave, and a request's own memory where models load only
     * when told to ({@link #hold(String, long, Admission)}).
     */
    private final long floor;
    /** The most bytes pinned models may take. */
    private final long pinCap;
    private final MemoryReader memory;
    private final Map<String, Slot> slots = new LinkedHashMap<>();
    private final ScheduledExecutorService reaper;
    private volatile boolean closed;
    private final Stranded stranded;
    /** The sizes of failed models being closed, off the caller's thread: still held until the close says. Under budgetLock. */
    private long closing;
    /** What requests hold of their own while they run ({@link #hold}): their input and output, apart from any model. */
    private long working;
    /**
     * What of {@link #working} the requests haven't taken yet ({@link Hold#allocated}): the floor is held against it, as
     * against loads under way, since the machine's free memory doesn't show it yet. Under budgetLock.
     */
    private long unallocated;
    /**
     * Making room and reserving it are one step: two loads at once can't both take the same free space. Held only
     * around the accounting and the unloading of idle models (which other loads wait for), never while a loader runs,
     * and nothing blocks under it: makeRoom only tries other models' locks.
     */
    private final Object budgetLock = new Object();
    /** Told after each model loads or is unloaded ({@link #onChange}), each its own registration: none to start with. */
    private final List<Registered> onChange = new CopyOnWriteArrayList<>();

    /** The budgets and floors, as {@code List.of(budget, floor)}, already warned of in this process. Tests clear it. */
    static final Set<List<Long>> warned = ConcurrentHashMap.newKeySet();

    /**
     * A pool with this budget and idle timeout, the default free-memory floor ({@link #defaultFloorBytes}) and a pin cap
     * of half the budget.
     */
    public ModelPool(long budgetBytes, Duration idleTimeout) {
        this(budgetBytes, idleTimeout, budgetBytes / 2, MemoryReader.thisMachine());
    }

    /**
     * {@link #ModelPool(long, Duration)} with this pin cap, on the machine {@code memory} reads (a test's made-up one),
     * its floor that machine's default: a {@link LocalRuntime}'s pool.
     */
    ModelPool(long budgetBytes, Duration idleTimeout, long pinCapBytes, MemoryReader memory) {
        this(budgetBytes, idleTimeout, defaultFloorBytes(memory), pinCapBytes, memory, Stranded.PROCESS);
    }

    /**
     * A pool with this budget and idle timeout, which leaves the machine {@code floorBytes} free with each load, and lets
     * pinned models take at most {@code pinCapBytes}.
     * @throws IllegalArgumentException for a negative floor or pin cap
     */
    public ModelPool(long budgetBytes, Duration idleTimeout, long floorBytes, long pinCapBytes) {
        this(budgetBytes, idleTimeout, floorBytes, pinCapBytes, MemoryReader.thisMachine(), Stranded.PROCESS);
    }

    ModelPool(long budgetBytes, Duration idleTimeout, Stranded stranded) {
        this(budgetBytes, idleTimeout, defaultFloorBytes(), budgetBytes / 2, MemoryReader.thisMachine(), stranded);
    }

    /** With the machine's memory read by {@code memory}: a test's made-up reader. */
    ModelPool(long budgetBytes, Duration idleTimeout, long floorBytes, long pinCapBytes, MemoryReader memory,
              Stranded stranded) {
        if (floorBytes < 0) throw new IllegalArgumentException("the floor can't be negative: " + floorBytes);
        if (pinCapBytes < 0) throw new IllegalArgumentException("the pin cap can't be negative: " + pinCapBytes);
        this.stranded = stranded;
        this.budget = budgetBytes;
        this.idleTimeout = idleTimeout;
        this.floor = floorBytes;
        this.pinCap = pinCapBytes;
        this.memory = memory;
        warnIfTheFloorCantHold(budgetBytes, floorBytes, memory);
        if (idleTimeout != null) {
            reaper = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "fornax-model-pool-reaper");
                t.setDaemon(true);
                return t;
            });
            long period = Math.max(1, Math.min(60, idleTimeout.toSeconds() / 2));
            reaper.scheduleWithFixedDelay(this::unloadIdle, period, period, TimeUnit.SECONDS);
        } else {
            reaper = null;
        }
    }

    /**
     * Who is told after a model loads, and after one is unloaded (by {@link #unload} or {@link #unloadAll}, to make
     * room, for being idle, or once it failed), on the thread that loaded or unloaded it, which may hold the pool's
     * locks: so it must not throw, block, or call the pool. For a host that shows what the models hold, to read it again
     * then (Fornax4j Server lists its devices' free memory). Not told as the pool closes. Each listener added is told,
     * in the order added, until its {@link Listening} is closed; the same one added twice is told twice, each
     * registration removed by its own close.
     *
     * @return what removes this listener: closing it again does nothing
     */
    public Listening onChange(Runnable listener) {
        var registered = new Registered(Objects.requireNonNull(listener, "listener"));
        onChange.add(registered);
        return () -> onChange.remove(registered);
    }

    /**
     * A listener's registration with {@link #onChange}: {@link #close} removes it, and it is told of no change that
     * starts after. Closing it twice is the same as once.
     */
    @FunctionalInterface
    public interface Listening extends AutoCloseable {
        /** Removes the listener; throws nothing. */
        @Override void close();
    }

    /** One {@link #onChange} registration: removed by identity, so the same listener added twice is two of them. */
    private record Registered(Runnable listener) {
        @Override public boolean equals(Object o) { return this == o; }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }

    /** Tells each {@link #onChange} listener, unless the pool is closing; one that throws is logged, and the rest told. */
    private void changed() {
        if (closed) return;
        for (Registered r : onChange) {
            try { r.listener().run(); }
            catch (RuntimeException e) {
                System.getLogger(ModelPool.class.getName()).log(System.Logger.Level.WARNING, e.getMessage(), e);
            }
        }
    }

    /**
     * Borrows the model under {@code key}, loading it with {@code loader} if it isn't loaded
     * ({@link Admission#ON_DEMAND}).
     * @throws NoRoomException if, even once idle unpinned models are unloaded, it would break the free-memory floor
     *                         (within the budget or over it; on a Mac, only over it), or go over the budget where
     *                         free memory can't be read, or while macOS says its memory is under pressure
     */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, Supplier<M> loader) {
        return acquire(key, sizeBytes, 1, loader);
    }

    /**
     * Borrows the model under {@code key}, which takes up to {@code concurrency} users at once (a language model with
     * that many slots); a key keeps the concurrency it was first acquired with. Loaded as {@link Admission#ON_DEMAND}.
     * @throws IllegalArgumentException for a concurrency below 1, or other than the key's
     * @throws NoRoomException as {@link #acquire(String, long, Supplier)} does
     */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, int concurrency, Supplier<M> loader) {
        return acquire(key, sizeBytes, concurrency, Admission.ON_DEMAND, loader);
    }

    /**
     * Borrows the model under {@code key}, loaded, if it isn't, as {@code admission} allows.
     * @throws IllegalArgumentException for a concurrency below 1, or other than the key's
     * @throws NoRoomException if {@code admission} won't let it load for want of memory
     * @throws NotLoadedException for {@link Admission#EXISTING}, if it isn't loaded
     */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, int concurrency, Admission admission,
                                                      Supplier<M> loader) {
        return acquire(key, sizeBytes, concurrency, admission, null, false, loader);
    }

    /**
     * {@link #acquire(String, long, int, Admission, Supplier)}, loading it as {@code variant} if this loads it (a
     * language model's context, to its owner; compared with {@code equals} and nothing more here; null for none, which
     * with {@code mustMatch} matches only a model loaded as none). With {@code mustMatch}, a model loaded as another
     * variant isn't lent, and is kept as it is: the caller asked for that variant, and would otherwise be given a model
     * it didn't ask for. Without, it is lent whatever it was loaded as. The variant is the slot's from before the loader
     * runs, so of two leases at once, the second is checked against the first's.
     *
     * @throws VariantMismatchException with {@code mustMatch}, for a model loaded as another variant
     * @throws IllegalArgumentException for a concurrency below 1, or other than the key's
     * @throws NoRoomException if {@code admission} won't let it load for want of memory
     * @throws NotLoadedException for {@link Admission#EXISTING}, if it isn't loaded
     */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, int concurrency, Admission admission,
                                                      Object variant, boolean mustMatch, Supplier<M> loader) {
        return acquire(key, sizeBytes, concurrency, admission, variant, mustMatch, null, loader);
    }

    /**
     * {@link #acquire(String, long, int, Admission, Object, boolean, Supplier)}, telling {@code waiting} (null for no
     * one) when the call waits its turn for the model, before it waits: it is in use to the full, or others (an unload,
     * an eviction) are in line for it first. So that a caller whose user waits can say it is queued. Told at most once,
     * not at all for a model free now, nor for a call with an interrupt pending, which waits untold; an exception it
     * throws is the call's, before anything is held. The turns are in order of asking.
     */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, int concurrency, Admission admission,
                                                      Object variant, boolean mustMatch, Runnable waiting,
                                                      Supplier<M> loader) {
        return acquire(key, sizeBytes, concurrency, admission, variant, mustMatch, waiting, null, loader);
    }

    /**
     * {@link #acquire(String, long, int, Admission, Object, boolean, Runnable, Supplier)}, telling {@code loading} (null
     * for no one) as this call's load begins, before its loader runs, what was unloaded to make room for it and about
     * how long it will take ({@link Loading}): once, on the calling thread, holding none of the pool's own locks but the
     * model's loading lock, and only when this call loads the model. An exception it throws fails the load, as the
     * loader's would, and gives its room back: the models unloaded for it stay unloaded.
     */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, int concurrency, Admission admission,
                                                      Object variant, boolean mustMatch, Runnable waiting,
                                                      Consumer<? super Loading> loading, Supplier<M> loader) {
        return lease(key, sizeBytes, concurrency, admission, false, loader, new boolean[1], variant, mustMatch, waiting,
                loading);
    }

    /**
     * Loads the model under {@code key} if it isn't loaded, making room as a request's load does
     * ({@link Admission#ON_DEMAND}: idle unpinned models are unloaded for it, least recently used first), and pins it:
     * it stays loaded until {@link #unpin} or {@link #unload}, whatever else needs the room, and however long it is
     * idle. The pinned models with it must be within the pin cap, in which no unload makes room. Pinning a pinned model
     * does nothing. A load under way is waited for.
     * @return false if it was pinned already
     * @throws NoRoomException if it doesn't fit even with the idle unpinned models unloaded (as a request's load is
     *                         refused), or the pinned models with it would be over the pin cap
     */
    public <M extends AutoCloseable> boolean pin(String key, long sizeBytes, Supplier<M> loader) {
        return pin(key, sizeBytes, 1, loader);
    }

    /**
     * {@link #pin(String, long, Supplier)} for a model that takes {@code concurrency} users at once, as it is acquired.
     * @throws IllegalArgumentException for a concurrency below 1, or other than the key's
     */
    public <M extends AutoCloseable> boolean pin(String key, long sizeBytes, int concurrency, Supplier<M> loader) {
        return pin(key, sizeBytes, concurrency, null, false, loader);
    }

    /**
     * {@link #pin(String, long, int, Supplier)}, loading it as {@code variant} if this loads it, and with
     * {@code mustMatch} not pinning a model loaded as another variant, as
     * {@link #acquire(String, long, int, Admission, Object, boolean, Supplier)} doesn't lend one: refused before it is
     * pinned, so a pin asking for another variant leaves the model as it was.
     *
     * @return false if it was pinned already
     * @throws VariantMismatchException with {@code mustMatch}, for a model loaded as another variant
     * @throws IllegalArgumentException for a concurrency below 1, or other than the key's
     * @throws NoRoomException as {@link #pin(String, long, Supplier)} throws it
     */
    public <M extends AutoCloseable> boolean pin(String key, long sizeBytes, int concurrency, Object variant,
                                                 boolean mustMatch, Supplier<M> loader) {
        return pin(key, sizeBytes, concurrency, variant, mustMatch, null, loader);
    }

    /**
     * {@link #pin(String, long, int, Object, boolean, Supplier)}, telling {@code loading} (null for no one) as its load
     * begins, if it loads the model, as {@link #acquire(String, long, int, Admission, Object, boolean, Runnable,
     * Consumer, Supplier)} tells it: with the models unloaded to make room for it.
     */
    public <M extends AutoCloseable> boolean pin(String key, long sizeBytes, int concurrency, Object variant,
                                                 boolean mustMatch, Consumer<? super Loading> loading,
                                                 Supplier<M> loader) {
        Slot slot = slot(key, concurrency);
        // Loaded and well: only the flag, without waiting for its users. Under its loading lock, so that a load under
        // way is waited for, and under budgetLock, so that an unload or eviction either has it gone or sees it pinned.
        slot.loading.lock();
        try {
            synchronized (budgetLock) {
                AutoCloseable m = slot.model;
                if (m != null && !(m instanceof FailableModel f && f.failed())) {
                    mustMatch(slot, variant, mustMatch);
                    if (slot.pinned) return false;
                    checkPinCap(key, slot.size, slot);
                    slot.pinned = true;
                    return true;
                }
            }
        } finally { slot.loading.unlock(); }
        boolean[] pinned = new boolean[1];
        lease(key, sizeBytes, concurrency, Admission.ON_DEMAND, true, loader, pinned, variant, mustMatch, null, loading)
                .close();
        return pinned[0];
    }

    /**
     * Whether the model under {@code key} is loaded and well, its idle time restarted if it is: an explicit load of a
     * loaded model ({@link LocalRuntime#load}), which needn't wait for its users, as a lease would, to find it there.
     */
    boolean touchIfLoaded(String key) { return touchIfLoaded(key, null, false); }

    /**
     * {@link #touchIfLoaded(String)}, with {@code mustMatch} refusing a model loaded as another variant than
     * {@code variant}, as a lease asking for it would be refused.
     *
     * @throws VariantMismatchException with {@code mustMatch}, for a model loaded as another variant
     */
    boolean touchIfLoaded(String key, Object variant, boolean mustMatch) {
        Slot slot;
        synchronized (slots) { slot = slots.get(key); }
        AutoCloseable m = slot == null ? null : slot.model;
        if (m == null || m instanceof FailableModel f && f.failed()) return false;
        mustMatch(slot, variant, mustMatch);
        slot.lastUsed = Instant.now();
        return true;
    }

    /**
     * Whether the model under {@code key} is held but has failed: a lease drops it and loads it anew, as whatever it
     * asks for, so what it was loaded as holds nothing.
     */
    boolean failed(String key) {
        Slot slot;
        synchronized (slots) { slot = slots.get(key); }
        return slot != null && slot.model instanceof FailableModel f && f.failed();
    }

    /** Refuses, with {@code mustMatch}, a slot holding or loading another variant than {@code variant}. */
    private static void mustMatch(Slot slot, Object variant, boolean mustMatch) {
        Object held = slot.variant;
        if (mustMatch && !Objects.equals(held, variant)) throw new VariantMismatchException(slot.key, held);
    }

    /**
     * Lets the model under {@code key} go: it stays loaded, and is unloaded as any other is, to make room or once it has
     * been idle for the timeout.
     * @return false if it wasn't pinned
     */
    public boolean unpin(String key) {
        Slot slot;
        synchronized (slots) { slot = slots.get(key); }
        if (slot == null) return false;
        synchronized (budgetLock) {
            boolean was = slot.pinned;
            // its idle time starts now, not when it was last used while pinned. Before the flag: the reaper reads both
            // without budgetLock, the flag first, so once it sees the model unpinned it sees the clock restarted too
            if (was) slot.lastUsed = Instant.now();
            slot.pinned = false;
            return was;
        }
    }

    /**
     * One of the slot's turns, waited for; {@code waiting}, if not null, told first when none is free. Asked without
     * waiting by the timed {@code tryAcquire}, which keeps the semaphore's order (the untimed one would barge past those
     * waiting). An interrupt pending isn't the call's to act on: it is kept, and the turn waited for untold.
     */
    private static void use(Slot slot, Runnable waiting) {
        if (waiting != null) {
            try {
                if (slot.use.tryAcquire(0, TimeUnit.NANOSECONDS)) return;
                waiting.run();
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        slot.use.acquireUninterruptibly();
    }

    private Slot slot(String key, int concurrency) {
        if (concurrency < 1) throw new IllegalArgumentException("concurrency must be at least 1");
        Slot slot;
        synchronized (slots) {   // under the lock close sets it with, so a slot made is one its snapshot sees
            if (closed) throw new IllegalStateException("pool is closed");
            slot = slots.computeIfAbsent(key, k -> new Slot(k, concurrency));
        }
        if (slot.concurrency != concurrency)
            throw new IllegalArgumentException(key + " was pooled with concurrency " + slot.concurrency + ", not " + concurrency);
        return slot;
    }

    /**
     * The lease, as {@link #acquire} gives it; with {@code pin}, the model is pinned too, and {@code pinnedNow[0]} says
     * whether this call pinned it. {@code waiting}, if not null, is told before it waits for a user's turn, and
     * {@code loading}, if not null, as its load begins.
     */
    @SuppressWarnings("unchecked")
    private <M extends AutoCloseable> Lease<M> lease(String key, long sizeBytes, int concurrency, Admission admission,
                                                     boolean pin, Supplier<M> loader, boolean[] pinnedNow,
                                                     Object variant, boolean mustMatch, Runnable waiting,
                                                     Consumer<? super Loading> loading) {
        Slot slot = slot(key, concurrency);
        use(slot, waiting);
        AutoCloseable lent;   // read under the lock: another key's load retires a model that has failed, whoever holds it
        boolean loadedNow = false;
        try {
            slot.loading.lock();
            try {
                // One that failed. With no other lease on it, it is closed here, before its replacement loads: what it frees
                // is then free for that, and what it keeps is counted before the replacement is allowed. Otherwise others
                // still hold it, and each gets its error; its close waits for their calls, so it runs on a thread of its own.
                boolean all = slot.use.tryAcquire(slot.concurrency - 1);
                try { retire(slot, all); } finally { if (all) slot.use.release(slot.concurrency - 1); }
                lent = slot.model;
                if (lent == null && admission == Admission.EXISTING) throw new NotLoadedException(key, sizeBytes);
                if (lent != null) mustMatch(slot, variant, mustMatch);   // before a pin: one refused pins nothing
                if (lent != null && pin) {
                    synchronized (budgetLock) {
                        if (!slot.pinned) {
                            checkPinCap(key, slot.size, slot);
                            slot.pinned = pinnedNow[0] = true;
                        }
                    }
                }
                if (lent == null) {
                    // a pinned model's, from before it failed: what it is loaded again as if this load fails too
                    Object before = slot.variant;
                    Loading told;
                    synchronized (budgetLock) {
                        refuse(key, slot);   // before anything is unloaded for a load that won't be
                        // pinned already too: one that failed keeps its pin, and may load again larger than it was
                        if (pin || slot.pinned) checkPinCap(key, sizeBytes, slot);
                        // each holds kept memory to the budget
                        List<Unloaded> unloaded = makeRoomOrRefuse(key, sizeBytes, slot);
                        slot.reserved = sizeBytes;
                        // what it loads as, from its reservation on: a lease asking for another is refused meanwhile
                        slot.variant = variant;
                        // pinned from its reservation on, so that a pin or a load meanwhile counts it as pinned
                        if (pin && !slot.pinned) slot.pinned = pinnedNow[0] = true;
                        Churn churn = slot.churn();
                        told = new Loading(key, sizeBytes, unloaded, Slot.expectedLoad(churn, sizeBytes),
                                churn.loads() > 0);
                    }
                    slot.size = sizeBytes;
                    AutoCloseable loaded = null;
                    LoadProgress progress = new LoadProgress();
                    slot.progress = progress;
                    long took = 0;
                    try {
                        if (loading != null) loading.accept(told);   // inside: one that throws gives the room back
                        long t0 = System.nanoTime();
                        loaded = LoadProgress.during(progress, loader);
                        took = System.nanoTime() - t0;
                    } catch (RuntimeException e) {
                        // a load that finds the device lost says so too: the next would only fail the same way. Not a
                        // worker's crash, whose message ends with the worker's last output: its device was its own.
                        if (!(e instanceof WorkerCrashedException) && ModelFailedException.deviceLost(e.getMessage()))
                            stranded.deviceLost(e.getMessage());
                        throw e;
                    } finally {
                        // One step, so makeRoom counts it by its reservation or by its size: never both, never neither.
                        synchronized (budgetLock) {
                            slot.model = loaded;
                            if (loaded != null) slot.loaded(Duration.ofNanos(took));
                            slot.reserved = 0;   // loaded (now counted by its size) or failed (given back)
                            if (loaded == null && pinnedNow[0]) slot.pinned = false;   // a pin's load failed: nothing kept
                            // nor what it was loading as; still pinned, it keeps the variant its pin was loaded as
                            if (loaded == null) slot.variant = slot.pinned ? before : null;
                        }
                        slot.progress = null;
                        progress.close();
                    }
                    lent = loaded;
                    loadedNow = true;
                }
            } finally { slot.loading.unlock(); }
            if (loadedNow) changed();
            slot.lastUsed = Instant.now();
        } catch (RuntimeException | Error e) {
            slot.use.release();
            throw e;
        }
        M model = (M) lent;
        return new Lease<>() {
            private boolean released;

            @Override public M model() {
                if (released) throw new IllegalStateException("lease already closed");
                return model;
            }

            @Override public void close() {
                if (released) return;
                released = true;
                slot.lastUsed = Instant.now();
                slot.use.release();
            }
        };
    }

    /**
     * Unloads the model under {@code key} once it's free, and unpins it if it was pinned: an explicit unload is how a
     * pinned model is let go. Leases asked for meanwhile wait for it, and then load it again, as their admission allows.
     * Returns false if it wasn't loaded.
     */
    public boolean unload(String key) {
        Slot slot;
        synchronized (slots) { slot = slots.get(key); }
        if (slot == null) return false;
        slot.acquireAll();
        try {
            boolean loaded = slot.model != null;
            // after the close, so that a pin meanwhile finds it gone and waits; unpinned even if the close throws
            try { closeModel(slot, false, Why.ASKED); } finally { unpinned(slot); }
            return loaded;
        } finally { slot.releaseAll(); }
    }

    /**
     * Unloads every model not in use but the pinned ones, {@link #unloadAll(boolean) unloadAll(false)}. A pin is absolute:
     * "unload everything" is a sweep that may not have had the pinned models in mind, so it doesn't quietly undo them.
     */
    public void unloadAll() { unloadAll(false); }

    /**
     * Unloads every model not in use; with {@code includePinned}, the pinned ones too, which it unpins, as an
     * {@link #unload} of each would. A pool's {@link #close} needs neither: it unloads everything, in use or not.
     */
    public void unloadAll(boolean includePinned) {
        for (Slot s : snapshot()) {
            if (!includePinned && s.pinned) continue;
            if (s.tryAcquireAll()) {
                try {
                    if (includePinned) {
                        try { closeModel(s, false, Why.ASKED); } finally { unpinned(s); }
                    } else {
                        closeModel(s, true, Why.ASKED);   // pinned meanwhile: kept
                    }
                } finally { s.releaseAll(); }
            }
        }
    }

    private void unpinned(Slot s) {
        synchronized (budgetLock) { s.pinned = false; }
    }

    public List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        for (Slot s : snapshot()) out.add(entry(s));
        return out;
    }

    /**
     * Its snapshot. The variant only while it is loaded or loading (reserved, its loader about to run), or pinned: one
     * left from a model since unloaded says nothing, but a pinned one's is what it held before it failed (an unload
     * unpins, and a pin's failed load clears it).
     */
    private static Entry entry(Slot s) {
        LoadProgress p = s.progress;
        AutoCloseable m = s.model;
        Object variant = s.variant;
        boolean loading = p != null || m == null && s.reserved > 0;
        return new Entry(s.key, s.size, m != null, s.use.availablePermits() < s.concurrency, s.lastUsed,
                p != null, p == null ? Double.NaN : p.value(), s.pinned, m != null || loading || s.pinned ? variant : null,
                s.churn(), m instanceof GpuWork w && w.onCpu());
    }

    /** Estimated bytes held by loaded models. */
    public long loadedBytes() {
        long n = 0;
        for (Slot s : snapshot()) if (s.model != null) n += s.size;
        return n;
    }

    /**
     * Holds {@code bytes} of the budget for a request's own memory while it runs (#460): the audio it decodes and the
     * stems or text it makes, which no model's size counts, and which for 15 minutes of a song is gigabytes. Admitted
     * as a request's load is ({@link Admission#ON_DEMAND}): idle unpinned models are unloaded to make room and keep the
     * machine's floor, and past the budget only while the floor holds. Taken once the request's model is leased, so
     * that its own model, in use, isn't unloaded for it. Closing the hold gives it back; closing it again does nothing.
     * Until its request has taken its memory ({@link Hold#allocated}), or the hold is closed, it counts against the
     * machine's floor too, as a load under way does (#1428): else a load let in meanwhile could leave the machine under
     * its floor once both have their memory.
     *
     * @param what  what holds it, for the refusal to name ("STEMS:htdemucs separating 180 s of audio"); the pool's key
     *              of the model first, so that a refusal tells it by the model's id as a load's does
     * @param bytes an estimate of its peak; 0 or less holds nothing
     * @throws NoRoomException      if it doesn't fit, as a load that doesn't
     * @throws ModelFailedException if it would go past the budget while failed models keep memory, as a load would
     */
    public Hold hold(String what, long bytes) { return hold(what, bytes, Admission.ON_DEMAND); }

    /**
     * {@link #hold(String, long)}, admitted as {@code admission} says: {@link Admission#ON_DEMAND} as a load is, or, for
     * a host whose requests load nothing ({@link Admission#EXISTING}), unloading nothing: it must fit in the budget and
     * keep the floor as things are (on a reading that may be low, a Mac's, fitting in the budget is enough, with a
     * warning where the reading says it would break the floor: #1440). Unloading the models such a host loaded, for one request's memory, would leave its
     * other requests refused, as not loaded.
     */
    public Hold hold(String what, long bytes, Admission admission) {
        if (bytes <= 0) return () -> {};
        synchronized (budgetLock) {
            if (admission == Admission.ON_DEMAND) makeRoomOrRefuse(what, bytes, null);
            else admitAsThingsAre(what, bytes, "a request's own memory where models load only when told to");
            working += bytes;
            unallocated += bytes;
        }
        return new Held(bytes);
    }

    /**
     * A request's hold on the budget ({@link #hold}): closing it gives it back, and throws nothing. Until
     * {@link #allocated} is called, or it is closed, it counts against the machine's free-memory floor too.
     */
    public interface Hold extends AutoCloseable {
        @Override void close();

        /**
         * Says the request has taken the memory held for it, as the machine's free memory now shows: from now on the
         * hold counts in the budget only, not against the floor a second time. Call it once the memory is allocated, as
         * once a model the request loads beside its own has loaded; a hold whose memory grows until the request ends
         * needn't call it. Calling it again, or once the hold is closed, does nothing. By default, nothing: a hold of
         * nothing counts against nothing.
         */
        default void allocated() {}
    }

    /** {@link #hold}'s hold of {@code bytes}. */
    private final class Held implements Hold {
        private final long bytes;
        private boolean closed, allocated;   // under budgetLock

        Held(long bytes) { this.bytes = bytes; }

        @Override public void allocated() {
            synchronized (budgetLock) {
                if (closed || allocated) return;
                allocated = true;
                unallocated -= bytes;
            }
        }

        @Override public void close() {
            synchronized (budgetLock) {
                if (closed) return;
                closed = true;
                working -= bytes;
                if (!allocated) unallocated -= bytes;
            }
        }
    }

    /** Bytes requests hold now of their own ({@link #hold}), a snapshot. */
    public long workingBytes() {
        synchronized (budgetLock) { return working; }
    }

    /** Bytes reserved by models loading now, which {@link #loadedBytes} counts once they have loaded. */
    private long reservedBytes() {
        long n = 0;
        for (Slot s : snapshot()) n += s.reserved;
        return n;
    }

    /**
     * The free memory a pool leaves the machine by default with each load: an eighth
     * of the machine's memory and at least 16 GiB, but never more than a quarter of it (4 GiB on a 16 GiB machine,
     * 8 on 32, 16 on 64 and 128, 32 on 256); 16 GiB where the machine's memory can't be read. In a container the
     * machine's memory is its limit ({@link MemoryReader#allowed}), as a 16 GiB floor would fill a 16 GiB one. A big
     * shared machine keeps the headroom its shared heavy-job lock reserves, while a laptop, for which 16 GiB would be all or half its
     * memory, can still load and pin. Not the engines' memory check's reserve, which is at most 16 GiB and as little
     * as 2: that one guards a single load's notice, this one keeps a whole machine usable while a pool fills it.
     */
    public static long defaultFloorBytes() { return defaultFloorBytes(MemoryReader.thisMachine()); }

    static long defaultFloorBytes(MemoryReader memory) {
        long least = 16L << 30;
        OptionalLong allowed = memory.allowed();
        if (allowed.isEmpty()) return least;
        long ram = allowed.getAsLong();
        return Math.min(Math.max(least, ram / 8), ram / 4);
    }

    /**
     * Logs a warning when the budget is over the machine's memory (a container's limit, in one:
     * {@link MemoryReader#allowed}, which the default budget is worked out from) less the pool's floor (the scaled
     * default unless the owner chose one, so the default budget on a 32 GiB machine isn't warned of). Every load keeps
     * the floor, so with such a budget the floor refuses loads before the budget is full; on a reading that may be low
     * (a Mac's), where the floor refuses only a load over the budget (#1440), the warning says that a load within it may
     * leave the machine less than the floor free instead. Not refused: the budget is
     * the owner's choice, sizes are estimates, and a machine that runs nothing else may be given all of it. Where the machine's memory can't be read, nothing is said. Said once per
     * process for a budget and floor ({@link #warned}): {@code Fornax.open()} makes a pool each time, and the same
     * settings would otherwise warn on every open.
     */
    private static void warnIfTheFloorCantHold(long budget, long floor, MemoryReader memory) {
        OptionalLong allowed = memory.allowed();
        if (allowed.isEmpty() || budget <= allowed.getAsLong() - floor) return;
        if (!warned.add(List.of(budget, floor))) return;
        boolean mayReadLow = memory.room(false).map(Memory.Room::trust).orElse(Memory.Trust.FIRM)
                == Memory.Trust.MAY_READ_LOW;
        System.getLogger(ModelPool.class.getName()).log(System.Logger.Level.WARNING, "the " + NoRoomException.gb(budget)
                + " budget is over " + Budget.memory(memory) + " less the " + NoRoomException.gb(floor) + " floor: "
                + (mayReadLow ? "on macOS the floor refuses only a load over the budget, so a load within it may leave"
                        + " the machine less than the floor free" : "the floor refuses loads before the budget is full"));
    }

    /** Bytes of failed models whose close hasn't returned yet. For tests. */
    long closingBytes() {
        synchronized (budgetLock) { return closing; }
    }

    /** Total size of the given files: a reasonable estimate of what loading them takes. */
    public static long sizeOf(Path... files) {
        long n = 0;
        try {
            for (Path p : files) if (p != null) n += Files.size(p);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return n;
    }

    /**
     * Unloads every model, in use or not, and takes no more leases. It waits for each load and call under way to end
     * first, however long that takes: a native load can't be cancelled safely, so a load that never ends means a close
     * that never returns. {@link #close(Duration)} waits only so long. A model whose close fails doesn't keep the rest
     * loaded: they are unloaded, and the first failure thrown after, with the others suppressed in it. Once a pool is
     * closed, closing it again does nothing, even after a {@link #close(Duration)} that gave up on a model: it doesn't
     * wait for that model again.
     */
    @Override public void close() {
        if (!markClosed()) return;
        RuntimeException first = null;
        for (Slot s : snapshot()) {
            s.acquireAll();
            try { closeModel(s); }
            catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
            finally { s.releaseAll(); }
        }
        if (first != null) throw first;
    }

    /**
     * {@link #close()}, but waiting at most {@code timeout} in all for the loads and calls under way: for a process
     * about to exit, whose end frees what a load stuck in native code holds. The models it couldn't unload in time are
     * unloaded on daemon threads, each once its load or call ends, if it ever does; a failure there is logged. An
     * interrupt of the caller ends the wait as the time running out would, and is kept. A model whose close fails
     * doesn't keep the rest loaded: the first failure is thrown once the others are unloaded or left. Once a pool is
     * closed, closing it again does nothing, and gives back an empty list.
     *
     * @return the models still loading or in use when the time ran out, as {@link #entries} gave them then (a load
     *         under way is {@code loading}); empty when every model was unloaded in time
     */
    public List<Entry> close(Duration timeout) {
        long nanos = Math.max(0, saturatedNanos(Objects.requireNonNull(timeout, "timeout"))), start = System.nanoTime();
        if (!markClosed()) return List.of();
        List<Slot> left = new ArrayList<>();
        boolean interrupted = false;
        RuntimeException first = null;
        for (Slot s : snapshot()) {
            boolean got = false;
            if (!interrupted) {
                try { got = s.use.tryAcquire(s.concurrency, nanos - (System.nanoTime() - start), TimeUnit.NANOSECONDS); }
                catch (InterruptedException e) { interrupted = true; }   // as if the time ran out: it is the caller's
            }
            if (!got && !s.tryAcquireAll()) { left.add(s); continue; }
            try { closeModel(s); }
            catch (RuntimeException e) { if (first == null) first = e; else first.addSuppressed(e); }
            finally { s.releaseAll(); }
        }
        if (interrupted) Thread.currentThread().interrupt();
        List<Entry> stuck = left.stream().map(ModelPool::entry).toList();
        // one thread each: a load that never ends mustn't keep another model, whose call has ended, from being unloaded
        for (Slot s : left) {
            Thread.ofPlatform().daemon().name("fornax-model-pool-close-" + s.key).start(() -> {
                s.acquireAll();
                try { closeModel(s); }
                catch (RuntimeException e) {
                    System.getLogger(ModelPool.class.getName()).log(System.Logger.Level.WARNING, e.getMessage(), e);
                }
                finally { s.releaseAll(); }
            });
        }
        if (first != null) throw first;
        return stuck;
    }

    /** Sets {@link #closed} and stops the reaper; false if it was set already. */
    private boolean markClosed() {
        synchronized (slots) {
            if (closed) return false;
            closed = true;
        }
        if (reaper != null) reaper.shutdownNow();
        return true;
    }

    /** {@code d} in nanoseconds, a duration too long for a long as the longest one. */
    private static long saturatedNanos(Duration d) {
        try { return d.toNanos(); }
        catch (ArithmeticException e) { return d.isNegative() ? Long.MIN_VALUE : Long.MAX_VALUE; }
    }

    // ---- internals ----

    /**
     * Throws if key may not be loaded at all (a lost device, or too many failed models keeping memory), before the pin
     * cap and the memory are weighed ({@link #admission}). Holds budgetLock.
     */
    private void refuse(String key, Slot requester) {
        for (Slot s : snapshot()) if (s != requester) retire(s, false);   // a lost device is known before anything loads
        String no = stranded.refusal(key, budget);
        if (no != null) throw new ModelFailedException(no);
    }

    private static ModelFailedException noRoom(String key) {
        return new ModelFailedException(key + " doesn't fit beside a failed model's memory, which isn't given back until the"
                + " process ends: restart it, or raise the budget");
    }

    /**
     * A load ({@link Admission#ON_DEMAND}: a request's, an explicit one, a pin, a request's own memory): it keeps the
     * machine's free-memory floor, within the budget too, and fits in the budget or goes over it only while the floor
     * holds. Idle unpinned models are unloaded for it, least recently used first, as many as it takes to fit in the
     * budget where it can and to keep the floor. Decided before anything is unloaded, on what unloading every idle model
     * would free, so that models aren't unloaded for a load that is then refused; and checked again once they are, on
     * the memory then free. Where free memory can't be read, the budget alone decides: within it a load is let in, past
     * it refused. Where the reading may be low (a Mac's), the floor binds only over the budget (#1440): within it the
     * load is let in, with a warning ({@link #warnIfTheReadingMayBeLow}), and nothing is unloaded for the floor. Holds
     * budgetLock.
     *
     * @return the models unloaded for it, in the order unloaded: none where there was room
     */
    private List<Unloaded> makeRoomOrRefuse(String key, long needed, Slot requester) {
        Verdict now = admission(needed, 0);
        if (roomMade(now)) {
            warnIfTheReadingMayBeLow(key, needed, now);
            return List.of();
        }
        long idle = idleBytes(requester);
        admitOrRefuse(key, needed, idle, requester, true);   // as if every idle model were gone, before any is
        List<Unloaded> unloaded = makeRoom(needed, requester);
        // on the memory free once they are: an unload may give less back
        warnIfTheReadingMayBeLow(key, needed, admitOrRefuse(key, needed, 0, requester, true));
        return unloaded;
    }

    /**
     * Warns of a load let in within the budget on a reading that may be low ({@link Memory.Trust#MAY_READ_LOW}, a
     * Mac's), which would leave less than the floor free if it were right (#1440): one warning per load, naming it, the
     * free memory read and the floor, by the reading it was let in on ({@code admitted}, {@link #admission}'s with
     * nothing unloadable), not one taken after it. Holds budgetLock.
     */
    private void warnIfTheReadingMayBeLow(String key, long needed, Verdict admitted) {
        Left left = admitted.left();
        if (admitted.over() || left.trust() != Memory.Trust.MAY_READ_LOW || left.bytes().isEmpty()
                || left.bytes().getAsLong() >= floor) return;
        System.getLogger(ModelPool.class.getName()).log(System.Logger.Level.WARNING, key + " ("
                + NoRoomException.gb(needed) + ") is let in: it fits in the budget, though the "
                + NoRoomException.gb(left.read()) + " of free memory read would leave less than the "
                + NoRoomException.gb(floor) + " floor. What is free may read low on macOS while a model's file is mapped,"
                + " so more may be free than it says");
    }

    /**
     * Why the rule ({@link #admission}) refuses a load: the OS's memory pressure (macOS's, at warning or past it),
     * failed models' kept memory, or the floor.
     */
    private enum Refusal { PRESSURE, KEPT, FLOOR }

    /**
     * The rule's answer for a load: {@code refusal} null where it is let in; {@code over} whether it goes over the
     * budget, {@code left} what the machine would have free, and {@code pressure} the OS's memory pressure, where it
     * says (null elsewhere), for the refusal to say.
     */
    private record Verdict(Refusal refusal, boolean over, Left left, Memory.Pressure pressure) {}

    /**
     * The one rule every load is let in by (#733): a request's, an explicit one, a pin, and a request's own memory, as
     * {@link #room} weighs them too. With {@code unloadable} bytes of idle models counted as gone, a load of
     * {@code needed} bytes keeps the machine's free-memory floor (where free memory can be read, and, on a reading that
     * may be low, only over the budget: {@link Left#keeps}), and goes over the budget only where free memory can be read
     * and no failed model keeps memory. While the OS says its memory is under pressure (macOS at warning or critical:
     * {@link Memory.Pressure#refuses}), no load is let in, within the budget or over it, and nothing is unloaded for it
     * (#1441): the pressure, unlike the level's free figure, doesn't read low while a model's file is mapped. Nothing else weighs a load against
     * memory: the pin cap ({@link #checkPinCap}) and a lost device ({@link #refuse}) are checks of their own. Holds
     * budgetLock.
     */
    private Verdict admission(long needed, long unloadable) {
        Left left = leftAfter(needed, unloadable);
        boolean over = heldBytes() - unloadable + needed > budget;
        Memory.Pressure pressure = memory.pressure().orElse(null);
        Refusal no = pressure != null && pressure.refuses() ? Refusal.PRESSURE
                : over && stranded.bytes() > 0 ? Refusal.KEPT
                : over && left.bytes().isEmpty() || !left.keeps(floor, over) ? Refusal.FLOOR : null;
        return new Verdict(no, over, left, pressure);
    }

    /**
     * Throws {@link #admission}'s refusal, if it refuses.
     *
     * @param idleFree whether idle models count as free, for the refusal to say: they do for a load that unloads them
     * @return the verdict, where it lets the load in
     */
    private Verdict admitOrRefuse(String key, long needed, long unloadable, Slot requester, boolean idleFree) {
        Verdict v = admission(needed, unloadable);
        if (v.refusal() == Refusal.PRESSURE) throw pressureRefusal(key, needed, v, unloadable, requester, idleFree);
        if (v.refusal() == Refusal.KEPT) throw noRoom(key);
        if (v.refusal() == Refusal.FLOOR) throw floorRefusal(key, needed, v, unloadable, requester, idleFree);
        return v;
    }

    /**
     * Whether a load of {@code needed} bytes needs nothing unloaded: it fits in the budget and keeps the floor as things
     * are (on a reading that may be low, fitting in the budget is enough: {@link Left#keeps}). What making room unloads
     * for, and stops at. Holds budgetLock.
     */
    private boolean roomMade(long needed) { return roomMade(admission(needed, 0)); }

    /** {@link #roomMade(long)}, by {@link #admission}'s verdict with nothing unloadable: let in, within the budget. */
    private static boolean roomMade(Verdict now) { return now.refusal() == null && !now.over(); }

    /**
     * What a load or a pin of {@code neededBytes} would find now, as the load's own check finds it, without loading or
     * unloading anything: the budget free for it, counting the idle unpinned models it would unload as free, and whether
     * it would be let in (within that or over the budget, keeping the machine's floor either way, though on a reading
     * that may be low, a Mac's, only over the budget: #1440); and for a pin, the
     * pin cap and whether it would be let in within that too, as {@link #pin}'s own check finds it. The model under {@code key}, if it
     * is loaded, counts as unloaded, its size free, and if it is pinned, its pin as unpinned, as a refusal of its pin
     * counts only the other pinned models: what a client weighing another size for it (an estimate) needs, as it would
     * unload it first.
     *
     * @param budgetBytes the pool's whole budget
     * @param freeBytes   the budget free for it, the idle unpinned models counted as unloaded, never negative
     * @param fits        whether it would be let in: leaving the machine its floor, within {@code freeBytes} or over
     *                    the budget (within it, on a reading that may be low, without the floor: {@link #admission})
     * @param pinCapBytes the most the pinned models may take together
     * @param pinnedBytes what the other pinned models hold of the pin cap
     * @param inPinCap    whether a pin of it would be within the pin cap, beside {@code pinnedBytes}
     */
    public record Room(long budgetBytes, long freeBytes, boolean fits, long pinCapBytes, long pinnedBytes,
                       boolean inPinCap) {
        /** Whether a pin of it would be let in now: a load that fits, and within the pin cap. */
        public boolean pinFits() { return fits && inPinCap; }
    }

    /** {@link Room}: what a load, or a pin, of {@code neededBytes} under {@code key} would find now. */
    public Room room(String key, long neededBytes) {
        Slot own;
        synchronized (slots) { own = slots.get(key); }
        synchronized (budgetLock) {
            long freed = own != null && own.model != null ? own.size : 0;
            long idle = idleBytes(own);
            Pinning p = pinning(neededBytes, own);
            return new Room(budget, Math.max(0, budget - heldBytes() + freed + idle), admits(neededBytes, own, freed),
                    pinCap, p.pinned(), p.fits());
        }
    }

    /**
     * Whether a load of {@code needed} bytes would be let in now, as {@link #makeRoomOrRefuse} decides before it unloads
     * anything, {@code freed} bytes counted as given back besides (the model's own, as {@link #room} counts it). Holds
     * budgetLock.
     */
    private boolean admits(long needed, Slot requester, long freed) {
        return admission(needed, idleBytes(requester) + freed).refusal() == null;
    }

    /** What the idle unpinned models besides {@code requester} hold: what making room may unload. Holds budgetLock. */
    private long idleBytes(Slot requester) {
        long idle = 0;
        for (Slot s : snapshot()) if (evictable(s, requester)) idle += s.size;
        return idle;
    }

    /**
     * A request's own memory where models load only when told to ({@link #hold(String, long, Admission)}): it fits in
     * the budget as things are, unloading nothing, and is let in by the rule ({@link #admission}) with nothing
     * unloaded. Where free memory can't be read, the budget alone decides. Holds budgetLock.
     *
     * @param forWhat what is refused, for the message
     */
    private void admitAsThingsAre(String what, long needed, String forWhat) {
        long free = Math.max(0, budget - heldBytes());
        if (needed > free)
            throw noRoomFor(what, needed, free, ". Nothing is unloaded to make room for " + forWhat + ":"
                    + " unload or unpin a model first, or raise the budget", null);
        warnIfTheReadingMayBeLow(what, needed, admitOrRefuse(what, needed, 0, null, false));
    }

    /**
     * How a pin of {@code size} bytes weighs against the pin cap now: what the pinned models besides {@code requester}
     * hold of it. A pinned model that failed, and isn't loaded again yet, counts by its size: it keeps its pin, and is
     * pinned again once a request loads it.
     */
    private record Pinning(long size, long pinned, long cap) {
        /** Without the sum, which a size near {@code Long.MAX_VALUE} would overflow into a fit. */
        boolean fits() { return size <= cap - pinned; }

        /** What is left of the pin cap beside the other pinned models, never negative. */
        long left() { return Math.max(0, cap - pinned); }
    }

    /** {@link Pinning}, for {@link #checkPinCap} and {@link #room} alike. Holds budgetLock. */
    private Pinning pinning(long size, Slot requester) {
        long pinned = 0;
        for (Slot s : snapshot())
            if (s != requester && s.pinned) pinned += s.model != null ? s.size : s.reserved > 0 ? s.reserved : s.size;
        return new Pinning(size, pinned, pinCap);
    }

    /**
     * Refuses a pin that would take the pinned models over the pin cap ({@link Pinning}), saying the pin cap
     * ({@link NoRoomException#pinCapBytes}) so a caller can tell it from a refusal for the budget. {@link #room} weighs a
     * pin the same way, without one. Holds budgetLock.
     */
    private void checkPinCap(String key, long size, Slot requester) {
        Pinning p = pinning(size, requester);
        if (p.fits()) return;
        List<NoRoomException.Holder> holders = holders(requester);
        throw new NoRoomException(key + " can't be pinned: it needs " + NoRoomException.gb(size) + ", and "
                + NoRoomException.gb(p.left()) + " of the " + NoRoomException.gb(pinCap) + " pin cap is free"
                + NoRoomException.held(holders.stream().filter(NoRoomException.Holder::pinned).toList())
                + ". Unpin a model first, or raise the pin cap", key, size, p.left(), budget, floor, pinCap, holders);
    }

    /**
     * The refusal of a load that would leave the machine under its floor, or go over the budget where free memory can't
     * be read: {@link #admission}'s, with {@code unloadable} bytes of idle models counted as gone. Where the reading may
     * be low (a Mac's), only a load over the budget is refused for the floor, and the refusal says so.
     */
    private NoRoomException floorRefusal(String key, long needed, Verdict v, long unloadable, Slot requester,
                                         boolean idleFree) {
        OptionalLong left = v.left().bytes();
        String leaves = NoRoomException.gb(Math.max(0, left.orElse(0))) + " of the machine's memory free, under the "
                + NoRoomException.gb(floor) + " kept for the rest of it"
                + (v.left().trust() == Memory.Trust.MAY_READ_LOW ? ". What is free may read low on macOS while a model's"
                        + " file is mapped, so more may be free than it says" : "");
        String why = left.isEmpty()
                ? ". The machine's free memory can't be read, so the pool doesn't go over its budget"
                : v.over() ? ". Going over the budget would leave " + leaves
                        : ". It fits in the budget, but would leave " + leaves;
        return noRoomFor(key, needed, Math.max(0, budget - heldBytes() + unloadable), why, requester, idleFree);
    }

    /**
     * The refusal of a load while the OS says its memory is under pressure ({@link Refusal#PRESSURE}): macOS is already
     * compressing or swapping to make room, whatever its level's free figure reads.
     */
    private NoRoomException pressureRefusal(String key, long needed, Verdict v, long unloadable, Slot requester,
                                            boolean idleFree) {
        return noRoomFor(key, needed, Math.max(0, budget - heldBytes() + unloadable), ". macOS says its memory is under "
                + v.pressure().said + " pressure: it is compressing or swapping already to make room, so no model loads"
                + " until the pressure eases. Close programs or unload models to ease it", requester, idleFree);
    }

    private NoRoomException noRoomFor(String key, long needed, long available, String why, Slot requester) {
        return noRoomFor(key, needed, available, why, requester, false);
    }

    /**
     * Names what requests hold of their own ({@link #hold}) beside the models, when they hold any: else a refusal while
     * they do would name models holding less than the budget's used part, and send its reader to unload them for
     * memory that is given back only when the requests end.
     *
     * @param idleFree whether idle unpinned models count as free, as they do for a request's load, which unloads them
     */
    private NoRoomException noRoomFor(String key, long needed, long available, String why, Slot requester,
                                      boolean idleFree) {
        List<NoRoomException.Holder> holders = holders(requester);
        if (idleFree) holders.removeIf(h -> !h.pinned() && !h.inUse());
        String own = working == 0 ? "" : (holders.isEmpty() ? ": " : ", and ") + "requests running hold "
                + NoRoomException.gb(working) + " of their own";
        return new NoRoomException(key + " needs " + NoRoomException.gb(needed) + "; " + NoRoomException.gb(available)
                + " of the " + NoRoomException.gb(budget) + " budget is free" + NoRoomException.held(holders) + own + why,
                key, needed, available, budget, floor, holders);
    }

    /** The models holding the budget, loaded or loading, largest first. Holds budgetLock. */
    private List<NoRoomException.Holder> holders(Slot requester) {
        List<NoRoomException.Holder> out = new ArrayList<>();
        for (Slot s : snapshot()) {
            long bytes = s.model != null ? s.size : s.reserved;
            if (s == requester || bytes == 0) continue;
            out.add(new NoRoomException.Holder(s.key, bytes, s.pinned, s.use.availablePermits() < s.concurrency));
        }
        out.sort(Comparator.comparingLong(NoRoomException.Holder::bytes).reversed());
        return out;
    }

    /**
     * What the budget counts now: loaded and loading models, failed models' kept memory, those being closed, and what
     * requests hold of their own ({@link #hold}).
     */
    private long heldBytes() {
        // a failed model being closed is still there until its close returns, and may keep what it holds
        return loadedBytes() + reservedBytes() + stranded.bytes() + closing + working;
    }

    /** Whether makeRoom may unload it: loaded, unpinned, and nobody's using it now. */
    private static boolean evictable(Slot s, Slot requester) {
        return s != requester && s.model != null && !s.pinned && s.use.availablePermits() == s.concurrency;
    }

    /**
     * The machine's memory left free once the model has loaded, which the floor is held against; empty where free memory
     * can't be read. It is what is free for this process (within its container's limit, if any), read now, as an unload
     * frees what the system says it did and no more; plus what unloading {@code freed} bytes of idle models would give
     * back; less the model, and less the loads under way and the holds whose requests haven't taken their memory yet
     * ({@link Hold#allocated}), which the reading doesn't show yet. Holds budgetLock.
     */
    private Left leftAfter(long needed, long freed) {
        var room = memory.room(false);
        return room.isEmpty() ? new Left(OptionalLong.empty(), Memory.Trust.FIRM, 0)
                : new Left(OptionalLong.of(room.get().free() + freed - reservedBytes() - unallocated - needed),
                        room.get().trust(), room.get().free());
    }

    /**
     * The machine's memory left free once a model has loaded ({@link #leftAfter}), empty where it can't be read, how far
     * the reading it came from can be trusted ({@link Memory.Trust#MAY_READ_LOW} on a Mac), and the free memory that
     * reading said ({@code read}, 0 where it can't be read).
     */
    private record Left(OptionalLong bytes, Memory.Trust trust, long read) {
        /**
         * Whether it keeps the floor, for a load that goes {@code over} the budget or doesn't: free memory that can't be
         * read can't be held to it, and a reading that may be low holds only a load over the budget to it (#1440), as
         * within the budget it would refuse loads the machine has room for.
         */
        boolean keeps(long floor, boolean over) {
            return bytes.isEmpty() || !over && trust == Memory.Trust.MAY_READ_LOW || bytes.getAsLong() >= floor;
        }
    }

    /**
     * Unloads idle unpinned models, least recently used first, until {@code needed} fits in the budget and the machine
     * keeps its floor, by the free memory read again after each unload (where it can be read): a model's size is an
     * estimate, and its unload may give back less, so the next one goes too rather than the load be refused while one
     * is left. Returns those it unloaded.
     */
    private List<Unloaded> makeRoom(long needed, Slot requester) {
        List<Slot> idle = new ArrayList<>();
        for (Slot s : snapshot()) if (s != requester && s.model != null && !s.pinned) idle.add(s);
        idle.sort(Comparator.comparing(s -> s.lastUsed));
        List<Unloaded> unloaded = new ArrayList<>();
        for (Slot s : idle) {
            Verdict now = admission(needed, 0);
            // pressure that rose since the load was weighed refuses it whatever more is unloaded
            if (roomMade(now) || now.refusal() == Refusal.PRESSURE) break;
            if (!s.tryAcquireAll()) continue;  // in use: never evicted
            try {
                long size = s.size;
                Duration last = s.churn().lastLoad();
                boolean held = s.model != null;
                try {
                    closeModel(s, false, Why.ROOM);
                } finally {
                    // dropped, whether or not its close gave its memory back: it is no longer loaded
                    if (held && s.model == null) unloaded.add(new Unloaded(s.key, size, last));
                }
            } finally { s.releaseAll(); }
        }
        return unloaded;
    }

    private void unloadIdle() {
        Instant cutoff = Instant.now().minus(idleTimeout);
        for (Slot s : snapshot()) {
            if (s.model == null || s.pinned || s.lastUsed.isAfter(cutoff) || !s.tryAcquireAll()) continue;
            try {
                // a pin's flag needs no lease: it may be set since
                if (s.lastUsed.isBefore(cutoff)) closeModel(s, true, Why.IDLE);
            } finally { s.releaseAll(); }
        }
    }

    /**
     * Drops the slot's model if it has failed, and closes it: once the close has returned, its size is given back, or
     * counted as kept if the close kept it. A lost device is noted at once, before the close, so no load starts meanwhile.
     * Whoever holds a lease keeps it, and each of its calls gets the model's error.
     * @param inline whether the caller holds all of s.use, so that no call of the model is in progress, and the close
     *               can run on its thread. Otherwise it runs on one of its own: it waits for the calls in progress, and
     *               the caller may be in one's callback, or hold budgetLock, which the close's accounting takes.
     * @return whether it was dropped
     */
    private boolean retire(Slot s, boolean inline) {
        AutoCloseable m = s.model;
        if (!(m instanceof FailableModel f) || !f.failed()) return false;
        long size;
        synchronized (budgetLock) {
            if (s.model != m) return false;
            size = s.size;
            s.model = null;
            closing += size;
            String why = f.failure();
            if (ModelFailedException.deviceLost(why)) stranded.deviceLost(why);
        }
        Runnable close = () -> {
            try { f.close(); }
            catch (RuntimeException e) { /* a failed model's close: whether it kept its memory is asked below */ }
            finally { closed(s.key, f, size); changed(); }
        };
        if (inline) close.run();
        else Thread.ofPlatform().daemon(true).name("fornax-failed-" + s.key).start(close);
        return true;
    }

    /** Gives back what a failed model being closed was counted for, or counts it as kept. */
    private void closed(String key, FailableModel f, long size) {
        synchronized (budgetLock) {
            closing -= size;
            if (f.keepsMemory()) stranded.add(key, f, size);
        }
    }

    /** Closes the slot's model as the pool closes. Caller holds all of s.use. */
    private boolean closeModel(Slot s) { return closeModel(s, false, Why.CLOSING); }

    /**
     * Closes the slot's model, counted as unloaded for {@code why} ({@link Churn}), but not if {@code unlessPinned} and it
     * is pinned when it would be dropped. A model that failed is retired, not counted. Caller holds all of s.use.
     * Returns whether that made room: false if its close kept it.
     */
    private boolean closeModel(Slot s, boolean unlessPinned, Why why) {
        AutoCloseable m = s.model;
        if (m == null) return false;
        if (retire(s, true)) return !((FailableModel) m).keepsMemory();
        synchronized (budgetLock) {
            if (s.model != m) return false;   // another key's load retired it meanwhile, and closes it
            if (unlessPinned && s.pinned) return false;
            s.model = null;
            s.unloaded(why);
        }
        try { m.close(); } catch (Exception e) { throw new IllegalStateException("closing " + s.key + " failed", e); }
        finally { changed(); }
        // its own free failed part-way (another model lost the device): what is left is kept, and counted
        if (m instanceof FailableModel f && f.keepsMemory()) {
            stranded.add(s.key, m, s.size);
            return false;
        }
        return true;
    }

    private List<Slot> snapshot() {
        synchronized (slots) { return new ArrayList<>(slots.values()); }
    }
}
