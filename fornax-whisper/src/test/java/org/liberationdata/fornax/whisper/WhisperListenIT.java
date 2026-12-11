package org.liberationdata.fornax.whisper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.ListenEvent;
import org.liberationdata.fornax.api.ListenOptions;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.TranscriptionStream;
import org.liberationdata.fornax.tts.TtsModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Whisper live (#679), in-process through {@code Fornax.open()}: Kokoro's speech, then 1.5 s of silence, fed in 20 ms
 * pieces as fast as a microphone gives them. Runs when whisper-base.en, silero-vad and Kokoro are in the Hugging Face
 * cache and the native libraries are built; skipped otherwise. It runs the model on the GPU.
 *
 * <p>It logs how long after its audio was fed the first Partial came, and the Final after the endpoint; it holds them
 * to the targets (about 300 ms each) only with {@code -Dfornax.gpu=true} (or {@code -Pfornax.gpu=true}), on a machine
 * whose GPU is free: on a CPU, or a GPU shared with other work, they are only logged.
 */
class WhisperListenIT {
    static final String MODEL = "whisper-base.en";
    /** What the speech says, as {@link #words} reads it: the contract suite's sentence. */
    static final String SPOKEN = "speech becomes text with a time for every word";
    static final double SILENCE = 1.5, PIECE = 0.02;
    /** The latency targets, in seconds: held to only on a free GPU ({@code fornax.gpu}). */
    static final double FIRST_PARTIAL_TARGET = 0.3, FINAL_TARGET = 0.3;

    static Fornax fornax;
    static Audio speech;

    @BeforeAll
    static void setUp() {
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro not downloaded: " + TtsModel.Weights.KOKORO.downloadCommand());
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "whisper base.en not downloaded: " + WhisperModel.Weights.BASE_EN.downloadCommand());
        assumeTrue(WhisperModel.VadWeights.SILERO_V6_2_0.downloaded(),
                "silero-vad not downloaded: " + WhisperModel.VadWeights.SILERO_V6_2_0.downloadCommand());
        try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {   // as the contract suite's Sides.speech() makes it
            speech = tts.speak("Speech becomes text, with a time for every word.", "af_heart");
        }
        fornax = Fornax.open(FornaxConfig.local());
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    static String words(String text) { return text.toLowerCase(Locale.ROOT).replaceAll("[.,!?]", ""); }

    /** The speech, then {@link #SILENCE} seconds of silence, at its own rate (24 kHz): the stream resamples it. */
    static float[] speechThenSilence() {
        float[] s = speech.left();
        return Arrays.copyOf(s, s.length + (int) (SILENCE * speech.sampleRate()));
    }

    /** One event, and when it came (System.nanoTime). */
    record Heard(ListenEvent event, long at) {}

    /**
     * Feeds {@code audio} in 20 ms pieces, each no sooner than its time since {@code start} (real time); returns when
     * the last is fed.
     */
    static void feedLive(TranscriptionStream s, float[] audio, int rate, long start) throws InterruptedException {
        int piece = (int) (PIECE * rate);
        for (int at = 0; at < audio.length; at += piece) {
            long due = start + (long) (at * 1e9 / rate);
            long wait = due - System.nanoTime();
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
            s.feed(Arrays.copyOfRange(audio, at, Math.min(at + piece, audio.length)));
        }
    }

    /**
     * Partials while the speech goes on, then a Final that ends the turn once the silence reaches the endpointing time,
     * with every word said, each timed and with its probability; the speech's start and end heard on the way. Logs the
     * first Partial's and the Final's latency: how long after the audio they cover was fed they came.
     */
    @Test
    void partialsThenAFinalAtTheEndOfSpeech() throws Exception {
        Transcriber t = fornax.transcriber(MODEL);
        List<Heard> heard = new CopyOnWriteArrayList<>();
        float[] audio = speechThenSilence();
        int rate = speech.sampleRate();
        long start;
        try (TranscriptionStream s = t.listen(ListenOptions.of(rate).withLanguage("en"), e -> heard.add(new Heard(e, System.nanoTime())))) {
            start = System.nanoTime();
            feedLive(s, audio, rate, start);
            s.finish().get(30, TimeUnit.SECONDS);   // whatever is left; the turn's Final came before it
        }
        List<ListenEvent> events = heard.stream().map(Heard::event).toList();
        assertFalse(events.stream().anyMatch(e -> e instanceof ListenEvent.Failed), events.toString());
        int firstPartial = indexOf(events, ListenEvent.Partial.class), fin = indexOf(events, ListenEvent.Final.class);
        assertTrue(firstPartial >= 0 && fin > firstPartial, "Partials before the Final: " + events);
        assertTrue(indexOf(events, ListenEvent.SpeechStarted.class) < firstPartial, events.toString());
        var f = (ListenEvent.Final) events.get(fin);
        assertTrue(f.endOfSpeech(), "the silence ends the turn: " + f);
        assertTrue(words(f.transcription().text()).contains(SPOKEN), f.transcription().text());
        assertEquals("en", f.transcription().language());
        List<Transcription.Word> ws = f.transcription().words();
        assertFalse(ws.isEmpty());
        for (Transcription.Word w : ws) {
            assertNotNull(w.probability(), w.toString());
            assertTrue(w.probability() > 0 && w.probability() <= 1, w.toString());
            assertTrue(w.start() >= f.start() - 1e-9 && w.end() <= f.end() + 1e-9, "within the Final: " + w + " " + f);
        }
        double spoken = speech.seconds();
        assertTrue(f.end() < spoken + SILENCE, "the Final reads no further than the speech's tail: " + f);

        // the last end of speech before the Final: the one that ends the turn, not a pause within it (at the comma)
        var ended = (ListenEvent.SpeechEnded) events.subList(0, fin).reversed().stream()
                .filter(e -> e instanceof ListenEvent.SpeechEnded).findFirst().orElseThrow();
        var partial = (ListenEvent.Partial) events.get(firstPartial);
        double partialLatency = seconds(heard.get(firstPartial).at() - start) - partial.end();
        double endpoint = ended.at() + ListenOptions.DEFAULT_ENDPOINTING_MS / 1000.0;
        double finalLatency = seconds(heard.get(fin).at() - start) - endpoint;
        System.out.printf(Locale.ROOT, "[listen] %s: first Partial %.0f ms after its audio (\"%s\"), Final %.0f ms after the"
                + " endpoint; %d Partials%n", MODEL, partialLatency * 1000, partial.text(), finalLatency * 1000,
                events.stream().filter(e -> e instanceof ListenEvent.Partial).count());
        if (Boolean.getBoolean("fornax.gpu")) {
            assertTrue(partialLatency <= FIRST_PARTIAL_TARGET, "first Partial " + partialLatency + " s after its audio");
            assertTrue(finalLatency <= FINAL_TARGET, "Final " + finalLatency + " s after the endpoint");
        }
    }

    /**
     * Without endpointing, the silence ends no turn: finish() settles what was fed, as a Final that doesn't end the turn,
     * and completes once it is given.
     */
    @Test
    void finishSettlesTheSpeechWithoutEndpointing() throws Exception {
        Transcriber t = fornax.transcriber(MODEL);
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        float[] audio = speechThenSilence();
        int rate = speech.sampleRate();
        try (TranscriptionStream s = t.listen(ListenOptions.of(rate).withEndpointingMs(null).withInterim(false), events::add)) {
            feedLive(s, audio, rate, System.nanoTime());
            assertTrue(events.stream().noneMatch(e -> e instanceof ListenEvent.Final), "no Final before finish(): " + events);
            s.finish().get(30, TimeUnit.SECONDS);
            List<ListenEvent.Final> finals = new ArrayList<>();
            for (ListenEvent e : events) if (e instanceof ListenEvent.Final f) finals.add(f);
            assertEquals(1, finals.size(), events.toString());
            assertFalse(finals.getFirst().endOfSpeech());
            assertTrue(words(finals.getFirst().transcription().text()).contains(SPOKEN), finals.getFirst().toString());
            assertTrue(events.stream().noneMatch(e -> e instanceof ListenEvent.Partial), "interim off: " + events);
        }
    }

    private static int indexOf(List<ListenEvent> events, Class<? extends ListenEvent> type) {
        for (int i = 0; i < events.size(); i++) if (type.isInstance(events.get(i))) return i;
        return -1;
    }

    private static double seconds(long nanos) { return nanos / 1e9; }
}
