package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class StreamingResamplerTest {

    /** A tone with noise on it: every sample different, so a sample out of place shows. */
    private static float[] audio(int samples, int rate) {
        Random r = new Random(7);
        float[] x = new float[samples];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * 440 * i / rate) + 0.1 * r.nextGaussian());
        return x;
    }

    /** {@code x} fed in pieces of these sizes, in turn, then flushed: every output joined. */
    private static float[] streamed(float[] x, int from, int to, int... pieces) {
        var s = new StreamingResampler(from, to);
        float[] out = new float[0];
        int at = 0;
        for (int p = 0; at < x.length; p++) {
            int n = Math.min(pieces[p % pieces.length], x.length - at);
            out = join(out, s.feed(Arrays.copyOfRange(x, at, at + n)));
            at += n;
        }
        return join(out, s.flush());
    }

    private static float[] join(float[] a, float[] b) {
        float[] c = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }

    /**
     * Fed in pieces of any size, from a single sample to more than a second, it gives the whole's samples exactly: the
     * same filter, the same sums, the same silence before the start and after the end.
     */
    @Test
    void inPiecesItIsTheWholeSampleForSample() {
        for (int rate : new int[] {48000, 44100, 8000, 22050}) {
            float[] x = audio(rate * 2 + 17, rate);
            float[] whole = Resampling.resample(x, rate, 16000);
            for (int[] pieces : new int[][] {{1}, {7, 480, 3}, {960}, {rate + 1}, {x.length}})
                assertArrayEquals(whole, streamed(x, rate, 16000, pieces), rate + " Hz in " + Arrays.toString(pieces));
        }
    }

    /**
     * Before the flush, it gives every sample whose filter the input reaches the end of: away from the end, all of
     * them, and they are the whole's.
     */
    @Test
    void beforeTheEndItGivesWhatTheInputReaches() {
        float[] x = audio(48000, 48000);
        var s = new StreamingResampler(48000, 16000);
        float[] early = s.feed(x);
        float[] whole = Resampling.resample(x, 48000, 16000);
        assertTrue(early.length > whole.length - 40 && early.length < whole.length, "" + early.length);
        assertArrayEquals(Arrays.copyOf(whole, early.length), early);
        assertEquals(whole.length - early.length, s.flush().length, "the rest at the end");
        assertThrows(IllegalStateException.class, () -> s.feed(new float[1]), "flushed: the input has ended");
    }

    /** Each rate to 16 kHz keeps the input's length, and its tone. */
    @Test
    void eachRateComesOutAtSixteenKilohertz() {
        for (int rate : new int[] {48000, 44100, 8000}) {
            float[] x = new float[rate];
            for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * 440 * i / rate));
            float[] y = streamed(x, rate, 16000, 333);
            assertEquals(16000, y.length, rate + " Hz");
            double err = 0;
            for (int i = 200; i < y.length - 200; i++) err = Math.max(err, Math.abs(y[i] - 0.5 * Math.sin(2 * Math.PI * 440 * i / 16000.0)));
            assertTrue(err < 0.01, rate + " Hz: max error " + err);
        }
    }

    @Test
    void theSameRateIsTheSameSamples() {
        var s = new StreamingResampler(16000, 16000);
        float[] x = {0.1f, -0.2f};
        float[] y = s.feed(x);
        assertArrayEquals(x, y);
        assertNotSame(x, y, "a copy");
        assertEquals(0, s.flush().length);
    }

    @Test
    void aRateThatIsntPositiveIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new StreamingResampler(0, 16000));
        assertThrows(IllegalArgumentException.class, () -> new StreamingResampler(48000, -1));
    }
}
