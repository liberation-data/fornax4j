package org.fornax4j.api.internal;

import org.fornax4j.api.Speech;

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
        return new Speech(y, rate, speech.timing(), speech.speedMethod());
    }

    /** The most samples an array holds, on any JVM. */
    private static final int MAX_LENGTH = Integer.MAX_VALUE - 8;

    /**
     * One channel at another rate, through a Hann-windowed sinc filter cut off just below the lower of the two Nyquist
     * frequencies, so downsampling doesn't alias. As long as the input, rounded up to a whole sample.
     * {@link StreamingResampler} gives the same samples from audio fed in pieces.
     *
     * @throws IllegalArgumentException for a rate that isn't positive, or an output longer than an array holds
     */
    public static float[] resample(float[] x, int from, int to) {
        if (from <= 0 || to <= 0) throw new IllegalArgumentException("sample rates must be positive: " + from + " -> " + to);
        if (from == to) return x.clone();
        Kernel k = new Kernel(from, to);
        long whole = k.outputs(x.length);
        int n = (int) Math.min(whole, Integer.MAX_VALUE);
        if (n > MAX_LENGTH) throw new IllegalArgumentException(x.length + " samples at " + from + " Hz are too many at " + to + " Hz");
        float[] y = new float[n];
        for (int i = 0; i < n; i++) y[i] = k.output(x, x.length, 0, i);
        return y;
    }

    /**
     * The filter from one rate to another, worked out once: what {@link #resample} and {@link StreamingResampler} share,
     * so audio resampled whole and in pieces is the same samples.
     */
    static final class Kernel {
        /** Output sample i sits at input position i * m / l. */
        final int l, m;
        /** The input samples each side of an output's position that its filter reaches. */
        final int taps;
        private final int width;
        /** Its fractional part takes only l values (the phases), so the filter is computed once per phase. */
        private final float[][] phases;

        Kernel(int from, int to) {
            int g = gcd(from, to);
            l = to / g;
            m = from / g;
            double cutoff = 0.95 * Math.min(1.0, (double) l / m);  // of the input's Nyquist frequency
            double half = 16 / cutoff;                             // 16 sinc zero crossings each side, in input samples
            taps = (int) Math.ceil(half);
            width = 2 * taps + 1;
            phases = new float[l][width];
            for (int p = 0; p < l; p++) {
                double frac = p / (double) l, sum = 0;
                for (int k = 0; k < width; k++) {
                    double d = k - taps - frac;                    // input sample minus output position
                    double v = 0;
                    if (Math.abs(d) < half) {
                        double t = d * cutoff;
                        v = (t == 0 ? 1 : Math.sin(Math.PI * t) / (Math.PI * t)) * (0.5 + 0.5 * Math.cos(Math.PI * d / half));
                    }
                    phases[p][k] = (float) v;
                    sum += v;
                }
                for (int k = 0; k < width; k++) phases[p][k] /= (float) sum;   // unity gain at DC
            }
        }

        /**
         * How many output samples {@code inputs} input samples make: rounded up, so the output covers the input's last
         * sample, which a partial step past the end still reaches.
         */
        long outputs(long inputs) { return (inputs * l + m - 1) / m; }

        /** The first input sample output {@code i}'s filter reads. */
        long first(long i) { return i * m / l - taps; }

        /** One past the last input sample output {@code i}'s filter reads: it can be made once the input reaches it. */
        long end(long i) { return first(i) + width; }

        /**
         * Output sample {@code i}, from the {@code length} input samples in {@code x} that start at input sample
         * {@code origin}; samples outside them count as silence, as before the input's start and past its end.
         */
        float output(float[] x, int length, long origin, long i) {
            long pos = i * m;
            long base = pos / l - taps - origin;
            float[] kp = phases[(int) (pos % l)];
            double acc = 0;
            int k0 = (int) Math.max(0, -base), k1 = (int) Math.min(width, length - base);
            for (int k = k0; k < k1; k++) acc += x[(int) (base + k)] * kp[k];
            return (float) acc;
        }
    }

    private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }
}
