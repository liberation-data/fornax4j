package org.fornax4j.api.internal;

/**
 * Audio made faster or slower without changing its pitch: WSOLA (waveform-similarity overlap-add). The one stretch
 * every speech model's speed goes through where the model can't pace itself, so a speed is never ignored (#993).
 *
 * <p>The input is cut into 20 ms frames, which are overlap-added at a steady hop on the output while their places on
 * the input advance {@code rate} times as fast. Each frame is moved by up to 10 ms from its place to the spot that best
 * continues the frame before it (the highest normalised cross-correlation), so periods line up and the sound keeps
 * its pitch, with no clicks or phasing. The first and the last frames are pinned to the input's own first and last
 * samples: a stretched piece starts and ends exactly as it was spoken, so pieces of a streamed text, each stretched
 * alone, join without a seam.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class TimeStretch {
    private TimeStretch() {}

    /** Frame length, and how far a frame may move from its place to line up with the one before. */
    private static final double FRAME_SECONDS = 0.020, TOLERANCE_SECONDS = 0.010;

    /**
     * {@code samples} at {@code rate} times their pace: 1.25 is a quarter faster (and 1 / 1.25 as long), 0.8 slower.
     * The pitch is kept. A rate of 1, or audio too short to cut into frames (under two frames, 40 ms, before or after the
     * stretch), comes back as a copy, at its own length.
     *
     * @param samples mono samples
     * @param sampleRate their rate, in Hz
     * @param rate from 0.25 to 4, as a speech speed
     * @return {@code samples.length / rate} samples (rounded), or the copy
     * @throws IllegalArgumentException for a rate outside 0.25 to 4, or a sample rate under 1
     */
    public static float[] stretch(float[] samples, int sampleRate, double rate) {
        if (!(rate >= 0.25 && rate <= 4)) throw new IllegalArgumentException("rate must be from 0.25 to 4, not " + rate);
        if (sampleRate < 1) throw new IllegalArgumentException("sample rate must be 1 Hz or more, not " + sampleRate);
        int n = Math.max(2, (int) Math.round(FRAME_SECONDS * sampleRate) & ~1);   // even, so the hop is half of it
        int len = samples.length;
        int out = length(len, rate);
        if (rate == 1 || len < 2 * n || out < 2 * n) return samples.clone();
        int hop = n / 2;
        int tolerance = Math.max(1, (int) Math.round(TOLERANCE_SECONDS * sampleRate));
        int frames = 1 + (int) Math.ceil((out - n) / (double) hop);   // output hops of at most half a frame
        float[] window = hann(n);
        double[] sum = new double[out], weight = new double[out];
        int previousIn = 0, previousOut = 0;
        for (int k = 0; k < frames; k++) {
            int at = (int) Math.round((double) k * (out - n) / (frames - 1));          // on the output (k * out overflows an int)
            int place = (int) Math.round((double) k * (len - n) / (frames - 1));       // its place on the input
            int from = k == 0 || k == frames - 1 ? place
                    : best(samples, n, Math.min(len - n, previousIn + (at - previousOut)), place, tolerance);
            for (int i = 0; i < n; i++) {
                sum[at + i] += window[i] * samples[from + i];
                weight[at + i] += window[i];
            }
            previousIn = from;
            previousOut = at;
        }
        float[] y = new float[out];
        for (int i = 0; i < out; i++)
            y[i] = weight[i] > 1e-6 ? (float) (sum[i] / weight[i]) : samples[i < hop ? i : len - out + i];
        // the pinned ends: a window's edge weighs almost nothing, so its first and last samples are the input's own
        y[0] = samples[0];
        y[out - 1] = samples[len - 1];
        return y;
    }

    /** The most samples an array holds, on any JVM. */
    private static final int MAX_LENGTH = Integer.MAX_VALUE - 8;

    /**
     * {@code samples} at {@code rate}: how many samples, rounded. Worked out in a long, as {@code Math.round} gives it:
     * cast straight to an int, a length past an int's range (over 536,870,911 samples at 0.25, 3.1 hours at 48 kHz)
     * wraps, to a negative length that would come back unstretched, or to a positive one that is wrong.
     *
     * @throws IllegalArgumentException for a length longer than an array holds
     */
    static int length(int samples, double rate) {
        long out = Math.round(samples / rate);
        if (out > MAX_LENGTH)
            throw new IllegalArgumentException(samples + " samples at " + rate + " times their pace are more than an array"
                    + " holds");
        return (int) out;
    }

    /** The frame start within {@code tolerance} of {@code place} that best continues the frame at {@code natural}. */
    private static int best(float[] x, int n, int natural, int place, int tolerance) {
        int lo = Math.max(0, place - tolerance), hi = Math.min(x.length - n, place + tolerance);
        int overlap = n / 2;   // the part that is overlap-added with the frame before
        int bestAt = Math.clamp(place, lo, hi);
        double bestScore = Double.NEGATIVE_INFINITY;
        double natEnergy = 0;
        for (int i = 0; i < overlap; i++) natEnergy += (double) x[natural + i] * x[natural + i];
        for (int c = lo; c <= hi; c++) {
            double dot = 0, energy = 0;
            for (int i = 0; i < overlap; i++) {
                double v = x[c + i];
                dot += v * x[natural + i];
                energy += v * v;
            }
            double score = energy > 0 && natEnergy > 0 ? dot / Math.sqrt(energy * natEnergy) : 0;
            // silence on either side scores 0 everywhere: keep to the frame's own place
            if (score > bestScore + 1e-9 || score == bestScore && Math.abs(c - place) < Math.abs(bestAt - place)) {
                bestScore = score;
                bestAt = c;
            }
        }
        return bestAt;
    }

    /** A periodic Hann window: at half-frame hops its copies sum to 1 everywhere. */
    private static float[] hann(int n) {
        float[] w = new float[n];
        for (int i = 0; i < n; i++) w[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
        return w;
    }
}
