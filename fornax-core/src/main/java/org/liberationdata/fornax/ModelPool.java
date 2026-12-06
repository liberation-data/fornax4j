package org.liberationdata.fornax;

import org.liberationdata.fornax.internal.LoadProgress;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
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
 *   <li>Loading a model that would exceed the budget first unloads idle models, least recently used first.
 *       Models in use are never unloaded; if they alone exceed the budget, the load goes ahead anyway. A model
 *       counts against the budget from the moment its load starts, so two loads at once make room for both.</li>
 *   <li>Models idle longer than {@code idleTimeout} are unloaded in the background ({@code null} = never).</li>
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
     * The budget a pool gets when its owner doesn't choose one: Fornax4j Server's default, and the in-process
     * providers' ({@link InProcessProvider}), so a model fits the same way in either.
     */
    public static final long DEFAULT_BUDGET_BYTES = 24L << 30;

    /** How long an unused model stays loaded when its owner doesn't choose: the server's and the providers' default. */
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofMinutes(15);

    /** A model borrowed from the pool. Close it to give the model back (it stays loaded). */
    public interface Lease<M> extends AutoCloseable {
        M model();

        @Override void close();
    }

    /**
     * A snapshot of one pooled model. {@code loading} while its loader runs, with {@code loadFraction} from 0 to 1 where
     * the engine reports how far it has got ({@link LoadProgress}), else NaN.
     */
    public record Entry(String key, long sizeBytes, boolean loaded, boolean inUse, Instant lastUsed, boolean loading,
                        double loadFraction) {}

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

        Slot(String key, int concurrency) {
            this.key = key;
            this.concurrency = concurrency;
            this.use = new Semaphore(concurrency, true);
        }

        boolean tryAcquireAll() { return use.tryAcquire(concurrency); }
        void acquireAll() { use.acquireUninterruptibly(concurrency); }
        void releaseAll() { use.release(concurrency); }
    }

    private final long budget;
    private final Duration idleTimeout;
    private final Map<String, Slot> slots = new LinkedHashMap<>();
    private final ScheduledExecutorService reaper;
    private volatile boolean closed;
    private final Stranded stranded;
    /** The sizes of failed models being closed, off the caller's thread: still held until the close says. Under budgetLock. */
    private long closing;
    /**
     * Making room and reserving it are one step: two loads at once can't both take the same free space. Held only
     * around the accounting and the unloading of idle models (which other loads wait for), never while a loader runs,
     * and nothing blocks under it: makeRoom only tries other models' locks.
     */
    private final Object budgetLock = new Object();

    public ModelPool(long budgetBytes, Duration idleTimeout) { this(budgetBytes, idleTimeout, Stranded.PROCESS); }

    ModelPool(long budgetBytes, Duration idleTimeout, Stranded stranded) {
        this.stranded = stranded;
        this.budget = budgetBytes;
        this.idleTimeout = idleTimeout;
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

    /** Borrows the model under {@code key}, loading it with {@code loader} if it isn't loaded. */
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, Supplier<M> loader) {
        return acquire(key, sizeBytes, 1, loader);
    }

    /**
     * Borrows the model under {@code key}, which takes up to {@code concurrency} users at once (a language model with
     * that many slots); a key keeps the concurrency it was first acquired with.
     * @throws IllegalArgumentException for a concurrency below 1, or other than the key's
     */
    @SuppressWarnings("unchecked")
    public <M extends AutoCloseable> Lease<M> acquire(String key, long sizeBytes, int concurrency, Supplier<M> loader) {
        if (closed) throw new IllegalStateException("pool is closed");
        if (concurrency < 1) throw new IllegalArgumentException("concurrency must be at least 1");
        Slot slot;
        synchronized (slots) { slot = slots.computeIfAbsent(key, k -> new Slot(k, concurrency)); }
        if (slot.concurrency != concurrency)
            throw new IllegalArgumentException(key + " was pooled with concurrency " + slot.concurrency + ", not " + concurrency);
        slot.use.acquireUninterruptibly();
        AutoCloseable lent;   // read under the lock: another key's load retires a model that has failed, whoever holds it
        try {
            slot.loading.lock();
            try {
                // One that failed. With no other lease on it, it is closed here, before its replacement loads: what it frees
                // is then free for that, and what it keeps is counted before the replacement is allowed. Otherwise others
                // still hold it, and each gets its error; its close waits for their calls, so it runs on a thread of its own.
                boolean all = slot.use.tryAcquire(slot.concurrency - 1);
                try { retire(slot, all); } finally { if (all) slot.use.release(slot.concurrency - 1); }
                lent = slot.model;
                if (lent == null) {
                    synchronized (budgetLock) {
                        refuse(key, sizeBytes, slot);   // before anything is unloaded for a load that won't be
                        makeRoom(sizeBytes, slot);
                        if (stranded.bytes() > 0 && loadedBytes() + reservedBytes() + stranded.bytes() + sizeBytes > budget) throw noRoom(key);
                        slot.reserved = sizeBytes;
                    }
                    slot.size = sizeBytes;
                    AutoCloseable loaded = null;
                    LoadProgress progress = new LoadProgress();
                    slot.progress = progress;
                    try {
                        loaded = LoadProgress.during(progress, loader);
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
                            slot.reserved = 0;   // loaded (now counted by its size) or failed (given back)
                        }
                        slot.progress = null;
                        progress.close();
                    }
                    lent = loaded;
                }
            } finally { slot.loading.unlock(); }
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

    /** Unloads the model under {@code key} once it's free. Returns false if it wasn't loaded. */
    public boolean unload(String key) {
        Slot slot;
        synchronized (slots) { slot = slots.get(key); }
        if (slot == null) return false;
        slot.acquireAll();
        try {
            boolean loaded = slot.model != null;
            closeModel(slot);
            return loaded;
        } finally { slot.releaseAll(); }
    }

    /** Unloads every model not in use. */
    public void unloadAll() {
        for (Slot s : snapshot()) {
            if (s.tryAcquireAll()) {
                try { closeModel(s); } finally { s.releaseAll(); }
            }
        }
    }

    public List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        for (Slot s : snapshot()) {
            LoadProgress p = s.progress;
            out.add(new Entry(s.key, s.size, s.model != null, s.use.availablePermits() < s.concurrency, s.lastUsed,
                    p != null, p == null ? Double.NaN : p.value()));
        }
        return out;
    }

    /** Estimated bytes held by loaded models. */
    public long loadedBytes() {
        long n = 0;
        for (Slot s : snapshot()) if (s.model != null) n += s.size;
        return n;
    }

    /** Bytes reserved by models loading now, which {@link #loadedBytes} counts once they have loaded. */
    private long reservedBytes() {
        long n = 0;
        for (Slot s : snapshot()) n += s.reserved;
        return n;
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

    @Override public void close() {
        closed = true;
        if (reaper != null) reaper.shutdownNow();
        for (Slot s : snapshot()) {
            s.acquireAll();
            try { closeModel(s); } finally { s.releaseAll(); }
        }
    }

    // ---- internals ----

    /**
     * Throws if key may not be loaded (a lost device, or failed models' kept memory), or wouldn't fit beside the kept
     * memory if every idle model were unloaded. Holds budgetLock.
     */
    private void refuse(String key, long needed, Slot requester) {
        for (Slot s : snapshot()) if (s != requester) retire(s, false);   // a lost device is known before anything loads
        String no = stranded.refusal(key, budget);
        if (no != null) throw new ModelFailedException(no);
        if (stranded.bytes() == 0) return;
        long stays = reservedBytes() + stranded.bytes();
        for (Slot s : snapshot()) if (s.model != null && s.use.availablePermits() < s.concurrency) stays += s.size;
        if (stays + needed > budget) throw noRoom(key);
    }

    private static ModelFailedException noRoom(String key) {
        return new ModelFailedException(key + " doesn't fit beside a failed model's memory, which isn't given back until the"
                + " process ends: restart it, or raise the budget");
    }

    private void makeRoom(long needed, Slot requester) {
        List<Slot> idle = new ArrayList<>();
        for (Slot s : snapshot()) if (s != requester && s.model != null) idle.add(s);
        idle.sort(Comparator.comparing(s -> s.lastUsed));
        // a failed model being closed is still there until its close returns, and may keep what it holds
        long loaded = loadedBytes() + reservedBytes() + stranded.bytes() + closing;
        for (Slot s : idle) {
            if (loaded + needed <= budget) break;
            if (!s.tryAcquireAll()) continue;  // in use: never evicted
            try {
                long size = s.size;
                if (closeModel(s)) loaded -= size;
            } finally { s.releaseAll(); }
        }
    }

    private void unloadIdle() {
        Instant cutoff = Instant.now().minus(idleTimeout);
        for (Slot s : snapshot()) {
            if (s.model == null || s.lastUsed.isAfter(cutoff) || !s.tryAcquireAll()) continue;
            try {
                if (s.lastUsed.isBefore(cutoff)) closeModel(s);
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
            finally { closed(s.key, f, size); }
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

    /** Closes the slot's model. Caller holds all of s.use. Returns whether that made room: false if its close kept it. */
    private boolean closeModel(Slot s) {
        AutoCloseable m = s.model;
        if (m == null) return false;
        if (retire(s, true)) return !((FailableModel) m).keepsMemory();
        synchronized (budgetLock) {
            if (s.model != m) return false;   // another key's load retired it meanwhile, and closes it
            s.model = null;
        }
        try { m.close(); } catch (Exception e) { throw new IllegalStateException("closing " + s.key + " failed", e); }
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
