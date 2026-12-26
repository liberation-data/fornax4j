package org.fornax4j.gpu;

import org.fornax4j.Models;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Stems;
import org.fornax4j.api.Track;
import org.fornax4j.demucs.DemucsModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A stem separation parked at a yield point holds no ggml or backend lock (#949): while HTDemucs (the catalogue's
 * {@code htdemucs}, 42M) is parked between two of its passes, a whisper transcription in the same process runs to its
 * end, and the separation goes on once the live work is done ({@link BatchParkLock}). Demucs ticks nothing: its yield
 * points are its passes' progress, between graphs.
 *
 * <p>On a GPU backend only, with htdemucs, whisper-base.en and Kokoro in the Hugging Face cache; skipped otherwise. A
 * 60-second synthetic mix, several passes.
 */
// 40 minutes a test, not the build's 10 (#1290): BatchParkLock.check waits up to 10 minutes to run, 5 to park, 30 s to
// transcribe and 20 to finish, and its own message says more than a JUnit timeout.
@Timeout(value = 40, unit = TimeUnit.MINUTES)
@Models({"thepatch/htdemucs-GGUF/htdemucs-42M-v1.0-F32.gguf", "whisper-base.en", "kokoro"})
class DemucsGateLockIT {
    static final String STEMS = "thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf";

    /** A bass note and a kick on every beat, noise hats between, at 120 bpm, as DemucsModelIT's mix. */
    static Track mix(int rate, int seconds) {
        int n = rate * seconds, beat = rate / 2;
        float[] l = new float[n], r = new float[n];
        Random rnd = new Random(7);
        for (int i = 0; i < n; i++) {
            double s = (i % beat) / (double) rate;
            double bass = 0.25 * Math.exp(-3 * s) * Math.sin(2 * Math.PI * 55 * s);
            double kick = 0.5 * Math.exp(-25 * s) * Math.sin(2 * Math.PI * (50 + 100 * Math.exp(-30 * s)) * s);
            double hat = 0.08 * Math.exp(-200 * ((i + beat / 2) % beat) / (double) rate) * (rnd.nextDouble() * 2 - 1);
            l[i] = (float) (bass + kick + hat);
            r[i] = (float) (bass + kick + 0.7 * hat);
        }
        return new Track(l, r, rate);
    }

    @Test
    void aTranscriptionRunsToItsEndWhileASeparationIsParkedBetweenPasses() throws Exception {
        BatchParkLock.assumeReady();
        assumeTrue(DemucsModel.Weights.HTDEMUCS.downloaded(), "not downloaded: htdemucs");
        var said = BatchParkLock.said();
        Track song = mix(44100, 60);
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var transcriber = fornax.transcriber(BatchParkLock.TRANSCRIPTION);
            var separator = fornax.stemSeparator(STEMS);
            Stems stems = BatchParkLock.check("the separation", transcriber, said,
                    () -> CompletableFuture.supplyAsync(() -> separator.separate(song)));
            assertFalse(stems.names().isEmpty(), "stems");
            for (String name : stems.names()) assertEquals(song.seconds(), stems.get(name).seconds(), 0.1, name);
        }
    }
}
