package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.TextEncoders;
import org.liberationdata.fornax.hub.ModelStatus;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.sd.DiffusionModel;
import org.liberationdata.fornax.sd.PromptUpsampler;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/** {@code fornax image}: one image from a prompt, with an image model set (stable-diffusion.cpp). */
final class Image {
    static final String UPSAMPLE = "upsample";
    static final Set<String> FLAGS = Set.of(Fit.FLAG, UPSAMPLE);
    static final Set<String> OPTIONS = Set.of("out", "width", "height", "steps", "cfg", "seed", "ref", "text-encoder");

    static final String USAGE = """
            usage: fornax image <model> "prompt" [options]

            Draws an image from the prompt and writes it as a PNG.
            <model> is an image alias: %s.
            A model that isn't downloaded yet is pulled first (see fornax list for sizes).

              --out FILE           where to write it (default image.png here, numbered rather than overwrite one;
                                   a folder, or a name ending in /, puts image.png in it)
              --width N            default 1024, or the --ref image's; a multiple of 16
              --height N           default 1024, or the --ref image's; a multiple of 16
              --steps N            default 20 (8 for z-image-turbo and ernie-image-turbo, 16 for flux3-klein)
              --cfg X              guidance scale (default 4.0 for flux2-klein, 2.5 for the Qwen-Image models, 1.0 for flux3-klein and the Turbos)
              --seed N             default random; the seed is printed, to make the same image again
              --ref FILE           an image to edit (qwen-image-edit needs one; flux2-klein and flux3-klein may have one)
              --text-encoder M     another text encoder in place of the model's own: a path, an org/name[:TAG]
                                   reference, or a chat model's alias; refused unless it is the same
                                   architecture, width and depth as the one the model was trained with
              --upsample           rewrite the prompt with the model's prompt upsampler first, and print what it
                                   wrote: the detailed caption the model was trained on (%s; pull it once
                                   with fornax pull <model> --with pup, as fornax image never downloads it)
              --force              load it even if it looks too big for the memory there is""".formatted(Models.ids(Kind.IMAGE),
            upsamplerSets());

    /** What to draw, with every default filled in. */
    record Job(String prompt, int width, int height, int steps, double cfg, long seed) {
        /** The same job with another prompt (the upsampler's), held to the length the engine takes. */
        Job withPrompt(String p) {
            if (p.length() > Requests.MAX_IMAGE_PROMPT) throw new Main.Failure("the upsampled prompt is " + p.length()
                    + " characters, more than the " + Requests.MAX_IMAGE_PROMPT + " the image model takes; run without --upsample");
            return new Job(p, width, height, steps, cfg, seed);
        }
    }

    /** The catalogue's sets that have a prompt upsampler ({@link ModelCatalog#UPSAMPLER}), for messages: "flux3-klein". */
    static String upsamplerSets() {
        return String.join(", ", ModelCatalog.withGroup(ModelCatalog.UPSAMPLER).stream().map(ModelSet::id).toList());
    }

    /**
     * The prompt upsampler's files for the set {@code spec} names, by role, from the disk alone: {@code --upsample}
     * never downloads it, as it can be larger than the image model, so one not on disk is a failure that says how to
     * pull it.
     *
     * @throws UsageException for a model without an upsampler, naming the sets that have one
     * @throws Main.Failure   when its upsampler isn't (all) on disk
     */
    static Map<String, Path> upsamplerFiles(String spec, FornaxHub hub) {
        var set = ModelCatalog.byName(spec).filter(m -> m.optionalGroup(ModelCatalog.UPSAMPLER).isPresent());
        if (set.isEmpty()) throw new UsageException("--upsample: " + spec + " has no prompt upsampler; "
                + upsamplerSets() + " has one");
        ModelStatus s = hub.status(set.get().group(ModelCatalog.UPSAMPLER));
        if (!s.available()) throw new Main.Failure(set.get().id() + "'s prompt upsampler is "
                + (s.state() == ModelStatus.State.PARTIAL ? "only partly downloaded" : "not downloaded")
                + ": pull it with fornax pull " + set.get().id() + " --with " + ModelCatalog.UPSAMPLER
                + ", or draw without --upsample.");
        return s.paths();
    }

    /** A loaded upsampler model, freed when closed. */
    interface Upsampler extends PromptUpsampler.Engine, AutoCloseable {
        @Override void close();
    }

    /** Loads the upsampler's model and its vision projector. */
    @FunctionalInterface
    interface UpsamplerLoader {
        Upsampler load(Path gguf, Path mmproj);
    }

    /**
     * The upsampler's caption for the prompt and references ({@link PromptUpsampler}), printed so the person sees what
     * is drawn and can reuse it. The model is loaded by {@code loader} and closed before this returns, so the image
     * model loads into the memory it had.
     */
    static String upsampled(Args a, Map<String, Path> files, String prompt, List<BufferedImage> refs, PrintStream err,
                            UpsamplerLoader loader) throws IOException {
        Map<String, String> systemPrompts;
        try { systemPrompts = PromptUpsampler.systemPrompts(files.get(ModelCatalog.UPSAMPLER_PROMPTS)); }
        catch (IllegalArgumentException e) { throw new Main.Failure(e.getMessage()); }
        Path gguf = files.get(ModelCatalog.UPSAMPLER_MODEL), mmproj = files.get(ModelCatalog.UPSAMPLER_MMPROJ);
        Fit.llama(a, gguf, mmproj, -1, PromptUpsampler.CONTEXT, err);
        err.println("[fornax] upsampling the prompt with " + Fmt.name(gguf.getFileName().toString()));
        long t0 = System.nanoTime();
        String caption;
        try (Upsampler model = loader.load(gguf, mmproj)) {
            caption = new PromptUpsampler(systemPrompts, model).upsample(prompt, refs);
        } catch (IllegalStateException e) {
            throw new Main.Failure(e.getMessage());
        }
        err.printf(Locale.ROOT, "[fornax] upsampled in %s:%n%s%n", Fmt.seconds(secs(t0)), caption);
        return caption;
    }

    /** The upsampler in llama.cpp's in-process vision chat, as {@code fornax see} runs a vision model. */
    static Upsampler llama(Path gguf, Path mmproj) {
        LlamaModel model = new LlamaModel(gguf.toString(), mmproj.toString(), -1, PromptUpsampler.CONTEXT);
        return new Upsampler() {
            @Override public String chatJson(String requestJson, List<BufferedImage> images) {
                return model.chatJson(requestJson, images.stream().map(LlamaModel.Image::of).toList(), null);
            }

            @Override public void close() { model.close(); }
        };
    }

    static int run(Args a, FornaxHub hub, PrintStream out, PrintStream err) throws IOException {
        String spec = a.positional(0);
        if (spec == null) throw new UsageException("which model? " + Models.kinds(Kind.IMAGE));
        String prompt = String.join(" ", a.rest(1)).strip();
        if (prompt.isEmpty()) throw new UsageException("what should it draw? Give a prompt");
        BufferedImage ref = a.option("ref", null) == null ? null : read(Path.of(a.option("ref", null)));
        var set = ModelCatalog.byName(spec);   // its defaults, and a missing --ref, before anything is downloaded
        if (set.isPresent() && set.get().kind() == Kind.IMAGE && needsRef(set.get()) && ref == null)
            throw new UsageException(set.get().id() + " edits an image: give it with --ref FILE");
        if (set.isPresent() && set.get().kind() == Kind.IMAGE && !ModelCatalog.takesRefImages(set.get()) && ref != null)
            throw new UsageException(set.get().id() + " takes no reference image: drop --ref");
        Job job = job(a, set.filter(m -> m.kind() == Kind.IMAGE).orElse(null), prompt, ref);
        // the upsampler is the person's to pull: refused here, before the image model downloads, if it isn't on disk
        Map<String, Path> upsampler = a.has(UPSAMPLE) ? upsamplerFiles(spec, hub) : null;
        Path file = OutFile.choose(a.option("out", null), Path.of(""), "image.png", ".png");
        var m = Models.fetch(spec, Kind.IMAGE, "image", false, hub, err, Main.terminal());
        Map<String, Path> files = a.option("text-encoder", null) == null ? m.files()
                : withEncoder(m, a.option("text-encoder", null), hub, err);
        if (upsampler != null)   // loaded, asked and freed before the image model loads: the two never share memory
            job = job.withPrompt(upsampled(a, upsampler, prompt, ref == null ? List.of() : List.of(ref), err, Image::llama));

        boolean terminal = Main.terminal();
        Fit.set(a, m.set(), files.values(), err);
        err.println("[fornax] loading " + m.set().id() + ": " + m.set().title());
        long t0 = System.nanoTime();
        try (var model = new DiffusionModel(config(files))) {
            err.printf(Locale.ROOT, "[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            if (terminal) DiffusionModel.onProgress((s, n, t) -> {
                err.printf(Locale.ROOT, "\r\033[K[fornax] step %d/%d (%.2fs/step)", s, n, t);
                err.flush();
            });
            long g0 = System.nanoTime();
            var img = model.generate(new DiffusionModel.Request(job.prompt(), job.width(), job.height(), job.steps(), job.cfg(),
                    job.seed(), ref == null ? List.of() : List.of(ref), Map.of())).get(0);
            double s = secs(g0);
            if (terminal) err.print("\r\033[K");
            ImageIO.write(img, "png", file.toFile());
            err.printf(Locale.ROOT, "[fornax] %dx%d, %d steps in %s (%.2fs/step), seed %d%n", job.width(), job.height(),
                    job.steps(), Fmt.seconds(s), s / job.steps(), job.seed());
        } finally {
            DiffusionModel.onProgress((s, n, t) -> {});
        }
        out.println(file);
        return 0;
    }

    /** The options, checked, with the defaults for m (null: a name {@link Models#fetch} will refuse) and the reference. */
    static Job job(Args a, ModelSet m, String prompt, BufferedImage ref) {
        // the engine refuses a longer one too (DiffusionModel.Request): this says so before a download or a load
        if (prompt.length() > Requests.MAX_IMAGE_PROMPT)
            throw new UsageException("the prompt can be at most " + Requests.MAX_IMAGE_PROMPT + " characters");
        int width = side(a, "width", ref == null ? 1024 : ref.getWidth() / 16 * 16);
        int height = side(a, "height", ref == null ? 1024 : ref.getHeight() / 16 * 16);
        int steps = a.intOption("steps", m == null ? 20 : steps(m));
        if (steps < 1) throw new UsageException("--steps must be at least 1");
        float cfg = a.floatOption("cfg", m == null ? 4.0f : (float) cfg(m));
        if (!(cfg >= 0)) throw new UsageException("--cfg must be 0 or more");
        long seed = a.intOption("seed", ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
        return new Job(prompt, width, height, steps, cfg, seed);
    }

    private static int side(Args a, String name, int fallback) {
        int v = a.intOption(name, fallback);
        if (v < 16 || v % 16 != 0) throw new UsageException("--" + name + " must be a multiple of 16, not " + v);
        return v;
    }

    /** The guidance scale the model is tuned for ({@link ModelCatalog#imageCfg}). */
    static double cfg(ModelSet m) { return ModelCatalog.imageCfg(m); }

    /** The steps the model takes ({@link ModelCatalog#imageSteps}). */
    static int steps(ModelSet m) { return ModelCatalog.imageSteps(m); }

    /** Whether the model edits an image rather than drawing one from nothing. */
    static boolean needsRef(ModelSet m) { return ModelCatalog.needsRefImage(m); }

    /** An image set's files as the engine takes them. */
    static DiffusionModel.Config config(Map<String, Path> files) {
        return DiffusionModel.Config.builder().diffusionModel(files.get("diffusion_model").toString())
                .vae(files.get("vae").toString()).llm(files.get("llm").toString()).build();
    }

    /**
     * The image set's files with {@code spec}'s text encoder in place of its own: a path, a reference (downloaded first
     * if need be) or a chat model's alias, checked against the set's own encoder before anything loads
     * ({@link TextEncoders#mismatch}), as stable-diffusion.cpp would load one of another shape and fail inside its graph.
     */
    static Map<String, Path> withEncoder(Models.Fetched m, String spec, FornaxHub hub, PrintStream err) throws IOException {
        Path own = m.file("llm");
        Path encoder = Models.fetch(spec, EnumSet.of(Kind.CHAT, Kind.VISION), "image --text-encoder", true, hub, err,
                Main.terminal()).file("gguf");
        var why = TextEncoders.refusal(m.set().id(), own, encoder);
        if (why.isPresent()) throw new Main.Failure(why.get());
        err.println("[fornax] text encoder: " + encoder.getFileName() + ", in place of " + own.getFileName());
        Map<String, Path> files = new LinkedHashMap<>(m.files());
        files.put("llm", encoder);
        return files;
    }

    private static BufferedImage read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new Main.Failure("no such image: " + file);
        BufferedImage img = ImageIO.read(file.toFile());
        if (img == null) throw new Main.Failure(file + " isn't an image Java can read (PNG, JPEG, BMP or GIF)");
        return img;
    }

    private static double secs(long t) { return (System.nanoTime() - t) / 1e9; }
}
