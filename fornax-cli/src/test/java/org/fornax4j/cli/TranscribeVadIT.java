package org.fornax4j.cli;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.whisper.WhisperModel;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code fornax transcribe --vad} (#353): Whisper base.en hears only the speech Silero VAD finds. Two of the tests'
 * speech clips (testdata/speech) with long silences around them are transcribed as well as without VAD, and silence
 * alone is nothing. Skipped unless whisper-base.en and silero-vad are in the Hugging Face cache, with ffmpeg on the
 * PATH and the native library built.
 */
@Models({"whisper-base.en", "silero-vad"})
class TranscribeVadIT {
    @BeforeAll
    static void models() {
        assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "whisper-base.en not downloaded");
        assumeTrue(WhisperModel.VadWeights.SILERO_V6_2_0.downloaded(), "silero-vad not downloaded: fornax pull silero-vad");
        TranscribeIT.findNarration();
    }

    final ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    int run(String... argv) {
        out.reset();
        err.reset();
        // the cache the skip check reads, not the command's own, which in this JVM is the tests' stand-in account's
        // (org.fornax4j.hub.TestAccountHome): empty, so the model would be downloaded into it (#1281)
        int code = Main.run(argv, org.fornax4j.hub.FornaxHub::standard, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        System.out.print(err);
        return code;
    }

    @Test
    void speechBetweenSilencesIsHeardWithVad(@TempDir Path dir) throws Exception {
        Audio a = TranscribeIT.clip(1), b = TranscribeIT.clip(2), quiet = silence(20, a.sampleRate());
        Path wav = dir.resolve("gaps.wav");
        TranscribeIT.join(List.of(quiet, a, quiet, b, quiet)).writeWav(wav.toFile());
        String said = TranscribeIT.script(1) + " " + TranscribeIT.script(2);
        assertEquals(0, run("transcribe", wav.toString(), "--vad"), err.toString());
        TranscribeIT.assertWer(said, out.toString(), 0.25);
    }

    @Test
    void silenceAloneIsNothingWithVad(@TempDir Path dir) throws Exception {
        Path wav = dir.resolve("silence.wav");
        silence(30, 16000).writeWav(wav.toFile());
        assertEquals(0, run("transcribe", wav.toString(), "--vad"), err.toString());
        assertEquals("", out.toString().strip());
    }

    /** A little noise rather than zeros, as a quiet room records. */
    static Audio silence(int seconds, int rate) {
        var r = new java.util.Random(1);
        float[] s = new float[seconds * rate];
        for (int i = 0; i < s.length; i++) s[i] = (float) (r.nextGaussian() * 0.001);
        return Audio.ofMono(s, rate);
    }
}
