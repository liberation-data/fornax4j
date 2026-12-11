package org.liberationdata.fornax.api.internal;

import java.util.Arrays;

/**
 * One channel at another rate as it arrives, for live audio: the samples {@link Resampling#resample} makes of the
 * whole, given out in pieces as soon as the input they need has been fed, with the same filter ({@link
 * Resampling.Kernel}), so the two agree sample for sample. An output sample needs about 16 cycles of the lower rate's
 * Nyquist frequency of input after it (a millisecond at 48 kHz to 16 kHz), so the output trails the input by that until
 * {@link #flush()}.
 *
 * <p>Not thread-safe: one stream's thread feeds it. Internal: it is public only so Fornax's own modules can share it,
 * and may change in any release.
 */
public final class StreamingResampler {
    private final int from, to;
    private final Resampling.Kernel kernel;   // null at the same rate
    /** The input kept, from input sample {@link #origin}: what the outputs still to come read. */
    private float[] kept = new float[0];
    private int keptLength;
    private long origin;
    /** The input fed so far, and the next output sample. */
    private long fed, next;
    private boolean flushed;

    /**
     * @throws IllegalArgumentException for a rate that isn't positive
     */
    public StreamingResampler(int from, int to) {
        if (from <= 0 || to <= 0) throw new IllegalArgumentException("sample rates must be positive: " + from + " -> " + to);
        this.from = from;
        this.to = to;
        this.kernel = from == to ? null : new Resampling.Kernel(from, to);
    }

    /** The rate it takes. */
    public int from() { return from; }

    /** The rate it gives. */
    public int to() { return to; }

    /**
     * The output the input fed so far makes, beyond what earlier calls gave: those samples whose filter the input now
     * reaches the end of. Empty when there are none yet.
     *
     * @throws IllegalStateException after {@link #flush()}
     */
    public float[] feed(float[] x) {
        if (flushed) throw new IllegalStateException("the resampler was flushed: it takes no more input");
        fed += x.length;
        if (kernel == null) return x.clone();
        if (keptLength + x.length > kept.length) kept = Arrays.copyOf(kept, Math.max(keptLength + x.length, 2 * kept.length));
        System.arraycopy(x, 0, kept, keptLength, x.length);
        keptLength += x.length;
        long ready = next;
        while (kernel.end(ready) <= fed) ready++;
        return emit(ready);
    }

    /**
     * The rest of the output, past the end of the input, as {@link Resampling#resample} makes it: the input taken to be
     * silent after its last sample, and the output as long as the input, rounded up to a whole sample. The input has
     * ended: it takes none after this.
     */
    public float[] flush() {
        flushed = true;
        if (kernel == null) return new float[0];
        return emit(Math.max(next, kernel.outputs(fed)));
    }

    /** Output samples {@link #next} up to {@code until}, then the input none of the rest reads dropped. */
    private float[] emit(long until) {
        float[] y = new float[(int) (until - next)];
        for (int j = 0; j < y.length; j++) y[j] = kernel.output(kept, keptLength, origin, next + j);
        next = until;
        long drop = Math.min(Math.max(0, kernel.first(next) - origin), keptLength);
        if (drop > 0) {
            System.arraycopy(kept, (int) drop, kept, 0, keptLength - (int) drop);
            keptLength -= (int) drop;
            origin += drop;
        }
        return y;
    }
}
