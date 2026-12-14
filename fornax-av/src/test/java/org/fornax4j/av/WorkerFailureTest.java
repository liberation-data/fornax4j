package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import org.fornax4j.Worker;
import org.junit.jupiter.api.Test;

/**
 * A decoder crash and a decoder stuck past its time limit, with the shim's test copy (build/ffmpeg/<platform>-test,
 * built with -DFORNAX_AV_TEST: an input starting FORNAX-AV-CRASH segfaults it, FORNAX-AV-HANG spins it for good): each
 * fails only that input, and the next decode works, in a new worker.
 */
class WorkerFailureTest {
    static AudioDecoder decoder(Path testNatives) {
        return Confined.decoder(Worker.Options.DEFAULT.withJvmArgs("-Dfornax.ffmpeg.library.path=" + testNatives)
                .withBackoff(Duration.ofMillis(10), Duration.ofMillis(100)));
    }

    /** An input that starts with the hook's word, then bytes that must never be quoted. */
    static byte[] input(String hook) {
        byte[] b = Arrays.copyOf((hook + " private words of the input ").getBytes(StandardCharsets.US_ASCII), 4096);
        Arrays.fill(b, 64, b.length, (byte) 'x');
        return b;
    }

    @Test void aCrashFailsOnlyThatInput() {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            byte[] wav = Natives.fixture("tone-s16.wav");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            int starts = d.worker().starts();
            java.nio.file.Path shared = d.launcher() != null ? d.launcher().lastShared() : null;
            AvException e = assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-CRASH"), Decode.DEFAULT));
            assertEquals(AvException.Reason.DECODER_CRASHED, e.reason(), e.getMessage());
            assertFalse(e.getMessage().contains("private"), "no bytes of the input: " + e.getMessage());
            assertNull(e.getCause(), "nor the worker's crash, whose output could hold them");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            assertEquals(starts + 1, d.worker().starts(), "in a new worker");
            assertEquals(d.worker().pid(), d.deadlinePid, "whose pid its deadline would kill, though the call started it");
            if (shared != null) assertFalse(java.nio.file.Files.exists(shared), "the crashed worker's shared-memory folder is deleted: " + shared);
        }
    }

    @Test void aDecoderStuckPastItsTimeLimitIsKilled() {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            byte[] wav = Natives.fixture("tone-s16.wav");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            long start = System.nanoTime();
            AvException e = assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-HANG"), Decode.DEFAULT.withTimeLimit(Duration.ofMillis(300))));
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertEquals(AvException.Reason.TIMED_OUT, e.reason(), e.getMessage());
            assertTrue(ms >= 2000 && ms < 8000, "ended about two seconds past its limit, not at once nor much later: " + ms + " ms");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
        }
    }

    @Test void aCallQueuedBehindAStuckOneIsntFailedByIt() throws Exception {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            byte[] wav = Natives.fixture("tone-s16.wav");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            var stuck = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-HANG"), Decode.DEFAULT.withTimeLimit(Duration.ofSeconds(3)))));
            Thread.sleep(500);   // the stuck decode is running in the worker
            // its deadline (some 3 s from here) is timed from when it starts, after the stuck one: it kills no worker of the other's
            assertEquals(8000, d.decode(wav, Decode.DEFAULT.withTimeLimit(Duration.ofMillis(400))).sampleRate());
            AvException e = stuck.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(AvException.Reason.TIMED_OUT, e.reason(), "ended by its own deadline, not the other call's: " + e.getMessage());
        }
    }

    @Test void aStreamWhoseWorkerCrashedSaysSo() {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            byte[] webm = Natives.fixture("tone.webm");
            PushDecoder s = d.stream(Decode.DEFAULT);
            s.feed(ByteBuffer.wrap(webm, 0, webm.length / 2));
            assertEquals(AvException.Reason.DECODER_CRASHED, assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-CRASH"), Decode.DEFAULT)).reason());
            AvException e = assertThrows(AvException.class, () -> s.feed(ByteBuffer.wrap(webm, webm.length / 2, webm.length - webm.length / 2)));
            assertEquals(AvException.Reason.DECODER_CRASHED, e.reason(), e.getMessage());
            s.close();
            // a new stream decodes, in the new worker
            try (PushDecoder again = d.stream(Decode.DEFAULT)) {
                assertNotEquals(s.id, again.id, "a stream in the new worker never has the id of one in the old");
                again.feed(ByteBuffer.wrap(webm));
                assertEquals(48000, again.finish().sampleRate());
            }
        }
    }

    @Test void aStreamOpenedRightAfterACrashDecodes() {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            byte[] webm = Natives.fixture("tone.webm");
            assertEquals(AvException.Reason.DECODER_CRASHED, assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-CRASH"), Decode.DEFAULT)).reason());
            // its open starts the next worker: the stream is that worker's, not taken for the crashed one's
            try (PushDecoder s = d.stream(Decode.DEFAULT)) {
                s.feed(ByteBuffer.wrap(webm));
                assertEquals(48000, s.finish().sampleRate());
            }
        }
    }
}
