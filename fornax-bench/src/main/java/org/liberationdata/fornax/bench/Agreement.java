package org.liberationdata.fornax.bench;

import org.liberationdata.fornax.internal.ImageAgreement;

import java.awt.image.BufferedImage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How close one backend's output is to the reference backend's, for {@link CrossBackend}. Speed alone can't say a
 * backend is right: #112 was a Vulkan build that was fast and gave haze. Each measure here is one a reader can act on:
 * chat text is the same or it isn't (and where it stops being), and pictures and sound have a figure with a known scale.
 */
final class Agreement {
    private Agreement() {}

    /** Peak signal-to-noise ratio of b against a, in dB, on its known scale: {@link ImageAgreement#psnr}. */
    static double psnr(BufferedImage a, BufferedImage b) { return ImageAgreement.psnr(a, b); }

    /**
     * Pearson correlation of two signals over their common length: 1 when b is a scaled copy of a, about 0 when they
     * are unrelated. On audio waveforms it is strict, as it compares phase sample by sample: a song that sounds the
     * same but is shifted by half a millisecond can score near 0. {@link #spectralCorrelation} is the measure for that.
     * The same ACE-Step codes rendered on two backends tonight scored 0.985 to 0.996; two different songs about 0.1.
     * NaN when either signal is constant over the common length, where a correlation has no meaning.
     */
    static double correlation(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double ma = 0, mb = 0;
        for (int i = 0; i < n; i++) { ma += a[i]; mb += b[i]; }
        ma /= n;
        mb /= n;
        double sab = 0, saa = 0, sbb = 0;
        for (int i = 0; i < n; i++) {
            double x = a[i] - ma, y = b[i] - mb;
            sab += x * y;
            saa += x * x;
            sbb += y * y;
        }
        return saa == 0 || sbb == 0 ? Double.NaN : sab / Math.sqrt(saa * sbb);
    }

    static final int FFT = 2048, HOP = 1024;
    static final double FLOOR_DB = 80;

    /**
     * Pearson correlation of the two signals' spectrograms in dB (2048-sample Hann frames, hop 1024), each bin floored
     * 80 dB below the louder signal's peak: how alike they sound, ignoring phase. The floor keeps near-silent bins,
     * where rounding noise is all there is, from counting as much as the music. 1 is the same spectrum frame by frame.
     * On tonight's ACE-Step runs, one song rendered from the same codes on two backends scored 0.99, two different songs
     * from the same request 0.51 to 0.66 (both have the band's energy in the same places), and noise against music 0.
     */
    static double spectralCorrelation(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double[] sa = spectrogram(a, n), sb = spectrogram(b, n);
        double peak = 0;
        for (double v : sa) peak = Math.max(peak, v);
        for (double v : sb) peak = Math.max(peak, v);
        double floor = peak * Math.pow(10, -FLOOR_DB / 20);
        float[] da = new float[sa.length], db = new float[sb.length];
        for (int i = 0; i < sa.length; i++) {
            da[i] = (float) (20 * Math.log10(Math.max(sa[i], floor)));
            db[i] = (float) (20 * Math.log10(Math.max(sb[i], floor)));
        }
        return correlation(da, db);
    }

    /** |X| of every frame and bin of the first n samples, flattened frame by frame. */
    static double[] spectrogram(float[] x, int n) {
        int frames = n < FFT ? 0 : 1 + (n - FFT) / HOP, bins = FFT / 2 + 1;
        double[] out = new double[frames * bins];
        double[] re = new double[FFT], im = new double[FFT];
        for (int f = 0; f < frames; f++) {
            for (int i = 0; i < FFT; i++) {
                re[i] = x[f * HOP + i] * (0.5 - 0.5 * Math.cos(2 * Math.PI * i / FFT));
                im[i] = 0;
            }
            fft(re, im);
            for (int k = 0; k < bins; k++) out[f * bins + k] = Math.hypot(re[k], im[k]);
        }
        return out;
    }

    /** In-place radix-2 FFT; the length must be a power of two. */
    static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            for (int i = 0; i < n; i += len)
                for (int k = 0; k < len / 2; k++) {
                    double wr = Math.cos(ang * k), wi = Math.sin(ang * k);
                    int u = i + k, v = i + k + len / 2;
                    double xr = re[v] * wr - im[v] * wi, xi = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - xr;
                    im[v] = im[u] - xi;
                    re[u] += xr;
                    im[u] += xi;
                }
        }
    }

    /**
     * Two greedy replies, token by token: identical, or the first token where they part and a little of what each
     * says from there. Greedy decoding picks the likeliest token, so a different token means the backends' logits
     * ranked two tokens differently there; from then on the replies are different texts, and later tokens say nothing
     * more about the backend.
     */
    static Map<String, Object> tokens(List<String> reference, List<String> other) { return tokens(reference, other, ""); }

    /** {@link #tokens(List, List)} with the snippets' tokens joined by {@code separator} ("," for codes, "" for text). */
    static Map<String, Object> tokens(List<String> reference, List<String> other, String separator) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = Math.min(reference.size(), other.size()), i = 0;
        while (i < n && reference.get(i).equals(other.get(i))) i++;
        boolean identical = i == n && reference.size() == other.size();
        m.put("identical", identical);
        m.put("tokens", reference.size());
        if (!identical) {
            m.put("firstDivergence", i);
            m.put("reference", snippet(reference, i, separator));
            m.put("this", snippet(other, i, separator));
        }
        return m;
    }

    /** Up to 8 tokens from i, joined: what a reply says where it parts from the other. */
    private static String snippet(List<String> pieces, int i, String separator) {
        return String.join(separator, pieces.subList(Math.min(i, pieces.size()), Math.min(i + 8, pieces.size())));
    }

    /** Per-frame PSNR of two clips, frame for frame over the shorter; fails on clips of different sizes. */
    static double[] framePsnr(List<BufferedImage> reference, List<BufferedImage> other) {
        int n = Math.min(reference.size(), other.size());
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = psnr(reference.get(i), other.get(i));
        return out;
    }
}
