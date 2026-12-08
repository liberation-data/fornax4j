package org.liberationdata.fornax;

import org.liberationdata.fornax.api.Track;
import org.liberationdata.fornax.api.internal.Wav;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Stereo float PCM in [-1, 1]. */
public record Audio(float[] left, float[] right, int sampleRate) {
    /** The largest sample an engine is given, as its shim's own bound: past full scale, even of 32-bit samples left as they are. */
    static final float MAX_SAMPLE = 0x1p32f;

    /**
     * Refuses samples no sound has: NaN, infinite, or past {@link #MAX_SAMPLE}. Every engine's samples go through this as
     * they are handed to it, since engines don't check: what they compute from these is memory they then index by it.
     *
     * @throws IllegalArgumentException naming the first one
     */
    public static float[] requireSound(float[] samples) {
        for (int i = 0; i < samples.length; i++)
            if (!(Math.abs(samples[i]) <= MAX_SAMPLE))   // false of NaN
                throw new IllegalArgumentException("sample " + i + " of the audio is " + samples[i] + ", which is no sound: samples are numbers, from -1 to 1");
        return samples;
    }

    public double seconds() { return left.length / (double) sampleRate; }

    /**
     * As fornax-api's {@link Track}, through the 16-bit WAV a Fornax4j Server sends ({@link Wav#track(int, float[],
     * float[])}): what an in-process song or stem hands back, the same samples as a server's client reads.
     */
    public Track track() { return Wav.track(sampleRate, left, right); }

    /** fornax-api's {@link Track} as it is, for an engine: no copy. */
    public static Audio of(Track track) { return new Audio(track.left(), track.right(), track.sampleRate()); }

    /** Mono audio: the same samples on both sides. */
    public static Audio ofMono(float[] samples, int sampleRate) { return new Audio(samples, samples.clone(), sampleRate); }

    /**
     * {@code seconds} of this audio from {@code start} (both in seconds), padded with silence where it runs past the
     * end: always {@code ceil(seconds * sampleRate)} samples.
     */
    public Audio section(double start, double seconds) {
        if (start < 0 || seconds <= 0 || !Double.isFinite(start) || !Double.isFinite(seconds))
            throw new IllegalArgumentException("section needs start >= 0 and seconds > 0, got " + start + ", " + seconds);
        long from = Math.round(start * sampleRate);
        int n = (int) Math.ceil(seconds * sampleRate - 1e-9);
        float[] l = new float[n], r = new float[n];
        int copy = (int) Math.max(0, Math.min(n, left.length - from));
        if (copy > 0) {
            System.arraycopy(left, (int) from, l, 0, copy);
            System.arraycopy(right, (int) from, r, 0, copy);
        }
        return new Audio(l, r, sampleRate);
    }

    /**
     * This audio in pieces of at most {@code maxSeconds}, each one cut where the sound is quietest in the last quarter
     * of its span (over 100 ms, on 10 ms blocks; in the middle of a silence that runs on), so that a cut falls in
     * a pause rather than through a word. For a model that hears a whole clip at once within a fixed context, such as
     * Qwen3-ASR through llama.cpp, which can't take an hour in one go; Whisper works through its 30 s windows itself.
     * Audio no longer than {@code maxSeconds} is one piece, this audio itself; longer, no piece is shorter than a
     * quarter of it. The pieces, joined, are this audio sample for sample.
     */
    public List<Audio> splitAtPauses(double maxSeconds) {
        if (!(maxSeconds > 0) || !Double.isFinite(maxSeconds))
            throw new IllegalArgumentException("splitAtPauses needs maxSeconds > 0, got " + maxSeconds);
        int n = left.length, max = (int) Math.min(Integer.MAX_VALUE, Math.floor(maxSeconds * sampleRate));
        if (max < 1) throw new IllegalArgumentException(maxSeconds + " s is less than a sample at " + sampleRate + " Hz");
        if (n <= max) return List.of(this);
        // the mono signal's energy summed over 10 ms blocks, running: any window's mean in O(1), a double per 10 ms
        int step = Math.max(1, sampleRate / 100), blocks = (n + step - 1) / step, half = Math.max(1, sampleRate / 20 / step);
        double[] energy = new double[blocks + 1];
        for (int k = 0; k < blocks; k++) {
            double e = 0;
            for (int i = k * step, to = Math.min(n, i + step); i < to; i++) {
                double v = (left[i] + right[i]) * 0.5;
                e += v * v;
            }
            energy[k + 1] = energy[k] + e;
        }
        var pieces = new ArrayList<Audio>();
        int start = 0;
        while (n - start > max) {
            int end = start + max, from = Math.max(start + 1, end - max / 4), to = Math.min(end, n - max / 4);
            int first = to, last = to;   // a span shorter than a block: cut as late as it may be
            double quietest = Double.POSITIVE_INFINITY;
            // no later than a quarter before the end, so the last piece isn't a scrap of a word to hear on its own;
            // on block edges, over 100 ms around each
            for (int k = (from + step - 1) / step; k * step <= to; k++) {
                int a = Math.max(0, k - half), b = Math.min(blocks, k + half), c = k * step;
                double mean = (energy[b] - energy[a]) / (Math.min(n, b * step) - a * step);
                if (mean < quietest) { quietest = mean; first = last = c; }
                else if (mean == quietest && last == c - step) last = c;   // the same silence goes on
            }
            int cut = first + (last - first) / 2;   // in the middle of a silence, away from the words either side
            pieces.add(slice(start, cut));
            start = cut;
        }
        pieces.add(slice(start, n));
        return List.copyOf(pieces);
    }

    private Audio slice(int from, int to) {
        return new Audio(Arrays.copyOfRange(left, from, to), Arrays.copyOfRange(right, from, to), sampleRate);
    }

    /** The two sides mixed down to one channel. */
    public float[] mono() {
        float[] m = new float[left.length];
        for (int i = 0; i < m.length; i++) m[i] = (left[i] + right[i]) * 0.5f;
        return m;
    }

    /** This audio at another sample rate (band-limited, so downsampling doesn't alias). */
    public Audio resample(int rate) {
        if (rate == sampleRate) return this;
        return new Audio(resample(left, sampleRate, rate), resample(right, sampleRate, rate), rate);
    }

    /**
     * Resamples one channel with a Hann-windowed sinc filter, cut off just below the lower of the two Nyquist
     * frequencies. Good enough for speech and music going into a model; not a mastering-grade converter.
     */
    public static float[] resample(float[] x, int from, int to) {
        if (from <= 0 || to <= 0) throw new IllegalArgumentException("sample rates must be positive: " + from + " -> " + to);
        if (from == to) return x.clone();
        // Output sample i sits at input position i * m / l. Its fractional part takes only l values (the phases), so
        // the filter is computed once per phase.
        int g = gcd(from, to), l = to / g, m = from / g;
        int n = Math.toIntExact(Math.min((long) x.length * l / m, Integer.MAX_VALUE));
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

    public void writeWav(File f) throws IOException {
        try (var out = new FileOutputStream(f)) { out.write(wav()); }
    }

    /**
     * The audio as a WAV file's bytes: 16-bit PCM, stereo, at its own sample rate (what {@link #writeWav} writes), as
     * fornax-api's {@code Wav} writes every WAV, so a Fornax4j Server's speech and an in-process speaker's are the same.
     */
    public byte[] wav() { return Wav.write(sampleRate, left, right); }

    /**
     * Reads a WAV file: 8, 16, 24 or 32-bit integer PCM or 32/64-bit float, any number of channels (a mono file plays
     * on both sides; beyond two, the first two are kept).
     */
    public static Audio readWav(File f) throws IOException {
        return readWav(Files.readAllBytes(f.toPath()));
    }

    /** Reads a WAV file's bytes; see {@link #readWav(File)}. A file cut short is an IOException too. */
    public static Audio readWav(byte[] bytes) throws IOException {
        try {
            return parseWav(bytes);
        } catch (IndexOutOfBoundsException e) {
            throw new IOException("truncated WAV file", e);
        }
    }

    private static Audio parseWav(byte[] bytes) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 12 || b.getInt(0) != 0x46464952 || b.getInt(8) != 0x45564157) throw new IOException("not a WAV file");
        int format = 0, channels = 0, rate = 0, bits = 0, pos = 12;
        while (pos + 8 <= bytes.length) {
            int id = b.getInt(pos), size = b.getInt(pos + 4), body = pos + 8;
            if (id == 0x20746d66) {                              // "fmt "
                format = b.getShort(body) & 0xffff;
                channels = b.getShort(body + 2) & 0xffff;
                rate = b.getInt(body + 4);
                bits = b.getShort(body + 14) & 0xffff;
                if (format == 0xfffe && size >= 26) format = b.getShort(body + 24) & 0xffff;  // WAVE_FORMAT_EXTENSIBLE
            } else if (id == 0x61746164) {                       // "data"
                if (channels == 0) throw new IOException("WAV data before its format chunk");
                int len = Math.min(size < 0 ? Integer.MAX_VALUE : size, bytes.length - body);
                return decode(b, body, len, format, channels, rate, bits);
            }
            if (size < 0) break;
            long next = (long) body + size + (size & 1);
            if (next > bytes.length) break;
            pos = (int) next;
        }
        throw new IOException("WAV file has no data chunk");
    }

    private static Audio decode(ByteBuffer b, int off, int len, int format, int channels, int rate, int bits) throws IOException {
        boolean isFloat = format == 3;
        if (!(format == 1 || isFloat) || (isFloat && bits != 32 && bits != 64) || (!isFloat && (bits < 8 || bits > 32 || bits % 8 != 0)))
            throw new IOException("unsupported WAV encoding: format " + format + ", " + bits + " bits");
        int bytesPer = bits / 8, frame = bytesPer * channels, n = len / frame;
        float[] l = new float[n], r = new float[n];
        for (int i = 0; i < n; i++) {
            int p = off + i * frame;
            l[i] = sample(b, p, bits, isFloat);
            r[i] = channels > 1 ? sample(b, p + bytesPer, bits, isFloat) : l[i];
        }
        try {
            requireSound(l);
            requireSound(r);
        } catch (IllegalArgumentException e) { throw new IOException(e.getMessage()); }
        return new Audio(l, r, rate);
    }

    /** The most samples an array holds, on any JVM. */
    private static final int MAX_LENGTH = Integer.MAX_VALUE - 8;

    private static float sample(ByteBuffer b, int p, int bits, boolean isFloat) {
        if (isFloat) return bits == 32 ? b.getFloat(p) : (float) b.getDouble(p);
        return switch (bits) {
            case 8 -> ((b.get(p) & 0xff) - 128) / 128f;
            case 16 -> Wav.sample16(b.getShort(p));
            case 24 -> ((b.get(p) & 0xff) | (b.get(p + 1) & 0xff) << 8 | b.get(p + 2) << 16) / 8388608f;
            default -> b.getInt(p) / 2147483648f;
        };
    }
}
