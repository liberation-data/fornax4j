package org.fornax4j.av;

/**
 * How fornax-av's worker process is confined, on top of what every Fornax worker has (a trimmed environment, no core
 * files, a heartbeat, a restart after a crash). Immutable; start from {@link #DEFAULT}.
 *
 * <p>fornax-av decodes only on Linux for now. On macOS and Windows its worker isn't confined yet, so it refuses to
 * decode there, whatever this says (a later release confines it there too).
 *
 * <p>On Linux the worker's JVM is started through {@code fornax-av-sandbox}, a small program beside ffmpeg's libraries
 * that connects to the application's process (the worker's channel, passed to the JVM as its standard input), confines
 * itself with Landlock and a seccomp system-call filter, and then runs the JVM in its own place, so every thread of the
 * worker is confined from its first instruction: it reads only its JDK, its class path, the ffmpeg libraries and the
 * system libraries they link; it writes only its own shared-memory folder (private to it, nothing run from it, deleted
 * after it); it runs no program (and has a guard against starting one); it can't open network or local sockets (it
 * uses the channel it was given), or signal other processes. Denied calls fail with EPERM. That needs Landlock ABI 4
 * (Linux 6.7), on x86_64 or aarch64. Later ABIs add Landlock's own rules to the filter's, where the kernel has them:
 * from ABI 6 no abstract Unix socket and no signal outside it, from ABI 9 no Unix socket by path, and from ABI 10 no
 * UDP. Where there is less than ABI 4,
 * {@link #whenUnconfined()} decides: {@link Unconfined#REFUSE} (the default) refuses to decode, {@link Unconfined#WARN}
 * logs a warning and decodes in a worker without Landlock. A kernel with ABI 4 but no seccomp filters (one built without
 * CONFIG_SECCOMP_FILTER) is refused either way: the launcher won't run the worker, and its line saying why is the
 * refusal (an IllegalStateException). RLIMIT_AS and RLIMIT_DATA are set at what the worker uses
 * once started plus {@link #nativeMemory()}; ffmpeg's largest single allocation is {@link #maxAllocation()}; the worker's
 * heap is small ({@code -Xmx256m}, unless the worker options give an {@code -Xmx} of their own), and what it holds for
 * its streams (input not yet read, PCM not yet pulled), across all of them, is at most {@link #streamBudget()}.
 */
public final class Confinement {
    /** What to do where Landlock can't confine the worker. */
    public enum Unconfined {
        /** Refuse to decode: opening the worker fails, saying why. */
        REFUSE,
        /** Log a warning, once per decoder, and decode in a worker that Landlock doesn't confine. */
        WARN
    }

    /**
     * Refuse where Landlock can't confine; 1 GiB of native memory; 256 MiB at most in one allocation; a stream budget
     * of an eighth of the worker's heap.
     */
    public static final Confinement DEFAULT = new Confinement(Unconfined.REFUSE, 1L << 30, 256L << 20, 0, false);

    private final Unconfined whenUnconfined;
    private final long nativeMemory, maxAllocation;
    private final long streamBudget;      // 0: an eighth of the worker's heap
    private final boolean pretendNoLandlock;   // for fornax-av's tests: act as though the kernel had no Landlock

    private Confinement(Unconfined whenUnconfined, long nativeMemory, long maxAllocation, long streamBudget, boolean pretendNoLandlock) {
        this.whenUnconfined = java.util.Objects.requireNonNull(whenUnconfined);
        if (nativeMemory < 64L << 20) throw new IllegalArgumentException("nativeMemory must be at least 64 MiB");
        if (maxAllocation < 1L << 20) throw new IllegalArgumentException("maxAllocation must be at least 1 MiB");
        if (streamBudget < 0) throw new IllegalArgumentException("streamBudget must be at least 1 byte, or 0 for an eighth of the worker's heap");
        this.nativeMemory = nativeMemory;
        this.maxAllocation = maxAllocation;
        this.streamBudget = streamBudget;
        this.pretendNoLandlock = pretendNoLandlock;
    }

    /** What to do on Linux when Landlock can't confine the worker as above (on macOS and Windows it refuses regardless). */
    public Unconfined whenUnconfined() { return whenUnconfined; }

    /**
     * The memory the worker may take beyond what it uses once started, in bytes: its address space and data.
     */
    public long nativeMemory() { return nativeMemory; }

    /** ffmpeg's largest single allocation, in bytes ({@code av_max_alloc}). */
    public long maxAllocation() { return maxAllocation; }

    /**
     * The most bytes the worker holds for its streams, across all of them: chunks fed to a {@link PushDecoder} that its
     * decoder hasn't read yet (a chunk counts until it has been read whole), and PCM decoded that hasn't been pulled.
     * Unread input alone may take half of it. While it is full a stream's decoding pauses until a pull makes room, and a
     * feed that doesn't fit is refused ({@link AvException.Reason#BACKLOGGED}), the stream living on. 0, the default, is
     * an eighth of the worker's heap: its {@code -Xmx} ({@link AudioDecoder#streamBudget()} gives the bytes).
     */
    public long streamBudget() { return streamBudget; }

    boolean pretendNoLandlock() { return pretendNoLandlock; }

    public Confinement withWhenUnconfined(Unconfined u) { return new Confinement(u, nativeMemory, maxAllocation, streamBudget, pretendNoLandlock); }
    public Confinement withNativeMemory(long bytes) { return new Confinement(whenUnconfined, bytes, maxAllocation, streamBudget, pretendNoLandlock); }
    public Confinement withMaxAllocation(long bytes) { return new Confinement(whenUnconfined, nativeMemory, bytes, streamBudget, pretendNoLandlock); }
    /** See {@link #streamBudget()}: at least 1 byte, or 0 for an eighth of the worker's heap. */
    public Confinement withStreamBudget(long bytes) { return new Confinement(whenUnconfined, nativeMemory, maxAllocation, bytes, pretendNoLandlock); }

    /** For tests: as though the kernel had no Landlock. */
    Confinement pretendingNoLandlock() { return new Confinement(whenUnconfined, nativeMemory, maxAllocation, streamBudget, true); }

    byte[] encode() {
        return new org.fornax4j.Wire.Out().integer(1).integer(whenUnconfined.ordinal()).longValue(nativeMemory).longValue(maxAllocation)
                .bool(pretendNoLandlock).toBytes();
    }

    static Confinement decode(byte[] b) {
        var in = new org.fornax4j.Wire.In(b);
        if (in.integer() != 1) throw new IllegalArgumentException("not a fornax-av worker configuration");
        // the stream budget goes to the worker as bytes, worked out from its heap (AudioDecoder#streamBudget)
        return new Confinement(Unconfined.values()[in.integer()], in.longValue(), in.longValue(), 0, in.bool());
    }

    @Override public String toString() {
        return "Confinement[whenUnconfined=" + whenUnconfined + ", nativeMemory=" + nativeMemory + ", maxAllocation=" + maxAllocation
                + ", streamBudget=" + (streamBudget == 0 ? "an eighth of the heap" : streamBudget) + "]";
    }
}
