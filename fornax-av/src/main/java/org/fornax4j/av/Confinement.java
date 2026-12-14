package org.fornax4j.av;

/**
 * How fornax-av's worker process confines itself before it reads its first input, on top of what every Fornax worker
 * has (a trimmed environment, no core files, a heartbeat, a restart after a crash). Immutable; start from
 * {@link #DEFAULT}.
 *
 * <ul>
 *   <li><b>Linux:</b> Landlock, applied to every thread of the worker at once: it reads only its JDK, its class path
 *   and the ffmpeg libraries; it writes only its own shared-memory folder; it binds and connects no TCP or UDP socket,
 *   reaches no abstract Unix socket or other process's signals outside it, and runs nothing new. It needs Landlock ABI 4 (Linux 6.7) and a kernel
 *   that confines every thread of a process at once ({@code LANDLOCK_RESTRICT_SELF_TSYNC}). Where there is less,
 *   {@link #whenUnconfined()} decides: {@link Unconfined#REFUSE} (the default) refuses to decode, {@link Unconfined#WARN}
 *   logs a warning and decodes with what there is. RLIMIT_AS and RLIMIT_DATA are set at what the worker uses once
 *   started plus {@link #nativeMemory()}.</li>
 *   <li><b>macOS:</b> no sandbox: macOS's (sandbox_init, or the App Sandbox) can't be entered by a JVM that wasn't
 *   started with its entitlements, and macOS doesn't enforce RLIMIT_AS or RLIMIT_DATA. The worker is a separate process
 *   with a small heap and ffmpeg's allocation cap.</li>
 *   <li><b>Windows:</b> a job object the worker puts itself in: no child processes, at most the JVM's committed
 *   memory then plus {@link #nativeMemory()}, no reach into other processes' windows or the clipboard. Not low integrity:
 *   that would stop it writing the shared-memory files it answers through.</li>
 * </ul>
 * Everywhere: ffmpeg's largest single allocation is {@link #maxAllocation()}, and the worker's heap is small
 * ({@code -Xmx256m}, unless the worker options give an {@code -Xmx} of their own).
 *
 */
public final class Confinement {
    /** What to do where Landlock can't confine the worker. */
    public enum Unconfined {
        /** Refuse to decode: opening the worker fails, saying why. */
        REFUSE,
        /** Log a warning, once per worker, and decode with what the kernel offers: Landlock on the decoding threads alone, or none. */
        WARN
    }

    /** Refuse where Landlock can't confine; 1 GiB of native memory; 256 MiB at most in one allocation. */
    public static final Confinement DEFAULT = new Confinement(Unconfined.REFUSE, 1L << 30, 256L << 20, false);

    private final Unconfined whenUnconfined;
    private final long nativeMemory, maxAllocation;
    private final boolean pretendNoLandlock;   // for fornax-av's tests: act as though the kernel had no Landlock

    private Confinement(Unconfined whenUnconfined, long nativeMemory, long maxAllocation, boolean pretendNoLandlock) {
        this.whenUnconfined = java.util.Objects.requireNonNull(whenUnconfined);
        if (nativeMemory < 64L << 20) throw new IllegalArgumentException("nativeMemory must be at least 64 MiB");
        if (maxAllocation < 1L << 20) throw new IllegalArgumentException("maxAllocation must be at least 1 MiB");
        this.nativeMemory = nativeMemory;
        this.maxAllocation = maxAllocation;
        this.pretendNoLandlock = pretendNoLandlock;
    }

    /** What to do on Linux when Landlock can't confine the worker as above. */
    public Unconfined whenUnconfined() { return whenUnconfined; }

    /**
     * The memory the worker may take beyond what it uses once started, in bytes: its address space and data on Linux,
     * its committed memory on Windows.
     */
    public long nativeMemory() { return nativeMemory; }

    /** ffmpeg's largest single allocation, in bytes ({@code av_max_alloc}). */
    public long maxAllocation() { return maxAllocation; }

    boolean pretendNoLandlock() { return pretendNoLandlock; }

    public Confinement withWhenUnconfined(Unconfined u) { return new Confinement(u, nativeMemory, maxAllocation, pretendNoLandlock); }
    public Confinement withNativeMemory(long bytes) { return new Confinement(whenUnconfined, bytes, maxAllocation, pretendNoLandlock); }
    public Confinement withMaxAllocation(long bytes) { return new Confinement(whenUnconfined, nativeMemory, bytes, pretendNoLandlock); }

    /** For tests: as though the kernel had no Landlock. */
    Confinement pretendingNoLandlock() { return new Confinement(whenUnconfined, nativeMemory, maxAllocation, true); }

    byte[] encode() {
        return new org.fornax4j.Wire.Out().integer(1).integer(whenUnconfined.ordinal()).longValue(nativeMemory).longValue(maxAllocation)
                .bool(pretendNoLandlock).toBytes();
    }

    static Confinement decode(byte[] b) {
        var in = new org.fornax4j.Wire.In(b);
        if (in.integer() != 1) throw new IllegalArgumentException("not a fornax-av worker configuration");
        return new Confinement(Unconfined.values()[in.integer()], in.longValue(), in.longValue(), in.bool());
    }

    @Override public String toString() {
        return "Confinement[whenUnconfined=" + whenUnconfined + ", nativeMemory=" + nativeMemory + ", maxAllocation=" + maxAllocation + "]";
    }
}
