package org.fornax4j;

import org.fornax4j.api.Capability;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Who computes on a GPU when models of different kinds share it: live work (a live transcription's decodes, speech)
 * before interactive work (chat, embeddings, a whole file's transcription) before batch work (images, video, songs,
 * stems). One gate per device, for the whole process ({@link #of}); {@link InProcessProvider} enters it for every
 * engine call, once the model is leased, unless the model is on the CPU ({@link GpuWork#onGpu}).
 *
 * <h2>The rules</h2>
 * <ul>
 *   <li><b>Only batch work ever waits.</b> A live or interactive call enters at once, and only tells the gate it is
 *       running, so it is never slower than it would be without the gate.</li>
 *   <li><b>Batch work parks at its next yield point</b> ({@link Turn#yieldPoint}: an engine's step, between two GPU
 *       graphs, as {@link Call#checkpoint()} asks) while any higher class is running, and resumes once none has run for
 *       the linger ({@link #DEFAULT_LINGER}, 300 ms), so a step can't slip into the gap between one live decode and the
 *       next. It keeps its memory meanwhile: nothing is freed for a park.</li>
 *   <li><b>No starving:</b> a batch call parked for {@code maxPark} ({@link #DEFAULT_MAX_PARK}, 60 s) runs one step, and
 *       then parks again; but only at a moment no live call is running: live work is never made to share for it.
 *       Zero turns that off.</li>
 *   <li><b>One batch call per device at a time:</b> another waits, in arrival order, for its turn before it starts
 *       ({@link #enter}). Its start is a yield point too: it doesn't start while higher work runs.</li>
 * </ul>
 * A batch call that enters a gate on a thread that holds a turn of it already (a provider's work calling another model)
 * shares that turn rather than wait for itself.
 *
 * <p>The linger and maxPark of the process's gates are {@code -Dfornax.gpu.lingerMs} and {@code -Dfornax.gpu.maxParkMs};
 * a value that isn't a number of milliseconds, 0 or more, is logged and the default used.
 */
public final class GpuGate {
    /** The classes, most urgent first. */
    public enum Priority { LIVE, INTERACTIVE, BATCH }

    /** How long batch work stays parked once the last higher call is done. */
    public static final Duration DEFAULT_LINGER = Duration.ofMillis(300);
    /** How long a batch call stays parked before it may run one step. */
    public static final Duration DEFAULT_MAX_PARK = Duration.ofSeconds(60);
    /** How often a waiting call checks whether it was asked to stop, for a stop no one wakes it for. */
    private static final long POLL_NANOS = Duration.ofMillis(100).toNanos();
    /** A park at least this long is logged. */
    private static final long LOGGED_NANOS = Duration.ofSeconds(1).toNanos();

    private static final Map<String, GpuGate> GATES = new ConcurrentHashMap<>();

    /**
     * The process's gate for this device: "0" for the first (and, until models are placed on devices of their own, the
     * only) one.
     */
    public static GpuGate of(String device) {
        return GATES.computeIfAbsent(Objects.requireNonNull(device, "device"), d -> new GpuGate(d,
                millis("fornax.gpu.lingerMs", System.getProperty("fornax.gpu.lingerMs"), DEFAULT_LINGER),
                millis("fornax.gpu.maxParkMs", System.getProperty("fornax.gpu.maxParkMs"), DEFAULT_MAX_PARK)));
    }

    /**
     * A property's value in milliseconds: {@code fallback} when it isn't set, and, with a warning in the log, when it
     * isn't a whole number of them, zero or more, so that a typo costs the setting rather than every engine call.
     */
    static Duration millis(String property, String value, Duration fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            long ms = Long.parseLong(value.strip());
            if (ms >= 0) return Duration.ofMillis(ms);
        } catch (NumberFormatException e) {
            // warned below
        }
        System.getLogger(GpuGate.class.getName()).log(System.Logger.Level.WARNING, "-D" + property + "=" + value
                + " isn't a number of milliseconds, 0 or more: using " + fallback.toMillis());
        return fallback;
    }

    /** The stats of each of the process's gates, by device, for a server's report. */
    public static Map<String, Stats> allStats() {
        Map<String, Stats> out = new TreeMap<>();
        GATES.forEach((d, g) -> out.put(d, g.stats()));
        return out;
    }

    /**
     * The class of an engine call made for {@code use}: speech is live; images, edits, video, songs and stems are batch;
     * everything else (chat, embeddings, a whole file's transcription) is interactive. A live transcription's decodes
     * are live, which the caller says, as their use is {@link Capability#TRANSCRIPTION} too.
     */
    public static Priority priority(Capability use) {
        return switch (use) {
            case SPEECH -> Priority.LIVE;
            case IMAGE, IMAGE_EDIT, VIDEO, SONG, STEMS -> Priority.BATCH;
            default -> Priority.INTERACTIVE;
        };
    }

    private final String device;
    private final long lingerNanos, maxParkNanos;
    private final ThreadLocal<Turn> held = new ThreadLocal<>();

    // guarded by this
    private int live, interactive;               // turns of each running
    private long higherDoneAt;                   // when the last live or interactive turn closed (nanoTime)
    private Turn batch;                          // the batch turn running (or parked), if any
    private boolean batchParked;
    private final ArrayDeque<Turn> batchQueue = new ArrayDeque<>();
    private long liveTurns, interactiveTurns, batchTurns, parks, parkedNanos, longestParkNanos, maxParkSteps;

    /**
     * A gate of its own, not the process's: for a test, or a host that schedules its own device.
     * @param linger  how long batch work stays parked after the last higher call
     * @param maxPark how long a batch call stays parked before it may run one step; zero for never
     */
    public GpuGate(String device, Duration linger, Duration maxPark) {
        this.device = Objects.requireNonNull(device, "device");
        if (linger.isNegative() || maxPark.isNegative()) throw new IllegalArgumentException("negative linger or maxPark");
        this.lingerNanos = linger.toNanos();
        this.maxParkNanos = maxPark.toNanos();
        this.higherDoneAt = System.nanoTime() - lingerNanos;   // no higher work yet: no linger
    }

    public String device() { return device; }

    /** {@link #enter(Priority, String, BooleanSupplier)}, never stopped while it waits. */
    public Turn enter(Priority priority, String what) { return enter(priority, what, () -> false); }

    /**
     * A turn for a call of this class, to {@link Turn#close} when the call is done. Live and interactive turns are
     * given at once. A batch turn waits for the device's batch turn, then parks while higher work runs, as at a yield
     * point.
     *
     * @param what what the call is, for the log
     * @param stop polled while a batch call waits: true, or throwing, gives up
     * @throws CancellationException if {@code stop} said so (or threw), or the thread was interrupted (the interrupt kept), while it
     *                               waited for the batch turn or parked at its start
     */
    public Turn enter(Priority priority, String what, BooleanSupplier stop) {
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(stop, "stop");
        Turn outer = held.get();
        if (outer != null) {
            synchronized (this) {
                if (outer.closed) outer = null;   // closed from another thread
                // a batch call nested in one on this thread shares its turn: waiting for it would wait for itself
                else if (priority == Priority.BATCH) return new Turn(outer);
            }
        }
        Turn t = new Turn(priority, what);
        t.previous = outer;
        if (priority == Priority.BATCH) {
            // both waits at its start, for the batch turn and then parked while higher work runs, end one of two ways:
            // it goes on, or it gives up (stopped, its stop check throwing, or interrupted), its place in the queue or its
            // turn given back (close), rather than run whole, as its engine hasn't started for a stop of the model to reach
            boolean go = false;
            try { go = t.queue(stop) && t.park(stop) && !safely(stop); }
            finally { if (!go) t.close(); }
            if (!go) throw new CancellationException((Thread.currentThread().isInterrupted() ? "interrupted" : "cancelled")
                    + " while waiting for the GPU");
        } else synchronized (this) {
            if (priority == Priority.LIVE) { live++; liveTurns++; }
            else { interactive++; interactiveTurns++; }
        }
        held.set(t);
        return t;
    }

    /** Whether batch work must park now: higher work running, or done less than the linger ago. Caller holds this. */
    private boolean higherPending(long now) {
        return live > 0 || interactive > 0 || now - higherDoneAt < lingerNanos;
    }

    /** Waits up to {@code nanos} on this; false if interrupted (the interrupt kept). Caller holds this. */
    private boolean waitNanos(long nanos) {
        if (nanos <= 0) return true;
        try {
            wait(Math.max(1, nanos / 1_000_000), 0);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * What the gate has done and is doing: turns by class, the batch calls' parks (how many, for how long in all, the
     * longest), the steps maxPark let run, and what runs now.
     */
    public synchronized Stats stats() {
        String state = live > 0 ? "live" : interactive > 0 ? "interactive"
                : batch == null ? "idle" : batchParked ? "batch parked" : "batch";
        return new Stats(device, state, live, interactive, batch != null, batchParked, batchQueue.size(), liveTurns,
                interactiveTurns, batchTurns, parks, Duration.ofNanos(parkedNanos), Duration.ofNanos(longestParkNanos),
                maxParkSteps);
    }

    /**
     * A gate's figures.
     *
     * @param state              what runs now: "idle", "live", "interactive", "batch" or "batch parked"
     * @param liveRunning        live turns running now
     * @param interactiveRunning interactive turns running now
     * @param batchRunning       whether a batch call holds the device's batch turn (running or parked)
     * @param batchParked        whether it is parked
     * @param batchWaiting       batch calls waiting for the batch turn
     * @param parks              times a batch call parked
     * @param parked             the time batch calls spent parked, in all
     * @param longestPark        the longest park
     * @param maxParkSteps       steps run because a call had been parked for maxPark
     */
    public record Stats(String device, String state, int liveRunning, int interactiveRunning, boolean batchRunning,
                        boolean batchParked, int batchWaiting, long liveTurns, long interactiveTurns, long batchTurns,
                        long parks, Duration parked, Duration longestPark, long maxParkSteps) {}

    /**
     * One call's turn. Its methods may be called from any thread: the call's work often runs on its model's own thread
     * ({@link ModelThread#bindTurn}), not on the one that entered the gate.
     */
    public final class Turn implements AutoCloseable {
        private final Priority priority;
        private final String what;
        private final Turn outer;    // a nested turn's: the turn it shares
        private Turn previous;       // the turn its thread held when it entered, held again once it closes
        private long waited;         // guarded by the gate
        private boolean closed;      // guarded by the gate

        private Turn(Priority priority, String what) {
            this.priority = priority;
            this.what = what == null ? priority.name().toLowerCase(java.util.Locale.ROOT) : what;
            this.outer = null;
        }

        private Turn(Turn outer) {
            this.priority = outer.priority;
            this.what = outer.what;
            this.outer = outer;
        }

        public Priority priority() { return priority; }

        /** The time this call waited for the GPU so far: for its batch turn, and parked. */
        public Duration waited() {
            synchronized (GpuGate.this) { return Duration.ofNanos(outer != null ? 0 : waited); }
        }

        /**
         * A yield point: the engine is between two GPU graphs, with nothing of its own in flight. A batch call parks here
         * while higher work runs (see the class doc), and returns once it may go on, or at once once {@code stop} says
         * so; anything else returns at once. Never throws: it is called from engines' upcalls.
         */
        public void yieldPoint(BooleanSupplier stop) {
            if (outer != null) outer.yieldPoint(stop);
            else park(stop);
        }

        /**
         * Waits for the device's batch turn, in arrival order, and takes it; false if stopped (its check throwing too) or
         * interrupted (the interrupt kept) first, still in the queue for {@link #close} to take it out.
         */
        private boolean queue(BooleanSupplier stop) {
            synchronized (GpuGate.this) {
                long start = System.nanoTime();
                boolean wasWaiting = false;
                batchQueue.add(this);
                while (batch != null || batchQueue.peek() != this) {
                    wasWaiting = true;
                    if (safely(stop) || !waitNanos(POLL_NANOS)) return false;
                }
                batchQueue.poll();
                batch = this;
                batchTurns++;
                if (wasWaiting) waited += System.nanoTime() - start;
                return true;
            }
        }

        /** {@link #yieldPoint}; false if an interrupt ended the park (the interrupt kept). */
        private boolean park(BooleanSupplier stop) {
            if (priority != Priority.BATCH) return true;
            synchronized (GpuGate.this) {
                if (closed || batch != this || !higherPending(System.nanoTime())) return true;
                long start = System.nanoTime();
                boolean forLive = live > 0;
                parks++;
                batchParked = true;
                try {
                    while (true) {
                        if (safely(stop)) break;
                        long now = System.nanoTime();
                        if (!higherPending(now)) break;
                        if (maxParkNanos > 0 && now - start >= maxParkNanos && live == 0) {
                            maxParkSteps++;
                            break;
                        }
                        forLive |= live > 0;
                        long wait = live > 0 || interactive > 0 ? POLL_NANOS : higherDoneAt + lingerNanos - now;
                        if (maxParkNanos > 0) wait = Math.min(wait, Math.max(1, start + maxParkNanos - now));
                        if (!waitNanos(Math.min(wait, POLL_NANOS))) return false;
                    }
                    return true;
                } finally {
                    long took = System.nanoTime() - start;
                    batchParked = false;
                    parkedNanos += took;
                    longestParkNanos = Math.max(longestParkNanos, took);
                    waited += took;
                    if (took >= LOGGED_NANOS)
                        System.getLogger(GpuGate.class.getName()).log(System.Logger.Level.INFO, "GPU " + device + ": "
                                + what + " parked " + String.format(java.util.Locale.ROOT, "%.1f", took / 1e9) + " s for "
                                + (forLive ? "live" : "interactive") + " work");
                }
            }
        }

        /** Wakes this turn if it is parked, to look again at whether it was asked to stop: a cancel calls it. */
        public void wake() {
            synchronized (GpuGate.this) { GpuGate.this.notifyAll(); }
        }

        /** Gives the turn back, or its place in the batch queue. Idempotent; a nested turn's close does nothing. */
        @Override public void close() {
            if (outer != null) return;
            synchronized (GpuGate.this) {
                if (closed) return;
                closed = true;
                switch (priority) {
                    case LIVE -> { live--; higherDoneAt = System.nanoTime(); }
                    case INTERACTIVE -> { interactive--; higherDoneAt = System.nanoTime(); }
                    case BATCH -> {
                        if (batch == this) batch = null;
                        else batchQueue.remove(this);   // gave up waiting for it
                    }
                }
                GpuGate.this.notifyAll();
            }
            if (held.get() == this) {
                if (previous != null) held.set(previous);
                else held.remove();
            }
        }

        @Override public String toString() { return "Turn[" + device + ", " + priority + ", " + what + "]"; }
    }

    /** A stop check that throws counts as a stop: a yield point never throws. */
    private static boolean safely(BooleanSupplier stop) {
        try { return stop.getAsBoolean(); } catch (RuntimeException e) { return true; }
    }
}
