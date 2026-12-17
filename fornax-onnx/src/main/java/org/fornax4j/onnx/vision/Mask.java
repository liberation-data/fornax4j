package org.fornax4j.onnx.vision;

import java.util.BitSet;

/**
 * Which pixels of an image belong to something: {@code width * height} bits, row by row. With the image's ground
 * size per pixel it gives areas: {@link #squareMetres}, and how much of one mask another covers, {@link #shareCoveredBy}.
 */
public record Mask(int width, int height, BitSet pixels) {

    public Mask {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("a mask needs a width and a height");
        if ((long) width * height > Integer.MAX_VALUE) throw new IllegalArgumentException("a mask is too large to index");
        pixels = (BitSet) pixels.clone();
        if (pixels.length() > (long) width * height) throw new IllegalArgumentException("a pixel lies outside the mask");
    }

    /** Its pixels, a copy: changing it doesn't change the mask. */
    @Override
    public BitSet pixels() {
        return (BitSet) pixels.clone();
    }

    /** Whether pixel ({@code x}, {@code y}) is in it; one outside the mask is refused. */
    public boolean get(int x, int y) {
        java.util.Objects.checkIndex(x, width);
        java.util.Objects.checkIndex(y, height);
        return pixels.get(y * width + x);
    }

    /** How many pixels are in it. */
    public int count() {
        return pixels.cardinality();
    }

    /** Its area on the ground, given each pixel's side in metres: more than 0, or a wrong area would come back. */
    public double squareMetres(double metresPerPixel) {
        if (!(metresPerPixel > 0 && Double.isFinite(metresPerPixel)))
            throw new IllegalArgumentException("a pixel's side is a length: more than 0 metres");
        return count() * metresPerPixel * metresPerPixel;
    }

    /** The pixels in both. */
    public Mask and(Mask o) {
        same(o);
        var b = (BitSet) pixels.clone();
        b.and(o.pixels);
        return new Mask(width, height, b);
    }

    /** The pixels in either. */
    public Mask or(Mask o) {
        same(o);
        var b = (BitSet) pixels.clone();
        b.or(o.pixels);
        return new Mask(width, height, b);
    }

    /** The share of this mask's pixels that {@code cover} also has (0 to 1): the roof under the trees. 0 if empty. */
    public double shareCoveredBy(Mask cover) {
        same(cover);
        int n = count();
        return n == 0 ? 0 : (double) and(cover).count() / n;
    }

    /** The smallest box around its pixels, or null if it has none. */
    public Box bounds() {
        if (pixels.isEmpty()) return null;
        int x0 = width, y0 = height, x1 = -1, y1 = -1;
        for (int i = pixels.nextSetBit(0); i >= 0; i = pixels.nextSetBit(i + 1)) {
            int x = i % width, y = i / width;
            x0 = Math.min(x0, x);
            y0 = Math.min(y0, y);
            x1 = Math.max(x1, x);
            y1 = Math.max(y1, y);
        }
        return new Box(x0, y0, x1 + 1, y1 + 1);
    }

    private void same(Mask o) {
        if (o.width != width || o.height != height) throw new IllegalArgumentException("the masks are different sizes");
    }
}
