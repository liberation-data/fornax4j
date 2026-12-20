package org.fornax4j.internal;

import org.fornax4j.api.Priority;
import org.fornax4j.gpu.GpuGate;

import java.time.Duration;
import java.util.Objects;

/**
 * What one request's engine calls did at the GPU's gate, added up: the class they ran at, how many times they parked
 * and for how long, and the starved steps they ran. Made by the host that logs the request (Fornax4j Server, one for
 * each request) and bound on its thread while the request runs ({@link #call}); each engine call made there adds its
 * turn's figures once its turn is closed ({@code InProcessProvider}), so a request whose calls fan out (tool rounds, a
 * chat then speech) has them all. Null where nothing is bound: a call in-process, which counts nothing.
 *
 * <p>As with {@link CallScope}, work handed to another thread takes the tally with it only if it is wrapped
 * ({@link #wrap}): an async engine call is, as it is made. Work that outlives its request (a video job, a live
 * transcription's reads) isn't, and counts towards no request. Its figures may be added from any thread.
 *
 * <p>Internal plumbing for Fornax4j's own modules, public only because they are other modules; not an API for
 * applications, and it may change in any release.
 */
public final class CallTally {
    /** Work that may throw what its caller throws: a server's route, which throws {@code IOException}. */
    @FunctionalInterface
    public interface Work<T, X extends Throwable> {
        T get() throws X;
    }

    private static final ThreadLocal<CallTally> CURRENT = new ThreadLocal<>();

    private Priority priority;   // the rest guarded by this
    private long calls, parks, parkedNanos, starvedSteps;

    /** The tally bound on this thread; null for none. */
    public static CallTally current() { return CURRENT.get(); }

    /** {@code work} with {@code tally} bound on this thread (null for none), and what was bound before bound again after. */
    public static <T, X extends Throwable> T call(CallTally tally, Work<T, X> work) throws X {
        Objects.requireNonNull(work, "work");
        CallTally before = CURRENT.get();
        CURRENT.set(tally);
        try { return work.get(); }
        finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    /** {@code work} with the tally bound here now bound on whichever thread runs it. */
    public static Runnable wrap(Runnable work) {
        Objects.requireNonNull(work, "work");
        CallTally tally = current();
        return () -> call(tally, () -> {
            work.run();
            return null;
        });
    }

    /**
     * Adds one engine call: the class it ran at, and its turn's figures, or none for a call that took no turn (a model
     * on the CPU, or one given up before its turn) or shares another's (one made inside another call's work, whose
     * turn adds them once).
     */
    public synchronized void add(Priority priority, GpuGate.Job job) {
        Objects.requireNonNull(priority, "priority");
        calls++;
        this.priority = this.priority == null ? priority : Priority.lower(this.priority, priority);
        if (job == null) return;
        parks += job.parks();
        parkedNanos += job.parked().toNanos();
        starvedSteps += job.starvedSteps();
    }

    /** The engine calls added. */
    public synchronized long calls() { return calls; }

    /** The lowest class its calls ran at, the one that may have parked; null before the first is added. */
    public synchronized Priority priority() { return priority; }

    /** Its calls' parks at the gate, at their start and at their steps. */
    public synchronized long parks() { return parks; }

    /** The time its calls spent parked, in all. */
    public synchronized Duration parked() { return Duration.ofNanos(parkedNanos); }

    /** The steps its calls ran because they were starved (see {@link GpuGate}'s starvation bound). */
    public synchronized long starvedSteps() { return starvedSteps; }

    @Override public synchronized String toString() {
        return "CallTally{" + calls + " calls, " + priority + ", " + parks + " parks, " + parked() + ", "
                + starvedSteps + " starved}";
    }
}
