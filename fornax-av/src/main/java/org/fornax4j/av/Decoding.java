package org.fornax4j.av;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Consumer;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Wire;

/**
 * One input being decoded, in the worker, through the shim: its read, seek and interrupt callbacks, its limits, and
 * the time it has spent decoding. All its native calls run on the thread that made it (its arena is confined to it).
 */
final class Decoding implements AutoCloseable {
    /** The worker's half of a {@link Decode}: what it was asked, as numbers. */
    record Limits(int sampleRate, int channels, long maxDurationNanos, long maxInputBytes, long maxDecodedBytes, long timeLimitNanos,
                  String containers, String codecs) {
        static Limits read(Wire.In in) {
            Limits l = new Limits(in.integer(), in.integer(), in.longValue(), in.longValue(), in.longValue(), in.longValue(), in.string(), in.string());
            // the formats allowlist, held to the build's here too: whatever the caller sent, nothing beyond the build's list
            return new Limits(l.sampleRate, l.channels, l.maxDurationNanos, l.maxInputBytes, l.maxDecodedBytes, l.timeLimitNanos,
                    narrow(l.containers, Formats.build().containers()), narrow(l.codecs, Formats.build().codecs()));
        }

        private static String narrow(String asked, java.util.Set<String> build) {
            return String.join(",", java.util.Arrays.stream(asked.split(",")).map(String::trim).filter(build::contains).distinct().toList());
        }
    }

    /** Why a decode stopped short: the reason, and words that never quote the input. */
    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;
        final AvException.Reason reason;

        Failure(AvException.Reason reason, String message) {
            super(message, null, false, false);
            this.reason = reason;
        }
    }

    /** Where the bytes come from: all of them in memory, or chunks as a stream feeds them. */
    interface Source {
        /** Up to {@code size} bytes into buf: how many, 0 at the end, -1 when it can't. May block (a stream). */
        int read(MemorySegment buf, int size, Decoding d);

        /** Seeks as fornax_av_seek_fn: -1 when it can't. */
        default long seek(long offset, int whence) { return -1; }

        default boolean seekable() { return false; }
    }

    /** An input in memory: seekable. */
    static final class Bytes implements Source {
        private final byte[] data;
        private int at;

        Bytes(byte[] data) { this.data = data; }

        @Override public int read(MemorySegment buf, int size, Decoding d) {
            int n = Math.min(size, data.length - at);
            MemorySegment.copy(data, at, buf, java.lang.foreign.ValueLayout.JAVA_BYTE, 0, n);
            at += n;
            return n;
        }

        @Override public long seek(long offset, int whence) {
            if (whence == 0x10000) return data.length;   // AVSEEK_SIZE
            long to = switch (whence) { case 0 -> offset; case 1 -> at + offset; case 2 -> data.length + offset; default -> -1; };
            if (to < 0 || to > data.length) return -1;
            at = (int) to;
            return to;
        }

        @Override public boolean seekable() { return true; }
    }

    private final Shim shim;
    final Limits limits;
    private final Source source;
    private final Arena arena = Arena.ofConfined();
    private final MemorySegment pcmOut = arena.allocate(ADDRESS);
    private MemorySegment av = MemorySegment.NULL;
    private final long start = System.nanoTime();
    private volatile long waited;            // nanos spent waiting: for a stream's next chunk, or for room for output
    private volatile long waitingSince;      // 0 unless waiting now
    volatile boolean cancelled;
    private volatile boolean done;
    private long inputBytes;
    private Failure inputFailure;            // why the read callback failed, when it was this side's limit
    int outRate, outChannels;
    long frames;

    Decoding(Shim shim, Limits limits, Source source) {
        this.shim = shim;
        this.limits = limits;
        this.source = source;
    }

    /** The nanoseconds spent decoding: since it started, less the time it waited for input or for room for its output. */
    long busyNanos() {
        long w = waitingSince;
        return System.nanoTime() - start - waited - (w != 0 ? System.nanoTime() - w : 0);
    }

    boolean done() { return done; }

    /** Waiting now, for input or for room for its output: for tests, which wait until no stream's decoding is working. */
    boolean waitingNow() { return waitingSince != 0; }

    /** Marks a wait, which isn't decoding time: around a blocking read or a full output buffer. */
    void waiting(boolean on) {
        if (on) waitingSince = System.nanoTime();
        else {
            long w = waitingSince;
            if (w != 0) waited += System.nanoTime() - w;
            waitingSince = 0;
        }
    }

    private boolean overTime() { return busyNanos() > limits.timeLimitNanos; }

    // ---- the shim's callbacks: never throw (an exception out of an upcall ends the JVM) ----

    private int read(MemorySegment opaque, MemorySegment buf, int size) {
        try {
            int n = source.read(buf.reinterpret(size), size, this);
            if (n > 0) {
                inputBytes += n;
                if (inputBytes > limits.maxInputBytes) {
                    inputFailure = new Failure(AvException.Reason.TOO_LARGE, "the input is over its limit of " + limits.maxInputBytes + " bytes");
                    return -1;
                }
            }
            return n;
        } catch (Throwable t) {
            return -1;
        }
    }

    private long seek(MemorySegment opaque, long offset, int whence) {
        try { return source.seek(offset, whence); } catch (Throwable t) { return -1; }
    }

    private int interrupt(MemorySegment opaque) {
        return cancelled || overTime() ? 1 : 0;
    }

    /** Opens the input: what it is. */
    AudioInfo open() throws Failure {
        Linker linker = Linker.nativeLinker();
        try {
            var lookup = MethodHandles.lookup();
            MemorySegment read = linker.upcallStub(lookup.findVirtual(Decoding.class, "read",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class)).bindTo(this), Shim.READ, arena);
            MemorySegment seek = source.seekable() ? linker.upcallStub(lookup.findVirtual(Decoding.class, "seek",
                    MethodType.methodType(long.class, MemorySegment.class, long.class, int.class)).bindTo(this), Shim.SEEK, arena) : MemorySegment.NULL;
            MemorySegment interrupt = linker.upcallStub(lookup.findVirtual(Decoding.class, "interrupt",
                    MethodType.methodType(int.class, MemorySegment.class)).bindTo(this), Shim.INTERRUPT, arena);
            MemorySegment error = arena.allocate(JAVA_INT);
            av = (MemorySegment) shim.open.invokeExact(read, seek, interrupt, MemorySegment.NULL, arena.allocateFrom(limits.containers),
                    arena.allocateFrom(limits.codecs), error);
            if (av.equals(MemorySegment.NULL)) throw failure(error.get(JAVA_INT, 0), "");
            AudioInfo info = new AudioInfo(string((MemorySegment) shim.container.invokeExact(av)), string((MemorySegment) shim.codec.invokeExact(av)),
                    (int) shim.channels.invokeExact(av), (int) shim.sampleRate.invokeExact(av), (long) shim.durationUs.invokeExact(av));
            // compared in microseconds: a container may claim ages, and those in nanoseconds overflow a long
            if (info.durationMicros() >= 0 && info.durationMicros() > limits.maxDurationNanos / 1000L)
                throw new Failure(AvException.Reason.TOO_LONG, "its container says it lasts " + info.durationMicros() / 1000 + " ms, over the limit of "
                        + limits.maxDurationNanos / 1_000_000 + " ms");
            return info;
        } catch (Failure f) {
            throw f;
        } catch (Throwable t) {
            throw new IllegalStateException("fornax-av: the shim failed to open an input", t);
        }
    }

    /**
     * Decodes everything, handing each block of interleaved float frames to {@code blocks}, and stops at a limit.
     * @return the frames decoded
     */
    long run(Consumer<float[]> blocks) throws Failure {
        try {
            int r = (int) shim.output.invokeExact(av, limits.sampleRate, limits.channels);
            if (r != 0) throw failure(r, "setting the output");
            outRate = (int) shim.outputRate.invokeExact(av);
            outChannels = (int) shim.outputChannels.invokeExact(av);
            long maxFrames = Math.min(limits.maxDecodedBytes / (4L * outChannels), framesIn(limits.maxDurationNanos));
            while (true) {
                int n = (int) shim.next.invokeExact(av, pcmOut);
                if (n == 0) break;
                if (n < 0) throw failure(n, "decoding");
                if (frames + n > maxFrames) {
                    boolean tooLong = frames + n > framesIn(limits.maxDurationNanos);
                    throw tooLong ? new Failure(AvException.Reason.TOO_LONG, "it lasts longer than its limit of " + limits.maxDurationNanos / 1_000_000 + " ms")
                            : new Failure(AvException.Reason.TOO_LARGE, "its decoded audio is over the limit of " + limits.maxDecodedBytes + " bytes");
                }
                float[] block = pcmOut.get(ADDRESS, 0).reinterpret((long) n * outChannels * Float.BYTES).toArray(JAVA_FLOAT);
                for (float f : block)
                    if (!Float.isFinite(f)) throw new Failure(AvException.Reason.CORRUPT, "it decodes to samples that are no number (NaN or infinite)");
                frames += n;
                blocks.accept(block);
            }
            if (frames == 0) throw new Failure(AvException.Reason.CORRUPT, "no audio could be decoded from it");
            return frames;
        } catch (Failure f) {
            throw f;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("fornax-av: the shim failed while decoding", t);
        }
    }

    private long framesIn(long nanos) {
        return nanos / 1_000_000_000L * outRate + (nanos % 1_000_000_000L) * outRate / 1_000_000_000L;
    }

    /** The Failure for the shim's code: what the shim said, after what this side knows. */
    private Failure failure(int code, String where) {
        if (code == Shim.E_INPUT && inputFailure != null) return inputFailure;
        String why = shim.lastError();
        return switch (code) {
            case Shim.E_UNSUPPORTED -> new Failure(AvException.Reason.UNSUPPORTED_FORMAT, why);
            case Shim.E_INTERRUPTED -> new Failure(AvException.Reason.TIMED_OUT, cancelled ? "the decode was cancelled"
                    : "decoding took longer than its limit of " + limits.timeLimitNanos / 1_000_000 + " ms");
            case Shim.E_NOMEM -> new Failure(AvException.Reason.TOO_LARGE, why);
            case Shim.E_INPUT -> new Failure(AvException.Reason.CORRUPT, "the input could not be read" + (cancelled ? " (cancelled)" : ""));
            case Shim.E_ARGUMENT -> throw new IllegalStateException("fornax-av passed the shim a bad argument " + where + ": " + why);
            default -> new Failure(AvException.Reason.CORRUPT, why);
        };
    }

    private static String string(MemorySegment s) { return NativeLibrary.string(s.reinterpret(256)); }

    @Override public void close() {
        done = true;
        try {
            if (!av.equals(MemorySegment.NULL)) shim.close.invokeExact(av);
        } catch (Throwable ignored) {
            // nothing to do
        }
        av = MemorySegment.NULL;
        arena.close();
    }
}
