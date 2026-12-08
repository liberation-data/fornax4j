package org.liberationdata.fornax.internal;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.function.Supplier;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;

/**
 * How far a model's load has got, as its engine reports it: a float the engine's native code writes while it loads,
 * and anyone may read. {@code ModelPool} makes one for each load and runs the loader with it {@linkplain #current
 * current} on the loading thread; an engine whose library reports load progress hands {@link #fraction} to it before
 * its create call. One that doesn't leaves it unknown.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class LoadProgress implements AutoCloseable {
    private static final ThreadLocal<LoadProgress> CURRENT = new ThreadLocal<>();
    /** What the float holds until an engine writes to it. */
    private static final float UNKNOWN = -1f;

    private final Arena arena = Arena.ofShared();
    private final MemorySegment fraction = arena.allocate(JAVA_FLOAT);
    /** Under this object's lock, as {@link #value} and {@link #close} each run. */
    private boolean closed;

    public LoadProgress() { fraction.set(JAVA_FLOAT, 0, UNKNOWN); }

    /** The load running on this thread under {@link #during}, if any. */
    public static java.util.Optional<LoadProgress> current() { return java.util.Optional.ofNullable(CURRENT.get()); }

    /** Runs {@code loader} on this thread with {@code p} {@linkplain #current current}. */
    public static <T> T during(LoadProgress p, Supplier<T> loader) {
        LoadProgress before = CURRENT.get();
        CURRENT.set(p);
        try { return loader.get(); } finally { if (before == null) CURRENT.remove(); else CURRENT.set(before); }
    }

    /** The float an engine writes the fraction loaded to, from 0 to 1. Valid until this is closed. */
    public MemorySegment fraction() { return fraction; }

    /**
     * The fraction loaded, from 0 to 1, or NaN when the engine hasn't said (or doesn't), or after close. Never as
     * {@link #close} runs: the JVM interrupts a thread it finds reading a shared arena's memory as the arena closes, and
     * a reader (a server's request thread, listing or loading a model beside this load as it ends) left interrupted
     * would lose its connection at its reply's first write.
     */
    public synchronized double value() {
        if (closed) return Double.NaN;
        float f = fraction.get(JAVA_FLOAT, 0);
        return f < 0 || Float.isNaN(f) ? Double.NaN : Math.min(1.0, f);
    }

    /** Frees the float. Only once the load that wrote it has returned; after any {@link #value} under way. */
    @Override public synchronized void close() {
        closed = true;
        arena.close();
    }
}
