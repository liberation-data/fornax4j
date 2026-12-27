package org.fornax4j.internal;

import org.fornax4j.api.Priority;
import org.fornax4j.gpu.GpuGate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * What one request's engine calls did at the GPU's gate, added up: the class they ran at, how many times they parked
 * and for how long, the starved steps they ran, and how long they held the GPU. Made by the host that logs the request
 * (Fornax4j Server: one for each request, and one for each call it records on its own, such as a video's clip) and
 * bound on the thread its work runs on ({@link #call}); each engine call made there adds its
 * turn's figures once its turn is closed ({@code InProcessProvider}), so a request whose calls fan out (tool rounds, a
 * chat then speech) has them all. Null where nothing is bound: a call in-process, which counts nothing.
 *
 * <p>As with {@link CallScope}, work handed to another thread takes the tally with it only if it is wrapped
 * ({@link #wrap}): an async engine call is, as it is made. Work that outlives its request (a video job, a live
 * transcription's reads) isn't, and counts towards no request. Its figures may be added from any thread.
 *
 * <p>It keeps when the request's first engine call started its work ({@link #started}: its model leased and its turn of
 * the gate given, after its waits for them and its load, which it adds up) and when the first of them gave its first
 * output ({@link #firstOutput}: a chat's first piece): what a server's chat line tells a client that went away by,
 * whether its call was waiting, reading its prompt or generating. The engine's own times of a prompt's read and a
 * reply's generation come with its reply, not here (fornax-llama's {@code timings}).
 *
 * <p>Internal plumbing for Fornax4j's own modules, public only because they are other modules; not an API for
 * applications, and it may change in any release.
 */
public final class CallTally {
    private static final ThreadLocal<CallTally> CURRENT = new ThreadLocal<>();

    private Priority priority;   // the rest guarded by this
    private long calls, parks, parkedNanos, starvedSteps;
    private long queuedNanos, loadedNanos, heldNanos;
    private long startedAt = -1, firstOutputAt = -1;   // System.nanoTime, -1 for not yet
    private int running;   // its engine calls handed to another thread and not yet ended (#1143)
    private final List<CompletableFuture<Void>> idle = new ArrayList<>(1);   // waiting for running to reach 0

    /** The tally bound on this thread; null for none. */
    public static CallTally current() { return CURRENT.get(); }

    /**
     * {@code work} with {@code tally} bound on this thread (null for none), and what was bound before bound again after.
     * A checked exception passes through as it is, as through {@link Priority#where}: a server's route throws
     * {@code IOException}.
     */
    public static <T, X extends Throwable> T call(CallTally tally, Priority.Op<T, X> work) throws X {
        Objects.requireNonNull(work, "work");
        CallTally before = CURRENT.get();
        CURRENT.set(tally);
        try { return work.call(); }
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

    /**
     * Tells it an engine call starts its work now, after waiting {@code queued} for its model (in use, or for room) and
     * its turn of the GPU, and {@code loaded} loading it: the waits and loads add up, the first start is kept.
     */
    public synchronized void started(Duration queued, Duration loaded) {
        if (startedAt < 0) startedAt = System.nanoTime();
        queuedNanos += queued.toNanos();
        loadedNanos += loaded.toNanos();
    }

    /**
     * Adds {@code held}, the time one engine call held its turn of the GPU: from its work's start, once its turn was
     * given, to its end, less the time it was parked between. Added once per turn, by the call that took it: a call on
     * the CPU, or one made inside another's work (which shares that one's turn), adds none of its own.
     */
    public synchronized void held(Duration held) {
        heldNanos += Math.max(0, held.toNanos());
    }

    /**
     * Tells it an engine call is handed to another thread to run ({@code callAsync}), and is under way until its
     * {@link #ended}: its request may end first (its client gone), and its record waits for it ({@link #whenIdle}).
     */
    public synchronized void handedOff() { running++; }

    /** An engine call {@link #handedOff} has ended, its figures added: the last of them completes {@link #whenIdle}. */
    public void ended() {
        List<CompletableFuture<Void>> done;
        synchronized (this) {
            if (running == 0 || --running > 0) return;
            done = List.copyOf(idle);
            idle.clear();
        }
        done.forEach(f -> f.complete(null));
    }

    /**
     * Completes once none of its engine calls handed to another thread is under way ({@link #handedOff}), their figures
     * added; at once if none is. What a record waits on, so that a call its client left is counted in full.
     */
    public synchronized CompletableFuture<Void> whenIdle() {
        if (running == 0) return CompletableFuture.completedFuture(null);
        var f = new CompletableFuture<Void>();
        idle.add(f);
        return f;
    }

    /** Tells it an engine call gave its first output now: the first is kept. */
    public synchronized void firstOutput() {
        if (firstOutputAt < 0) firstOutputAt = System.nanoTime();
    }

    /** When the first engine call started its work ({@link System#nanoTime}), or -1 before one did. */
    public synchronized long startedAt() { return startedAt; }

    /** When the first output came ({@link System#nanoTime}), or -1 before one did. */
    public synchronized long firstOutputAt() { return firstOutputAt; }

    /** Its calls' waits for their models and their turns of the GPU, in all. */
    public synchronized Duration queued() { return Duration.ofNanos(queuedNanos); }

    /** The time its calls held the GPU, in all ({@link #held(Duration)}); zero for none on the GPU. */
    public synchronized Duration held() { return Duration.ofNanos(heldNanos); }

    /** Its calls' model loads, in all. */
    public synchronized Duration loaded() { return Duration.ofNanos(loadedNanos); }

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
