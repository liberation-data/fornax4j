package org.fornax4j.cli;

import org.fornax4j.MemoryCheck;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.sd.Mp4;
import org.fornax4j.sd.VideoGeneration;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code fornax video}: a clip from a prompt, with a video model set (LTX-2.5, through stable-diffusion.cpp), in this
 * process: no server. It renders by the set's recipe as a Fornax4j Server and Studio do ({@link VideoGeneration}), and
 * writes the mp4 with ffmpeg ({@link Mp4}).
 */
final class Video {
    static final Set<String> FLAGS = Set.of(Fit.FLAG);
    static final Set<String> OPTIONS = Set.of("out", "size", "frames", "fps", "steps", "cfg", "seed", "first", "last");
    static final Map<String, String> SHORT = Map.of("o", "out");

    static final String USAGE = """
            usage: fornax video <model> "prompt" [options]

            Makes a video clip from the prompt, with sound where the model makes it, and writes it as an mp4.
            <model> is a video alias (%s), or a fine-tune of one: ltx-2.5-distilled+org/repo:<variant>.
            A model that isn't downloaded yet is pulled first (see fornax list for sizes). Needs ffmpeg.

              -o, --out FILE       where to write it (default clip.mp4 here, numbered rather than overwrite one;
                                   a folder, or a name ending in /, puts clip.mp4 in it)
              --size WxH           the size it is drafted at (default %dx%d), multiples of 16; ltx-2.5-distilled
                                   refines its draft to twice that, so the default clip is %dx%d
              --frames N           8n + 1: 9, 17, 25, ... (default %d, %.1f s at %d fps)
              --fps N              frames a second (default %d)
              --steps N            default 8 for ltx-2.5-distilled, 20 for ltx-2.5-dev
              --cfg X              guidance scale: ltx-2.5-distilled takes 1 alone; default 3 for ltx-2.5-dev
              --seed N             default random; the seed is printed, to make the same clip again
              --first FILE         a picture to start from (PNG, JPEG, BMP or GIF), cropped to the clip's shape
              --last FILE          a picture to end on, taken as --first is; the same picture for both loops
              --force              load it even if it looks too big for the memory there is
            Ctrl+C stops it between steps.""".formatted(Models.ids(Kind.VIDEO), VideoRequest.WIDTH, VideoRequest.HEIGHT,
            VideoRequest.WIDTH * 2, VideoRequest.HEIGHT * 2, VideoRequest.FRAMES, VideoRequest.FRAMES / (double) VideoRequest.FPS,
            VideoRequest.FPS, VideoRequest.FPS);

    /** What a clip stopped with Ctrl+C says. */
    static final String STOPPED = "[fornax] stopped; nothing was written";

    private static final Pattern SIZE = Pattern.compile("(\\d{1,5})[xX×](\\d{1,5})");

    /** What to film: the request as a server checks it ({@link Requests#video}), with the seed chosen. */
    record Job(String prompt, int width, int height, int frames, int fps, Integer steps, Double cfg, long seed) {}

    static int run(Args a, FornaxHub hub, PrintStream out, PrintStream err) throws IOException {
        String spec = a.positional(0);
        if (spec == null) throw new UsageException("which model? " + Models.kinds(Kind.VIDEO));
        String prompt = String.join(" ", a.rest(1)).strip();
        if (prompt.isEmpty()) throw new UsageException("what should it film? Give a prompt");
        Models.checkKind(spec, java.util.EnumSet.of(Kind.VIDEO), "video", false);   // the wrong kind first, as fetch says it
        Job job = job(a, prompt);
        BufferedImage first = keyframe(a, "first", Requests.FIRST_FRAME), last = keyframe(a, "last", Requests.END_FRAME);
        // the recipe's refusals (a guidance the set doesn't take) before anything downloads, for a set known by name
        var known = Models.known(spec).filter(s -> s.kind() == Kind.VIDEO);
        if (known.isPresent()) recipe(known.get(), job);
        Path file = OutFile.choose(a.option("out", null), Path.of(""), "clip.mp4", ".mp4");
        // a name that is no model is said as fetch says it, before ffmpeg: a fine-tune (base+repo) or a set pulled as
        // one may still be fetched, so only a name that is neither is refused here
        if (known.isEmpty() && !spec.contains("+") && hub.savedSets().stream().noneMatch(s -> s.id().equals(spec)))
            throw new Main.Failure(ModelRef.tryParse(spec).isPresent()
                    ? spec + ": video loads a model set from the catalogue (its files come from several repos), not a reference; "
                            + "video takes " + Models.kinds(Kind.VIDEO)
                    : "No such model: " + spec + "\n  video takes " + Models.kinds(Kind.VIDEO));
        String ffmpeg = Mp4.find(null);   // before the set, which is tens of GB, is downloaded
        if (ffmpeg == null) throw new Main.Failure(Mp4.NO_FFMPEG);
        var m = Models.fetch(spec, Kind.VIDEO, "video", false, hub, err, Main.terminal());
        Recipe r = recipe(m.set(), job);

        if (!a.has(Fit.FLAG))   // its files, and what a clip takes besides, as a server counts the set in its budget
            Fit.refusals(() -> MemoryCheck.files("stable-diffusion", m.set().id(), m.files().values(),
                    VideoGeneration.ACTIVATION_BYTES, Fit.notice(err)));
        int w = VideoGeneration.clipSide(job.width(), r.twoStage()), h = VideoGeneration.clipSide(job.height(), r.twoStage());
        DiffusionModel.VideoRequest request = VideoGeneration.request(prompt, job.width(), job.height(), job.frames(),
                job.fps(), r.steps(), r.cfg(), job.seed(), r.twoStage(), r.strength(),
                r.twoStage() ? m.file("upscaler") : null);
        if (first != null) request = request.withInitImage(VideoGeneration.keyframe(Requests.FIRST_FRAME, first,
                job.width(), job.height(), r.twoStage(), ffmpeg));
        if (last != null) request = request.withEndImage(VideoGeneration.keyframe(Requests.END_FRAME, last,
                job.width(), job.height(), r.twoStage(), ffmpeg));
        err.printf(Locale.ROOT, "[fornax] %dx%d, %d frames at %d fps%s, seed %d%n", w, h, job.frames(), job.fps(),
                r.twoStage() ? " (drafted at " + (w / 2) + "x" + (h / 2) + ", then refined)" : "", job.seed());

        // stable-diffusion.cpp reads the weights as the clip starts, so the load's time is in the first step's
        err.println("[fornax] loading " + m.set().id() + ": " + m.set().title());
        long t0 = System.nanoTime();
        DiffusionModel.Video clip;
        try (var model = new DiffusionModel(VideoGeneration.config(m.files()::get))) {
            clip = film(model, request, err, Main.terminal());
        }
        if (clip == null) return 130;   // Ctrl+C: the hook has said so
        if (clip.frames().isEmpty()) throw new Main.Failure("the model made no frames");
        err.println("[fornax] writing the mp4");
        try { Mp4.write(clip, file, ffmpeg); }
        catch (IllegalStateException e) { throw new Main.Failure(e.getMessage()); }
        BufferedImage f0 = clip.frames().getFirst();
        err.println(Main.style.done(String.format(Locale.ROOT, "[fornax] saved %s (%dx%d, %s%s) in %s", file, f0.getWidth(), f0.getHeight(),
                Fmt.seconds(clip.seconds()), clip.audio() != null ? ", with audio" : "", Fmt.seconds(secs(t0)))));
        out.println(file);
        return 0;
    }

    /**
     * The clip, telling {@code err} each step on a terminal: the stage, the step, and about how long is left. Ctrl+C
     * stops the engine between steps and waits for it to let go of the model, so the process ends cleanly: null then.
     */
    static DiffusionModel.Video film(DiffusionModel model, DiffusionModel.VideoRequest request, PrintStream err,
                                     boolean terminal) {
        var stages = new VideoGeneration.Stages(request);
        var progress = new Progress(stages, err, terminal);
        AtomicBoolean stopped = new AtomicBoolean();
        CountDownLatch done = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            stopped.set(true);
            model.cancel();
            try { done.await(30, TimeUnit.SECONDS); }   // the engine stops at its next step; then the JVM may exit
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            // said here, as the JVM ends once its hooks have run, before the command's own thread would say it
            err.println(STOPPED);
        }, "fornax-video-stop");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            var clip = model.generateVideoAsync(request, progress::step).join();
            return stopped.get() ? null : clip;   // Ctrl+C as it finished: the hook says nothing was written, and none will be
        } catch (CancellationException e) {
            return null;
        } catch (CompletionException e) {
            if (stopped.get()) return null;
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error x) throw x;
            throw e;
        } finally {
            progress.end();
            done.countDown();
            try { Runtime.getRuntime().removeShutdownHook(hook); }
            catch (IllegalStateException shuttingDown) { /* the hook is running: it was Ctrl+C */ }
        }
    }

    /** A clip's progress line: "refine, step 2 of 3, about 40s left". */
    static final class Progress {
        private final VideoGeneration.Stages stages;
        private final PrintStream err;
        private final boolean terminal;
        private long firstAt;
        private double firstFraction = -1;

        Progress(VideoGeneration.Stages stages, PrintStream err, boolean terminal) {
            this.stages = stages;
            this.err = err;
            this.terminal = terminal;
        }

        synchronized void step(int step, int steps, float seconds) {
            int stage = stages.stage(step);
            if (!terminal) return;
            double f = stages.fraction(stage, step);
            long now = System.nanoTime();
            err.print("\r\033[K[fornax] " + line(stages.stages(), stage, step, steps, left(f, now)));
            err.flush();
        }

        /** Seconds left, from the pace since the first step; negative until there is one to go by. */
        private double left(double f, long now) {
            if (firstFraction < 0) { firstFraction = f; firstAt = now; return -1; }
            if (f <= firstFraction) return -1;
            double pace = (now - firstAt) / 1e9 / (f - firstFraction);
            return pace * (1 - f);
        }

        synchronized void end() { if (terminal) { err.print("\r\033[K"); err.flush(); } }

        /** One progress line's words. */
        static String line(int stageCount, int stage, int step, int steps, double secondsLeft) {
            String where = stageCount > 1 ? (stage == 1 ? "draft" : "refine") + ", step " : "step ";
            return where + step + " of " + steps
                    + (secondsLeft >= 0 ? ", about " + Fmt.seconds(Math.max(1, Math.round(secondsLeft))) + " left" : "");
        }
    }

    /** The set's recipe for this job: its steps and guidance where the job leaves them out, checked. */
    record Recipe(int steps, double cfg, boolean twoStage, double strength) {}

    /**
     * The set's recipe ({@link VideoGeneration#defaults}, a fine-tune's its base's) with the job's steps and guidance.
     *
     * @throws UsageException for a guidance the set doesn't take ({@link VideoGeneration#check})
     */
    static Recipe recipe(ModelSet set, Job job) {
        VideoGeneration.Defaults d = VideoGeneration.defaults(set);
        int steps = job.steps() != null ? job.steps() : d.steps();
        double cfg = job.cfg() != null ? job.cfg() : d.cfg();
        try { VideoGeneration.check(set.id(), d.twoStage(), d.cfgFixed(), d.twoStage(), cfg); }
        catch (IllegalArgumentException e) { throw new UsageException("--cfg: " + e.getMessage()); }
        return new Recipe(steps, cfg, d.twoStage(), d.strength());
    }

    /** The options, checked as a server checks a request ({@link Requests#video}), with the defaults filled in. */
    static Job job(Args a, String prompt) {
        int width = VideoRequest.WIDTH, height = VideoRequest.HEIGHT;
        String size = a.option("size", null);
        if (size != null) {
            Matcher s = SIZE.matcher(size.strip());
            if (!s.matches()) throw new UsageException("--size is width x height, such as 672x448, not " + size);
            width = Integer.parseInt(s.group(1));
            height = Integer.parseInt(s.group(2));
        }
        int frames = a.intOption("frames", VideoRequest.FRAMES), fps = a.intOption("fps", VideoRequest.FPS);
        Integer steps = a.option("steps", null) == null ? null : a.intOption("steps", 0);
        Double cfg = a.option("cfg", null) == null ? null : (double) a.floatOption("cfg", 0);
        long seed = a.intOption("seed", ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
        var r = new VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed, null, true);
        refusal(() -> Requests.video(r));
        return new Job(prompt, width, height, frames, fps, steps, cfg, seed);
    }

    /** A request's refusal as a usage error, naming the option it is about where the message names it the API's way. */
    private static void refusal(Runnable check) {
        try { check.run(); }
        catch (IllegalArgumentException e) {
            String m = e.getMessage();
            if (m.startsWith("width and height")) m = "--size: " + m;
            else if (m.startsWith("frames")) m = "--frames: " + m;
            else if (m.startsWith("fps")) m = "--fps: " + m;
            else if (m.startsWith("steps")) m = "--steps: " + m;
            else if (m.startsWith("cfg_scale")) m = "--cfg: " + m.replace("cfg_scale", "guidance");
            else if (m.startsWith("seed")) m = "--seed: " + m;
            throw new UsageException(m);
        }
    }

    /**
     * The picture {@code --first} or {@code --last} names, read and its shape checked ({@link Requests#keyframeSize}),
     * before anything downloads; null for none. {@code frame} names it in a refusal of its shape.
     */
    private static BufferedImage keyframe(Args a, String option, String frame) throws IOException {
        String file = a.option(option, null);
        if (file == null) return null;
        BufferedImage img = read(Path.of(file));
        refusal(() -> Requests.keyframeSize(frame, img.getWidth(), img.getHeight()));
        return img;
    }

    private static BufferedImage read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new Main.Failure("no such picture: " + file);
        BufferedImage img = ImageIO.read(file.toFile());
        if (img == null) throw new Main.Failure(file + " isn't a picture Java can read (PNG, JPEG, BMP or GIF)");
        return img;
    }

    private static double secs(long t) { return (System.nanoTime() - t) / 1e9; }
}
