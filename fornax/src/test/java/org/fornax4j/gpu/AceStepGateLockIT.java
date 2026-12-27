package org.fornax4j.gpu;

import org.fornax4j.Models;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Song;
import org.fornax4j.api.SongRequest;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An ACE-Step song parked at a yield point holds no ggml or backend lock (#949): while ace-step-turbo (the smallest
 * catalogue song set, no lyric LM) is parked at a tick of its shim's cancel poll, a whisper transcription in the same
 * process runs to its end, and the song goes on once the live work is done ({@link BatchParkLock}).
 *
 * <p>On a GPU backend only, with ace-step-turbo, whisper-base.en and Kokoro in the Hugging Face cache; skipped
 * otherwise. A 10-second song of the set's 8 steps.
 */
// 40 minutes a test, not the build's 10 (#1290): BatchParkLock.check waits up to 10 minutes to run, 5 to park, 30 s to
// transcribe and 20 to finish, and its own message says more than a JUnit timeout.
@Timeout(value = 40, unit = TimeUnit.MINUTES)
@Models({"ace-step-turbo", "whisper-base.en", "kokoro"})
class AceStepGateLockIT {
    static final String SONG = "ace-step-turbo";

    @Test
    void aTranscriptionRunsToItsEndWhileASongIsParkedAtATick() throws Exception {
        BatchParkLock.assumeReady();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require(SONG)).available(), "not downloaded: " + SONG);
        var said = BatchParkLock.said();
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var transcriber = fornax.transcriber(BatchParkLock.TRANSCRIPTION);
            var maker = fornax.songMaker(SONG);
            Song song = BatchParkLock.check("the song", transcriber, said, () -> maker.songAsync(
                    SongRequest.of("lo-fi piano, soft drums").withLyrics("[verse]\nrain on the window").withSeconds(10)
                            .withSeed(7)));
            assertTrue(song.track().seconds() > 5, "a song: " + song.track().seconds() + " s");
        }
    }
}
