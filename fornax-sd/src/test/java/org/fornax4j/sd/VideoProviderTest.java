package org.fornax4j.sd;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoProgress.Phase;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * fornax-sd's video provider without a model or the native library: what it opens and lists, what it refuses before
 * loading anything, and, with a stand-in engine, the recipe it asks for, the progress it tells, the mp4 it makes (with
 * the ffmpeg here, if any) and a cancel.
 */
class VideoProviderTest {
    static final String DISTILLED = "ltx-2.5-distilled", DEV = "ltx-2.5-dev";

    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();
    /** What the stand-in engines were asked for, in order. */
    final List<DiffusionModel.VideoRequest> asked = new CopyOnWriteArrayList<>();
    /** The sets loaded, in order. */
    final List<String> loaded = new CopyOnWriteArrayList<>();
    /** Counted down by a stand-in engine after its first step, which then waits until it is cancelled (or 10 s). */
    volatile CountDownLatch holding;
    final CountDownLatch firstStep = new CountDownLatch(1);
    volatile boolean cancelled;

    @AfterEach
    void closeShared() { shared.close(); }

    VideoProvider provider(Supplier<String> ffmpeg) { return provider(this::engine, ffmpeg); }

    VideoProvider provider(java.util.function.Function<Found, VideoProvider.Engine> engines, Supplier<String> ffmpeg) {
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new VideoProvider(shared, engines, ffmpeg);
    }

    VideoProvider provider() { return provider(() -> Mp4.find(null)); }

    /**
     * A stand-in for stable-diffusion.cpp's model: a step at a time as the request's schedule has them (its sigmas, then
     * the refine's), then frames at twice the size when it refines, and a tone with them.
     */
    VideoProvider.Engine engine(Found f) {
        loaded.add(f.id());
        return new VideoProvider.Engine() {
            @Override public CompletableFuture<DiffusionModel.Video> film(DiffusionModel.VideoRequest r, Sd.ProgressSink onStep) {
                asked.add(r);
                var out = new CompletableFuture<DiffusionModel.Video>();
                Thread.ofPlatform().start(() -> {
                    try { out.complete(clip(r, onStep, out)); }
                    catch (Throwable t) { out.completeExceptionally(t); }
                });
                return out;
            }

            @Override public void cancel() { cancelled = true; }

            @Override public void close() {}
        };
    }

    private DiffusionModel.Video clip(DiffusionModel.VideoRequest r, Sd.ProgressSink onStep, CompletableFuture<?> run)
            throws InterruptedException {
        var stages = new VideoGeneration.Stages(r);
        for (int stage = 1; stage <= stages.stages(); stage++)
            for (int s = 1; s <= stages.steps(stage); s++) {
                if (run.isCancelled() || cancelled) throw new CancellationException("sd_generate_video was cancelled");
                onStep.progress(s, stages.steps(stage), 0.01f);
                firstStep.countDown();
                CountDownLatch hold = holding;
                if (hold != null) hold.await(10, TimeUnit.SECONDS);
            }
        boolean hires = stages.stages() == 2;
        int w = hires ? r.width() * 2 : r.width(), h = hires ? r.height() * 2 : r.height();
        List<BufferedImage> frames = new ArrayList<>();
        for (int i = 0; i < r.frames(); i++) {
            var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, i * 20 << 16 | x << 8 | y);
            frames.add(img);
        }
        int rate = 48000, n = (int) ((double) r.frames() / r.fps() * rate);
        float[] tone = new float[n];
        for (int i = 0; i < n; i++) tone[i] = (float) (0.2 * Math.sin(2 * Math.PI * 440 * i / (double) rate));
        return new DiffusionModel.Video(frames, r.fps(), new Audio(tone, tone.clone(), rate));
    }

    /** A catalogue set's files in the test's Hugging Face cache, at the commits it pins: as a download leaves them. */
    void downloaded(String id) throws Exception {
        for (var part : ModelCatalog.byName(id).orElseThrow().parts()) {
            var s = part.sources().getFirst();
            Path r = dir.resolve("hf/models--" + s.repo().replace("/", "--"));
            Files.createDirectories(r.resolve("snapshots/" + s.revision() + "/" + s.file()).getParent());
            Files.createDirectories(r.resolve("refs"));
            Files.writeString(r.resolve("refs/main"), s.revision());
            Files.write(r.resolve("snapshots/" + s.revision() + "/" + s.file()), new byte[] {0});
        }
    }

    static boolean hasFfmpeg() { return Mp4.available(); }

    static Image png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return Image.of(out.toByteArray());
    }

    private static boolean has(byte[] mp4, String box) {
        return new String(mp4, StandardCharsets.ISO_8859_1).contains(box);
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == VideoProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.VIDEO), fornax.videoMaker(DISTILLED).capabilities());
        }
    }

    @Test
    void opensVideoSetsOnly() {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.VIDEO), p.capabilities());
            assertEquals(Set.of(Capability.VIDEO), p.open(DISTILLED).capabilities());
            assertEquals(Set.of(Capability.VIDEO), p.open("video:ltx-2.5-dev").capabilities());
            assertNull(p.open("flux2-klein"));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("org/name:TAG"));
            var image = new DiffusionProvider(shared);
            assertNull(image.open(DISTILLED), "the image provider leaves video to this one");
        }
    }

    /** A downloaded set is listed with VIDEO, as a video model, its size its files and what a clip takes besides. */
    @Test
    void listsADownloadedSetWithWhatAClipTakes() throws Exception {
        downloaded(DISTILLED);
        try (var p = provider()) {
            List<ModelInfo> models = p.models();
            assertEquals(List.of(DISTILLED), models.stream().map(ModelInfo::id).toList());
            ModelInfo m = models.getFirst();
            assertEquals(Set.of(Capability.VIDEO), m.capabilities());
            assertEquals("video", m.kind());
            assertEquals(ModelInfo.State.NOT_LOADED, m.state());
            long files = ModelCatalog.require(DISTILLED).parts().size();   // a byte a file
            assertEquals(files, m.diskBytes());
            assertEquals(files + VideoProvider.ACTIVATION_BYTES, m.sizeBytes());
            assertTrue(VideoProvider.ACTIVATION_BYTES > 5L << 30, "" + VideoProvider.ACTIVATION_BYTES);
        }
    }

    /** No native library here: a call that got as far as loading would be counted in {@link #loaded}. */
    @Test
    void refusesARequestBeforeLoadingAnything() throws Exception {
        try (var p = provider(() -> "/no/ffmpeg/needed/to/refuse")) {
            VideoMaker m = p.open(DISTILLED).as(VideoMaker.class);
            assertEquals("prompt is required", assertThrows(IllegalArgumentException.class, () -> m.video(" ")).getMessage());
            assertEquals("frames are 8n + 1, from 9 to 313", assertThrows(IllegalArgumentException.class,
                    () -> m.videoAsync(VideoRequest.of("a").withFrames(10), x -> {})).getMessage());
            assertEquals("width and height are multiples of 16, from 128 to 1536", assertThrows(IllegalArgumentException.class,
                    () -> m.video(VideoRequest.of("a").withSize(100, 128))).getMessage());
            var file = assertThrows(IllegalArgumentException.class, () -> m.video("a <image:/etc/passwd>"));
            assertTrue(file.getMessage().startsWith("prompt may not name a file"), file.getMessage());
            var guidance = assertThrows(IllegalArgumentException.class, () -> m.video(VideoRequest.of("a").withCfgScale(3)));
            assertEquals("LTX-2.5 22B (recommended) is made for a guidance (cfg) of 1, and this is 3.0", guidance.getMessage());
            var tooSmall = assertThrows(IllegalArgumentException.class, () -> m.video(VideoRequest.of("a").withImage(png(500, 60))));
            assertTrue(tooSmall.getMessage().startsWith("the first frame is too small"), tooSmall.getMessage());
            var endTooLong = assertThrows(IllegalArgumentException.class, () -> m.video(VideoRequest.of("a").withEndImage(png(64, 160))));
            assertTrue(endTooLong.getMessage().startsWith("the end frame is too long"), endTooLong.getMessage());
            assertThrows(UnsupportedCapabilityException.class, () -> p.open(DISTILLED).as(org.fornax4j.api.ImageMaker.class));
            assertEquals(List.of(), loaded);
        }
    }

    /** Without ffmpeg nothing loads: the request fails up front, naming it, sync and async alike. */
    @Test
    void withoutFfmpegItFailsUpFrontNamingIt() throws Exception {
        downloaded(DISTILLED);
        try (var p = provider(() -> null)) {
            VideoMaker m = p.open(DISTILLED).as(VideoMaker.class);
            var e = assertThrows(IllegalStateException.class, () -> m.video(VideoRequest.of("a kiln")));
            assertTrue(e.getMessage().contains("needs ffmpeg"), e.getMessage());
            var async = assertThrows(IllegalStateException.class, () -> m.videoAsync(VideoRequest.of("a kiln"), x -> {}));
            assertEquals(e.getMessage(), async.getMessage());
            // a request's own fault is still the request's
            assertThrows(IllegalArgumentException.class, () -> m.video(VideoRequest.of("a").withFps(0)));
            assertEquals(List.of(), loaded);
        }
    }

    /**
     * A set whose computation failed part-way (the shim's FORNAX_SD_DEAD, a ModelFailedException) isn't lent again: the
     * pool closes it, and the next clip loads the set again (#592).
     */
    @Test
    void aSetThatFailedPartWayIsClosedAndTheNextClipLoadsItAgain() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        downloaded(DISTILLED);
        List<Boolean> closed = new CopyOnWriteArrayList<>();
        java.util.function.Function<Found, VideoProvider.Engine> failsFirst = f -> {
            VideoProvider.Engine real = engine(f);
            if (loaded.size() > 1) return real;
            var failed = new java.util.concurrent.atomic.AtomicBoolean();
            return new VideoProvider.Engine() {
                @Override public CompletableFuture<DiffusionModel.Video> film(DiffusionModel.VideoRequest r, Sd.ProgressSink onStep) {
                    failed.set(true);
                    return CompletableFuture.failedFuture(new org.fornax4j.ModelFailedException(
                            "sd_generate_video failed: " + org.fornax4j.ModelFailedException.class.getSimpleName()));
                }

                @Override public void cancel() {}

                @Override public boolean failed() { return failed.get(); }

                @Override public void close() { closed.add(true); }
            };
        };
        try (var p = provider(failsFirst, () -> Mp4.find(null))) {
            VideoMaker m = p.open(DISTILLED).as(VideoMaker.class);
            var request = VideoRequest.of("a potter at a wheel").withSize(128, 128).withFrames(9).withFps(8).withSeed(7);
            assertThrows(org.fornax4j.api.ModelFailedException.class, () -> m.video(request));
            assertNotNull(m.video(request));
            assertEquals(List.of(true), closed, "the failed set was closed, not lent again");
            assertEquals(List.of(DISTILLED, DISTILLED), loaded, "and the next clip loaded it again");
        }
    }

    /**
     * The distilled set's two-stage recipe, as Studio renders it: the draft's sigmas, the set's upscaler, a tiled decode;
     * its progress through both stages; and an mp4 twice the draft's size, with sound.
     */
    @Test
    void theDistilledSetRunsTwoStagesAndGivesAnMp4WithSound() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        downloaded(DISTILLED);
        try (var p = provider()) {
            List<VideoProgress> told = new CopyOnWriteArrayList<>();
            var request = VideoRequest.of("a potter at a wheel").withSize(128, 128).withFrames(9).withFps(8).withSeed(7);
            Video v = p.open(DISTILLED).as(VideoMaker.class).videoAsync(request, told::add).get(60, TimeUnit.SECONDS);

            DiffusionModel.VideoRequest r = asked.getFirst();
            var recipe = VideoGeneration.request("a potter at a wheel", 128, 128, 9, 8, 8, 1.0, 7, true, 0.7,
                    Path.of(r.extra().get("hires.model_path").toString()));
            assertEquals(recipe.extra().keySet(), r.extra().keySet());
            assertEquals("euler_a", r.extra().get("sample.method"));
            assertEquals("model", r.extra().get("hires.upscaler"));
            assertTrue(r.extra().get("hires.model_path").toString().endsWith("ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors"));
            assertEquals(true, r.extra().get("vae_tiling.enabled"));
            assertEquals(0.7, r.extra().get("strength"));
            assertEquals(1.0, r.cfg(), "the set's own guidance");
            assertEquals(8, r.steps());
            assertEquals(7, r.seed());
            assertNull(r.initImage());
            assertNull(r.endImage());
            assertEquals(List.of(DISTILLED), loaded);

            assertEquals(Phase.LOADING, told.getFirst().phase(), "it loaded the set");
            assertEquals(0, told.getFirst().fraction());
            assertNotNull(told.getFirst().loadReport(), "the load's report, what it unloaded and how long it takes (#733)");
            assertEquals(DISTILLED, told.getFirst().loadReport().model());
            assertEquals(List.of(), told.getFirst().loadReport().unloaded(), "there was room");
            var steps = told.stream().filter(t -> t.phase() == Phase.GENERATING).toList();
            assertEquals(8 + 3, steps.size());
            assertEquals(List.of(1, 8, 1, 2), List.of(steps.getFirst().stage(), steps.getFirst().steps(),
                    steps.getFirst().step(), steps.getFirst().stages()));
            var refine = steps.get(8);
            assertEquals(List.of(2, 1, 3), List.of(refine.stage(), refine.step(), refine.steps()));
            for (int i = 1; i < steps.size(); i++) assertTrue(steps.get(i).fraction() > steps.get(i - 1).fraction());
            assertEquals(1.0, steps.getLast().fraction());
            assertEquals(Phase.ENCODING, told.getLast().phase());

            assertEquals("ftyp", new String(v.mp4(), 4, 4, StandardCharsets.ISO_8859_1));
            assertTrue(has(v.mp4(), "mp4a"), "an AAC track");
            assertEquals(List.of(256, 256, 9, 8), List.of(v.width(), v.height(), v.frames(), v.fps()), "twice the draft");
            assertEquals(9 / 8.0, v.seconds());
            assertEquals(7, v.seed());
            assertTrue(v.audio());

            // an end frame alone is made the refine's size, as a first frame is: the engine halves it for the draft
            p.open(DISTILLED).as(VideoMaker.class).video(request.withEndImage(png(300, 200)));
            var end = asked.get(1);
            assertNull(end.initImage());
            assertEquals("256x256", end.endImage().getWidth() + "x" + end.endImage().getHeight(), "the refine's size");
        }
    }

    /**
     * Dev's one pass at its own steps and guidance; without sound, the loaded set is the same one, its track left out of
     * the mp4; a first and an end frame each made the clip's size; and a random seed when none is asked for.
     */
    @Test
    void devRunsOnePassAndWithoutSoundKeepsTheSetAndDropsTheTrack() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        downloaded(DEV);
        try (var p = provider()) {
            VideoMaker m = p.open(DEV).as(VideoMaker.class);
            var request = VideoRequest.of("rain").withSize(144, 128).withFrames(9).withFps(8).withAudio(false)
                    .withImage(png(300, 200)).withEndImage(png(200, 300));
            Video v = m.video(request);
            DiffusionModel.VideoRequest r = asked.getFirst();
            assertEquals(20, r.steps());
            assertEquals(3.0, r.cfg());
            assertEquals("euler", r.extra().get("sample.method"));
            assertNull(r.extra().get("hires.enabled"));
            assertNull(r.extra().get("sample.sigmas"));
            assertEquals("160x128", r.initImage().getWidth() + "x" + r.initImage().getHeight(), "LTX's multiples of 32");
            assertEquals("160x128", r.endImage().getWidth() + "x" + r.endImage().getHeight(), "the end frame as the first");
            assertFalse(v.audio());
            assertFalse(has(v.mp4(), "mp4a"), "no sound track");
            assertEquals(List.of(144, 128), List.of(v.width(), v.height()));
            assertTrue(v.seed() >= 0 && v.seed() < Integer.MAX_VALUE, "" + v.seed());

            m.video(request.withAudio(true).withImage(null).withSteps(4).withCfgScale(2.5).withSeed(3));
            assertNull(asked.get(1).initImage());
            assertNotNull(asked.get(1).endImage(), "an end frame without a first");
            assertEquals(List.of(DEV), loaded, "the same set, with sound or without");
            assertEquals(4, asked.get(1).steps());
            assertEquals(2.5, asked.get(1).cfg());
        }
    }

    /** Cancelling the future stops the engine's run between its steps, and the set is free for the next clip. */
    @Test
    void cancellingTheFutureStopsTheClip() throws Exception {
        downloaded(DISTILLED);
        holding = new CountDownLatch(1);
        try (var p = provider(() -> "/usr/bin/false")) {   // never reached: the clip is cancelled before its mp4
            VideoMaker m = p.open(DISTILLED).as(VideoMaker.class);
            var request = VideoRequest.of("a kiln").withSize(128, 128).withFrames(9);
            CompletableFuture<Video> f = m.videoAsync(request, x -> {});
            assertTrue(firstStep.await(30, TimeUnit.SECONDS), "the clip began");
            assertTrue(f.cancel(true));
            holding.countDown();
            assertThrows(CancellationException.class, f::join);
            assertTrue(f.isCancelled());
            holding = null;
            cancelled = false;
            // the next clip leases the set: it was given back
            var next = m.videoAsync(request.withSeed(1), x -> {});
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> next.get(30, TimeUnit.SECONDS));
            assertTrue(e.getCause().getMessage().contains("ffmpeg"), "it got as far as the mp4: " + e.getCause());
            assertEquals(2, asked.size());
            assertEquals(List.of(DISTILLED), loaded);
        }
    }

    /**
     * Two clips asked of one VideoMaker at once: the set loads once, the second waits for the first to give it back, and
     * each caller is told its own clip's steps alone, so neither's stages are thrown off by the other's.
     */
    @Test
    void twoClipsAtOnceTakeTurnsAndEachIsToldItsOwnSteps() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        downloaded(DISTILLED);
        holding = new CountDownLatch(1);
        try (var p = provider()) {
            VideoMaker m = p.open(DISTILLED).as(VideoMaker.class);
            var request = VideoRequest.of("a kiln").withSize(128, 128).withFrames(9).withFps(8);
            List<VideoProgress> toldA = new CopyOnWriteArrayList<>(), toldB = new CopyOnWriteArrayList<>();
            CompletableFuture<Video> a = m.videoAsync(request.withSeed(1), toldA::add);
            assertTrue(firstStep.await(30, TimeUnit.SECONDS), "the first clip began");
            CompletableFuture<Video> b = m.videoAsync(request.withSeed(2), toldB::add);
            assertThrows(java.util.concurrent.TimeoutException.class, () -> b.get(500, TimeUnit.MILLISECONDS));
            assertEquals(1, asked.size(), "the second waits for the set");
            holding.countDown();
            assertEquals(1, a.get(60, TimeUnit.SECONDS).seed());
            assertEquals(2, b.get(60, TimeUnit.SECONDS).seed());
            assertEquals(List.of(DISTILLED), loaded);
            assertEquals(Phase.LOADING, toldA.getFirst().phase(), "the first had the set to itself: not queued");
            assertEquals(Phase.QUEUED, toldB.getFirst().phase(), "the second waited its turn");
            for (var told : List.of(toldA, toldB)) {
                var steps = told.stream().filter(t -> t.phase() == Phase.GENERATING)
                        .map(t -> t.stage() + ":" + t.step()).toList();
                assertEquals(List.of("1:1", "1:2", "1:3", "1:4", "1:5", "1:6", "1:7", "1:8", "2:1", "2:2", "2:3"), steps);
                assertEquals(Phase.ENCODING, told.getLast().phase());
            }
        }
    }

    /**
     * A clip asked while another holds the set is told {@link Phase#QUEUED} once, first, its place unknown in-process
     * (-1), and nothing more until its turn; from then on each phase it is told is at 0, running. The first, which had
     * the set free, is never told it queued. With no ffmpeg here, each fails at its mp4, after its steps.
     */
    @Test
    void aClipThatWaitsItsTurnIsToldItIsQueuedOnceFirst() throws Exception {
        downloaded(DEV);
        holding = new CountDownLatch(1);
        try (var p = provider(() -> "/usr/bin/false")) {
            VideoMaker m = p.open(DEV).as(VideoMaker.class);
            var request = VideoRequest.of("a kiln").withSize(128, 128).withFrames(9).withSteps(2);
            List<VideoProgress> toldA = new CopyOnWriteArrayList<>(), toldB = new CopyOnWriteArrayList<>();
            CountDownLatch queued = new CountDownLatch(1);
            CompletableFuture<Video> a = m.videoAsync(request.withSeed(1), toldA::add);
            assertTrue(firstStep.await(30, TimeUnit.SECONDS), "the first clip began");
            CompletableFuture<Video> b = m.videoAsync(request.withSeed(2), t -> {
                toldB.add(t);
                if (t.phase() == Phase.QUEUED) queued.countDown();
            });
            assertTrue(queued.await(30, TimeUnit.SECONDS), "told it waits");
            assertEquals(List.of(new VideoProgress(Phase.QUEUED, -1, 0, 0, 1, 1, 0)), toldB, "that alone, while it waits");
            holding.countDown();
            for (var f : List.of(a, b)) {
                var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> f.get(60, TimeUnit.SECONDS));
                assertTrue(e.getCause().getMessage().contains("ffmpeg"), "it got as far as the mp4: " + e.getCause());
            }
            assertTrue(toldA.stream().noneMatch(t -> t.phase() == Phase.QUEUED), toldA.toString());
            assertEquals(1, toldB.stream().filter(t -> t.phase() == Phase.QUEUED).count(), toldB.toString());
            assertEquals(List.of("1:1", "1:2"), toldB.stream().filter(t -> t.phase() == Phase.GENERATING)
                    .map(t -> t.stage() + ":" + t.step()).toList());
            for (var told : List.of(toldA, toldB))
                assertTrue(told.stream().filter(t -> t.phase() != Phase.QUEUED).allMatch(t -> t.queuePosition() == 0),
                        told.toString());
        }
    }

    /**
     * The time left, from the engine's timed steps: none in the model's first clip until each stage still to come has a
     * pace, and from the paces the first clip kept in the next. A clip whose mp4 fails feeds no decode and encode, so
     * the next one's encoding still has nothing to go by.
     */
    @Test
    void eachStepTellsTheTimeLeftOnceEachStageHasAPace() throws Exception {
        downloaded(DISTILLED);
        try (var p = provider(() -> "/usr/bin/false")) {   // each mp4 fails
            VideoMaker m = p.open(DISTILLED).as(VideoMaker.class);
            var request = VideoRequest.of("a kiln").withSize(128, 128).withFrames(9);
            List<List<VideoProgress>> clips = new ArrayList<>();
            for (int seed = 1; seed <= 2; seed++) {
                List<VideoProgress> told = new CopyOnWriteArrayList<>();
                var f = m.videoAsync(request.withSeed(seed), told::add);
                var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> f.get(30, TimeUnit.SECONDS));
                assertTrue(e.getCause().getMessage().contains("ffmpeg"), "it got as far as the mp4: " + e.getCause());
                clips.add(told);
            }
            var first = clips.getFirst().stream().filter(t -> t.phase() == Phase.GENERATING).toList();
            assertTrue(first.stream().filter(t -> t.stage() == 1).allMatch(t -> t.remaining() == null),
                    "the refine has no pace yet: " + first);
            assertTrue(first.stream().filter(t -> t.stage() == 2).allMatch(t -> t.remaining() != null), first.toString());
            assertEquals(java.time.Duration.ZERO, first.getLast().remaining(), "steps done, and no tail known");
            var next = clips.get(1).stream().filter(t -> t.phase() == Phase.GENERATING).toList();
            assertTrue(next.stream().allMatch(t -> t.remaining() != null), "the paces the first kept: " + next);
            for (var told : clips) {
                assertEquals(Phase.ENCODING, told.getLast().phase());
                assertNull(told.getLast().remaining(), "no clip made: no decode and encode to go by");
            }
        }
    }

    /** A clip made keeps its decode and encode: the next clip's encoding says about how long it has left. */
    @Test
    void aClipMadeGivesTheNextItsEncodingTimeLeft() throws Exception {
        assumeTrue(hasFfmpeg(), "no ffmpeg on the PATH");
        downloaded(DEV);
        try (var p = provider()) {
            VideoMaker m = p.open(DEV).as(VideoMaker.class);
            var request = VideoRequest.of("rain").withSize(128, 128).withFrames(9).withFps(8).withSteps(2);
            List<VideoProgress> first = new CopyOnWriteArrayList<>(), next = new CopyOnWriteArrayList<>();
            m.videoAsync(request.withSeed(1), first::add).get(60, TimeUnit.SECONDS);
            m.videoAsync(request.withSeed(2), next::add).get(60, TimeUnit.SECONDS);
            assertNull(first.getLast().remaining(), "the model's first clip: no tail yet");
            assertEquals(Phase.ENCODING, next.getLast().phase());
            assertNotNull(next.getLast().remaining(), next.toString());
            var lastStep = next.stream().filter(t -> t.phase() == Phase.GENERATING).toList().getLast();
            assertTrue(lastStep.remaining().compareTo(java.time.Duration.ZERO) > 0, "the tail, after the last step");
        }
    }

    /** A progress listener that throws fails the clip with its own exception, unwrapped, and the set is free after. */
    @Test
    void aProgressListenerThatThrowsFailsTheClipWithItsException() throws Exception {
        downloaded(DEV);
        try (var p = provider(() -> "/usr/bin/false")) {   // never reached: the clip fails at its first step
            VideoMaker m = p.open(DEV).as(VideoMaker.class);
            var request = VideoRequest.of("a kiln").withSize(128, 128).withFrames(9);
            var boom = new IllegalStateException("the listener's");
            var f = m.videoAsync(request, t -> { if (t.phase() == Phase.GENERATING) throw boom; });
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> f.get(30, TimeUnit.SECONDS));
            assertSame(boom, e.getCause());
            var next = m.videoAsync(request, t -> {});
            e = assertThrows(java.util.concurrent.ExecutionException.class, () -> next.get(30, TimeUnit.SECONDS));
            assertTrue(e.getCause().getMessage().contains("ffmpeg"), "it got as far as the mp4: " + e.getCause());
            assertEquals(List.of(DEV), loaded);
        }
    }

    /** An engine that comes back with no frames fails the clip, saying so, rather than handing ffmpeg nothing. */
    @Test
    void aRunWithNoFramesFailsTheClip() throws Exception {
        downloaded(DEV);
        VideoProvider.Engine empty = new VideoProvider.Engine() {
            @Override public CompletableFuture<DiffusionModel.Video> film(DiffusionModel.VideoRequest r, Sd.ProgressSink onStep) {
                return CompletableFuture.completedFuture(new DiffusionModel.Video(List.of(), r.fps(), null));
            }

            @Override public void cancel() {}

            @Override public void close() {}
        };
        try (var p = provider(f -> empty, () -> "/usr/bin/false")) {   // never reached
            var e = assertThrows(IllegalStateException.class,
                    () -> p.open(DEV).as(VideoMaker.class).video(VideoRequest.of("a kiln").withSize(128, 128).withFrames(9)));
            assertEquals("the model made no frames", e.getMessage());
        }
    }

    /** What a clip's progress says from the engine's steps: each stage counted from 1 again. */
    @Test
    void stagesCountTheEnginesStepsAcrossTheDraftAndTheRefine() {
        var two = new VideoGeneration.Stages(VideoGeneration.request("x", 128, 128, 9, 8, 8, 1.0, 1, true, 0.7, Path.of("u")));
        assertEquals(2, two.stages());
        assertEquals(8, two.steps(1));
        assertEquals(3, two.steps(2));
        assertEquals(1, two.stage(1));
        assertEquals(1, two.stage(8));
        assertEquals(8 / 11.0, two.fraction(1, 8));
        assertEquals(2, two.stage(1));
        assertEquals(9 / 11.0, two.fraction(2, 1));
        var one = new VideoGeneration.Stages(VideoGeneration.request("x", 128, 128, 9, 8, 20, 3.0, 1, false, 0.7, null));
        assertEquals(1, one.stages());
        assertEquals(20, one.steps(1));
        assertEquals(0.5, one.fraction(1, 10));
    }

    /** Each set's defaults, as Studio's presets have them; and a recipe a set wasn't made for is refused. */
    @Test
    void eachSetHasItsRecommendedRecipe() {
        var distilled = VideoGeneration.defaults(ModelCatalog.require(DISTILLED));
        assertEquals(new VideoGeneration.Defaults(672, 448, 49, 24, 8, 1.0, 0.7, true, true), distilled);
        var dev = VideoGeneration.defaults(ModelCatalog.require(DEV));
        assertEquals(new VideoGeneration.Defaults(672, 448, 49, 24, 20, 3.0, 0.7, false, false), dev);
        var e = assertThrows(IllegalArgumentException.class, () -> VideoGeneration.check("Dev", false, false, true, 3));
        assertTrue(e.getMessage().startsWith("Dev has no two-stage recipe"), e.getMessage());
        VideoGeneration.check("Dev", false, false, false, 2.5);
        VideoGeneration.check("Distilled", true, true, true, 1);
        assertThrows(IllegalArgumentException.class, () -> VideoGeneration.check("Distilled", true, true, false, 0));
    }

    /** A fine-tune of a set (#890) has its base's recipe: the distilled set's two stages, the dev set's one pass. */
    @Test
    void aFineTuneHasItsBasesRecipe() {
        for (String base : List.of(DISTILLED, DEV)) {
            ModelSet b = ModelCatalog.require(base);
            String commit = "0123456789abcdef0123456789abcdef01234567";
            var parts = new ArrayList<>(b.parts());
            parts.set(0, new ModelSet.Part("diffusion_model", List.of(new ModelSet.Source("acme/Tune", "split/diffusion_models/t-Q8_0.gguf", commit))));
            ModelSet tuned = new ModelSet(base + "+acme/Tune:q8_0", b.kind(), "tuned", b.engine(), parts, null, false, List.of(),
                    b.capabilities(), List.of(), new ModelSet.FineTune(base, "acme/Tune", null, commit, "q8_0", List.of()));
            assertEquals(VideoGeneration.defaults(b), VideoGeneration.defaults(tuned), base);
        }
    }
}
