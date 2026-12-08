package org.liberationdata.fornax.internal;

import java.awt.image.BufferedImage;

/**
 * How close two pictures are, as a figure with a known scale: for comparing what one backend, or one side, draws with
 * another's, where a GPU's sums need not come out the same bit for bit from run to run.
 *
 * <p>Internal to Fornax's own modules (fornax-bench's cross-backend harness, the contract tests); it may change in any
 * release.
 */
public final class ImageAgreement {
    private ImageAgreement() {}

    /**
     * Peak signal-to-noise ratio of b against a over the 8-bit RGB channels, in dB: +Infinity for identical pixels,
     * above about 40 dB for differences nobody sees, about 30 dB for a visible but small one, and below 20 dB for a
     * different picture.
     *
     * @throws IllegalArgumentException for images of different sizes, which no figure would describe honestly
     */
    public static double psnr(BufferedImage a, BufferedImage b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight())
            throw new IllegalArgumentException("sizes differ: " + a.getWidth() + "x" + a.getHeight() + " against "
                    + b.getWidth() + "x" + b.getHeight());
        double sum = 0;
        for (int y = 0; y < a.getHeight(); y++)
            for (int x = 0; x < a.getWidth(); x++) {
                int p = a.getRGB(x, y), q = b.getRGB(x, y);
                for (int shift = 0; shift <= 16; shift += 8) {
                    int d = ((p >> shift) & 0xff) - ((q >> shift) & 0xff);
                    sum += d * d;
                }
            }
        double mse = sum / (3.0 * a.getWidth() * a.getHeight());
        return mse == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(255.0 * 255.0 / mse);
    }
}
