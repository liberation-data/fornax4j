package org.fornax4j.llama;

import org.fornax4j.Audio;
import org.fornax4j.Call;
import org.fornax4j.FailableModel;
import org.fornax4j.GpuWork;
import org.fornax4j.GreyLevels;
import org.fornax4j.HfCache;
import org.fornax4j.Isolation;
import org.fornax4j.ModelFailedException;
import org.fornax4j.ModelThread;
import org.fornax4j.internal.CallScope;
import org.fornax4j.internal.CpuPlacement;
import org.fornax4j.internal.LoadProgress;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;
import org.fornax4j.Scored;
import org.fornax4j.StreamOverflowException;
import org.fornax4j.Vectors;
import org.fornax4j.Wire;
import org.fornax4j.Worker;
import org.fornax4j.WorkerCrashedException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufFiles;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelSet;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A GGUF language model running in-process through llama.cpp (via libfornax_llama).
 * Loaded with an mmproj GGUF as well, it is a vision language model: user messages can carry {@link Image}s (through
 * llama.cpp's mtmd, as llama-mtmd-cli and llama-server run them). An mmproj with an audio encoder takes {@link Audio}
 * instead (or as well): a speech recognition model such as Qwen3-ASR transcribes it ({@link #supportsAudio}). See
 * {@link Weights} for the models Fornax knows by name.
 * Weights stay loaded until {@link #close()}.
 *
 * <p>The model's path can instead be a model by name, downloaded into the Hugging Face cache on first use and loaded
 * from there after: {@code new LlamaModel("unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M")} (a repo and a quant, see
 * {@link org.fornax4j.hub.ModelRef}) or a catalogue alias ({@code "qwen3-vl-4b"}, which brings its
 * mmproj). See {@link FornaxHub#fetch}. A string naming an existing file is always a path.
 *
 * <p>Loaded in {@link Mode#EMBED} or {@link Mode#RERANK} instead, it is an embedding model ({@link #embed}) or a
 * reranker ({@link #rerank}), through llama.cpp's pooled embeddings output, as llama-embedding and llama-server run
 * them; {@link Vectors} searches the embeddings.
 *
 * <p>Threads: calls run one at a time, in arrival order, from any thread (a model loaded with slots runs that many
 * at once, and in process runs callbacks on its batch thread). The blocking methods ({@link #chat} and the
 * rest) run on the calling thread, callback included. The {@code ...Async} methods run on this model's own platform
 * thread and return a {@link CompletableFuture}, so a virtual thread awaiting one doesn't pin its carrier; streaming
 * goes to a {@link Flow.Subscriber}. {@link #cancel()} and {@link #close()} are safe from any thread.
 *
 * <p>Isolation: {@link #isolated(String)} (or {@code -Dfornax.isolation=process}, for every LlamaModel) loads the model
 * in a {@link Worker}, a child JVM, behind this same API. A native crash there fails the call in flight with a
 * {@link WorkerCrashedException} instead of killing this JVM, and the next call restarts the worker and reloads the
 * weights. See the isolation guide for the costs.
 */
public final class LlamaModel implements FailableModel, GpuWork {
    /**
     * The engine's functions, bound on first use: an isolated model's JVM never loads the engine library, so a
     * library that crashes as it loads (or a GPU check that fails) stays in the worker. A failure to bind isn't kept
     * ({@link Once}): the next use tries again, and throws the library's own error if it fails again.
     */
    private static final class N {
        final NativeLibrary lib = NativeLibrary.load("fornax_llama");
        final MethodHandle lastError = lib.function("fornax_llama_last_error", FunctionDescriptor.of(ADDRESS));
        final MethodHandle setLoadProgress = lib.function("fornax_llama_set_load_progress",
                FunctionDescriptor.ofVoid(ADDRESS));
        final MethodHandle create = lib.function("fornax_llama_create",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
        final MethodHandle complete = lib.function("fornax_llama_complete", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, JAVA_INT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle chatJson = lib.function("fornax_llama_chat_json", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle createMm = lib.function("fornax_llama_create_mm",
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
        final MethodHandle supportsVision = lib.function("fornax_llama_supports_vision",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle supportsAudio = lib.function("fornax_llama_supports_audio",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle audioSampleRate = lib.function("fornax_llama_audio_sample_rate",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle chatJsonMedia = lib.function("fornax_llama_chat_json_media", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS,
                JAVA_LONG));
        final MethodHandle mediaMarker = lib.function("fornax_llama_media_marker", FunctionDescriptor.of(ADDRESS));
        final MethodHandle decideJson = lib.function("fornax_llama_decide_json", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle completeImages = lib.function("fornax_llama_complete_images", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle createPooled = lib.function("fornax_llama_create_pooled",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
        final MethodHandle nEmbd = lib.function("fornax_llama_n_embd", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle nCtxSlot = lib.function("fornax_llama_n_ctx_slot", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle embed = lib.function("fornax_llama_embed", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle rerank = lib.function("fornax_llama_rerank", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle createBatched = lib.function("fornax_llama_create_batched",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        final MethodHandle batchAddJson = lib.function("fornax_llama_batch_add_json",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
        final MethodHandle batchAddRaw = lib.function("fornax_llama_batch_add_raw", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, JAVA_INT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT, ADDRESS));
        final MethodHandle batchCancel = lib.function("fornax_llama_batch_cancel", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
        final MethodHandle cancel = lib.function("fornax_llama_cancel", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
        final MethodHandle batchStep = lib.function("fornax_llama_batch_step", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle free = lib.function("fornax_llama_free", FunctionDescriptor.ofVoid(ADDRESS));
        final MethodHandle failed = lib.function("fornax_llama_failed", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle destroy = lib.function("fornax_llama_destroy", FunctionDescriptor.of(JAVA_INT, ADDRESS));
    }
    private static final Once<N> NATIVE = new Once<>(N::new);

    /** The engine's functions, bound now if they weren't yet: a library that can't be loaded throws its error again each time. */
    private static N n() { return NATIVE.get(); }

    /** The shim's return code for a pooled call that cancel() stopped. */
    private static final int CANCELLED = 13;
    /**
     * The shim's return code for a call whose computation failed part-way, and for every later call of that model: its
     * result is dropped, and the model must be closed, which frees it, and loaded again (native/fornax_failed.h). Its
     * close returns it too when the free itself failed part-way (a lost device): what it holds is kept then.
     */
    static final int DEAD = 17;

    /** The exception for a call that failed with return code rc and the shim's message: {@link ModelFailedException} for DEAD. */
    static IllegalStateException failure(String what, int rc, String message) {
        if (rc == DEAD) return new ModelFailedException("the model failed (rc=" + rc + "): " + message);
        return new IllegalStateException("llama " + what + " failed (rc=" + rc + "): " + message);
    }

    /** What the shim said when a computation in this model failed part-way; null while none has. Set on the model's thread. */
    private volatile String failure;
    /** Whether its close kept what it holds. */
    private volatile boolean kept;

    /**
     * Whether a computation in this model failed part-way, so that every call on it throws {@link ModelFailedException}.
     * The native breaker's state, as the model's thread last saw it: another thread can't read the handle, which close may
     * be freeing. An isolated model's never is: its worker is replaced, and its next call loads it in the new one.
     */
    @Override public boolean failed() { return remote == null && failure != null; }

    /** What it failed with; null for an isolated model, as its worker restarts itself. */
    @Override public String failure() { return remote != null ? null : failure; }

    /** Whether its close kept its memory (17 from fornax_llama_destroy). An isolated model's worker is ended instead. */
    @Override public boolean keepsMemory() { return kept; }

    /**
     * False for a CPU build of the library ({@link NativeLibrary#gpuBuild}): its calls then take no turn of the GPU's
     * gate. A GPU build's model takes one even with no layer offloaded, as llama.cpp still runs a prompt's batches on the
     * GPU (its op offload). An isolated model's library is the worker's: its file is read here, without loading it in
     * this JVM.
     */
    @Override public boolean onGpu() { return !noGpu && (remote != null ? workerGpu() : n().lib.gpuBuild()); }

    /** Whether it runs on the CPU for want of a GPU (#1436), as its load found: what a worker tells its parent. */
    boolean noGpu() { return noGpu; }

    /** Whether it runs on the CPU: with no GPU found (#1436), or on a CPU build of the library. */
    @Override public boolean onCpu() { return !onGpu(); }

    /**
     * Whether a model loaded in {@code mode} from {@code gguf} is CPU-light ({@link ModelSet.Kind#cpuLight(long)}): an
     * embedding model or a reranker whose files are within the cap, every part of a split GGUF counted
     * ({@link GgufFiles#allParts}); a part that can't be read is a size not known.
     */
    static boolean cpuLight(Mode mode, Path gguf) {
        ModelSet.Kind kind = switch (mode) {
            case EMBED -> ModelSet.Kind.EMBEDDING;
            case RERANK -> ModelSet.Kind.RERANK;
            case CHAT -> ModelSet.Kind.CHAT;
        };
        long bytes = 0;
        try {
            for (String part : GgufFiles.allParts(List.of(gguf.toString()))) bytes += Files.size(Path.of(part));
        } catch (IOException e) {
            bytes = -1;
        }
        return kind.cpuLight(bytes);
    }

    /** Whether the library a worker loads is a GPU build, read from its file once it is found. */
    private static final Once<Boolean> WORKER_GPU =
            new Once<>(() -> NativeLibrary.gpuRuntime(NativeLibrary.find("fornax_llama")).isPresent());

    /** {@link #WORKER_GPU}; a file not found counts as a GPU build, for now: the next ask looks again. */
    private static boolean workerGpu() {
        try { return WORKER_GPU.get(); }
        catch (RuntimeException | UnsatisfiedLinkError e) { return true; }
    }

    /** A failed call's exception, on the model's thread, where the handle is open: the breaker says whether the model failed. */
    private IllegalStateException callFailed(String what, int rc) {
        String message = error();
        boolean dead;
        try { dead = rc == DEAD || (int) n().failed.invokeExact(handle) != 0; }
        catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        if (!dead) return failure(what, rc, message);
        failed(message);
        return new ModelFailedException("the model failed (rc=" + rc + "): " + message);
    }

    /** Notes that a computation in this model failed part-way, with the shim's message (the first is kept). */
    private void failed(String message) {
        if (failure == null) failure = message;
    }

    private static final FunctionDescriptor TOKEN_CB = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS);
    private static final MethodHandle ON_TOKEN;
    static {
        try {
            ON_TOKEN = MethodHandles.lookup().findStatic(LlamaModel.class, "onToken",
                    MethodType.methodType(int.class, MemorySegment.class, long.class, MemorySegment.class));
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    private record Sink(Call call, Consumer<String> consumer) {}

    private static final ThreadLocal<Sink> SINK = new ThreadLocal<>();

    /**
     * For tests: runs at each empty piece, the shim asking whether to stop (between a prompt's ubatches, say), before
     * the call's stop is read, so that a test can stop a prompt's read at a chosen ubatch. Null in use.
     */
    static volatile Runnable onPoll;

    /**
     * The token upcall. Nothing may escape it: an exception thrown into llama.cpp's frames kills the JVM. So a
     * consumer's exception is recorded in the call, generation stops, and the Java method rethrows it on return.
     * An empty piece is the shim polling for a stop while no content is streaming (reasoning, tool calls, and
     * between embed and rerank batches). The piece is n bytes, which may hold a NUL byte.
     */
    private static int onToken(MemorySegment piece, long n, MemorySegment user) {
        Sink sink = SINK.get();
        if (sink == null) return 0;
        try {
            Runnable polled = onPoll;
            if (n == 0 && polled != null) polled.run();
            if (sink.consumer() != null) {
                String s = NativeLibrary.string(piece, n);
                if (s != null && !s.isEmpty()) sink.consumer().accept(s);
            }
        } catch (Throwable t) {
            sink.call().fail(t);
        }
        return sink.call().stopRequested() ? 1 : 0;
    }

    /**
     * Stops the generation in progress (every one, for a model with slots: to stop one, cancel its future) (from any
     * thread, including its own callback) after the current token; the
     * call returns what was generated so far ({@link #extract} throws a {@link CancellationException} instead, and so
     * do {@link #embed} and {@link #rerank}, which on CPU stop within the batch being computed, and {@link #chatJson}
     * with tools through the generic format stopped before its call or answer is complete). Works
     * for every call, streaming or not, blocking or async. A call that hasn't started yet
     * isn't affected: cancel its future instead.
     */
    public void cancel() { thread.cancel(); }

    /**
     * Where streamed pieces are delivered ({@link #chatAsync(List, Options, Flow.Subscriber)} and the like), and how
     * many a subscriber may fall behind before the generation stops with a {@link StreamOverflowException}.
     * By default: a virtual thread, and {@value ModelThread#DEFAULT_BUFFER} pieces.
     */
    public LlamaModel streamOn(Executor executor, int bufferSize) {
        thread.streamOn(executor, bufferSize);
        return this;
    }

    /**
     * A chat message. A user message can carry images and audio (for a model loaded with an mmproj that takes them);
     * they go before its text, images first.
     */
    public record Message(String role, String content, List<Image> images, List<Audio> audio) {
        public Message {
            images = images == null ? List.of() : List.copyOf(images);
            audio = audio == null ? List.of() : List.copyOf(audio);
        }

        /** A message with images and no audio: the canonical constructor before audio, kept so callers still compile. */
        public Message(String role, String content, List<Image> images) { this(role, content, images, List.of()); }

        public Message(String role, String content) { this(role, content, List.of()); }

        public static Message system(String c) { return new Message("system", c); }
        public static Message user(String c) { return new Message("user", c); }
        /** A user message with images, for example {@code Message.user("What colour is the square?", Image.of(img))}. */
        public static Message user(String c, Image... images) { return new Message("user", c, List.of(images)); }
        /**
         * A user message with audio, for example {@code Message.user("Transcribe audio to text", Audio.readWav(file))}.
         * Audio at any sample rate and with any channels will do: the model mixes it to mono and resamples it to the
         * rate its audio encoder takes. Audio that comes to fewer than two samples at that rate is refused, as llama.cpp
         * can't take it; some encoders need more than that.
         */
        public static Message user(String c, Audio... audio) { return new Message("user", c, List.of(), List.of(audio)); }
        public static Message assistant(String c) { return new Message("assistant", c); }
    }

    /**
     * An image for a vision language model, as packed RGB (3 bytes a pixel, row by row); alpha is dropped. The model's
     * mmproj resizes it to what its vision encoder takes, so there's no need to scale it first.
     */
    public record Image(int width, int height, byte[] rgb) {
        public Image {
            if (width <= 0 || height <= 0) throw new IllegalArgumentException("empty image: " + width + "x" + height);
            if ((long) width * height * 3 != rgb.length)
                throw new IllegalArgumentException("rgb has " + rgb.length + " bytes; " + width + "x" + height + " needs " + 3L * width * height);
        }

        /**
         * From a Java2D image (any type). A grey image keeps its levels as stored ({@link GreyLevels#rgb}), as the other
         * engines' images do, rather than {@code getRGB}'s sRGB conversion, which brightens them (100 becomes 168).
         */
        public static Image of(BufferedImage img) {
            return new Image(img.getWidth(), img.getHeight(), GreyLevels.rgb(img));
        }

        /** From encoded image bytes: whatever ImageIO reads (PNG, JPEG, BMP, GIF, ...). */
        public static Image decode(byte[] encoded) {
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(encoded));
                if (img == null) throw new IllegalArgumentException("not an image ImageIO can read");
                return of(img);
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        /** From an image file (PNG, JPEG, BMP, GIF, ...). */
        public static Image read(Path file) {
            try { return decode(Files.readAllBytes(file)); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    /**
     * Weights on Hugging Face that Fornax knows by name. A vision or speech model has an {@link #mmprojFile} (its
     * vision or audio encoder and projector); {@link LlamaModel#LlamaModel(Weights)} loads both. Fetch them with
     * {@link #downloadCommand()}; {@link #model()} and {@link #mmproj()} fail with the command for their own file
     * when it's missing.
     */
    public enum Weights {
        /** Qwen3 4B Instruct 2507, text only. Apache-2.0. */
        QWEN3_4B("unsloth/Qwen3-4B-Instruct-2507-GGUF", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", null),
        /** Qwen3-VL 4B Instruct: image questions, documents, charts and grounding (boxes on a 0 to 1000 grid). Apache-2.0. */
        QWEN3_VL_4B("Qwen/Qwen3-VL-4B-Instruct-GGUF", "Qwen3VL-4B-Instruct-Q4_K_M.gguf", "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf"),
        /**
         * PaddleOCR-VL 1.6 (0.9B): document element recognition. It takes a task prompt rather than a question: "OCR:",
         * "Table Recognition:", "Formula Recognition:", "Chart Recognition:", "Seal Recognition:" or "Spotting:".
         * Use it greedy (temperature 0). Apache-2.0.
         */
        PADDLEOCR_VL("PaddlePaddle/PaddleOCR-VL-1.6-GGUF", "PaddleOCR-VL-1.6-GGUF.gguf", "PaddleOCR-VL-1.6-GGUF-mmproj.gguf"),
        /**
         * Z.ai GLM-OCR (0.9B, Q8_0): reads a document page. It takes a task prompt rather than a question:
         * {@code "Text Recognition:"}, {@code "Table Recognition:"} or {@code "Formula Recognition:"}. Use it greedy
         * (temperature 0). MIT.
         */
        GLM_OCR("ggml-org/GLM-OCR-GGUF", "GLM-OCR-Q8_0.gguf", "mmproj-GLM-OCR-Q8_0.gguf"),
        /**
         * LightOn LightOnOCR-2 1B (Q8_0): reads a document page to markdown, its tables as HTML, from the page alone
         * (no question needed). Use it greedy (temperature 0). Apache-2.0.
         */
        LIGHTONOCR_2_1B("ggml-org/LightOnOCR-2-1B-GGUF", "LightOnOCR-2-1B-Q8_0.gguf", "mmproj-LightOnOCR-2-1B-Q8_0.gguf"),
        /**
         * Google MedGemma 1.5 4B (instruction tuned): medical images and text. Using it to diagnose or treat patients may need a health regulator's authorization (see the Health AI Developer Foundations terms).
         * Health AI Developer Foundations terms.
         */
        MEDGEMMA_4B("unsloth/medgemma-1.5-4b-it-GGUF", "medgemma-1.5-4b-it-Q4_K_M.gguf", "mmproj-F16.gguf"),
        /**
         * LlamaIndex OCRia-1 (4B, Q8_0): reads a document page to markdown, tables as HTML. Not open source: its license,
         * a modified OpenRAIL-M, allows only personal or research use to anyone whose organisation had more than US$2M
         * revenue last year or has raised more than US$2M, and bars use in a service that competes with LlamaParse or
         * LlamaCloud. Run it as its model card does: its system prompt ({@code prompt.txt} in the repo), the page with no
         * text, thinking off ({@link Options#withThinking}) and temperature 0. With thinking on it
         * writes the page twice, once inside the think block.
         */
        OCRIA_1("llamaindex/OCRia-1-GGUF", "OCRia-1-Q8_0.gguf", "mmproj-OCRia-1-f16.gguf"),
        /**
         * Qwen3.5 4B (Q4_K_M): chat and images, a hybrid thinker. With thinking on it can reason until maxTokens runs
         * out, so ask it with {@link Options#withThinking withThinking(false)} unless the reasoning is what you want.
         * Apache-2.0.
         */
        QWEN3_5_4B("unsloth/Qwen3.5-4B-GGUF", "Qwen3.5-4B-Q4_K_M.gguf", "mmproj-F16.gguf"),
        /** Qwen3.5 9B (Q4_K_M): as {@link #QWEN3_5_4B}, larger; thinking off for direct answers. Apache-2.0. */
        QWEN3_5_9B("unsloth/Qwen3.5-9B-GGUF", "Qwen3.5-9B-Q4_K_M.gguf", "mmproj-F16.gguf"),
        /**
         * Google Gemma 4 E4B (instruction tuned, Q8_0, about 8 GB, with a Q8_0 mmproj): chat, images and audio, for
         * 16 GB machines. Its mmproj has a vision and an audio encoder, so a user message may carry {@link Audio} as well as an
         * {@link Image}: ask about a recording, or have it transcribed. Apache-2.0.
         */
        GEMMA4_E4B("ggml-org/gemma-4-E4B-it-GGUF", "gemma-4-E4B-it-Q8_0.gguf", "mmproj-gemma-4-E4B-it-Q8_0.gguf", true, true),
        /**
         * Google Gemma 4 26B-A4B (UD-Q4_K_M, about 17 GB): a mixture of experts with about 4B parameters active per
         * token, chat and images, for 32 GB machines. Apache-2.0.
         */
        GEMMA4_26B("unsloth/gemma-4-26B-A4B-it-GGUF", "gemma-4-26B-A4B-it-UD-Q4_K_M.gguf", "mmproj-F16.gguf"),
        /**
         * Qwen3.8 27B (Q4_K_M, about 19 GB, with a Q8_0 mmproj): a dense model for chat and images, which reasons
         * before answering unless {@link Options#withThinking withThinking(false)} asks it not to; for 32 GB machines.
         * Apache-2.0.
         */
        QWEN3_8_27B("ggml-org/Qwen3.8-27B-GGUF", "Qwen3.8-27B-Q4_K_M.gguf", "mmproj-Qwen3.8-27B-Q8_0.gguf"),
        /**
         * Thinking Machines Inkling-2-Mini (26B, Q8_0, about 28 GB): chat and images, a 1M-token context; it reasons
         * before answering whatever {@link Options#withThinking} says. Apache-2.0.
         */
        INKLING_2_MINI("ggml-org/Inkling-2-Mini-GGUF", "Inkling-2-Mini-Q8_0.gguf", "mmproj-Inkling-2-Mini-Q8_0.gguf"),
        /**
         * Qwen4 35B-A3B (Q4_K_M, about 33 GB in three files, with a Q8_0 mmproj): a mixture of experts with about 3B
         * parameters active per token, chat and images, a 1M-token context, for 64 GB machines. It reasons before
         * answering unless {@link Options#withThinking withThinking(false)} asks it not to. Apache-2.0.
         */
        QWEN4_35B("ggml-org/Qwen4-35B-A3B-GGUF", "Qwen4-35B-A3B-Q4_K_M-00001-of-00003.gguf", "mmproj-Qwen4-35B-A3B-Q8_0.gguf"),
        /**
         * OpenAI gpt-oss-20b (MXFP4, 12 GB): text only; a mixture of experts with about 3.6B parameters active per
         * token, for 16 to 24 GB machines, and it calls tools. It reasons before answering, as {@link #GPT_OSS_120B}
         * does. Apache-2.0.
         */
        GPT_OSS_20B("ggml-org/gpt-oss-20b-GGUF", "gpt-oss-20b-MXFP4.gguf", null),
        /**
         * Qwen3-Coder 30B-A3B Instruct (Q4_K_M, 18 GB): text only, for code and tool calling (a coding agent's loop);
         * a mixture of experts with about 3.3B parameters active per token, for 32 GB machines. It answers without
         * reasoning first. Apache-2.0.
         */
        QWEN3_CODER_30B("ggml-org/Qwen3-Coder-30B-A3B-Instruct-GGUF", "Qwen3-Coder-30B-A3B-Instruct-Q4_K_M.gguf", null),
        /**
         * DeepSeek-R1-0528-Qwen3-8B (Q4_K_M, 5.0 GB): DeepSeek-R1-0528's reasoning distilled into Qwen3 8B, text only,
         * for 16 GB machines. It reasons before every answer, and {@code withThinking(false)} and a reasoning effort
         * don't stop it (its template has no switch for either); the reasoning comes back in {@link Result#reasoning()}.
         * MIT (Qwen3 8B is Apache-2.0).
         */
        DEEPSEEK_R1_8B("unsloth/DeepSeek-R1-0528-Qwen3-8B-GGUF", "DeepSeek-R1-0528-Qwen3-8B-Q4_K_M.gguf", null),
        /**
         * DeepSeek-R1-Distill-Qwen-14B (Q4_K_M, 9.0 GB): DeepSeek-R1's reasoning distilled into Qwen2.5 14B, text only,
         * for 16 GB machines. It reasons before every answer, as {@link #DEEPSEEK_R1_8B} does. MIT (Qwen2.5 14B is
         * Apache-2.0).
         */
        DEEPSEEK_R1_14B("unsloth/DeepSeek-R1-Distill-Qwen-14B-GGUF", "DeepSeek-R1-Distill-Qwen-14B-Q4_K_M.gguf", null),
        /**
         * DeepSeek-R1-Distill-Qwen-32B (Q4_K_M, 20 GB): the 14B's larger sibling, distilled into Qwen2.5 32B, for 32 GB
         * machines. MIT (Qwen2.5 32B is Apache-2.0).
         */
        DEEPSEEK_R1_32B("unsloth/DeepSeek-R1-Distill-Qwen-32B-GGUF", "DeepSeek-R1-Distill-Qwen-32B-Q4_K_M.gguf", null),
        /**
         * IBM Granite 4.2 8B (Q4_K_M, 5.3 GB): dense, text only, a 128K-token context, for 16 GB machines; it calls tools.
         * It reasons before answering unless {@link Options#withThinking withThinking(false)} asks it not to, and
         * {@link Options#withReasoningEffort withReasoningEffort("low")} shortens it. Apache-2.0.
         */
        GRANITE_4_2_8B("ibm-granite/granite-4.2-8b-GGUF", "granite-4.2-8b-Q4_K_M.gguf", null),
        /**
         * Tencent Hy-MT3 1.8B (Q4_K_M, 1.3 GB): translation between 102 languages, as a chat model with no system
         * prompt. Ask in its card's form, the language by its full name: {@code "Translate the following text into
         * French. Note that you should only output the translated result without any additional explanation:\n\n"}
         * then the text. Apache-2.0.
         */
        HY_MT3_1_8B("tencent/Hy-MT3-1.8B-GGUF", "Hy-MT3-1.8B-Q4_K_M.gguf", null),
        /** Tencent Hy-MT3 7B (Q4_K_M, 5.1 GB): {@link #HY_MT3_1_8B}'s larger sibling, a little more idiomatic. Apache-2.0. */
        HY_MT3_7B("tencent/Hy-MT3-7B-GGUF", "Hy-MT3-7B-Q4_K_M.gguf", null),
        /**
         * OpenAI gpt-oss-120b (MXFP4, 63 GB): text only; a mixture of experts with about 5B parameters active per token,
         * for 128 GB machines (it needs about 65 GB of GPU memory). It reasons before answering, for as long as
         * {@link Options#withReasoningEffort} says: "low", "medium" (its default) or "high". Apache-2.0.
         */
        GPT_OSS_120B("ggml-org/gpt-oss-120b-GGUF", "gpt-oss-120b-MXFP4.gguf", null),
        /**
         * Qwen3-Embedding 0.6B (Q8_0): 1024-dimension text embeddings, 100+ languages; load it in {@link Mode#EMBED}.
         * Queries take an instruction ({@link EmbedOptions#query}); documents don't. Pinned to the commit and sha256 its
         * catalogue set ({@code qwen3-embedding-0.6b}) pins, as {@link #BGE_M3} is. Apache-2.0.
         */
        QWEN3_EMBEDDING_0_6B("Qwen/Qwen3-Embedding-0.6B-GGUF", "Qwen3-Embedding-0.6B-Q8_0.gguf", null, false, false,
                "370f27d7550e0def9b39c1f16d3fbaa13aa67728", "06507c7b42688469c4e7298b0a1e16deff06caf291cf0a5b278c308249c3e439"),
        /**
         * Google EmbeddingGemma 2 (Q8_0, text only): 768-dimension text embeddings, 100+ languages and code, mean
         * pooled; load it in {@link Mode#EMBED}. It was trained with a prefix on queries and on documents:
         * {@link EmbedOptions#gemmaQuery} and {@link EmbedOptions#gemmaDocument}. Its vectors can be cut to their first
         * 512, 256 or 128 numbers (Matryoshka) to save space, normalised again after cutting. The repo's mmproj, for
         * image, video and audio embeddings, isn't used. Apache-2.0.
         */
        EMBEDDINGGEMMA_2("unsloth/embeddinggemma-2-GGUF", "embeddinggemma-2-Q8_0.gguf", null),
        /**
         * BAAI bge-m3 (Q8_0, 0.6 GB): 1024-dimension text embeddings in 100+ languages, so a text and its translation
         * land close together; load it in {@link Mode#EMBED}. Queries and documents take no prefix. It pools the first
         * token (CLS), as its GGUF says, and gives the dense vectors only. Pinned to the commit it was checked at, which
         * its catalogue set ({@code bge-m3}) pins too. MIT.
         */
        BGE_M3("ggml-org/bge-m3-Q8_0-GGUF", "bge-m3-q8_0.gguf", null, false, false, "9eba04c5d75ba5a1595e45de734d36bef4e5cb98",
                "aa473d51f451a22f0fcf39ba3330c14bed38a385712b1113440f69df4047a173"),
        /**
         * all-MiniLM-L6-v2 (Q8_0, 25 MB): 384-dimension English text embeddings, mean pooled. It was trained on texts
         * of up to 128 tokens, and sentence-transformers cuts a text at 256, so it is for short passages; here a text
         * is taken whole up to its 512 positions, and a longer one is refused. No prefixes.
         * Pinned to the commit and sha256 its catalogue set ({@code all-minilm-l6-v2}) pins. Apache-2.0.
         */
        ALL_MINILM_L6_V2("leliuga/all-MiniLM-L6-v2-GGUF", "all-MiniLM-L6-v2.Q8_0.gguf", null, false, false,
                "ddf2e25d5b8530422e7b14aa39f33a657ff9aec0",
                "e5ec722e8c82dc4ffaf965175ca472f5da3f97b695590b5b0780bdbfa29bcaf3"),
        /**
         * BAAI bge-small-en-v1.5 (Q8_0, 37 MB): 384-dimension English text embeddings, first-token (CLS) pooled, 512
         * tokens; a text past its 512 positions is refused. No prefixes needed. Pinned to the commit and sha256 its
         * catalogue set ({@code bge-small-en-v1.5}) pins. MIT.
         */
        BGE_SMALL_EN_V1_5("ggml-org/bge-small-en-v1.5-Q8_0-GGUF", "bge-small-en-v1.5-q8_0.gguf", null, false, false,
                "f2068edd9b54f2a369549ccc71f70ed273a2a801",
                "f046db1dc724cf4f6f0a0c5917e922823b73eb1d27b8f9a9c2797f7866974804"),
        /**
         * Nomic nomic-embed-text-v1.5 (Q8_0, 146 MB): 768-dimension English text embeddings, mean pooled, 2048 tokens
         * here (8192 with RoPE scaling). It was trained with a prefix on every text: {@code "search_query: "} on a
         * query, {@code "search_document: "} on a document ({@link EmbedOptions#nomicQuery},
         * {@link EmbedOptions#nomicDocument}). Its vectors can be cut to their first 512, 256, 128 or 64 numbers
         * (Matryoshka), normalised again after cutting. Pinned to the commit and sha256 its catalogue set
         * ({@code nomic-embed-text-v1.5}) pins. Apache-2.0.
         */
        NOMIC_EMBED_TEXT_V1_5("nomic-ai/nomic-embed-text-v1.5-GGUF", "nomic-embed-text-v1.5.Q8_0.gguf", null, false, false,
                "0188c9bf409793f810680a5a431e7b899c46104c", "3e24342164b3d94991ba9692fdc0dd08e3fd7362e0aacc396a9a5c54a544c3b7"),
        /**
         * Qwen3-Reranker 0.6B (Q8_0): scores how well a document answers a query, the probability (0 to 1) that it
         * does; load it in {@link Mode#RERANK}. Its GGUF's rerank template asks with Qwen's web-search instruction
         * ("Given a web search query, retrieve relevant passages that answer the query"). Pinned to the commit and
         * sha256 its catalogue set ({@code qwen3-reranker-0.6b}) pins. Apache-2.0.
         */
        QWEN3_RERANKER_0_6B("ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF", "qwen3-reranker-0.6b-q8_0.gguf", null, false, false,
                "a02f48bb4f057028298c21fa033da2b30d7742d5", "22c9979ce4fbcdc5acdc310c6641c32797eff1aa980b8f7a2db8a8ea23429a48"),
        /**
         * Qwen3-Reranker 4B (Q8_0): the 0.6B's bigger sibling, more accurate on Qwen's benchmarks (MTEB-R 69.8 against
         * 65.8) and about five times slower; load it in {@link Mode#RERANK}. About 5.3 GB of GPU memory at the default
         * context, for passages of a few hundred tokens (the 0.6B: 1.3 GB). A community conversion with llama.cpp's own
         * script (Voodisss), as Qwen publishes no GGUF of it. Apache-2.0.
         */
        QWEN3_RERANKER_4B("Voodisss/Qwen3-Reranker-4B-GGUF-llama_cpp", "Qwen3-Reranker-4B.Q8_0.gguf", null),
        /**
         * Qwen3-ASR 0.6B (Q8_0): speech recognition in 30 languages, from {@link Audio} in a user message (its mmproj
         * is an audio encoder, with no vision). Ask with {@code "Transcribe audio to text"} (as llama-server does), at
         * temperature 0. The model writes the language it heard before the transcript
         * ({@code language English<asr_text>...}); its chat template marks that as reasoning, so the text of
         * {@link LlamaModel#chat(List, Options) chat} is the transcript alone, and
         * {@link LlamaModel#chatJson(String, Consumer) chatJson} gives the language as {@code reasoning_content}.
         * Apache-2.0.
         */
        QWEN3_ASR_0_6B("ggml-org/Qwen3-ASR-0.6B-GGUF", "Qwen3-ASR-0.6B-Q8_0.gguf", "mmproj-Qwen3-ASR-0.6B-Q8_0.gguf", false, true),
        /** Qwen3-ASR 1.7B (Q8_0): {@link #QWEN3_ASR_0_6B}'s larger sibling. Apache-2.0. */
        QWEN3_ASR_1_7B("ggml-org/Qwen3-ASR-1.7B-GGUF", "Qwen3-ASR-1.7B-Q8_0.gguf", "mmproj-Qwen3-ASR-1.7B-Q8_0.gguf", false, true),
        /**
         * LiquidAI LFM3-Audio 2B (Q8_0, with its F16 mmproj): speech recognition from {@link Audio} in a user message,
         * asked as {@link SpeechRecognition.Recogniser#LFM3} asks (a system turn, {@code "Perform ASR."}, and the audio
         * alone), with 0.5 s of silence before the audio, as its streaming encoder drops the first word without it. The
         * same files speak, through fornax-tts. Not open source: the LFM Open License v1.0 allows no commercial use to an
         * organisation with US$10M or more in annual revenue.
         */
        LFM3_AUDIO("LiquidAI/LFM3-Audio-2B-GGUF", "LFM3-Audio-2B-Q8_0.gguf", "mmproj-LFM3-Audio-2B-F16.gguf",
                SpeechRecognition.Recogniser.LFM3);

        public final String repo, modelFile, mmprojFile;
        /**
         * The commit these weights are pinned to and the model file's sha256 there (the embedding models'), or null for
         * weights not pinned to a commit (most; catalogue models are pinned by the catalogue, {@link HfCache#find}).
         */
        public final String revision, sha256;
        private final boolean vision, audio;
        private final SpeechRecognition.Recogniser recogniser;

        /** A text model (mmprojFile null) or a vision language model. */
        Weights(String repo, String modelFile, String mmprojFile) { this(repo, modelFile, mmprojFile, mmprojFile != null, false); }

        Weights(String repo, String modelFile, String mmprojFile, boolean vision, boolean audio) {
            this(repo, modelFile, mmprojFile, vision, audio, null, null, SpeechRecognition.Recogniser.DEFAULT);
        }

        /** A speech recognition model asked its own way: audio, no images. */
        Weights(String repo, String modelFile, String mmprojFile, SpeechRecognition.Recogniser recogniser) {
            this(repo, modelFile, mmprojFile, false, true, null, null, recogniser);
        }

        Weights(String repo, String modelFile, String mmprojFile, boolean vision, boolean audio, String revision, String sha256) {
            this(repo, modelFile, mmprojFile, vision, audio, revision, sha256, SpeechRecognition.Recogniser.DEFAULT);
        }

        Weights(String repo, String modelFile, String mmprojFile, boolean vision, boolean audio, String revision, String sha256,
                SpeechRecognition.Recogniser recogniser) {
            this.repo = repo; this.modelFile = modelFile; this.mmprojFile = mmprojFile;
            this.vision = vision; this.audio = audio;
            this.revision = revision; this.sha256 = sha256;
            this.recogniser = recogniser;
        }

        /** Whether these weights take images (their mmproj has a vision encoder). */
        public boolean vision() { return vision; }

        /** Whether these weights take audio (their mmproj has an audio encoder). */
        public boolean audio() { return audio; }

        /**
         * How {@link SpeechRecognition} asks these weights for a transcript: {@link SpeechRecognition.Recogniser#LFM3}
         * for {@link #LFM3_AUDIO}, else {@link SpeechRecognition.Recogniser#DEFAULT} (Qwen3-ASR's, llama-server's).
         */
        public SpeechRecognition.Recogniser recogniser() { return recogniser; }

        public String model() { return require(modelFile).toString(); }

        /** The mmproj's path, or null for a text-only model. */
        public String mmproj() { return mmprojFile == null ? null : require(mmprojFile).toString(); }

        /** Whether every file of these weights is in the cache: each part of a split model, and the mmproj. */
        public boolean downloaded() {
            Path root = HfCache.root();
            return files().stream().allMatch(f -> find(root, f).isPresent());
        }

        /** The files these weights need: the model, each part of it if it is split, then the mmproj if any. */
        List<String> files() { return files(modelFile, mmprojFile); }

        private static List<String> files(String modelFile, String mmprojFile) {
            List<String> files = new ArrayList<>(GgufFiles.allParts(List.of(modelFile)));
            if (mmprojFile != null) files.add(mmprojFile);
            return files;
        }

        /**
         * The command that fetches these weights, as {@link HfCache#fetchCommand(String, String...)} has it:
         * {@code fornax pull <name>} for a catalogue model's, else the {@code hf download} command, at the commit they
         * are pinned to, or the catalogue pins.
         */
        public String downloadCommand() { return downloadCommand(repo, modelFile, mmprojFile, revision); }

        /**
         * {@link #downloadCommand()} for weights of these files, so each shape is tested without a constant of it: every
         * part of a split model, then the mmproj.
         */
        static String downloadCommand(String repo, String modelFile, String mmprojFile, String revision) {
            List<String> files = files(modelFile, mmprojFile);
            if (revision == null) return HfCache.fetchCommand(repo, files.toArray(String[]::new));
            var sources = files.stream().map(f -> new ModelSet.Source(repo, f, revision)).toList();
            return HfCache.fetchCommand(sources.getFirst(), sources.subList(1, sources.size()).toArray(ModelSet.Source[]::new));
        }

        /**
         * A file of these weights in the cache at {@code root}: at their {@link #revision}, the model file also as the
         * blob of its sha256 under another commit, so not another version at that path; else as {@link HfCache#find}
         * has it.
         */
        Optional<Path> find(Path root, String file) {
            return revision == null ? HfCache.find(root, repo, file) : HfCache.find(root, source(file));
        }

        /** {@link #find}, or {@link HfCache#require}'s failure with the command for this file. */
        private Path require(String file) { return revision == null ? HfCache.require(repo, file) : HfCache.require(source(file)); }

        /** A file of pinned weights: at their revision, the model file with its sha256. */
        private ModelSet.Source source(String file) {
            return new ModelSet.Source(repo, file, revision, file.equals(modelFile) ? sha256 : null);
        }

        /** By name, ignoring case and '-' or '.' vs '_': "qwen3-vl-4b", "paddleocr-vl", "qwen3-embedding-0.6b". */
        public static Weights named(String name) {
            return valueOf(name.toUpperCase().replace('-', '_').replace('.', '_'));
        }
    }

    /**
     * temperature <= 0 means greedy. seed -1 means random. maxTokens <= 0 means until end-of-turn or context full.
     *
     * <p>{@code thinking} false asks a model whose chat template can turn its reasoning off (Qwen3.5, Qwen3's hybrids,
     * OCRia-1, Granite 4.2) to answer without it, as {@code "enable_thinking": false} does in a {@link #chatJson} request. A model
     * with no such switch ignores it. true, the default, leaves the template as it is.
     *
     * <p>{@code reasoningEffort} is how long a model whose template takes it reasons: "low", "medium" or "high"
     * (gpt-oss; Granite 4.2's template reads "low" alone, and reasons as by default at the others). null, the default,
     * leaves it to the template; a model whose template doesn't take it ignores it.
     *
     * <p>{@code frequencyPenalty} is OpenAI's {@code frequency_penalty}, from -2 to 2, as a {@link #chatJson} request's:
     * above 0 the model repeats itself less. null, the default, is none; 0 is none too. A chat only: {@link #complete}
     * has no sampler options but its own, and ignores it, as it ignores {@code thinking}. LlamaModel takes it as given:
     * a catalogue model's own default ({@code ModelCatalog.chatDefaults}) is its caller's to give, as
     * {@code fornax see} gives MedGemma's.
     */
    public record Options(int maxTokens, float temperature, float topP, float minP, int seed, boolean thinking,
                          String reasoningEffort, Double frequencyPenalty) {
        public static final Options DEFAULT = new Options(512, 0.7f, 0.9f, 0.05f, -1, true, null, null);
        /** The efforts a template takes; others are refused here, before the engine. */
        static final java.util.Set<String> EFFORTS = java.util.Set.of("low", "medium", "high");

        public Options {
            if (reasoningEffort != null && !EFFORTS.contains(reasoningEffort))
                throw new IllegalArgumentException("reasoningEffort is low, medium or high (or null), not " + reasoningEffort);
            if (frequencyPenalty != null && !(Math.abs(frequencyPenalty) <= Requests.MAX_PENALTY))
                throw new IllegalArgumentException("frequencyPenalty is from -" + Requests.MAX_PENALTY + " to "
                        + Requests.MAX_PENALTY + " (or null), not " + frequencyPenalty);
        }
        /** Thinking and effort left to the template, as {@link #DEFAULT} has them. */
        public Options(int maxTokens, float temperature, float topP, float minP, int seed) {
            this(maxTokens, temperature, topP, minP, seed, true, null);
        }
        /** Effort left to the template. */
        public Options(int maxTokens, float temperature, float topP, float minP, int seed, boolean thinking) {
            this(maxTokens, temperature, topP, minP, seed, thinking, null);
        }
        /** No frequency penalty, as before there was one. */
        public Options(int maxTokens, float temperature, float topP, float minP, int seed, boolean thinking,
                       String reasoningEffort) {
            this(maxTokens, temperature, topP, minP, seed, thinking, reasoningEffort, null);
        }
        public Options withSeed(int s) { return new Options(maxTokens, temperature, topP, minP, s, thinking, reasoningEffort, frequencyPenalty); }
        public Options withMaxTokens(int n) { return new Options(n, temperature, topP, minP, seed, thinking, reasoningEffort, frequencyPenalty); }
        public Options withTemperature(float t) { return new Options(maxTokens, t, topP, minP, seed, thinking, reasoningEffort, frequencyPenalty); }
        /** false: answer without reasoning, where the model's template can turn it off. */
        public Options withThinking(boolean on) { return new Options(maxTokens, temperature, topP, minP, seed, on, reasoningEffort, frequencyPenalty); }
        /** "low", "medium" or "high": how long to reason, where the model's template takes it (gpt-oss); null for its own. */
        public Options withReasoningEffort(String effort) { return new Options(maxTokens, temperature, topP, minP, seed, thinking, effort, frequencyPenalty); }
        /** OpenAI's {@code frequency_penalty}, from -2 to 2 (0 is none); null for none. A chat's, not {@link #complete}'s. */
        public Options withFrequencyPenalty(Double penalty) { return new Options(maxTokens, temperature, topP, minP, seed, thinking, reasoningEffort, penalty); }
    }

    /**
     * A reply: its text (the answer alone), the tokens read and generated, and the model's reasoning, which llama.cpp's
     * parser for the model's chat format takes out of the text (a thinking model's {@code <think>} block, gpt-oss's
     * analysis); empty when it gave none.
     */
    public record Result(String text, int promptTokens, int generatedTokens, String reasoning) {
        public Result {
            reasoning = reasoning == null ? "" : reasoning;
        }

        /** A reply with no reasoning: the canonical constructor before reasoning, kept so callers still compile. */
        public Result(String text, int promptTokens, int generatedTokens) { this(text, promptTokens, generatedTokens, ""); }
    }

    /** What a model is loaded for. A model loaded for one can't do the others. */
    public enum Mode {
        /** Text generation: chat, chatJson, extract, complete (and images or audio, with an mmproj that takes them). */
        CHAT,
        /**
         * Embeddings: {@link #embed}, with the pooling type the GGUF sets (Qwen3-Embedding: the last token;
         * EmbeddingGemma 2: the mean).
         */
        EMBED,
        /** Reranking: {@link #rerank}, for a reranker GGUF (rank pooling, with a classifier head). */
        RERANK
    }

    /**
     * Embeddings with what they cost: one vector per text, in order, and the tokens the texts took (with the prefix and
     * the vocab's BOS/EOS), as an OpenAI usage report counts them.
     */
    public record Embeddings(float[][] vectors, int tokens) {}

    /**
     * A reranking with what it cost: the documents' scores, best first, and the tokens the model read for them, every
     * query and document pair counted whole (the query, the document and the GGUF's rerank template around them), as a
     * usage report counts them.
     */
    public record Reranking(List<Scored> scores, int tokens) {
        public Reranking { scores = List.copyOf(scores); }
    }

    /**
     * How {@link #embed(List, EmbedOptions)} embeds. prefix (null for none) goes before each text, verbatim; normalize
     * scales each embedding to length 1, so that a dot product is the cosine similarity.
     */
    public record EmbedOptions(String prefix, boolean normalize) {
        public static final EmbedOptions DEFAULT = new EmbedOptions(null, true);

        /**
         * For a search query, Qwen3-Embedding's instruction format: {@code "Instruct: " + task + "\nQuery:"} before
         * the query, for example {@code query("Given a web search query, retrieve relevant passages that answer the
         * query")}. Embed the documents with {@link #DEFAULT}: in Qwen3-Embedding they take no instruction.
         */
        public static EmbedOptions query(String task) { return new EmbedOptions("Instruct: " + task + "\nQuery:", true); }

        /**
         * For a query, EmbeddingGemma's format: {@code "task: " + task + " | query: "} before it. The task is one of the
         * model's own: {@code "search result"} for search, or {@code "question answering"}, {@code "fact checking"},
         * {@code "code retrieval"}; for texts compared with each other rather than with documents,
         * {@code "classification"}, {@code "clustering"} or {@code "sentence similarity"}, on every text.
         */
        public static EmbedOptions gemmaQuery(String task) { return new EmbedOptions("task: " + task + " | query: ", true); }

        /**
         * For a document with no title, EmbeddingGemma's format: {@code "title: none | text: "} before it. A document
         * with a title is better embedded as {@code "title: " + title + " | text: " + content}, with no prefix.
         */
        public static EmbedOptions gemmaDocument() { return new EmbedOptions("title: none | text: ", true); }

        /** For a search query, nomic-embed-text's prefix: {@code "search_query: "}, which it was trained with. */
        public static EmbedOptions nomicQuery() { return new EmbedOptions("search_query: ", true); }

        /**
         * For a document to be searched, nomic-embed-text's prefix: {@code "search_document: "}. Its others, on every
         * text compared: {@code "classification: "} and {@code "clustering: "} ({@link #withPrefix}).
         */
        public static EmbedOptions nomicDocument() { return new EmbedOptions("search_document: ", true); }

        public EmbedOptions withPrefix(String p) { return new EmbedOptions(p, normalize); }
        public EmbedOptions withNormalize(boolean n) { return new EmbedOptions(prefix, n); }
    }

    private final MemorySegment handle;    // in-process
    private final Worker.Instance remote;  // isolated
    private final Worker worker;           // isolated
    private final boolean vision, takesAudio;
    /** Whether it runs on the CPU for want of a GPU (#1436): in a worker, the worker's load says. */
    private final boolean noGpu;
    private final int audioRate;      // the audio encoder's sample rate, or -1 when it takes no audio
    private final Mode mode;
    private final int embeddingSize;  // 0 unless EMBED
    private final int slots;          // requests at once: more than 1 only for a model loaded with slots
    private final Batcher batcher;    // null unless slots > 1
    private final ModelThread thread;
    private final Path gguf;          // its file, whose chat template says whether tools go through GenericTools

    /**
     * @param gpuLayers -1 offloads every layer. @param contextSize 0 uses the model's trained context; a model with a
     *        learnt position table (GPT-2) gets no more than its own context length, whatever is asked.
     */
    public LlamaModel(String ggufPath, int gpuLayers, int contextSize) { this(ggufPath, null, gpuLayers, contextSize); }

    public LlamaModel(String ggufPath) { this(ggufPath, -1, 8192); }

    /**
     * A vision (or audio) language model: the language model's GGUF plus its mmproj GGUF (the vision or audio encoder,
     * or both, and the projector). mmprojPath null loads the language model alone. The encoders run on the GPU unless
     * gpuLayers is 0.
     * @param gpuLayers -1 offloads every layer. @param contextSize 0 uses the model's trained context.
     */
    public LlamaModel(String ggufPath, String mmprojPath, int gpuLayers, int contextSize) {
        this(ggufPath, mmprojPath, Mode.CHAT, gpuLayers, contextSize, defaultWorker(ggufPath), true);
    }

    /**
     * A model loaded for chat, embeddings or reranking (see {@link Mode}).
     * @param gpuLayers -1 offloads every layer. @param contextSize 0 uses the model's trained context. In EMBED and
     *        RERANK it is also the largest batch: the most tokens one text (or query and document) can have, and the
     *        most that go through the model at once (the context starts smaller and grows; see {@link #defaultContext}). A
     *        model with a learnt position table (BERT, GPT-2) gets no more than its own context length, whatever is
     *        asked, in any mode.
     */
    public LlamaModel(String ggufPath, int gpuLayers, int contextSize, Mode mode) {
        this(ggufPath, null, mode, gpuLayers, contextSize, defaultWorker(ggufPath), true);
    }

    /**
     * A model loaded for chat, embeddings or reranking, with {@link #defaultContext(Mode) the default context}: 8192
     * tokens for chat, 2048 for embeddings and reranking.
     */
    public LlamaModel(String ggufPath, Mode mode) { this(ggufPath, -1, defaultContext(mode), mode); }

    /**
     * The context a constructor without a contextSize gives a mode: 8192 tokens for chat; 2048 for EMBED and RERANK,
     * as llama.cpp's llama-embedding does. In those modes the context is also the batch the model works through at once,
     * and its compute buffer grows with it: a 0.6B reranker takes about 2.7 GB at 2048 and 10.8 GB at 8192 (on Metal,
     * #104). So there the context starts at 512 tokens and grows, when a call needs it, to fit the call's longest text
     * and as much of the whole call as contextSize holds; contextSize is how large it can get. Growing rebuilds the
     * context (not the weights), well under 0.1 s, and it never shrinks. Pass a contextSize for longer texts. A model
     * with a learnt position table gets no more than its own context length, in any mode: GPT-2 chats in 1024 tokens.
     */
    public static int defaultContext(Mode mode) { return mode == Mode.CHAT ? 8192 : 2048; }

    /**
     * The largest context a model is given, in any mode: contextSize, but no more than the positions a model with a
     * learnt position table has ({@link GgufHeader#learntPositions}), as BERT's {@code bert.context_length} (often 512)
     * or GPT-2's {@code gpt2.context_length} (1024). Such a model learnt one position embedding for each token up to
     * that length and has none past it, so a longer text is refused as too long, as any text longer than the context
     * is, and a chat ends with "length" there. Other architectures place tokens by rotation or bias, with no such
     * table, so theirs is left as asked. 0 or less (the model's own, its trained length) is kept, and so is the size
     * asked for a file whose header can't be read. For a model with slots, it is each slot's context.
     *
     * <p>llama.cpp rounds a chat context (each slot's too) up to a whole 256 tokens, so in CHAT a model whose positions
     * aren't a whole 256 gets them rounded down (1000 to 768), 0 included: rounded up, they would pass its positions.
     * EMBED and RERANK hold each text to the size itself, so theirs is kept.
     */
    static int positionsContext(String ggufPath, int contextSize, Mode mode) {
        OptionalInt learnt = GgufHeader.learntPositions(GgufHeader.read(Path.of(ggufPath)));
        if (learnt.isEmpty()) return contextSize;
        int positions = learnt.getAsInt();
        if (mode == Mode.CHAT && positions % 256 != 0 && positions > 256) {
            positions = positions / 256 * 256;
            if (contextSize <= 0) return positions;
        }
        return contextSize <= 0 ? contextSize : Math.min(contextSize, positions);
    }

    /**
     * A chat model that runs up to {@code slots} requests at once, decoding them together (continuous batching, as
     * llama-server's parallel slots do), so concurrent callers share the GPU instead of queueing for it. Each request
     * keeps its own options, grammar ({@code json_schema}, tools), streaming and cancel; more than {@code slots} at
     * once queue in arrival order. One slot is the ordinary model.
     *
     * <p>Every slot has {@code contextSize} tokens of context of its own, so the context takes {@code slots} times the
     * memory, and a request that fills its slot ends with "length" whatever the others do. A consumer of pieces runs
     * on the model's batch thread, so one that blocks holds up every slot; the async and streaming methods hand
     * pieces to a buffer instead. Not yet: images and audio (an alias with an mmproj loads without it). With
     * {@code -Dfornax.isolation=process} it loads in a worker process, as {@link #isolated(String, int, int, int)} does,
     * and a consumer of pieces runs on the calling thread instead.
     * @param gpuLayers -1 offloads every layer. @param contextSize each slot's context, in tokens (more than 0; llama.cpp
     * rounds it up to a multiple of 256)
     * @param slots 1 to 256 (llama.cpp's limit)
     */
    public LlamaModel(String ggufPath, int gpuLayers, int contextSize, int slots) {
        this(ggufPath, null, Mode.CHAT, gpuLayers, contextSize, defaultWorker(ggufPath), true, slots, true);
    }

    /**
     * A chat model with every load option: its mmproj (or null), GPU layers, context and slots as the other constructors
     * take them, and whether a sliding-window model's window cache is as large as the context.
     *
     * <p>A sliding-window model (gpt-oss, Gemma 2 to 4) attends to the last few thousand tokens in most layers, and
     * llama-server's default caches only those. With {@code fullWindowCache} (what every other constructor loads), that
     * cache is as large as the context, as its other layers' are, so that a chat keeps the start of its prompt the last
     * one shared and reads only the rest ({@link #chatJson}'s {@code cached_tokens}): it costs about 1.6 GB more for
     * gpt-oss-20b at 64K tokens, and more for Gemma 3 at a long context ({@link #kvCacheBytes(String, int, int, boolean)}
     * says how much). Without it, the cache is the window's size, and every prompt is read whole. Other models are the
     * same either way.
     * @param slots 1 for the ordinary model; more as {@link #LlamaModel(String, int, int, int)} takes them, without an
     *        mmproj
     */
    public LlamaModel(String ggufPath, String mmprojPath, int gpuLayers, int contextSize, int slots, boolean fullWindowCache) {
        this(ggufPath, mmprojPath, Mode.CHAT, gpuLayers, contextSize, defaultWorker(ggufPath), true, slots, fullWindowCache);
    }

    /** The worker fornax.isolation asks for, or null for in-process. */
    private static Worker defaultWorker(String ggufPath) { return defaultWorker(ggufPath, Worker.Options.DEFAULT); }

    /** The worker fornax.isolation asks for, started with {@code options}, or null for in-process. */
    private static Worker defaultWorker(String ggufPath, Worker.Options options) {
        return Isolation.configured() == Isolation.PROCESS ? workerFor(ggufPath, options) : null;
    }

    /**
     * A model loaded as the constructors load it, with every one of their options (its mmproj or null, its mode, GPU
     * layers, context, slots, and whether a sliding-window model's window cache is as large as the context): where
     * {@code fornax.isolation} says, and in a worker, one started with {@code worker}. For a runtime whose workers are
     * given its own environment ({@link Worker.Options#environmentEdit}, {@code InProcessProvider.workerOptions}, #1273):
     * a provider's loads, the shared server's. The constructors' worker starts with {@link Worker.Options#DEFAULT}.
     */
    public static LlamaModel load(String ggufPath, String mmprojPath, Mode mode, int gpuLayers, int contextSize, int slots,
                                  boolean fullWindowCache, Worker.Options worker) {
        return new LlamaModel(ggufPath, mmprojPath, mode, gpuLayers, contextSize,
                defaultWorker(ggufPath, java.util.Objects.requireNonNull(worker, "worker")), true, slots, fullWindowCache);
    }

    /** @param worker where to load it, or null for in-process. @param ownsWorker close the worker with the model */
    private LlamaModel(String ggufPath, String mmprojPath, Mode mode, int gpuLayers, int contextSize, Worker worker, boolean ownsWorker) {
        this(ggufPath, mmprojPath, mode, gpuLayers, contextSize, worker, ownsWorker, 1, true);
    }

    private LlamaModel(String ggufPath, String mmprojPath, Mode mode, int gpuLayers, int contextSize, Worker worker,
                       boolean ownsWorker, int slots, boolean fullWindowCache) {
        this.mode = Objects.requireNonNull(mode, "mode");
        try {
            if (slots < 1) throw new IllegalArgumentException("slots must be at least 1");
            if (slots > 1 && mode != Mode.CHAT) throw new IllegalArgumentException("slots are for chat; " + mode + " runs one call at a time");
            if (slots > 1 && contextSize <= 0)
                throw new IllegalArgumentException("a model with slots needs each slot's context size");
            boolean askedForMmproj = mmprojPath != null;
            String[] located = locate(ggufPath, mmprojPath, mode);
            ggufPath = located[0];
            mmprojPath = located[1];
            if (slots > 1) {
                if (askedForMmproj)
                    throw new IllegalArgumentException(
                            "images and audio aren't batched yet: load a model with slots without its mmproj");
                mmprojPath = null;   // a vision alias's mmproj: a model with slots is text only
            }
        } catch (RuntimeException | Error e) {
            if (worker != null && ownsWorker) worker.close();
            throw e;
        }
        String name = Path.of(ggufPath).getFileName().toString();
        this.gguf = Path.of(ggufPath);
        if (mode != Mode.CHAT && mmprojPath != null)
            throw new IllegalArgumentException("an mmproj is for chat with images or audio; " + mode + " takes none");
        this.worker = worker;
        if (worker != null) {
            Worker.Instance r = null;
            try {
                r = worker.open(LlamaService.class.getName(),
                        LlamaService.config(ggufPath, mmprojPath, mode, gpuLayers, contextSize, slots, fullWindowCache), slots);
                Wire.In info = new Wire.In(r.invoke("info", null));
                vision = info.bool();
                embeddingSize = info.integer();
                takesAudio = info.bool();
                audioRate = info.integer();
                noGpu = info.bool();
            } catch (RuntimeException | Error e) {
                if (r != null) r.close();
                if (ownsWorker) worker.close();
                throw e;
            }
            Worker.Instance instance = r;
            remote = instance;
            handle = null;
            this.slots = slots;
            batcher = null;
            Runnable destroy = () -> {
                try { instance.close(); } finally { if (ownsWorker) worker.close(); }
            };
            // with slots, the worker batches: as many calls go to it at once, and each stops on its own
            thread = slots > 1 ? new ModelThread(name, slots, destroy, instance::cancel)
                    : new ModelThread(name, destroy, instance::cancel, null);
            return;
        }
        remote = null;
        // where it runs (#1436): a CPU-light model on the CPU on a machine with no GPU, saying so; any other refused there
        // as its library is, unless the CPU is allowed. Its library bound for it, so that a first load lets it in.
        boolean light = cpuLight(mode, gguf);
        NativeLibrary lib = light ? CpuPlacement.light(() -> n().lib) : n().lib;
        noGpu = lib.requireGpuFor(name, light);
        // a pool's load reports how far it has got (LoadProgress), from the engine's own load callback
        reportLoad(LoadProgress.current().map(LoadProgress::fraction).orElse(MemorySegment.NULL));
        try {
        if (slots > 1) {
            try (Arena a = Arena.ofConfined()) {
                handle = (MemorySegment) n().createBatched.invokeExact(NativeLibrary.cString(a, ggufPath), gpuLayers,
                        positionsContext(ggufPath, contextSize, mode), slots, fullWindowCache ? 1 : 0);
                if (handle.equals(MemorySegment.NULL)) throw new IllegalStateException("fornax_llama_create_batched: " + error());
            } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
            vision = takesAudio = false;
            audioRate = -1;
            embeddingSize = 0;
            this.slots = slots;
            MemorySegment h = handle;
            NativeSlots engine = new NativeSlots(h, this::failed);
            ModelThread[] owner = new ModelThread[1];   // the loop starts on the first request, after it's set
            Batcher b = new Batcher(name, engine, () -> owner[0].markCallbackThread());
            batcher = b;
            thread = owner[0] = new ModelThread(name, slots, () -> {
                try { b.close(); engine.close(); destroy(h); } catch (Throwable t) { throw new RuntimeException(t); }
            });
            return;
        }
        this.slots = 1;
        batcher = null;
        try (Arena a = Arena.ofConfined()) {
            if (mode != Mode.CHAT) {
                handle = (MemorySegment) n().createPooled.invokeExact(NativeLibrary.cString(a, ggufPath), gpuLayers,
                        positionsContext(ggufPath, contextSize, mode), mode == Mode.RERANK ? 1 : 0);
                if (handle.equals(MemorySegment.NULL)) throw new IllegalStateException("fornax_llama_create_pooled: " + error());
            } else {
                handle = mmprojPath == null
                        ? (MemorySegment) n().create.invokeExact(NativeLibrary.cString(a, ggufPath), gpuLayers,
                                positionsContext(ggufPath, contextSize, mode), fullWindowCache ? 1 : 0)
                        : (MemorySegment) n().createMm.invokeExact(NativeLibrary.cString(a, ggufPath), NativeLibrary.cString(a, mmprojPath), gpuLayers,
                                positionsContext(ggufPath, contextSize, mode), fullWindowCache ? 1 : 0);
                if (handle.equals(MemorySegment.NULL))
                    throw new IllegalStateException((mmprojPath == null ? "fornax_llama_create: " : "fornax_llama_create_mm: ") + error());
            }
            vision = mmprojPath != null && (int) n().supportsVision.invokeExact(handle) != 0;
            takesAudio = mmprojPath != null && (int) n().supportsAudio.invokeExact(handle) != 0;
            audioRate = takesAudio ? (int) n().audioSampleRate.invokeExact(handle) : -1;
            embeddingSize = mode == Mode.EMBED ? (int) n().nEmbd.invokeExact(handle) : 0;
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        MemorySegment h = handle;
        Runnable destroy = () -> {
            try { destroy(h); } catch (Throwable t) { throw new RuntimeException(t); }
        };
        // A pooled call may be one batch that takes seconds on CPU, so cancel() reaches into it (#308); chat stops
        // between tokens through its upcalls.
        thread = mode == Mode.CHAT ? new ModelThread(name, destroy) : new ModelThread(name, destroy, this::cancelPooled, null);
        } finally { reportLoad(MemorySegment.NULL); }
    }

    /** Where this thread's next create reports the fraction loaded (fornax_llama_set_load_progress); NULL for nowhere. */
    private static void reportLoad(MemorySegment fraction) {
        try { n().setLoadProgress.invokeExact(fraction); } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /**
     * Stops the embed or rerank in progress within its batch (#308), from any thread: for this model's own thread,
     * and for {@link LlamaService#cancel()}, whose worker calls {@link #embedOn} directly. Nothing for chat.
     */
    void cancelPooled() { if (mode != Mode.CHAT && remote == null) pooledCancel(handle, 1); }

    /**
     * Clears an earlier call's cancel at the start of a pooled call, keeping this call's own: a cancel that lands
     * before the clear has already marked the call, and one after it sets the flag again.
     */
    private void startPooled(Call call) {
        pooledCancel(handle, 0);
        if (call.stopRequested()) pooledCancel(handle, 1);
    }

    private static void pooledCancel(MemorySegment h, int on) {
        try { n().cancel.invokeExact(h, on); } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /** Frees the native model, failed or not. One that can't be, as a wait in it fails, keeps what it holds, and has failed. */
    private void destroy(MemorySegment h) throws Throwable {
        if ((int) n().destroy.invokeExact(h) != DEAD) return;
        // its free failed part-way (a lost device): what is left is kept until the process ends, and the handle has failed
        failed(error());
        kept = true;
    }

    private static Worker workerFor(String ggufPath) { return workerFor(ggufPath, Worker.Options.DEFAULT); }

    private static Worker workerFor(String ggufPath, Worker.Options options) {
        return new Worker(workerName(ggufPath), options);
    }

    /** A worker's name: the file's name, or for a model reference its last segment ("Qwen3-4B-GGUF:Q4_K_M"). */
    private static String workerName(String ggufPath) {
        return ggufPath.substring(Math.max(ggufPath.lastIndexOf('/'), ggufPath.lastIndexOf(java.io.File.separatorChar)) + 1);
    }

    /**
     * {gguf, mmproj}: as given, or for a model reference or catalogue alias ({@link FornaxHub#isReference}), the
     * files {@link FornaxHub#fetch} finds or downloads. An alias brings its mmproj for {@link Mode#CHAT} unless one
     * was given.
     */
    private static String[] locate(String gguf, String mmproj, Mode mode) {
        return pick(gguf, mmproj, mode, ModelReferences.locate(gguf, ENGINE));
    }

    /** {@link #locate(String, String, Mode)} with the given hub; anything that isn't a GGUF model is refused before downloading. */
    static String[] locate(String gguf, String mmproj, Mode mode, FornaxHub hub) {
        return pick(gguf, mmproj, mode, ModelReferences.locate(gguf, ENGINE, hub));
    }

    private static String[] pick(String gguf, String mmproj, Mode mode, Optional<Map<String, Path>> fetched) {
        if (fetched.isEmpty()) return new String[]{gguf, mmproj};
        Map<String, Path> files = fetched.get();
        String mm = mmproj != null || mode != Mode.CHAT ? mmproj
                : files.containsKey("mmproj") ? files.get("mmproj").toString() : null;
        return new String[]{files.get("gguf").toString(), mm};
    }

    // TRANSCRIPTION: the speech recognition sets (Qwen3-ASR) are a GGUF and its mmproj; Whisper's, with no GGUF, are refused.
    // EMBEDDING: an embedding set (bge-m3) is one GGUF, loaded in Mode.EMBED (#671); RERANK, the reranker set
    // (qwen3-reranker-0.6b), one GGUF loaded in Mode.RERANK (#745).
    private static final ModelReferences.Engine ENGINE = new ModelReferences.Engine("LlamaModel",
            "language, vision, embedding, reranker and speech recognition models",
            Set.of(ModelSet.Kind.CHAT, ModelSet.Kind.VISION, ModelSet.Kind.EMBEDDING, ModelSet.Kind.RERANK,
                    ModelSet.Kind.TRANSCRIPTION),
            Set.of("gguf"), "a GGUF language model");

    /**
     * The model in a worker process of its own, behind the same API: chat, chatJson, extract, complete, streaming,
     * the async methods, cancel and close all work as in-process (and embed and rerank, for a model isolated in
     * {@link Mode#EMBED} or {@link Mode#RERANK}). A native crash fails the call in flight with a
     * {@link WorkerCrashedException}, and the next call restarts the worker and reloads the weights. Closing the model
     * stops its worker.
     */
    public static LlamaModel isolated(String ggufPath) { return isolated(ggufPath, null, -1, 8192); }

    /** {@link #isolated(String)} for weights Fornax knows by name, with their mmproj if they have one. */
    public static LlamaModel isolated(Weights w) { return isolated(w.model(), w.mmproj(), -1, 8192); }

    /** {@link #isolated(String)} with an mmproj (or null), GPU layers and context size, as the constructor takes them. */
    public static LlamaModel isolated(String ggufPath, String mmprojPath, int gpuLayers, int contextSize) {
        return new LlamaModel(ggufPath, mmprojPath, Mode.CHAT, gpuLayers, contextSize, workerFor(ggufPath), true);
    }

    /**
     * {@link #isolated(String)} with slots, as {@link #LlamaModel(String, int, int, int)}: the worker batches up to
     * {@code slots} requests at once, and they go to it together. A crash fails every request in flight.
     */
    public static LlamaModel isolated(String ggufPath, int gpuLayers, int contextSize, int slots) {
        return new LlamaModel(ggufPath, null, Mode.CHAT, gpuLayers, contextSize, workerFor(ggufPath), true, slots, true);
    }

    /** {@link #isolated(String)} loaded for chat, embeddings or reranking, as {@link #LlamaModel(String, int, int, Mode)}. */
    public static LlamaModel isolated(String ggufPath, int gpuLayers, int contextSize, Mode mode) {
        return new LlamaModel(ggufPath, null, mode, gpuLayers, contextSize, workerFor(ggufPath), true);
    }

    /**
     * {@link #isolated(Weights)} loaded for chat, embeddings or reranking, with {@link #defaultContext(Mode) the default
     * context}; for example
     * {@code LlamaModel.isolated(Weights.QWEN3_EMBEDDING_0_6B, Mode.EMBED)}. The mmproj is loaded only for CHAT.
     */
    public static LlamaModel isolated(Weights w, Mode mode) {
        return new LlamaModel(w.model(), mode == Mode.CHAT ? w.mmproj() : null, mode, -1, defaultContext(mode), workerFor(w.model()), true);
    }

    /**
     * The model in a worker you share among several models: they run in one process, so one crash takes them all
     * (each reloads on its next call), but they share one JVM's overhead. Closing the model frees it in the worker;
     * closing the worker is up to you.
     */
    public static LlamaModel isolated(Worker worker, String ggufPath, String mmprojPath, int gpuLayers, int contextSize) {
        return new LlamaModel(ggufPath, mmprojPath, Mode.CHAT, gpuLayers, contextSize, java.util.Objects.requireNonNull(worker), false);
    }

    /** {@link #isolated(Worker, String, String, int, int)} with slots, as {@link #isolated(String, int, int, int)}. */
    public static LlamaModel isolated(Worker worker, String ggufPath, int gpuLayers, int contextSize, int slots) {
        return new LlamaModel(ggufPath, null, Mode.CHAT, gpuLayers, contextSize, java.util.Objects.requireNonNull(worker), false, slots, true);
    }

    /** {@link #isolated(Worker, String, String, int, int)} loaded for chat, embeddings or reranking. */
    public static LlamaModel isolated(Worker worker, String ggufPath, int gpuLayers, int contextSize, Mode mode) {
        return new LlamaModel(ggufPath, null, mode, gpuLayers, contextSize, java.util.Objects.requireNonNull(worker), false);
    }

    /** In this JVM whatever fornax.isolation says: what a worker loads. */
    static LlamaModel inProcess(String ggufPath, String mmprojPath, Mode mode, int gpuLayers, int contextSize, int slots,
                                boolean fullWindowCache) {
        return new LlamaModel(ggufPath, mmprojPath, mode, gpuLayers, contextSize, null, false, slots, fullWindowCache);
    }

    /** Whether this model runs in a worker process. */
    public boolean isIsolated() { return remote != null; }

    /** The worker this model runs in, or null for one in-process. */
    public Worker worker() { return worker; }

    /** A call to the worker, with its pieces of text streamed to onPiece (if any) on the calling thread. */
    private byte[] remote(Call call, String method, byte[] args, Consumer<String> onPiece) {
        return remote.invoke(method, args, call, onPiece == null ? null : b -> onPiece.accept(LlamaService.decodeString(b)));
    }

    /** A vision language model and its mmproj, with 8192 tokens of context (images take their share of it). */
    public LlamaModel(String ggufPath, String mmprojPath) { this(ggufPath, mmprojPath, -1, 8192); }

    /** Weights Fornax knows by name, with their mmproj if they have one, and 8192 tokens of context. */
    public LlamaModel(Weights w) { this(w, -1, 8192); }

    public LlamaModel(Weights w, int gpuLayers, int contextSize) { this(w.model(), w.mmproj(), gpuLayers, contextSize); }

    /**
     * Weights Fornax knows by name, loaded for chat, embeddings or reranking, with {@link #defaultContext(Mode) the
     * default context}; for example {@code new LlamaModel(Weights.QWEN3_EMBEDDING_0_6B, Mode.EMBED)}.
     */
    public LlamaModel(Weights w, Mode mode) { this(w, -1, defaultContext(mode), mode); }

    /**
     * Weights Fornax knows by name, loaded for chat, embeddings or reranking. The mmproj (if the weights have one) is
     * loaded only for {@link Mode#CHAT}: EMBED and RERANK take no images. gpuLayers and contextSize are as in
     * {@link #LlamaModel(String, int, int, Mode)}.
     */
    public LlamaModel(Weights w, int gpuLayers, int contextSize, Mode mode) {
        this(w.model(), mode == Mode.CHAT ? w.mmproj() : null, mode, gpuLayers, contextSize, defaultWorker(w.model()), true);
    }

    /** Whether this model takes images: it was loaded with an mmproj that has a vision encoder. */
    public boolean supportsVision() { return vision; }

    /**
     * Whether this model takes {@link Audio}: it was loaded with an mmproj that has an audio encoder (Qwen3-ASR's has
     * no vision encoder, so such a model takes audio and no images).
     */
    public boolean supportsAudio() { return takesAudio; }

    /**
     * The sample rate this model's audio encoder takes, in Hz (16000 for Qwen3-ASR), or -1 when it takes no audio.
     * Audio at another rate is resampled to it, so this is only for a caller that wants to send it at that rate already.
     */
    public int audioSampleRate() { return audioRate; }

    /** What this model was loaded for. */
    public Mode mode() { return mode; }

    /**
     * About how much memory the KV cache of {@code contextTokens} tokens takes for this GGUF (F16 keys and values in
     * every layer, as llama.cpp's default), read from its header without loading it: what a model with slots adds,
     * {@code slots} times its context, besides its weights. Models whose layers are recurrent or share theirs take less.
     * A sliding-window model's is counted with its window cache as large as the context, as the constructors load it.
     * It loads the engine library in this JVM, as {@link #mediaMarker()} does, even when every model is isolated.
     * @throws IllegalStateException if the file can't be read as a GGUF
     */
    public static long kvCacheBytes(String ggufPath, int contextTokens) {
        return kvCacheBytes(ggufPath, contextTokens, 1, true);
    }

    /**
     * {@link #kvCacheBytes(String, int)} for a context of {@code contextTokens} that {@code sequences} share (a model's
     * slots, each with its share), loaded with or without {@code fullWindowCache}
     * ({@link #LlamaModel(String, String, int, int, int, boolean)}): without it, a sliding-window model's window layers
     * count each sequence's window (and a 512-token ubatch) rather than its context, where the header or the
     * architecture says which layers they are. The difference is what reusing a prompt's start costs such a model.
     * @throws IllegalStateException if the file can't be read as a GGUF
     */
    public static long kvCacheBytes(String ggufPath, int contextTokens, int sequences, boolean fullWindowCache) {
        return GgufHeaders.here().kvBytes(ggufPath, contextTokens, sequences, fullWindowCache);
    }

    /**
     * What the chat template in this GGUF can do beyond chat, as llama.cpp reads it from the header without loading the
     * model: {@code TOOLS} for a template with a tool-call format, {@code TOOLS} and {@code GENERIC_TOOLS} for one with
     * none (Fornax4j calls tools through its own format then), {@code THINKING} for one that can be told to think; none
     * for a file whose template can't be read. The reading a Fornax4j Server's {@code /v1/models} and
     * {@code Fornax.models()} add to a chat model that isn't the catalogue's ({@code LocalModels.traits}), for a caller
     * that lists GGUFs without a provider, as Fornax4j Studio's server does. Each file is read once until it changes;
     * with {@code -Dfornax.isolation=process} it is read in a helper process, else it loads the engine library in this
     * JVM.
     */
    public static Set<Capability> templateTraits(Path gguf) { return ChatTemplates.SHARED.traits(gguf); }

    /** How many requests run at once: more than 1 for a model loaded with slots, which batches them. */
    public int slots() { return slots; }

    /**
     * The length of one embedding (1024 for Qwen3-Embedding 0.6B, 768 for EmbeddingGemma 2). Only for a model loaded in
     * {@link Mode#EMBED}.
     */
    public int embeddingSize() {
        requireMode(Mode.EMBED, "embed");
        return embeddingSize;
    }

    /**
     * The marker {@link #complete(String, List, Options, Consumer)} replaces with an image (llama.cpp's default). It
     * loads the engine library in this JVM, even when every model is isolated.
     */
    public static String mediaMarker() {
        try { return NativeLibrary.string((MemorySegment) n().mediaMarker.invokeExact()); }
        catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    // ---- async: each call runs on this model's own platform thread (see ModelThread) ----
    //
    // A blocking call pins a virtual thread's carrier for the whole generation; these don't. Await the future from a
    // virtual thread and its carrier is free meanwhile. Cancelling the future (or orTimeout) stops the generation;
    // cancel() stops whichever call is running. Futures complete off the model's thread, so dependent stages never
    // hold up the next generation.

    /** {@link #chat(List, Options)}, on this model's thread. */
    public CompletableFuture<Result> chatAsync(List<Message> messages, Options o) {
        return thread.submit(c -> chatOn(c, messages, o, null));
    }

    /**
     * {@link #chat(List, Options, Consumer)}, on this model's thread, with each piece of text going to pieces through a
     * bounded buffer on the stream executor ({@link #streamOn}). A slow subscriber doesn't slow the generation; one
     * that falls a whole buffer behind stops it, and gets (as does the future) a {@link StreamOverflowException}.
     * Cancelling the subscription stops the generation, and the future completes with the text so far.
     */
    public CompletableFuture<Result> chatAsync(List<Message> messages, Options o, Flow.Subscriber<? super String> pieces) {
        return thread.<String, Result>submit((c, sink) -> chatOn(c, messages, o, sink), pieces);
    }

    /** A cold publisher of a chat reply's pieces: each subscription runs the chat once, as chatAsync with a subscriber does. */
    public Flow.Publisher<String> chatStream(List<Message> messages, Options o) {
        return thread.<String>publisher((c, sink) -> chatOn(c, messages, o, sink));
    }

    /** {@link #chatJson(String, Consumer)}, on this model's thread. */
    public CompletableFuture<String> chatJsonAsync(String requestJson) {
        return thread.submit(c -> chatJsonOn(c, requestJson, List.of(), List.of(), null));
    }

    /** {@link #chatJson(String, List, Consumer)}, on this model's thread. */
    public CompletableFuture<String> chatJsonAsync(String requestJson, List<Image> images) {
        return thread.submit(c -> chatJsonOn(c, requestJson, images, List.of(), null));
    }

    /** {@link #chatJson(String, List, Consumer)}, streaming the message's content to a subscriber as chatAsync does. */
    public CompletableFuture<String> chatJsonAsync(String requestJson, List<Image> images, Flow.Subscriber<? super String> content) {
        return thread.<String, String>submit((c, sink) -> chatJsonOn(c, requestJson, images, List.of(), sink), content);
    }

    /** {@link #chatJson(String, List, List, Consumer)}, on this model's thread. */
    public CompletableFuture<String> chatJsonAsync(String requestJson, List<Image> images, List<Audio> audio) {
        return thread.submit(c -> chatJsonOn(c, requestJson, images, audio, null));
    }

    /** {@link #chatJson(String, List, List, Consumer)}, streaming the message's content to a subscriber as chatAsync does. */
    public CompletableFuture<String> chatJsonAsync(String requestJson, List<Image> images, List<Audio> audio,
                                                   Flow.Subscriber<? super String> content) {
        return thread.<String, String>submit((c, sink) -> chatJsonOn(c, requestJson, images, audio, sink), content);
    }

    /** {@link #extract}, on this model's thread. */
    public CompletableFuture<String> extractAsync(List<Message> messages, String jsonSchema, Options o) {
        return thread.submit(c -> extractOn(c, messages, jsonSchema, o));
    }

    /** {@link #complete(String, List, Options, Consumer)}, on this model's thread. */
    public CompletableFuture<Result> completeAsync(String prompt, List<Image> images, Options o) {
        return thread.submit(c -> images.isEmpty() ? completeOn(c, prompt, o, null) : completeImages(c, prompt, images, o, null));
    }

    /** {@link #embed(List, EmbedOptions)}, on this model's thread. */
    public CompletableFuture<float[][]> embedAsync(List<String> texts, EmbedOptions o) {
        return thread.submit(c -> embedOn(c, texts, o).vectors());
    }

    /** {@link #rerank(String, List)}, on this model's thread. */
    public CompletableFuture<List<Scored>> rerankAsync(String query, List<String> documents) {
        return thread.submit(c -> rerankOn(c, query, documents).scores());
    }

    // ---- blocking: on the calling thread ----

    public Result chat(List<Message> messages, Options o) { return chat(messages, o, null); }

    /**
     * Formats with the model's own (Jinja) chat template, as {@link #chatJson} does, and generates. onPiece (optional)
     * streams the answer as it is produced; the model's reasoning, if it gives any, is kept out of it and comes back in
     * {@link Result#reasoning()} (see {@link #chat(List, Options, Consumer, Consumer)} to stream it too). A GGUF with
     * no chat template is formatted as ChatML. Messages with images or audio need a model loaded with an mmproj that
     * takes them, and the prompt token count includes their tokens. Audio is mixed to mono and resampled to
     * {@link #audioSampleRate()} first, and refused if that leaves fewer than two samples.
     */
    public Result chat(List<Message> messages, Options o, Consumer<String> onPiece) {
        return thread.run(c -> chatOn(c, messages, o, onPiece, null));
    }

    /**
     * {@link #chat(List, Options, Consumer)}, streaming the model's reasoning to onReasoning as it is produced, apart
     * from the answer, which goes to onPiece. Either may be null.
     */
    public Result chat(List<Message> messages, Options o, Consumer<String> onPiece, Consumer<String> onReasoning) {
        return thread.run(c -> chatOn(c, messages, o, onPiece, onReasoning));
    }

    Result chatOn(Call call, List<Message> messages, Options o, Consumer<String> onPiece) {
        return chatOn(call, messages, o, onPiece, null);
    }

    // Every chat is a chatJson request (the model's Jinja template and its parser), in process, batched or in a worker
    // alike. llama.cpp's built-in templates (llama_chat_apply_template) know only the model families they list and
    // leave reasoning in the text: they failed on Gemma 4 and Inkling, and leaked gpt-oss's analysis (fornax#163).
    Result chatOn(Call call, List<Message> messages, Options o, Consumer<String> onPiece, Consumer<String> onReasoning) {
        requireMode(Mode.CHAT, "chat");
        List<Image> images = new ArrayList<>();
        List<Audio> audio = new ArrayList<>();
        String request = ChatRequests.chat(messages, o, images, audio, onReasoning != null);
        return ChatRequests.result(chatJsonOn(call, request, images, audio, ChatRequests.demux(onPiece, onReasoning)));
    }

    /**
     * OpenAI-style chat with tool calling, using the model's own chat template and tool-call format
     * (the same templates and parsers as llama-server). Request and response are JSON:
     * <pre>
     * request:  {"messages": [...], "tools": [...], "tool_choice": "auto", "max_tokens": 512, "temperature": 0.7, "seed": 1}
     * response: {"message": {"role": "assistant", "content": "...", "reasoning_content": "...", "tool_calls": [...]},
     *            "finish_reason": "stop|length|tool_calls", "usage": {"prompt_tokens": n, "completion_tokens": n,
     *            "prompt_tokens_details": {"cached_tokens": n}}, "timings": {"cache_n": n, "prompt_n": n, "prompt_ms": ms,
     *            ..., "predicted_n": n, "predicted_ms": ms, ...}}
     * </pre>
     * Messages and tools use OpenAI's chat completions format. onContent (optional) streams the message content.
     * {@code timings} are llama-server's, which the engine measures as its slots do, so a server can pass them on
     * (fornax_llama.h lists them).
     * {@code cached_tokens} of the prompt's were kept from the model's (or slot's) last chat, whose prompt began the same
     * way, rather than read again: whole 512-token ubatches, so that the reply is the same to the last bit as a whole
     * read's. A kept start is its caller's: only a chat for the same caller keeps it (on Fornax4j Server, each caller a
     * plugin identifies, or else each API key, is a caller; calls from an application's own code are one caller), and
     * another caller's reads its prompt whole. A prompt with media, a recurrent or hybrid model's, and a sliding-window
     * model's loaded without its full window cache ({@link #LlamaModel(String, String, int, int, int, boolean)}) are read whole (0).
     *
     * <p>A model whose template has no tool-call format, which llama.cpp would drop the tools on, calls them through
     * Fornax4j's generic format ({@link GenericTools}): the answer is then streamed whole at the end, one tool is called
     * a turn, a {@code json_schema} with tools is refused, and a reply cut off before its call or answer is complete
     * fails rather than being returned: an {@code IllegalStateException}, as the engine's failures are, or a
     * {@code CancellationException} if {@link #cancel()} stopped it, as the JSON so far is no answer. Tools to a model
     * whose template can't be read are refused.
     */
    public String chatJson(String requestJson, Consumer<String> onContent) {
        return thread.run(c -> chatJsonOn(c, requestJson, List.of(), List.of(), onContent));
    }

    String chatJsonOn(Call call, String requestJson, List<Image> images, List<Audio> audio, Consumer<String> onContent) {
        return chatJsonOn(call, CallScope.token(), requestJson, images, audio, onContent);
    }

    /**
     * {@link #chatJsonOn(Call, String, List, List, Consumer)} for {@code caller}: the {@link CallScope} token of who the
     * chat is for ({@link CallScope#NONE} for no one), read where the call runs (a {@link ModelThread} binds its
     * caller's key there) or, in a worker, sent by the parent with the call. A kept prompt start is its caller's: the
     * engine keeps one only for a chat with the same caller as the chat that left it, in the model's one sequence or
     * in a slot, and no other caller's chat is given that slot for it (#1130).
     */
    String chatJsonOn(Call call, long caller, String requestJson, List<Image> images, List<Audio> audio,
                      Consumer<String> onContent) {
        requireMode(Mode.CHAT, "chat");
        // tools on a template with no tool-call format, which llama.cpp would drop: Fornax4j's generic format instead.
        // An isolated model's worker does this (LlamaService calls chatJsonOn there): reading the template loads the
        // engine library, which this JVM never does for one
        String generic = remote != null ? null
                : GenericTools.forModel(gguf.toString(), gguf, ChatTemplates.HERE, requestJson);
        if (generic != null) {
            if (!GenericTools.callsTools(requestJson)) return chatJsonOn(call, caller, generic, images, audio, onContent);
            String reply = chatJsonOn(call, caller, generic, images, audio, null);
            return GenericTools.reply(reply, onContent, call.stopRequested());
        }
        // before the engine: a schema past what its grammar takes would cost minutes there, or crash it (Schemas)
        Schemas.requireBuildableJson(requestJson, "the request");
        if (!audio.isEmpty()) {
            if (slots > 1) throw noBatchedAudio();
            requireAudio();
            // here, not in the worker: what goes to it is mono at the encoder's rate, a fraction of a stereo 48 kHz clip
            audio = audio.stream().map(a -> Audio.ofMono(pcm(a), audioRate)).toList();
        }
        if (remote != null) {
            byte[] args = LlamaService.chatJsonArgs(caller, requestJson, images, audio, onContent != null);
            return LlamaService.decodeString(remote(call, "chatJson", args, onContent));
        }
        if (batcher != null) {
            if (!images.isEmpty()) throw noBatchedImages();
            return batcher.run(call, () -> addJson(requestJson, caller), onContent);
        }
        if (!images.isEmpty() || !audio.isEmpty()) return chatJsonMedia(call, caller, requestJson, images, audio, onContent);
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(ADDRESS);
            MemorySegment cb = callback(a, call, onContent);
            int rc = (int) n().chatJson.invokeExact(handle, NativeLibrary.cString(a, requestJson), cb, MemorySegment.NULL, out, caller);
            return json(out, rc, call);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    /**
     * {@link #chatJson(String, Consumer)} with images. In a message's content array, {@code {"type": "image", "index": i}}
     * stands for {@code images.get(i)}; an OpenAI {@code {"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}}}
     * part works too. Add {@code "json_schema"} to the request to constrain the reply to a JSON schema:
     * <pre>
     * {"messages": [{"role": "user", "content": [{"type": "image", "index": 0}, {"type": "text", "text": "Read this invoice."}]}],
     *  "json_schema": {"type": "object", "properties": {"total": {"type": "number"}}, "required": ["total"]},
     *  "temperature": 0}
     * </pre>
     */
    public String chatJson(String requestJson, List<Image> images, Consumer<String> onContent) {
        return thread.run(c -> chatJsonOn(c, requestJson, images, List.of(), onContent));
    }

    /**
     * {@link #chatJson(String, List, Consumer)} with audio too, for a model whose mmproj has an audio encoder
     * ({@link #supportsAudio}). In a message's content array, {@code {"type": "audio", "index": i}} stands for
     * {@code audio.get(i)}, mixed to mono and resampled to {@link #audioSampleRate()}; an OpenAI
     * {@code {"type": "input_audio", "input_audio": {"data": "<base64>", "format": "wav"}}} part works too (WAV, MP3 or
     * FLAC, decoded and resampled by llama.cpp, as llama-mtmd-cli reads an audio file), and needs no list here. Either is
     * refused if it holds fewer than two samples at that rate:
     * <pre>
     * {"messages": [{"role": "user", "content": [{"type": "audio", "index": 0}, {"type": "text", "text": "Transcribe audio to text"}]}],
     *  "temperature": 0}
     * </pre>
     */
    public String chatJson(String requestJson, List<Image> images, List<Audio> audio, Consumer<String> onContent) {
        return thread.run(c -> chatJsonOn(c, requestJson, images, audio, onContent));
    }

    /** audio: mono at {@link #audioRate} already (chatJsonOn). */
    private String chatJsonMedia(Call call, long caller, String requestJson, List<Image> images, List<Audio> audio,
                                 Consumer<String> onContent) {
        if (!images.isEmpty()) requireVision();
        try (Arena a = Arena.ofConfined()) {
            NativeImages img = new NativeImages(a, images);
            NativeAudio snd = new NativeAudio(a, audio);
            MemorySegment out = a.allocate(ADDRESS);
            MemorySegment cb = callback(a, call, onContent);
            int rc = (int) n().chatJsonMedia.invokeExact(handle, NativeLibrary.cString(a, requestJson), img.rgb, img.widths, img.heights,
                    img.n, snd.pcm, snd.samples, snd.n, cb, MemorySegment.NULL, out, caller);
            return json(out, rc, call);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    /**
     * Each label's log-probability as the answer to each chat request, scored in one pass rather than sampled (#769). The
     * request and response are the shim's ({@code fornax_llama_decide_json}):
     * <pre>
     * request:  {"requests": [{"messages": [...]}, ...], "labels": ["bug", "feature", "question"], "shared_messages": 1}
     * response: {"decisions": [{"labels": [{"logprob": -0.1}, ...], "prompt_tokens": n}, ...],
     *            "usage": {"prompt_tokens": n, "label_tokens": n}, "ends_with_turn_end": true}
     * </pre>
     * Each label is scored with the token its turn ends with, so labels that share a beginning stand apart; each request's
     * first {@code shared_messages} messages are evaluated apart from the rest, and kept from the request before where
     * they are the same. Images as {@link #chatJson(String, List, Consumer)}'s.
     *
     * @throws IllegalArgumentException for labels or requests the shim refuses (fewer than 2 or more than 64 labels, one
     *         given twice or longer than 64 tokens, a prompt and label past the context), before anything is computed
     *         for the request refused (the labels, before any is)
     * @throws CancellationException if {@link #cancel()} stopped it
     * @throws IllegalStateException for a model loaded with slots, which can't decide yet
     */
    public String decideJson(String requestJson, List<Image> images) {
        return thread.run(c -> decideJsonOn(c, requestJson, images));
    }

    String decideJsonOn(Call call, String requestJson, List<Image> images) {
        requireMode(Mode.CHAT, "decide");
        if (remote != null) return LlamaService.decodeString(remote(call, "decide", LlamaService.decideArgs(requestJson, images), null));
        if (batcher != null) throw new IllegalStateException("a model loaded with slots can't decide yet: load it with one slot");
        if (!images.isEmpty()) requireVision();
        try (Arena a = Arena.ofConfined()) {
            NativeImages img = new NativeImages(a, images);
            MemorySegment out = a.allocate(ADDRESS);
            MemorySegment cb = callback(a, call, null);
            int rc = (int) n().decideJson.invokeExact(handle, NativeLibrary.cString(a, requestJson), img.rgb, img.widths, img.heights,
                    img.n, cb, MemorySegment.NULL, out);
            if (rc == DECIDE_REFUSED || rc == CANCELLED) {
                String message = error();
                MemorySegment r = out.get(ADDRESS, 0);
                if (!r.equals(MemorySegment.NULL)) n().free.invokeExact(r);
                call.rethrow();
                if (rc == CANCELLED) throw new CancellationException("decide was cancelled");
                throw new IllegalArgumentException(message);
            }
            return json(out, rc, call, "decide");
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    /** The shim's code for a decide request it refuses before computing anything (fornax_llama_decide_json). */
    private static final int DECIDE_REFUSED = 2;

    /** One channel at the encoder's rate: mixed down first, so only one channel is resampled. */
    private float[] pcm(Audio a) {
        return pcm(a, audioRate);
    }

    /** a mixed to mono, then resampled to rate (as the shim takes audio: mtmd doesn't resample raw PCM). */
    static float[] pcm(Audio a, int rate) {
        float[] mono = a.mono();
        return Audio.requireSound(a.sampleRate() == rate ? mono : Audio.resample(mono, a.sampleRate(), rate));
    }

    private void requireAudio() {
        if (!takesAudio)
            throw new IllegalStateException(vision ? "this model takes no audio: its mmproj has no audio encoder"
                    : "this model takes no audio: load it with an mmproj that has an audio encoder");
    }

    /**
     * Structured extraction: the reply to messages (with or without images), constrained to a JSON schema, as JSON
     * text; for example an invoice's vendor, date, total and line items from a picture of it. Reasoning, for a model
     * that thinks, is left out. Parse the result with any JSON library, or {@link Json#parse}.
     * @param jsonSchema a JSON Schema document, such as {@code {"type": "object", "properties": {...}, "required": [...]}}
     * @throws IllegalStateException if the reply ran out of tokens before the JSON was complete
     * @throws CancellationException if {@link #cancel()} stopped it: unlike chat, the text so far is no use here,
     *         because it is JSON cut off part way (and the engine still reports it as finished)
     */
    public String extract(List<Message> messages, String jsonSchema, Options o) {
        return thread.run(c -> extractOn(c, messages, jsonSchema, o));
    }

    private String extractOn(Call call, List<Message> messages, String jsonSchema, Options o) {
        List<Image> images = new ArrayList<>();
        List<Audio> audio = new ArrayList<>();
        String request = ChatRequests.extract(messages, jsonSchema, o, images, audio);
        Object response = Json.parse(chatJsonOn(call, request, images, audio, null));
        if (call.stopRequested()) throw new CancellationException("extract was cancelled");
        Object finish = Json.get(response, "finish_reason");
        if (!"stop".equals(finish)) throw new IllegalStateException("the reply was cut off (" + finish + "); raise maxTokens");
        return Json.get(response, "message", "content") instanceof String s ? s : "";
    }

    /**
     * Raw completion of an already-formatted prompt with images: the prompt holds {@link #mediaMarker()} once for each
     * image, in order, where the model's own image tokens go. Needs a model loaded with its mmproj, and takes images
     * only: audio goes through {@link #chat} or {@link #chatJson(String, List, List, Consumer)}, and a model whose
     * mmproj has no vision encoder (Qwen3-ASR's) refuses images here as there.
     */
    public Result complete(String prompt, List<Image> images, Options o, Consumer<String> onPiece) {
        return thread.run(c -> images.isEmpty() ? completeOn(c, prompt, o, onPiece) : completeImages(c, prompt, images, o, onPiece));
    }

    Result completeImages(Call call, String prompt, List<Image> images, Options o, Consumer<String> onPiece) {
        requireMode(Mode.CHAT, "complete");
        if (remote != null) return completeRemote(call, prompt, images, o, onPiece);
        if (batcher != null) throw noBatchedImages();
        requireVision();
        try (Arena a = Arena.ofConfined()) {
            NativeImages img = new NativeImages(a, images);
            Out out = new Out(a);
            MemorySegment cb = callback(a, call, onPiece);
            int rc = (int) n().completeImages.invokeExact(handle, NativeLibrary.cString(a, prompt), img.rgb, img.widths, img.heights, img.n,
                    o.maxTokens(), o.temperature(), o.topP(), o.minP(), o.seed(), cb, MemorySegment.NULL,
                    out.text, out.nPrompt, out.nGen);
            return out.result(rc, call);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    private void requireVision() {
        if (!vision)
            throw new IllegalStateException(takesAudio ? "this model takes no images: its mmproj has no vision encoder"
                    : "this model takes no images: load it with its mmproj");
    }

    /** Images as the shim takes them: parallel arrays of RGB pointers, widths and heights. */
    private static final class NativeImages {
        final MemorySegment rgb, widths, heights;
        final int n;

        NativeImages(Arena a, List<Image> images) {
            n = images.size();
            rgb = a.allocate(ADDRESS, Math.max(1, n));
            widths = a.allocate(JAVA_INT, Math.max(1, n));
            heights = a.allocate(JAVA_INT, Math.max(1, n));
            for (int i = 0; i < n; i++) {
                Image img = images.get(i);
                rgb.setAtIndex(ADDRESS, i, a.allocateFrom(JAVA_BYTE, img.rgb()));
                widths.setAtIndex(JAVA_INT, i, img.width());
                heights.setAtIndex(JAVA_INT, i, img.height());
            }
        }
    }

    /** Audio as the shim takes it: parallel arrays of float PCM pointers and sample counts (the left side: mono already). */
    private static final class NativeAudio {
        final MemorySegment pcm, samples;
        final int n;

        NativeAudio(Arena a, List<Audio> audio) {
            n = audio.size();
            pcm = a.allocate(ADDRESS, Math.max(1, n));
            samples = a.allocate(JAVA_INT, Math.max(1, n));
            for (int i = 0; i < n; i++) {
                float[] mono = Audio.requireSound(audio.get(i).left());
                pcm.setAtIndex(ADDRESS, i, a.allocateFrom(JAVA_FLOAT, mono));
                samples.setAtIndex(JAVA_INT, i, mono.length);
            }
        }
    }

    /** Raw completion of an already-formatted prompt. */
    public Result complete(String prompt, Options o, Consumer<String> onPiece) {
        return thread.run(c -> completeOn(c, prompt, o, onPiece));
    }

    Result completeOn(Call call, String prompt, Options o, Consumer<String> onPiece) {
        requireMode(Mode.CHAT, "complete");
        if (remote != null) return completeRemote(call, prompt, List.of(), o, onPiece);
        if (batcher != null) return rawResult(batcher.run(call, () -> addRaw(prompt, o), onPiece));
        try (Arena a = Arena.ofConfined()) {
            Out out = new Out(a);
            MemorySegment cb = callback(a, call, onPiece);
            int rc = (int) n().complete.invokeExact(handle, NativeLibrary.cString(a, prompt), o.maxTokens(), o.temperature(),
                    o.topP(), o.minP(), o.seed(), cb, MemorySegment.NULL, out.text, out.nPrompt, out.nGen);
            return out.result(rc, call);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    private Result completeRemote(Call call, String prompt, List<Image> images, Options o, Consumer<String> onPiece) {
        return LlamaService.decodeResult(remote(call, "complete", LlamaService.completeArgs(prompt, images, o, onPiece != null), onPiece));
    }

    // ---- embeddings and reranking (Mode.EMBED, Mode.RERANK) ----

    /** {@link #embed(List, EmbedOptions)} with the defaults: no prefix, normalised. */
    public float[][] embed(List<String> texts) { return embed(texts, EmbedOptions.DEFAULT); }

    /**
     * The context's size now, in tokens: in EMBED and RERANK it starts small and grows to fit what it's given (up to
     * the contextSize it was loaded with). In process only; for tests.
     */
    int contextNow() {
        if (remote != null) throw new UnsupportedOperationException("contextNow is in process only");
        return thread.run(c -> {
            try { return (int) n().nCtxSlot.invokeExact(handle); } catch (Throwable t) { throw new RuntimeException(t); }
        });
    }

    /** One text's embedding, normalised. */
    public float[] embed(String text) { return embed(List.of(text))[0]; }

    /**
     * Embeds texts, one vector of {@link #embeddingSize()} floats each, in order; L2-normalised unless
     * {@code o.normalize()} is false. Texts go through the model several at a time, each as its own sequence, as
     * llama-embedding runs them. Text isn't parsed for special tokens. A text longer than the context fails
     * (split it first). {@link #cancel()} stops it with a {@link CancellationException}: on CPU within the batch being
     * computed, on a GPU after it.
     */
    public float[][] embed(List<String> texts, EmbedOptions o) { return embeddings(texts, o).vectors(); }

    /** {@link #embed(List, EmbedOptions)}, with the tokens the texts took. */
    public Embeddings embeddings(List<String> texts, EmbedOptions o) {
        return thread.run(c -> embedOn(c, texts, o));
    }

    Embeddings embedOn(Call call, List<String> texts, EmbedOptions o) {
        requireMode(Mode.EMBED, "embed");
        int n = texts.size(), dim = embeddingSize;
        if (n == 0) return new Embeddings(new float[0][], 0);
        if (remote != null) return LlamaService.decodeEmbeddings(remote(call, "embed", LlamaService.embedArgs(texts, o), null));
        try (Arena a = Arena.ofConfined()) {
            MemorySegment in = strings(a, texts, o.prefix());
            MemorySegment out = a.allocate(JAVA_FLOAT, (long) n * dim);
            MemorySegment counts = a.allocate(JAVA_INT, n);
            MemorySegment cb = callback(a, call, null);
            startPooled(call);
            int rc = (int) n().embed.invokeExact(handle, in, n, o.normalize() ? 1 : 0, out, counts, cb, MemorySegment.NULL);
            pooledResult(rc, call, "embed");
            float[][] v = new float[n][];
            for (int i = 0; i < n; i++) v[i] = out.asSlice((long) i * dim * Float.BYTES, (long) dim * Float.BYTES).toArray(JAVA_FLOAT);
            int tokens = 0;
            for (int t : counts.toArray(JAVA_INT)) tokens += t;
            return new Embeddings(v, tokens);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    /**
     * Scores how well each document answers the query, as llama-server's /rerank does (the GGUF's own rerank prompt),
     * best first; {@link Scored#index()} is the document's position in documents. For Qwen3-Reranker a score is the
     * probability, 0 to 1, that the document answers the query. {@link #cancel()} stops it with a
     * {@link CancellationException}: on CPU within the batch being computed, on a GPU after it. A query too long for the
     * context with the rerank prompt around it, whatever the document, is an {@link IllegalStateException} whose message
     * (after the code) starts {@code "query has "}, without tokenizing each document; a pair too long for it, one naming
     * the document's input; either before any pair is scored.
     */
    public List<Scored> rerank(String query, List<String> documents) { return reranking(query, documents).scores(); }

    /** {@link #rerank}, with the tokens the pairs took, as {@link #embeddings} gives an embedding's. */
    public Reranking reranking(String query, List<String> documents) {
        return thread.run(c -> rerankOn(c, query, documents));
    }

    Reranking rerankOn(Call call, String query, List<String> documents) {
        requireMode(Mode.RERANK, "rerank");
        int n = documents.size();
        if (n == 0) return new Reranking(List.of(), 0);
        if (remote != null) return LlamaService.decodeReranking(remote(call, "rerank", LlamaService.rerankArgs(query, documents), null));
        try (Arena a = Arena.ofConfined()) {
            MemorySegment docs = strings(a, documents, null);
            MemorySegment out = a.allocate(JAVA_FLOAT, n);
            MemorySegment counts = a.allocate(JAVA_INT, n);
            MemorySegment cb = callback(a, call, null);
            startPooled(call);
            int rc = (int) n().rerank.invokeExact(handle, NativeLibrary.cString(a, query), docs, n, out, counts, cb, MemorySegment.NULL);
            pooledResult(rc, call, "rerank");
            int tokens = 0;
            for (int t : counts.toArray(JAVA_INT)) tokens += t;
            return new Reranking(Vectors.rank(out.toArray(JAVA_FLOAT)), tokens);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { SINK.remove(); }
    }

    /** Strings as a C array, each with prefix (if any) before it. */
    private static MemorySegment strings(Arena a, List<String> texts, String prefix) {
        MemorySegment arr = a.allocate(ADDRESS, texts.size());
        for (int i = 0; i < texts.size(); i++) {
            String t = Objects.requireNonNull(texts.get(i), "text " + i);
            arr.setAtIndex(ADDRESS, i, NativeLibrary.cString(a, prefix == null ? t : prefix + t));
        }
        return arr;
    }

    private void pooledResult(int rc, Call call, String what) {
        if (rc == DEAD) throw callFailed(what, rc);   // before a callback's exception, which mustn't hide it
        call.rethrow();
        if (rc == CANCELLED && call.stopRequested()) throw new CancellationException(what + " was cancelled");
        if (rc != 0) throw callFailed(what, rc);
    }

    private void requireMode(Mode needed, String what) {
        if (mode != needed)
            throw new IllegalStateException("this model was loaded for " + mode + ", so it can't " + what
                    + ": load it with Mode." + needed);
    }

    /** Always an upcall, even with no consumer, so that cancel() reaches every call. */
    private static MemorySegment callback(Arena a, Call call, Consumer<String> onPiece) {
        SINK.set(new Sink(call, onPiece));
        return NativeLibrary.linker().upcallStub(ON_TOKEN, TOKEN_CB, a);
    }

    /** A chatJson reply: freed, then the callback's exception if one threw, then the engine's error. */
    private String json(MemorySegment out, int rc, Call call) throws Throwable { return json(out, rc, call, "chat"); }

    /** {@link #json(MemorySegment, int, Call)}, its failure naming {@code what} failed ("chat", "decide"). */
    private String json(MemorySegment out, int rc, Call call, String what) throws Throwable {
        MemorySegment r = out.get(ADDRESS, 0);
        String json = NativeLibrary.string(r);
        if (!r.equals(MemorySegment.NULL)) n().free.invokeExact(r);
        if (rc == DEAD) throw callFailed(what, rc);   // before a callback's exception, which mustn't hide it
        call.rethrow();
        if (rc != 0) throw callFailed(what, rc);
        return json;
    }

    private final class Out {
        final MemorySegment text, nPrompt, nGen;
        Out(Arena a) { text = a.allocate(ADDRESS); nPrompt = a.allocate(JAVA_INT); nGen = a.allocate(JAVA_INT); }

        Result result(int rc, Call call) throws Throwable {
            MemorySegment t = text.get(ADDRESS, 0);
            String s = NativeLibrary.string(t);
            if (!t.equals(MemorySegment.NULL)) n().free.invokeExact(t);
            if (rc == DEAD) throw callFailed("generation", rc);   // before a callback's exception, which mustn't hide it
            call.rethrow();
            if (rc != 0) throw callFailed("generation", rc);
            return new Result(s, nPrompt.get(JAVA_INT, 0), nGen.get(JAVA_INT, 0));
        }
    }

    // ---- a model with slots: requests go to the batch loop (Batcher), which adds them on its own thread ----

    private static IllegalStateException noBatchedImages() {
        return new IllegalStateException("images aren't batched yet: load a model without slots for images");
    }

    private static IllegalStateException noBatchedAudio() {
        return new IllegalStateException("audio isn't batched yet: load a model without slots for audio");
    }

    /** caller: who it is for ({@link #chatJsonOn(Call, long, String, List, List, Consumer)}), read before the loop's thread runs this. */
    private int addJson(String requestJson, long caller) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment seq = a.allocate(JAVA_INT);
            return added((int) n().batchAddJson.invokeExact(handle, NativeLibrary.cString(a, requestJson), seq, caller), seq);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    private int addRaw(String prompt, Options o) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment seq = a.allocate(JAVA_INT);
            return added((int) n().batchAddRaw.invokeExact(handle, NativeLibrary.cString(a, prompt), o.maxTokens(), o.temperature(),
                    o.topP(), o.minP(), o.seed(), seq), seq);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    private int added(int rc, MemorySegment seq) {
        if (rc != 0) throw callFailed("chat", rc);
        return seq.get(JAVA_INT, 0);
    }

    /** A raw prompt's response ({"text", "usage"}) as a Result. */
    private static Result rawResult(String json) {
        Object r = Json.parse(json);
        return new Result(Json.get(r, "text") instanceof String t ? t : "",
                ((Number) Json.get(r, "usage", "prompt_tokens")).intValue(),
                ((Number) Json.get(r, "usage", "completion_tokens")).intValue());
    }

    /** A batched handle's slots, as the {@link Batcher} drives them. Used only from the batch loop's thread. */
    private static final class NativeSlots implements Batcher.Engine, AutoCloseable {
        private static final FunctionDescriptor PIECE_CB = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS);
        private static final FunctionDescriptor DONE_CB = FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS);
        private static final MethodHandle ON_PIECE, ON_DONE;
        static {
            try {
                var l = MethodHandles.lookup();
                ON_PIECE = l.findStatic(NativeSlots.class, "onPiece",
                        MethodType.methodType(int.class, int.class, MemorySegment.class, long.class, MemorySegment.class));
                ON_DONE = l.findStatic(NativeSlots.class, "onDone",
                        MethodType.methodType(void.class, int.class, int.class, MemorySegment.class, MemorySegment.class));
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
        /** The step in progress's events: the upcalls run on the loop's thread, inside its step. */
        private static final ThreadLocal<Batcher.Events> EVENTS = new ThreadLocal<>();

        private final MemorySegment handle;
        private final Arena arena = Arena.ofShared();
        private final MemorySegment piece, done;

        private final Consumer<String> onFailed;

        NativeSlots(MemorySegment handle, Consumer<String> onFailed) {
            this.handle = handle;
            this.onFailed = onFailed;
            piece = NativeLibrary.linker().upcallStub(ON_PIECE, PIECE_CB, arena);
            done = NativeLibrary.linker().upcallStub(ON_DONE, DONE_CB, arena);
        }

        @Override public void cancel(int seq) {
            try { n().batchCancel.invokeExact(handle, seq); } catch (Throwable t) { throw new RuntimeException(t); }
        }

        @Override public void failed(String message) { onFailed.accept(message); }

        /** A decode that fails has already failed its requests through done; the loop carries on with the rest. */
        @Override public void step(Batcher.Events events) {
            EVENTS.set(events);
            try {
                int busy = (int) n().batchStep.invokeExact(handle, piece, done, MemorySegment.NULL);
                // A computation failed part-way: every busy request has had done with 17. The model refuses every request
                // from now on, so the loop ends, failing those queued with the same exception, which a pool knows.
                if (busy == -DEAD) {
                    String message = error();
                    failed(message);
                    throw failure("chat", DEAD, message);
                }
                // the decode failed, or the step threw (-7, which fails every busy request): they have had done with the
                // error, and the model goes on
                if (busy < 0) return;
            } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
            finally { EVENTS.remove(); }
        }

        /** Nothing may escape an upcall (see onToken). */
        private static int onPiece(int seq, MemorySegment text, long n, MemorySegment user) {
            try {
                Batcher.Events e = EVENTS.get();
                return e == null || e.piece(seq, NativeLibrary.string(text, n)) ? 1 : 0;
            } catch (Throwable t) {
                return 1;
            }
        }

        private static void onDone(int seq, int rc, MemorySegment response, MemorySegment user) {
            try {
                Batcher.Events e = EVENTS.get();
                if (e != null) e.done(seq, rc, NativeLibrary.string(response));
            } catch (Throwable ignored) {
                // the request's future is completed by done; nothing else can be done here
            }
        }

        @Override public void close() { arena.close(); }
    }

    private static String error() {
        try { return NativeLibrary.string((MemorySegment) n().lastError.invokeExact()); }
        catch (Throwable t) { return t.toString(); }
    }

    /**
     * Frees the weights. Idempotent, and safe while a call is in flight on another thread: it cancels that call,
     * fails queued async calls with a CancellationException, waits for the call to return, then frees them.
     * @throws IllegalStateException if called from inside one of this model's own callbacks
     */
    @Override public void close() { thread.close(); }
}
