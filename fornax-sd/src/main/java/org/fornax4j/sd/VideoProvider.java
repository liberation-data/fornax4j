package org.fornax4j.sd;

import org.fornax4j.FailableModel;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.GpuWork;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.Capability;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.Model;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoProgress.Phase;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.sd.internal.ImageEdits;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * fornax-api's video in-process, through stable-diffusion.cpp: with fornax-sd on the classpath, {@code Fornax.open()}
 * runs a catalogue video set ({@code ltx-2.5-distilled}, {@code ltx-2.5-dev}) as a {@link VideoMaker}, with the set's
 * recommended recipe ({@link VideoGeneration}, as Fornax Studio renders it), and makes its mp4 with ffmpeg
 * ({@link Mp4}). {@link InProcessProvider} has the rest: names, downloads, the pool, closing.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class VideoProvider extends InProcessProvider {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) { return new VideoProvider(shared); }
    }

    /** What a clip takes besides the set's files, counted in its size in the pool's budget ({@link VideoGeneration#ACTIVATION_BYTES}). */
    static final long ACTIVATION_BYTES = VideoGeneration.ACTIVATION_BYTES;

    /**
     * A loaded set, as the provider calls it: stable-diffusion.cpp's model ({@link #engine}), or a test's stand-in, so
     * that the provider's wiring runs without the native library. A {@link FailableModel}, as its model is: one whose
     * computation failed part-way isn't lent again, but closed, and the next call loads the set again.
     */
    interface Engine extends FailableModel, GpuWork {
        /** The clip, on the model's own thread, telling {@code onStep} each step; cancelling the future stops the run. */
        CompletableFuture<DiffusionModel.Video> film(DiffusionModel.VideoRequest request, Sd.ProgressSink onStep);

        /** Stops the run in progress, from another thread. */
        void cancel();

        /** A test's stand-in that never fails needn't say so. */
        @Override default boolean failed() { return false; }

        @Override void close();
    }

    /** What the pool holds: the engine, and the set's files, for the upscaler two-stage refines with. */
    private record Loaded(Engine engine, Found found) implements FailableModel, GpuWork {
        @Override public boolean failed() { return engine.failed(); }

        @Override public void bindTurn(GpuGate.Turn turn) { engine.bindTurn(turn); }

        @Override public boolean onGpu() { return engine.onGpu(); }

        @Override public String failure() { return engine.failure(); }

        @Override public boolean keepsMemory() { return engine.keepsMemory(); }

        @Override public void close() { engine.close(); }
    }

    private final Function<Found, Engine> engines;
    /** The ffmpeg to make the mp4 with, looked for at each call ({@link Mp4#find}): null for none. */
    private final Supplier<String> ffmpeg;
    /** The pace each video set has kept in this process, by stage and for its decode and encode ({@link VideoEstimate}). */
    private final Pace pace = new Pace();

    VideoProvider(Shared shared) { this(shared, VideoProvider::engine, () -> Mp4.find(null)); }

    VideoProvider(Shared shared, Function<Found, Engine> engines, Supplier<String> ffmpeg) {
        super(shared, EnumSet.of(Capability.VIDEO));
        this.engines = engines;
        this.ffmpeg = ffmpeg;
    }

    /** A catalogue video set, loaded with its audio VAE ({@link VideoGeneration#load}). */
    static Engine engine(Found f) {
        DiffusionModel model = VideoGeneration.load(f);
        return new Engine() {
            @Override public CompletableFuture<DiffusionModel.Video> film(DiffusionModel.VideoRequest r, Sd.ProgressSink onStep) {
                return model.generateVideoAsync(r, onStep);
            }

            @Override public void cancel() { model.cancel(); }

            @Override public void bindTurn(GpuGate.Turn turn) { model.bindTurn(turn); }

            @Override public boolean onGpu() { return model.onGpu(); }

            @Override public boolean failed() { return model.failed(); }

            @Override public String failure() { return model.failure(); }

            @Override public boolean keepsMemory() { return model.keepsMemory(); }

            @Override public void close() { model.close(); }
        };
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    @Override protected AutoCloseable load(Found f) { return new Loaded(engines.apply(f), f); }

    @Override protected void stop(AutoCloseable model) { ((Loaded) model).engine().cancel(); }

    @Override protected long extraBytes(Found f) { return ACTIVATION_BYTES; }

    /**
     * A request ready for the engine but for the upscaler's file, which is known once the set is found: checked, with the
     * set's defaults where it leaves them out, and its first and end frames made the clip's, all before anything loads.
     */
    record Plan(String prompt, int width, int height, int frames, int fps, int steps, double cfg, long seed,
                boolean twoStage, double strength, BufferedImage first, BufferedImage end, boolean audio, String ffmpeg) {
        DiffusionModel.VideoRequest request(Found found) {
            Path upscaler = twoStage ? found.file("upscaler") : null;
            var r = VideoGeneration.request(prompt, width, height, frames, fps, steps, cfg, seed, twoStage, strength, upscaler);
            if (first != null) r = r.withInitImage(first);
            return end == null ? r : r.withEndImage(end);
        }
    }

    /**
     * The request checked as a server checks it ({@link Requests#video}), then as the set's recipe takes it
     * ({@link VideoGeneration#check}), then whether there is an ffmpeg; its first and end frames decoded and made the
     * clip's ({@link VideoGeneration#keyframe}).
     *
     * @throws IllegalArgumentException for a request either refuses, or a first or end frame that doesn't decode
     * @throws IllegalStateException    when there is no ffmpeg to make the mp4 with
     */
    Plan plan(String id, VideoRequest r) {
        Requests.video(r);
        ModelSet set = ModelCatalog.require(id);
        VideoGeneration.Defaults d = VideoGeneration.defaults(set);
        int steps = r.steps() != null ? r.steps() : d.steps();
        double cfg = r.cfgScale() != null ? r.cfgScale() : d.cfg();
        VideoGeneration.check(set.title(), d.twoStage(), d.cfgFixed(), d.twoStage(), cfg);
        String ff = ffmpeg.get();
        if (ff == null)
            throw new IllegalStateException(Mp4.NO_FFMPEG);
        long seed = r.seed() != null ? r.seed() : ImageGeneration.randomSeed();
        // the engine's own check of the prompt, before anything loads
        VideoGeneration.request(r.prompt(), r.width(), r.height(), r.frames(), r.fps(), steps, cfg, seed, false, d.strength(), null);
        BufferedImage first = keyframe(Requests.FIRST_FRAME, r.image(), r, d.twoStage(), ff);
        BufferedImage end = keyframe(Requests.END_FRAME, r.endImage(), r, d.twoStage(), ff);
        return new Plan(r.prompt(), r.width(), r.height(), r.frames(), r.fps(), steps, cfg, seed, d.twoStage(),
                d.strength(), first, end, r.audio(), ff);
    }

    /** A first or end frame decoded and made the clip's ({@link VideoGeneration#keyframe}); null for none. */
    private static BufferedImage keyframe(String frame, Image picture, VideoRequest r, boolean twoStage,
                                          String ffmpeg) {
        if (picture == null) return null;
        try {
            return VideoGeneration.keyframe(frame, ImageEdits.decode(List.of(picture)).getFirst(), r.width(), r.height(),
                    twoStage, ffmpeg);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * The clip, on the loaded set: its frames by the plan, then its mp4, telling {@code progress} each step and as it
     * encodes. {@code out}, the caller's future for an async call (null for a call on the caller's thread), cancels the
     * engine's run when it is cancelled, as {@link DiffusionProvider}'s images do.
     */
    private Video make(Loaded m, Plan plan, Consumer<VideoProgress> progress, CompletableFuture<Video> out) {
        if (out != null && out.isDone()) throw new CancellationException("cancelled before it started");
        DiffusionModel.VideoRequest request = plan.request(m.found());
        var stages = new VideoGeneration.Stages(request);
        int[] stageSteps = new int[stages.stages()];
        for (int i = 0; i < stageSteps.length; i++) stageSteps[i] = stages.steps(i + 1);
        var estimate = new VideoEstimate(stageSteps, plan.width(), plan.height(), plan.frames(), m.found().id(), pace,
                System::nanoTime);
        CompletableFuture<DiffusionModel.Video> engine = m.engine().film(request, (s, n, secs) -> {
            int stage = stages.stage(s);
            estimate.step(stage, secs);
            progress.accept(new VideoProgress(Phase.GENERATING, 0, s, n, stage, stages.stages(), stages.fraction(stage, s),
                    estimate.remaining(stage, s)));
        });
        if (out != null) out.whenComplete((x, e) -> { if (out.isCancelled()) engine.cancel(true); });
        DiffusionModel.Video clip;
        try { clip = engine.join(); }
        catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw e;
        }
        checkOpen();   // closed meanwhile: what came back is cut short
        if (out != null && out.isCancelled()) throw new CancellationException("cancelled");
        if (clip.frames().isEmpty()) throw new IllegalStateException("the model made no frames");
        int last = stages.stages();
        progress.accept(new VideoProgress(Phase.ENCODING, 0, stages.steps(last), stages.steps(last), last, last, 1,
                estimate.encoding()));
        byte[] mp4;
        try { mp4 = Mp4.encode(clip, plan.ffmpeg(), plan.audio()); }
        catch (IOException e) { throw new UncheckedIOException(e); }
        estimate.done();
        BufferedImage f0 = clip.frames().getFirst();
        return new Video(mp4, f0.getWidth(), f0.getHeight(), clip.frames().size(), clip.fps(), clip.seconds(),
                request.seed(), plan.audio() && clip.audio() != null);
    }

    /** A catalogue video set as a {@link VideoMaker}. */
    final class Handle extends InProcessProvider.Handle implements VideoMaker {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Video video(VideoRequest request) {
            need(Capability.VIDEO);
            Plan plan = plan(id(), request);
            return call(id(), Capability.VIDEO, (Loaded m) -> make(m, plan, p -> {}, null));
        }

        /**
         * Cancelling the future stops the clip between the engine's steps ({@link #make}). A clip that waits its turn
         * for the set, held by another call, is told {@link Phase#QUEUED} once first, its place unknown (the pool's line
         * says it waits, not behind how many); one that loads it, {@link Phase#LOADING}, with what the load unloaded to
         * make room and about how long it will take ({@link VideoProgress#loadReport}).
         */
        @Override public CompletableFuture<Video> videoAsync(VideoRequest request, Consumer<VideoProgress> progress) {
            need(Capability.VIDEO);
            Objects.requireNonNull(progress, "progress");
            Plan plan = plan(id(), request);
            int stages = plan.twoStage() ? 2 : 1;
            LoadListener loads = new LoadListener() {
                @Override public void waiting() { progress.accept(new VideoProgress(Phase.QUEUED, -1, 0, 0, 1, stages, 0)); }

                @Override public void loading() { told(null); }

                @Override public void loading(java.util.function.Supplier<org.fornax4j.api.LoadReport> report) {
                    told(report.get());
                }

                private void told(org.fornax4j.api.LoadReport report) {
                    progress.accept(new VideoProgress(Phase.LOADING, 0, 0, 0, 1, stages, 0, null, report));
                }

                @Override public void loaded(java.time.Duration took) {}
            };
            return callAsync(id(), Capability.VIDEO, loads,
                    (Loaded m, CompletableFuture<Video> out) -> make(m, plan, progress, out));
        }
    }
}
