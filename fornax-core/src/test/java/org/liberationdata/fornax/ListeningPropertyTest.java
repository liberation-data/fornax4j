package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.ListenEvent;
import org.liberationdata.fornax.api.ListenOptions;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.internal.Resampling;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link Listening} against random scripts of speech and silence, seeded so each is the same every run: speech and
 * silences from a frame to over 30 s, every endpointing (none, and from 100 ms to 10 s), Partials on and off, finish()
 * at random places (in silence, between words mid-speech, twice in a row), at 16 and 48 kHz. The decoder knows where
 * the script's words are, and gives those a reading covers (clipped at its edges, as a model hears a word cut off), so
 * what was read, and what was settled, can be checked against the script:
 *
 * <ol type="a">
 *   <li>every reading covers some speech (a frame of it at least), starts no more than the lead-in before speech,
 *       and ends no later than the tail after it: no reading is of silence;</li>
 *   <li>a Final has no words only where it ends a turn whose words a window cut or finish() settled already, and
 *       never two such in a row;</li>
 *   <li>every word of the speech is in exactly one Final: none lost, none twice, across cuts and flushes;</li>
 *   <li>Finals, and the words in them, come in time order, each word within its Final;</li>
 *   <li>every finish() completes, in the order asked;</li>
 *   <li>the audio kept stays within the window.</li>
 * </ol>
 */
class ListeningPropertyTest {
    static final int RATE = 16_000;
    static final int FS = 512;
    /** The scripts run, from seed {@link #FIRST}: 1000 take about 10 s. */
    static final int SCRIPTS = 1000;
    static final long FIRST = 1;
    /** A word's level: loud to the stand-in voice detector, at either rate. */
    static final float LOUD = 0.5f;

    // ---- scripts ----

    /** A word of the script, in samples at 16 kHz: {@code [start, end)}. */
    record Word(int id, long start, long end) {}

    record Script(long seed, float[] audio, List<Word> words, List<Long> finishes, int rate, Integer endpointingMs,
                  boolean interim, int chunk) {
        @Override public String toString() {
            StringBuilder b = new StringBuilder("seed " + seed + " at " + rate + " Hz, endpointing " + endpointingMs
                    + ", interim " + interim + ", chunk " + chunk + ", " + audio.length / (double) RATE + " s: ");
            long at = 0;
            int i = 0;
            while (i < words.size()) {   // the speech as runs of words, with the silences between
                Word w = words.get(i);
                if (w.start() > at) b.append(String.format("[%.3f-%.3f silence] ", at / (double) RATE, w.start() / (double) RATE));
                int j = i;
                while (j + 1 < words.size() && words.get(j + 1).start() - words.get(j).end() <= RATE / 10) j++;
                b.append(String.format("[%.3f-%.3f %d words] ", w.start() / (double) RATE, words.get(j).end() / (double) RATE, j - i + 1));
                at = words.get(j).end();
                i = j + 1;
            }
            b.append("finish at ").append(finishes.stream().map(f -> String.format("%.3f", f / (double) RATE)).toList());
            return b.toString();
        }
    }

    /** Builds a script: words, gaps between them and silences, at 16 kHz; finish() where it is called. */
    static final class Builder {
        float[] audio = new float[RATE];
        int length;
        final List<Word> words = new ArrayList<>();
        final List<Long> finishes = new ArrayList<>();

        Builder word(int samples) {
            words.add(new Word(words.size(), length, length + samples));
            grow(samples);
            Arrays.fill(audio, length, length + samples, LOUD);
            length += samples;
            return this;
        }

        Builder silence(int samples) {
            grow(samples);
            length += samples;
            return this;
        }

        /** Words of 300 ms, 100 ms apart, for {@code seconds}. */
        Builder speech(double seconds) {
            for (int n = 0; n < seconds / 0.4; n++) word(ms(300)).silence(ms(100));
            return this;
        }

        Builder finish() {
            finishes.add((long) length);
            return this;
        }

        Script build(long seed, int rate, Integer endpointingMs, boolean interim, int chunk) {
            float[] at16 = Arrays.copyOf(audio, length);
            return new Script(seed, rate == RATE ? at16 : Resampling.resample(at16, RATE, rate), List.copyOf(words),
                    List.copyOf(finishes), rate, endpointingMs, interim, chunk);
        }

        private void grow(int n) { if (length + n > audio.length) audio = Arrays.copyOf(audio, Math.max(length + n, 2 * audio.length)); }
    }

    static int ms(double ms) { return (int) Math.round(ms * RATE / 1000); }

    static double logUniform(Random r, double min, double max) { return Math.exp(Math.log(min) + r.nextDouble() * Math.log(max / min)); }

    /** A random script, the same for the same seed. */
    static Script random(long seed) {
        Random r = new Random(seed);
        int rate = r.nextInt(3) == 0 ? 48_000 : RATE;
        Integer[] endpointings = {null, null, 100, 150, 300, 500, 1000, 2500, 5000, 10_000};
        Integer endpointingMs = endpointings[r.nextInt(endpointings.length)];
        boolean interim = r.nextBoolean();
        int chunk = r.nextBoolean() ? 320 : 160 + r.nextInt(16_000);
        var b = new Builder();
        // places finish() may go: [from, to) at 16 kHz, clear of words by a few ms, which 48 kHz's resampling lags
        List<long[]> places = new ArrayList<>();
        int margin = ms(6);
        b.silence(r.nextInt(4) == 0 ? 0 : ms(logUniform(r, 32, 3000)));
        places.add(new long[] {0, Math.max(0, b.length - margin)});
        int segments = 1 + r.nextInt(5);
        for (int s = 0; s < segments && b.length < 100 * RATE; s++) {
            double speech = r.nextInt(7) == 0 ? 20_000 + r.nextDouble() * 20_000 : logUniform(r, 32, 6000);
            int end = b.length + ms(speech);
            if (speech < 100) b.word(ms(speech));
            else while (b.length < end) {
                b.word(Math.min(ms(64 + r.nextInt(637)), Math.max(ms(64), end - b.length)));
                if (b.length >= end) break;
                int gap = ms(20 + r.nextInt(81));
                if (gap > 2 * margin) places.add(new long[] {b.length + margin, b.length + gap - margin});
                b.silence(gap);
            }
            double silence = r.nextInt(7) == 0 ? 10_000 + r.nextDouble() * 25_000 : logUniform(r, 32, 3000);
            long from = b.length;
            b.silence(Math.max(ms(silence), 2 * margin + 1));
            places.add(new long[] {from + margin, b.length - margin});
        }
        List<Long> finishes = new ArrayList<>();
        for (int n = r.nextInt(5); n > 0; n--) {
            long[] p = places.get(r.nextInt(places.size()));
            long at = p[1] > p[0] ? p[0] + (long) (r.nextDouble() * (p[1] - p[0])) : p[0];
            finishes.add(at);
            if (r.nextInt(4) == 0) finishes.add(at);   // twice in a row
        }
        finishes.add((long) b.length);   // and at the end, to settle the rest
        if (r.nextInt(4) == 0) finishes.add((long) b.length);
        finishes.sort(null);
        b.finishes.addAll(finishes);
        return b.build(seed, rate, endpointingMs, interim, chunk);
    }

    // ---- running one ----

    /** A reading the decoder was asked for: {@code [from, to)} at 16 kHz, and the audio the stream kept then. */
    record Read(long from, long to, long buffered) {}

    /**
     * Gives the script's words a reading covers, clipped at its edges, timed from its start. With {@code edges}, a word
     * running past the reading's end is heard as a real model may hear it there: clipped, or as another word (its id
     * with a {@code p}, the same in every reading that cuts it off), chosen by the seed for each word.
     */
    static final class ScriptDecoder implements Listening.Decoder {
        final List<Word> words;
        final List<Read> reads = new CopyOnWriteArrayList<>();
        final boolean edges;
        final long seed;
        volatile Listening stream;

        ScriptDecoder(List<Word> words, boolean edges, long seed) {
            this.words = words;
            this.edges = edges;
            this.seed = seed;
        }

        @Override public WindowDecoder.Decoded decode(float[] pcm, String prompt, String language) {
            long from = stream.windowStart(), to = from + pcm.length;
            reads.add(new Read(from, to, stream.bufferedSamples()));
            List<Transcription.Word> out = new ArrayList<>();
            for (Word w : words)
                if (w.end() > from && w.start() < to)
                    out.add(new Transcription.Word((edges && w.end() > to && new Random(seed * 7919 + w.id()).nextBoolean()
                            ? "p" : "w") + w.id(), (Math.max(w.start(), from) - from) / (double) RATE,
                            (Math.min(w.end(), to) - from) / (double) RATE, 0.9));
            return new WindowDecoder.Decoded(out, "en");
        }

        @Override public void stop() {}
    }

    /** What a script made the stream do. */
    record Run(Script script, List<ListenEvent> events, List<Read> reads, List<Integer> finished, long keptAfter) {}

    /**
     * With {@code edges}, words cut off at a reading's end are heard as {@link ScriptDecoder} says, and the audio is fed
     * in real time, the worker catching up between pieces, so that Partials are read, and agreed on, as speech goes on.
     */
    static Run run(Script script, boolean edges) throws Exception {
        var decoder = new ScriptDecoder(script.words(), edges, script.seed());
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        var options = ListenOptions.of(script.rate()).withEndpointingMs(script.endpointingMs()).withInterim(script.interim());
        var fake = new ListeningTest.FakeVad();
        AtomicLong heard = new AtomicLong();   // the frames the detector has heard
        SpeechProbabilities vad = new SpeechProbabilities() {
            @Override public int frameSamples() { return fake.frameSamples(); }
            @Override public float[] probs(float[] frames) {
                float[] p = fake.probs(frames);
                heard.addAndGet(p.length);
                return p;
            }
            @Override public void close() { fake.close(); }
        };
        var s = new Listening("fornax-listen-property-" + script.seed(), decoder, vad, options,
                events::add, () -> {}, Listening.WINDOW_SECONDS, 600);
        decoder.stream = s;
        s.start();
        try {
            int per = script.rate() / RATE;
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            List<Integer> finished = new CopyOnWriteArrayList<>();
            long keptAfter = 0;
            int at = 0;
            for (long f : script.finishes()) {
                int to = (int) Math.min(script.audio().length, f * per);
                for (; at < to; at += script.chunk()) {
                    int end = Math.min(to, at + script.chunk());
                    s.feed(Arrays.copyOfRange(script.audio(), at, end));
                    // in real time, as a live source feeds it: the worker catches up between pieces, so reads Partials
                    if (edges) ListeningTest.await(() -> (heard.get() + 2) * FS >= end / per || !events.isEmpty()
                            && events.getLast() instanceof ListenEvent.Failed, "the detector to catch up");
                }
                at = to;
                int n = futures.size();
                futures.add(s.finish().whenComplete((v, x) -> finished.add(n)));
            }
            futures.getLast().get(60, TimeUnit.SECONDS);
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
            keptAfter = s.bufferedSamples();
            return new Run(script, List.copyOf(events), List.copyOf(decoder.reads), List.copyOf(finished), keptAfter);
        } finally {
            s.close();
        }
    }

    // ---- the invariants ----

    /** What is wrong with a run: empty when nothing is. */
    static List<String> check(Run run) {
        List<String> wrong = new ArrayList<>();
        Script script = run.script();
        // the speech as the detector heard it: [start, end), the last perhaps still going on
        List<long[]> speech = new ArrayList<>();
        for (ListenEvent e : run.events()) {
            if (e instanceof ListenEvent.SpeechStarted st) speech.add(new long[] {Math.round(st.at() * RATE), Long.MAX_VALUE});
            if (e instanceof ListenEvent.SpeechEnded en) speech.getLast()[1] = Math.round(en.at() * RATE);
            if (e instanceof ListenEvent.Failed f) wrong.add("failed: " + f.error());
        }
        for (long[] sp : speech)   // from its first word's start, which the detector places to the frame after
            for (Word w : script.words()) if (w.end() > sp[0] && w.start() < sp[1]) sp[0] = Math.min(sp[0], w.start());
        // (a) no reading of silence
        for (Read r : run.reads()) {
            long overlap = 0;
            for (long[] sp : speech) overlap += Math.max(0, Math.min(r.to(), sp[1]) - Math.max(r.from(), sp[0]));
            if (overlap < FS) wrong.add("(a) a reading with no speech in it: " + span(r));
            long[] first = null, last = null;
            for (long[] sp : speech) if (sp[1] > r.from()) { first = sp; break; }
            for (long[] sp : speech) if (sp[0] < r.to()) last = sp;
            if (first != null && first[0] - r.from() > Listening.LEAD_IN)
                wrong.add("(a) a reading from " + (first[0] - r.from()) * 1000 / RATE + " ms before speech: " + span(r));
            for (Word w : script.words())   // and by the words: no more than the lead-in, to the detector's frame
                if (w.end() > r.from()) {
                    if (w.start() - r.from() > Listening.LEAD_IN + FS)
                        wrong.add("(a) a reading from " + (w.start() - r.from()) * 1000 / RATE + " ms before its first word: " + span(r));
                    break;
                }
            if (last != null && last[1] != Long.MAX_VALUE && r.to() - last[1] > Listening.TAIL)
                wrong.add("(a) a reading to " + (r.to() - last[1]) * 1000 / RATE + " ms after speech: " + span(r));
            // (f) the audio kept
            if (r.buffered() > 31L * RATE) wrong.add("(f) " + r.buffered() + " samples kept");
        }
        if (run.keptAfter() > 31L * RATE) wrong.add("(f) " + run.keptAfter() + " samples kept at the end");
        // (b), (c), (d) the Finals
        List<ListenEvent.Final> finals = run.events().stream().filter(e -> e instanceof ListenEvent.Final)
                .map(e -> (ListenEvent.Final) e).toList();
        boolean settledInTurn = false, lastEmpty = false;
        double lastEnd = 0, lastWordEnd = 0;
        Map<Integer, Integer> said = new HashMap<>();
        for (int i = 0; i < finals.size(); i++) {
            var f = finals.get(i);
            boolean empty = f.transcription().text().isEmpty();
            if (empty && !f.endOfSpeech()) wrong.add("(b) Final " + i + " has no words and ends no turn: " + f);
            else if (empty && !settledInTurn) wrong.add("(b) Final " + i + " ends a turn with no words settled in it: " + f);
            if (empty && lastEmpty) wrong.add("(b) Finals " + (i - 1) + " and " + i + " both have no words");
            lastEmpty = empty;
            if (!empty && !f.endOfSpeech()) settledInTurn = true;
            if (f.endOfSpeech()) settledInTurn = false;
            if (f.start() < lastEnd - 1e-9) wrong.add("(d) Final " + i + " starts at " + f.start() + ", before " + lastEnd);
            lastEnd = f.end();
            for (var w : f.transcription().words()) {
                if (w.start() < lastWordEnd - 1e-9) wrong.add("(d) " + w + " before " + lastWordEnd);
                if (w.start() < f.start() - 1e-9 || w.end() > f.end() + 1e-9) wrong.add("(d) " + w + " outside its Final " + f);
                lastWordEnd = w.end();
                if (w.text().startsWith("p")) wrong.add("(c) " + w + ", cut off at a reading's end, in Final " + i);
                said.merge(Integer.parseInt(w.text().substring(1)), 1, Integer::sum);
            }
        }
        for (Word w : script.words()) {
            boolean inSpeech = speech.stream().anyMatch(sp -> w.end() > sp[0] && w.start() < sp[1]);
            int n = said.getOrDefault(w.id(), 0);
            if (n > 1) wrong.add("(c) " + w + " in " + n + " Finals");
            else if (n == 0 && inSpeech) wrong.add("(c) " + w + " in no Final");
        }
        // (e) every finish() done, in order
        List<Integer> inOrder = new ArrayList<>();
        for (int i = 0; i < script.finishes().size(); i++) inOrder.add(i);
        if (!run.finished().equals(inOrder)) wrong.add("(e) finishes done in the order " + run.finished());
        return wrong;
    }

    static String span(Read r) { return String.format("[%.3f, %.3f)", r.from() / (double) RATE, r.to() / (double) RATE); }

    static void assertHolds(Script script) throws Exception { assertHolds(script, false); }

    static void assertHolds(Script script, boolean edges) throws Exception {
        List<String> wrong = check(run(script, edges));
        assertEquals(List.of(), wrong, script.toString());
    }

    // ---- the tests ----

    /** Every invariant, over many random scripts. */
    @Test
    void randomScriptsKeepEveryInvariant() throws Exception { assertRandomScriptsHold(false); }

    static void assertRandomScriptsHold(boolean edges) throws Exception {
        List<String> failed = new ArrayList<>();
        for (long seed = FIRST; seed < FIRST + SCRIPTS; seed++) {
            Script script = random(seed);
            List<String> wrong = check(run(script, edges));
            if (!wrong.isEmpty()) failed.add(script + "\n    " + String.join("\n    ", wrong.subList(0, Math.min(5, wrong.size()))));
        }
        assertEquals(0, failed.size(), failed.size() + " of " + SCRIPTS + " scripts broke an invariant:\n"
                + String.join("\n", failed.subList(0, Math.min(8, failed.size()))));
    }

    /**
     * (c) with a word running past a reading's end heard as a model may hear it there, clipped or as another word, the
     * same in two readings in a row: no word is settled cut off, so none is split or said twice across Finals.
     */
    @Test
    void wordsCutOffAtAReadingsEndAreNeverSplitAcrossFinals() throws Exception { assertRandomScriptsHold(true); }

    // ---- what the random scripts found, each made small ----

    /**
     * (Seed 22, with words cut off at a reading's end.) Words of 600 ms, read in real time every 400 ms, so each runs
     * past the end of two readings in a row, heard the same, cut off, in both: none is committed so, and the window cut
     * at 30 s neither settles a word cut off nor cuts inside one.
     */
    @Test
    void aWordCutOffAlikeInTwoReadingsIsntSettledCutOff() throws Exception {
        var b = new Builder();
        while (b.length < 31 * RATE) b.word(ms(600)).silence(ms(100));
        assertHolds(b.silence(RATE).finish().build(22, RATE, null, true, 320), true);
    }

    /**
     * (Seed 30.) A finish() just after the last word, before the detector calls the speech over, and speech again a
     * second later: the next reading starts at that speech's lead-in, not at the finish() with the silence after it.
     */
    @Test
    void speechAfterAFinishInItsPauseIsReadFromItsLeadIn() throws Exception {
        assertHolds(new Builder().speech(1.2).finish().silence(RATE).speech(1.2).silence(RATE).finish()
                .build(30, RATE, 5000, false, 320));
    }

    /** (Seed 28.) finish() three times in one pause between words: no empty Final, and the pause isn't read. */
    @Test
    void finishesInAPauseBetweenWordsGiveNoEmptyFinal() throws Exception {
        assertHolds(new Builder().word(ms(300)).silence(ms(10)).finish().silence(ms(40)).finish().silence(ms(40)).finish()
                .speech(1.2).silence(RATE).finish().build(28, RATE, 300, true, 320));
    }

    /**
     * (Seed 3.) With no endpointing, a finish() just after the last word, then a window's worth of silence: the window
     * full after it reads none of the silence, and gives no empty Final.
     */
    @Test
    void aWindowFullAfterAFinishReadsNoSilence() throws Exception {
        assertHolds(new Builder().word(ms(300)).silence(ms(100)).finish().silence(31 * RATE).speech(1.2).silence(RATE / 2)
                .finish().build(3, RATE, null, false, 320));
    }

    /**
     * (Seed 214.) A pause just past the endpointing time (150 ms), the next word starting a few samples into the frame
     * before the detector hears it: the endpoint's reading stops short of that word, which the next turn has, once.
     */
    @Test
    void theTailBeforeAnEndpointStopsShortOfTheNextWord() throws Exception {
        assertHolds(new Builder().silence(44_080).word(4800).silence(51_168 - 48_880).word(4800).silence(RATE / 2).finish()
                .build(214, RATE, 150, false, 13_991));
    }

    /**
     * (Seed 223.) With no endpointing, a short word, 29 s of silence, then speech as the window fills: the cut doesn't
     * fall in a word (none ends clear of the window's end a second in), but at the new speech's lead-in.
     */
    @Test
    void aWindowFullOfSilenceIsCutBeforeTheNextSpeech() throws Exception {
        assertHolds(new Builder().word(ms(150)).silence(29 * RATE).speech(2.4).silence(ms(300)).finish()
                .build(223, RATE, null, true, 320));
    }

    /**
     * (Seed 1695.) Speech, a pause of 2.3 s inside the endpointing time, and speech again as the window fills: the next
     * window starts at the new speech's lead-in, not at the end of the last word before the pause.
     */
    @Test
    void aCutAfterAPauseStartsTheNextWindowAtItsLeadIn() throws Exception {
        assertHolds(new Builder().speech(27.2).silence(ms(2300)).speech(3.2).silence(RATE / 2).finish()
                .build(1695, RATE, 10_000, false, 320));
    }

    /**
     * (Seed 1273.) A finish() in the 60 ms after a word starts, before the detector has heard enough of it to call it
     * speech: that word isn't settled as silence, but heard with the speech it starts.
     */
    @Test
    void aFinishAsSpeechStartsDoesntLoseItsFirstWord() throws Exception {
        assertHolds(new Builder().silence(RATE / 2).word(RATE).silence(51_757 - 3 * RATE / 2).word(52_326 - 51_757)
                .silence(52_688 - 52_326).finish().silence(ms(80)).speech(1.2).silence(RATE).finish()
                .build(1273, RATE, 5000, false, 3666));
    }
}
