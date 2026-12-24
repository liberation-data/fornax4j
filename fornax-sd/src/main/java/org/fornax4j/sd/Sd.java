package org.fornax4j.sd;

import org.fornax4j.Call;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import static java.lang.foreign.ValueLayout.*;

/**
 * Hand-written Java FFM bindings for stable-diffusion.cpp's C API (include/stable-diffusion.h).
 * The API is option-key based (sd_opt_set_*), so no struct layouts are needed for basic use.
 */
public final class Sd {
    /**
     * The library's functions, bound on first use rather than as this class initialises: a library that can't be found
     * or loaded then fails that use, not the class, and the next use tries again ({@link Once}). Binding them also gives
     * stable-diffusion.cpp its log callback, before any other call.
     */
    static final class N {
        final NativeLibrary lib = NativeLibrary.load("stable-diffusion");

        // status/diagnostics
        final MethodHandle get_last_error = fn("sd_get_last_error", FunctionDescriptor.of(ADDRESS));
        // options
        final MethodHandle ctx_opt_create = fn("sd_ctx_opt_create", FunctionDescriptor.of(ADDRESS));
        final MethodHandle img_gen_opt_create = fn("sd_img_gen_opt_create", FunctionDescriptor.of(ADDRESS));
        final MethodHandle vid_gen_opt_create = fn("sd_vid_gen_opt_create", FunctionDescriptor.of(ADDRESS));
        final MethodHandle opt_free = fn("sd_opt_free", FunctionDescriptor.ofVoid(ADDRESS));
        final MethodHandle opt_set_bool = fn("sd_opt_set_bool", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_BOOLEAN));
        final MethodHandle opt_set_int = fn("sd_opt_set_int", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle opt_set_float = fn("sd_opt_set_float", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_DOUBLE));
        final MethodHandle opt_set_string = fn("sd_opt_set_string", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle opt_set_floats = fn("sd_opt_set_floats", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle opt_set_tensor = fn("sd_opt_set_tensor", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle opt_set_audios = fn("sd_opt_set_audios", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle opt_set_tensors = fn("sd_opt_set_tensors", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle opt_set_loras = fn("sd_opt_set_loras", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
        // image upscaling (ESRGAN and compatible)
        final MethodHandle upscaler_opt_create = fn("sd_upscaler_opt_create", FunctionDescriptor.of(ADDRESS));
        final MethodHandle upscale_opt_create = fn("sd_upscale_opt_create", FunctionDescriptor.of(ADDRESS));
        final MethodHandle upscaler_get_scale = fn("sd_upscaler_get_scale", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle upscaler_set_progress_callback =   // sd.cpp's own since its #2539
                fn("sd_upscaler_set_progress_callback", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle upscaler_cancel = fn("sd_upscaler_cancel", FunctionDescriptor.ofVoid(ADDRESS));   // patch 0028
        // context + generation
        final MethodHandle ctx_set_file_access_callback = fn("sd_ctx_set_file_access_callback", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle get_model_version_name = fn("sd_get_model_version_name", FunctionDescriptor.of(ADDRESS, ADDRESS));
        /** Thread-safe; only reaches a run that has started executing (an idle context ignores it). */
        final MethodHandle cancel_generation = fn("sd_cancel_generation", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
        // Fornax's shim, built into the library (fornax-sd/native/fornax_sd.h): the loads, runs and frees, each behind the
        // guard every engine has for a computation that fails part-way (native/fornax_failed.h). Each gives sd.cpp's status,
        // or FORNAX_SD_DEAD; why is shim_last_error's. A handle's sd_ctx_t or sd_upscaler_t is for the calls above.
        final MethodHandle shim_last_error = fn("fornax_sd_last_error", FunctionDescriptor.of(ADDRESS));
        final MethodHandle ctx_create = fn("fornax_sd_ctx_create", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        final MethodHandle ctx_of = fn("fornax_sd_ctx_get", FunctionDescriptor.of(ADDRESS, ADDRESS));
        final MethodHandle generate_image = fn("fornax_sd_generate_image", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle generate_video = fn("fornax_sd_generate_video", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle ctx_free = fn("fornax_sd_ctx_free", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle upscaler_create = fn("fornax_sd_upscaler_create", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        final MethodHandle upscaler_of = fn("fornax_sd_upscaler_get", FunctionDescriptor.of(ADDRESS, ADDRESS));
        final MethodHandle upscale = fn("fornax_sd_upscale", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle upscaler_free = fn("fornax_sd_upscaler_free", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        // results
        final MethodHandle result_get_image_count = fn("sd_result_get_image_count", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        final MethodHandle result_get_image = fn("sd_result_get_image", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle result_get_audio = fn("sd_result_get_audio", FunctionDescriptor.of(ADDRESS, ADDRESS));
        final MethodHandle result_get_fps = fn("sd_result_get_fps", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle result_free = fn("sd_result_free", FunctionDescriptor.ofVoid(ADDRESS));
        // tensors
        final MethodHandle tensor_create = fn("sd_tensor_create", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle tensor_free = fn("sd_tensor_free", FunctionDescriptor.ofVoid(ADDRESS));
        final MethodHandle tensor_rank = fn("sd_tensor_rank", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        final MethodHandle tensor_dim = fn("sd_tensor_dim", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_LONG));
        final MethodHandle tensor_byte_size = fn("sd_tensor_byte_size", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        final MethodHandle tensor_data = fn("sd_tensor_data", FunctionDescriptor.of(ADDRESS, ADDRESS));
        // callbacks
        final MethodHandle set_log_callback = fn("sd_set_log_callback", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_BOOLEAN));
        final MethodHandle ctx_set_progress_callback =
                fn("sd_ctx_set_progress_callback", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));

        private N() {
            try {
                // false: called on the thread that logs, not from sd.cpp's output thread, which a JVM exit would wait on
                set_log_callback.invokeExact(LOG_STUB, MemorySegment.NULL, false);
            } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        }

        private MethodHandle fn(String name, FunctionDescriptor fd) { return lib.function(name, fd); }
    }
    private static final Once<N> NATIVE = new Once<>(N::new);

    /** The library's functions, bound now if they weren't yet: a library that can't be loaded throws its error again each time. */
    static N n() { return NATIVE.get(); }

    /** Whether the engine computes on a GPU: false for a CPU build ({@link NativeLibrary#gpuBuild}). */
    static boolean onGpu() { return n().lib.gpuBuild(); }

    /** sd_generation_progress_t: { stage, detail, unit; int64_t completed, total; const void* stage_data; } */
    static final StructLayout GENERATION_PROGRESS = MemoryLayout.structLayout(ADDRESS.withName("stage"), ADDRESS.withName("detail"),
            ADDRESS.withName("unit"), JAVA_LONG.withName("completed"), JAVA_LONG.withName("total"), ADDRESS.withName("stage_data"));
    /** sd_sampling_progress_t's first fields: { int sample_pass; float step_seconds; ... } (the "sampling" stage's data). */
    static final StructLayout SAMPLING_PROGRESS = MemoryLayout.structLayout(JAVA_INT.withName("sample_pass"), JAVA_FLOAT.withName("step_seconds"));
    /**
     * sd_progress_options_t: { bool console_progress; sd_preview_options_t { const char* mode; int interval; bool denoised;
     * bool noisy; } preview; }, all zero here: no console progress and no previews (a NULL mode).
     */
    static final StructLayout PROGRESS_OPTIONS = MemoryLayout.structLayout(JAVA_BOOLEAN.withName("console_progress"),
            MemoryLayout.paddingLayout(7), ADDRESS.withName("mode"), JAVA_INT.withName("interval"), JAVA_BOOLEAN.withName("denoised"),
            JAVA_BOOLEAN.withName("noisy"), MemoryLayout.paddingLayout(2));

    /** sd_audio_t: { uint32_t sample_rate; const sd_tensor_t* data; } */
    static final StructLayout AUDIO = MemoryLayout.structLayout(JAVA_INT.withName("sample_rate"), MemoryLayout.paddingLayout(4), ADDRESS.withName("data"));

    public static final int SD_TENSOR_U8 = 1;
    public static final int SD_TENSOR_F32 = 4;
    /**
     * sd_status_t of a run that found its context busy: on a model's own thread, only one that a cancel's moment on the
     * context's lock kept from starting ({@link DiffusionModel#checkRun}).
     */
    static final int SD_STATUS_BUSY = 9;
    /**
     * The shim's status for a model a computation of which failed part-way, in this call or an earlier one (fornax_engine.h's
     * FORNAX_ENGINE_DEAD): {@link Breaker}.
     */
    static final int FORNAX_SD_DEAD = 1002;
    /** sd_status_t of a run stopped by sd_cancel_generation. */
    static final int SD_STATUS_CANCELLED = 10;
    /** sd_cancel_mode_t: stop the current generation as soon as possible. */
    static final int SD_CANCEL_ALL = 0;
    /** sd_log_level_t, the level a log sink gets: debug, verbose, info, warn, error, numbered from 0. */
    public static final int SD_LOG_DEBUG = 0, SD_LOG_VERBOSE = 1, SD_LOG_INFO = 2, SD_LOG_WARN = 3, SD_LOG_ERROR = 4;

    private Sd() {}

    static String lastError() { return text(n().get_last_error); }

    /** Why the thread's last shim call failed: the shim's own message, or sd.cpp's (fornax_sd_last_error). */
    static String shimError() { return text(n().shim_last_error); }

    private static String text(MethodHandle error) {
        try {
            MemorySegment s = (MemorySegment) error.invokeExact();
            return s.equals(MemorySegment.NULL) ? "(no error text)" : s.reinterpret(Long.MAX_VALUE).getString(0);
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    static void check(int status, String what) {
        if (status != 0) throw new SdException(what + " failed: status " + status + ": " + lastError());
    }

    /** {@link #check}, for a shim call's status, with the shim's message. */
    static void checkShim(int status, String what) {
        if (status != 0) throw new SdException(what + " failed: status " + status + ": " + shimError());
    }

    public static final class SdException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        SdException(String m) { super(m); }
    }

    // ---- callbacks (upcalls) ----
    /** Gets each line stable-diffusion.cpp logs, at its level: {@link #SD_LOG_DEBUG} to {@link #SD_LOG_ERROR}. */
    public interface LogSink { void log(int level, String text); }
    public interface ProgressSink { void progress(int step, int steps, float seconds); }

    private static LogSink logSink = EngineLog::print;
    private static ProgressSink progressSink = (s, n, t) -> {};

    /** The DiffusionModel or Upscaler call running on this thread, if any: where a sink's exception goes. */
    static final ThreadLocal<Call> CALL = new ThreadLocal<>();

    /**
     * The sink of the call running on this thread, if it has one of its own ({@link DiffusionModel#generate(
     * DiffusionModel.Request, ProgressSink)}, {@link DiffusionModel#generateVideo(DiffusionModel.VideoRequest,
     * ProgressSink)}): told each step after the process-wide sink, so two models
     * generating at once each tell their own caller.
     */
    static final ThreadLocal<ProgressSink> STEPS = new ThreadLocal<>();

    /*
     * The log and progress upcalls. Nothing may escape them: an exception thrown into stable-diffusion.cpp's frames
     * kills the JVM. During a generate call a sink's exception is recorded in the call and the run is cancelled;
     * generate rethrows it on return. Outside one (a log line while loading, say) there is no caller to give it to,
     * so it is printed.
     */

    static void onLog(int level, MemorySegment text, MemorySegment data) {
        try { logSink.log(level, text.reinterpret(Long.MAX_VALUE).getString(0)); } catch (Throwable t) { failed(t); }
    }

    /**
     * A context's progress event: a completed sampling step goes to the sink as (step, steps, its seconds). Every event
     * but a load's is also a yield point ({@link Call#checkpoint()}): sd.cpp sends them between graphs (a sampling
     * step's once its prediction is read back to the host, a tile's once the tile is, a stage's between stages), from
     * the generating thread, holding no ggml or backend lock, so a batch run may park here while live work has the GPU.
     * A load's comes from a monitor while the loader's threads still run, so it isn't.
     */
    static void onProgress(MemorySegment event, MemorySegment data) {
        try {
            MemorySegment e = event.reinterpret(GENERATION_PROGRESS.byteSize());
            MemorySegment stage = e.get(ADDRESS, GENERATION_PROGRESS.byteOffset(MemoryLayout.PathElement.groupElement("stage")));
            long completed = e.get(JAVA_LONG, GENERATION_PROGRESS.byteOffset(MemoryLayout.PathElement.groupElement("completed")));
            MemorySegment sampling = e.get(ADDRESS, GENERATION_PROGRESS.byteOffset(MemoryLayout.PathElement.groupElement("stage_data")));
            String stageName = stage.equals(MemorySegment.NULL) ? "" : stage.reinterpret(Long.MAX_VALUE).getString(0);
            if (completed > 0 && !sampling.equals(MemorySegment.NULL) && "sampling".equals(stageName)) {
                long total = e.get(JAVA_LONG, GENERATION_PROGRESS.byteOffset(MemoryLayout.PathElement.groupElement("total")));
                float seconds = sampling.reinterpret(SAMPLING_PROGRESS.byteSize())
                        .get(JAVA_FLOAT, SAMPLING_PROGRESS.byteOffset(MemoryLayout.PathElement.groupElement("step_seconds")));
                int step = (int) Math.min(completed, Integer.MAX_VALUE), steps = (int) Math.min(total, Integer.MAX_VALUE);
                progressSink.progress(step, steps, seconds);
                ProgressSink own = STEPS.get();
                if (own != null) own.progress(step, steps, seconds);
            }
            Call call = CALL.get();
            if (call != null && !"loading".equals(stageName)) call.checkpoint();
            // sd.cpp ignores a cancel that comes before its run begins executing, so a stopped call asks again here.
            if (call != null && call.stopRequested()) call.cancel();
        } catch (Throwable t) { failed(t); }
    }

    private static void failed(Throwable t) {
        try {
            Call call = CALL.get();
            if (call != null) call.fail(t);
            else { System.err.println("Fornax: a stable-diffusion.cpp log or progress sink threw outside a generation:"); t.printStackTrace(); }
        } catch (Throwable ignored) {}  // last resort: never unwind into native code
    }

    private static final MemorySegment LOG_STUB, PROGRESS_STUB, PROGRESS_OPTIONS_ZERO;
    static {
        try {
            var lookup = MethodHandles.lookup();
            LOG_STUB = NativeLibrary.linker().upcallStub(
                    lookup.findStatic(Sd.class, "onLog", MethodType.methodType(void.class, int.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(JAVA_INT, ADDRESS, ADDRESS), Arena.global());
            PROGRESS_STUB = NativeLibrary.linker().upcallStub(
                    lookup.findStatic(Sd.class, "onProgress", MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ADDRESS, ADDRESS), Arena.global());
            PROGRESS_OPTIONS_ZERO = Arena.global().allocate(PROGRESS_OPTIONS);   // zeroed
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }

    public static void setLogSink(LogSink s) { logSink = s; }
    public static void setProgressSink(ProgressSink s) { progressSink = s; }

    /** Sends a context's progress to the sink (progress is per context since stable-diffusion.cpp's #2531). */
    static void watchProgress(MemorySegment ctx) throws Throwable {
        check((int) n().ctx_set_progress_callback.invokeExact(ctx, PROGRESS_STUB, MemorySegment.NULL, PROGRESS_OPTIONS_ZERO),
                "sd_ctx_set_progress_callback");
    }

    /**
     * Gives an upscaler this progress callback, which keeps the library from drawing its own progress bars on stdout
     * (an upscaler with no callback draws them). An upscale has no sampling steps, so nothing reaches the sink.
     */
    static void watchUpscalerProgress(MemorySegment upscaler) throws Throwable {
        check((int) n().upscaler_set_progress_callback.invokeExact(upscaler, PROGRESS_STUB, MemorySegment.NULL, PROGRESS_OPTIONS_ZERO),
                "sd_upscaler_set_progress_callback");
    }
}
