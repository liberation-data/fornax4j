package org.fornax4j.speech;

import org.fornax4j.Audio;
import org.fornax4j.Models;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.SpeedMethod;
import org.fornax4j.api.Transcriber;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.tts.SpeechGeneration;
import org.fornax4j.tts.TtsModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A speed every catalogue speech model honours, to the issue's bar (#993): a fixed passage spoken at 0.8, 1.15 and 1.3
 * (and 1, to compare with) is word-perfect when Whisper large-v3-turbo transcribes it back (the text's words, or the
 * very words the model said at its own pace), and its voiced length is the
 * one at 1 divided by the speed, within 5%. A model that paces itself (Kokoro) keeps its pitch (the voiced frames'
 * mean F0 within 3% of 1's); a stretched one adds no clicks (no step between samples much past the largest of its speech at 1). Each
 * model's renders share a seed, so a model whose speech varies from run to run is compared with itself.
 */
@Models("whisper-large-v3-turbo")
class SpeechSpeedIT {
    /**
     * Two clauses, about six seconds: long enough for a steady pitch figure. On one short sentence Kokoro's intonation
     * moves a few percent with its pace (about -4% at 1.15 for af_heart), as it predicts its contour over the new
     * durations; on a passage like this one it stays within 2% (#993's probe: 3 voices, 3 passages).
     */
    static final String SENTENCE = "The quarterly figures came in this morning, and they were better than anyone on the team had expected.";
    static final float[] SPEEDS = {0.8f, 1.15f, 1.3f};
    static final TtsModel.Options SEEDED = TtsModel.Options.DEFAULT.withSeed(7);
    static Fornax fornax;
    static Transcriber whisper;

    @BeforeAll
    static void open() {
        assumeTrue(available("whisper-large-v3-turbo"), "not downloaded: fornax pull whisper-large-v3-turbo");
        fornax = Fornax.open(FornaxConfig.local());
        whisper = fornax.transcriber("whisper-large-v3-turbo");
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    static boolean available(String model) { return FornaxHub.standard().status(ModelCatalog.require(model)).available(); }

    @ParameterizedTest
    @ValueSource(strings = {"kokoro", "zonos3-mini", "voxcpm2", "lfm3-audio"})
    @Models({"kokoro", "zonos3-mini", "voxcpm2", "lfm3-audio"})
    void theSpeedIsTheRateAskedForAndTheWordsStay(String model) {
        assumeTrue(available(model), "not downloaded: fornax pull " + model);
        try (var tts = new TtsModel(model)) {   // the alias: its GGUF and its mmproj, downloaded already (above)
            String voice = tts.voices().isEmpty() ? null : tts.voices().getFirst();
            var own = SpeechGeneration.speak(tts, SENTENCE, voice, 1, SEEDED);
            assertEquals(SpeedMethod.OWN, own.method());
            float[] base = mono(own.audio());
            int rate = own.audio().sampleRate();
            List<String> own1 = heard(base, rate);
            // the model's own speech, at its own pace: nearly the text (a model may swallow a word of it, as VoxCPM2 did
            // its first "the" on one seed), so that a speed is checked against speech worth checking
            assertTrue(common(words(SENTENCE), own1) >= 0.9 * words(SENTENCE).size(), model + " at 1: heard " + own1);
            if (!own1.equals(words(SENTENCE))) System.out.println(model + " at 1, its own pace, heard: " + String.join(" ", own1));
            SpeedMethod expected = tts.pacesNatively() ? SpeedMethod.NATIVE : SpeedMethod.STRETCH;
            // the pitch is checked only where the model paces itself; a stretched one keeps its pitch by construction, and
            // a designed voice may give the detector next to no voiced frames (VoxCPM2 at seed 7: 0-4 of ~175 on HIP)
            boolean pitchChecked = expected == SpeedMethod.NATIVE;
            double baseVoiced = voiced(base, rate), baseF0 = pitchChecked ? meanF0(base, rate) : Double.NaN;
            assertEquals(model.equals("kokoro"), tts.pacesNatively(), "only Kokoro paces itself");
            List<String> lines = new ArrayList<>();
            for (float speed : SPEEDS) {
                var spoken = SpeechGeneration.speak(tts, SENTENCE, voice, speed, SEEDED);
                String at = model + " at " + speed;
                assertEquals(expected, spoken.method(), at);
                float[] s = mono(spoken.audio());
                // word-perfect: the text's words, or (where the model swallowed one at its own pace) the same ones
                List<String> got = heard(s, rate);
                assertTrue(got.equals(words(SENTENCE)) || got.equals(own1), at + ": heard " + got + ", at 1 " + own1);
                double ratio = baseVoiced / voiced(s, rate) / speed;
                double f0 = pitchChecked ? meanF0(s, rate) : Double.NaN;
                lines.add(pitchChecked
                        ? String.format(Locale.ROOT, "%s: rate %.3f of asked, F0 %.1f Hz (at 1: %.1f)", at, ratio, f0, baseF0)
                        : String.format(Locale.ROOT, "%s: rate %.3f of asked", at, ratio));
                assertEquals(1, ratio, 0.05, at + ": the voiced length isn't the speed's");
                if (pitchChecked) assertEquals(baseF0, f0, baseF0 * 0.03, at + ": the pitch moved");
                else assertTrue(largestStep(s) <= largestStep(base) * 1.25, at + ": a click, step " + largestStep(s)
                        + " against " + largestStep(base) + " at 1");
            }
            lines.forEach(System.out::println);
        }
    }

    static float[] mono(Audio a) { return a.left(); }

    /** The words Whisper hears, case and punctuation aside. */
    static List<String> heard(float[] samples, int rate) { return words(whisper.transcribe(samples, rate, "en").text()); }

    /** How many words two lists share in order (their longest common subsequence). */
    static int common(List<String> a, List<String> b) {
        int[][] l = new int[a.size() + 1][b.size() + 1];
        for (int i = 1; i <= a.size(); i++)
            for (int j = 1; j <= b.size(); j++)
                l[i][j] = a.get(i - 1).equals(b.get(j - 1)) ? l[i - 1][j - 1] + 1 : Math.max(l[i - 1][j], l[i][j - 1]);
        return l[a.size()][b.size()];
    }

    static List<String> words(String s) {
        return Arrays.stream(s.toLowerCase(Locale.ROOT).replaceAll("[^a-z' ]", " ").strip().split("\\s+")).toList();
    }

    /** Seconds from the first sample above -40 dBFS to the last: the speech, without the silence around it. */
    static double voiced(float[] s, int rate) {
        int a = 0, b = s.length - 1;
        while (a < s.length && Math.abs(s[a]) < 0.01f) a++;
        while (b > a && Math.abs(s[b]) < 0.01f) b--;
        return (b - a + 1) / (double) rate;
    }

    static double largestStep(float[] x) {
        double m = 0;
        for (int i = 1; i < x.length; i++) m = Math.max(m, Math.abs(x[i] - x[i - 1]));
        return m;
    }

    /**
     * The median pitch of the voiced frames (40 ms, not quieter than a tenth of the loudest), each the lag from 70 to
     * 400 Hz whose normalised difference is lowest (YIN's cumulative mean normalised difference, first dip under 0.15).
     */
    static double medianF0(float[] x, int rate) {
        List<Double> f0 = pitches(x, rate);
        f0.sort(null);
        return f0.get(f0.size() / 2);
    }

    /** The voiced frames' pitch as one figure: the geometric mean, exp of the mean log F0, steadier than a median. */
    static double meanF0(float[] x, int rate) {
        return Math.exp(pitches(x, rate).stream().mapToDouble(Math::log).average().orElseThrow());
    }

    /** Each voiced frame's pitch, as {@link #medianF0} finds it. */
    static List<Double> pitches(float[] x, int rate) {
        int n = (int) (0.040 * rate), hop = n / 2, minLag = rate / 400, maxLag = rate / 70;
        double loudest = 0;
        for (int at = 0; at + n + maxLag < x.length; at += hop) loudest = Math.max(loudest, rms(x, at, n));
        List<Double> f0 = new ArrayList<>();
        double[] d = new double[maxLag + 1];
        for (int at = 0; at + n + maxLag < x.length; at += hop) {
            if (rms(x, at, n) < loudest * 0.1) continue;
            for (int lag = 1; lag <= maxLag; lag++) {
                double sum = 0;
                for (int i = 0; i < n; i++) {
                    double v = x[at + i] - x[at + i + lag];
                    sum += v * v;
                }
                d[lag] = sum;
            }
            double running = 0;
            int best = -1;
            for (int lag = 1; lag <= maxLag; lag++) {
                running += d[lag];
                double cmnd = d[lag] * lag / Math.max(running, 1e-12);
                if (lag >= minLag && cmnd < 0.15) {
                    while (lag + 1 <= maxLag && d[lag + 1] * (lag + 1) / (running + d[lag + 1]) < cmnd) {
                        lag++;
                        running += d[lag];
                        cmnd = d[lag] * lag / running;
                    }
                    best = lag;
                    break;
                }
            }
            if (best > 0) f0.add(rate / (double) best);
        }
        assertFalse(f0.isEmpty(), "no voiced frames");
        return f0;
    }

    static double rms(float[] x, int at, int n) {
        double s = 0;
        for (int i = 0; i < n; i++) s += x[at + i] * x[at + i];
        return Math.sqrt(s / n);
    }
}
