package org.liberationdata.fornax.onnx.vision;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.liberationdata.fornax.GreyLevels;
import org.liberationdata.fornax.internal.ExifOrientation;

/**
 * An 8-bit RGB image, row by row, three bytes a pixel: what the vision models' preprocessing starts from.
 *
 * <p>{@link #decode} checks an encoded image's size before decoding its pixels: the byte count first, then the width
 * and height its header gives, against {@link Limits}. A small file that claims a huge image is refused before memory is
 * allocated for it.
 *
 * @param width  pixels across
 * @param height pixels down
 * @param rgb    {@code width * height * 3} bytes
 */
public record Rgb(int width, int height, byte[] rgb) {

    /** The most an image may be: its encoded bytes, its width or height, and its pixels. */
    public record Limits(long maxBytes, int maxSide, long maxPixels) {
        /** 50 MB, 8192 a side, 40 megapixels: a large aerial tile, with room. */
        public static Limits standard() {
            return new Limits(50L * 1024 * 1024, 8192, 40_000_000L);
        }
    }

    /** An image over {@link Limits}, or one that can't be read. */
    public static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Refused(String message) {
            super(message);
        }
    }

    public Rgb {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("an image needs a width and a height");
        if (rgb.length != (long) width * height * 3) throw new IllegalArgumentException("the pixels don't match the size");
    }

    /** Decodes a PNG or JPEG, within {@code limits}. */
    public static Rgb decode(byte[] encoded, Limits limits) {
        return decode(encoded, limits, false);
    }

    /**
     * {@link #decode}, a JPEG whose EXIF header says it is stored turned (a phone's picture) put the way it is seen
     * ({@link ExifOrientation}), as Fornax4j Server takes the images it is sent to edit: for boxes in the pixels of the
     * picture a person sees. Hugging Face's processors don't turn it, so a reference comparison decodes with
     * {@link #decode}.
     */
    public static Rgb decodeUpright(byte[] encoded, Limits limits) {
        return decode(encoded, limits, true);
    }

    private static Rgb decode(byte[] encoded, Limits limits, boolean upright) {
        if (encoded.length > limits.maxBytes()) throw new Refused("the image is larger than allowed");
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(encoded))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new Refused("the image isn't in a format Fornax reads");
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > limits.maxSide() || h > limits.maxSide() || (long) w * h > limits.maxPixels()) {
                    throw new Refused("the image's width or height is over the limit");
                }
                var image = reader.read(0);
                return of(upright ? ExifOrientation.upright(image, ExifOrientation.of(encoded)) : image);
            } finally {
                reader.dispose();
            }
        } catch (Refused e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            // ImageIO's readers throw runtime exceptions on some corrupt files too (a BMP's negative offset)
            throw new Refused("the image can't be read");
        }
    }

    /**
     * The pixels of {@code image}, as RGB; alpha is dropped. A grey image's levels become each channel's as they are
     * ({@link GreyLevels#rgb}, as fornax-sd takes them), as Pillow's {@code convert("RGB")} makes them of 8-bit grey, not
     * through Java's colour conversion, which takes grey as linear and brightens it.
     */
    public static Rgb of(BufferedImage image) {
        return new Rgb(image.getWidth(), image.getHeight(), GreyLevels.rgb(image));
    }

    /** Pillow's resampling filters that the vision models' processors use, with the reach of each, in source pixels. */
    public enum Filter {
        /** {@code Image.BILINEAR}: a triangle; Grounding DINO's and SAM 2's processors. */
        BILINEAR(1.0) {
            @Override
            double weight(double x) {
                x = Math.abs(x);
                return x < 1.0 ? 1.0 - x : 0.0;
            }
        },
        /** {@code Image.BICUBIC}: Keys' cubic with a = -0.5, as Pillow has it; CLIP's processor, and so Florence-2's. */
        BICUBIC(2.0) {
            @Override
            double weight(double x) {
                final double a = -0.5;
                x = Math.abs(x);
                if (x < 1.0) return ((a + 2.0) * x - (a + 3.0)) * x * x + 1;
                if (x < 2.0) return (((x - 5) * x + 8) * x - 4) * a;
                return 0.0;
            }
        };

        final double support;

        Filter(double support) {
            this.support = support;
        }

        abstract double weight(double x);
    }

    /** Resized to {@code w} by {@code h} with Pillow's bilinear filter: {@link #resize(int, int, Filter)}. */
    public Rgb resize(int w, int h) {
        return resize(w, h, Filter.BILINEAR);
    }

    /**
     * Resized to {@code w} by {@code h}, as Pillow's {@code Image.resize(..., filter)} does it, which is what Hugging
     * Face's image processors call: the filter's support widens with the scale when shrinking (so it averages, rather
     * than skipping pixels), horizontal pass first, each pass rounded to 8 bits, with Pillow's 22-bit fixed-point
     * weights. Bicubic's negative lobes can overshoot; each pass clamps to 0..255, as Pillow's does.
     */
    public Rgb resize(int w, int h, Filter filter) {
        if (w == width && h == height) return this;
        byte[] horizontal = pass(rgb, width, height, w, true, filter);
        return new Rgb(w, h, pass(horizontal, w, height, h, false, filter));
    }

    private static final int PRECISION_BITS = 32 - 8 - 2;

    /** One of Pillow's two separable passes: along x ({@code across}) or along y. */
    private static byte[] pass(byte[] in, int inW, int inH, int outSize, boolean across, Filter filter) {
        int inSize = across ? inW : inH;
        double scale = (double) inSize / outSize;
        double filterScale = Math.max(scale, 1.0);
        double support = filter.support * filterScale;
        double ss = 1.0 / filterScale;   // multiplied by, not divided by the scale, as Pillow does, for its bits
        int window = (int) Math.ceil(support) * 2 + 1;
        int[] starts = new int[outSize], counts = new int[outSize];
        int[][] weights = new int[outSize][window];
        for (int o = 0; o < outSize; o++) {
            double center = (o + 0.5) * scale;
            int min = Math.max((int) (center - support + 0.5), 0);
            int max = Math.min((int) (center + support + 0.5), inSize) - min;
            double[] k = new double[max];
            double total = 0;
            for (int i = 0; i < max; i++) {
                double v = filter.weight((i + min - center + 0.5) * ss);
                k[i] = v;
                total += v;
            }
            for (int i = 0; i < max; i++) {
                double v = total != 0 ? k[i] / total : 0;
                // Pillow rounds half away from zero when it makes the fixed-point weights
                weights[o][i] = (int) (v < 0 ? -0.5 + v * (1 << PRECISION_BITS) : 0.5 + v * (1 << PRECISION_BITS));
            }
            starts[o] = min;
            counts[o] = max;
        }
        int outW = across ? outSize : inW, outH = across ? inH : outSize;
        byte[] out = new byte[outW * outH * 3];
        int half = 1 << (PRECISION_BITS - 1);
        for (int y = 0; y < outH; y++) {
            for (int x = 0; x < outW; x++) {
                int o = across ? x : y;
                for (int c = 0; c < 3; c++) {
                    long acc = half;
                    for (int i = 0; i < counts[o]; i++) {
                        int src = starts[o] + i;
                        int idx = across ? (y * inW + src) * 3 + c : (src * inW + x) * 3 + c;
                        acc += (long) (in[idx] & 0xff) * weights[o][i];
                    }
                    long v = acc >> PRECISION_BITS;
                    out[(y * outW + x) * 3 + c] = (byte) (v < 0 ? 0 : v > 255 ? 255 : v);
                }
            }
        }
        return out;
    }

    /** ImageNet's per-channel mean and standard deviation, which both vision models' processors normalise with. */
    static final float[] IMAGENET_MEAN = {0.485f, 0.456f, 0.406f}, IMAGENET_STD = {0.229f, 0.224f, 0.225f};

    /** As float CHW planes: each byte over 255, less {@code mean}, over {@code std}, per channel. */
    public float[] normalised(float[] mean, float[] std) {
        int n = width * height;
        float[] out = new float[n * 3];
        for (int i = 0; i < n; i++) {
            for (int c = 0; c < 3; c++) {
                out[c * n + i] = ((rgb[i * 3 + c] & 0xff) / 255f - mean[c]) / std[c];
            }
        }
        return out;
    }

    /** Decodes from a file, within {@code limits}. */
    public static Rgb read(java.nio.file.Path file, Limits limits) {
        try {
            long size = java.nio.file.Files.size(file);
            if (size > limits.maxBytes()) throw new Refused("the image is larger than allowed");
            return decode(java.nio.file.Files.readAllBytes(file), limits);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
