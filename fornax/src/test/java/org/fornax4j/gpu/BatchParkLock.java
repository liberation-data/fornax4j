package org.fornax4j.gpu;

import org.fornax4j.GpuGate;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.tts.TtsModel;
import org.fornax4j.whisper.WhisperModel;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The check the engines' lock ITs share (#949): a batch call started in-process parks at a yield point of its own, its
 * first once live work comes, and a whisper transcription in the same process runs to its end while it is parked. Were
 * a ggml or backend lock held across the park, the transcription would wait for the batch call, which waits for the
 * live turn the check holds until the transcription is done: it would time out. The batch call then goes on to its end.
 *
 * <p>Unlike {@link GpuGateLockIT}'s draw, these engines tell no step to a test: the gate's figures say where the call
 * is. Its turn is taken once its model is loaded (InProcessProvider), so "batch" means it runs; a park counted as a
 * yield is one at a yield point, between two of its steps, not at its start.
 */
final class BatchParkLock {
    static final String TRANSCRIPTION = "whisper-base.en";
    /** The transcription's bound: a few seconds' audio on whisper base.en, loaded already. */
    static final long BOUND_SECONDS = 30;

    private BatchParkLock() {}

    static boolean onGpu() {
        String path = System.getProperty("fornax.library.path", "");
        return !path.isEmpty() && !path.endsWith("-cpu") && !path.endsWith("-null");
    }

    /** Skips the test off a GPU, or without whisper base.en or Kokoro (which says the audio) downloaded. */
    static void assumeReady() {
        assumeTrue(onGpu(), "not on a GPU backend");
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "not downloaded: " + TRANSCRIPTION);
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro, which says the audio, not downloaded");
    }

    /** A sentence Kokoro says, for the transcription: its mono samples and rate. */
    record Said(float[] audio, int rate) {}

    static Said said() {
        try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
            var speech = tts.speak("Speech becomes text, with a time for every word.", "af_heart");
            return new Said(speech.left(), speech.sampleRate());
        }
    }

    /**
     * Starts the batch call, parks it at its first yield point once it runs by holding a live turn, transcribes while
     * it is parked, then lets it go and returns what it made.
     *
     * @param what        the batch call, for the messages
     * @param transcriber a loaded transcriber
     * @param batch       starts the batch call
     */
    static <T> T check(String what, Transcriber transcriber, Said said, Supplier<CompletableFuture<T>> batch)
            throws Exception {
        assertFalse(transcriber.transcribe(said.audio(), said.rate(), "en").text().isBlank(), "loaded, and it hears");
        GpuGate gate = GpuGate.of("0");
        long yieldsBefore = gate.stats().yields();
        CompletableFuture<T> made = batch.get();
        GpuGate.Turn live = null;
        try {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);   // the model's load comes first
            // running: past its load, and past a park at its start in the linger after the transcription above
            while (!gate.stats().state().equals("batch")) {
                assertFalse(made.isDone(), () -> what + " ended before it ran: " + gate.stats());
                assertTrue(System.nanoTime() < deadline, () -> what + " never ran: " + gate.stats());
                Thread.sleep(1);
            }
            live = gate.enter(GpuGate.Priority.LIVE, "the test's live work");
            deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
            while (!(gate.stats().batchParked() && gate.stats().yields() > yieldsBefore)) {
                assertFalse(made.isDone(), () -> what + " ended without parking at a yield point: " + gate.stats());
                assertTrue(System.nanoTime() < deadline, () -> what + " never parked at a yield point: " + gate.stats());
                Thread.sleep(5);
            }
            long yields = gate.stats().yields();
            long t0 = System.nanoTime();
            Transcription heard = CompletableFuture
                    .supplyAsync(() -> transcriber.transcribe(said.audio(), said.rate(), "en"))
                    .get(BOUND_SECONDS, TimeUnit.SECONDS);
            double took = (System.nanoTime() - t0) / 1e9;
            assertTrue(heard.text().toLowerCase(Locale.ROOT).contains("every word"), heard.text());
            assertTrue(gate.stats().batchParked(), "still parked: the transcription ran beside the parked " + what);
            assertEquals(yields, gate.stats().yields(), what + " took no step meanwhile");
            assertFalse(made.isDone());
            System.out.printf(Locale.ROOT, "[gpu-gate] transcribed in %.2f s while %s was parked at a yield point%n",
                    took, what);
        } finally {
            if (live != null) live.close();
        }
        T out = made.get(20, TimeUnit.MINUTES);
        GpuGate.Job job = gate.stats().lastJob();
        assertNotNull(job, "its turn closed");
        assertTrue(job.yields() >= 1, job.summary());
        System.out.println("[gpu-gate] " + job.summary());
        return out;
    }
}
