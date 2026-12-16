package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.api.Priority;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Who computes on a GPU when models of different kinds share it, by class ({@link Priority}): live work (a live
 * transcription's decodes, speech) before interactive work (chat, embeddings, a whole file's transcription) before
 * batch work (images, video, songs, stems) before background work (whatever a caller lowered to it, as
 * {@link Priority#where} lets it). One gate per device, for the whole process ({@link #of}); {@link InProcessProvider}
 * enters it for every engine call, once the model is leased, unless the model is on the CPU ({@link GpuWork#onGpu}).
 *
 * <h2>The rules</h2>
 * <ul>
 *   <li><b>Only batch and background work ever waits.</b> A live or interactive call enters at once, and only tells
 *       the gate it is running, so it is never slower than it would be without the gate.</li>
 *   <li><b>Batch and background work park at their next yield point</b> ({@link Turn#yieldPoint}: an engine's step,
 *       between two GPU graphs, as {@link Call#checkpoint()} asks) while any live or interactive call is running, and
 *       resume once none has run for the linger ({@link #DEFAULT_LINGER}, 300 ms), so a step can't slip into the gap
 *       between one live decode and the next. They keep their memory meanwhile: nothing is freed for a park.</li>
 *   <li><b>No starving, batch work's bound:</b> a batch call parked for {@code maxPark} ({@link #DEFAULT_MAX_PARK},
 *       60 s) runs one step, and then parks again; but only at a moment no live call is running: live work is never
 *       made to share for it. So in any window of maxPark plus one step, a batch call advances at least one step,
 *       unless live work runs throughout; and that step runs only while no live call does. That is the whole bound: no
 *       cap on yields per minute, which would make live work wait exactly when there is most of it. Zero turns it
 *       off.</li>
 *   <li><b>Background work has no bound:</b> it stays parked for as long as live or interactive work keeps coming, as
 *       work nobody waits for should, however long that is; no maxPark step.</li>
 *   <li><b>One batch or background call per device at a time</b>, the device's batch turn: another waits for it
 *       before it starts ({@link #enter}), batch calls first, then background ones, each in arrival order, so a batch
 *       call that comes after a background one waiting still goes first. Its start is a yield point too: it doesn't
 *       start while higher work runs.</li>
 *   <li><b>Background work gives way to every higher class, batch included.</b> A background call holding the batch
 *       turn parks at its next yield point while a batch call waits for the turn, as it does for live or interactive
 *       work, and parked, at its start or at a yield point, it hands the batch turn to the batch call waiting. It
 *       stays parked, and takes the batch turn back only once no batch call holds it or waits for it and no live or
 *       interactive work is pending; a background call waiting for the turn meanwhile waits behind it. So a batch
 *       call waits for one step of a background call at most, never for the whole of it, where the background call's
 *       engine has yield points: one with none (an embedding, a chat) holds the batch turn for its whole call, until
 *       #975's part 7 splits such calls into small batches. Without this, a background call that live work kept parked
 *       would hold the batch turn throughout, and a batch call behind it would wait as long, with no bound (a priority
 *       inversion), as maxPark bounds only the park of the call holding the turn. The batch call then runs as any
 *       batch call does: it parks for live work, and maxPark bounds its parks. A park keeps a call's memory, so while
 *       a background call is handed over its model and buffers stay on the device beside the batch call's: two jobs'
 *       memory at once. That is the price of the bound; the memory-pressure part of
 *       #975's design (its section 3.5) is where a parked call's memory is to be given back when the device needs it.
 *       Parking at a yield point for a batch call waiting, rather than only handing over when live work has parked it
 *       already, is what makes the bound one step whether or not live work comes, and keeps the rule one rule: a
 *       background call never runs a step while any higher class waits. Stopped or interrupted while handed over, it
 *       doesn't take the turn back: it winds down without it, its engine asked to cancel before its yield point
 *       returns ({@link ModelThread#checkpoint}), so it starts no step beside the batch call's.</li>
 * </ul>
 * A batch or background call that enters a gate on a thread that holds a turn of it already (a provider's work calling
 * another model) shares that turn, and its class, rather than wait for itself; but not a turn closed, or winding down
 * without the batch turn: then it waits for a turn of its own, rather than start GPU work beside the batch call.
 *
 * <p>The linger and maxPark of the process's gates are {@code -Dfornax.gpu.lingerMs} and {@code -Dfornax.gpu.maxParkMs};
 * a value that isn't a number of milliseconds, 0 or more, is logged and the default used.
 *
 * <h2>The log</h2>
 * So that a slow render can be told from a busy GPU, each batch or background call's yields are counted
 * ({@link Turn#job}): a park at a yield point is logged at DEBUG, any park of a second or more (at its start too) at
 * INFO, and the call's summary when its turn closes, at INFO if it yielded at all ({@link Job#summary}). The last one
 * is in {@link Stats#lastJob}.
 * A park cut short by a close from another thread (a cancel, its engine still winding down) is counted, and said, up
 * to the close, and the job is final from then on.
 *
 * <p>Each turn's life is an explicit state machine, its moves listed with what each counts and says on
 * {@code State}: one method makes every move, and with it every count and line, under the gate's lock, so that no path
 * misses a count or doubles one, a turn closes once, and nothing changes a job after its close. The lines it builds are
 * said once the lock is let go, on every way out, so a slow log handler doesn't hold up live work entering the gate, and
 * a throwing one costs only its line.
 *
 * <p>A turn's yield points come from its model's thread only ({@link Turn#yieldPoint}), as
 * {@link ModelThread#checkpoint} makes them: so one thread at most is ever parked in a turn, and a park is that thread's
 * own. A yield point from any other thread is no step of the call: it is logged at WARN, once per turn, so that a
 * caller breaking the rule shows up, and isn't counted.
 */
public final class GpuGate {
    /** How long batch and background work stays parked once the last higher call is done. */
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
     * The class of an engine call made for {@code use} by default: speech is live; images, edits, video, songs and stems
     * are batch; everything else (chat, embeddings, a whole file's transcription) is interactive. A live transcription's
     * decodes are live, which the caller says, as their use is {@link Capability#TRANSCRIPTION} too. Nothing is
     * background by default: a caller lowers its own calls to it ({@link Priority#forCall}).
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

    // guarded by this; the counts and the batch turn change only in moved
    private int live, interactive;               // turns of each running
    private long higherDoneAt;                   // when the last live or interactive turn closed (nanoTime)
    private Turn batch;                          // the batch turn's holder, batch or background, running or parked
    private Turn handedOver;                     // a background call parked that handed the batch turn to batch work
    // waiting for the batch turn: batch calls first, then background ones, each in arrival order (queue)
    private final List<Turn> batchQueue = new ArrayList<>();
    private long liveTurns, interactiveTurns, batchTurns, backgroundTurns, parks, yields, parkedNanos, longestParkNanos,
            maxParkSteps;
    private Job lastJob;                         // the last batch or background call's, once its turn closed

    /**
     * A gate of its own, not the process's: for a test, or a host that schedules its own device.
     * @param linger  how long batch and background work stays parked after the last higher call
     * @param maxPark how long a batch call stays parked before it may run one step, the bound on how long it can be
     *                held off (see the class doc); zero for never. Background calls have no such bound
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
     * given at once. A batch or background turn waits for the device's batch turn, then parks while higher work runs,
     * as at a yield point.
     *
     * @param what what the call is, for the log
     * @param stop polled while a batch or background call waits: true, or throwing, gives up
     * @throws CancellationException if {@code stop} said so (or threw), or the thread was interrupted (the interrupt kept), while it
     *                               waited for the batch turn or parked at its start, or its turn was closed from
     *                               another thread meanwhile
     */
    public Turn enter(Priority priority, String what, BooleanSupplier stop) {
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(stop, "stop");
        Turn outer = held.get();
        if (outer != null) {
            synchronized (this) {
                // closed from another thread, or winding down without the batch turn: no turn to share, and waiting
                // can't be for itself
                if (outer.state == State.CLOSED || outer.state == State.WINDING_DOWN) outer = null;
                // a batch or background call nested in one on this thread shares its turn, and so its class: waiting
                // for it would wait for itself
                else if (waits(priority)) return new Turn(outer);
            }
        }
        Turn t = new Turn(priority, what);
        t.previous = outer;
        if (waits(priority)) {
            // both waits at its start, for the batch turn and then parked while higher work runs, end one of two ways:
            // it goes on, or it gives up (stopped, its stop check throwing, or interrupted), its place in the queue or its
            // turn given back (close), rather than run whole, as its engine hasn't started for a stop of the model to reach
            boolean go = false;
            try { go = t.start(stop) && !safely(stop); }
            finally { if (!go) t.close(); }
            if (!go) throw new CancellationException((Thread.currentThread().isInterrupted() ? "interrupted" : "cancelled")
                    + " while waiting for the GPU");
        } else synchronized (this) {
            t.moved(State.RUNNING, false, System.nanoTime(), new ArrayList<>(0));   // says nothing
        }
        held.set(t);
        return t;
    }

    /**
     * Whether a call of this class waits for the device's batch turn, and parks for higher work: batch and background
     * calls do; live and interactive ones never wait.
     */
    static boolean waits(Priority priority) { return priority == Priority.BATCH || priority == Priority.BACKGROUND; }

    /**
     * Whether batch or background work must park now: live or interactive work running, or done less than the linger
     * ago. Caller holds this.
     */
    private boolean higherPending(long now) {
        return live > 0 || interactive > 0 || now - higherDoneAt < lingerNanos;
    }

    /** Whether a batch call waits for the batch turn: the first in the queue is one, as batch calls come first. */
    private boolean batchWaiting() {
        return !batchQueue.isEmpty() && batchQueue.getFirst().priority == Priority.BATCH;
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

    /** The batch turn's holder, batch or background, running or parked, if any: for a test to see where it is. */
    synchronized Turn batchTurn() { return batch; }

    /** The classes of the calls waiting for the batch turn, in the order they will get it: for a test. */
    synchronized List<Priority> queued() { return batchQueue.stream().map(Turn::priority).toList(); }

    /**
     * What the gate has done and is doing: turns by class, the batch and background calls' parks (how many, how many
     * of them at a yield point, for how long in all, the longest), the steps maxPark let run, what runs now, and the
     * last batch or background call's summary.
     */
    public synchronized Stats stats() {
        // parked is the batch turn's own state, not a flag a closed turn's park could clear for the next call (#982)
        boolean parked = batch != null && batch.state.parked();
        boolean background = batch != null && batch.priority == Priority.BACKGROUND;
        // a background call that handed the batch turn over is parked, but holds no turn
        boolean backgroundParked = parked && background || handedOver != null;
        int backgroundWaiting = (int) batchQueue.stream().filter(t -> t.priority == Priority.BACKGROUND).count();
        String state = live > 0 ? "live" : interactive > 0 ? "interactive"
                : batch == null ? (handedOver != null ? "background parked" : "idle")
                : (background ? "background" : "batch") + (parked ? " parked" : "");
        return new Stats(device, state, live, interactive, batch != null && !background, parked && !background,
                batchQueue.size() - backgroundWaiting, background, backgroundParked, backgroundWaiting, liveTurns,
                interactiveTurns, batchTurns, backgroundTurns, parks, yields, Duration.ofNanos(parkedNanos),
                Duration.ofNanos(longestParkNanos), maxParkSteps, lastJob);
    }

    /**
     * A gate's figures.
     *
     * @param state              what runs now: "idle", "live", "interactive", "batch", "batch parked",
     *                           "background" or "background parked"
     * @param liveRunning        live turns running now
     * @param interactiveRunning interactive turns running now
     * @param batchRunning       whether a batch call holds the device's batch turn (running or parked)
     * @param batchParked        whether it is parked
     * @param batchWaiting       batch calls waiting for the batch turn
     * @param backgroundRunning  whether a background call holds the device's batch turn (running or parked)
     * @param backgroundParked   whether a background call is parked: one holding the batch turn, or one that handed
     *                           it to a batch call and holds none (so not {@code backgroundRunning})
     * @param backgroundWaiting  background calls waiting for the batch turn, after the batch ones
     * @param backgroundTurns    background calls that held the batch turn
     * @param parks              times a batch or background call parked, at its start or at a yield point
     * @param yields             those of the parks at a yield point, between two of a call's steps
     * @param parked             the time batch and background calls spent parked, in all
     * @param longestPark        the longest park
     * @param maxParkSteps       steps run because a batch call had been parked for maxPark
     * @param lastJob            the last batch or background call's summary, once its turn closed; null before
     */
    public record Stats(String device, String state, int liveRunning, int interactiveRunning, boolean batchRunning,
                        boolean batchParked, int batchWaiting, boolean backgroundRunning, boolean backgroundParked,
                        int backgroundWaiting, long liveTurns, long interactiveTurns, long batchTurns,
                        long backgroundTurns, long parks, long yields, Duration parked, Duration longestPark,
                        long maxParkSteps, Job lastJob) {}

    /**
     * A batch or background call's yields so far, or in all once its turn closed: what tells a render slowed by live
     * work from a slow render.
     *
     * @param what         what the call is, as it entered the gate
     * @param yieldPoints  its yield points so far: its steps, as its engine counts them
     * @param yields       the yield points it parked at
     * @param waited       its whole wait for the GPU: for the batch turn, parked at its start, and at its yield points
     * @param longestPark  its longest single park
     * @param maxParkSteps the steps it ran because it had been parked for maxPark: none for a background call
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

    /** A line for the log, built under the gate's lock by {@link Turn#moved} and said once out of it. */
    private record Line(System.Logger.Level level, String text) {}

    /**
     * Says each line, never throwing: a yield point is an engine's upcall, whose engine would fail the call on a throw,
     * and a turn's close must still give its thread's turn back. So a log handler that throws costs its line, not the
     * call or the lines after it; and a logger's own level check is inside, as a logger from another LoggerFinder may
     * throw there too. Called only once the gate's lock is let go, so a slow log handler doesn't hold up live work
     * entering the gate.
     */
    private static void say(List<Line> lines) {
        for (Line l : lines) {
            try {
                if (LOG.isLoggable(l.level())) LOG.log(l.level(), l.text());
            } catch (RuntimeException ignored) {}  // the line lost, as the call mustn't be
        }
    }

    /**
     * Where a turn is in its life. A turn's state, and every count and log line about it, change in one place,
     * {@link Turn#moved}, under the gate's lock: so a count can't be missed on one path and doubled on another, a turn
     * closes once, and its lines are said once the lock is let go, whatever way the call ends. (The one line that is no
     * move's, a foreign thread's yield point's warning below, is built under the lock and said after it too.) These are
     * the only moves ({@link GpuGate#moves}); {@code moved} throws {@link IllegalStateException} for any other, before
     * it changes anything.
     *
     * <p>A batch and a background turn make the same moves ({@link GpuGate#MOVES}), as both wait for the device's batch
     * turn and park at yield points, but for the ones only a background turn makes ({@link GpuGate#BACKGROUND_MOVES}):
     * it hands the batch turn to batch work (HANDED_OVER) and may wind down without it (WINDING_DOWN). Otherwise they
     * differ in where a background turn joins the queue, what it counts, and that maxPark never ends its park.
     * "Batch turn" below is the device's one, which either class's call holds.
     *
     * <p>The moves, what makes each, and what it counts and says:
     * <ul>
     *   <li>{@code NEW → RUNNING}, live or interactive: {@link GpuGate#enter}. One more of its class running, and one
     *       more turn of it; a live one makes the park of a parked batch or background call one "for live work", and
     *       an interactive one a handed-over call's park "for batch work" one "for interactive work".</li>
     *   <li>{@code NEW → RUNNING}, batch or background: {@code enter}, with the batch turn free, no one waiting for it
     *       and no higher work pending. One more turn of its class.</li>
     *   <li>{@code NEW → PARKED_AT_START}, batch or background: {@code enter}, the batch turn free, no one waiting for
     *       it, but higher work pending. One more turn of its class, and a park starts (one more park; no yield: no
     *       step has run).</li>
     *   <li>{@code NEW → QUEUED}, batch: {@code enter}, the batch turn held or others waiting for it. It joins the
     *       queue after the batch calls waiting, before the background ones.</li>
     *   <li>{@code NEW → QUEUED}, background: as batch, but it joins the queue at its end, after everyone; and it
     *       queues too while the batch turn is free but a background call that handed it over waits to take it back.
     *       </li>
     *   <li>{@code QUEUED → RUNNING} or {@code PARKED_AT_START}: the batch turn freed with it first in the queue. As
     *       from NEW, and its time in the queue added to its wait. A background call behind a batch one isn't first, so
     *       the batch turn's freeing is no move of its: it waits on; nor while a handed-over one is still to take the
     *       turn back, which goes first.</li>
     *   <li>{@code PARKED_AT_START → RUNNING}: its park ends, for one of: no higher work for the linger, maxPark passed
     *       with no live call running (one more maxPark step; batch only: for a background call maxPark is no event at
     *       all, and its park goes on), a stop, or an interrupt. The park's time is added to its wait, the gate's parked
     *       time and both longest parks; a park of a second or more is said at INFO. A stop or an interrupt then closes
     *       it (enter gives up).</li>
     *   <li>{@code RUNNING → RUNNING}: a yield point from its model's thread with no higher work pending. One more yield
     *       point. The turn's first yield point names its model's thread.</li>
     *   <li>{@code RUNNING → PARKED}: a yield point from its model's thread with higher work pending. One more yield
     *       point, park and yield; that thread waits out the park.</li>
     *   <li>{@code RUNNING → HANDED_OVER}, background: a yield point from its model's thread with a batch call waiting
     *       for the batch turn, higher work pending or not. Counted as {@code RUNNING → PARKED}, and the batch turn is
     *       free, for the first batch call in the queue to take; the park is "for batch work" unless live or
     *       interactive work is pending too.</li>
     *   <li>{@code PARKED_AT_START → HANDED_OVER} or {@code PARKED → HANDED_OVER}, background: a batch call joins the
     *       queue ({@code enter}, on the batch call's thread). The park goes on, uncounted (it is the same park); the
     *       batch turn is free, for that batch call.</li>
     *   <li>{@code HANDED_OVER → RUNNING}: the batch turn free, no batch call waiting for it and no higher work
     *       pending. It takes the batch turn back (no new turn of its class: it is the same call) and its park ends,
     *       counted and said as from PARKED or PARKED_AT_START. maxPark never ends it.</li>
     *   <li>{@code HANDED_OVER → WINDING_DOWN}: a stop or an interrupt of the thread parked. The park ends, counted and
     *       said as from PARKED; the call goes on, to wind down, without the batch turn, which the batch call has. A
     *       background call waiting may take the turn from here, and a call entering on its thread takes a turn of its
     *       own rather than share this one. An interrupt counts as a stop here: {@link ModelThread#checkpoint} stops a
     *       call whose turn winds down, and so asks its engine to cancel, before it returns to the engine, the interrupt
     *       kept, so no step of its runs beside the batch call's. Parked at its start, {@code enter} then gives up
     *       (WINDING_DOWN then CLOSED), as from PARKED_AT_START.</li>
     *   <li>{@code WINDING_DOWN → WINDING_DOWN}: a yield point from its model's thread. One more yield point; it never
     *       parks, as it holds no turn to park in, and its call was told to stop.</li>
     *   <li>{@code PARKED → RUNNING}: the park ends, as from PARKED_AT_START (a stop or an interrupt of the model's
     *       thread, the one parked). Counted as that is, and said at DEBUG with its step, or at INFO if a second or
     *       more.</li>
     *   <li>{@code RUNNING → CLOSED}: {@link Turn#close}, from any thread. Live or interactive: one fewer running, and
     *       the linger starts. Batch or background: the batch turn is free, for the first in the queue, its job
     *       ({@link Turn#job}) is taken, as the gate's {@link Stats#lastJob}, and its summary said: at INFO if it
     *       yielded, else at DEBUG.</li>
     *   <li>{@code PARKED → CLOSED}, {@code PARKED_AT_START → CLOSED} or {@code HANDED_OVER → CLOSED}: a close from
     *       another thread mid-park. The park so far is counted and said as at its end, then as from RUNNING, but a
     *       handed-over turn frees no batch turn, as it holds none. The parked thread waits on until no higher work is
     *       pending (a cancel's stop is what usually ends it), changing nothing more: its job is the one taken at the
     *       close. Parked at its start, {@code enter} then gives up rather than start its engine without the turn.</li>
     *   <li>{@code WINDING_DOWN → CLOSED}: {@link Turn#close}, from any thread. Its job is taken and said, as from
     *       RUNNING; it frees no batch turn.</li>
     *   <li>{@code QUEUED → CLOSED}: it gave up waiting for the batch turn ({@code enter} closes it). It leaves the
     *       queue; it ran no job, so there is none.</li>
     *   <li>{@code NEW → CLOSED}: a turn given back before it entered. Nothing.</li>
     * </ul>
     *
     * <p>Every event in every state makes one of those moves or none, so no other move is reachable: a close of a
     * CLOSED turn, and a yield point or the end of a park of a CLOSED turn (one closed from another thread while its
     * engine winds down), are no move; a live or interactive turn's yield point is none; a yield point in NEW, QUEUED
     * or PARKED_AT_START can't come, as {@code enter} hasn't given the turn out, and would be none. A yield point from
     * its model's thread in PARKED or HANDED_OVER can't come either, as that thread is the one parked. A batch call
     * joining the queue while a background call holding the batch turn runs is no move of the background turn's until
     * its next yield point. A background turn never parks holding the batch turn with a batch call waiting: a batch
     * call joining the queue finds it parked and moves it to HANDED_OVER at once, and its own yield points go there
     * rather than to PARKED; so the end of a park in PARKED or PARKED_AT_START never finds a batch call waiting. A
     * nested turn (a batch or background call in a call on the same thread) has no state of its own: its yield points
     * are its outer turn's, from the same model's thread, and its close is none.
     * {@link Turn#yieldPoint}, the engine's upcall, says an {@code IllegalStateException} at ERROR rather than throw it
     * into the engine; but by the above, none comes.
     *
     * <p>A yield point from a <i>foreign</i> thread, any but its model's, is no move in any state, and counts nothing:
     * it is no step of the call, as the rule on {@link Turn#yieldPoint} says. The first of a turn's is said at WARN,
     * with both threads' names; later ones say nothing. In RUNNING or WINDING_DOWN it returns at once. In PARKED or
     * HANDED_OVER it waits for that park to end without joining it (a park handed over is the same park): its own stop
     * or interrupt ends only its own wait, and the park goes on until the model's thread ends it (higher work done,
     * maxPark, the batch turn taken back, or that thread's own stop or interrupt), or a close.
     */
    enum State {
        NEW, QUEUED, PARKED_AT_START, RUNNING, PARKED,
        /** A background turn parked, at its start or at a yield point, that handed the batch turn to a batch call. */
        HANDED_OVER,
        /**
         * A background turn stopped or interrupted while handed over: its call winds down without the batch turn, its
         * engine asked to cancel ({@link ModelThread#checkpoint}).
         */
        WINDING_DOWN,
        CLOSED;

        /** Whether a turn here is parked: at its start or at a yield point, holding the batch turn or handed over. */
        boolean parked() { return this == PARKED_AT_START || this == PARKED || this == HANDED_OVER; }
    }

    /** A batch turn's moves, from each state ({@link State}): it never hands the batch turn over. */
    static final Map<State, Set<State>> MOVES = Map.of(
            State.NEW, EnumSet.of(State.QUEUED, State.PARKED_AT_START, State.RUNNING, State.CLOSED),
            State.QUEUED, EnumSet.of(State.PARKED_AT_START, State.RUNNING, State.CLOSED),
            State.PARKED_AT_START, EnumSet.of(State.RUNNING, State.CLOSED),
            State.RUNNING, EnumSet.of(State.RUNNING, State.PARKED, State.CLOSED),
            State.PARKED, EnumSet.of(State.RUNNING, State.CLOSED),
            State.HANDED_OVER, EnumSet.noneOf(State.class),
            State.WINDING_DOWN, EnumSet.noneOf(State.class),
            State.CLOSED, EnumSet.noneOf(State.class));

    /** A background turn's moves: a batch turn's, and those that hand the batch turn to batch work and back. */
    static final Map<State, Set<State>> BACKGROUND_MOVES = Map.of(
            State.NEW, EnumSet.of(State.QUEUED, State.PARKED_AT_START, State.RUNNING, State.CLOSED),
            State.QUEUED, EnumSet.of(State.PARKED_AT_START, State.RUNNING, State.CLOSED),
            State.PARKED_AT_START, EnumSet.of(State.RUNNING, State.HANDED_OVER, State.CLOSED),
            State.RUNNING, EnumSet.of(State.RUNNING, State.PARKED, State.HANDED_OVER, State.CLOSED),
            State.PARKED, EnumSet.of(State.RUNNING, State.HANDED_OVER, State.CLOSED),
            State.HANDED_OVER, EnumSet.of(State.RUNNING, State.WINDING_DOWN, State.CLOSED),
            State.WINDING_DOWN, EnumSet.of(State.WINDING_DOWN, State.CLOSED),
            State.CLOSED, EnumSet.noneOf(State.class));

    /** A live or interactive turn's moves: it never waits. */
    static final Map<State, Set<State>> HIGHER_MOVES = Map.of(
            State.NEW, EnumSet.of(State.RUNNING, State.CLOSED),
            State.QUEUED, EnumSet.noneOf(State.class),
            State.PARKED_AT_START, EnumSet.noneOf(State.class),
            State.RUNNING, EnumSet.of(State.CLOSED),
            State.PARKED, EnumSet.noneOf(State.class),
            State.HANDED_OVER, EnumSet.noneOf(State.class),
            State.WINDING_DOWN, EnumSet.noneOf(State.class),
            State.CLOSED, EnumSet.noneOf(State.class));

    /**
     * The moves a turn of this class makes: a batch or background turn's wait, and a background one's also hand the
     * batch turn over; a live or interactive one's never wait.
     */
    static Map<State, Set<State>> moves(Priority priority) {
        return switch (priority) {
            case BACKGROUND -> BACKGROUND_MOVES;
            case BATCH -> MOVES;
            case LIVE, INTERACTIVE -> HIGHER_MOVES;
        };
    }

    /**
     * One call's turn. Its {@link #close} and {@link #wake} may be called from any thread. Its yield points come from
     * its model's thread only: the call's work often runs on its model's own thread ({@link ModelThread#bindTurn}), not
     * on the one that entered the gate, so the turn takes the thread of its first yield point as its model's (see
     * {@link #yieldPoint}).
     */
    public final class Turn implements AutoCloseable {
        private final Priority priority;
        private final String what;
        private final Turn outer;    // a nested turn's: the turn it shares
        private Turn previous;       // the turn its thread held when it entered, held again once it closes
        // the rest guarded by the gate, and changed only in moved, but for warnedForeign
        private State state = State.NEW;
        private long since;          // when it joined the queue, or when its park began (nanoTime)
        private long park;           // its parks begun so far: a foreign thread waits only for the one it found to end
        private Thread modelThread;  // the thread of its first yield point, the only one whose yield points count
        private boolean warnedForeign;   // whether a foreign thread's yield point was said, as it is once per turn
        private Priority parkedFor;  // the highest class its park was for: live, interactive, or batch (background's)
        private long yieldPoints, ownYields, waited, ownLongestNanos, ownMaxParkSteps;
        private Job job;             // taken on the move to CLOSED, if it held the batch turn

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

        /** Where it is in its life; a nested turn's is its outer turn's. */
        State state() {
            if (outer != null) return outer.state();
            synchronized (GpuGate.this) { return state; }
        }

        /** The time this call waited for the GPU so far: for its batch turn, and parked. */
        public Duration waited() {
            synchronized (GpuGate.this) { return Duration.ofNanos(outer != null ? 0 : waited); }
        }

        /** This call's yields so far; a nested call's are its outer call's, as its yield points are. */
        public Job job() {
            if (outer != null) return outer.job();
            synchronized (GpuGate.this) { return job != null ? job : jobNow(); }
        }

        /** {@link #job}, of a turn that isn't nested. Caller holds the gate. */
        private Job jobNow() {
            return new Job(what, yieldPoints, ownYields, Duration.ofNanos(waited), Duration.ofNanos(ownLongestNanos),
                    ownMaxParkSteps);
        }

        /**
         * Moves this turn to {@code to}, as {@link State} lists, counting and building the lines the move makes into
         * {@code said}, for the caller to say once the gate's lock is let go. The only place a turn's state, its figures
         * and the gate's change. Caller holds the gate.
         *
         * @param maxParkStep for the end of a park: it ends because the call had been parked for maxPark
         * @throws IllegalStateException for a move {@code State} doesn't list, before anything changes: a bug in the gate
         */
        private void moved(State to, boolean maxParkStep, long now, List<Line> said) {
            State from = state;
            if (!moves(priority).get(from).contains(to))
                throw new IllegalStateException("GPU " + device + ": " + what + " can't move from " + from + " to " + to);
            state = to;
            if (from.parked() && !to.parked()) parkEnded(maxParkStep, now, said);   // handed over, the park goes on
            if (!waits(priority)) {
                switch (to) {
                    case RUNNING -> {
                        if (priority == Priority.LIVE) {
                            live++;
                            liveTurns++;
                            if (batch != null && batch.state.parked()) batch.parkedFor = Priority.LIVE;
                            if (handedOver != null) handedOver.parkedFor = Priority.LIVE;
                        } else {
                            interactive++;
                            interactiveTurns++;
                            // a park for batch work only (a background call's, handed over) is now for interactive too
                            if (handedOver != null && handedOver.parkedFor == Priority.BATCH)
                                handedOver.parkedFor = Priority.INTERACTIVE;
                        }
                    }
                    case CLOSED -> {
                        if (from == State.RUNNING) {
                            if (priority == Priority.LIVE) live--;
                            else interactive--;
                            higherDoneAt = now;
                        }
                        GpuGate.this.notifyAll();
                    }
                    default -> {}
                }
                return;
            }
            switch (to) {
                case QUEUED -> {
                    batchQueue.add(queuedAt(), this);
                    since = now;
                }
                case PARKED_AT_START, RUNNING -> {
                    if (from == State.NEW || from == State.QUEUED) {   // took the batch turn
                        if (from == State.QUEUED) {
                            batchQueue.remove(this);
                            waited += now - since;
                        }
                        batch = this;
                        if (priority == Priority.BACKGROUND) backgroundTurns++;
                        else batchTurns++;
                    }
                    if (from == State.HANDED_OVER) {   // took it back: the same call, so no new turn
                        handedOver = null;
                        batch = this;
                    }
                    if (from == State.RUNNING) stepped();   // a yield point: RUNNING → RUNNING
                    if (to == State.PARKED_AT_START) parkStarted(now);
                }
                case PARKED -> yielded(now);   // a yield point: from RUNNING, the only way here
                case HANDED_OVER -> {   // a yield point with a batch call waiting, or one joining the queue mid-park
                    if (from == State.RUNNING) yielded(now);
                    batch = null;
                    handedOver = this;
                    GpuGate.this.notifyAll();   // the batch call waiting
                }
                case WINDING_DOWN -> {
                    if (from == State.WINDING_DOWN) stepped();   // a yield point: it never parks
                    else handedOver = null;   // stopped: a background call waiting may take the batch turn now
                    GpuGate.this.notifyAll();
                }
                case CLOSED -> {
                    if (from == State.QUEUED) batchQueue.remove(this);   // gave up waiting for it: no job ran
                    else if (from != State.NEW) {
                        if (batch == this) batch = null;   // handed over or winding down, it holds none
                        if (handedOver == this) handedOver = null;
                        job = lastJob = jobNow();
                        said.add(new Line(job.yields() > 0 ? System.Logger.Level.INFO : System.Logger.Level.DEBUG,
                                "GPU " + device + ": " + job.summary()));
                    }
                    GpuGate.this.notifyAll();
                }
                case NEW -> {}   // no move comes here
            }
        }

        /**
         * Where it joins the batch queue: a batch call after the batch calls waiting, before the background ones; a
         * background call at the end. Caller holds the gate, in {@link #moved}.
         */
        private int queuedAt() {
            if (priority == Priority.BACKGROUND) return batchQueue.size();
            int at = 0;
            while (at < batchQueue.size() && batchQueue.get(at).priority != Priority.BACKGROUND) at++;
            return at;
        }

        /**
         * Counts a yield point of its model's thread, the first naming that thread: the one {@link #yieldPoint} runs on.
         * Caller holds the gate, in {@link #moved}.
         */
        private void stepped() {
            yieldPoints++;
            if (modelThread == null) modelThread = Thread.currentThread();
        }

        /** Counts a yield point it parks at. Caller holds the gate, in {@link #moved}. */
        private void yielded(long now) {
            stepped();
            parkStarted(now);
            ownYields++;
            yields++;
        }

        /**
         * Counts a park's start, and what it is for: live work running, else interactive work (running, or its linger),
         * else a batch call waiting, a background call's only. Caller holds the gate, in {@link #moved}.
         */
        private void parkStarted(long now) {
            parks++;
            since = now;
            park++;
            parkedFor = live > 0 ? Priority.LIVE : higherPending(now) ? Priority.INTERACTIVE : Priority.BATCH;
        }

        /**
         * Counts a park's end, at the turn's close too, and builds its line: a long park at INFO, as a slow render's
         * reason; each shorter yield at DEBUG, as they come per step. Caller holds the gate, in {@link #moved}.
         */
        private void parkEnded(boolean maxParkStep, long now, List<Line> said) {
            long took = now - since;
            parkedNanos += took;
            longestParkNanos = Math.max(longestParkNanos, took);
            ownLongestNanos = Math.max(ownLongestNanos, took);
            waited += took;
            if (maxParkStep) {
                maxParkSteps++;
                ownMaxParkSteps++;
            }
            boolean atYield = yieldPoints > 0;   // a park at its start comes before its first step
            String work = parkedFor.name().toLowerCase(java.util.Locale.ROOT);
            if (took >= LOGGED_NANOS)
                said.add(new Line(System.Logger.Level.INFO, "GPU " + device + ": " + what + " parked " + seconds(took)
                        + " s" + (atYield ? " at step " + yieldPoints : "") + " for " + work + " work"));
            else if (atYield)
                said.add(new Line(System.Logger.Level.DEBUG, "GPU " + device + ": " + what + " yielded at step "
                        + yieldPoints + " for " + work + " work, waited " + took / 1_000_000 + " ms"));
            GpuGate.this.notifyAll();   // a foreign thread waiting for the park to end
        }

        /**
         * A yield point: the engine is between two GPU graphs, with nothing of its own in flight. A batch or background
         * call parks here while live or interactive work runs, and a background one while a batch call waits too,
         * handing it the batch turn (see the class doc); it returns once it may go on, or at once once {@code stop}
         * says so; anything else returns at once. Never throws: it is called from engines' upcalls. A batch or
         * background call's yield points, and the ones it parked at, are counted in {@link #job}.
         *
         * <p><b>Only from its model's thread.</b> A turn's yield points are its engine's steps, and its engine runs on
         * one thread: the one {@link ModelThread#checkpoint} calls this on, the model's own thread for an async call or
         * the caller's for a blocking one, never both in one call. That is the thread of the turn's first yield point,
         * which the turn takes as its model's. Not the thread that entered the gate: an async call enters on its caller's
         * thread and steps on the model's. So one thread at most is parked in a turn, and its stop or interrupt is the
         * park's. A yield point from any other thread counts nothing and never parks: it waits for a park under way to
         * end, its own stop or interrupt ending only its own wait, and the first of the turn's is logged at WARN, with
         * both threads' names, so a caller breaking the rule shows up.
         */
        public void yieldPoint(BooleanSupplier stop) {
            if (outer != null) {
                outer.yieldPoint(stop);
                return;
            }
            if (!waits(priority)) return;
            List<Line> said = new ArrayList<>(2);
            long foreignPark = -1;   // the park a foreign thread found, which it waits for once its line is said
            try {
                synchronized (GpuGate.this) {
                    Thread me = Thread.currentThread();
                    if (modelThread != null && modelThread != me) {
                        foreign(me, said);
                        if (state.parked()) foreignPark = park;
                    } else switch (state) {
                        case RUNNING -> {
                            long now = System.nanoTime();
                            // a background call gives way to a batch call waiting, as to live or interactive work
                            moved(priority == Priority.BACKGROUND && batchWaiting() ? State.HANDED_OVER
                                    : higherPending(now) ? State.PARKED : State.RUNNING, false, now, said);
                            if (state.parked()) waitOutPark(stop, said);
                        }
                        // stopped while handed over: counted, and on at once, as it holds no turn to park in
                        case WINDING_DOWN -> moved(State.WINDING_DOWN, false, System.nanoTime(), said);
                        // not given out yet, closed (from another thread, as its engine winds down), or parked, which
                        // only its model's thread is, and that one is waiting there: no step of its
                        case NEW, QUEUED, PARKED_AT_START, PARKED, HANDED_OVER, CLOSED -> {}
                    }
                }
            } catch (IllegalStateException e) {   // a bug in the gate: said, not thrown into the engine
                said.add(new Line(System.Logger.Level.ERROR, e.getMessage()));
            } finally {
                say(said);
            }
            if (foreignPark >= 0) {   // after its line is said, so a thread breaking the rule shows up while it waits
                synchronized (GpuGate.this) { waitForPark(foreignPark, stop); }
            }
        }

        /**
         * A foreign thread's yield point: the first of the turn's is said at WARN, with both threads' names, and none
         * counted. No move, so not in {@link #moved}. Caller holds the gate.
         */
        private void foreign(Thread me, List<Line> said) {
            if (warnedForeign) return;
            warnedForeign = true;
            said.add(new Line(System.Logger.Level.WARNING, "GPU " + device + ": " + what + ": a yield point from thread "
                    + me.getName() + ", not its model's thread " + modelThread.getName()
                    + "; it waits for a park to end but doesn't count"));
        }

        /**
         * A foreign thread's wait for the park it found, {@code mine}, to end, without joining it: it moves nothing, and
         * its stop (its check throwing too) or interrupt (the interrupt kept) ends only its own wait. Over once the
         * model's thread ends that park, or the turn is closed. Caller holds the gate.
         */
        private void waitForPark(long mine, BooleanSupplier stop) {
            while (state.parked() && park == mine && !safely(stop) && waitNanos(POLL_NANOS)) {
                // woken by the park's end, a stop's wake, or the poll
            }
        }

        /**
         * Enter's wait: for the device's batch turn, in arrival order, and then parked while higher work runs; false if
         * stopped (its check throwing too) or interrupted (the interrupt kept) while waiting for the batch turn, still
         * in the queue for {@link #close} to take it out, or interrupted while parked, or closed from another
         * thread, or stopped while handed over (WINDING_DOWN, for {@code close} to close).
         */
        private boolean start(BooleanSupplier stop) {
            List<Line> said = new ArrayList<>(2);
            try {
                synchronized (GpuGate.this) {
                    long now = System.nanoTime();
                    moved(!mayTake() || !batchQueue.isEmpty() ? State.QUEUED
                            : higherPending(now) ? State.PARKED_AT_START : State.RUNNING, false, now, said);
                    // a background call parked holding the batch turn gives it to a batch call waiting, at once
                    if (state == State.QUEUED && priority == Priority.BATCH && batch != null
                            && batch.priority == Priority.BACKGROUND && batch.state.parked())
                        batch.moved(State.HANDED_OVER, false, now, said);
                    while (state == State.QUEUED) {
                        if (mayTake() && batchQueue.getFirst() == this) {
                            now = System.nanoTime();
                            moved(higherPending(now) ? State.PARKED_AT_START : State.RUNNING, false, now, said);
                        } else if (safely(stop) || !waitNanos(POLL_NANOS)) return false;
                    }
                    // a turn given back from another thread while it waited gives up rather than run without the turn,
                    // and one stopped while handed over has no turn to run in
                    return (state != State.PARKED_AT_START || waitOutPark(stop, said)) && state == State.RUNNING;
                }
            } finally {
                say(said);
            }
        }

        /**
         * Whether it may take the batch turn, were it first in the queue: the turn free, and for a background call,
         * no background call that handed it over waiting to take it back, which goes first. Caller holds the gate.
         */
        private boolean mayTake() {
            return batch == null && (priority == Priority.BATCH || handedOver == null);
        }

        /**
         * Waits out the park the turn is in, on the one thread parked in it (enter's, at its start, or its model's), and
         * ends it when it is over: moved to RUNNING once higher work is done, or maxPark passed (a batch call's only),
         * or, handed over, once it may take the batch turn back; and for a stop or an interrupt, to RUNNING, or,
         * handed over, to WINDING_DOWN. The turn may be handed over while it waits (a batch call joining the queue),
         * the park going on. Closed from another thread meanwhile, it waits as a park holding the turn does, and moves
         * nothing. False if interrupted (the interrupt kept). Caller holds the gate.
         */
        private boolean waitOutPark(BooleanSupplier stop, List<Line> said) {
            long start = since;
            // background work has no bound: it yields for as long as higher work keeps coming (see the class doc)
            long bound = priority == Priority.BACKGROUND ? 0 : maxParkNanos;
            while (true) {
                boolean ours = state != State.CLOSED;
                if (safely(stop)) {
                    if (ours) moved(cutShort(), false, System.nanoTime(), said);
                    return true;
                }
                long now = System.nanoTime();
                boolean over = state == State.HANDED_OVER
                        // nothing above it waits: no batch call holds the turn or waits for it, no higher work pending
                        ? batch == null && !batchWaiting() && !higherPending(now)
                        : !higherPending(now) || bound > 0 && now - start >= bound && live == 0;   // or maxed
                if (over) {
                    if (ours) moved(State.RUNNING, higherPending(now), now, said);
                    return true;
                }
                long wait = live > 0 || interactive > 0 ? POLL_NANOS : higherDoneAt + lingerNanos - now;
                if (wait <= 0) wait = POLL_NANOS;   // handed over, waiting for batch work: its close wakes it
                if (bound > 0) wait = Math.min(wait, Math.max(1, start + bound - now));
                if (!waitNanos(Math.min(wait, POLL_NANOS))) {
                    if (state != State.CLOSED) moved(cutShort(), false, System.nanoTime(), said);
                    return false;
                }
            }
        }

        /**
         * Where a park cut short by a stop or an interrupt goes: on, to RUNNING; or handed over, holding no batch turn,
         * to WINDING_DOWN. Caller holds the gate.
         */
        private State cutShort() { return state == State.HANDED_OVER ? State.WINDING_DOWN : State.RUNNING; }

        /** Wakes this turn if it is parked, to look again at whether it was asked to stop: a cancel calls it. */
        public void wake() {
            synchronized (GpuGate.this) { GpuGate.this.notifyAll(); }
        }

        /** Gives the turn back, or its place in the batch queue. Idempotent; a nested turn's close does nothing. */
        @Override public void close() {
            if (outer != null) return;
            List<Line> said = new ArrayList<>(2);
            try {
                synchronized (GpuGate.this) {
                    if (state != State.CLOSED) moved(State.CLOSED, false, System.nanoTime(), said);
                }
                if (held.get() == this) {
                    if (previous != null) held.set(previous);
                    else held.remove();
                }
            } finally {
                say(said);   // outside the gate: a slow log handler mustn't hold up live calls entering it
            }
        }

        @Override public String toString() { return "Turn[" + device + ", " + priority + ", " + what + "]"; }
    }

    /** A stop check that throws counts as a stop: a yield point never throws. */
    private static boolean safely(BooleanSupplier stop) {
        try { return stop.getAsBoolean(); } catch (RuntimeException e) { return true; }
    }
}
