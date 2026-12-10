package org.liberationdata.fornax.api.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Speech;

class ResamplingTest {

    /** Speech as Kokoro gives it: a tone at 24 kHz, on the 16-bit grid, an odd length that no rate divides evenly. */
    private static Speech kokoro(int samples) {
        float[] x = new float[samples];
        for (int i = 0; i < x.length; i++) x[i] = Wav.sample16(Wav.exact16((float) (0.5 * Math.sin(2 * Math.PI * 440 * i / 24000.0))));
        return new Speech(x, 24000);
    }

    @Test
    void eachRateGivesThatRateAndTheWholeDuration() {
        Speech s = kokoro(24_001);
        for (int rate : new int[] {8000, 11025, 16000, 22050, 32000, 44100, 48000}) {
            Speech r = Resampling.speech(s, rate);
            assertEquals(rate, r.sampleRate());
            assertEquals(Math.ceilDiv(24_001L * rate, 24000), r.samples().length, rate + " Hz");
            // the last input sample is covered, and no more than one output sample past it
            assertTrue(r.seconds() >= s.seconds() && r.seconds() - s.seconds() < 1.0 / rate, rate + " Hz: " + r.seconds());
        }
    }

    @Test
    void aSingleSampleIsNotDropped() {
        assertEquals(1, Resampling.speech(new Speech(new float[] {0.5f}, 24000), 8000).samples().length);
        assertEquals(1, Resampling.resample(new float[] {0.5f}, 48000, 8000).length);
    }

    @Test
    void theToneSurvivesOnTheSixteenBitGrid() {
        Speech r = Resampling.speech(kokoro(24_000), 16000);
        for (float y : r.samples()) assertEquals(y, Wav.sample16(Wav.exact16(y)), "as a server's 16-bit WAV carries it");
        double err = 0;
        for (int i = 200; i < r.samples().length - 200; i++)
            err = Math.max(err, Math.abs(r.samples()[i] - 0.5 * Math.sin(2 * Math.PI * 440 * i / 16000.0)));
        assertTrue(err < 0.01, "max error " + err);
    }

    @Test
    void theModelsOwnRateIsTheSameSpeech() {
        Speech s = kokoro(100);
        assertSame(s, Resampling.speech(s, 0));
        assertSame(s, Resampling.speech(s, 24000));
    }

    @Test
    void aRateOutsideEightToFortyEightKilohertzIsRefused() {
        Speech s = kokoro(100);
        for (int rate : new int[] {-16000, 1, 7999, 48001, 96000})
            assertThrows(IllegalArgumentException.class, () -> Resampling.speech(s, rate), rate + " Hz");
        assertArrayEquals(new float[0], Resampling.speech(new Speech(new float[0], 24000), 16000).samples());
    }
}
