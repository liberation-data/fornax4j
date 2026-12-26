package org.fornax4j.whisper;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * whisper.cpp's Silero VAD frame by frame (#679), on the CPU: fed in pieces, it hears what it hears fed at once, and a
 * reset takes it back to the start. Runs when the catalogue's silero-vad is in the Hugging Face cache and the native
 * library is built; skipped otherwise. No GPU: whisper.cpp runs its VAD on the CPU.
 */
@Models("silero-vad")
class SileroVadIT {
    static final int FRAMES = 37;
    static float[] audio;

    @BeforeAll
    static void setUp() {
        assumeTrue(WhisperModel.VadWeights.SILERO_V6_2_0.downloaded(),
                "silero-vad not downloaded: " + WhisperModel.VadWeights.SILERO_V6_2_0.downloadCommand());
        // a second of silence, then a voiced sound: a 140 Hz buzz with its harmonics, its loudness swelling as a
        // syllable's does, with a little noise. Not speech, but more than silence; the same every run.
        Random r = new Random(679);
        audio = new float[FRAMES * 512];
        for (int i = 16_000; i < audio.length; i++) {
            double t = i / 16_000.0, buzz = 0;
            for (int h = 1; h <= 12; h++) buzz += Math.sin(2 * Math.PI * 140 * h * t) / h;
            audio[i] = (float) (0.15 * buzz * (0.6 + 0.4 * Math.sin(2 * Math.PI * 4 * t)) + 0.01 * r.nextGaussian());
        }
    }

    static SileroVad vad() { return new SileroVad(WhisperModel.VadWeights.SILERO_V6_2_0.path()); }

    /** 37 frames fed 512 samples at a time give the probabilities one call does, each from 0 to 1. */
    @Test
    void framesFedOneByOneHearWhatTheWholeDoes() {
        float[] whole, chunked = new float[FRAMES];
        try (var v = vad()) {
            assertEquals(512, v.frameSamples());
            whole = v.probs(audio);
        }
        try (var v = vad()) {
            for (int i = 0; i < FRAMES; i++) {
                float[] p = v.probs(Arrays.copyOfRange(audio, i * 512, (i + 1) * 512));
                assertEquals(1, p.length);
                chunked[i] = p[0];
            }
        }
        assertEquals(FRAMES, whole.length);
        assertArrayEquals(whole, chunked, 1e-6f, "the state carries from call to call");
        for (float p : whole) assertTrue(p >= 0 && p <= 1, Arrays.toString(whole));
        for (int i = 0; i < 16_000 / 512; i++) assertTrue(whole[i] < 0.35f, "silence isn't speech: " + Arrays.toString(whole));
    }

    /** Pieces that aren't whole frames are kept until their frame is: 20 ms at a time, the frames come out the same. */
    @Test
    void piecesThatArentWholeFramesWaitForTheRest() {
        float[] whole;
        try (var v = vad()) { whole = v.probs(audio); }
        float[] pieces = new float[0];
        try (var v = vad()) {
            for (int at = 0; at < audio.length; at += 320) {
                float[] p = v.probs(Arrays.copyOfRange(audio, at, Math.min(at + 320, audio.length)));
                float[] all = Arrays.copyOf(pieces, pieces.length + p.length);
                System.arraycopy(p, 0, all, pieces.length, p.length);
                pieces = all;
            }
            assertEquals(0, v.probs(new float[100]).length, "less than a frame: kept, none given");
        }
        assertArrayEquals(whole, pieces, 1e-6f);
    }

    /** A reset takes the detector back to its start: the same audio again gives the same probabilities as at first. */
    @Test
    void aResetHearsTheAudioAsAtTheStart() {
        try (var v = vad()) {
            float[] first = v.probs(audio);
            float[] carried = v.probs(audio);
            v.reset();
            v.probs(new float[100]);   // a part frame, dropped by the next reset
            v.reset();
            assertArrayEquals(first, v.probs(audio), 1e-6f);
            assertFalse(Arrays.equals(first, carried), "without a reset, the second hearing starts from the first's state");
        }
    }

    /** A closed detector refuses work; a second close does nothing; a file that isn't one is refused as it loads. */
    @Test
    void closesOnceAndRefusesAFileThatIsntOne() throws Exception {
        var v = vad();
        v.close();
        v.close();
        assertThrows(IllegalStateException.class, () -> v.probs(new float[512]));
        var notOne = java.nio.file.Files.writeString(java.nio.file.Files.createTempFile("not-silero", ".bin"), "not a model");
        try {
            var e = assertThrows(IllegalStateException.class, () -> new SileroVad(notOne.toString()));
            assertTrue(e.getMessage().contains("VAD model"), e.getMessage());
        } finally { java.nio.file.Files.delete(notOne); }
    }
}
