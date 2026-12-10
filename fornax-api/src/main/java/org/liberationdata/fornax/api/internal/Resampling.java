package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.Speech;

/**
 * Audio at another sample rate: the one resampler fornax-core's {@code Audio} and fornax-api's speakers share, so speech
 * asked for at a rate comes out the same in-process and from a server.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Resampling {
    private Resampling() {}

    /**
     * Speech at this rate (0 for its own) on the 16-bit grid of the WAV a Fornax4j Server sends ({@link Wav#stereo16}), so
     * speech asked for at a rate is the same samples in-process and from a server, as speech at the model's rate is.
     *
     * @throws IllegalArgumentException for a rate outside {@link Requests#MIN_SPEECH_RATE} to
     *         {@link Requests#MAX_SPEECH_RATE}, other than 0
     */
    public static Speech speech(Speech speech, int rate) {
        Requests.speechRate(rate);
        if (rate == 0 || rate == speech.sampleRate()) return speech;
        float[] y = resample(speech.samples(), speech.sampleRate(), rate);
        for (int i = 0; i < y.length; i++) y[i] = Wav.sample16(Wav.exact16(y[i]));
        return new Speech(y, rate);
    }

    /** The most samples an array holds, on any JVM. */
    private static final int MAX_LENGTH = Integer.MAX_VALUE - 8;

    /**
     * One channel at another rate, through a Hann-windowed sinc filter cut off just below the lower of the two Nyquist
     * frequencies, so downsampling doesn't alias. As long as the input, rounded up to a whole sample.
     *
     * @throws IllegalArgumentException for a rate that isn't positive, or an output longer than an array holds
     */
    public static float[] resample(float[] x, int from, int to) {
        if (from <= 0 || to <= 0) throw new IllegalArgumentException("sample rates must be positive: " + from + " -> " + to);
        if (from == to) return x.clone();
        // Output sample i sits at input position i * m / l. Its fractional part takes only l values (the phases), so
        // the filter is computed once per phase.
        int g = gcd(from, to), l = to / g, m = from / g;
        // Rounded up: the output covers the input's last sample, which a partial step past the end still reaches.
        long whole = ((long) x.length * l + m - 1) / m;
        int n = (int) Math.min(whole, Integer.MAX_VALUE);
        if (n > MAX_LENGTH) throw new IllegalArgumentException(x.length + " samples at " + from + " Hz are too many at " + to + " Hz");
        double cutoff = 0.95 * Math.min(1.0, (double) l / m);  // of the input's Nyquist frequency
        double half = 16 / cutoff;                             // 16 sinc zero crossings each side, in input samples
        int taps = (int) Math.ceil(half), width = 2 * taps + 1;
        float[][] kernel = new float[l][width];
        for (int p = 0; p < l; p++) {
            double frac = p / (double) l, sum = 0;
            for (int k = 0; k < width; k++) {
                double d = k - taps - frac;                    // input sample minus output position
                double v = 0;
                if (Math.abs(d) < half) {
                    double t = d * cutoff;
                    v = (t == 0 ? 1 : Math.sin(Math.PI * t) / (Math.PI * t)) * (0.5 + 0.5 * Math.cos(Math.PI * d / half));
                }
                kernel[p][k] = (float) v;
                sum += v;
            }
            for (int k = 0; k < width; k++) kernel[p][k] /= (float) sum;   // unity gain at DC
        }
        float[] y = new float[n];
        for (int i = 0; i < n; i++) {
            long pos = (long) i * m;
            int base = (int) (pos / l) - taps;
            float[] kp = kernel[(int) (pos % l)];
            double acc = 0;
            int k0 = Math.max(0, -base), k1 = Math.min(width, x.length - base);
            for (int k = k0; k < k1; k++) acc += x[base + k] * kp[k];
            y[i] = (float) acc;
        }
        return y;
    }

    private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }
}
