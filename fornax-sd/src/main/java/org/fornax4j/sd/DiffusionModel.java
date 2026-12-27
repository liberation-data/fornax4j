package org.fornax4j.sd;

import org.fornax4j.NativeLibrary;
import org.fornax4j.Audio;
import org.fornax4j.Call;
import org.fornax4j.FailableModel;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.GpuWork;
import org.fornax4j.GreyLevels;
import org.fornax4j.ModelThread;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelSet;

import java.awt.image.BufferedImage;
import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static java.lang.foreign.ValueLayout.*;

/**
 * An in-process image (and video) diffusion model backed by stable-diffusion.cpp: SD 1.x/2.x/XL/3, FLUX.1/2,
 * Qwen-Image, Wan, LTX and more. Weights load in the constructor and stay resident across calls.
 *
 * <p>Threads: calls run one at a time, in arrival order, from any thread. {@link #generate} and
 * {@link #generateVideo} run on the calling thread; {@link #generateAsync} and {@link #generateVideoAsync} run on
 * this model's own platform thread and return a {@link CompletableFuture}, so a virtual thread awaiting one doesn't pin
 * its carrier. {@link #cancel()} stops a run between steps (it then throws a {@link CancellationException}), and
 * {@link #close()} is safe from any thread. The log and progress sinks are process-wide, and run on the generating
 * thread.
 *
 * <p>A run whose computation failed part-way (a GPU fault, a lost device) throws a
 * {@link org.fornax4j.ModelFailedException}, and so does every later one, at once: close the model and
 * load it again, or restart when its message says to ({@link #failed()}, as every engine's models do).
 */
public final class DiffusionModel implements FailableModel, GpuWork {

    /**
     * Context-level options: model paths and runtime flags (keys from docs/guides/c_api.md). A path option (a key
     * ending in {@code _path}) may be a model reference instead ({@code city96/FLUX.1-dev-gguf:Q4_K_S}), downloaded when
     * the model loads; {@link Builder#model} sets every path from a catalogue set.
     */
    public record Config(Map<String, Object> options) {
        /**
         * {@code tensor_type_rules} that widened the bf16 tensors of ComfyUI's int8 LTX checkpoints (about 0.9 GB) to f32
         * at load, for Vulkan drivers without bf16. Not needed since Fornax's stable-diffusion.cpp includes
         * leejet/stable-diffusion.cpp#2432 (0.3.0), and no longer set by {@link Builder#model}.
         * @deprecated not needed; it only costs memory
         */
        @Deprecated(since = "0.3.0", forRemoval = true)
        public static final String LTX_BF16_TO_F32 = ".*\\.bias=f32,.*_norm\\.weight=f32,.*to_gate_logits\\.weight=f32,"
                + ".*adaln_single.*\\.weight=f32,.*(patchify_proj|proj_out)\\.weight=f32,"
                + ".*(learnable_registers|keyframes_abs_pos_embedding)=f32";

        static final ModelReferences.Engine SET = new ModelReferences.Engine("DiffusionModel", "image and video models",
                Set.of(ModelSet.Kind.IMAGE, ModelSet.Kind.VIDEO), Set.of(), "an image or video set");
        static final ModelReferences.Engine FILE = new ModelReferences.Engine("DiffusionModel",
                "one file per path option (Config.builder().model(name) takes a whole set)", Set.of(), Set.of("gguf", "model"), "a model file");

        /** Each sd.cpp context option a catalogue role sets. The latent upscaler isn't one: it is a request's {@code hires.model_path}. */
        static final Map<String, String> ROLE_OPTIONS = Map.of("diffusion_model", "diffusion_model_path", "vae", "vae_path",
                "llm", "llm_path", "audio_vae", "audio_vae_path");

        public static Builder builder() { return new Builder(); }

        /** The options with every path option that is a model reference replaced by its file, downloaded if missing. */
        Map<String, Object> resolved() { return resolved(null); }

        /** {@link #resolved()} with the given hub, or null for the standard one (built only for a reference). */
        Map<String, Object> resolved(FornaxHub hub) {
            List<String> paths = options.entrySet().stream().filter(Config::isPathOption).map(e -> (String) e.getValue()).toList();
            for (String p : paths) {   // every one refused before any download
                if (hub == null) ModelReferences.check(p, FILE);
                else ModelReferences.check(p, FILE, hub);
            }
            Map<String, Object> out = new LinkedHashMap<>(options);
            for (var e : options.entrySet()) {
                if (!isPathOption(e)) continue;
                String v = (String) e.getValue();
                out.put(e.getKey(), hub == null ? ModelReferences.path(v, FILE) : ModelReferences.path(v, FILE, hub));
            }
            return out;
        }

        private static boolean isPathOption(Map.Entry<String, Object> e) {
            return e.getKey().endsWith("_path") && e.getValue() instanceof String v && !v.isBlank();
        }

        public static final class Builder {
            private final Map<String, Object> o = new LinkedHashMap<>();

            /**
             * Every model path of the catalogue set with this name ({@code "flux2-klein"}, {@code "qwen-image"},
             * {@code "ltx-2.5-distilled"}), downloading what's missing now. Options set after this override it.
             *
             * @throws IllegalArgumentException for a name that isn't an image or video set, before any download
             */
            public Builder model(String name) { return model(name, null); }

            /** {@link #model(String)} with the given hub, or null for the standard one. */
            Builder model(String name, FornaxHub hub) {
                Map<String, Path> files = hub == null ? ModelReferences.set(name, SET, "stable-diffusion.cpp")
                        : ModelReferences.set(name, SET, "stable-diffusion.cpp", hub);
                files.forEach((role, file) -> { if (ROLE_OPTIONS.containsKey(role)) o.put(ROLE_OPTIONS.get(role), file.toString()); });
                return this;
            }

            public Builder diffusionModel(String p) { o.put("diffusion_model_path", p); return this; }
            public Builder vae(String p) { o.put("vae_path", p); return this; }
            public Builder llm(String p) { o.put("llm_path", p); return this; }
            /**
             * A ControlNet model, used by requests with a {@link Request#controlImage()}. FLUX.1 Controls and Flex.2
             * take the control image natively and need none.
             */
            public Builder controlNet(String p) { o.put("control_net_path", p); return this; }
            public Builder set(String key, Object value) { o.put(key, value); return this; }
            public Config build() { return new Config(Map.copyOf(o)); }
        }
    }

    /**
     * A LoRA adapter applied to one request, at {@code weight} (1 is full strength; negative weights subtract it).
     *
     * <p>stable-diffusion.cpp reads LoRAs in the common formats (kohya / sd-scripts, diffusers / PEFT, ai-toolkit) and
     * maps their tensor names onto the loaded model's family, so a LoRA works with the family it was trained for: SD
     * 1.x/2.x/XL/3, FLUX.1, FLUX.2 (klein included), Qwen-Image and Qwen-Image-Edit, Z-Image, Wan and others. Fornax
     * has rendered with one on FLUX.2 [klein] base 4B, and compiled the Qwen-Image-Edit Lightning recipe. A LoRA
     * for another family fails or has no effect, so check what it was trained on.
     *
     * <p>The engine applies a LoRA to the diffusion model, the text encoder or both, whichever it has tensors for.
     * How it is applied (merged into the weights, or at run time) is the context option {@code lora_apply_mode}:
     * {@code auto} (the default), {@code merge} or {@code forward} (named {@code immediately} and {@code at_runtime}
     * before sd.cpp's #2559, which still accepts them).
     */
    public record Lora(Path file, float weight) {
        public Lora {
            Objects.requireNonNull(file, "file");
            if (!Float.isFinite(weight)) throw new IllegalArgumentException("LoRA weight must be finite, was " + weight);
        }

        public Lora(Path file) { this(file, 1f); }
    }

    /**
     * Per-request options.
     *
     * <ul>
     *   <li>{@code refImages}: reference images, for models that edit or compose from them (FLUX.2, Qwen-Image-Edit,
     *       FLUX.1 Kontext).</li>
     *   <li>{@code initImage} and {@code strength} (img2img): start from this image instead of noise. {@code strength}
     *       is how much of the schedule is re-run, from 0 (keep the image) to 1 (ignore it); {@code null} means the
     *       engine's 0.75. The image is fitted to {@code width} x {@code height}.</li>
     *   <li>{@code maskImage} (inpainting): only the white parts of the init image are repainted. It needs an init
     *       image of the same size. Any model can inpaint this way (the mask limits the denoising); dedicated inpaint
     *       models (SD inpaint, FLUX.1 Fill) also get the masked image as conditioning.</li>
     *   <li>{@code controlImage} and {@code controlStrength}: a ControlNet hint (edges, depth, pose), with
     *       {@link Config.Builder#controlNet(String)}, fitted to {@code width} x {@code height}. {@code null} strength
     *       means the engine's 0.9. Models that take the hint natively (FLUX.1 Controls, Flex.2) ignore the
     *       strength.</li>
     *   <li>{@code loras}: LoRA adapters for this request.</li>
     *   <li>{@code extra}: any other stable-diffusion.cpp image option, under its own key.</li>
     * </ul>
     *
     * Settings the engine would silently ignore are refused when the request is generated: a strength or mask
     * without an init image, a control strength without a control image, or an option with its own field set in
     * {@code extra} instead.
     *
     * <p>A prompt may not name a file: stable-diffusion.cpp's {@code <image:PATH>} and {@code <embedding:PATH>} are
     * refused (with an {@code IllegalArgumentException}), as a prompt may come from anywhere. Give images as images. The
     * engine may open only the model's own files, and the LoRAs and upscaler of the request. A prompt, and a
     * {@code negative_prompt} in {@code extra}, may be at most {@link Requests#MAX_IMAGE_PROMPT} characters long.
     */
    public record Request(String prompt, int width, int height, int steps, double cfg, long seed,
                          List<BufferedImage> refImages, Map<String, Object> extra,
                          BufferedImage initImage, Double strength, BufferedImage maskImage,
                          BufferedImage controlImage, Double controlStrength, List<Lora> loras) {
        public Request {
            FileAccess.checkText("prompt", prompt);
            checkPrompt("prompt", prompt);
            refImages = refImages == null ? List.of() : List.copyOf(refImages);
            extra = extra == null ? Map.of() : Map.copyOf(extra);
            loras = loras == null ? List.of() : List.copyOf(loras);
            if (strength != null && !(strength >= 0 && strength <= 1))
                throw new IllegalArgumentException("strength must be between 0 and 1, was " + strength);
            if (controlStrength != null && !(controlStrength >= 0 && Double.isFinite(controlStrength)))
                throw new IllegalArgumentException("controlStrength must be finite and at least 0, was " + controlStrength);
        }

        public Request(String prompt, int width, int height, int steps, double cfg, long seed,
                       List<BufferedImage> refImages, Map<String, Object> extra) {
            this(prompt, width, height, steps, cfg, seed, refImages, extra, null, null, null, null, null, List.of());
        }

        public Request(String prompt, int width, int height, int steps, double cfg, long seed) {
            this(prompt, width, height, steps, cfg, seed, List.of(), Map.of());
        }

        /** This request with another prompt (a prompt upsampler's caption), checked as the constructor checks one. */
        public Request withPrompt(String p) { return new Request(p, width, height, steps, cfg, seed, refImages, extra, initImage, strength, maskImage, controlImage, controlStrength, loras); }
        public Request withRefImages(List<BufferedImage> r) { return new Request(prompt, width, height, steps, cfg, seed, r, extra, initImage, strength, maskImage, controlImage, controlStrength, loras); }
        public Request withExtra(Map<String, Object> e) { return new Request(prompt, width, height, steps, cfg, seed, refImages, e, initImage, strength, maskImage, controlImage, controlStrength, loras); }
        /** img2img from {@code image}, at the engine's default strength (0.75). */
        public Request withInitImage(BufferedImage image) { return new Request(prompt, width, height, steps, cfg, seed, refImages, extra, image, strength, maskImage, controlImage, controlStrength, loras); }
        /** img2img from {@code image}: {@code strength} 0 keeps it, 1 ignores it. */
        public Request withInitImage(BufferedImage image, double strength) { return new Request(prompt, width, height, steps, cfg, seed, refImages, extra, image, strength, maskImage, controlImage, controlStrength, loras); }
        /** Inpainting: repaint only the white parts of the init image. */
        public Request withMaskImage(BufferedImage mask) { return new Request(prompt, width, height, steps, cfg, seed, refImages, extra, initImage, strength, mask, controlImage, controlStrength, loras); }
        /** A ControlNet hint, at the engine's default strength (0.9). */
        public Request withControlImage(BufferedImage image) { return new Request(prompt, width, height, steps, cfg, seed, refImages, extra, initImage, strength, maskImage, image, controlStrength, loras); }
        public Request withControlImage(BufferedImage image, double controlStrength) { return new Request(prompt, width, height, steps, cfg, seed, refImages, extra, initImage, strength, maskImage, image, controlStrength, loras); }
        public Request withLoras(List<Lora> l) { return new Request(prompt, width, height, steps, cfg, seed, refImages, extra, initImage, strength, maskImage, controlImage, controlStrength, l); }
        public Request withLoras(Lora... l) { return withLoras(List.of(l)); }

        /** Engine keys that have their own Request field: setting them in extra as well is refused. */
        static final List<String> TYPED_KEYS = List.of("strength", "control_strength", "init_image", "mask_image",
                "control_image", "ref_images", "loras");

        /**
         * The scalar engine options for this request (images and LoRAs are set separately), after refusing settings
         * the engine would silently ignore.
         */
        Map<String, Object> options() {
            for (String k : TYPED_KEYS)
                if (extra.containsKey(k))
                    throw new IllegalArgumentException("'" + k + "' has its own Request field; set it there, not in extra");
            if (initImage == null) {
                if (strength != null)
                    throw new IllegalArgumentException("strength only applies to img2img: give an initImage too, or drop strength");
                if (maskImage != null)
                    throw new IllegalArgumentException("maskImage marks what to repaint in the initImage: give an initImage too");
            }
            if (maskImage != null && (maskImage.getWidth() != initImage.getWidth() || maskImage.getHeight() != initImage.getHeight()))
                throw new IllegalArgumentException("maskImage is " + maskImage.getWidth() + "x" + maskImage.getHeight()
                        + " but initImage is " + initImage.getWidth() + "x" + initImage.getHeight() + "; they must match");
            if (controlStrength != null && controlImage == null)
                throw new IllegalArgumentException("controlStrength only applies with a controlImage");
            for (Lora l : loras)
                if (!Files.isRegularFile(l.file())) throw new IllegalArgumentException("LoRA file not found: " + l.file());
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("prompt", prompt);
            o.put("width", width);
            o.put("height", height);
            o.put("sample.steps", steps);
            o.put("sample.guidance.txt_cfg", cfg);
            o.put("seed", seed);
            if (strength != null) o.put("strength", strength);
            if (controlStrength != null) o.put("control_strength", controlStrength);
            o.putAll(extra);
            FileAccess.checkTexts(o);   // extra may set the prompts too
            checkPrompts(o);
            checkHires(o);
            return o;
        }
    }

    /**
     * A video request. initImage / endImage (optional) pin the first / last frame (LTX, Wan). refAudio (optional)
     * drives speech-to-video models (Wan2.2 S2V, MiniMax-H3); with LTX it is the soundtrack itself (audio to video):
     * it is encoded with LTX's audio VAE and held fixed while the picture is generated to it, so a singer's mouth
     * follows the song. LTX needs it at least as long as the clip ({@link #withAudio} cuts it to fit). extra takes any
     * other sd.cpp video option key. A prompt may not name a file, and is as long at most, as in {@link Request}.
     */
    public record VideoRequest(String prompt, int width, int height, int frames, int fps, int steps, double cfg, long seed,
                               BufferedImage initImage, BufferedImage endImage, Audio refAudio, Map<String, Object> extra) {
        public VideoRequest {
            FileAccess.checkText("prompt", prompt);
            checkPrompt("prompt", prompt);
        }

        public VideoRequest(String prompt, int width, int height, int frames, int fps, int steps, double cfg, long seed) {
            this(prompt, width, height, frames, fps, steps, cfg, seed, null, null, null, Map.of());
        }

        public VideoRequest withInitImage(BufferedImage i) { return new VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed, i, endImage, refAudio, extra); }
        public VideoRequest withEndImage(BufferedImage i) { return new VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed, initImage, i, refAudio, extra); }
        public VideoRequest withRefAudio(Audio a) { return new VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed, initImage, endImage, a, extra); }
        public VideoRequest withExtra(Map<String, Object> e) { return new VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed, initImage, endImage, refAudio, e); }

        /** The clip's length in seconds: frames / fps. */
        public double seconds() { return frames / (double) fps; }

        /**
         * Animates to {@code audio} from {@code startSeconds}: the clip-length section from there (padded with
         * silence past the end) becomes {@link #refAudio}. With LTX it is the output's soundtrack.
         */
        public VideoRequest withAudio(Audio audio, double startSeconds) {
            return withRefAudio(audio.section(startSeconds, seconds()));
        }

        /** {@link #withAudio(Audio, double)} from a WAV file. */
        public VideoRequest withAudio(java.nio.file.Path wav, double startSeconds) throws java.io.IOException {
            return withAudio(Audio.readWav(wav.toFile()), startSeconds);
        }
    }

    /** Generated video: its frames, frame rate, and the soundtrack when the model makes one (LTX with an audio VAE). */
    public record Video(List<BufferedImage> frames, int fps, Audio audio) {
        public double seconds() { return fps == 0 ? 0 : frames.size() / (double) fps; }
    }

    /** The shim's handle (fornax_sd_ctx), for the loads, runs and frees. */
    private final MemorySegment handle;
    /** Its sd_ctx_t, for sd.cpp's other calls. */
    private final MemorySegment ctx;
    private final Breaker breaker = new Breaker();
    private final Arena arena = Arena.ofShared();
    private final ModelThread thread;
    /** The only files sd.cpp may open, whatever a prompt names. */
    private final FileAccess files;

    public DiffusionModel(Config config) {
        Map<String, Object> options = reproducible(config.resolved());
        files = new FileAccess(options);
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment opt = (MemorySegment) Sd.n().ctx_opt_create.invokeExact();
            try {
                applyAll(opt, options, tmp);
                MemorySegment out = tmp.allocate(ADDRESS);
                // refused on a library whose device was lost: it loads nothing more
                Sd.checkShim((int) Sd.n().ctx_create.invokeExact(opt, out), "sd_ctx_create");
                MemorySegment made = out.get(ADDRESS, 0);
                MemorySegment c = (MemorySegment) Sd.n().ctx_of.invokeExact(made);
                try {
                    Sd.check((int) Sd.n().ctx_set_file_access_callback.invokeExact(c, files.stub(arena), MemorySegment.NULL),
                            "sd_ctx_set_file_access_callback");
                    Sd.watchProgress(c);
                } catch (Throwable t) {   // never a model that may open anything
                    int ignored = (int) Sd.n().ctx_free.invokeExact(made);
                    throw t;
                }
                handle = made;
                ctx = c;
            } finally {
                Sd.n().opt_free.invokeExact(opt);
            }
        } catch (Throwable t) {
            arena.close();
            if (t instanceof RuntimeException e) throw e;
            if (t instanceof Error e) throw e;   // the library's own UnsatisfiedLinkError, say, as it was thrown
            throw new RuntimeException(t);
        }
        var file = java.nio.file.Path.of(String.valueOf(options.getOrDefault("diffusion_model_path",
                options.getOrDefault("model_path", "sd")))).getFileName();
        MemorySegment c = ctx, h = handle;
        thread = new ModelThread(file == null ? "sd" : file.toString(), () -> {
            try { breaker.closed((int) Sd.n().ctx_free.invokeExact(h)); } catch (Throwable t) { throw new RuntimeException(t); }
            arena.close();
        }, () -> {
            try { Sd.n().cancel_generation.invokeExact(c, Sd.SD_CANCEL_ALL); } catch (Throwable t) { throw new RuntimeException(t); }
        }, null);
    }

    /**
     * Stops the run in progress (from any thread, including a progress sink) at the next step; that call throws a
     * {@link CancellationException}. Works for images and video. A call that hasn't started isn't affected: cancel
     * its future instead.
     */
    public void cancel() { thread.cancel(); }

    /**
     * Binds the GPU turn of the call using this model (null unbinds it): its runs park on it between steps while more
     * urgent GPU work runs ({@link GpuGate}). {@code InProcessProvider} binds it; a model used directly has none.
     */
    @Override public void bindTurn(GpuGate.Turn turn) { thread.bindTurn(turn); }

    /** False for a CPU build of stable-diffusion.cpp: its runs take no turn of the GPU's gate. */
    @Override public boolean onGpu() { return Sd.onGpu(); }

    /** {@link #generate}, on this model's thread. Cancelling the future stops the run. */
    public CompletableFuture<List<BufferedImage>> generateAsync(Request r) { return generateAsync(r, null); }

    /**
     * {@link #generate(Request, Sd.ProgressSink)}, on this model's thread. Cancelling the future stops the run.
     */
    public CompletableFuture<List<BufferedImage>> generateAsync(Request r, Sd.ProgressSink onStep) {
        return thread.submit(c -> generateOn(c, r, onStep));
    }

    /** {@link #generateVideo}, on this model's thread. Cancelling the future stops the run. */
    public CompletableFuture<Video> generateVideoAsync(VideoRequest r) { return generateVideoAsync(r, null); }

    /**
     * {@link #generateVideo(VideoRequest, Sd.ProgressSink)}, on this model's thread. Cancelling the future stops the
     * run.
     */
    public CompletableFuture<Video> generateVideoAsync(VideoRequest r, Sd.ProgressSink onStep) {
        return thread.submit(c -> generateVideoOn(c, r, onStep));
    }

    /**
     * A status from a shim's run: a computation that failed part-way first ({@link Breaker#run}: a lost device among
     * them, where the run may have returned 0 with a result of zeros, which the shim dropped), then a sink's exception,
     * then cancellation, then any other failure.
     * {@link Upscaler} checks its runs here too. A call that was being stopped and found its context busy was
     * cancelled too: the cancel holds the context's lock for a moment, and a run beginning in that moment gives up as
     * busy (calls on one model run one at a time, so nothing else can make it busy). A cancel is always a
     * CancellationException.
     */
    static void checkRun(Call call, int status, String what, Breaker breaker) {
        breaker.run(status, what);
        call.rethrow();
        if (status == Sd.SD_STATUS_CANCELLED || status == Sd.SD_STATUS_BUSY && call.stopRequested())
            throw new CancellationException(what + " was cancelled");
        Sd.checkShim(status, what);
    }

    /**
     * Sets the process-wide sink for stable-diffusion.cpp's log lines, each with its level ({@link Sd#SD_LOG_DEBUG} to
     * {@link Sd#SD_LOG_ERROR}). The default prints errors only, or info and up when FORNAX_VERBOSE is set.
     */
    public static void onLog(Sd.LogSink s) { Sd.setLogSink(s); }
    /**
     * Sets the process-wide sink for sampling steps: one call per completed step, with the step's seconds. Loading the
     * weights isn't reported. A run with several sampling passes (a batch, a refine) counts each pass from 1 again.
     */
    public static void onProgress(Sd.ProgressSink s) { Sd.setProgressSink(s); }

    public String modelVersion() {
        return thread.run(c -> {
            try {
                return ((MemorySegment) Sd.n().get_model_version_name.invokeExact(ctx)).reinterpret(Long.MAX_VALUE).getString(0);
            } catch (Throwable t) { throw new RuntimeException(t); }
        });
    }

    /** For a test. */
    void denyAllForTest() { files.denyAll = true; }

    /**
     * Generates images.
     *
     * @throws org.fornax4j.ModelFailedException when a computation in the model failed part-way, in this
     *         run or an earlier one (a lost device among them): no image is returned, and every later run fails the same
     *         way ({@link #failed()})
     */
    public List<BufferedImage> generate(Request r) { return generate(r, null); }

    /**
     * {@link #generate(Request)}, telling {@code onStep} each sampling step, as well as the process-wide sink
     * ({@link #onProgress}): this run's own, as {@link #generateVideo(VideoRequest, Sd.ProgressSink)}'s is. An exception
     * it throws stops the run, which throws it.
     *
     * @param onStep told each step, on the generating thread; null for none
     */
    public List<BufferedImage> generate(Request r, Sd.ProgressSink onStep) {
        return thread.run(c -> generateOn(c, r, onStep));
    }

    private List<BufferedImage> generateOn(Call call, Request r, Sd.ProgressSink onStep) {
        Map<String, Object> o = r.options();
        Sd.CALL.set(call);
        Sd.STEPS.set(onStep);
        try (Arena tmp = Arena.ofConfined()) {
            files.request(o, r.loras());
            MemorySegment opt = (MemorySegment) Sd.n().img_gen_opt_create.invokeExact();
            List<MemorySegment> owned = new ArrayList<>();
            try {
                applyAll(opt, o, tmp);
                if (!r.refImages().isEmpty()) {
                    MemorySegment arr = tmp.allocate(ADDRESS, r.refImages().size());
                    for (int i = 0; i < r.refImages().size(); i++) {
                        MemorySegment t = toTensor(r.refImages().get(i), tmp);
                        owned.add(t);
                        arr.setAtIndex(ADDRESS, i, t);
                    }
                    Sd.check((int) Sd.n().opt_set_tensors.invokeExact(opt, tmp.allocateFrom("ref_images"), arr, (long) r.refImages().size()), "set ref_images");
                }
                if (r.initImage() != null) setTensor(opt, "init_image", owned, toTensor(r.initImage(), tmp), tmp);
                if (r.maskImage() != null) setTensor(opt, "mask_image", owned, toMaskTensor(r.maskImage(), tmp), tmp);
                if (r.controlImage() != null) setTensor(opt, "control_image", owned, toTensor(r.controlImage(), tmp), tmp);
                if (!r.loras().isEmpty())
                    Sd.check((int) Sd.n().opt_set_loras.invokeExact(opt, tmp.allocateFrom("loras"), loraArray(r.loras(), tmp), (long) r.loras().size()), "set loras");
                MemorySegment out = tmp.allocate(ADDRESS);
                out.set(ADDRESS, 0, MemorySegment.NULL);
                int status = (int) Sd.n().generate_image.invokeExact(handle, opt, out);
                MemorySegment result = out.get(ADDRESS, 0);
                try {
                    checkRun(call, status, "sd_generate_image", breaker);
                    long n = (long) Sd.n().result_get_image_count.invokeExact(result);
                    var images = new ArrayList<BufferedImage>();
                    for (long i = 0; i < n; i++) images.add(fromTensor((MemorySegment) Sd.n().result_get_image.invokeExact(result, i)));
                    return images;
                } finally {
                    if (!result.equals(MemorySegment.NULL)) Sd.n().result_free.invokeExact(result);
                }
            } finally {
                for (MemorySegment t : owned) Sd.n().tensor_free.invokeExact(t);
                Sd.n().opt_free.invokeExact(opt);
            }
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { files.requestDone(); Sd.CALL.remove(); Sd.STEPS.remove(); }
    }

    /** sd_lora_t: { bool is_high_noise; float multiplier; const char* path; } */
    static final StructLayout LORA = MemoryLayout.structLayout(
            JAVA_BOOLEAN.withName("is_high_noise"), MemoryLayout.paddingLayout(3),
            JAVA_FLOAT.withName("multiplier"), ADDRESS.withName("path"));

    /** An sd_lora_t array for these LoRAs, with absolute paths, allocated in {@code a}. */
    static MemorySegment loraArray(List<Lora> loras, Arena a) {
        long size = LORA.byteSize();
        long weight = LORA.byteOffset(MemoryLayout.PathElement.groupElement("multiplier"));
        long path = LORA.byteOffset(MemoryLayout.PathElement.groupElement("path"));
        MemorySegment arr = a.allocate(LORA, loras.size());
        for (int i = 0; i < loras.size(); i++) {
            arr.set(JAVA_BOOLEAN, i * size, false);   // high-noise LoRAs are for Wan2.2's second expert; images have none
            arr.set(JAVA_FLOAT, i * size + weight, loras.get(i).weight());
            arr.set(ADDRESS, i * size + path, a.allocateFrom(loras.get(i).file().toAbsolutePath().toString()));
        }
        return arr;
    }

    /**
     * Generates a video.
     *
     * @throws org.fornax4j.ModelFailedException when a computation in the model failed part-way, in this
     *         run or an earlier one (a lost device among them): no video is returned, and every later run fails the same
     *         way ({@link #failed()})
     */
    public Video generateVideo(VideoRequest r) { return generateVideo(r, null); }

    /**
     * {@link #generateVideo(VideoRequest)}, telling {@code onStep} each sampling step, as well as the process-wide sink
     * ({@link #onProgress}): this run's own, so a caller with a model of its own needn't share that sink. A run with
     * several sampling passes (a refine) counts each pass from 1 again. An exception it throws stops the run, which
     * throws it.
     *
     * @param onStep told each step, on the generating thread; null for none
     */
    public Video generateVideo(VideoRequest r, Sd.ProgressSink onStep) {
        return thread.run(c -> generateVideoOn(c, r, onStep));
    }

    private Video generateVideoOn(Call call, VideoRequest r, Sd.ProgressSink onStep) {
        Map<String, Object> o = videoOptions(r);   // once: extra is the caller's map, and the files allowed are these
        Sd.CALL.set(call);
        Sd.STEPS.set(onStep);
        try (Arena tmp = Arena.ofConfined()) {
            files.request(o, List.of());
            MemorySegment opt = (MemorySegment) Sd.n().vid_gen_opt_create.invokeExact();
            List<MemorySegment> owned = new ArrayList<>();
            try {
                applyAll(opt, o, tmp);
                if (r.initImage() != null) setTensor(opt, "init_image", owned, toTensor(r.initImage(), tmp), tmp);
                if (r.endImage() != null) setTensor(opt, "end_image", owned, toTensor(r.endImage(), tmp), tmp);
                if (r.refAudio() != null) {
                    MemorySegment t = audioTensor(r.refAudio(), tmp);
                    owned.add(t);
                    MemorySegment a = tmp.allocate(Sd.AUDIO);
                    a.set(JAVA_INT, 0, r.refAudio().sampleRate());
                    a.set(ADDRESS, Sd.AUDIO.byteOffset(MemoryLayout.PathElement.groupElement("data")), t);
                    Sd.check((int) Sd.n().opt_set_audios.invokeExact(opt, tmp.allocateFrom("ref_audios"), a, 1L), "set ref_audios");
                }
                MemorySegment out = tmp.allocate(ADDRESS);
                out.set(ADDRESS, 0, MemorySegment.NULL);
                int status = (int) Sd.n().generate_video.invokeExact(handle, opt, out);
                MemorySegment result = out.get(ADDRESS, 0);
                try {
                    checkRun(call, status, "sd_generate_video", breaker);
                    long n = (long) Sd.n().result_get_image_count.invokeExact(result);
                    var frames = new ArrayList<BufferedImage>((int) n);
                    for (long i = 0; i < n; i++) frames.add(fromTensor((MemorySegment) Sd.n().result_get_image.invokeExact(result, i)));
                    int fps = (int) Sd.n().result_get_fps.invokeExact(result);
                    return new Video(frames, fps, fromAudio((MemorySegment) Sd.n().result_get_audio.invokeExact(result)));
                } finally {
                    if (!result.equals(MemorySegment.NULL)) Sd.n().result_free.invokeExact(result);
                }
            } finally {
                for (MemorySegment t : owned) Sd.n().tensor_free.invokeExact(t);
                Sd.n().opt_free.invokeExact(opt);
            }
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        finally { files.requestDone(); Sd.CALL.remove(); Sd.STEPS.remove(); }
    }

    /** The sd.cpp video options for a request (its images and audio go in as tensors, not options). */
    static Map<String, Object> videoOptions(VideoRequest r) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("prompt", r.prompt());
        o.put("width", r.width());
        o.put("height", r.height());
        o.put("video_frames", r.frames());
        o.put("fps", r.fps());
        o.put("sample.steps", r.steps());
        o.put("sample.guidance.txt_cfg", r.cfg());
        o.put("seed", r.seed());
        o.putAll(r.extra());
        FileAccess.checkTexts(o);
        checkPrompts(o);
        checkHires(o);
        return o;
    }

    /** sd audio tensors are F32 [C, N], channel first: interleaved samples. */
    static float[] interleave(Audio audio) {
        int n = audio.left().length;
        float[] interleaved = new float[n * 2];
        for (int i = 0; i < n; i++) { interleaved[2 * i] = audio.left()[i]; interleaved[2 * i + 1] = audio.right()[i]; }
        return Audio.requireSound(interleaved);
    }

    private static void setTensor(MemorySegment opt, String key, List<MemorySegment> owned, MemorySegment t, Arena a) throws Throwable {
        owned.add(t);
        Sd.check((int) Sd.n().opt_set_tensor.invokeExact(opt, a.allocateFrom(key), t), "set " + key);
    }

    static MemorySegment audioTensor(Audio audio, Arena a) throws Throwable {
        int n = audio.left().length;
        float[] interleaved = interleave(audio);
        MemorySegment shape = a.allocateFrom(JAVA_LONG, 2, n);
        MemorySegment data = a.allocateFrom(JAVA_FLOAT, interleaved);
        MemorySegment t = (MemorySegment) Sd.n().tensor_create.invokeExact(Sd.SD_TENSOR_F32, 2L, shape, data, (long) interleaved.length * 4);
        if (t.equals(MemorySegment.NULL)) throw new Sd.SdException("sd_tensor_create (audio): " + Sd.lastError());
        return t;
    }

    static Audio fromAudio(MemorySegment audio) throws Throwable {
        if (audio.equals(MemorySegment.NULL)) return null;
        audio = audio.reinterpret(Sd.AUDIO.byteSize());
        int rate = audio.get(JAVA_INT, 0);
        MemorySegment t = audio.get(ADDRESS, Sd.AUDIO.byteOffset(MemoryLayout.PathElement.groupElement("data")));
        if (t.equals(MemorySegment.NULL) || rate == 0) return null;
        long channels = (long) Sd.n().tensor_dim.invokeExact(t, 0L), n = (long) Sd.n().tensor_dim.invokeExact(t, 1L);
        long size = (long) Sd.n().tensor_byte_size.invokeExact(t);
        float[] s = ((MemorySegment) Sd.n().tensor_data.invokeExact(t)).reinterpret(size).toArray(JAVA_FLOAT);
        float[] l = new float[(int) n], rr = new float[(int) n];
        for (int i = 0; i < n; i++) {
            l[i] = s[(int) (i * channels)];
            rr[i] = channels > 1 ? s[(int) (i * channels + 1)] : l[i];
        }
        return new Audio(l, rr, rate);
    }

    /**
     * stable-diffusion.cpp only runs a learned hires upscaler when {@code hires.upscaler} is {@code "model"}. With any
     * other value, or none, it interpolates the latent and silently ignores {@code hires.model_path}, and refining an
     * interpolated video latent ghosts. So a model path with no upscaler selects the model, and a model path with a
     * different upscaler is refused.
     */
    static void checkHires(Map<String, Object> o) {
        Object path = o.get("hires.model_path");
        if (path == null || path.toString().isEmpty()) return;
        Object upscaler = o.get("hires.upscaler");
        if (upscaler == null) o.put("hires.upscaler", "model");
        else if (!"model".equals(upscaler))
            throw new IllegalArgumentException("hires.model_path is set but hires.upscaler is '" + upscaler
                    + "', which ignores the model; use \"model\" or drop hires.model_path");
    }

    /** The options sd.cpp's text encoders take whole: the prompt, and the negative prompt when the guidance uses one. */
    static final List<String> PROMPT_KEYS = List.of("prompt", "negative_prompt");

    /**
     * Refuses a prompt longer than {@link Requests#MAX_IMAGE_PROMPT} characters, as Fornax4j Server does: sd.cpp's
     * language-model text encoders (the image sets', LTX's) take the prompt whole, and build an attention mask on the
     * host whose size grows with the square of its tokens. Anything but a string passes, as {@link FileAccess#checkText}
     * lets it.
     */
    static void checkPrompt(String key, Object value) {
        if (value instanceof String s) Requests.imagePromptLength(s, key);
    }

    /** {@link #checkPrompt} on each of {@link #PROMPT_KEYS} in the options the engine is given: extra may set them. */
    static void checkPrompts(Map<String, Object> options) {
        for (String k : PROMPT_KEYS) checkPrompt(k, options.get(k));
    }

    /**
     * The sd.cpp choice it would otherwise make by timing two kernels against each other as each context starts: flash
     * attention ({@code flash_attn_mode}; the older {@code flash_attn} and {@code diffusion_flash_attn} set it too, and
     * sd.cpp's {@code attn_type}, which when set overrides them all).
     * Where the two time close (on Metal, within 5%), the machine's load at that moment decided, and so the same request
     * and seed drew one of two pictures (#574). On, as it suits every backend: sd.cpp falls back to plain attention for
     * an operation the backend can't run with it, and flash attention needs less memory.
     *
     * <p>Direct convolution ({@code conv_direct_mode}) is left to sd.cpp, which decides it by more than timing: Metal
     * has no direct path, and on Vulkan its probe also checks the output, which keeps video VAEs off a 3D path whose
     * output didn't match. The rest of the choice is timed only on Vulkan, by a wide margin (about 0.12 against 0.18 ms),
     * and turning it off there takes three times the memory to decode an image (1984 against 640 MB at 512 x 512).
     */
    static final String FLASH = "flash_attn_mode";
    static final List<String> FLASH_FLAGS = List.of("flash_attn", "diffusion_flash_attn", "attn_type");

    /**
     * {@code options} with flash attention on ({@link #FLASH}) unless the caller chose it, so the same request and seed
     * draw the same picture whichever context, process or machine load draws it. A caller who sets the option, one of
     * its older flags or {@code attn_type} keeps their choice, {@code "auto"} included.
     */
    static Map<String, Object> reproducible(Map<String, Object> options) {
        if (options.containsKey(FLASH) || FLASH_FLAGS.stream().anyMatch(options::containsKey)) return options;
        Map<String, Object> out = new LinkedHashMap<>(options);
        out.put(FLASH, "on");
        return out;
    }

    static void applyAll(MemorySegment opt, Map<String, Object> options, Arena a) throws Throwable {
        for (var e : options.entrySet()) {
            MemorySegment key = a.allocateFrom(e.getKey());
            Object v = e.getValue();
            int st = switch (v) {
                case Boolean b -> (int) Sd.n().opt_set_bool.invokeExact(opt, key, (boolean) b);
                case Integer i -> (int) Sd.n().opt_set_int.invokeExact(opt, key, (long) i);
                case Long l -> (int) Sd.n().opt_set_int.invokeExact(opt, key, (long) l);
                case Number n -> (int) Sd.n().opt_set_float.invokeExact(opt, key, n.doubleValue());
                case String s -> (int) Sd.n().opt_set_string.invokeExact(opt, key, NativeLibrary.cString(a, s));
                case float[] f -> (int) Sd.n().opt_set_floats.invokeExact(opt, key, a.allocateFrom(JAVA_FLOAT, f), (long) f.length);
                default -> throw new IllegalArgumentException("unsupported option type for " + e.getKey());
            };
            Sd.check(st, "set option '" + e.getKey() + "'");
        }
    }

    /** sd tensors are U8 [C,W,H], contiguous (channel) dimension first — i.e. interleaved RGB rows. */
    static BufferedImage fromTensor(MemorySegment t) throws Throwable {
        long c = (long) Sd.n().tensor_dim.invokeExact(t, 0L), w = (long) Sd.n().tensor_dim.invokeExact(t, 1L), h = (long) Sd.n().tensor_dim.invokeExact(t, 2L);
        long size = (long) Sd.n().tensor_byte_size.invokeExact(t);
        MemorySegment data = ((MemorySegment) Sd.n().tensor_data.invokeExact(t)).reinterpret(size);
        byte[] px = data.toArray(JAVA_BYTE);
        var img = new BufferedImage((int) w, (int) h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = (int) ((y * w + x) * c);
                int r = px[i] & 0xff, g = px[i + (c > 1 ? 1 : 0)] & 0xff, b = px[i + (c > 2 ? 2 : 0)] & 0xff;
                img.setRGB(x, y, (r << 16) | (g << 8) | b);
            }
        return img;
    }

    static MemorySegment toTensor(BufferedImage img, Arena a) throws Throwable {
        return u8Tensor(GreyLevels.rgb(img), 3, img.getWidth(), img.getHeight(), a);
    }

    /** A mask as one grey channel, the way sd-cli loads one (stb_image's luma, (77 R + 150 G + 29 B) / 256). */
    static MemorySegment toMaskTensor(BufferedImage img, Arena a) throws Throwable {
        return u8Tensor(grey(img), 1, img.getWidth(), img.getHeight(), a);
    }

    static byte[] grey(BufferedImage img) {
        byte[] levels = GreyLevels.of(img);
        if (levels != null) return levels;
        int w = img.getWidth(), h = img.getHeight();
        byte[] px = new byte[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                px[y * w + x] = (byte) ((((rgb >> 16) & 0xff) * 77 + ((rgb >> 8) & 0xff) * 150 + (rgb & 0xff) * 29) >> 8);
            }
        return px;
    }

    /** A U8 [C, W, H] tensor (channel first in shape, so the bytes are interleaved rows). */
    static MemorySegment u8Tensor(byte[] px, int channels, int w, int h, Arena a) throws Throwable {
        MemorySegment shape = a.allocateFrom(JAVA_LONG, channels, w, h);
        MemorySegment data = a.allocateFrom(JAVA_BYTE, px);
        MemorySegment t = (MemorySegment) Sd.n().tensor_create.invokeExact(Sd.SD_TENSOR_U8, 3L, shape, data, (long) px.length);
        if (t.equals(MemorySegment.NULL)) throw new Sd.SdException("sd_tensor_create: " + Sd.lastError());
        return t;
    }

    /**
     * Frees the model. Idempotent, and safe while a call is in flight on another thread: it cancels that call, fails
     * queued async calls with a CancellationException, waits for the run to stop, then frees.
     * @throws IllegalStateException if called from inside a log or progress sink during this model's run
     */
    @Override public void close() { thread.close(); }

    /** Whether a computation in it failed part-way, so that every run throws a ModelFailedException. From any thread. */
    @Override public boolean failed() { return breaker.failed(); }

    @Override public String failure() { return breaker.failure(); }

    /** Whether its close kept its memory: the free failed part-way, as on a lost device. */
    @Override public boolean keepsMemory() { return breaker.kept(); }
}
