package org.fornax4j;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;

/**
 * A grey image's levels as they are stored, for the engines that take an image's pixels (fornax-sd's, fornax-onnx's
 * vision models). Not {@code getRGB}: ImageIO reads a greyscale PNG as linear grey, and {@code getRGB} converts that to
 * sRGB (100 becomes 168), which would brighten what the model sees compared with the engine's own reader.
 */
public final class GreyLevels {
    private GreyLevels() {}

    /**
     * The image's grey levels as 8 bits, row by row (16-bit ones keep the high byte, as stb_image does), or null for an
     * image that isn't grey.
     */
    public static byte[] of(BufferedImage img) {
        if (img.getColorModel().getColorSpace().getType() != ColorSpace.TYPE_GRAY) return null;
        int bits = img.getColorModel().getComponentSize(0), w = img.getWidth(), h = img.getHeight();
        var raster = img.getRaster();
        byte[] px = new byte[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int s = raster.getSample(x, y, 0);
                px[y * w + x] = (byte) (bits >= 8 ? s >> (bits - 8) : s * 255 / ((1 << bits) - 1));
            }
        return px;
    }

    /**
     * The image as interleaved RGB rows, three bytes a pixel, alpha dropped: a grey image's levels ({@link #of}) in all
     * three channels, any other image's through {@code getRGB}. What both engines' image inputs start from, so a grey
     * picture reaches each model as it reaches the other.
     */
    public static byte[] rgb(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        byte[] out = new byte[Math.multiplyExact(Math.multiplyExact(w, h), 3)];
        byte[] levels = of(img);
        if (levels != null) {
            for (int i = 0, o = 0; i < levels.length; i++, o += 3) out[o] = out[o + 1] = out[o + 2] = levels[i];
            return out;
        }
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0, o = y * w * 3; x < w; x++, o += 3) {
                int p = row[x];
                out[o] = (byte) (p >> 16);
                out[o + 1] = (byte) (p >> 8);
                out[o + 2] = (byte) p;
            }
        }
        return out;
    }
}
