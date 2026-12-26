package org.fornax4j.gpu;

import org.fornax4j.Models;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Transcription;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.tts.TtsModel;
import org.fornax4j.whisper.WhisperModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A draw parked at a step holds no ggml or Vulkan lock (#914): while FLUX.2 [klein] (the smallest catalogue image set)
 * is parked between two of its steps, a whisper transcription in the same process runs to its end, and the draw goes on
 * once the live work is done. Were a lock held across the park, the transcription would wait for the draw, which waits
 * for the live turn this test holds until the transcription is done: it would time out.
 *
 * <p>On a GPU backend only ({@code -Pfornax.backend=vulkan}, or metal, hip, cuda), with flux2-klein, whisper-base.en and
 * Kokoro (which says the audio) in the Hugging Face cache; skipped otherwise. A 256x256 draw of a few steps.
 */
// 25 minutes a test, not the build's 10 (#1290): the draw gets up to 10 minutes to park and 10 to finish, and its own message says more than a JUnit timeout.
@Timeout(value = 25, unit = TimeUnit.MINUTES)
@Models({"flux2-klein", "whisper-base.en", "kokoro"})
class GpuGateLockIT {
    static final String IMAGE = "flux2-klein", TRANSCRIPTION = "whisper-base.en";
    static final int STEPS = 6;
    /** The transcription's bound: a few seconds' audio on whisper base.en, loaded already. */
    static final long BOUND_SECONDS = 30;

    static boolean onGpu() {
        String path = System.getProperty("fornax.library.path", "");
        return !path.isEmpty() && !path.endsWith("-cpu") && !path.endsWith("-null");
    }

    @Test
    void aTranscriptionRunsToItsEndWhileADrawIsParkedAtAStep() throws Exception {
        assumeTrue(onGpu(), "not on a GPU backend");
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require(IMAGE)).available(), "not downloaded: " + IMAGE);
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "not downloaded: " + TRANSCRIPTION);
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro, which says the audio, not downloaded");
        float[] audio;
        int rate;
        try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
            var speech = tts.speak("Speech becomes text, with a time for every word.", "af_heart");
            audio = speech.left();
            rate = speech.sampleRate();
        }
        GpuGate gate = GpuGate.of("0");
        var steps = new AtomicInteger();
        var live = new AtomicReference<GpuGate.Turn>();
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var transcriber = fornax.transcriber(TRANSCRIPTION);
            assertFalse(transcriber.transcribe(audio, rate, "en").text().isBlank(), "loaded, and it hears");
            // live work comes as the first step ends: the draw parks at that step's yield point, in mid-run
            DiffusionModel.onProgress((step, of, seconds) -> {
                if (of != STEPS) return;
                steps.set(step);
                if (step == 1) live.set(gate.enter(WorkClass.LIVE, "the test's live work"));
            });
            long parksBefore = gate.stats().parks();
            CompletableFuture<List<Image>> drawn = fornax.imageMaker(IMAGE).generateAsync(
                    ImageRequest.of("a fornax at dusk").withSize(256, 256).withSteps(STEPS).withSeed(7));
            try {
                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
                // parked once the live work has come at step 1: it may park at its start too, in the linger after
                // the transcription above
                while (live.get() == null || !gate.stats().batchParked()) {
                    assertFalse(drawn.isDone(), "the draw ended before it parked: " + steps.get() + " steps");
                    assertTrue(System.nanoTime() < deadline, "the draw never parked: " + gate.stats());
                    Thread.sleep(10);
                }
                assertEquals(1, steps.get(), "parked at its first step's end");
                long t0 = System.nanoTime();
                Transcription heard = CompletableFuture.supplyAsync(() -> transcriber.transcribe(audio, rate, "en"))
                        .get(BOUND_SECONDS, TimeUnit.SECONDS);
                double took = (System.nanoTime() - t0) / 1e9;
                assertTrue(heard.text().toLowerCase(Locale.ROOT).contains("every word"), heard.text());
                assertTrue(gate.stats().batchParked(), "still parked: the transcription ran beside the parked draw");
                assertEquals(1, steps.get(), "the draw took no step meanwhile");
                assertFalse(drawn.isDone());
                System.out.printf(Locale.ROOT, "[gpu-gate] transcribed in %.2f s while the draw was parked at step 1 of %d%n",
                        took, STEPS);
            } finally {
                GpuGate.Turn t = live.get();
                if (t != null) t.close();
            }
            List<Image> images = drawn.get(10, TimeUnit.MINUTES);
            assertEquals(1, images.size());
            assertEquals(STEPS, steps.get(), "went on to its last step once the live work was done");
            assertTrue(gate.stats().parks() > parksBefore);
        } finally {
            DiffusionModel.onProgress((step, of, seconds) -> {});
        }
    }
}
