package org.fornax4j.api;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Where the work done for one caller is counted, for a host that serves several and says which used what (a Fornax4j
 * Server's {@code GET /v1/apps}, by API key): the GPU time each of its calls held, and the models its calls loaded. Set
 * on a thread around some work ({@link #where}), as {@link Priority#where} sets a class, and carried as the class is: an
 * async call takes the meter on the thread that makes it, for the thread it then runs on. In-process, Fornax4j's
 * providers tell it (fornax-core's {@code InProcessProvider} and {@code ModelPool}).
 *
 * <p>Its methods are called on the thread that did the work, often while a model is held, so they should return
 * quickly; what one throws is dropped ({@link #gpuHeld}, {@link #modelLoaded}), costing that count, never the call.
 */
public interface UsageMeter {
    /**
     * A call held the GPU this long: wall time from asking for its turn of the GPU gate to giving it back, less the time
     * it waited for the turn and was parked for other work. Not the device's own busy time, which no engine reports: a
     * call that holds its turn while its engine waits on something else counts that too. A call on the CPU tells
     * nothing.
     */
    default void gpu(Duration held) {}

    /**
     * A call loaded a model, or pinned one that wasn't loaded: the model pool's key for it ({@code CHAT:qwen3-4b}), and
     * the bytes of the budget it takes. Told once the load has succeeded; a model loaded already tells nothing.
     */
    default void loaded(String model, long bytes) {}

    /**
     * Runs {@code op} on this thread with its calls counted by {@code meter}, and the meter there was before set again
     * after, however it ends. A null meter runs it with none. Unlike a class, a meter inside another replaces it: work
     * is counted once, by the innermost.
     */
    static <T, X extends Throwable> T where(UsageMeter meter, Priority.Op<T, X> op) throws X {
        Objects.requireNonNull(op, "op");
        UsageMeter before = Meters.CURRENT.get();
        if (meter == null) Meters.CURRENT.remove();
        else Meters.CURRENT.set(meter);
        try {
            return op.call();
        } finally {
            if (before == null) Meters.CURRENT.remove();
            else Meters.CURRENT.set(before);
        }
    }

    /** {@link #where(UsageMeter, Priority.Op)} for work that returns nothing. */
    static void where(UsageMeter meter, Runnable op) {
        Objects.requireNonNull(op, "op");
        where(meter, () -> {
            op.run();
            return null;
        });
    }

    /** The meter set on this thread by {@link #where}, if any: for an async call to take as it is made. */
    static Optional<UsageMeter> current() { return Optional.ofNullable(Meters.CURRENT.get()); }

    /** Tells this thread's meter, if any, that a call held the GPU for {@code held} ({@link #gpu}). */
    static void gpuHeld(Duration held) {
        UsageMeter m = Meters.CURRENT.get();
        if (m == null) return;
        try { m.gpu(held); }
        catch (RuntimeException e) { /* a meter's failure costs its count, never the call */ }
    }

    /** Tells this thread's meter, if any, that a call loaded {@code model} ({@link #loaded}). */
    static void modelLoaded(String model, long bytes) {
        UsageMeter m = Meters.CURRENT.get();
        if (m == null) return;
        try { m.loaded(model, bytes); }
        catch (RuntimeException e) { /* as gpuHeld */ }
    }
}
