package org.liberationdata.fornax.studio;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;

/**
 * A clip's first frame, made the clip's size before the engine has it: the engine would crop it the same way, but scale it
 * by nearest neighbour, which aliases fine patterns.
 */
final class Keyframe {
    /** Below this a side has too little in it for a clip. */
    static final int MIN_SIDE = 64;
    /** Longer than this, and most of what is in the picture would be cut off, whatever the clip's shape. */
    static final double MAX_RATIO = 2.4;

    private Keyframe() {}

    /** Cropped about its centre to the shape of width x height, and scaled to it; what is transparent is white. */
    static BufferedImage cover(BufferedImage img, int width, int height) {
        int w = img.getWidth(), h = img.getHeight();
        if (Math.min(w, h) < MIN_SIDE) throw new IllegalArgumentException("the first frame is too small: " + w + "x" + h
                + ", and each side is at least " + MIN_SIDE);
        if (Math.max(w, h) > MAX_RATIO * Math.min(w, h)) throw new IllegalArgumentException("the first frame is too long for its width: "
                + w + "x" + h + ", and the longer side is at most " + MAX_RATIO + " times the other. Crop it first");
        double cw = Math.min(w, (double) h * width / height), ch = Math.min(h, (double) w * height / width);
        double[][] xs = weights((w - cw) / 2, cw, w, width), ys = weights((h - ch) / 2, ch, h, height);

        // Along x first, only for the rows that y needs; then along y. A row at a time: a picture may be 64 megapixels.
        float[][] rows = new float[h][];
        var out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int done = 0;
        for (int y = 0; y < height; y++) {
            int from = (int) ys[y][0], n = ys[y].length - 1;
            for (; done < from; done++) rows[done] = null;   // no later row reaches back to it
            float[] sum = new float[width * 3];
            for (int i = 0; i < n; i++) {
                if (rows[from + i] == null) rows[from + i] = row(img, from + i, xs, width);
                float k = (float) ys[y][i + 1];
                for (int c = 0; c < sum.length; c++) sum[c] += rows[from + i][c] * k;
            }
            for (int x = 0; x < width; x++)
                out.setRGB(x, y, clamp(sum[x * 3]) << 16 | clamp(sum[x * 3 + 1]) << 8 | clamp(sum[x * 3 + 2]));
        }
        return out;
    }

    private static int clamp(float v) { return Math.max(0, Math.min(255, Math.round(v))); }

    /** A row of the picture, scaled along x: red, green and blue of each. */
    private static float[] row(BufferedImage img, int y, double[][] xs, int width) {
        int w = img.getWidth();
        int[] px = pixels(img, y);
        float[] out = new float[width * 3];
        for (int x = 0; x < width; x++) {
            int from = (int) xs[x][0];
            for (int i = 1; i < xs[x].length; i++) {
                int p = px[from + i - 1], a = p >>> 24;
                float k = (float) xs[x][i], white = 255 - a;
                out[x * 3] += k * ((p >> 16 & 255) * a / 255f + white);
                out[x * 3 + 1] += k * ((p >> 8 & 255) * a / 255f + white);
                out[x * 3 + 2] += k * ((p & 255) * a / 255f + white);
            }
        }
        return out;
    }

    /**
     * A row as ARGB. A grey one's levels as they are stored, as the engine takes them (GreyLevels):
     * getRGB takes them for linear light, and would make the picture lighter.
     */
    private static int[] pixels(BufferedImage img, int y) {
        int w = img.getWidth();
        var cm = img.getColorModel();
        if (cm.getColorSpace().getType() != ColorSpace.TYPE_GRAY) return img.getRGB(0, y, w, 1, null, 0, w);
        int[] px = img.getRaster().getSamples(0, y, w, 1, 0, (int[]) null);
        int[] alpha = cm.hasAlpha() ? img.getRaster().getSamples(0, y, w, 1, 1, (int[]) null) : null;
        int max = (1 << cm.getComponentSize(0)) - 1;
        for (int x = 0; x < w; x++) {
            int v = px[x] * 255 / max, a = alpha == null ? 255 : alpha[x] * 255 / max;
            px[x] = a << 24 | v * 0x010101;
        }
        return px;
    }

    /**
     * For each of n places, the first pixel it takes from (first), then the weight of it and of those that follow: Lanczos
     * over three places' width, or three pixels' when the picture is made larger.
     */
    private static double[][] weights(double start, double length, int size, int n) {
        double scale = length / n, reach = 3 * Math.max(1, scale);
        double[][] all = new double[n][];
        for (int i = 0; i < n; i++) {
            double centre = start + (i + 0.5) * scale - 0.5;
            int from = Math.max(0, (int) Math.ceil(centre - reach)), to = Math.min(size - 1, (int) Math.floor(centre + reach));
            double[] w = new double[to - from + 2];
            double sum = 0;
            for (int p = from; p <= to; p++) sum += w[p - from + 1] = lanczos((p - centre) / Math.max(1, scale));
            for (int k = 1; k < w.length; k++) w[k] /= sum;
            w[0] = from;
            all[i] = w;
        }
        return all;
    }

    private static double lanczos(double x) {
        if (Math.abs(x) < 1e-9) return 1;
        if (Math.abs(x) >= 3) return 0;
        double p = Math.PI * x;
        return 3 * Math.sin(p) * Math.sin(p / 3) / (p * p);
    }
}
