package org.fornax4j;

import org.fornax4j.gpu.GpuGate;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * One loaded model of a single-model engine: a native library that follows {@code native/fornax_engine.h}'s contract
 * (ACE-Step, YuE2, Demucs). It binds the engine's {@code open}, {@code info}, {@code run}, {@code cancel}, {@code free}
 * and {@code close} by its prefix, so an engine's Java class is its typed API over {@link #run} and nothing more.
 *
 * <p>Calls run one at a time, on the model's own platform thread ({@link ModelThread}): {@link #run} from any thread,
 * {@link #runAsync} for virtual threads. {@link #cancel} stops the run in progress; {@link #close} cancels it, waits,
 * then frees the model.
 *
 * <p>A run on the GPU yields to more urgent GPU work at each of its engine's step boundaries ({@link GpuGate}): the
 * engine calls its progress callback there, between graphs and on the run's thread, with a unit done or with a tick
 * (fornax_engine.h), and each call is the run's {@link Call#checkpoint()}.
 */
public final class SingleModelEngine implements FailableModel, GpuWork {
    /** fornax_engine.h's FORNAX_ENGINE_CANCELLED, FORNAX_ENGINE_INVALID and FORNAX_ENGINE_DEAD. */
    static final int CANCELLED = 1000, INVALID = 1001, DEAD = 1002;

    /**
     * A run's progress: done of total units of the engine's own (steps, segments), on the thread that runs it (the
     * caller's for {@link #run}, the model's own for {@link #runAsync}). An engine's ticks (fornax_engine.h's done of -1,
     * a step that isn't one of those units) never reach it.
     */
    public interface Progress {
        void update(int done, int total);
    }

    /**
     * What a run returned: the engine's response JSON (null when it gave none) and its audio as planes, one float array
     * a channel, at sampleRate (no planes when it gave none).
     */
    public record Output(String json, float[][] planes, int sampleRate) {
        public Output {
            planes = planes == null ? new float[0][] : planes;
        }

        /** Planes first and first + 1 as stereo audio; a mono plane goes to both sides. */
        public Audio audio(int first) {
            if (first < 0 || first >= planes.length) throw new IndexOutOfBoundsException("no plane " + first + " of " + planes.length);
            float[] l = planes[first];
            return new Audio(l, first + 1 < planes.length ? planes[first + 1] : l.clone(), sampleRate);
        }

        /** The first two planes as stereo audio: {@link #audio(int) audio(0)}. */
        public Audio audio() { return audio(0); }
    }

    // fornax_engine_input and fornax_engine_output
    static final StructLayout INPUT = MemoryLayout.structLayout(ADDRESS.withName("samples"), JAVA_LONG.withName("frames"),
            JAVA_INT.withName("channels"), JAVA_INT.withName("sample_rate"));
    static final StructLayout OUTPUT = MemoryLayout.structLayout(ADDRESS.withName("json"), ADDRESS.withName("samples"),
            JAVA_LONG.withName("frames"), JAVA_INT.withName("channels"), JAVA_INT.withName("sample_rate"));
    private static final FunctionDescriptor PROGRESS_CB = FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT, ADDRESS);
    private static final MethodHandle ON_PROGRESS;
    static {
        try {
            ON_PROGRESS = MethodHandles.lookup().findStatic(SingleModelEngine.class, "onProgress",
                    MethodType.methodType(void.class, Sink.class, int.class, int.class, MemorySegment.class));
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }

    /** An engine library's functions, bound once per library and prefix. */
    private record Bindings(NativeLibrary library, String prefix, MethodHandle lastError, MethodHandle open,
                            MethodHandle info, MethodHandle run, MethodHandle cancel, MethodHandle free, MethodHandle close) {
        static Bindings of(String library, String prefix) {
            NativeLibrary lib = NativeLibrary.load(library);
            return new Bindings(lib, prefix,
                    lib.function(prefix + "_last_error", FunctionDescriptor.of(ADDRESS)),
                    lib.function(prefix + "_open", FunctionDescriptor.of(ADDRESS, ADDRESS)),
                    lib.function(prefix + "_info", FunctionDescriptor.of(ADDRESS, ADDRESS)),
                    lib.function(prefix + "_run", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)),
                    lib.function(prefix + "_cancel", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT)),
                    lib.function(prefix + "_free", FunctionDescriptor.ofVoid(ADDRESS)),
                    lib.function(prefix + "_close", FunctionDescriptor.of(JAVA_INT, ADDRESS)));
        }

        String error() {
            try { return NativeLibrary.string((MemorySegment) lastError.invokeExact()); } catch (Throwable t) { return t.toString(); }
        }
    }

    private static final Map<String, Bindings> BOUND = new ConcurrentHashMap<>();

    private final Bindings fn;
    private final MemorySegment handle;
    private final ModelThread thread;
    private final String info;
    /** The engine's return code for a prompt longer than its language model's context, or 0 for none ({@link #open}). */
    private final int contextFull;
    /** What its run said when a computation in it failed part-way (DEAD), or its close when that kept its memory. */
    private volatile String failure;
    private volatile boolean kept;

    private SingleModelEngine(Bindings fn, MemorySegment handle, String threadName, int contextFull) {
        this.fn = fn;
        this.handle = handle;
        this.contextFull = contextFull;
        String i;
        try { i = NativeLibrary.string((MemorySegment) fn.info().invokeExact(handle)); } catch (Throwable t) { throw new RuntimeException(t); }
        this.info = i == null ? "{}" : i;
        this.thread = new ModelThread(threadName, () -> {
            if (invoke(fn.close(), handle) != DEAD) return;
            // its free failed part-way (a lost device): what is left is kept until the process ends, and the handle, which
            // frees nothing more, has failed as a run's would have
            if (failure == null) failure = fn.error();
            kept = true;
        }, () -> cancel(fn, handle, 1), () -> cancel(fn, handle, 0));
    }

    /**
     * Binds every function of the contract in library, by prefix, without loading a model: an {@link UnsatisfiedLinkError}
     * names the first one missing (or the library, when it isn't there). Engines' bindings tests use it.
     */
    public static void bind(String library, String prefix) {
        BOUND.computeIfAbsent(library + "#" + prefix, k -> Bindings.of(library, prefix));
    }

    /**
     * Loads a model: library is the native library's name ({@code "fornax_acestep"}), prefix its functions'
     * ({@code "fornax_acestep"}), configJson the engine's config (its model paths and options, as its header documents).
     * threadName names the model's thread. Throws an {@link IllegalStateException} with the engine's error when the
     * model doesn't load, and an {@link UnsatisfiedLinkError} when the library isn't there.
     */
    public static SingleModelEngine open(String library, String prefix, String configJson, String threadName) {
        return open(library, prefix, configJson, threadName, 0);
    }

    /**
     * {@link #open(String, String, String, String)} for an engine with a language model that refuses a prompt longer
     * than its context with its own return code, contextFull (fornax_acestep.cpp's and fornax_yue2.cpp's 6, for
     * {@code lm_context_full}): a run that returns it throws a {@link ContextFullException}, the request's fault, rather
     * than an {@link IllegalStateException}.
     */
    public static SingleModelEngine open(String library, String prefix, String configJson, String threadName, int contextFull) {
        Objects.requireNonNull(configJson, "configJson");
        Bindings fn = BOUND.computeIfAbsent(library + "#" + prefix, k -> Bindings.of(library, prefix));
        MemorySegment h;
        try (Arena a = Arena.ofConfined()) {
            h = (MemorySegment) fn.open().invokeExact(NativeLibrary.cString(a, configJson));
        } catch (RuntimeException e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        if (h.equals(MemorySegment.NULL)) throw new IllegalStateException(prefix + "_open: " + fn.error());
        return new SingleModelEngine(fn, h, threadName, contextFull);
    }

    /** The engine's description of the loaded model, as JSON: at least its output's sample_rate and channels. */
    public String info() { return info; }

    /** Runs a request with no input audio and no progress. */
    public Output run(String requestJson) { return run(requestJson, null, null); }

    /**
     * Runs a request on the calling thread (pinning a virtual thread's carrier meanwhile: see {@link #runAsync}).
     * input (may be null) is audio for the engine to work on; progress (may be null) hears the engine's progress, and
     * if it throws, the run is cancelled and that exception rethrown here. Throws a {@link CancellationException} after
     * {@link #cancel}, an {@link IllegalArgumentException} for a request or input the engine refused (a
     * {@link ContextFullException} for a prompt longer than its language model's context, where it was opened with that
     * code), and an {@link IllegalStateException} for another failure, each with the engine's error.
     */
    public Output run(String requestJson, Audio input, Progress progress) {
        return thread.run(c -> runOn(c, requestJson, input, progress));
    }

    /** {@link #run(String, Audio, Progress)}, on the model's own thread. Cancelling the future stops the run. */
    public CompletableFuture<Output> runAsync(String requestJson, Audio input, Progress progress) {
        return runAsync(requestJson, input, progress, Function.identity());
    }

    /**
     * {@link #runAsync(String, Audio, Progress)}, with the output turned into the engine class's own result there too,
     * so the future returned is the run's: cancelling it stops the run, which a {@code thenApply} stage's wouldn't.
     */
    public <T> CompletableFuture<T> runAsync(String requestJson, Audio input, Progress progress, Function<Output, T> result) {
        Objects.requireNonNull(result, "result");
        return thread.submit(c -> result.apply(runOn(c, requestJson, input, progress)));
    }

    /** Whether a computation in this model failed part-way, so that every run throws {@link ModelFailedException}. */
    @Override public boolean failed() { return failure != null; }

    @Override public String failure() { return failure; }

    /** Whether its close kept its memory (FORNAX_ENGINE_DEAD from close): a close that freed it, failed or not, didn't. */
    @Override public boolean keepsMemory() { return kept; }

    /**
     * False for a CPU build of its library ({@link NativeLibrary#gpuBuild}): its runs then take no turn of the GPU's gate
     * ({@link GpuGate}). An engine's model that a caller put on the CPU says so itself, as {@code DemucsModel} does.
     */
    @Override public boolean onGpu() { return fn.library().gpuBuild(); }

    /**
     * Binds the turn of the call now using this model to its thread, where the run's checkpoints park: the engine calls
     * back on the thread that runs it, the caller's for {@link #run} and the model's own for {@link #runAsync}, so the
     * turn is the model's, not a thread's ({@link ModelThread#bindTurn}).
     */
    @Override public void bindTurn(GpuGate.Turn turn) { thread.bindTurn(turn); }

    /** Stops the run in progress, from any thread. A run that hasn't started isn't affected: cancel its future instead. */
    public void cancel() { thread.cancel(); }

    /**
     * Frees the model. Idempotent, and safe while a run is in flight on another thread: it cancels that run, fails
     * queued async runs with a CancellationException, waits for the run to return, then frees.
     */
    @Override public void close() { thread.close(); }

    private Output runOn(Call call, String requestJson, Audio input, Progress progress) {
        Objects.requireNonNull(requestJson, "requestJson");
        if (input != null) {
            Audio.requireSound(input.left());
            Audio.requireSound(input.right());
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment in = MemorySegment.NULL;
            if (input != null) {
                int n = input.left().length;
                MemorySegment pcm = a.allocate(JAVA_FLOAT, 2L * n);
                MemorySegment.copy(input.left(), 0, pcm, JAVA_FLOAT, 0, n);
                MemorySegment.copy(input.right(), 0, pcm, JAVA_FLOAT, (long) n * Float.BYTES, n);
                in = a.allocate(INPUT);
                in.set(ADDRESS, 0, pcm);
                in.set(JAVA_LONG, 8, n);
                in.set(JAVA_INT, 16, 2);
                in.set(JAVA_INT, 20, input.sampleRate());
            }
            MemorySegment cb = progressStub(onGpu(), call, progress, a);
            MemorySegment out = a.allocate(OUTPUT);
            int rc = (int) fn.run().invokeExact(handle, NativeLibrary.cString(a, requestJson), in, out, cb, MemorySegment.NULL);
            // before a listener's exception, which mustn't hide that the model can't be used any more; nothing was output
            if (rc == DEAD) {
                String error = fn.error();
                failure = error;
                throw failure(fn.prefix(), rc, error);
            }
            // a progress listener that failed late (after the engine's last cancel check) leaves a finished result
            // behind: read it, so it's freed, before rethrowing
            Output result = rc == 0 ? read(out) : null;
            call.rethrow();
            if (rc == CANCELLED) throw new CancellationException(fn.prefix() + " run cancelled");
            if (rc == INVALID) throw new IllegalArgumentException(fn.error());
            if (rc != 0) throw failure(fn.prefix(), rc, fn.error(), contextFull);
            return result;
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /**
     * The exception for a run that failed with return code rc and the engine's error. {@link #DEAD}: a computation in the
     * model failed part-way, in this run or an earlier one, and the model must be loaded again (native/fornax_failed.h).
     */
    static IllegalStateException failure(String prefix, int rc, String error) {
        if (rc == DEAD) return new ModelFailedException("the model failed (rc=" + rc + "): " + error);
        return new IllegalStateException(prefix + "_run failed (rc=" + rc + "): " + error);
    }

    /**
     * {@link #failure(String, int, String)}, but a {@link ContextFullException} with the engine's error for
     * {@code contextFull}, the engine's code for a prompt longer than its language model's context (0: it has none).
     */
    static RuntimeException failure(String prefix, int rc, String error, int contextFull) {
        if (contextFull != 0 && rc == contextFull) return new ContextFullException(error);
        return failure(prefix, rc, error);
    }

    /** The output's JSON and planes, copied to the heap, and the engine's buffers freed. */
    private Output read(MemorySegment out) throws Throwable {
        MemorySegment json = out.get(ADDRESS, 0), samples = out.get(ADDRESS, 8);
        long frames = out.get(JAVA_LONG, 16);
        int channels = out.get(JAVA_INT, 24), rate = out.get(JAVA_INT, 28);
        try {
            float[][] planes = new float[samples.equals(MemorySegment.NULL) ? 0 : channels][];
            if (planes.length > 0) {
                MemorySegment s = samples.reinterpret(frames * channels * Float.BYTES);
                for (int c = 0; c < channels; c++) planes[c] = s.asSlice(c * frames * Float.BYTES, frames * Float.BYTES).toArray(JAVA_FLOAT);
            }
            return new Output(NativeLibrary.string(json), planes, rate);
        } finally {
            if (!json.equals(MemorySegment.NULL)) fn.free().invokeExact(json);
            if (!samples.equals(MemorySegment.NULL)) fn.free().invokeExact(samples);
        }
    }

    /** A run's progress listener (null for none) and the call it belongs to. */
    record Sink(Call call, Progress progress) {}

    /**
     * The progress callback a run passes its engine, in arena a, or NULL for none. Always one on the GPU, listener or
     * not: each of its calls is the run's yield point. On the CPU only for a listener: there is no turn to yield, and
     * an upcall at every LM token would cost for nothing.
     */
    static MemorySegment progressStub(boolean onGpu, Call call, Progress progress, Arena a) {
        if (!onGpu && progress == null) return MemorySegment.NULL;
        return NativeLibrary.linker().upcallStub(MethodHandles.insertArguments(ON_PROGRESS, 0, new Sink(call, progress)), PROGRESS_CB, a);
    }

    /**
     * The progress upcall, bound to its call's sink in that call's own stub (not a thread-local, which a call to
     * another engine from the listener, on the same thread, would replace and clear). The engine calls it at a step
     * boundary, between graphs, so the call's checkpoint comes first: a batch run parks there while more urgent work
     * has the GPU, and the listener hears of a unit done once the run goes on. A tick (done -1, a step that isn't a unit:
     * fornax_engine.h) is the checkpoint alone. Nothing may escape it: an exception thrown into the engine's frames kills
     * the JVM. So a listener's exception is recorded in the call, which cancels the run, and {@link #run} rethrows it.
     */
    static void onProgress(Sink sink, int done, int total, MemorySegment user) {
        Call call = sink.call();
        if (call.stopRequested()) return;
        try {
            call.checkpoint();
            // stopped while parked: the checkpoint has asked the engine to stop by now, so it stops at its poll, and the
            // listener hears nothing more of the run
            if (call.stopRequested()) return;
            if (done < 0 || sink.progress() == null) return;
            sink.progress().update(done, total);
        } catch (Throwable t) {
            call.fail(t);
        }
    }

    private static void cancel(Bindings fn, MemorySegment h, int on) {
        try { fn.cancel().invokeExact(h, on); } catch (Throwable t) { throw new RuntimeException(t); }
    }

    private static int invoke(MethodHandle close, MemorySegment h) {
        try { return (int) close.invokeExact(h); } catch (Throwable t) { throw new RuntimeException(t); }
    }
}
