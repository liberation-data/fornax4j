package org.fornax4j.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.internal.Resampling;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class SpeakerTest {

    /** An in-process speaker as a provider writes one: only the three-argument speak, at 24 kHz. */
    private static final class Fixed implements Speaker {
        final AtomicInteger calls = new AtomicInteger();
        final Speech speech = new Speech(new float[] {0.25f, -0.5f, 0.75f, 0f, 0.125f}, 24000);

        @Override public String id() { return "fixed"; }
        @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
        @Override public Speech speak(String text, String voice, float speed) {
            calls.incrementAndGet();
            return speech;
        }
    }

    /**
     * A speaker whose speech is a sample per character of the piece, at 24 kHz, that records what it was asked; each
     * call waits for {@link #go} once {@link #hold} is set, telling {@link #speaking}.
     */
    private static final class Recording implements Speaker {
        final List<String> asked = new CopyOnWriteArrayList<>();
        volatile CountDownLatch hold, speaking = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        volatile RuntimeException fails;

        @Override public String id() { return "recording"; }
        @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
        @Override public Speech speak(String text, String voice, float speed) {
            asked.add(text + "|" + voice + "|" + speed);
            speaking.countDown();
            if (hold != null) {
                try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (fails != null) throw fails;
            return new Speech(new float[text.length()], 24000).withSpeedMethod(speed == 0 ? SpeedMethod.OWN : SpeedMethod.STRETCH);
        }
    }

    @Test
    void speechIsStreamedAPieceAtATimeInOrder() throws Exception {
        Recording s = new Recording();
        List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        s.speakAsync("Hello there. How are you?  Fine!", "af_heart", 1.5f, 0, c -> {
            chunks.add(c);
            threads.add(Thread.currentThread());
        }).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("Hello there.", "How are you?", "Fine!"), chunks.stream().map(SpeechChunk::text).toList());
        assertEquals(List.of(1, 2, 3), chunks.stream().map(SpeechChunk::piece).toList(), "each says which piece it is");
        assertTrue(chunks.stream().allMatch(c -> c.pieces() == 3), "of how many, from the first");
        assertEquals(List.of("Part 1 of 3", "Part 2 of 3", "Part 3 of 3"),
                chunks.stream().map(c -> c.progress().message()).toList());
        assertEquals(List.of("Hello there.|af_heart|1.5", "How are you?|af_heart|1.5", "Fine!|af_heart|1.5"), s.asked);
        assertEquals(12, chunks.get(0).samples().length, "each piece's own speech");
        assertTrue(chunks.stream().allMatch(c -> c.sampleRate() == 24000));
        assertTrue(chunks.stream().allMatch(c -> c.speedMethod() == SpeedMethod.STRETCH), "each piece's own speed method");
        assertFalse(threads.contains(Thread.currentThread()), "off the calling thread");
    }

    @Test
    void streamedSpeechAtARateIsResampledPieceByPiece() throws Exception {
        Recording s = new Recording();
        List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
        s.speakAsync("One. Two.", null, 0, 16000, chunks::add).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(16000, 16000), chunks.stream().map(SpeechChunk::sampleRate).toList());
        assertTrue(chunks.stream().allMatch(c -> c.speedMethod() == SpeedMethod.OWN), "its speed method kept through the resampling");
        assertEquals(Resampling.speech(new Speech(new float[4], 24000), 16000).samples().length, chunks.get(0).samples().length);
    }

    /** A long first sentence is cut at a clause: the pieces count the clause as one. */
    @Test
    void aClauseIsAPieceOfItsOwn() throws Exception {
        Recording s = new Recording();
        List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
        s.speakAsync("This first sentence, which runs on for rather more than sixty characters, ends here. Short.",
                null, 0, 0, chunks::add).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("This first sentence,", "which runs on for rather more than sixty characters, ends here.",
                "Short."), chunks.stream().map(SpeechChunk::text).toList());
        assertEquals(List.of("1/3", "2/3", "3/3"), chunks.stream().map(c -> c.piece() + "/" + c.pieces()).toList());
    }

    /** A chunk's piece and count, checked; as a Progress, so speech shows its progress as an image's steps do. */
    @Test
    void aChunkSaysWhichPieceItIsAsAProgress() {
        float[] none = new float[0];
        Progress p = new SpeechChunk(none, 24000, "Two.", 2, 5).progress();
        assertEquals(new Progress(2, 5, "Part 2 of 5"), p);
        assertEquals(0.4, p.fraction(), 1e-9);
        assertEquals(new Progress(1, 1, "Part 1 of 1"), new SpeechChunk(none, 24000, "One.", 1, 1).progress());

        SpeechChunk old = new SpeechChunk(none, 24000, "Hi.");
        assertEquals(0, old.piece(), "the old constructor's: unknown");
        assertEquals(0, old.pieces());
        assertEquals(new Progress(0, 0, "Speaking"), old.progress());
        assertTrue(Double.isNaN(old.progress().fraction()));
        assertEquals(new Progress(3, 0, "Part 3"), new SpeechChunk(none, 24000, "Hi.", 3, 0).progress(),
                "a piece's number without their count");

        for (int[] bad : new int[][] {{-1, 0}, {0, -1}, {0, 2}, {3, 2}, {-1, 2}})
            assertThrows(IllegalArgumentException.class, () -> new SpeechChunk(none, 24000, "Hi.", bad[0], bad[1]),
                    bad[0] + " of " + bad[1]);
        assertThrows(IllegalArgumentException.class, () -> new SpeechChunk(none, 0, "Hi.", 1, 1));
        assertThrows(NullPointerException.class, () -> new SpeechChunk(null, 24000, "Hi.", 1, 1));
        assertThrows(NullPointerException.class, () -> new SpeechChunk(none, 24000, null, 1, 1));
    }

    /** Everything speak refuses, refused here and now, not by the future: nothing is spoken. */
    @Test
    void aStreamedCallIsCheckedBeforeItReturns() {
        Recording s = new Recording();
        for (Runnable bad : List.<Runnable>of(
                () -> s.speakAsync(" ", null, 0, 0, c -> {}),
                () -> s.speakAsync("a".repeat(4097), null, 0, 0, c -> {}),
                () -> s.speakAsync("a\u0000b", null, 0, 0, c -> {}),
                () -> s.speakAsync("Hi", null, 5, 0, c -> {}),
                () -> s.speakAsync("Hi", null, 0, 7999, c -> {}),
                () -> s.speakAsync("Hi", "@clip.wav", 0, 0, c -> {})))
            assertThrows(IllegalArgumentException.class, bad::run);
        assertThrows(NullPointerException.class, () -> s.speakAsync("Hi", null, 0, 0, null));
        assertEquals(List.of(), s.asked);
    }

    /** Once cancel returns, no chunk comes: the piece being spoken is dropped, and no other is started. */
    @Test
    void cancellingStopsTheSpeechAndNoChunkComesAfter() throws Exception {
        Recording s = new Recording();
        s.hold = new CountDownLatch(1);
        List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
        var f = s.speakAsync("One. Two. Three.", null, 0, 0, chunks::add);
        assertTrue(s.speaking.await(5, TimeUnit.SECONDS));   // speaking the first piece
        assertTrue(f.cancel(true));
        s.go.countDown();
        assertThrows(CancellationException.class, () -> f.get(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        assertEquals(List.of(), chunks, "the piece under way is dropped");
        assertEquals(List.of("One.|null|0.0"), s.asked, "no other piece started");
    }

    /** A cancel from another thread waits for a chunk being given; one from the callback itself stops what follows. */
    @Test
    void aCancelFromTheCallbackStopsTheRest() throws Exception {
        Recording s = new Recording();
        List<String> got = new CopyOnWriteArrayList<>();
        var future = new java.util.concurrent.CompletableFuture<java.util.concurrent.CompletableFuture<Void>>();
        var f = s.speakAsync("One. Two. Three.", null, 0, 0, c -> {
            got.add(c.text());
            future.join().cancel(true);
        });
        future.complete(f);
        assertThrows(CancellationException.class, () -> f.get(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        assertEquals(List.of("One."), got);
        assertTrue(s.asked.size() <= 2, s.asked.toString());
    }

    /**
     * Barge-in from another thread: a cancel while a chunk is being given waits for the callback to return, and then no
     * chunk comes, though the next piece is spoken by then.
     */
    @Test
    void aCancelFromAnotherThreadWaitsForTheChunkBeingGiven() throws Exception {
        Recording s = new Recording();
        List<String> got = new CopyOnWriteArrayList<>();
        var inCallback = new CountDownLatch(1);
        var letGo = new CountDownLatch(1);
        var f = s.speakAsync("One. Two. Three.", null, 0, 0, c -> {
            got.add(c.text());
            inCallback.countDown();
            try { letGo.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(inCallback.await(5, TimeUnit.SECONDS));
        var cancelled = new java.util.concurrent.CompletableFuture<Boolean>();
        Thread.ofVirtual().start(() -> cancelled.complete(f.cancel(true)));
        Thread.sleep(200);
        assertFalse(cancelled.isDone(), "cancel waits for the chunk being given to be taken");
        letGo.countDown();
        assertTrue(cancelled.get(5, TimeUnit.SECONDS));
        assertThrows(CancellationException.class, () -> f.get(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        assertEquals(List.of("One."), got, "nothing once cancel has returned");
        assertTrue(s.asked.size() <= 2, s.asked.toString());
    }

    @Test
    void aFailingCallbackFailsTheFutureAndStopsTheSpeech() throws Exception {
        Recording s = new Recording();
        var thrown = new IllegalStateException("the player is closed");
        var f = s.speakAsync("One. Two. Three.", null, 0, 0, c -> { throw thrown; });
        var e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertSame(thrown, e.getCause());
        Thread.sleep(100);
        assertEquals(List.of("One.|null|0.0"), s.asked);
    }

    @Test
    void aFailingModelFailsTheFutureWithItsException() throws Exception {
        Recording s = new Recording();
        s.fails = new ModelFailedException(ModelFailedException.FAILED);
        List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
        var e = assertThrows(ExecutionException.class, () -> s.speakAsync("One. Two.", null, 0, 0, chunks::add).get(5, TimeUnit.SECONDS));
        assertSame(s.fails, e.getCause(), "the exception itself");
        assertEquals(List.of(), chunks);
    }

    @Test
    void speechAtARateIsTheModelsResampled() {
        Fixed s = new Fixed();
        Speech r = s.speak("Hi", null, 0, 16000);
        assertEquals(16000, r.sampleRate());
        assertArrayEquals(Resampling.speech(s.speech, 16000).samples(), r.samples(), "as a server resamples it");
        assertSame(s.speech, s.speak("Hi", null, 0, 0), "0: the model's own rate");
    }

    @Test
    void aRateOutsideEightToFortyEightKilohertzIsRefusedBeforeTheModelSpeaks() {
        Fixed s = new Fixed();
        for (int rate : new int[] {-1, 7999, 48001})
            assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", null, 0, rate), rate + " Hz");
        assertEquals(0, s.calls.get());
    }
}
