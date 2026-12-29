package org.fornax4j.sd;

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;

/**
 * What #237 scored a clip by, as numbers a test can hold to: how sharp each frame is, how much of a frame's texture
 * sits at the latent grid's period (the "woven" look), and whether a soundtrack is a sound or noise. No dependencies
 * but the JDK; {@link ClipMeasuresTest} checks each on frames and sounds made for it.
 */
final class ClipMeasures {
    private ClipMeasures() {}

    /** A frame's luma (Rec. 601), 0 to 255, row by row. */
    static double[] luma(BufferedImage frame) {
        int w = frame.getWidth(), h = frame.getHeight();
        int[] rgb = frame.getRGB(0, 0, w, h, null, 0, w);
        double[] y = new double[w * h];
        for (int i = 0; i < rgb.length; i++) {
            int p = rgb[i];
            y[i] = 0.299 * (p >> 16 & 255) + 0.587 * (p >> 8 & 255) + 0.114 * (p & 255);
        }
        return y;
    }

    /**
     * Sharpness: the variance of the 4-neighbour Laplacian of the luma, over the frame less a 4-pixel border (where a
     * decoder's padding shows). More is sharper; a blur takes it down by its square.
     */
    static double sharpness(BufferedImage frame) {
        int w = frame.getWidth(), h = frame.getHeight(), b = 4;
        double[] y = luma(frame);
        double sum = 0, sq = 0;
        long n = 0;
        for (int r = b; r < h - b; r++)
            for (int c = b; c < w - b; c++) {
                int i = r * w + c;
                double l = y[i - 1] + y[i + 1] + y[i - w] + y[i + w] - 4 * y[i];
                sum += l;
                sq += l * l;
                n++;
            }
        double mean = sum / n;
        return sq / n - mean * mean;
    }

    /** {@link #sharpness} of each frame, in order. */
    static double[] sharpnessAlong(List<BufferedImage> frames) {
        return frames.stream().mapToDouble(ClipMeasures::sharpness).toArray();
    }

    /**
     * How sharp the clip's end is against its start: the mean sharpness of the last {@code n} frames over that of
     * frames 1 to {@code n}. Frame 0 is left out: in image to video it is the given picture itself, decoded, and not
     * yet the model's.
     */
    static double endOverStart(double[] sharpness, int n) {
        if (sharpness.length < 2 * n + 1) throw new IllegalArgumentException(sharpness.length + " frames, fewer than 2 x " + n + " + 1");
        double start = Arrays.stream(sharpness, 1, 1 + n).average().orElseThrow();
        double end = Arrays.stream(sharpness, sharpness.length - n, sharpness.length).average().orElseThrow();
        return end / start;
    }

    /**
     * Texture energy at the latent grid's period: the power of the luma's rows and columns at {@code period} pixels and
     * its harmonics, each over the power of the bins around it ({@link #peakOverAround}). About 1 for a frame
     * without a grid; a weave at the period lifts it. {@code period} must divide the frame's width and height.
     */
    static double gridEnergy(BufferedImage frame, int period) {
        int w = frame.getWidth(), h = frame.getHeight();
        if (w % period != 0 || h % period != 0) throw new IllegalArgumentException(w + "x" + h + " isn't a whole number of " + period + "-pixel cells");
        double[] y = luma(frame);
        double[] rowPower = new double[w / 2 + 1], colPower = new double[h / 2 + 1];
        double[] line = new double[w];
        for (int r = 0; r < h; r++) {
            System.arraycopy(y, r * w, line, 0, w);
            accumulatePower(line, rowPower);
        }
        double[] col = new double[h];
        for (int c = 0; c < w; c++) {
            for (int r = 0; r < h; r++) col[r] = y[r * w + c];
            accumulatePower(col, colPower);
        }
        return (peakOverAround(rowPower, w / period) + peakOverAround(colPower, h / period)) / 2;
    }

    /**
     * Adds the power of each frequency bin 0..n/2 of {@code x}, its mean taken out and under a Hann window, to
     * {@code power}: the window keeps a frame's two edges, which don't meet, from spreading power into every bin.
     */
    private static void accumulatePower(double[] x, double[] power) {
        int n = x.length;
        double mean = Arrays.stream(x).average().orElse(0);
        for (int k = 1; k < power.length; k++) {
            double re = 0, im = 0, step = 2 * Math.PI * k / n;
            for (int i = 0; i < n; i++) {
                double v = (x[i] - mean) * (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
                re += v * Math.cos(step * i);
                im -= v * Math.sin(step * i);
            }
            power[k] += re * re + im * im;
        }
    }

    /**
     * The mean over bin {@code base} and its harmonics (those below Nyquist) of each one's power over the median of the
     * six bins two to four away from it (the window spreads a peak into the bins next to it). The high harmonics carry a
     * weave: a picture has little power of its own there, where a cell's fine texture repeated has as much as anywhere.
     */
    private static double peakOverAround(double[] power, int base) {
        double ratio = 0;
        int peaks = 0;
        for (int m = 1; m * base + 4 < power.length; m++) {
            int k = m * base;
            double[] around = {power[k - 4], power[k - 3], power[k - 2], power[k + 2], power[k + 3], power[k + 4]};
            Arrays.sort(around);
            ratio += power[k] / ((around[2] + around[3]) / 2 + 1e-12);
            peaks++;
        }
        if (peaks == 0) throw new IllegalArgumentException("no harmonic of bin " + base + " below Nyquist");
        return ratio / peaks;
    }

    /** The level of a sound: its RMS in dB of full scale; -inf for silence. */
    static double levelDb(float[] samples) {
        double sq = 0;
        for (float s : samples) sq += (double) s * s;
        return 10 * Math.log10(sq / samples.length);
    }

    /** The length of the windows of {@link #spectralFlatness} and {@link #noiseFloorDb}: 2048 samples, 43 ms at 48 kHz. */
    static final int WINDOW = 2048;

    /**
     * How much a sound is noise: the spectral flatness (the geometric over the arithmetic mean of the power) of its
     * power spectrum averaged over half-overlapping Hann windows of {@link #WINDOW} samples (Welch's), between 50 Hz and
     * 10 kHz (or Nyquist). Near 1 for white noise, near 0 for a tone or a voice.
     */
    static double spectralFlatness(float[] samples, int sampleRate) {
        double[] power = welch(samples);
        int lo = Math.max(1, (int) Math.ceil(50.0 * WINDOW / sampleRate));
        int hi = Math.min(WINDOW / 2, (int) Math.floor(10_000.0 * WINDOW / sampleRate));
        double logSum = 0, sum = 0;
        for (int k = lo; k <= hi; k++) {
            double p = power[k] + 1e-20;
            logSum += Math.log(p);
            sum += p;
        }
        int n = hi - lo + 1;
        return Math.exp(logSum / n) / (sum / n);
    }

    /**
     * The quiet between sounds: the 10th percentile of the level of each {@link #WINDOW}-sample window, in dB of full
     * scale. A sound that has turned to steady noise has its floor close to its {@link #levelDb level}.
     */
    static double noiseFloorDb(float[] samples) {
        int windows = samples.length / WINDOW;
        if (windows == 0) return levelDb(samples);
        double[] levels = new double[windows];
        for (int i = 0; i < windows; i++) levels[i] = levelDb(Arrays.copyOfRange(samples, i * WINDOW, (i + 1) * WINDOW));
        Arrays.sort(levels);
        return levels[(int) (0.1 * (windows - 1))];
    }

    /** The mean power spectrum, bins 0..WINDOW/2, over half-overlapping Hann windows. */
    private static double[] welch(float[] samples) {
        double[] power = new double[WINDOW / 2 + 1];
        double[] re = new double[WINDOW], im = new double[WINDOW];
        int windows = 0;
        for (int start = 0; start + WINDOW <= samples.length; start += WINDOW / 2) {
            for (int i = 0; i < WINDOW; i++) {
                re[i] = samples[start + i] * (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (WINDOW - 1)));
                im[i] = 0;
            }
            fft(re, im);
            for (int k = 0; k <= WINDOW / 2; k++) power[k] += re[k] * re[k] + im[k] * im[k];
            windows++;
        }
        if (windows == 0) throw new IllegalArgumentException(samples.length + " samples, fewer than a window of " + WINDOW);
        for (int k = 0; k < power.length; k++) power[k] /= windows;
        return power;
    }

    /** In-place radix-2 FFT; the length must be a power of two. */
    private static void fft(double[] re, double[] im) {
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
            double ang = -2 * Math.PI / len, wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = a + len / 2;
                    double xr = re[b] * cr - im[b] * ci, xi = re[b] * ci + im[b] * cr;
                    re[b] = re[a] - xr; im[b] = im[a] - xi;
                    re[a] += xr; im[a] += xi;
                    double t = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = t;
                }
            }
        }
    }
}
