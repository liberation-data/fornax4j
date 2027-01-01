package org.fornax4j.internal;

import java.util.function.Supplier;

/**
 * Where a CPU-light model's load runs (#1436), for the modules that load one: on a machine with no GPU, on the CPU,
 * saying so ({@link #NO_GPU}), as {@code NativeLibrary.requireGpuFor} decides; its library's first load let in for it
 * ({@link #light}).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class CpuPlacement {
    /** What a CPU-light model's load says, after the model's name, when it runs on the CPU for want of a GPU. */
    public static final String NO_GPU = "running on the CPU: no GPU found";

    private static final ThreadLocal<Boolean> LIGHT = new ThreadLocal<>();

    private CpuPlacement() {}

    /**
     * Runs {@code bind} on this thread as a CPU-light model's load: a GPU build's library it loads, finding no GPU, is
     * let in rather than refused, for the load to say where it runs ({@code NativeLibrary.requireGpuFor}).
     */
    public static <T> T light(Supplier<T> bind) {
        Boolean before = LIGHT.get();
        LIGHT.set(true);
        try { return bind.get(); } finally { if (before == null) LIGHT.remove(); else LIGHT.set(before); }
    }

    /** Whether this thread is binding for a CPU-light model's load ({@link #light}). */
    public static boolean light() { return LIGHT.get() != null; }
}
