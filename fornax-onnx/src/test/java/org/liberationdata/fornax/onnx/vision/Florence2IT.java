package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.NativeLibrary;
import org.liberationdata.fornax.onnx.OrtSession;

/**
 * {@link Florence2} against transformers' own Florence-2 on the same weights, fp32 on the CPU (florence2/reference.json,
 * from scripts/florence2-reference.py): on {@link SyntheticScene}, the website's splash photo and its share card (which
 * has text), the pixels, the vision encoder's features, and for every task the generated token ids, which must be the
 * same, and the answer read from them, boxes within a pixel. The greedy and 3-beam runs of {@code <OD>} and
 * {@code <CAPTION>}, and the generation config's 3 beams for the rest.
 *
 * <p>ONNX Runtime runs on 8 threads, as the test declares to heavy-lock. Needs ONNX Runtime and the model at its pinned
 * commit; skips without them, or fails without ONNX Runtime under {@code -Pfornax.onnx.require=true}. With
 * {@code -Pfornax.vision.ref=DIR}, where the script's {@code --full DIR} put them, the whole pixel and feature tensors
 * are compared too, not only the reference's sample of them. It draws the scene to fornax-onnx/build/florence2/scene.png
 * first, for the script.
 */
class Florence2IT {

    static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    static final Path SCENE = Path.of("build/florence2/scene.png");

    static Florence2 florence;
    static Map<String, Object> reference;
    static final Map<String, Rgb> IMAGES = new LinkedHashMap<>();

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void load() throws Exception {
        Rgb scene = SyntheticScene.draw();
        Files.createDirectories(SCENE.getParent());
        javax.imageio.ImageIO.write(image(scene), "png", SCENE.toFile());
        boolean ort = NativeLibrary.locate("onnxruntime").isPresent();
        if (!ort && Boolean.getBoolean("fornax.onnx.require")) throw new AssertionError("ONNX Runtime is required here but wasn't found");
        assumeTrue(ort, "no ONNX Runtime: -Pfornax.onnx.library");
        assumeTrue(VisionWeights.FLORENCE_2_BASE.downloaded(), "not downloaded: " + VisionWeights.FLORENCE_2_BASE.downloadCommand());
        reference = (Map<String, Object>) Json.parse(resource("/florence2/reference.json"));
        IMAGES.put("scene", scene);
        IMAGES.put("splash", Rgb.read(ROOT.resolve("website/src/assets/splash.jpg"), Rgb.Limits.standard()));
        IMAGES.put("share-card", Rgb.read(ROOT.resolve("website/src/assets/share-card.jpg"), Rgb.Limits.standard()));
        long start = System.nanoTime();
        florence = Florence2.open(VisionWeights.FLORENCE_2_BASE, new OrtSession.Options(8));
        System.out.printf("opened %s in %.1f s%n", florence.title(), (System.nanoTime() - start) / 1e9);
    }

    @AfterAll
    static void close() {
        if (florence != null) florence.close();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> images() {
        return (List<Map<String, Object>>) reference.get("images");
    }

    /** The reference's pixels came from the same image: decoded (or drawn) to the same bytes here. */
    @Test
    void theImagesAreTheReferences() throws Exception {
        for (var image : images()) {
            Rgb rgb = IMAGES.get((String) image.get("name"));
            assertEquals(image.get("rgbSha256"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rgb.rgb())),
                    image.get("name") + " decodes to other pixels than the reference's");
            assertEquals(((Number) image.get("width")).intValue(), rgb.width());
        }
    }

    @Test
    void theModelIsNamedFromTheCatalogue() {
        assertEquals("Florence-2 base", florence.title());
    }

    /**
     * Pillow's bicubic resize and the normalisation, as the processor's Pillow backend does them: the same to the last
     * bit is the aim; one 8-bit step over the smallest deviation (what a rounding difference in the resize gives) is
     * allowed, as {@link RgbReferenceIT} allows it, and counted.
     */
    @Test
    void thePixelsAreTheProcessors() throws Exception {
        for (var image : images()) {
            String name = (String) image.get("name");
            float[] ours = florence.pixels(IMAGES.get(name));
            var d = compare(ours, sampled(image, "pixels"), full(name, "pixels"));
            System.out.printf("%s pixels: max |diff| %.3g, %d of %d differ%n", name, d.max(), d.differing(), d.compared());
            assertTrue(d.max() <= 1.0 / 255 / 0.224 + 1e-5, name + ": pixels differ by " + d.max());
        }
    }

    /**
     * The vision encoder's 577 features against transformers', from our own pixels. ONNX Runtime and PyTorch add up
     * fp32 products in different orders, through 13 layers of attention and a final layer norm, so the features differ
     * in their last bits, about 1e-6 of their scale (a few units); 1e-3 absolute leaves room for that and for a pixel
     * a rounding step off, and is far below what a wrong normalisation or resize would give (0.1 and more).
     */
    @Test
    void theVisionFeaturesAreTransformers() throws Exception {
        for (var image : images()) {
            String name = (String) image.get("name");
            long start = System.nanoTime();
            float[] ours = florence.imageFeatures(IMAGES.get(name));
            double seconds = (System.nanoTime() - start) / 1e9;
            var d = compare(ours, sampled(image, "features"), full(name, "features"));
            System.out.printf("%s features: max |diff| %.3g over %d values, largest |value| %.3g; %.2f s (transformers %.2f s)%n",
                    name, d.max(), d.compared(), d.largest(), seconds, ((Number) image.get("visionSeconds")).doubleValue());
            assertEquals(577 * 768, ours.length);
            assertTrue(d.max() <= 1e-3, name + ": features differ by " + d.max());
        }
    }

    /**
     * Every reference run: the prompt's ids, the generated ids exactly, the text, and the answer. A difference is
     * reported with the step where it starts and both tokens' logits there, before the test fails.
     */
    @Test
    @SuppressWarnings("unchecked")
    void theTokensAndAnswersAreTransformers() {
        var failures = new ArrayList<String>();
        for (var image : images()) {
            String name = (String) image.get("name");
            Rgb rgb = IMAGES.get(name);
            for (var run : (List<Map<String, Object>>) image.get("runs")) {
                var task = task((String) run.get("task"));
                int beams = ((Number) run.get("beams")).intValue();
                String what = name + " " + task.token() + " beams=" + beams;
                assertEquals(longs(run.get("prompt")).length, florence.prompt(task).length, what + ": prompt length");
                assertTrue(Arrays.equals(longs(run.get("prompt")), florence.prompt(task)), what + ": the prompt's ids");
                long start = System.nanoTime();
                var result = florence.run(rgb, task, new Florence2.Options(beams, ((Number) run.get("maxNewTokens")).intValue()));
                double seconds = (System.nanoTime() - start) / 1e9;
                long[] expected = longs(run.get("ids"));
                boolean same = Arrays.equals(expected, result.ids());
                System.out.printf("%s: %d tokens %s in %.2f s (transformers %.2f s): %s%n", what, result.ids().length,
                        same ? "equal" : "DIFFER", seconds, ((Number) run.get("seconds")).doubleValue(), result.text());
                if (!same) {
                    failures.add(what + ": " + firstDifference(rgb, task, expected, result.ids()));
                    continue;
                }
                assertEquals(run.get("text"), result.text(), what + ": text");
                String error = Florence2Test.sameAnswer(task, run.get("answer"), result.answer(), 1f);
                if (error != null) failures.add(what + ": " + error);
                else System.out.printf("  answer %s, largest box error %.1f px%n", result.answer(),
                        Florence2Test.largestError(task, run.get("answer"), result.answer()));
            }
        }
        failures.forEach(System.out::println);
        assertEquals(List.of(), failures);
    }

    /** Where two sequences part, and the logits of both tokens there (greedy's view: the same prefix fed in). */
    static String firstDifference(Rgb image, Florence2.Task task, long[] expected, long[] got) {
        int at = 0;
        while (at < expected.length && at < got.length && expected[at] == got[at]) at++;
        if (at == expected.length || at == got.length) return "one is a prefix of the other, parting at step " + at;
        float[] logits = florence.logitsAfter(image, task, Arrays.copyOf(expected, at));
        int[] order = Florence2Search.topK(logits, 5);
        var top = new StringBuilder();
        for (int i : order) top.append(String.format(" %d:%.4f", i, logits[i]));
        return String.format("step %d: transformers %d (logit %.4f), here %d (logit %.4f); top 5 here:%s",
                at, expected[at], logits[(int) expected[at]], got[at], logits[(int) got[at]], top);
    }

    static Florence2.Task task(String token) {
        for (var t : Florence2.Task.values()) if (t.token().equals(token)) return t;
        throw new IllegalArgumentException(token);
    }

    // ---- comparing tensors

    record Difference(double max, long differing, long compared, double largest) {}

    /** Ours against the reference's whole tensor if there is one, else against its sample. */
    static Difference compare(float[] ours, Map<String, Object> sample, float[] full) {
        double max = 0, largest = 0;
        long differing = 0, compared = 0;
        int stride = ((Number) sample.get("stride")).intValue();
        List<?> values = (List<?>) sample.get("values");
        int n = full != null ? full.length : values.size();
        for (int i = 0; i < n; i++) {
            int at = full != null ? i : i * stride;
            double expected = full != null ? full[i] : ((Number) values.get(i)).doubleValue();
            // the sample's values are written to 7 significant digits
            double d = Math.abs(ours[at] - expected), slack = full != null ? 0 : Math.abs(expected) * 5e-7;
            max = Math.max(max, Math.max(0, d - slack));
            largest = Math.max(largest, Math.abs(expected));
            if (d > slack) differing++;
            compared++;
        }
        assertEquals(full != null ? full.length : (ours.length + stride - 1) / stride, n, "the reference's size");
        return new Difference(max, differing, compared, largest);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> sampled(Map<String, Object> image, String what) {
        return (Map<String, Object>) image.get(what);
    }

    /** {@code <name>.florence2.<what>.f32} in -Pfornax.vision.ref's directory, if it is given and has one. */
    static float[] full(String name, String what) throws Exception {
        String dir = System.getProperty("fornax.vision.ref");
        if (dir == null) return null;
        Path f = Path.of(dir).resolve(name + ".florence2." + what + ".f32");
        return Files.exists(f) ? RgbReferenceIT.floats(f) : null;
    }

    static long[] longs(Object list) {
        return ((List<?>) list).stream().mapToLong(o -> ((Number) o).longValue()).toArray();
    }

    static String resource(String name) throws IOException {
        try (InputStream in = Florence2IT.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static java.awt.image.BufferedImage image(Rgb rgb) {
        var img = new java.awt.image.BufferedImage(rgb.width(), rgb.height(), java.awt.image.BufferedImage.TYPE_INT_RGB);
        byte[] p = rgb.rgb();
        for (int y = 0; y < rgb.height(); y++) {
            for (int x = 0; x < rgb.width(); x++) {
                int i = (y * rgb.width() + x) * 3;
                img.setRGB(x, y, (p[i] & 0xff) << 16 | (p[i + 1] & 0xff) << 8 | (p[i + 2] & 0xff));
            }
        }
        return img;
    }
}
