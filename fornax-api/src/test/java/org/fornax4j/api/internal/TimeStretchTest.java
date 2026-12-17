package org.fornax4j.api.internal;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TimeStretchTest {
    static final int RATE = 24_000;

    /** A tone of this frequency, {@code seconds} long, at half scale. */
    static float[] tone(double hz, double seconds) {
        float[] x = new float[(int) Math.round(seconds * RATE)];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * hz * i / RATE));
        return x;
    }

    /** The frequency, from its upward zero crossings over the middle of the signal (its ends left out). */
    static double frequency(float[] x) {
        int from = x.length / 10, to = x.length - x.length / 10, first = -1, last = -1, crossings = 0;
        for (int i = from + 1; i < to; i++)
            if (x[i - 1] < 0 && x[i] >= 0) {
                if (first < 0) first = i; else crossings++;
                last = i;
            }
        return crossings * (double) RATE / (last - first);
    }

    /** The largest step from one sample to the next. */
    static double largestStep(float[] x) {
        double m = 0;
        for (int i = 1; i < x.length; i++) m = Math.max(m, Math.abs(x[i] - x[i - 1]));
        return m;
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.25, 0.5, 0.8, 0.9, 1.15, 1.3, 2, 4})
    void keepsThePitchAndScalesTheLength(double rate) {
        float[] x = tone(220, 2);
        float[] y = TimeStretch.stretch(x, RATE, rate);
        assertEquals(Math.round(x.length / rate), y.length);
        assertEquals(220, frequency(y), 220 * 0.01, "pitch at " + rate);
    }

    /** No clicks: no step between samples larger than the tone's own steepest, with a little room. */
    @ParameterizedTest
    @ValueSource(doubles = {0.5, 0.8, 1.15, 1.3, 2})
    void addsNoClicks(double rate) {
        float[] x = tone(220, 2);
        assertTrue(largestStep(TimeStretch.stretch(x, RATE, rate)) <= largestStep(x) * 1.1,
                "a step past the tone's own at " + rate);
    }

    /** A mix of tones (as a voice has partials) is kept too: the largest step stays a voice's. */
    @Test
    void aChordKeepsItsShapeWithoutClicks() {
        float[] a = tone(150, 2), b = tone(450, 2), x = new float[a.length];
        for (int i = 0; i < x.length; i++) x[i] = 0.6f * a[i] + 0.4f * b[i];
        float[] y = TimeStretch.stretch(x, RATE, 1.2);
        assertTrue(largestStep(y) <= largestStep(x) * 1.25, "clicks: " + largestStep(y) + " vs " + largestStep(x));
        assertEquals(150, frequency(TimeStretch.stretch(a, RATE, 1.2)), 1.5);
    }

    /** A stretched piece starts and ends on the input's own samples, so pieces stretched alone join without a seam. */
    @Test
    void theEndsAreTheInputsOwn() {
        float[] x = tone(220, 1);
        for (double rate : new double[] {0.8, 1.3}) {
            float[] y = TimeStretch.stretch(x, RATE, rate);
            int edge = 240;   // half a frame: covered by the pinned first (last) frame alone
            for (int i = 1; i < edge; i++) assertEquals(x[i], y[i], 1e-5, "start, sample " + i + " at " + rate);
            for (int i = 2; i <= edge; i++)
                assertEquals(x[x.length - i], y[y.length - i], 1e-5, "end, sample -" + i + " at " + rate);
            assertEquals(x[0], y[0]);
            assertEquals(x[x.length - 1], y[y.length - 1]);
        }
    }

    @Test
    void silenceStaysSilent() {
        float[] y = TimeStretch.stretch(new float[RATE], RATE, 1.3);
        for (float v : y) assertEquals(0, v);
    }

    @Test
    void rateOneAndShortAudioAreCopies() {
        float[] x = tone(220, 0.5);
        float[] same = TimeStretch.stretch(x, RATE, 1);
        assertArrayEquals(x, same);
        assertNotSame(x, same);
        float[] shortOne = tone(220, 0.03);   // under two 20 ms frames
        assertArrayEquals(shortOne, TimeStretch.stretch(shortOne, RATE, 1.5));
        assertEquals(0, TimeStretch.stretch(new float[0], RATE, 2).length);
    }

    /**
     * Other sample rates (a frame of 160, 441 → 440, 882 and 960 samples), at the ends of the speed's range: the length
     * scales, the pitch is kept and the ends are the input's own.
     */
    @ParameterizedTest
    @ValueSource(ints = {8000, 22050, 44100, 48000})
    void otherSampleRates(int sampleRate) {
        float[] x = new float[sampleRate];   // a second of 220 Hz
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * 220 * i / sampleRate));
        for (double rate : new double[] {0.25, 0.8, 1.3, 4}) {
            float[] y = TimeStretch.stretch(x, sampleRate, rate);
            assertEquals(Math.round(x.length / rate), y.length, sampleRate + " Hz at " + rate);
            assertEquals(220, frequency(y) * sampleRate / RATE, 220 * 0.01, sampleRate + " Hz at " + rate);
            assertEquals(x[0], y[0]);
            assertEquals(x[x.length - 1], y[y.length - 1]);
        }
    }

    /** Exactly two frames (the least it stretches), slowed as far as it goes: every frame and sample within the input. */
    @Test
    void twoFramesSlowedToAQuarter() {
        float[] x = tone(220, 0.04);   // 960 samples: two 20 ms frames
        for (double rate : new double[] {0.25, 0.5, 0.99}) {
            float[] y = TimeStretch.stretch(x, RATE, rate);
            assertEquals(Math.round(x.length / rate), y.length, "at " + rate);
            assertEquals(x[0], y[0]);
            assertEquals(x[x.length - 1], y[y.length - 1]);
            for (float v : y) assertTrue(Math.abs(v) <= 0.5f + 1e-6, "within the tone's own range at " + rate);
        }
    }

    /** Sped up to under two frames, there is nothing to overlap: a copy, at its own length, as for audio that short. */
    @Test
    void anOutputUnderTwoFramesIsACopy() {
        float[] x = tone(220, 0.04);
        assertArrayEquals(x, TimeStretch.stretch(x, RATE, 1.5));
        float[] longer = tone(220, 0.15);   // 3600 samples: at 4, 900, under two frames
        assertArrayEquals(longer, TimeStretch.stretch(longer, RATE, 4));
    }

    /**
     * A long piece: frame number times length passes an int (at 24 kHz, 30 s of output), and a frame's place must still
     * be within it. At 100 Hz (a frame of 2 samples) that is 46,341 samples, so the test is quick.
     */
    @Test
    void aLongPieceStaysInBounds() {
        float[] x = new float[60_000];
        for (int i = 0; i < x.length; i++) x[i] = (float) Math.sin(i * 0.7);
        x[1234] = Float.NaN;   // nothing it holds throws, either
        float[] y = TimeStretch.stretch(x, 100, 0.8);
        assertEquals(75_000, y.length);
        assertEquals(x[x.length - 1], y[y.length - 1]);
    }

    @Test
    void refusesARateOrSampleRateOutOfRange() {
        float[] x = tone(220, 0.5);
        for (double bad : new double[] {0, 0.2, 4.01, Double.NaN, Double.POSITIVE_INFINITY, -1})
            assertThrows(IllegalArgumentException.class, () -> TimeStretch.stretch(x, RATE, bad), "rate " + bad);
        assertThrows(IllegalArgumentException.class, () -> TimeStretch.stretch(x, 0, 1.2));
    }

    /**
     * The stretched length past an int's range is refused, not wrapped. Cast straight to an int as it was,
     * {@code (int) Math.round(600_000_000 / 0.25)} is -1,894,967,296, so 3.5 hours at 48 kHz came back unstretched, and
     * 1,200,000,000 samples' 4.8 billion wrapped to 505,032,704, a wrong length; arrays that long are too big for a test,
     * so the arithmetic is tested.
     */
    @Test
    void aLengthPastAnArraysIsRefusedNotWrapped() {
        assertEquals(19_200, TimeStretch.length(24_000, 1.25));
        assertEquals(96_000, TimeStretch.length(24_000, 0.25));
        assertEquals(Integer.MAX_VALUE / 4, TimeStretch.length(Integer.MAX_VALUE - 3, 4));
        assertThrows(IllegalArgumentException.class, () -> TimeStretch.length(600_000_000, 0.25));
        assertThrows(IllegalArgumentException.class, () -> TimeStretch.length(1_200_000_000, 0.25));
        assertThrows(IllegalArgumentException.class, () -> TimeStretch.length(Integer.MAX_VALUE - 8, 0.9));
    }
}
