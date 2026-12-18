package org.fornax4j.api.internal;

import org.fornax4j.api.UsageMeter;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link UsageMeter}'s thread's meter ({@link UsageMeter#where} sets it), and what Fornax4j's own provider and model
 * pool tell it: the GPU time a call held ({@link #gpuHeld}) and each model loaded ({@link #modelLoaded}). Each load is
 * numbered ({@link #loadNumbered}), metered or not, so a host that credits a model to the caller that loaded it can tell
 * that load from a later one of the same model by a caller with no meter ({@link #loads}).
 *
 * <p>Internal: it is public only so Fornax's own modules can tell a meter, and may change in any release.
 */
public final class Metering {
    private Metering() {}

    /** A class of its own, as an interface's fields are public: set and restored around the work, as a class is. */
    private static final ThreadLocal<UsageMeter> CURRENT = new ThreadLocal<>();

    /** Each model's loads so far in this process, by its pool key: one entry per model ever loaded. */
    private static final Map<String, Long> LOADS = new ConcurrentHashMap<>();

    /** The meter set on this thread, or null. */
    public static UsageMeter current() { return CURRENT.get(); }

    /** Sets this thread's meter, or takes it away (null): {@link UsageMeter#where}'s, which puts the one before back. */
    public static void set(UsageMeter meter) {
        if (meter == null) CURRENT.remove();
        else CURRENT.set(meter);
    }

    /** Tells this thread's meter, if any, that a call held the GPU for {@code held} ({@link UsageMeter#gpu}). */
    public static void gpuHeld(Duration held) {
        UsageMeter m = CURRENT.get();
        if (m == null) return;
        try { m.gpu(held); }
        catch (RuntimeException e) { /* a meter's failure costs its count, never the call */ }
    }

    /**
     * A load of {@code model} has succeeded, on this thread, and is numbered ({@link #loads}) whether or not a meter is
     * set: called before anything can see the model loaded (a pool, as it makes it its model), so that nothing sees it
     * loaded by an earlier load's number. {@link #modelLoaded} then tells the meter.
     *
     * @return its number
     */
    public static long loadNumbered(String model) { return LOADS.merge(model, 1L, Long::sum); }

    /**
     * Tells this thread's meter, if any, that a load of {@code model} has succeeded ({@link UsageMeter#loaded}), once it is
     * numbered ({@link #loadNumbered}): the meter may read the number it is.
     */
    public static void modelLoaded(String model, long bytes) {
        UsageMeter m = CURRENT.get();
        if (m == null) return;
        try { m.loaded(model, bytes); }
        catch (RuntimeException e) { /* as gpuHeld */ }
    }

    /**
     * How many loads of {@code model} have succeeded in this process so far, by any pool and any caller, metered or not
     * (0 for none): read by a meter as it is told of a load, the number of that load, and later, when it is still the
     * number, no load of that model has come since.
     */
    public static long loads(String model) { return LOADS.getOrDefault(model, 0L); }
}
