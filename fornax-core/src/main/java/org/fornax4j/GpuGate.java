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
 *   <li><b>No starving, batch work's bound:</b> a batch call parked for {@code maxPark} ({@link #DEFAULT_MAX_PARK},
 *       60 s) runs one step, and then parks again; but only at a moment no live call is running: live work is never
 *       made to share for it. So in any window of maxPark plus one step, a batch call advances at least one step,
 *       unless live work runs throughout; and that step runs only while no live call does. That is the whole bound: no
 *       cap on yields per minute, which would make live work wait exactly when there is most of it. It is batch work's
 *       rule, not every class's. Zero turns it off.</li>
 *   <li><b>One batch call per device at a time:</b> another waits, in arrival order, for its turn before it starts
 *       ({@link #enter}). Its start is a yield point too: it doesn't start while higher work runs.</li>
 * </ul>
 * A batch call that enters a gate on a thread that holds a turn of it already (a provider's work calling another model)
 * shares that turn rather than wait for itself.
 *
 * <p>The linger and maxPark of the process's gates are {@code -Dfornax.gpu.lingerMs} and {@code -Dfornax.gpu.maxParkMs};
 * a value that isn't a number of milliseconds, 0 or more, is logged and the default used.
 *
 * <h2>The log</h2>
 * So that a slow render can be told from a busy GPU, each batch call's yields are counted ({@link Turn#job}): a park at
 * a yield point is logged at DEBUG, any park of a second or more (at its start too) at INFO, and the call's summary
 * when its turn closes, at INFO if it yielded at all ({@link Job#summary}). The last one is in {@link Stats#lastJob}.
 * Each line is logged outside the gate's lock, so a slow log handler doesn't hold up live work entering it.
 */
public final class GpuGate {
    /** The classes, most urgent first. */
    public enum Priority { LIVE, INTERACTIVE, BATCH }

    /** How long batch work stays parked once the last higher call is done. */
    public static final Duration DEFAULT_LINGER = Duration.ofMillis(300);
    /** How long a batch call stays parked before it may run one step: batch work's bound (see the class doc). */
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
    private long liveTurns, interactiveTurns, batchTurns, parks, yields, parkedNanos, longestParkNanos, maxParkSteps;
    private Job lastJob;                         // the last batch call's, once its turn closed

    /**
     * A gate of its own, not the process's: for a test, or a host that schedules its own device.
     * @param linger  how long batch work stays parked after the last higher call
     * @param maxPark how long a batch call stays parked before it may run one step, the bound on how long it can be
     *                held off (see the class doc); zero for never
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
            try { go = t.queue(stop) && t.park(stop, false) && !safely(stop); }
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
     * What the gate has done and is doing: turns by class, the batch calls' parks (how many, how many of them at a
     * yield point, for how long in all, the longest), the steps maxPark let run, what runs now, and the last batch
     * call's summary.
     */
    public synchronized Stats stats() {
        String state = live > 0 ? "live" : interactive > 0 ? "interactive"
                : batch == null ? "idle" : batchParked ? "batch parked" : "batch";
        return new Stats(device, state, live, interactive, batch != null, batchParked, batchQueue.size(), liveTurns,
                interactiveTurns, batchTurns, parks, yields, Duration.ofNanos(parkedNanos),
                Duration.ofNanos(longestParkNanos), maxParkSteps, lastJob);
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
     * @param parks              times a batch call parked, at its start or at a yield point
     * @param yields             those of the parks at a yield point, between two of a call's steps
     * @param parked             the time batch calls spent parked, in all
     * @param longestPark        the longest park
     * @param maxParkSteps       steps run because a call had been parked for maxPark
     * @param lastJob            the last batch call's summary, once its turn closed; null before
     */
    public record Stats(String device, String state, int liveRunning, int interactiveRunning, boolean batchRunning,
                        boolean batchParked, int batchWaiting, long liveTurns, long interactiveTurns, long batchTurns,
                        long parks, long yields, Duration parked, Duration longestPark, long maxParkSteps,
                        Job lastJob) {}

    /**
     * A batch call's yields so far, or in all once its turn closed: what tells a render slowed by live work from a slow
     * render.
     *
     * @param what         what the call is, as it entered the gate
     * @param yieldPoints  its yield points so far: its steps, as its engine counts them
     * @param yields       the yield points it parked at
     * @param waited       its whole wait for the GPU: for the batch turn, parked at its start, and at its yield points
     * @param longestPark  its longest single park
     * @param maxParkSteps the steps it ran because it had been parked for maxPark
     */
    public record Job(String what, long yieldPoints, long yields, Duration waited, Duration longestPark,
                      long maxParkSteps) {
        /**
         * The line logged when its turn closes, after the device: {@code IMAGE:flux2-klein: 16 yield points,
         * yielded 5×, waited 3.2 s (longest park 1.1 s), 0 maxPark steps}.
         */
        public String summary() {
            return what + ": " + yieldPoints + (yieldPoints == 1 ? " yield point" : " yield points") + ", yielded "
                    + yields + "×, waited " + seconds(waited.toNanos()) + " s (longest park "
                    + seconds(longestPark.toNanos()) + " s), " + maxParkSteps
                    + (maxParkSteps == 1 ? " maxPark step" : " maxPark steps");
        }
    }

    private static String seconds(long nanos) { return String.format(java.util.Locale.ROOT, "%.1f", nanos / 1e9); }

    private static final System.Logger LOG = System.getLogger(GpuGate.class.getName());

    /**
     * Logs, never throwing: a yield point is an engine's upcall, whose engine would fail the call on a throw, and a turn's
     * close must still give its thread's turn back. So a log handler that throws costs the line, not the call; and a
     * logger's own level check is inside, as a logger from another LoggerFinder may throw there too.
     */
    private static void say(System.Logger.Level level, String line) {
        try {
            if (LOG.isLoggable(level)) LOG.log(level, line);
        } catch (RuntimeException ignored) {}  // the line lost, as the call mustn't be
    }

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
        private long parkedSince;    // guarded by the gate: when its park now began (nanoTime), while batchParked
        // its yields, guarded by the gate as waited is: yield points so far, the ones it parked at, its longest park,
        // and the steps maxPark let it run
        private long yieldPoints, ownYields, ownLongestNanos, ownMaxParkSteps;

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

        /** This call's yields so far; a nested call's are its outer call's, as its yield points are. */
        public Job job() {
            if (outer != null) return outer.job();
            synchronized (GpuGate.this) { return jobNow(); }
        }

        /** {@link #job}, of a turn that isn't nested. Caller holds the gate. */
        private Job jobNow() {
            return new Job(what, yieldPoints, ownYields, Duration.ofNanos(waited), Duration.ofNanos(ownLongestNanos),
                    ownMaxParkSteps);
        }

        /**
         * A yield point: the engine is between two GPU graphs, with nothing of its own in flight. A batch call parks here
         * while higher work runs (see the class doc), and returns once it may go on, or at once once {@code stop} says
         * so; anything else returns at once. Never throws: it is called from engines' upcalls. A batch call's yield
         * points, and the ones it parked at, are counted in {@link #job}.
         */
        public void yieldPoint(BooleanSupplier stop) {
            if (outer != null) outer.yieldPoint(stop);
            else park(stop, true);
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

        /**
         * {@link #yieldPoint}, or the park at the call's start ({@code atYield} false, which isn't one of its steps);
         * false if an interrupt ended the park (the interrupt kept).
         */
        private boolean park(BooleanSupplier stop, boolean atYield) {
            if (priority != Priority.BATCH) return true;
            System.Logger.Level level = null;
            String line = null;
            try {
                synchronized (GpuGate.this) {
                    if (atYield && !closed) yieldPoints++;
                    if (closed || batch != this || !higherPending(System.nanoTime())) return true;
                    long start = System.nanoTime();
                    boolean forLive = live > 0;
                    parks++;
                    if (atYield) { ownYields++; yields++; }
                    batchParked = true;
                    parkedSince = start;
                    try {
                        while (true) {
                            if (safely(stop)) break;
                            long now = System.nanoTime();
                            if (!higherPending(now)) break;
                            if (maxParkNanos > 0 && now - start >= maxParkNanos && live == 0) {
                                maxParkSteps++;
                                ownMaxParkSteps++;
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
                        if (!closed) {   // else its job was summed at the close, this park so far in it
                            ownLongestNanos = Math.max(ownLongestNanos, took);
                            waited += took;
                        }
                        // a long park at INFO, as a slow render's reason; each shorter yield at DEBUG: they come per
                        // step; said once out of the gate, below
                        String work = forLive ? "live" : "interactive";
                        if (took >= LOGGED_NANOS) {
                            level = System.Logger.Level.INFO;
                            line = "GPU " + device + ": " + what + " parked " + seconds(took) + " s"
                                    + (atYield ? " at step " + yieldPoints : "") + " for " + work + " work";
                        } else if (atYield) {
                            level = System.Logger.Level.DEBUG;
                            line = "GPU " + device + ": " + what + " yielded at step " + yieldPoints + " for " + work
                                    + " work, waited " + took / 1_000_000 + " ms";
                        }
                    }
                }
            } finally {
                // outside the gate, as the summary is: a slow log handler mustn't hold up live calls entering it
                if (line != null) say(level, line);
            }
        }

        /** Wakes this turn if it is parked, to look again at whether it was asked to stop: a cancel calls it. */
        public void wake() {
            synchronized (GpuGate.this) { GpuGate.this.notifyAll(); }
        }

        /** Gives the turn back, or its place in the batch queue. Idempotent; a nested turn's close does nothing. */
        @Override public void close() {
            if (outer != null) return;
            Job job = null;
            synchronized (GpuGate.this) {
                if (closed) return;
                closed = true;
                switch (priority) {
                    case LIVE -> { live--; higherDoneAt = System.nanoTime(); }
                    case INTERACTIVE -> { interactive--; higherDoneAt = System.nanoTime(); }
                    case BATCH -> {
                        if (batch == this) {
                            batch = null;
                            if (batchParked) {   // parked on another thread: its job has the park so far, and stays so
                                long took = System.nanoTime() - parkedSince;
                                ownLongestNanos = Math.max(ownLongestNanos, took);
                                waited += took;
                            }
                            job = lastJob = jobNow();
                        } else batchQueue.remove(this);   // gave up waiting for it: no job ran
                    }
                }
                GpuGate.this.notifyAll();
            }
            if (held.get() == this) {
                if (previous != null) held.set(previous);
                else held.remove();
            }
            // outside the gate: a slow log handler mustn't hold up live calls entering it
            if (job != null) say(job.yields() > 0 ? System.Logger.Level.INFO : System.Logger.Level.DEBUG,
                    "GPU " + device + ": " + job.summary());
        }

        @Override public String toString() { return "Turn[" + device + ", " + priority + ", " + what + "]"; }
    }

    /** A stop check that throws counts as a stop: a yield point never throws. */
    private static boolean safely(BooleanSupplier stop) {
        try { return stop.getAsBoolean(); } catch (RuntimeException e) { return true; }
    }
}
