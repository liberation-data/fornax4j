package org.fornax4j;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.ListenProgress;
import org.fornax4j.api.Transcription;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The engine-free live transcription, with a voice detector that hears loud frames as speech and a decoder that reads
 * words off the audio's level: no native library. Audio is a script of words (300 ms each, at a level that names the
 * word, 100 ms apart) and silences, at 16 kHz, so every time is known to the sample; nothing waits on the clock for its
 * result, only for the threads to get there.
 */
class ListeningTest {
    static final int RATE = 16_000;
    /** 20 ms at 16 kHz: a browser's or a phone's audio frame. */
    static final int CHUNK = 320;

    final List<Listening> opened = new ArrayList<>();

    @AfterEach
    void closeAll() { opened.forEach(Listening::close); }

    // ---- audio ----

    /** A word's level: its number, readable back off the audio. */
    static float level(int k) { return 0.2f + 0.005f * (k % 150); }

    /** The audio of a script, built up. */
    static final class Script {
        float[] samples = new float[0];

        Script silence(double seconds) { return add(new float[(int) Math.round(seconds * RATE)]); }

        /** Words {@code from} to {@code to - 1}: 300 ms each, then 100 ms of silence. */
        Script words(int from, int to) {
            for (int k = from; k < to; k++) {
                float[] w = new float[RATE * 3 / 10];
                Arrays.fill(w, level(k));
                add(w);
                silence(0.1);
            }
            return this;
        }

        private Script add(float[] x) {
            float[] c = Arrays.copyOf(samples, samples.length + x.length);
            System.arraycopy(x, 0, c, samples.length, x.length);
            samples = c;
            return this;
        }
    }

    static void feed(Listening s, float[] audio, int chunk) {
        for (int at = 0; at < audio.length; at += chunk) s.feed(Arrays.copyOfRange(audio, at, Math.min(audio.length, at + chunk)));
    }

    // ---- the stand-ins ----

    /** Loud frames are speech. */
    static final class FakeVad implements SpeechProbabilities {
        volatile boolean closed;

        @Override public int frameSamples() { return 512; }

        @Override public float[] probs(float[] frames) {
            float[] p = new float[frames.length / 512];
            for (int f = 0; f < p.length; f++) {
                double sum = 0;
                for (int i = f * 512; i < (f + 1) * 512; i++) sum += Math.abs(frames[i]);
                p[f] = sum / 512 > 0.05 ? 0.9f : 0.02f;
            }
            return p;
        }

        @Override public void close() { closed = true; }
    }

    /** A decode it was asked for. */
    record Asked(int samples, String prompt, String language, long buffered) {}

    /** Reads each loud stretch as a word, named by its level; blocks while told to, until stopped. */
    static final class FakeDecoder implements Listening.Decoder {
        final List<Asked> asked = new CopyOnWriteArrayList<>();
        final Semaphore entered = new Semaphore(0);
        volatile IntFunction<String> name = k -> "w" + k;
        volatile String detects = "en";
        /** The decode (counting from 1) that throws; 0 for none. */
        volatile int failOn;
        volatile Listening stream;
        private boolean blocked, stopped;   // guarded by this

        synchronized void block() { blocked = true; }

        synchronized void unblock() {
            blocked = false;
            notifyAll();
        }

        synchronized boolean stopped() { return stopped; }

        @Override public WindowDecoder.Decoded decode(float[] pcm, String prompt, String language) {
            asked.add(new Asked(pcm.length, prompt, language, stream == null ? 0 : stream.bufferedSamples()));
            entered.release();
            synchronized (this) {
                while (blocked && !stopped) {
                    try { wait(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                }
                if (stopped) throw new CancellationException("stopped");
            }
            if (asked.size() == failOn) throw new IllegalStateException("the engine failed");
            List<Transcription.Word> words = new ArrayList<>();
            int i = 0;
            while (i < pcm.length) {
                if (Math.abs(pcm[i]) <= 0.05) { i++; continue; }
                int start = i;
                while (i < pcm.length && Math.abs(pcm[i]) > 0.05) i++;
                int k = Math.round((pcm[(start + i) / 2] - 0.2f) / 0.005f);
                words.add(new Transcription.Word(name.apply(k), start / (double) RATE, i / (double) RATE, 0.9));
            }
            return new WindowDecoder.Decoded(words, language != null ? language : detects);
        }

        @Override public synchronized void stop() {
            stopped = true;
            notifyAll();
        }
    }

    /** The events given, and the threads they were given on. */
    static final class Events implements Consumer<ListenEvent> {
        final List<ListenEvent> all = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();
        volatile Consumer<ListenEvent> also = e -> {};

        @Override public void accept(ListenEvent e) {
            threads.add(Thread.currentThread().getName());
            all.add(e);
            also.accept(e);
        }

        List<ListenEvent.Final> finals() {
            return all.stream().filter(e -> e instanceof ListenEvent.Final).map(e -> (ListenEvent.Final) e).toList();
        }

        List<String> kinds() {
            return all.stream().filter(e -> !(e instanceof ListenEvent.Partial)).map(e -> e.getClass().getSimpleName()).toList();
        }
    }

    final FakeDecoder decoder = new FakeDecoder();
    final FakeVad vad = new FakeVad();
    final Events events = new Events();
    final CountDownLatch done = new CountDownLatch(1);
    static final AtomicInteger NAMES = new AtomicInteger();

    Listening open(ListenOptions options) { return open(options, Listening.WINDOW_SECONDS, Listening.BACKLOG_SECONDS); }

    Listening open(ListenOptions options, int window, int backlog) {
        var s = new Listening("fornax-listen-test-" + NAMES.incrementAndGet(), decoder, vad, options, events,
                done::countDown, window, backlog);
        decoder.stream = s;
        opened.add(s);
        return s.start();
    }

    static void await(BooleanSupplier condition, String what) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) fail("timed out waiting for " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /** Waits for {@code latch} in a callback, which can't throw InterruptedException: up to {@code seconds}. */
    static void awaitIn(CountDownLatch latch, int seconds) {
        try { assertTrue(latch.await(seconds, TimeUnit.SECONDS)); } catch (InterruptedException x) { throw new IllegalStateException(x); }
    }

    static String words(int from, int to) {
        List<String> w = new ArrayList<>();
        for (int k = from; k < to; k++) w.add("w" + (k % 150));
        return String.join(" ", w);
    }

    // ---- what it says, and in what order ----

    /**
     * Two turns with a pause between: each speech start and end, then its Final, settled at the endpoint with every
     * word, timed in seconds from the stream's start as the audio has them; Partials only within a turn, and every
     * event on one thread of the stream's own.
     */
    @Test
    void eachTurnIsHeardInOrderOnOneThread() throws Exception {
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().silence(0.5).words(0, 5).silence(1).words(5, 9).silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);

        assertEquals(List.of("SpeechStarted", "SpeechEnded", "Final", "SpeechStarted", "SpeechEnded", "Final"), events.kinds());
        assertEquals(1, events.threads.stream().distinct().count(), events.threads.toString());
        assertTrue(events.threads.getFirst().endsWith("-events"), events.threads.getFirst());
        var started = (ListenEvent.SpeechStarted) events.all.getFirst();
        assertEquals(0.48, started.at(), 1e-9, "the first loud frame: 512 samples each, the word in the 16th's last 192");
        List<ListenEvent.Final> f = events.finals();
        assertEquals(words(0, 5), f.get(0).transcription().text());
        assertEquals(words(5, 9), f.get(1).transcription().text());
        assertTrue(f.get(0).endOfSpeech() && f.get(1).endOfSpeech());
        assertEquals("en", f.get(0).transcription().language());
        var first = f.get(0).transcription().words().getFirst();
        assertEquals(0.5, first.start(), 1e-9, "from the stream's start");
        assertEquals(0.8, first.end(), 1e-9);
        assertEquals(0.9, first.probability());
        var fifth = f.get(1).transcription().words().getFirst();
        assertEquals(3.5, fifth.start(), 1e-9, "0.5 s, five words of 0.4 s, then a second");
        assertTrue(f.get(0).end() >= 2.4 && f.get(0).end() <= 2.4 + 0.2 + 0.1, "to just after the last word: " + f.get(0).end());
        // Partials come between a start and that turn's Final, each saying words of the turn
        boolean inTurn = false;
        for (ListenEvent e : events.all) {
            if (e instanceof ListenEvent.SpeechStarted) inTurn = true;
            if (e instanceof ListenEvent.Final) inTurn = false;
            if (e instanceof ListenEvent.Partial p) {
                assertTrue(inTurn, "a Partial outside a turn");
                assertTrue((words(0, 9) + " ").contains(p.text().isEmpty() ? "" : p.text() + " "), p.text());
            }
        }
        assertEquals(1, done.getCount(), "finished, it goes on: it still holds what it holds");
        s.close();
        assertEquals(0, done.getCount(), "closed: given back");
        assertTrue(vad.closed);
    }

    /** Without interim results there are no Partials, and the Finals are the same. */
    @Test
    void withoutInterimThereAreNoPartials() throws Exception {
        var s = open(ListenOptions.of(RATE).withInterim(false));
        feed(s, new Script().silence(0.5).words(0, 5).silence(1).words(5, 9).silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        assertTrue(events.all.stream().noneMatch(e -> e instanceof ListenEvent.Partial), events.all.toString());
        assertEquals(List.of(words(0, 5), words(5, 9)), events.finals().stream().map(f -> f.transcription().text()).toList());
        assertEquals(2, decoder.asked.size(), "each turn read once, at its end");
    }

    /**
     * A callback held up on its first event misses the Partials made meanwhile, all but the latest, and gets every other
     * event; finish completes once it has taken the Final.
     */
    @Test
    void aSlowCallbackGetsTheLatestPartialAndEveryFinal() throws Exception {
        var held = new CountDownLatch(1);
        events.also = e -> {
            if (e instanceof ListenEvent.SpeechStarted) {
                awaitIn(held, 20);
            }
        };
        var s = open(ListenOptions.of(RATE));
        float[] speech = new Script().words(0, 10).samples;
        int reads = 0;
        for (int at = 0; at + 8000 <= speech.length; at += 8000) {   // half a second at a time, each read before the next
            s.feed(Arrays.copyOfRange(speech, at, at + 8000));
            int want = ++reads;
            await(() -> decoder.asked.size() >= want, "read " + want);
        }
        feed(s, new Script().silence(1).samples, CHUNK);
        // the end read ahead in the silence: the worker has queued the last Partial before it, as it works in order
        await(() -> decoder.asked.size() >= 9, "the end read ahead");
        CompletableFuture<Void> finished = s.finish();
        assertFalse(finished.isDone(), "the callback hasn't taken the Final yet");
        held.countDown();
        finished.get(20, TimeUnit.SECONDS);

        assertEquals(8, reads);
        List<ListenEvent.Partial> partials = events.all.stream().filter(e -> e instanceof ListenEvent.Partial)
                .map(e -> (ListenEvent.Partial) e).toList();
        assertEquals(1, partials.size(), "eight read, the latest given: " + partials);
        assertEquals(List.of("SpeechStarted", "SpeechEnded", "Final"), events.kinds());
        assertTrue(events.all.get(1) instanceof ListenEvent.Partial, "the Partial where the first of them was");
        assertEquals(words(0, 10), events.finals().getFirst().transcription().text());
    }

    // ---- finishing ----

    /**
     * finish() settles what has been fed, as a Final that isn't an end of speech, completes once it is given, and the
     * stream goes on: audio fed after it is heard as before, timed from the stream's start, and its own finish()
     * settles it. One with nothing new since gives no Final, and finishes in a row complete in order.
     */
    @Test
    void finishSettlesWhatIsFedAndTheStreamGoesOn() throws Exception {
        var s = open(ListenOptions.of(RATE));
        // a pause after each piece, shorter than the endpointing: only finish() settles them
        feed(s, new Script().silence(0.3).words(0, 3).silence(0.3).samples, CHUNK);
        assertNull(s.finish().get(20, TimeUnit.SECONDS));
        ListenEvent last = events.all.getLast();
        assertInstanceOf(ListenEvent.Final.class, last, "the Final given before the future completed");
        var first = (ListenEvent.Final) last;
        assertEquals(words(0, 3), first.transcription().text());
        assertFalse(first.endOfSpeech());
        assertEquals(0.3, first.transcription().words().getFirst().start(), 1e-9);

        feed(s, new Script().silence(0.5).words(3, 5).silence(0.3).samples, CHUNK);   // from 1.8 s
        assertNull(s.finish().get(20, TimeUnit.SECONDS));
        List<ListenEvent.Final> f = events.finals();
        assertEquals(2, f.size(), events.all.toString());
        var second = f.get(1);
        assertEquals(words(3, 5), second.transcription().text(), "nothing of the first piece again");
        assertFalse(second.endOfSpeech());
        assertEquals(2.3, second.transcription().words().getFirst().start(), 1e-9, "from the stream's start");
        assertEquals(3.0, second.transcription().words().getLast().end(), 1e-9);
        assertTrue(second.start() >= first.end(), first.end() + " then " + second.start());

        var again = s.finish();
        var andAgain = s.finish();
        assertNull(andAgain.get(20, TimeUnit.SECONDS));
        assertTrue(again.isDone(), "in order: the first of them done before the second");
        assertNull(again.get());
        assertEquals(2, events.finals().size(), "nothing new: no Final");
    }

    /** finish() during speech settles it there, and the rest of the speech goes on as the next piece. */
    @Test
    void finishDuringSpeechSettlesItThereAndGoesOn() throws Exception {
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 3).samples, CHUNK);   // ends 100 ms after the third word: still speech
        s.finish().get(20, TimeUnit.SECONDS);
        feed(s, new Script().words(3, 6).silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        List<ListenEvent.Final> f = events.finals();
        assertEquals(List.of(words(0, 3), words(3, 6)), f.stream().map(x -> x.transcription().text()).toList());
        assertFalse(f.get(0).endOfSpeech());
        assertTrue(f.get(1).endOfSpeech(), "the second piece ends at its pause");
        assertEquals(1.2, f.get(1).transcription().words().getFirst().start(), 1e-9);
    }

    /** Two finish() calls in a row during speech: the second, with nothing new since the first, gives no Final. */
    @Test
    void aSecondFinishDuringSpeechWithNothingNewGivesNoFinal() throws Exception {
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 3).samples, CHUNK);   // still speech at its end
        s.finish().get(20, TimeUnit.SECONDS);
        s.finish().get(20, TimeUnit.SECONDS);
        assertEquals(List.of(words(0, 3)), events.finals().stream().map(f -> f.transcription().text()).toList());
    }

    /** With no speech, finish completes after what was given, with no Final; the decoder never ran. */
    @Test
    void finishWithNothingToSettleCompletesAtOnce() throws Exception {
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        assertEquals(List.of(), events.all);
        assertEquals(List.of(), decoder.asked, "silence is never read");
    }

    // ---- long speech ----

    /**
     * 70 s of speech without a pause, with no endpointing: Finals as the 30 s window fills, each cut at the end of a
     * word, which together have every word once, in order; no window read is longer than 30 s, and the audio kept
     * stays within it.
     */
    @Test
    void longSpeechIsCutAtWordsAsTheWindowFills() throws Exception {
        var s = open(ListenOptions.of(RATE).withEndpointingMs(null), 30, 120);
        feed(s, new Script().words(0, 175).samples, CHUNK);
        s.finish().get(60, TimeUnit.SECONDS);

        List<ListenEvent.Final> f = events.finals();
        assertTrue(f.size() >= 3, "70 s in 30 s windows: " + f.size());
        List<String> heard = new ArrayList<>();
        for (int i = 0; i < f.size(); i++) {
            var fin = f.get(i);
            assertFalse(fin.endOfSpeech());
            assertTrue(fin.end() - fin.start() <= 30, fin.start() + " to " + fin.end());
            fin.transcription().words().forEach(w -> heard.add(w.text()));
            if (i < f.size() - 1)
                assertEquals(fin.transcription().words().getLast().end(), fin.end(), 1e-4, "cut at the end of a word");
            if (i > 0) assertEquals(f.get(i - 1).end(), fin.start(), 1e-9, "the next window starts at the cut");
        }
        assertEquals(words(0, 175), String.join(" ", heard), "every word once, in order");
        assertTrue(decoder.asked.stream().allMatch(a -> a.samples() <= 30 * RATE), "no read past the window");
        long most = decoder.asked.stream().mapToLong(Asked::buffered).max().orElseThrow();
        assertTrue(most <= 31L * RATE, "kept " + most + " samples");
    }

    /**
     * With no endpointing, speech then a long silence: the speech is settled once the window fills, and the silence
     * after it is never read, however long it goes on.
     */
    @Test
    void withoutEndpointingSilenceAfterSpeechIsNeverRead() throws Exception {
        var s = open(ListenOptions.of(RATE).withEndpointingMs(null).withInterim(false), 30, 120);
        feed(s, new Script().words(0, 3).silence(70).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        assertEquals(List.of(words(0, 3)), events.finals().stream().map(f -> f.transcription().text()).toList());
        assertEquals(1, decoder.asked.size(), "the speech read once: " + decoder.asked);
        assertTrue(decoder.asked.getFirst().samples() < 2 * RATE, "its tail, not the silence: " + decoder.asked);
    }

    /** With no endpointing, a finish() long after speech has stopped settles the speech without reading the silence. */
    @Test
    void withoutEndpointingFinishAfterSpeechDoesntReadTheSilence() throws Exception {
        var s = open(ListenOptions.of(RATE).withEndpointingMs(null).withInterim(false));
        feed(s, new Script().words(0, 3).silence(10).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        assertEquals(List.of(words(0, 3)), events.finals().stream().map(f -> f.transcription().text()).toList());
        assertEquals(1, decoder.asked.size(), "the speech read once: " + decoder.asked);
        assertTrue(decoder.asked.getFirst().samples() < 2 * RATE, "its tail, not the silence: " + decoder.asked);
    }

    /**
     * With endpointing, a window that fills in the silence after speech, before its endpoint: the speech is settled
     * without reading the silence after its tail, and the endpoint still ends the turn.
     */
    @Test
    void aWindowFullInTheSilenceBeforeTheEndpointDoesntReadIt() throws Exception {
        var s = open(ListenOptions.of(RATE).withEndpointingMs(5000), 10, 60);
        feed(s, new Script().words(0, 20).silence(6).samples, CHUNK);   // speech to 7.9 s; the window full at 9.6 s
        s.finish().get(20, TimeUnit.SECONDS);
        assertTrue(decoder.asked.stream().allMatch(a -> a.samples() <= 8.2 * RATE), "past the tail: " + decoder.asked);
        List<ListenEvent.Final> f = events.finals();
        assertEquals(words(0, 20), String.join(" ", f.stream().map(x -> x.transcription().text()).filter(t -> !t.isEmpty()).toList()));
        assertTrue(f.getLast().endOfSpeech(), "the endpoint ends the turn: " + f);
    }

    // ---- what each read is given ----

    /**
     * A read's prompt is the text of the Finals so far, its last 600 characters from a word's start, then the
     * vocabulary, last, where whisper weighs it most; before any Final, the vocabulary alone.
     */
    @Test
    void thePromptCarriesEarlierTextThenTheVocabulary() throws Exception {
        decoder.name = k -> "w" + k + "-abcdefghij";   // long words: two turns are past the budget
        var s = open(ListenOptions.of(RATE).withVocabulary(List.of("Fornax4j", "Kokoro")));
        feed(s, new Script().words(0, 25).silence(1).words(25, 50).silence(1).words(50, 55).silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);

        assertEquals("Fornax4j, Kokoro", decoder.asked.getFirst().prompt(), "before any Final");
        List<ListenEvent.Final> f = events.finals();
        assertEquals(3, f.size());
        String said = f.get(0).transcription().text() + " " + f.get(1).transcription().text();
        assertTrue(said.length() > 600, "past the budget: " + said.length());
        String prompt = decoder.asked.getLast().prompt();
        assertTrue(prompt.endsWith(" Fornax4j, Kokoro"), prompt);
        String context = prompt.substring(0, prompt.length() - " Fornax4j, Kokoro".length());
        assertTrue(context.length() <= 600, context.length() + " characters");
        assertTrue(said.endsWith(context), "the last of what was said");
        assertTrue(said.contains(" " + context), "from a word's start");
    }

    /**
     * A detected language is kept once a Final covers two seconds: reads before it detect, reads after it are told it.
     */
    @Test
    void aDetectedLanguageIsFixedAfterTheFirstLongFinal() throws Exception {
        decoder.detects = "fr";
        var s = open(ListenOptions.of(RATE).withInterim(false));
        // a short turn (two words: 0.9 s with its tail), a long one (3.8 s with its lead-in and tail), then one more
        feed(s, new Script().words(0, 2).silence(1).words(2, 10).silence(1).words(10, 12).silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        assertEquals(3, decoder.asked.size());
        assertEquals(Arrays.asList(null, null, "fr"), decoder.asked.stream().map(Asked::language).toList());
        assertTrue(events.finals().stream().allMatch(f -> "fr".equals(f.transcription().language())));
    }

    /** A language given is used from the first read. */
    @Test
    void aLanguageGivenIsUsedThroughout() throws Exception {
        var s = open(ListenOptions.of(RATE).withLanguage("de").withInterim(false));
        feed(s, new Script().words(0, 2).silence(1).samples, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        assertEquals(List.of("de"), decoder.asked.stream().map(Asked::language).toList());
    }

    /** Audio at another rate is resampled: the same words, at the same times. */
    @Test
    void audioAtAnotherRateIsHeardAtItsTimes() throws Exception {
        var s = open(ListenOptions.of(48000));
        float[] at16 = new Script().silence(0.5).words(0, 3).silence(1).samples;
        feed(s, org.fornax4j.api.internal.Resampling.resample(at16, RATE, 48000), 960);
        s.finish().get(20, TimeUnit.SECONDS);
        var f = events.finals().getFirst();
        assertEquals(words(0, 3), f.transcription().text());
        assertEquals(0.5, f.transcription().words().getFirst().start(), 0.002);
    }

    // ---- closing ----

    /**
     * Closed while speech goes on: nothing is given after close() returns, the stream has given back what it holds,
     * and the audio and finish() it is then given are refused.
     */
    @Test
    void nothingIsGivenAfterClose() throws Exception {
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 10).samples, CHUNK);
        s.close();
        int given = events.all.size();
        assertEquals(0, done.getCount(), "given back before close() returned");
        assertTrue(vad.closed);
        var e = assertThrows(IllegalStateException.class, () -> s.feed(new float[CHUNK]));
        assertTrue(e.getMessage().contains("closed"), e.getMessage());
        assertThrows(IllegalStateException.class, s::finish);
        s.close();   // again: nothing
        assertEquals(given, events.all.size());
        assertTrue(events.all.stream().noneMatch(ev -> ev instanceof ListenEvent.Failed), "closing isn't failing");
    }

    /** Closed from its own callback: close() returns there at once, and nothing more is given. */
    @Test
    void closedFromTheCallbackItGivesNothingMore() throws Exception {
        var s = open(ListenOptions.of(RATE));
        var fed = new CountDownLatch(1);
        events.also = e -> {
            if (!(e instanceof ListenEvent.Final)) return;
            awaitIn(fed, 20);
            s.close();
        };
        feed(s, new Script().words(0, 3).silence(1).words(3, 6).silence(1).samples, CHUNK);
        fed.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS), "the stream's threads finish the close");
        assertInstanceOf(ListenEvent.Final.class, events.all.getLast());
        assertEquals(1, events.finals().size());
        assertThrows(IllegalStateException.class, () -> s.feed(new float[CHUNK]));
    }

    /**
     * Closed during a decode that won't end by itself: the decode is stopped, and close() returns, with no Failed; a
     * finish() asked for before is cancelled.
     */
    @Test
    void closeStopsADecodeUnderWay() throws Exception {
        decoder.block();
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 5).samples, CHUNK);
        assertTrue(decoder.entered.tryAcquire(20, TimeUnit.SECONDS), "a decode started");
        var finished = s.finish();
        s.close();
        assertTrue(decoder.stopped());
        assertEquals(0, done.getCount());
        assertTrue(events.all.stream().noneMatch(e -> e instanceof ListenEvent.Failed), events.all.toString());
        var x = assertThrows(ExecutionException.class, () -> finished.get(20, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, x.getCause());
    }

    // ---- falling behind, and failing ----

    /**
     * feed() never waits for the model: two minutes of audio go in while a decode is held up, and once it goes on, all
     * of it is written down.
     */
    @Test
    void feedReturnsAtOnceWhileTheModelIsBusy() throws Exception {
        decoder.block();
        var s = open(ListenOptions.of(RATE), 30, 150);
        float[] audio = new Script().words(0, 300).samples;   // 120 s
        long t0 = System.nanoTime();
        feed(s, audio, CHUNK);
        long took = System.nanoTime() - t0;
        assertTrue(took < TimeUnit.SECONDS.toNanos(5), "fed in " + took / 1_000_000 + " ms");
        assertTrue(decoder.entered.tryAcquire(20, TimeUnit.SECONDS));
        decoder.unblock();
        s.finish().get(60, TimeUnit.SECONDS);
        assertTrue(events.all.stream().noneMatch(e -> e instanceof ListenEvent.Failed));
        assertEquals(words(0, 300), String.join(" ", events.finals().stream().map(f -> f.transcription().text()).toList()));
    }

    /**
     * Audio piling up past what the stream holds fails it, saying how far behind it fell; audio fed after that is
     * ignored, as a reader thread may feed one more frame, and finish() fails with the same error.
     */
    @Test
    void fallingTooFarBehindFailsTheStream() throws Exception {
        decoder.block();
        var s = open(ListenOptions.of(RATE));   // a 30 s window and 30 s of backlog
        feed(s, new Script().words(0, 175).samples, CHUNK);   // 70 s
        await(() -> !events.all.isEmpty() && events.all.getLast() instanceof ListenEvent.Failed, "the Failed");
        var failed = (ListenEvent.Failed) events.all.getLast();
        assertInstanceOf(StreamOverflowException.class, failed.error());
        assertTrue(failed.error().getMessage().matches("the transcription fell behind the audio by \\d+\\.\\d s, more than "
                + "this stream's memory allows"), failed.error().getMessage());
        assertTrue(decoder.stopped(), "its decode stopped");
        s.feed(new float[CHUNK]);   // ignored
        var x = assertThrows(ExecutionException.class, () -> s.finish().get(20, TimeUnit.SECONDS));
        assertSame(failed.error(), x.getCause());
        assertTrue(done.await(20, TimeUnit.SECONDS), "what it held given back");
        assertEquals(1, events.all.stream().filter(e -> e instanceof ListenEvent.Failed).count());
        s.close();
        assertThrows(IllegalStateException.class, () -> s.feed(new float[CHUNK]), "closed by the caller: refused");
    }

    /**
     * A callback stuck while the stream goes on: once more events wait for it than the stream keeps, the stream fails
     * with the listener falling behind, given as the last event once the callback returns; finish() fails with it, and
     * the events past the cap are not kept.
     */
    @Test
    void aCallbackTooFarBehindFailsTheStream() throws Exception {
        var held = new CountDownLatch(1);
        var holding = new CountDownLatch(1);
        events.also = e -> {
            if (events.all.size() == 1) {
                holding.countDown();
                awaitIn(held, 60);
            }
        };
        var s = open(ListenOptions.of(RATE).withEndpointingMs(100).withInterim(false), 30, 600);
        // a word, then a pause past the endpointing: a start, an end and a Final each
        float[] turn = new Script().words(0, 1).silence(0.2).samples;
        int turns = EventDelivery.MOST_WAITING / 3 + 10;
        float[] audio = new float[turn.length * turns];
        for (int i = 0; i < turns; i++) System.arraycopy(turn, 0, audio, i * turn.length, turn.length);
        // the first turn, then the rest once the callback holds its first event: else, the callback's thread slow to
        // take it, the worker could fill the queue with the first still in it, one fewer given
        s.feed(Arrays.copyOf(audio, turn.length));
        assertTrue(holding.await(20, TimeUnit.SECONDS), "the callback holds the first event");
        feed(s, Arrays.copyOfRange(audio, turn.length, audio.length), 16_000);
        assertTrue(done.await(60, TimeUnit.SECONDS), "the worker stopped, what it held given back");
        var finished = s.finish();
        held.countDown();
        var x = assertThrows(ExecutionException.class, () -> finished.get(20, TimeUnit.SECONDS));
        assertInstanceOf(StreamOverflowException.class, x.getCause());
        assertEquals("the listener fell behind: " + (EventDelivery.MOST_WAITING + 1) + " events waiting, more than this"
                + " stream keeps", x.getCause().getMessage());
        await(() -> events.all.getLast() instanceof ListenEvent.Failed, "the Failed");
        assertSame(x.getCause(), ((ListenEvent.Failed) events.all.getLast()).error());
        assertEquals(EventDelivery.MOST_WAITING + 2, events.all.size(), "the first, those kept, the Failed");
    }

    /** A decode that throws fails the stream with its error, after the events before it; finish() fails with it. */
    @Test
    void aDecoderFailureEndsTheStream() throws Exception {
        decoder.failOn = 1;
        var s = open(ListenOptions.of(RATE).withInterim(false));
        feed(s, new Script().words(0, 3).silence(1).samples, CHUNK);
        var x = assertThrows(ExecutionException.class, () -> s.finish().get(20, TimeUnit.SECONDS));
        assertEquals("the engine failed", x.getCause().getMessage());
        assertEquals(List.of("SpeechStarted", "SpeechEnded", "Failed"), events.kinds());
        assertSame(x.getCause(), ((ListenEvent.Failed) events.all.getLast()).error());
        s.feed(new float[CHUNK]);   // failed: ignored
        assertTrue(done.await(20, TimeUnit.SECONDS));
    }

    /**
     * A finish() asked for once the stream has failed, before its Failed is given: it fails after the Failed, as one
     * asked for before the failure does, so the events before it have been given when it completes; one asked for
     * after the Failed fails at once.
     */
    @Test
    void aFinishAfterAFailureCompletesOnceItsFailedIsGiven() throws Exception {
        var held = new CountDownLatch(1);
        events.also = e -> {
            if (e instanceof ListenEvent.SpeechStarted) {
                awaitIn(held, 20);
            }
        };
        decoder.failOn = 1;
        var s = open(ListenOptions.of(RATE).withInterim(false));
        feed(s, new Script().words(0, 3).silence(1).samples, CHUNK);
        assertTrue(done.await(20, TimeUnit.SECONDS), "the worker failed, its Failed behind the held callback");
        var finished = s.finish();
        assertFalse(finished.isDone(), "not before the Failed is given");
        held.countDown();
        var x = assertThrows(ExecutionException.class, () -> finished.get(20, TimeUnit.SECONDS));
        assertEquals("the engine failed", x.getCause().getMessage());
        assertEquals(List.of("SpeechStarted", "SpeechEnded", "Failed"), events.kinds(), "all given before it completed");
        assertTrue(s.finish().isCompletedExceptionally(), "after the Failed: failed at once");
    }

    /**
     * Closed after a failure whose Failed the callback hasn't taken yet: a finish() asked for before the failure still
     * completes, rather than waiting for ever on a step the close dropped.
     */
    @Test
    void aFinishBeforeAFailureCompletesWhenClosedBeforeTheFailedIsGiven() throws Exception {
        var held = new CountDownLatch(1);
        events.also = e -> {
            if (e instanceof ListenEvent.SpeechStarted) {
                awaitIn(held, 20);
            }
        };
        decoder.block();
        decoder.failOn = 1;
        var s = open(ListenOptions.of(RATE).withInterim(false));
        feed(s, new Script().words(0, 3).silence(1).samples, CHUNK);
        assertTrue(decoder.entered.tryAcquire(20, TimeUnit.SECONDS), "a decode started");
        var finished = s.finish();
        decoder.unblock();   // it throws: the stream fails, its Failed behind the held callback
        await(() -> done.getCount() == 0, "the worker done");
        var closing = Thread.ofPlatform().start(s::close);
        await(() -> closing.getState() == Thread.State.WAITING || !closing.isAlive(), "close() waiting for the callback");
        held.countDown();
        closing.join(20_000);
        assertFalse(closing.isAlive());
        var x = assertThrows(ExecutionException.class, () -> finished.get(20, TimeUnit.SECONDS));
        assertEquals("the engine failed", x.getCause().getMessage(), "the stream's failure, as its Failed carries it");
    }

    /** A callback that throws fails the stream with what it threw, given to it as the last event. */
    @Test
    void aCallbackThatThrowsEndsTheStream() throws Exception {
        var thrown = new IllegalArgumentException("the caller's bug");
        events.also = e -> { if (e instanceof ListenEvent.SpeechStarted) throw thrown; };
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 3).silence(1).samples, CHUNK);
        var x = assertThrows(ExecutionException.class, () -> s.finish().get(20, TimeUnit.SECONDS));
        assertSame(thrown, x.getCause());
        List<String> kinds = events.kinds();
        assertEquals("SpeechStarted", kinds.getFirst());
        assertEquals("Failed", kinds.getLast(), "the last event: " + kinds);
        assertSame(thrown, ((ListenEvent.Failed) events.all.getLast()).error());
    }

    /** Audio that is no sound is refused, as a whole transcription's is. */
    @Test
    void audioThatIsNoSoundIsRefused() {
        var s = open(ListenOptions.of(RATE));
        assertThrows(IllegalArgumentException.class, () -> s.feed(new float[0]));
        assertThrows(IllegalArgumentException.class, () -> s.feed(new float[] {0, Float.NaN}));
    }

    // ---- keeping up ----

    /** The progress told, and the threads it was told on. */
    static final class Progress implements Consumer<ListenProgress> {
        final List<ListenProgress> all = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();

        @Override public void accept(ListenProgress p) {
            threads.add(Thread.currentThread().getName());
            all.add(p);
        }
    }

    static final Duration FRAME = Duration.ofNanos(512 * 62_500L);

    /** Behind by no more than the detector's part-frame, as a stream that keeps up is. */
    static void nearZero(Listening s) {
        Duration b = s.backlog().orElseThrow();
        assertTrue(b.compareTo(FRAME) < 0, "behind by " + b);
    }

    /**
     * A model held in a read: the audio fed meanwhile is all owed, in the audio's time, and once it lets go the stream
     * catches up to near zero.
     */
    @Test
    void theBacklogGrowsWhileTheModelIsHeldAndFallsOnceItCatchesUp() throws Exception {
        decoder.block();
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 3).samples, CHUNK);
        assertTrue(decoder.entered.tryAcquire(20, TimeUnit.SECONDS), "a read under way");
        feed(s, new Script().words(3, 13).samples, CHUNK);   // 4 s more while it reads
        Duration held = s.backlog().orElseThrow();
        assertTrue(held.compareTo(Duration.ofSeconds(4)) >= 0 && held.compareTo(Duration.ofSeconds(5)) <= 0,
                "the 4 s fed since, and the little of the first part not heard yet: " + held);
        decoder.unblock();
        s.finish().get(20, TimeUnit.SECONDS);
        nearZero(s);
    }

    /**
     * Through speech, silence a detector hears and drops, and an endpoint's wait, a stream that keeps up owes nothing; at
     * 48 kHz, too, counted in the audio's time rather than its frames.
     */
    @Test
    void aStreamThatKeepsUpOwesNothingThroughSpeechSilenceAndEndpointsAtAnyRate() throws Exception {
        float[] at16 = new Script().silence(10).words(0, 5).silence(2).samples;
        var s = open(ListenOptions.of(RATE));
        feed(s, at16, CHUNK);
        s.finish().get(20, TimeUnit.SECONDS);
        nearZero(s);
        assertEquals(List.of("SpeechStarted", "SpeechEnded", "Final"), events.kinds(), "the silence and the endpoint heard");

        float[] at48 = new float[at16.length * 3];
        for (int i = 0; i < at48.length; i++) at48[i] = at16[i / 3];
        var t = open(ListenOptions.of(48_000));
        feed(t, at48, CHUNK * 3);
        t.finish().get(20, TimeUnit.SECONDS);
        nearZero(t);

        for (int rate : new int[] {8_000, 44_100}) {   // rates 16 kHz doesn't divide: down and up
            float[] at = new float[(int) ((long) at16.length * rate / RATE)];
            for (int i = 0; i < at.length; i++) at[i] = at16[(int) ((long) i * RATE / rate)];
            var u = open(ListenOptions.of(rate));
            feed(u, at, rate / 50);
            u.finish().get(20, TimeUnit.SECONDS);
            nearZero(u);
        }
    }

    /** Closed or failed, it owes nothing. */
    @Test
    void aStreamClosedOrFailedOwesNothing() throws Exception {
        decoder.block();
        var s = open(ListenOptions.of(RATE));
        feed(s, new Script().words(0, 3).samples, CHUNK);
        assertTrue(decoder.entered.tryAcquire(20, TimeUnit.SECONDS));
        feed(s, new Script().words(3, 8).samples, CHUNK);
        assertTrue(s.backlog().orElseThrow().compareTo(Duration.ofSeconds(1)) > 0);
        s.close();
        assertEquals(Duration.ZERO, s.backlog().orElseThrow());

        var failed = open(ListenOptions.of(RATE));
        failed.feed(new float[61 * RATE]);   // past what it holds: it fails at once, none of this heard
        assertEquals(Duration.ZERO, failed.backlog().orElseThrow());
    }

    /**
     * The audio fed less that heard, at 16 kHz whatever the caller's rate; read on two threads a feed apart, heard may
     * be ahead of fed for a moment, which is none behind, never a negative backlog.
     */
    @Test
    void behindIsCountedAtSixteenKilohertzAndNeverBelowZero() {
        assertEquals(16_000, Listening.behind(48_000, 48_000, 0));
        assertEquals(8_000, Listening.behind(44_100, 44_100, 8_000));
        assertEquals(0, Listening.behind(8_000, 8_000, 16_000));
        assertEquals(0, Listening.behind(320, 16_000, 512), "heard read after a feed it hasn't seen counted");
    }

    /** With no listener, no timer: nothing is told, and nothing is scheduled to. */
    @Test
    void noListenerKeepsNoTimer() {
        assertFalse(open(ListenOptions.of(RATE)).tellingProgress());
    }

    /**
     * A model stuck in a read gives no events, but progress is still told, on the events' thread, the backlog growing
     * as the audio comes and what was heard standing still.
     */
    @Test
    void progressIsToldWhileTheModelIsStuck() throws Exception {
        decoder.block();
        var progress = new Progress();
        var s = open(ListenOptions.of(RATE).withProgress(Duration.ofMillis(100), progress));
        assertTrue(s.tellingProgress());
        feed(s, new Script().words(0, 3).samples, CHUNK);
        assertTrue(decoder.entered.tryAcquire(20, TimeUnit.SECONDS), "a read under way");
        await(() -> events.all.size() == 1, "its speech's start, given before the read");
        int before = events.all.size();
        feed(s, new Script().words(3, 8).samples, CHUNK);   // 2 s more
        await(() -> !progress.all.isEmpty()
                && progress.all.getLast().backlog().compareTo(Duration.ofSeconds(2)) >= 0, "the backlog told");
        int told = progress.all.size();
        await(() -> progress.all.size() >= told + 2, "told again, the read still stuck");
        assertEquals(before, events.all.size(), "no event meanwhile");
        var last = progress.all.getLast();
        assertTrue(last.backlog().compareTo(Duration.ofSeconds(2)) >= 0, "still behind: " + last);
        assertEquals(progress.all.get(told - 1).processed(), last.processed(), "nothing heard meanwhile");
        assertTrue(progress.threads.stream().allMatch(n -> n.endsWith("-events")), progress.threads.toString());
        decoder.unblock();
        s.finish().get(20, TimeUnit.SECONDS);
        int caught = progress.all.size();
        await(() -> progress.all.size() > caught + 1, "told once caught up");
        assertTrue(progress.all.getLast().backlog().compareTo(FRAME) < 0, "caught up: " + progress.all.getLast());
    }

    /** Once closed, nothing more is told, and the timer is gone. */
    @Test
    void nothingIsToldOnceClosed() throws Exception {
        var progress = new Progress();
        var s = open(ListenOptions.of(RATE).withProgress(Duration.ofMillis(100), progress));
        await(() -> progress.all.size() >= 2, "told while open");
        s.close();
        assertFalse(s.tellingProgress(), "cancelled");
        int told = progress.all.size();
        Thread.sleep(400);
        assertEquals(told, progress.all.size());
    }

    /** A progress listener that throws fails the stream with what it threw, as the event callback's would. */
    @Test
    void aProgressListenerThatThrowsEndsTheStream() throws Exception {
        var thrown = new IllegalStateException("the meter's bug");
        var told = new AtomicInteger();
        var s = open(ListenOptions.of(RATE).withProgress(Duration.ofMillis(100), p -> {
            told.incrementAndGet();
            throw thrown;
        }));
        await(() -> !events.all.isEmpty() && events.all.getLast() instanceof ListenEvent.Failed, "the Failed");
        assertSame(thrown, ((ListenEvent.Failed) events.all.getLast()).error());
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertFalse(s.tellingProgress(), "cancelled with the failure");
        assertEquals(Duration.ZERO, s.backlog().orElseThrow());
        Thread.sleep(400);
        assertEquals(1, told.get(), "nothing told after the Failed");
    }

    /** A listener slower than its interval isn't flooded: the tellings due meanwhile are one, given once it returns. */
    @Test
    void aSlowListenerIsToldOnceForTheTellingsItMissed() throws Exception {
        var release = new CountDownLatch(1);
        var told = new AtomicInteger();
        open(ListenOptions.of(RATE).withProgress(Duration.ofMillis(100), p -> {
            if (told.incrementAndGet() == 1) {
                try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
        }));
        await(() -> told.get() == 1, "the first telling");
        Thread.sleep(800);   // some eight tellings due meanwhile
        release.countDown();
        await(() -> told.get() >= 2, "the one waiting");
        Thread.sleep(50);
        assertTrue(told.get() <= 5, "one waited, not each missed: " + told.get());   // room for a tick or two on a slow machine
    }

    /** The stream holds its window and its backlog, at the audio's rate. */
    @Test
    void itHoldsItsWindowAndBacklog() { assertEquals(60L * 48000, Listening.heldFrames(48000)); }
}
