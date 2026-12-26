package org.fornax4j.whisper;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.Audio;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Transcription;
import org.fornax4j.tts.TtsModel;
import org.fornax4j.whisper.Transcript.Segment;
import org.fornax4j.whisper.Transcript.Word;
import org.fornax4j.whisper.internal.Transcripts;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Speaks two sentences with Kokoro, a known gap apart, and transcribes them with whisper (base.en if it's downloaded,
 * else large-v3-turbo). Runs when both models are in the Hugging Face cache and the native libraries are built;
 * skipped otherwise. Two engines, one JVM.
 */
@Models({"whisper-base.en", "kokoro"})
class WhisperModelIT {
    static final String FIRST = "Fornax runs open generative models inside your Java application.";
    static final String SECOND = "Speech becomes text, with a time for every word.";
    static final double GAP = 1.0;

    static WhisperModel stt;
    static Audio audio;
    static double secondOnset;

    @BeforeAll
    static void setUp() {
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro not downloaded: " + TtsModel.Weights.KOKORO.downloadCommand());
        var w = WhisperModel.Weights.BASE_EN.downloaded() ? WhisperModel.Weights.BASE_EN : WhisperModel.Weights.LARGE_V3_TURBO;
        assumeTrue(w.downloaded(), "whisper not downloaded: " + w.downloadCommand());
        float[] a, b;
        int rate;
        try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
            rate = tts.sampleRate();
            a = tts.speak(FIRST, "bm_george").left();
            b = tts.speak(SECOND, "af_heart").left();
        }
        float[] all = new float[a.length + (int) (GAP * rate) + b.length];
        System.arraycopy(a, 0, all, 0, a.length);
        int off = a.length + (int) (GAP * rate);
        System.arraycopy(b, 0, all, off, b.length);
        audio = Audio.ofMono(all, rate);                       // 24 kHz: transcribe resamples it
        secondOnset = (off + onset(b)) / (double) rate;
        stt = new WhisperModel(w);
    }

    /** An alias loads the same file, with the alignment its {@link WhisperModel.Weights} entry has. */
    @Test
    void loadsByAlias() {
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "whisper base.en not downloaded");
        try (var byAlias = new WhisperModel("whisper-base.en")) {
            Transcript t = byAlias.transcribe(audio);
            assertTrue(t.text().toLowerCase(java.util.Locale.ROOT).contains("speech becomes text"), t.text());
            assertFalse(t.words().isEmpty());
        }
        var e = assertThrows(IllegalArgumentException.class, () -> new WhisperModel("kokoro"));
        assertEquals("kokoro is a speech model (llama.cpp); WhisperModel loads speech-to-text models", e.getMessage());
    }

    /**
     * fornax-api's in-process Transcriber gives the words WhisperModel gives, without the space before each and with
     * their times (#579): the same model, through {@code Fornax.open()}'s provider.
     */
    @Test
    void fornaxApiGivesWhispersWordsWithTheirTimes() {
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "whisper base.en not downloaded");
        var own = Transcripts.words(stt.transcribe(audio));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var t = fornax.transcriber("whisper-base.en").transcribe(audio.mono(), audio.sampleRate());
            assertFalse(t.words().isEmpty(), t.text());
            assertTrue(t.timing().loaded().isPositive(), "its first call loads the model: " + t.timing());
            assertEquals(own.stream().map(Transcription.Word::text).toList(),
                    t.words().stream().map(Transcription.Word::text).toList());
            for (int i = 0; i < own.size(); i++) {
                assertEquals(own.get(i).start(), t.words().get(i).start(), 0.02, own.get(i).text());
                assertEquals(own.get(i).end(), t.words().get(i).end(), 0.02, own.get(i).text());
            }
        }
    }

    /**
     * Async, a transcription tells its progress in seconds of the audio, rising, the last the whole of it, with a time
     * left once it has heard some; its words are the sync call's.
     */
    @Test
    void fornaxApiTellsATranscriptionsProgressInSeconds() throws Exception {
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "whisper base.en not downloaded");
        double seconds = (double) audio.mono().length / audio.sampleRate();
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var t = fornax.transcriber("whisper-base.en");
            var heard = new java.util.concurrent.CopyOnWriteArrayList<org.fornax4j.api.Progress>();
            var async = t.transcribeAsync(audio.mono(), audio.sampleRate(), null, heard::add).get(5, java.util.concurrent.TimeUnit.MINUTES);
            assertEquals(t.transcribe(audio.mono(), audio.sampleRate()).text(), async.text());
            assertFalse(heard.isEmpty());
            for (int i = 1; i < heard.size(); i++)
                assertTrue(heard.get(i).progress() >= heard.get(i - 1).progress(), heard.toString());
            assertTrue(heard.stream().allMatch(p -> Math.abs(p.total() - seconds) < 1e-9), heard.toString());
            assertEquals(seconds, heard.getLast().progress(), 1e-9, "the whole of it, at the end: " + heard);
            assertTrue(heard.stream().anyMatch(p -> p.progress() > 0 && p.remaining() != null), heard.toString());
        }
    }

    /** The first sample of a 10 ms window louder than -40 dBFS. */
    static int onset(float[] x) {
        for (int i = 0; i + 240 <= x.length; i += 240) {
            double s = 0;
            for (int j = i; j < i + 240; j++) s += x[j] * x[j];
            if (Math.sqrt(s / 240) > 0.01) return i;
        }
        return 0;
    }

    @AfterAll
    static void tearDown() { if (stt != null) stt.close(); }

    static String norm(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", ""); }

    @Test
    @Tag("basic")
    void transcribesWithPlausibleWordTimes() {
        Transcript t = stt.transcribe(audio, WhisperModel.Options.DEFAULT.withLanguage("en"));
        System.out.println(t.text());
        System.out.print(t.wordsTsv());
        assertEquals("en", t.language());
        String text = norm(t.text());
        assertTrue(text.contains("generative models"), t.text());
        assertTrue(text.contains("java application"), t.text());
        assertTrue(text.contains("every word"), t.text());

        List<Word> words = t.words();
        assertTrue(words.size() >= 15 && words.size() <= 22, "words: " + words.size());
        for (int i = 0; i < words.size(); i++) {
            Word w = words.get(i);
            assertTrue(w.end() >= w.start(), w.toString());
            assertTrue(w.end() - w.start() < 2.0, w.toString());
            assertTrue(w.start() >= 0 && w.end() <= audio.seconds() + 0.05, w.toString());
            assertTrue(w.probability() > 0 && w.probability() <= 1, w.toString());
            if (i > 0) assertTrue(w.start() >= words.get(i - 1).end(), words.get(i - 1) + " then " + w);
        }
        // 18 words in about 9 s of audio, a narrator's pace
        double rate = words.size() / (words.getLast().end() - words.getFirst().start() - GAP);
        assertTrue(rate > 1.5 && rate < 4.5, "words/s " + rate);

        // the second sentence starts on its onset, after the gap
        Word speechWord = words.stream().filter(w -> norm(w.text()).equals("speech")).findFirst().orElseThrow();
        assertEquals(secondOnset, speechWord.start(), 0.15, "onset of \"Speech\"");
        Word before = words.get(words.indexOf(speechWord) - 1);
        assertTrue(before.end() < secondOnset - GAP * 0.7, "the word before the gap runs into it: " + before);
    }

    @Test
    void streamsSegmentsAndProgress() {
        List<Segment> streamed = new ArrayList<>();
        List<Integer> progress = new ArrayList<>();
        Transcript t = stt.transcribe(audio, WhisperModel.Options.DEFAULT.withBeamSize(1), new WhisperModel.Listener() {
            @Override public void progress(int percent) { progress.add(percent); }
            @Override public void segment(Segment s) { streamed.add(s); }
        });
        assertEquals(t.segments().size(), streamed.size());
        for (int i = 0; i < streamed.size(); i++) assertEquals(t.segments().get(i).text(), streamed.get(i).text());
        assertEquals(100, progress.getLast());
    }

    @Test
    void cancelsFromTheListener() {
        assertThrows(CancellationException.class, () -> stt.transcribe(audio, WhisperModel.Options.DEFAULT,
                new WhisperModel.Listener() {
                    @Override public void progress(int percent) { stt.cancel(); }
                }));
        // and the model still works afterwards
        assertFalse(stt.transcribe(audio, WhisperModel.Options.DEFAULT.withBeamSize(1)).text().isBlank());
    }

    /** whisper.cpp keeps the last spectrogram and skips input under 100 ms, which would hear the last call again. */
    @Test
    void emptyAndVeryShortAudioDoNotRepeatTheLastCall() {
        var greedy = WhisperModel.Options.DEFAULT.withBeamSize(1);
        assertTrue(norm(stt.transcribe(audio, greedy).text()).contains("generative"));
        for (float[] pcm : new float[][] {new float[0], new float[800]}) {
            Transcript t = stt.transcribe(pcm, greedy, null);
            assertFalse(norm(t.text()).contains("generative"), t.text());
            assertEquals("en", t.language());
        }
    }

    @Test
    void anUnknownLanguageIsRefused() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> stt.transcribe(new float[0], WhisperModel.Options.DEFAULT.withLanguage("klingon"), null));
        assertTrue(e.getMessage().contains("klingon"), e.getMessage());
    }

    @Test
    void anExceptionInTheListenerStopsTheCall() {
        var e = assertThrows(RuntimeException.class, () -> stt.transcribe(audio, WhisperModel.Options.DEFAULT,
                new WhisperModel.Listener() {
                    @Override public void segment(Segment s) { throw new IllegalStateException("boom"); }
                }));
        assertEquals("boom", e.getCause().getMessage());
    }

    /** whisper.cpp kept the first VAD model it was given, so a later call naming another, or none that exists, used that. */
    @Test
    @Models("silero-vad")
    void eachCallUsesTheVadModelItNames() throws Exception {
        assumeTrue(WhisperModel.VadWeights.SILERO_V6_2_0.downloaded(), "VAD not downloaded");
        String real = WhisperModel.VadWeights.SILERO_V6_2_0.path();
        var vad = WhisperModel.Vad.of(real);
        stt.transcribe(audio, WhisperModel.Options.DEFAULT.withVad(vad));
        assertThrows(IllegalStateException.class, () -> stt.transcribe(audio,
                WhisperModel.Options.DEFAULT.withVad(WhisperModel.Vad.of(real + ".missing"))));
        assertFalse(stt.transcribe(audio, WhisperModel.Options.DEFAULT.withVad(vad)).text().isBlank());
    }

    /** A step too small to reach 1 looped for ever, filling memory. */
    @Test
    void aTemperatureStepThatNeverArrivesIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> stt.transcribe(audio, WhisperModel.Options.DEFAULT.withTemperatureIncrement(1e-9f)));
    }

    /** A model file cut short after its header loaded as an empty model, which aborted the process on its first use. */
    @Test
    void aModelFileCutShortIsRefused(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var whole = java.nio.file.Path.of((WhisperModel.Weights.BASE_EN.downloaded() ? WhisperModel.Weights.BASE_EN : WhisperModel.Weights.LARGE_V3_TURBO).path());
        try (var in = java.nio.file.Files.newInputStream(whole)) {
            byte[] start = in.readNBytes(1 << 20);
            for (int n : new int[]{4, 48, 1024, 1 << 20}) {
                var cut = java.nio.file.Files.write(dir.resolve("cut.bin"), java.util.Arrays.copyOf(start, n));
                assertThrows(IllegalStateException.class, () -> { try (var m = new WhisperModel(cut.toString())) { m.transcribe(audio); } }, n + " bytes");
            }
        }
    }
}
