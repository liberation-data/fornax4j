package org.fornax4j.sd;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Making a clip with a catalogue video set (LTX-2.5), as fornax-api's in-process {@link
 * org.fornax4j.api.VideoMaker} ({@link VideoProvider}) and Fornax Studio's backend both do it: the same
 * files loaded, each set's recommended recipe with the same defaults, the same first and end frames, and the same
 * progress, so the two render the same clip for the same request.
 *
 * <p>The recipes are VideoClip's (docs/engine-notes.md, and the video guide's "The two-stage recipe"):
 * <ul>
 *   <li><b>two-stage</b>, the distilled set's: a draft at the request's size with ComfyUI's manual sigmas
 *       ({@link #DRAFT_SIGMAS}), the latent upscaled x2 by LTX's learned upscaler, and a refine at twice the size
 *       ({@link #REFINE_SIGMAS}), the first and end frames each through one H.264 frame at CRF 18 first, as
 *       LTXVPreprocess does, and the VAE decoded in tiles, so the clip is twice the request's size;</li>
 *   <li><b>one pass</b>, dev's: its steps at its guidance, at the request's size. Two-stage's sigmas are the distilled
 *       model's, and leave dev unfinished.</li>
 * </ul>
 *
 * <p>Internal to Fornax's own modules (this one's provider, Studio's backend); it may change in any release.
 */
public final class VideoGeneration {
    private VideoGeneration() {}

    /** VideoClip's two-stage recipe (ComfyUI's "Image to Video (LTX-2.5)", as Endless Country used it): the draft's sigmas. */
    private static final float[] DRAFT_SIGMAS = {1.0f, 0.99375f, 0.9875f, 0.98125f, 0.975f, 0.909375f, 0.725f, 0.421875f, 0.0f};
    /** The refine's. */
    private static final float[] REFINE_SIGMAS = {0.85f, 0.725f, 0.4219f, 0.0f};
    /** The CRF of the H.264 frame a two-stage first or end frame goes through, as LTXVPreprocess's 18. */
    static final int KEYFRAME_CRF = 18;
    /**
     * What a clip takes besides the set's files: the most memory (the GPU's and the process's, at one instant) that
     * LTX-2.5 distilled's default clip took above the files' size, measured on Vulkan on a Strix Halo (a 672x448 draft
     * refined at 1344x896, 49 frames, with sound: 45.4 GB, less the set's 39.7 GB). A larger clip takes more. A server
     * counts it in the set's size in its budget; {@code fornax video} in its memory check.
     */
    public static final long ACTIVATION_BYTES = 45_420_232_704L - 39_689_918_812L;

    /** The id of the set made for two-stage, whose guidance is 1 alone. */
    private static final String DISTILLED = "ltx-2.5-distilled";

    /**
     * A set's recommended recipe and what a request that leaves a value out gets: Fornax Studio's video presets.
     *
     * @param twoStage whether the set has the two-stage recipe, and runs it by default
     * @param cfgFixed whether the set takes no guidance but 1
     * @param strength how strongly the draft holds the first and end frames in two-stage (ComfyUI's
     *                 LTXVImgToVideoInplace)
     */
    public record Defaults(int width, int height, int frames, int fps, int steps, double cfg, double strength,
                           boolean twoStage, boolean cfgFixed) {}

    /**
     * The distilled set's: two-stage, 8 steps at a guidance of 1 alone; any other's (dev's): one pass, 20 steps at 3. A
     * fine-tune's are its base's ({@link ModelCatalog#base}): its parts are the base's model's.
     */
    public static Defaults defaults(ModelSet set) {
        boolean distilled = ModelCatalog.base(set).id().equals(DISTILLED);
        return new Defaults(VideoRequest.WIDTH, VideoRequest.HEIGHT, VideoRequest.FRAMES, VideoRequest.FPS,
                distilled ? 8 : 20, distilled ? 1.0 : 3.0, 0.7, distilled, distilled);
    }

    /**
     * Refuses a recipe the set wasn't made for: two-stage for one without it ({@link Defaults#twoStage}), and a guidance
     * other than 1 for one that takes 1 alone ({@link Defaults#cfgFixed}). {@code name} names the set in the message.
     *
     * @throws IllegalArgumentException saying what to use instead
     */
    public static void check(String name, boolean hasTwoStage, boolean cfgFixed, boolean twoStage, double cfg) {
        if (twoStage && !hasTwoStage) throw new IllegalArgumentException(name + " has no two-stage recipe: the steps of "
                + "two-stage are the distilled model's, and can leave this one unfinished. Use one pass (\"twoStage\": "
                + "false), or the distilled model");
        if (cfgFixed && cfg != 1)
            throw new IllegalArgumentException(name + " is made for a guidance (cfg) of 1, and this is " + cfg);
    }

    /**
     * The model's configuration, from its files by role, as VideoClip loads it: the transformer, the text encoder
     * ({@code llm}), the video VAE and, unless {@code file} has none, the audio VAE. Without one the model makes video
     * alone, as it wasn't trained to run.
     */
    public static DiffusionModel.Config config(Function<String, Path> file) {
        Path audioVae = file.apply("audio_vae");
        return DiffusionModel.Config.builder()
                .diffusionModel(file.apply("diffusion_model").toString())
                .llm(file.apply("llm").toString())
                .vae(file.apply("vae").toString())
                .set("audio_vae_path", audioVae == null ? "" : audioVae.toString())
                .build();
    }

    /** A catalogue video set's model, with its audio VAE ({@link #config}). */
    public static DiffusionModel load(Found f) { return new DiffusionModel(config(f::file)); }

    /**
     * The engine's request for a clip by the recipe: two-stage's sigmas, its strength, the learned upscaler
     * ({@code upscaler}: the set's {@code upscaler} file) and a tiled decode, or one pass's steps. Without a first or end
     * frame; {@link #keyframe} makes each to give it.
     *
     * @throws IllegalArgumentException for a prompt the engine refuses ({@link DiffusionModel.VideoRequest})
     */
    public static DiffusionModel.VideoRequest request(String prompt, int width, int height, int frames, int fps, int steps,
                                                      double cfg, long seed, boolean twoStage, double strength,
                                                      Path upscaler) {
        Map<String, Object> extra = new HashMap<>(Map.of("sample.method", "euler", "sample.scheduler", "ltx2"));
        if (twoStage) {
            extra.put("sample.method", "euler_a");
            extra.put("sample.sigmas", DRAFT_SIGMAS);
            extra.put("strength", strength);
            extra.put("hires.enabled", true);
            // sd.cpp runs the learned upscaler only when hires.upscaler is "model"; it otherwise interpolates, which ghosts.
            extra.put("hires.upscaler", "model");
            extra.put("hires.model_path", upscaler.toString());
            extra.put("hires.sigmas", REFINE_SIGMAS);
            // Tiled decode: short GPU dispatches stay under the driver's compute timeout.
            extra.put("vae_tiling.enabled", true);
        }
        return new DiffusionModel.VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed).withExtra(extra);
    }

    /**
     * A first or end frame as the engine gets it: at the clip's size, so that the engine scales nothing. Two-stage's is
     * the refine's size, which the engine halves for the draft, and goes through one H.264 frame first, as LTX was
     * trained on compressed frames (with {@code ffmpeg}; as it is without one). LTX's sizes are multiples of 32, and the
     * engine rounds others to them (halves up), so this does too. Both frames are made alike: the engine fits and
     * conditions on each the same way.
     *
     * @param frame which frame it is, as a refusal names it: {@link Requests#FIRST_FRAME} or {@link Requests#END_FRAME}
     * @throws IllegalArgumentException for a picture of a shape no clip is made from ({@link Requests#keyframeSize})
     */
    public static BufferedImage keyframe(String frame, BufferedImage picture, int width, int height, boolean twoStage,
                                         String ffmpeg) throws IOException {
        Requests.keyframeSize(frame, picture.getWidth(), picture.getHeight());
        BufferedImage cover = Keyframe.cover(picture, clipSide(width, twoStage), clipSide(height, twoStage));
        return twoStage ? Mp4.preprocess(cover, KEYFRAME_CRF, ffmpeg) : cover;
    }

    /**
     * A side of the clip the recipe makes of a request's side (the draft's): LTX's sides are multiples of 32, which the
     * engine rounds others to (halves up: 144 is drafted at 160), and two-stage refines at twice the draft. What a Fornax4j
     * Server says a clip's size will be before it is made.
     */
    public static int clipSide(int side, boolean twoStage) {
        int drafted = (side + 16) / 32 * 32;
        return twoStage ? drafted * 2 : drafted;
    }

    /**
     * A clip's progress through its stages, from the engine's steps ({@link DiffusionModel#generateVideo(
     * DiffusionModel.VideoRequest, Sd.ProgressSink)}), which count from 1 again in each: a refine's first step comes
     * after the draft's last. Thread-safe.
     */
    public static final class Stages {
        /** The steps of each stage: the draft's (its sigmas', or the request's steps), then the refine's. */
        private final int[] steps;
        private int stage = 1, last;

        /** For the engine's request: two stages if it refines ({@code hires.enabled}). */
        public Stages(DiffusionModel.VideoRequest r) {
            int draft = r.extra().get("sample.sigmas") instanceof float[] s ? s.length - 1 : r.steps();
            boolean refines = Boolean.TRUE.equals(r.extra().get("hires.enabled"));
            int refine = r.extra().get("hires.sigmas") instanceof float[] s ? s.length - 1 : r.steps();
            steps = refines ? new int[] {draft, refine} : new int[] {draft};
        }

        /** How many stages the recipe has. */
        public int stages() { return steps.length; }

        /** The steps stage {@code n} (from 1) takes. */
        public int steps(int n) { return steps[Math.clamp(n, 1, steps.length) - 1]; }

        /** The stage this step is in: the next once a step counts from 1 again. */
        public synchronized int stage(int step) {
            if (step < last) stage++;
            last = step;
            return stage;
        }

        /** How much of every stage's steps is done, from 0 to 1, after {@code step} of {@code stage}. */
        public double fraction(int stage, int step) {
            int done = 0, total = 0;
            for (int i = 0; i < steps.length; i++) {
                total += steps[i];
                if (i < stage - 1) done += steps[i];
            }
            return total == 0 ? 1 : Math.clamp((done + step) / (double) total, 0, 1);
        }
    }
}
