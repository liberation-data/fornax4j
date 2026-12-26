package org.fornax4j.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.fornax4j.Models;
import org.junit.jupiter.api.Test;

/**
 * {@link Rgb}'s resize and normalisation against Hugging Face's GroundingDinoImageProcessor (transformers 4.57.3,
 * Pillow 12.3): the reference tensors are in the directory {@code -Pfornax.vision.ref} names, each image beside that
 * directory, in its parent; skips without it. The images are aerial photos that stay on the machine they were made
 * on, so this test has no data of its own.
 */
@Models({})
class RgbReferenceIT {

    @Test
    void groundingDinoPixelsMatchHuggingFaces() throws Exception {
        String dir = System.getProperty("fornax.vision.ref");
        assumeTrue(dir != null, "no -Pfornax.vision.ref");
        Path ref = Path.of(dir).toAbsolutePath();   // a bare name has no parent of its own
        int checked = 0;
        try (var files = Files.list(ref)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".gdino.pixels.f32")).toList()) {
                String name = f.getFileName().toString().replace(".gdino.pixels.f32", "");
                Path png = ref.getParent().resolve(name + ".png");
                float[] expected = floats(f);
                float[] ours = Rgb.read(png, Rgb.Limits.standard()).resize(800, 800).normalised(Rgb.IMAGENET_MEAN, Rgb.IMAGENET_STD);
                double max = 0;
                long off = 0;
                for (int i = 0; i < ours.length; i++) {
                    double d = Math.abs(ours[i] - expected[i]);
                    max = Math.max(max, d);
                    if (d > 1e-4) off++;
                }
                System.out.printf("%s: max |diff| %.6f, values off by more than 1e-4: %d of %d%n", name, max, off, ours.length);
                // one 8-bit step, over the smallest std: what a rounding difference in the resize would give
                assertTrue(max <= 1.0 / 255 / 0.224 + 1e-5, name + ": max difference " + max);
                checked++;
            }
        }
        assumeTrue(checked > 0, "no reference tensors in " + ref);
    }

    static float[] floats(Path f) throws Exception {
        var b = ByteBuffer.wrap(Files.readAllBytes(f)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] out = new float[b.remaining()];
        b.get(out);
        return out;
    }
}
