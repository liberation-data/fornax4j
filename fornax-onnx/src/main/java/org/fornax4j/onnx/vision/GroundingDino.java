package org.fornax4j.onnx.vision;

import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.fornax4j.Worker;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.onnx.OnnxModel;
import org.fornax4j.onnx.OrtSession;
import org.fornax4j.onnx.Tensor;
import org.fornax4j.onnx.WordPiece;

/**
 * Open-vocabulary detection with Grounding DINO (tiny, as onnx-community exports it): an image and the names of what to
 * look for in, a box for each thing found out, with its label and score.
 *
 * <p>Preprocessing is Hugging Face's GroundingDinoImageProcessor's, matched exactly: resized to 800 by 800 (Pillow's
 * bilinear), scaled to 0..1, normalised with ImageNet's mean and standard deviation. Each label is its own prompt,
 * {@code "swimming pool."}, tokenized with BERT's uncased WordPiece, which is the model's text encoder's: one run per
 * label (see {@link #detect}). Each of the 900 queries' boxes is scored for the label as the highest sigmoid over its
 * tokens; those above the threshold are kept, and overlapping boxes of a label are reduced to the best (non-maximum
 * suppression).
 */
public final class GroundingDino implements AutoCloseable {

    /**
     * How detections are chosen. The defaults are Hugging Face's post-processing (a score threshold) with only per-label
     * non-maximum suppression and a cap added, which that has none of: the extra filters are off until asked for, as a
     * general caller expects.
     *
     * @param threshold       the lowest score kept, for a label without one of its own
     * @param nmsIou          boxes of one label that overlap more than this are reduced to the best
     * @param maxDetections   at most this many, best first
     * @param labelThresholds a label's own lowest score: Grounding DINO is surer of some words than others (on aerial
     *                        photos, "tree" and "swimming pool" are found well at 0.3, while "trampoline" and "shed"
     *                        are mostly wrong below 0.4)
     * @param maxBoxShare     a box covering more than this share of the image is dropped (1 keeps all): on aerial
     *                        crops, a near-whole-image box is the model's guess, not a thing, and its area would be the
     *                        whole crop's
     * @param crossLabelIou   where boxes of different labels overlap more than this, only the best is kept (above 1
     *                        never): the same roof found as "roof" and as "shed" is one thing
     */
    public record Options(float threshold, float nmsIou, int maxDetections, Map<String, Float> labelThresholds,
                          float maxBoxShare, float crossLabelIou) {
        public Options {
            var keys = new java.util.HashMap<String, Float>();   // as threshold(label) looks them up
            labelThresholds.forEach((k, v) -> keys.put(k.strip().toLowerCase(Locale.ROOT), v));
            labelThresholds = Map.copyOf(keys);
            if (maxDetections < 1) throw new IllegalArgumentException("maxDetections is at least 1");
            if (!(maxBoxShare > 0 && maxBoxShare <= 1)) throw new IllegalArgumentException("maxBoxShare is a share: 0 < it <= 1");
        }

        /** Without the extra filters. */
        public Options(float threshold, float nmsIou, int maxDetections) {
            this(threshold, nmsIou, maxDetections, Map.of(), 1f, 2f);
        }

        /** A score of 0.3, boxes of a label merged above 0.5 overlap, at most 100; no other filter. */
        public static Options defaults() {
            return new Options(0.3f, 0.5f, 100);
        }

        public Options withLabelThreshold(String label, float min) {
            var m = new java.util.HashMap<>(labelThresholds);
            m.put(label.strip().toLowerCase(Locale.ROOT), min);
            return new Options(threshold, nmsIou, maxDetections, m, maxBoxShare, crossLabelIou);
        }

        public Options withMaxBoxShare(float share) {
            return new Options(threshold, nmsIou, maxDetections, labelThresholds, share, crossLabelIou);
        }

        public Options withCrossLabelIou(float iou) {
            return new Options(threshold, nmsIou, maxDetections, labelThresholds, maxBoxShare, iou);
        }

        /** The lowest score kept for {@code label}. */
        public float threshold(String label) {
            return labelThresholds.getOrDefault(label.strip().toLowerCase(Locale.ROOT), threshold);
        }
    }

    static final int SIDE = 800, MAX_TEXT = 256;

    private final OnnxModel model;
    private final WordPiece tokenizer;
    private final String title;
    private final long dot;

    /** Grounding DINO from the catalogue, its files checked against their pins: {@link VisionWeights#GROUNDING_DINO_TINY}. */
    public static GroundingDino open(VisionWeights weights, OrtSession.Options options) {
        if (weights.set().kind() != ModelSet.Kind.DETECTION) throw new IllegalArgumentException(weights.title() + " isn't a detector");
        var tokenizer = weights.tokenizer();
        return new GroundingDino(OnnxModel.open(weights.source("model"), options), tokenizer, weights.title());
    }

    /**
     * A catalogue detection set opened from its files where they were found, each by its role ({@code model},
     * {@code tokenizer}) and checked against the catalogue's pin: for a provider that finds a set through its own hub,
     * which may not be the default Hugging Face cache {@link #open(VisionWeights, OrtSession.Options)} reads.
     */
    public static GroundingDino open(ModelSet set, Function<String, Path> files, OrtSession.Options options) {
        return open(set, files, options, Worker.Options.DEFAULT);
    }

    /**
     * {@link #open(ModelSet, Function, OrtSession.Options)}, its session's worker, where {@code fornax.isolation} asks
     * for one, started with {@code worker}: a runtime's, which gives it the runtime's environment (#1273).
     */
    public static GroundingDino open(ModelSet set, Function<String, Path> files, OrtSession.Options options,
            Worker.Options worker) {
        if (set.kind() != ModelSet.Kind.DETECTION) throw new IllegalArgumentException(set.title() + " isn't a detector");
        var tokenizer = VisionWeights.tokenizer(set, files);
        return new GroundingDino(OnnxModel.open(VisionWeights.source(set, "model", files), options, worker), tokenizer,
                set.title());
    }

    /** A model and its tokenizer opened by the caller; {@code title} names it to people. */
    public GroundingDino(OnnxModel model, WordPiece tokenizer, String title) {
        this.model = model;
        this.tokenizer = tokenizer;
        this.title = title;
        long[] ids = tokenizer.encode(".").ids();
        if (ids.length != 3) throw new IllegalArgumentException("the tokenizer doesn't make '.' one token");
        this.dot = ids[1];
    }

    /** The model's name, from what was loaded: {@code "Grounding DINO tiny"}. */
    public String title() {
        return title;
    }

    /** The prompt's token ids, and for each label the token positions that are its words. */
    record Prompt(WordPiece.Encoding encoding, int[][] spans) {}

    Prompt prompt(List<String> labels) {
        if (labels.isEmpty()) throw new IllegalArgumentException("no labels to look for");
        var text = new StringBuilder();
        for (String l : labels) {
            String clean = l.strip().toLowerCase(Locale.ROOT);
            if (clean.isEmpty() || clean.contains(".")) throw new IllegalArgumentException("a label is empty or has a '.'");
            text.append(clean).append(". ");
        }
        var enc = tokenizer.encode(text.toString().strip());
        long[] ids = enc.ids();
        if (ids.length > MAX_TEXT) throw new IllegalArgumentException("the labels are longer than the model reads");
        int[][] spans = new int[labels.size()][];
        int label = 0, start = 1;
        for (int i = 1; i < ids.length - 1 && label < spans.length; i++) {
            if (ids[i] == dot) {
                // a label of only what BERT's normaliser drops (a zero-width space) has no token to score
                if (i == start) throw new IllegalArgumentException("a label has no word the tokenizer keeps");
                spans[label++] = range(start, i);
                start = i + 1;
            }
        }
        if (label != spans.length) throw new IllegalArgumentException("the labels didn't tokenize as one span each");
        return new Prompt(enc, spans);
    }

    private static int[] range(int from, int to) {
        int[] r = new int[to - from];
        for (int i = 0; i < r.length; i++) r[i] = from + i;
        return r;
    }

    /**
     * Finds {@code labels} in {@code image}. Boxes are in the image's own pixels.
     *
     * <p>One model run per label: in this export only a prompt's first phrase is scored as the model was trained (its
     * later phrases score near zero, whatever is in the picture), so each label is asked on its own, with the image
     * prepared once. A query's score for a label is the highest sigmoid over the label's tokens.
     */
    public List<Detection> detect(Rgb image, List<String> labels, Options options) {
        if (labels.isEmpty()) throw new IllegalArgumentException("no labels to look for");
        var prompts = labels.stream().map(l -> prompt(List.of(l))).toList();   // checks every label before any run
        var found = new ArrayList<Detection>();
        try (var arena = Arena.ofConfined()) {
            Tensor[] pixels = pixels(image, arena);
            for (int l = 0; l < labels.size(); l++) {
                var prompt = prompts.get(l);
                float[] logits, boxes;
                try (var runArena = Arena.ofConfined()) {
                    var out = run(pixels, prompt.encoding(), runArena);
                    logits = out.get("logits").floats();
                    boxes = out.get("pred_boxes").floats();
                }
                int queries = boxes.length / 4, width = logits.length / queries;
                float min = options.threshold(labels.get(l));
                for (int q = 0; q < queries; q++) {
                    float s = 0;
                    for (int t : prompt.spans()[0]) s = Math.max(s, sigmoid(logits[q * width + t]));
                    if (s < min) continue;
                    float cx = boxes[q * 4], cy = boxes[q * 4 + 1], w = boxes[q * 4 + 2], h = boxes[q * 4 + 3];
                    var box = new Box((cx - w / 2) * image.width(), (cy - h / 2) * image.height(),
                            (cx + w / 2) * image.width(), (cy + h / 2) * image.height()).clip(image.width(), image.height());
                    if (box.area() > options.maxBoxShare() * image.width() * image.height()) continue;
                    found.add(new Detection(labels.get(l), s, box));
                }
            }
        }
        return nms(found, options);
    }

    /** The image as the model's {@code pixel_values} and {@code pixel_mask}: prepared once, for every prompt's run. */
    private static Tensor[] pixels(Rgb image, Arena arena) {
        float[] values = image.resize(SIDE, SIDE).normalised(Rgb.IMAGENET_MEAN, Rgb.IMAGENET_STD);
        long[] mask = new long[SIDE * SIDE];
        Arrays.fill(mask, 1);
        return new Tensor[] {Tensor.ofFloats(arena, values, 1, 3, SIDE, SIDE), Tensor.ofLongs(arena, mask, 1, SIDE, SIDE)};
    }

    /** One run of the model: the image's tensors from {@link #pixels} and one prompt's tokens. */
    private Map<String, Tensor> run(Tensor[] pixels, WordPiece.Encoding enc, Arena arena) {
        long[] ids = enc.ids();
        return model.run(Map.of(
                "pixel_values", pixels[0],
                "pixel_mask", pixels[1],
                "input_ids", Tensor.ofLongs(arena, ids, 1, ids.length),
                "attention_mask", Tensor.ofLongs(arena, enc.attentionMask(), 1, ids.length),
                "token_type_ids", Tensor.ofLongs(arena, enc.typeIds(), 1, ids.length)), arena);
    }

    /**
     * Per label, the best of each group of boxes that overlap more than {@code nmsIou}; across labels, the best of those
     * that overlap more than {@code crossLabelIou}; best first, capped.
     */
    static List<Detection> nms(List<Detection> found, Options options) {
        var sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparingDouble(Detection::score).reversed());
        var kept = new ArrayList<Detection>();
        for (var d : sorted) {
            boolean overlaps = false;
            for (var k : kept) {
                float iou = k.box().iou(d.box());
                if (k.label().equals(d.label()) ? iou > options.nmsIou() : iou > options.crossLabelIou()) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) kept.add(d);
            if (kept.size() == options.maxDetections()) break;
        }
        return List.copyOf(kept);
    }

    /**
     * The best sigmoid over the 900 queries, for each token of {@code text} as one prompt (with its [CLS] and [SEP]):
     * how the model scores each word. For the test that pins which phrases this export scores.
     */
    float[] tokenScores(Rgb image, String text) {
        var enc = tokenizer.encode(text);
        long[] ids = enc.ids();
        try (var arena = Arena.ofConfined()) {
            var out = run(pixels(image, arena), enc, arena);
            float[] logits = out.get("logits").floats();
            int queries = (int) out.get("pred_boxes").shape()[1], width = logits.length / queries;
            float[] best = new float[ids.length];
            for (int t = 0; t < ids.length; t++) {
                for (int q = 0; q < queries; q++) best[t] = Math.max(best[t], sigmoid(logits[q * width + t]));
            }
            return best;
        }
    }

    static float sigmoid(float x) {
        return (float) (1 / (1 + Math.exp(-x)));
    }

    @Override
    public void close() {
        model.close();
    }
}
