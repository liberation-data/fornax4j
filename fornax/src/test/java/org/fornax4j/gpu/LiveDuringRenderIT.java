package org.fornax4j.gpu;

import org.fornax4j.Models;
import org.fornax4j.acestep.AceStepModel;
import org.fornax4j.acestep.AceStepProvider;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.TranscriptionStream;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.tts.TtsModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live speech stays live beside batch work on the GPU (#949): a live transcription with whisper-large-v3-turbo of
 * Kokoro's speech, fed in real time, first alone and then beside renders run back to back until it ends: a video
 * (ltx-2.5-distilled, the one catalogue video set, small and short) and an ACE-Step song (ace-step-turbo). Beside each:
 * <ul>
 *   <li>every Partial's wait for the GPU is at most the render's longest step, measured in the same run, and 1.5 s
 *       ({@link #assertWaitsWithinStep}): a decode that comes mid-step waits for that step at most, as the render
 *       parks at its next step boundary while live work runs (#1075);</li>
 *   <li>the Partials' median wait is at most {@link #MEDIAN_WAIT_SHARE} of that step: a decode waits for the few
 *       submissions in flight (at most four of a Vulkan render's, stable-diffusion.cpp patch 0034, #1091), not the
 *       rest of the step, so a median that waits out half a step means decodes queue behind the step again;</li>
 *   <li>every Final (after its endpoint) comes within the render's longest step and 1.5 s, for the same reason;</li>
 *   <li>every render completes, and the gate counts yields.</li>
 * </ul>
 * The video's steps are the pure step times stable-diffusion.cpp tells ({@link DiffusionModel#onProgress}); the song's
 * are the longest run between two of its yield points, not parked, from its turn's figures. Prints each pass's numbers
 * ({@code [949]} lines: p50, p95, max of the Partials, each Final, the renders and their steps), so a run is also the
 * measurement #914's ListenDuringDrawIT made by hand. It prints the Partials' median beside against alone's, and the
 * machine's load average, too, but bounds neither the ratio nor the load: CPU load slows the GPU on a machine whose CPU
 * and GPU share a power limit, so a busy machine's steps are longer and the Partials wait longer with them (#1075).
 * Bounding the waits by the same run's step holds on a busy machine and a quiet one alike, as a slower GPU lengthens
 * both.
 *
 * <p>The gate makes no live call wait (a live turn enters at once), so it has no figure for a Partial's wait: that
 * wait is on the device, for the render's work queued there. It is read from the Partial's latency: how much later than
 * the alone run's median it came.
 *
 * <p>On a GPU backend only, with whisper-large-v3-turbo and Kokoro in the Hugging Face cache, and each case's set
 * (and ffmpeg, for the video's mp4); skipped otherwise.
 */
// 55 minutes a test, not the build's 10 (#1290): its waits add up to 50 minutes: two listens of 5, a first step in 10, the renders in 30, and its own message says more than a JUnit timeout.
@Timeout(value = 55, unit = TimeUnit.MINUTES)
@Models({"whisper-large-v3-turbo", "kokoro"})
class LiveDuringRenderIT {
    static final String TRANSCRIPTION = "whisper-large-v3-turbo", VIDEO = "ltx-2.5-distilled", SONG = "ace-step-turbo";
    static final double PIECE = 0.02, PAUSE = 1.5;
    /** A Partial's wait's and a Final's slack past the render's longest step, in seconds. */
    static final double SLACK = 1.5;
    /**
     * The Partials' median wait's share of the render's longest step at most: the nightlies of 12-17 to 12-20 measured
     * 0.095 at most (Metal's song), 0.072 for a video (Vulkan's, on the busy 12-20), so 0.15 keeps a 1.5 x margin.
     */
    static final double MEDIAN_WAIT_SHARE = 0.15;
    static final String[] SAID = {
            "The kiln was hot by morning, and the potters came in early.",
            "Each bowl went in on a shelf of its own.",
            "By noon the glaze had turned a deep and even blue.",
            "Nobody spoke while the door was opened.",
            "Then they laughed, because every piece had survived the fire."};

    static float[] audio;
    static int rate;

    record Heard(ListenEvent event, long at) {}

    record Pass(String name, List<Double> partials, List<Double> finals) {
        double p50() { return pct(sorted(partials), 50); }

        void print(String more) {
            var p = sorted(partials);
            System.out.printf(Locale.ROOT, "[949] %-14s partials %3d  p50 %6.0f ms  p95 %6.0f ms  max %6.0f ms  | finals %s"
                    + " ms%s%n", name, p.size(), pct(p, 50), pct(p, 95), p.isEmpty() ? Double.NaN : p.getLast() * 1000,
                    finals.stream().map(f -> String.format(Locale.ROOT, "%.0f", f * 1000)).toList(), more);
        }
    }

    static List<Double> sorted(List<Double> l) {
        var s = new ArrayList<>(l);
        s.sort(null);
        return s;
    }

    /** The p-th percentile, in milliseconds. */
    static double pct(List<Double> sorted, int p) {
        if (sorted.isEmpty()) return Double.NaN;
        int i = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.clamp(i, 0, sorted.size() - 1)) * 1000;
    }

    @BeforeAll
    static void speech() {
        assumeTrue(BatchParkLock.onGpu(), "not on a GPU backend");
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require(TRANSCRIPTION)).available(),
                "not downloaded: " + TRANSCRIPTION);
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro, which says the audio, not downloaded");
        List<float[]> parts = new ArrayList<>();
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
        audio = new float[parts.stream().mapToInt(a -> a.length).sum()];
        int at = 0;
        for (float[] a : parts) { System.arraycopy(a, 0, audio, at, a.length); at += a.length; }
    }

    /** Listens to the speech fed in real time; the Partials' and Finals' latencies. */
    static Pass listen(String name, Transcriber t) throws Exception {
        List<Heard> heard = new CopyOnWriteArrayList<>();
        long start;
        try (TranscriptionStream s = t.listen(ListenOptions.of(rate).withLanguage("en"),
                e -> heard.add(new Heard(e, System.nanoTime())))) {
            start = System.nanoTime();
            int piece = (int) (PIECE * rate);
            for (int at = 0; at < audio.length; at += piece) {
                long wait = start + (long) (at * 1e9 / rate) - System.nanoTime();
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                s.feed(Arrays.copyOfRange(audio, at, Math.min(at + piece, audio.length)));
            }
            s.finish().get(5, TimeUnit.MINUTES);
        }
        List<Double> partials = new ArrayList<>(), finals = new ArrayList<>();
        double lastEnded = Double.NaN;
        for (Heard h : heard) {
            double at = (h.at() - start) / 1e9;
            ListenEvent e = h.event();
            if (e instanceof ListenEvent.Partial p) partials.add(at - p.end());
            else if (e instanceof ListenEvent.SpeechEnded ended) lastEnded = ended.at();
            else if (e instanceof ListenEvent.Final f && f.endOfSpeech() && !Double.isNaN(lastEnded))
                finals.add(at - (lastEnded + ListenOptions.DEFAULT_ENDPOINTING_MS / 1000.0));
            else if (e instanceof ListenEvent.Failed f) fail(name + ": the stream failed: " + f);
        }
        assertFalse(partials.isEmpty(), name + ": no Partials");
        assertEquals(SAID.length, finals.size(), name + ": a Final for each sentence");
        return new Pass(name, partials, finals);
    }

    /**
     * Renders back to back from the first one's first step until the listen ends, listening beside them; checks the
     * bounds against the alone pass.
     *
     * @param render  starts one render; its future completes when it is done
     * @param started counted down at each render's first step
     * @param longest the longest step so far, in seconds
     */
    static void beside(String name, Fornax fornax, Supplier<CompletableFuture<?>> render, AtomicLatch started,
                       Supplier<Double> longest) throws Exception {
        Transcriber t = fornax.transcriber(TRANSCRIPTION);
        t.transcribe(Arrays.copyOf(audio, rate * 4), rate, "en");   // loaded, its first run's cost paid
        Pass alone = listen("alone", t);
        GpuGate gate = GpuGate.of("0");
        long yieldsBefore = gate.stats().yields();
        var listened = new AtomicBoolean();
        var renders = new AtomicLong();
        started.reset();
        CompletableFuture<Void> rendering = CompletableFuture.runAsync(() -> {
            do {
                render.get().join();
                renders.incrementAndGet();
            } while (!listened.get());
        });
        assertTrue(started.await(10, TimeUnit.MINUTES), name + ": no first step");
        Pass beside;
        try {
            beside = listen("beside " + name, t);
        } finally {
            listened.set(true);
        }
        rendering.get(30, TimeUnit.MINUTES);   // every render completes
        GpuGate.Stats stats = gate.stats();
        double step = longest.get();
        alone.print("");
        beside.print(String.format(Locale.ROOT, "  | %d %s render(s), longest step %.2f s, %d yields; last: %s",
                renders.get(), name, step, stats.yields() - yieldsBefore,
                stats.lastJob() == null ? "none" : stats.lastJob().summary()));
        System.out.printf(Locale.ROOT, "[949] %s: Partials' p50 %.0f ms beside, %.0f ms alone, %.2f x; longest wait"
                        + " %.2f s; load average %s%n", name, beside.p50(), alone.p50(), beside.p50() / alone.p50(),
                waits(beside.partials(), alone.p50()).stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN),
                loadAverage());
        assertTrue(stats.yields() > yieldsBefore, name + ": the gate counted no yields: " + stats);
        assertWaitsWithinStep(name, beside.partials(), alone.p50(), step);
        for (double f : beside.finals())
            assertTrue(f <= step + SLACK, String.format(Locale.ROOT,
                    "%s: a Final %.2f s after its endpoint, over the longest step %.2f s + %.1f s", name, f, step,
                    SLACK));
    }

    /**
     * Each Partial's wait for the GPU, in seconds: how much later than the alone run's median it came. The gate has no
     * figure of its own for it, as a live call never waits at the gate, only on the device.
     *
     * @param partials  the Partials' latencies beside a render, in seconds
     * @param aloneP50  the alone run's median, in milliseconds (as {@link Pass#p50})
     */
    static List<Double> waits(List<Double> partials, double aloneP50) {
        return partials.stream().map(p -> p - aloneP50 / 1000).toList();
    }

    /**
     * Fails unless every Partial's wait ({@link #waits}) is at most the render's longest step, from the same run, and
     * {@link #SLACK}, and their median at most {@link #MEDIAN_WAIT_SHARE} of that step. Parking at step boundaries
     * makes a decode that comes mid-step wait for that step at most; a render that never parks makes a Partial wait out
     * step after step, past it. With at most four of the render's submissions in flight, most decodes wait far less
     * than the step: passing nights' median waits were under 0.1 s beside 2 to 6.4 s video steps, 0.52 s beside a
     * 7.3 s step on a busy one, and up to 0.14 s beside a song's 1.5 s steps, while decodes queued behind the rest of
     * each step wait half a step at the median. A longer step from a slower GPU (a busy CPU sharing its power limit)
     * lengthens both bounds with the waits, so they hold under load.
     *
     * @param partials  the Partials' latencies beside the render, in seconds
     * @param aloneP50  the alone run's median, in milliseconds
     * @param step      the render's longest step in the run, in seconds
     */
    static void assertWaitsWithinStep(String name, List<Double> partials, double aloneP50, double step) {
        assertTrue(Double.isFinite(step) && step > 0, name + ": no step time measured: " + step);
        assertTrue(Double.isFinite(aloneP50), name + ": no alone median: " + aloneP50);
        List<Double> waits = waits(partials, aloneP50);
        for (int i = 0; i < waits.size(); i++) {
            double w = waits.get(i);
            assertTrue(w <= step + SLACK, String.format(Locale.ROOT,
                    "%s: Partial %d of %d waited %.2f s for the GPU (%.2f s after its audio, alone's median %.0f ms),"
                            + " over the longest step %.2f s + %.1f s: the render didn't park at its step boundary",
                    name, i + 1, waits.size(), w, partials.get(i), aloneP50, step, SLACK));
        }
        double median = pct(sorted(waits), 50) / 1000;
        assertTrue(median <= MEDIAN_WAIT_SHARE * step, String.format(Locale.ROOT,
                "%s: the Partials' median wait %.2f s, over %.2f of the longest step %.2f s: decodes queue behind the"
                        + " render's step", name, median, MEDIAN_WAIT_SHARE, step));
    }

    /** The machine's 1, 5 and 15 minute load averages, from /proc/loadavg; "unknown" where there is none (macOS). */
    static String loadAverage() {
        try {
            String[] f = Files.readString(Path.of("/proc/loadavg")).trim().split("\\s+");
            return f.length >= 3 ? f[0] + " " + f[1] + " " + f[2] : "unknown";
        } catch (IOException | RuntimeException e) {
            return "unknown";
        }
    }

    /** A latch counted down once per render, reset before the run: its first render's first step. */
    static final class AtomicLatch {
        private volatile CountDownLatch latch = new CountDownLatch(1);

        void reset() { latch = new CountDownLatch(1); }

        void countDown() { latch.countDown(); }

        boolean await(long n, TimeUnit unit) throws InterruptedException { return latch.await(n, unit); }
    }

    @Test
    @Models("ltx-2.5-distilled")
    void liveSpeechBesideAVideoRender() throws Exception {
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require(VIDEO)).available(), "not downloaded: " + VIDEO);
        // small and short: a 256x160 draft (512x320 refined), 17 frames, the distilled recipe's 8 + 3 steps
        VideoRequest clip = VideoRequest.of("a potter's kiln at dawn, wood smoke").withSize(256, 160).withFrames(17)
                .withSeed(7);
        List<Float> steps = new CopyOnWriteArrayList<>();
        var started = new AtomicLatch();
        DiffusionModel.onProgress((step, of, seconds) -> {
            steps.add(seconds);
            started.countDown();
        });
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var maker = fornax.videoMaker(VIDEO);
            long t0 = System.nanoTime();
            Video warm;
            try {
                warm = maker.video(clip);   // loaded, its first run's cost paid
            } catch (IllegalStateException noFfmpeg) {
                assumeTrue(false, "can't make the mp4: " + noFfmpeg.getMessage());
                return;
            }
            System.out.printf(Locale.ROOT, "[949] video alone (with its load): %.1f s, %dx%d, steps %s s%n",
                    (System.nanoTime() - t0) / 1e9, warm.width(), warm.height(), seconds(steps));
            steps.clear();
            beside("video", fornax, () -> maker.videoAsync(clip, (VideoProgress p) -> {}), started,
                    () -> steps.stream().mapToDouble(Float::doubleValue).max().orElse(Double.NaN));
            System.out.println("[949] video steps beside: " + seconds(steps) + " s");
        } finally {
            DiffusionModel.onProgress((step, of, seconds) -> {});
        }
    }

    static List<String> seconds(List<Float> steps) {
        return steps.stream().map(s -> String.format(Locale.ROOT, "%.2f", s)).toList();
    }

    /**
     * The song beside the speech: on an ACE-Step model of the test's own, in a batch turn of the process's gate bound to
     * it, as InProcessProvider runs one, so that its turn's figures time its steps: the longest run between two of its
     * yield points (or from its start to the first), not parked, polled every millisecond.
     */
    @Test
    @Models("ace-step-turbo")
    void liveSpeechBesideASong() throws Exception {
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require(SONG)).available(), "not downloaded: " + SONG);
        String request = AceStepProvider.request(ModelCatalog.require(SONG), "lo-fi piano, soft drums, warm tape",
                "[verse]\nrain on the window\nkettle on the stove\n[chorus]\nstay a while", 60, 7, null);
        GpuGate gate = GpuGate.of("0");
        var turn = new java.util.concurrent.atomic.AtomicReference<GpuGate.Turn>();
        var started = new AtomicLatch();
        var longestNanos = new AtomicLong();
        var polling = new AtomicBoolean(true);
        Thread clock = Thread.ofPlatform().daemon().name("song-step-clock").start(() -> {
            GpuGate.Turn seen = null;
            long last = -1, since = 0;
            while (polling.get()) {
                GpuGate.Turn t = turn.get();
                long now = System.nanoTime();
                if (t != seen) { seen = t; last = -1; }
                if (t != null) {
                    long points = t.job().yieldPoints();
                    if (last < 0) { last = points; since = now; }
                    else if (points != last) {
                        long run = now - since;
                        longestNanos.accumulateAndGet(run, Math::max);
                        last = points;
                        since = now;
                        started.countDown();
                    } else if (gate.stats().batchParked()) since = now;   // a park is no step
                }
                try { Thread.sleep(1); } catch (InterruptedException e) { return; }
            }
        });
        try (Fornax fornax = Fornax.open(FornaxConfig.local()); var model = new AceStepModel(SONG)) {
            long t0 = System.nanoTime();
            assertTrue(model.generate(request).audio().left().length > 0, "a song");   // loaded, first run's cost paid
            System.out.printf(Locale.ROOT, "[949] song alone (with its load): %.1f s%n", (System.nanoTime() - t0) / 1e9);
            beside("song", fornax, () -> CompletableFuture.supplyAsync(() -> {
                try (GpuGate.Turn t = gate.enter(WorkClass.BATCH, "SONG:" + SONG)) {
                    model.bindTurn(t);
                    turn.set(t);
                    try {
                        var song = model.generate(request);
                        assertTrue(song.audio().left().length > 0, "a song");
                        return song;
                    } finally {
                        turn.set(null);
                        model.bindTurn(null);
                    }
                }
            }), started, () -> longestNanos.get() / 1e9);
        } finally {
            polling.set(false);
            clock.join();
        }
    }
}
