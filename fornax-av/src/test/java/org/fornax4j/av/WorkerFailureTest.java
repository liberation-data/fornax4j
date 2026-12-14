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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.fornax4j.Worker;
import org.junit.jupiter.api.Test;

/**
 * A decoder crash and a decoder stuck past its time limit, with the shim's test copy (build/ffmpeg/<platform>-test,
 * built with -DFORNAX_AV_TEST: an input starting FORNAX-AV-CRASH segfaults it, FORNAX-AV-HANG spins it for good): each
 * fails only that input, and the next decode works, in a new worker.
 */
class WorkerFailureTest {
    /** Deadlines the test fires itself, when it likes: each is kept, and none runs on its own. */
    static final class HeldDeadlines implements AudioDecoder.Timer {
        final List<Runnable> armed = new CopyOnWriteArrayList<>();
        final List<Long> pidsWhenArmed = new CopyOnWriteArrayList<>();
        private final AudioDecoder decoder;

        HeldDeadlines(AudioDecoder decoder) {
            this.decoder = decoder;
            decoder.timer = this;
        }

        @Override public Future<?> schedule(Runnable task, long millis) {
            armed.add(task);
            pidsWhenArmed.add(decoder.worker().pid());
            return new CompletableFuture<Void>();
        }

        Runnable last() { return armed.get(armed.size() - 1); }
    }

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
            HeldDeadlines held = new HeldDeadlines(d);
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
            assertEquals(d.worker().pid(), held.pidsWhenArmed.get(held.pidsWhenArmed.size() - 1), "started before its deadline was armed, though the call started it");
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

    /**
     * A deadline that fires once its call has returned (its timer late, the call just in time) kills nothing: not the
     * worker the next call is using, the same process or one started after a crash. It holds no pid; it kills the
     * worker serving its own call, and only while that call runs.
     */
    @Test void aDeadlineThatFiresAfterItsCallReturnedKillsNothing() {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            HeldDeadlines held = new HeldDeadlines(d);
            byte[] wav = Natives.fixture("tone-s16.wav");
            byte[] args = AudioDecoder.args(Decode.DEFAULT).bytes(wav).toBytes();
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            Runnable returned = held.last();
            // the next call, in the same worker: the late deadline fires while it runs
            long pid = d.worker().pid();
            int starts = d.worker().starts();
            AtomicBoolean fired = new AtomicBoolean();
            AudioDecoder.Result.read(d.call("decode", args, Decode.DEFAULT.timeLimit(), e -> { if (fired.compareAndSet(false, true)) returned.run(); })).check();
            assertTrue(fired.get());
            assertEquals(pid, d.worker().pid(), "the worker the next call used is alive");
            assertEquals(starts, d.worker().starts());
            // a crash, then a call in the next worker, with the crashed call's deadline and the earlier one firing in it
            assertEquals(AvException.Reason.DECODER_CRASHED, assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-CRASH"), Decode.DEFAULT)).reason());
            Runnable crashed = held.last();
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            long next = d.worker().pid();
            AtomicBoolean firedAgain = new AtomicBoolean();
            AudioDecoder.Result.read(d.call("decode", args, Decode.DEFAULT.timeLimit(), e -> {
                if (firedAgain.compareAndSet(false, true)) { crashed.run(); returned.run(); }
            })).check();
            assertTrue(firedAgain.get());
            assertEquals(next, d.worker().pid(), "the new worker is alive");
            assertEquals(starts + 1, d.worker().starts(), "the crash's restart only");
            // and after every call has returned
            held.armed.forEach(Runnable::run);
            assertEquals(next, d.worker().pid());
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            assertEquals(starts + 1, d.worker().starts());
        }
    }

    /** A call that really overruns: its deadline kills the worker running it, and the call is TIMED_OUT. */
    @Test void aDeadlineThatFiresWhileItsCallRunsKillsItsWorker() throws Exception {
        Path natives = Natives.assumeTestNatives();
        try (AudioDecoder d = decoder(natives)) {
            HeldDeadlines held = new HeldDeadlines(d);
            byte[] wav = Natives.fixture("tone-s16.wav");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            int armed = held.armed.size();
            long pid = d.worker().pid();
            int starts = d.worker().starts();
            // a limit the worker's own guard won't reach in this test: only the parent's deadline ends it
            var stuck = CompletableFuture.supplyAsync(() ->
                    assertThrows(AvException.class, () -> d.decode(input("FORNAX-AV-HANG"), Decode.DEFAULT.withTimeLimit(Duration.ofMinutes(5)))));
            long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (held.armed.size() == armed && System.nanoTime() < until) Thread.sleep(10);
            assertEquals(armed + 1, held.armed.size(), "the stuck call armed its deadline");
            Thread.sleep(300);   // the input is in the worker, spinning
            held.last().run();
            AvException e = stuck.get(30, TimeUnit.SECONDS);
            assertEquals(AvException.Reason.TIMED_OUT, e.reason(), e.getMessage());
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "its worker was killed");
            assertEquals(8000, d.decode(wav, Decode.DEFAULT).sampleRate());
            assertEquals(starts + 1, d.worker().starts(), "the next decode ran in a new worker");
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
