package org.fornax4j.sd;

import org.fornax4j.HfCache;
import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One small LTX-2.5 clip, with sound, from a first frame drawn here, which fails when the picture goes soft or hazy,
 * a weave shows at the latent grid's period, or the sound is missing, silent or noise (#237). The nightly runs it on
 * each backend whose machine has the set in its Hugging Face cache; it skips without it and downloads nothing.
 *
 * <p>The clip: the catalogue's distilled set ({@code ltx-2.5-distilled}, with its audio VAE), one pass of 8 steps at
 * the distilled model's own sigmas and euler, 320 x 192, 25 frames at 24 fps, cfg 1, seed 7, from {@link #firstFrame}.
 * One pass and not the set's two-stage recipe: a quarter of the work, and the path #237's faults were found on.
 *
 * <p><b>The limits, and what they were set from</b> (Vulkan, Radeon 8060S, natives of 7d308eb0c, 2026-12-29):
 * <table>
 *   <caption>Measured, against the limit</caption>
 *   <tr><th>Measure</th><th>Good: seeds 3, 7, 8, 9, 21, 42, 100</th><th>6 fps (#237's suspect 2)</th>
 *       <th>Broken: sigmas from 0.5, seeds 7, 21, 42</th><th>Limit</th></tr>
 *   <tr><td>sharpness, last 4 frames over frames 1 to 4</td><td>0.989 to 1.037</td><td>0.922 to 1.102</td>
 *       <td>0.260 to 1.013</td><td>at least 0.75</td></tr>
 *   <tr><td>sharpness, frames 1 on over frame 0 (the given picture)</td><td>0.929 to 0.966</td><td>0.830 to 0.941</td>
 *       <td>0.447 to 0.552</td><td>at least 0.75</td></tr>
 *   <tr><td>grid energy of the last 4 frames</td><td>1.33 to 1.46</td><td>1.26 to 1.55</td><td>3.64 to 4.05</td>
 *       <td>at most 2.0</td></tr>
 *   <tr><td>grid energy, last 4 over frames 1 to 4</td><td>0.96 to 1.02</td><td>1.01 to 1.11</td><td>2.18 to 2.74</td>
 *       <td>at most 1.3</td></tr>
 *   <tr><td>sound level</td><td>-33.4 to -21.7 dBFS</td><td>-28.0 to -21.1</td><td>-36.3 to -35.2</td>
 *       <td>at least -50 dBFS (#237 measured -74 to -79 for clips gone near silent)</td></tr>
 *   <tr><td>spectral flatness</td><td>-54.0 to -45.8 dB</td><td>-50.2 to -47.7</td><td>-13.0 to -11.2</td>
 *       <td>at most -30 dB (white noise: about 0)</td></tr>
 * </table>
 * The sampler (euler_a, seeds 7 and 21) and the {@code ltx2} scheduler's sigmas (seed 7) measured within the good
 * range; so did 6 fps, though its last frames show the weave's start (grid energy up to 11%) and, for seed 7, the ball
 * running into the box. At this size and with this scene neither of #237's settings smears enough to fail: what the
 * limits catch is a clip that hazes or weaves as a whole, as #237's first clip did, and sound turned to noise. The
 * broken run, the distilled sigmas from 0.5 down ({0.5, 0.25, 0}), hazes over with a weave and its sound is noise: it
 * fails every measure but the level, except that seed 21's clip, hazy from its first frames on, keeps its end against
 * its start; the measure against frame 0 catches it. One step ({1, 0}) smears the ball alone and passes: the still
 * room keeps the frame's sharpness. HIP hasn't been measured (it runs by night only), nor Metal: toptop has 32 GB and
 * no LTX-2.5, so it skips there.
 *
 * <p>The clip, its measures and settings are written to {@code build/ltx-nightly-clip/<natives>/} (an .mp4 with an ffmpeg, its
 * frames without), so a failure can be looked at. About 75 s on Vulkan, loading included (the clip alone
 * about 40 s), at 43 GB at peak (38 GB of it on the GPU).
 */
class LtxNightlyClipIT {

    static final String LTX = "Lightricks/LTX-2.5";
    static final int WIDTH = 320, HEIGHT = 192, FRAMES = 25, FPS = 24, STEPS = 8;
    static final long SEED = 7;
    static final String PROMPT = "A red ball rolls slowly across a wooden table toward a blue box, in a bright room in front of a "
            + "window. The camera holds still. Audio: a soft, slow piano melody.";
    /** The distilled model's own sigmas (two-stage's draft, ComfyUI's), which #237 found sharp where the scheduler's smear. */
    static final float[] DISTILLED_SIGMAS = {1.0f, 0.99375f, 0.9875f, 0.98125f, 0.975f, 0.909375f, 0.725f, 0.421875f, 0.0f};
    /** LTX's latent cell: 32 pixels a side. */
    static final int GRID = 32;

    /** The set's files by role, from the Hugging Face cache; empty when any isn't there. Nothing is downloaded. */
    static Optional<Map<String, Path>> files() {
        var found = Map.of(
                "diffusion_model", HfCache.find(LTX, "diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors"),
                "llm", HfCache.find(LTX, "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors"),
                "vae", HfCache.find(LTX, "vae/ltx-2.5-video-vae-conv-bf16.safetensors"),
                "audio_vae", HfCache.find(LTX, "vae/ltx-2.5-audio-vae-bf16.safetensors"));
        if (found.values().stream().anyMatch(Optional::isEmpty)) return Optional.empty();
        var out = new HashMap<String, Path>();
        found.forEach((role, path) -> out.put(role, path.orElseThrow()));
        return Optional.of(out);
    }

    /** The clip's request: one pass at {@code fps} and {@code sigmas} (the {@code ltx2} scheduler's for null), from {@link #firstFrame}. */
    static DiffusionModel.VideoRequest request(long seed, int fps, float[] sigmas) {
        Map<String, Object> extra = new HashMap<>(Map.of("sample.method", "euler", "sample.scheduler", "ltx2"));
        if (sigmas != null) extra.put("sample.sigmas", sigmas);
        return new DiffusionModel.VideoRequest(PROMPT, WIDTH, HEIGHT, FRAMES, fps, STEPS, 1.0, seed)
                .withExtra(extra).withInitImage(firstFrame(WIDTH, HEIGHT));
    }

    /**
     * The first frame, drawn: a table with its grain, a red ball, a blue box, a window with its bars, so there are
     * edges at many sizes and none at the grid's period, and no picture's licence to mind.
     */
    static BufferedImage firstFrame(int w, int h) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        float sx = w / 320f, sy = h / 192f;
        g.scale(sx, sy);
        g.setPaint(new GradientPaint(0, 0, new Color(0xE8DCC8), 0, 110, new Color(0xC9B79C)));   // the wall
        g.fillRect(0, 0, 320, 120);
        g.setColor(new Color(0xBFE3F7));   // the window, its sky and its bars
        g.fillRect(186, 14, 104, 78);
        g.setColor(new Color(0x5A4632));
        g.setStroke(new BasicStroke(5));
        g.drawRect(186, 14, 104, 78);
        g.setStroke(new BasicStroke(3));
        g.drawLine(238, 14, 238, 92);
        g.drawLine(186, 53, 290, 53);
        g.setPaint(new GradientPaint(0, 110, new Color(0x9A6A3C), 0, 192, new Color(0x6E4626)));   // the table
        g.fillRect(0, 110, 320, 82);
        var random = new Random(237);   // its grain: lines at uneven spacing
        g.setStroke(new BasicStroke(1));
        for (int i = 0; i < 26; i++) {
            int y = 112 + random.nextInt(80);
            g.setColor(new Color(0x4E3018 | random.nextInt(0x20) << 16));
            g.drawLine(0, y, 320, y + random.nextInt(7) - 3);
        }
        g.setColor(new Color(0x1F3F9A));   // the box, its top lighter
        g.fillRect(204, 104, 62, 50);
        g.setColor(new Color(0x4466C8));
        g.fillPolygon(new int[]{204, 266, 280, 218}, new int[]{104, 104, 94, 94}, 4);
        g.setColor(new Color(0x15296A));
        g.fillPolygon(new int[]{266, 280, 280, 266}, new int[]{104, 94, 142, 154}, 4);
        g.setColor(new Color(0x2E2015, true));   // the ball's shadow, then the ball and its light
        g.fillOval(58, 148, 64, 14);
        g.setColor(new Color(0xC8201E));
        g.fillOval(62, 100, 56, 56);
        g.setColor(new Color(0xF4A09A));
        g.fillOval(76, 112, 14, 10);
        g.dispose();
        return img;
    }

    /** What a clip measured: its sharpness along it, the weave at its end, and its sound. */
    record Measures(double[] sharpness, double endOverStart, double clipOverFirst, double gridEnd, double gridStart,
                    double levelDb, double floorDb, double flatness) {

        static Measures of(DiffusionModel.Video video) {
            var frames = video.frames();
            double[] s = ClipMeasures.sharpnessAlong(frames);
            int n = 4;
            double gridStart = frames.subList(1, 1 + n).stream().mapToDouble(f -> ClipMeasures.gridEnergy(f, GRID)).average().orElseThrow();
            double gridEnd = frames.subList(frames.size() - n, frames.size()).stream().mapToDouble(f -> ClipMeasures.gridEnergy(f, GRID)).average().orElseThrow();
            double level = Double.NaN, floor = Double.NaN, flatness = Double.NaN;
            if (video.audio() != null) {
                float[] mono = mono(video.audio());
                level = ClipMeasures.levelDb(mono);
                floor = ClipMeasures.noiseFloorDb(mono);
                flatness = ClipMeasures.spectralFlatness(mono, video.audio().sampleRate());
            }
            double clip = java.util.Arrays.stream(s, 1, s.length).average().orElseThrow();
            return new Measures(s, ClipMeasures.endOverStart(s, n), clip / s[0], gridEnd, gridStart, level, floor, flatness);
        }

        static float[] mono(org.fornax4j.Audio a) {
            float[] m = new float[a.left().length];
            for (int i = 0; i < m.length; i++) m[i] = (a.left()[i] + a.right()[i]) / 2;
            return m;
        }

        @Override public String toString() {
            var sb = new StringBuilder();
            sb.append(String.format("end/start sharpness %.3f, clip/first %.3f, grid energy start %.2f end %.2f, sound %.1f dBFS, floor %.1f dBFS, flatness %.1f dB%nsharpness:",
                    endOverStart, clipOverFirst, gridStart, gridEnd, levelDb, floorDb, 10 * Math.log10(flatness)));
            for (double v : sharpness) sb.append(String.format(" %.0f", v));
            return sb.toString();
        }
    }

    /** Writes the clip (an .mp4 when there is an ffmpeg, its frames otherwise) and its measures to {@code dir}. */
    static void keep(DiffusionModel.Video video, Measures m, Path dir, String name, String settings) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name + ".txt"), settings + "\n" + m + "\n");
        try {
            Mp4.write(video, dir.resolve(name + ".mp4"), Mp4.find(null));
        } catch (IllegalStateException e) {
            System.out.println(e.getMessage());
        }
    }

    @Test
    @Models("ltx-2.5-distilled")
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void aSmallClipStaysSharpAndSounds() throws IOException {
        var files = files();
        assumeTrue(files.isPresent(), "LTX-2.5 distilled not downloaded");
        long start = System.nanoTime();
        try (var model = new DiffusionModel(VideoGeneration.config(files.get()::get))) {
            var video = model.generateVideo(request(SEED, FPS, DISTILLED_SIGMAS));
            assertEquals(FRAMES, video.frames().size());
            assertNotNull(video.audio(), "no sound, though the audio VAE was loaded");
            var m = Measures.of(video);
            String settings = String.format("%dx%d, %d frames at %d fps, %d steps, seed %d, distilled sigmas, euler; %.0f s",
                    WIDTH, HEIGHT, FRAMES, FPS, STEPS, SEED, (System.nanoTime() - start) / 1e9);
            System.out.println("LTX nightly clip: " + settings + "\n" + m);
            // by natives (".../linux-x86_64-vulkan"): the nightly's HIP run keeps Vulkan's clip
            Path kept = Path.of("build/ltx-nightly-clip", Path.of(System.getProperty("fornax.library.path", "natives")).getFileName().toString()).toAbsolutePath();
            keep(video, m, kept, "clip", settings);
            String see = "; the clip is in " + kept + "\n" + m;
            assertAll(
                    () -> assertTrue(m.endOverStart() >= 0.75, "the clip's end went soft" + see),
                    () -> assertTrue(m.clipOverFirst() >= 0.75, "the clip is softer than its first frame" + see),
                    () -> assertTrue(m.gridEnd() <= 2.0, "a weave at the latent grid's period" + see),
                    () -> assertTrue(m.gridEnd() <= 1.3 * m.gridStart(), "a weave grew along the clip" + see),
                    () -> assertTrue(m.levelDb() >= -50, "the sound is close to silent" + see),
                    () -> assertTrue(10 * Math.log10(m.flatness()) <= -30, "the sound is noise" + see));
        }
    }
}
