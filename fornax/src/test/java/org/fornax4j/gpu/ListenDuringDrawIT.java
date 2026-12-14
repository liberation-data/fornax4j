package org.fornax4j.gpu;

import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.TranscriptionStream;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.tts.TtsModel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A measurement, not a check, run by hand for #914's before and after (with {@code FORNAX_MEASURE_914=1} in the
 * environment; skipped otherwise): a live transcription with whisper-large-v3-turbo of Kokoro's speech, fed in real time,
 * alone and while FLUX.2 [klein] draws a 512x512 image; and the draw alone. Prints each Partial's latency (how long after
 * the audio it covers was fed it came: p50, p95, max), each Final's (after its endpoint), and the draw's time. It uses
 * fornax-api only, so that the same file runs on a tree without the gate.
 */
class ListenDuringDrawIT {
    static final String IMAGE = "flux2-klein", TRANSCRIPTION = "whisper-large-v3-turbo";
    static final int SIZE = 512, STEPS = 16;
    static final double PIECE = 0.02, PAUSE = 1.5;
    static final String[] SAID = {
            "The kiln was hot by morning, and the potters came in early.",
            "Each bowl went in on a shelf of its own.",
            "By noon the glaze had turned a deep and even blue.",
            "Nobody spoke while the door was opened.",
            "Then they laughed, because every piece had survived the fire."};

    record Heard(ListenEvent event, long at) {}

    record Pass(String name, List<Double> partials, List<Double> finals, double drawSeconds, double stepSeconds) {
        void print() {
            var p = new ArrayList<>(partials);
            p.sort(null);
            System.out.printf(Locale.ROOT, "[914] %-18s partials %3d  p50 %6.0f ms  p95 %6.0f ms  max %6.0f ms  | finals %s ms"
                    + "%s%n", name, p.size(), pct(p, 50), pct(p, 95), p.isEmpty() ? Double.NaN : p.getLast() * 1000,
                    finals.stream().map(f -> String.format(Locale.ROOT, "%.0f", f * 1000)).toList(),
                    Double.isNaN(drawSeconds) ? "" : String.format(Locale.ROOT, "  | draw %.1f s (step mean %.2f s)",
                            drawSeconds, stepSeconds));
        }
    }

    static double pct(List<Double> sorted, int p) {
        if (sorted.isEmpty()) return Double.NaN;
        int i = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.clamp(i, 0, sorted.size() - 1)) * 1000;
    }

    static float[] speech() {
        List<float[]> parts = new ArrayList<>();
        int rate;
        try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
            rate = 24000;
            parts.add(new float[(int) (0.5 * rate)]);
            for (String s : SAID) {
                var a = tts.speak(s, "af_heart");
                rate = a.sampleRate();
                parts.add(a.left());
                parts.add(new float[(int) (PAUSE * rate)]);
            }
        }
        int n = parts.stream().mapToInt(a -> a.length).sum();
        float[] out = new float[n];
        int at = 0;
        for (float[] a : parts) { System.arraycopy(a, 0, out, at, a.length); at += a.length; }
        return out;
    }

    static List<Heard> listen(Transcriber t, float[] audio, int rate, long[] started) throws Exception {
        List<Heard> heard = new CopyOnWriteArrayList<>();
        try (TranscriptionStream s = t.listen(ListenOptions.of(rate).withLanguage("en"), e -> heard.add(new Heard(e, System.nanoTime())))) {
            long start = started[0] = System.nanoTime();
            int piece = (int) (PIECE * rate);
            for (int at = 0; at < audio.length; at += piece) {
                long wait = start + (long) (at * 1e9 / rate) - System.nanoTime();
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                s.feed(Arrays.copyOfRange(audio, at, Math.min(at + piece, audio.length)));
            }
            s.finish().get(5, TimeUnit.MINUTES);
        }
        return heard;
    }

    static Pass measure(String name, List<Heard> heard, long start, double drawSeconds, double stepSeconds) {
        List<Double> partials = new ArrayList<>(), finals = new ArrayList<>();
        double lastEnded = Double.NaN;
        for (Heard h : heard) {
            double at = (h.at() - start) / 1e9;
            ListenEvent e = h.event();
            if (e instanceof ListenEvent.Partial p) partials.add(at - p.end());
            else if (e instanceof ListenEvent.SpeechEnded ended) lastEnded = ended.at();
            else if (e instanceof ListenEvent.Final f && f.endOfSpeech() && !Double.isNaN(lastEnded))
                finals.add(at - (lastEnded + ListenOptions.DEFAULT_ENDPOINTING_MS / 1000.0));
            else if (e instanceof ListenEvent.Failed f) System.out.println("[914] " + name + " failed: " + f);
        }
        return new Pass(name, partials, finals, drawSeconds, stepSeconds);
    }

    /** The draw's steps' seconds, from the progress sink: this measurement's draws only ({@link #STEPS}). */
    static final List<Float> stepSeconds = new CopyOnWriteArrayList<>();
    static volatile CountDownLatch firstStep = new CountDownLatch(1);

    static double meanStep() {
        return stepSeconds.stream().mapToDouble(Float::doubleValue).average().orElse(Double.NaN);
    }

    static ImageRequest draw(int seed) {
        return ImageRequest.of("a potter's kiln at dawn, wood smoke").withSize(SIZE, SIZE).withSteps(STEPS).withSeed(seed);
    }

    @Test
    void listenDuringADraw() throws Exception {
        assumeTrue(System.getenv("FORNAX_MEASURE_914") != null, "a measurement: FORNAX_MEASURE_914=1 to run it");
        float[] audio = speech();
        int rate = 24000;
        DiffusionModel.onProgress((step, of, seconds) -> {
            if (of != STEPS) return;
            stepSeconds.add(seconds);
            firstStep.countDown();
        });
        List<Pass> passes = new ArrayList<>();
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Transcriber t = fornax.transcriber(TRANSCRIPTION);
            var maker = fornax.imageMaker(IMAGE);
            // warm: both loaded, their first runs' costs paid
            t.transcribe(Arrays.copyOf(audio, rate * 4), rate, "en");
            maker.generate(ImageRequest.of("warm up").withSize(256, 256).withSteps(2).withSeed(1));

            long[] start = {0};
            passes.add(measure("listen alone", listen(t, audio, rate, start), start[0], Double.NaN, Double.NaN));

            stepSeconds.clear();
            long d0 = System.nanoTime();
            List<Image> alone = maker.generate(draw(7));
            passes.add(new Pass("draw alone", List.of(), List.of(), (System.nanoTime() - d0) / 1e9, meanStep()));
            if (alone.size() != 1) throw new AssertionError("no image");

            for (int round = 1; round <= 2; round++) {
                stepSeconds.clear();
                firstStep = new CountDownLatch(1);
                long t0 = System.nanoTime();
                CompletableFuture<List<Image>> drawn = maker.generateAsync(draw(7));
                if (!firstStep.await(10, TimeUnit.MINUTES)) throw new AssertionError("no step");
                List<Heard> heard = listen(t, audio, rate, start);
                boolean doneBeforeSpeech = drawn.isDone();
                drawn.get(30, TimeUnit.MINUTES);
                double drawSeconds = (System.nanoTime() - t0) / 1e9;
                passes.add(measure("listen+draw #" + round + (doneBeforeSpeech ? " (draw ended first!)" : ""), heard,
                        start[0], drawSeconds, meanStep()));
            }
        } finally {
            DiffusionModel.onProgress((step, of, seconds) -> {});
        }
        System.out.printf(Locale.ROOT, "[914] %s, %d s of speech (%d sentences), %s %dx%d %d steps%n", TRANSCRIPTION,
                audio.length / rate, SAID.length, IMAGE, SIZE, SIZE, STEPS);
        passes.forEach(Pass::print);
        try {   // the gate's figures, on a tree that has it
            var stats = Class.forName("org.fornax4j.GpuGate").getMethod("allStats").invoke(null);
            System.out.println("[914] gate: " + stats);
        } catch (ClassNotFoundException e) {
            System.out.println("[914] gate: none on this tree");
        }
    }
}
