package org.fornax4j.onnx.vision;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fornax4j.Json;
import org.fornax4j.Worker;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.onnx.ByteLevelBpe;
import org.fornax4j.onnx.ElementType;
import org.fornax4j.onnx.OnnxModel;
import org.fornax4j.onnx.OrtSession;
import org.fornax4j.onnx.Tensor;
import org.fornax4j.onnx.TensorSpec;

/**
 * Florence-2 (Microsoft; base, as onnx-community exports it): one model that detects objects without being told what to
 * look for, captions an image, and reads its text, each from a task prompt ({@link Task}), its answer read into a type
 * ({@link Answer}). Checked against transformers' own Florence-2 on the same weights: the same tokens, greedy and with
 * beams, and the same answers.
 *
 * <p>Four ONNX models run in turn, as transformers' {@code generate} runs the one: the vision encoder turns the image
 * into 577 features; the token embeddings turn the task's prompt into vectors, which follow the features into the
 * text encoder; the decoder then writes the answer a token at a time, keeping its keys and values from step to step
 * (one model with and without that cache, chosen by {@code use_cache_branch}). Boxes and quadrilaterals come as
 * {@code <loc_0>}…{@code <loc_999>} tokens, thousandths of the image's width and height, read back into its pixels.
 *
 * <p>What transformers takes from the model's files, this reads from them too: the preprocessing (Pillow's bicubic
 * resize to 768 by 768, then the mean and standard deviation) from the processor's config, and the decoding (3 beams,
 * no repeated 3-gram, {@code <s>} first and {@code </s>} last) from the generation config.
 */
public final class Florence2 implements AutoCloseable {

    /** What to ask: each task is a fixed prompt, as the processor writes it, and has its kind of answer. */
    public enum Task {
        /** Objects and their category names: {@link Boxes}. */
        OD("<OD>", "Locate the objects with category name in the image."),
        /** A short caption: {@link Text}. */
        CAPTION("<CAPTION>", "What does the image describe?"),
        /** A caption of a few sentences: {@link Text}. */
        DETAILED_CAPTION("<DETAILED_CAPTION>", "Describe in detail what is shown in the image."),
        /** A paragraph: {@link Text}. */
        MORE_DETAILED_CAPTION("<MORE_DETAILED_CAPTION>", "Describe with a paragraph what is shown in the image."),
        /** Regions, each with a caption of its own: {@link Boxes}. */
        DENSE_REGION_CAPTION("<DENSE_REGION_CAPTION>", "Locate the objects in the image, with their descriptions."),
        /** The image's text, run together: {@link Text}. */
        OCR("<OCR>", "What is the text in the image?"),
        /** The image's text, line by line, each with its corners: {@link Lines}. */
        OCR_WITH_REGION("<OCR_WITH_REGION>", "What is the text in the image, with regions?");

        private final String token, prompt;

        Task(String token, String prompt) {
            this.token = token;
            this.prompt = prompt;
        }

        /** The task's name as Florence-2's processor takes it: {@code "<OD>"}. */
        public String token() {
            return token;
        }

        /** The words the model is given for it, as the processor replaces the task's name with them. */
        public String prompt() {
            return prompt;
        }
    }

    /** A task's answer, in the original image's pixels. */
    public sealed interface Answer permits Text, Boxes, Lines {}

    /** A caption, or the image's text. */
    public record Text(String text) implements Answer {}

    /** Things found: each a label (a category for {@link Task#OD}, a caption for a dense region) and its box. */
    public record Boxes(List<Labelled> boxes) implements Answer {
        public Boxes {
            boxes = List.copyOf(boxes);
        }
    }

    /**
     * A label and its box. The model may write a box's corners the wrong way round; the box has them in order, as
     * {@link Box} keeps them. No score: Florence-2 writes boxes, it doesn't score them.
     */
    public record Labelled(String label, Box box) {}

    /** Lines of text, each with its corners. */
    public record Lines(List<Line> lines) implements Answer {
        public Lines {
            lines = List.copyOf(lines);
        }
    }

    /** A line of text and its quadrilateral. */
    public record Line(String text, Quad quad) {}

    /**
     * One task's result: the generated token ids (the decoder's start token first, {@code </s>} last unless the limit
     * cut it), their text with the special tokens, and the answer read from it.
     */
    public record Result(Task task, long[] ids, String text, Answer answer) {}

    /**
     * How to decode.
     *
     * <p>Memory grows with beams times tokens, beside the models' own. The decoder keeps 36 KiB of keys and values per
     * beam per token it has written, and holds that up to four times over during a step while the beams are
     * reordered; and 36 KiB per beam per encoded position (about 600) for the image and prompt. So the generation
     * config's 3 beams at the full {@value #MAX_NEW_TOKENS} tokens need about 0.5 GB more, and 16 beams at
     * {@value #MAX_NEW_TOKENS} tokens about 2.8 GB. The catalogue's memory estimate for {@code florence-2-base} is the
     * models alone.
     *
     * @param beams       1 for greedy search, more for beam search with that many beams
     * @param maxNewTokens at most this many tokens are generated; the last is {@code </s>} if the limit is reached
     */
    public record Options(int beams, int maxNewTokens) {
        /** The most tokens the decoder's positions allow. */
        public static final int MAX_NEW_TOKENS = 1024;

        public Options {
            if (beams < 1 || beams > 16) throw new IllegalArgumentException("beams is 1 to 16");
            if (maxNewTokens < 1 || maxNewTokens > MAX_NEW_TOKENS) throw new IllegalArgumentException("maxNewTokens is 1 to " + MAX_NEW_TOKENS);
        }

        /** Greedy search: the likeliest token at each step. */
        public static Options greedy() {
            return new Options(1, MAX_NEW_TOKENS);
        }
    }

    private final OnnxModel vision, embed, encoder, decoder;
    private final ByteLevelBpe tokenizer;
    private final String title;
    private final Preprocessing preprocessing;
    private final Florence2Search.Config search;
    private final int configBeams;
    private final int layers, heads, headSize;

    /** Florence-2 from the catalogue, its files checked against their pins: {@link VisionWeights#FLORENCE_2_BASE}. */
    public static Florence2 open(VisionWeights weights, OrtSession.Options options) {
        return open(weights.set(), weights::file, options);
    }

    /**
     * Whether a catalogue set is Florence-2's: a detection set with a decoder, as Grounding DINO's, the other detection
     * sets, have none. By its parts rather than its id, so that a larger Florence-2 set in the catalogue is one too.
     */
    public static boolean isFlorence2(ModelSet set) {
        return set.kind() == ModelSet.Kind.DETECTION && set.part("decoder").isPresent();
    }

    /**
     * A catalogue Florence-2 set opened from its files where they were found, each by its role ({@code vision},
     * {@code embed}, {@code encoder}, {@code decoder}, and the {@code tokenizer}, {@code preprocessor} and
     * {@code generation} configs) and checked against the catalogue's pin: for a provider that finds a set through its
     * own hub, which may not be the default Hugging Face cache {@link #open(VisionWeights, OrtSession.Options)} reads.
     * The vision encoder is opened with {@link #visionOptions}.
     */
    public static Florence2 open(ModelSet set, Function<String, Path> files, OrtSession.Options options) {
        return open(set, files, options, Worker.Options.DEFAULT);
    }

    /**
     * {@link #open(ModelSet, Function, OrtSession.Options)}, its sessions' workers, where {@code fornax.isolation} asks
     * for them, started with {@code worker}: a runtime's, which gives them the runtime's environment (#1273).
     */
    public static Florence2 open(ModelSet set, Function<String, Path> files, OrtSession.Options options,
            Worker.Options worker) {
        if (!isFlorence2(set)) throw new IllegalArgumentException(set.title() + " isn't Florence-2");
        var tokenizer = ByteLevelBpe.fromTokenizerJson(VisionWeights.text(set, "tokenizer", files));
        String preprocessor = VisionWeights.text(set, "preprocessor", files), generation = VisionWeights.text(set, "generation", files);
        var opened = new ArrayList<OnnxModel>();
        try {
            opened.add(OnnxModel.open(VisionWeights.source(set, "vision", files), visionOptions(options), worker));
            for (String role : List.of("embed", "encoder", "decoder"))
                opened.add(OnnxModel.open(VisionWeights.source(set, role, files), options, worker));
            return new Florence2(opened.get(0), opened.get(1), opened.get(2), opened.get(3), tokenizer, preprocessor,
                    generation, set.title());
        } catch (RuntimeException | Error e) {
            opened.forEach(OnnxModel::close);
            throw e;
        }
    }

    /** The depths of DaViT's four stages in Florence-2 base: blocks per stage, each with one channel attention. */
    private static final int[] STAGE_DEPTHS = {1, 1, 9, 1};

    /**
     * {@code options} for onnx-community's vision encoder, with its channel attentions' scales set for a 768-pixel
     * image. Each of DaViT's channel attentions scales its queries by one over the square root of its stage's token
     * count, which transformers computes from the input; the export traced it at 224 pixels and baked in that number
     * (1/56 in the first stage where 768 pixels needs 1/192), so as exported the features are far from transformers'
     * (cosine similarity down to 0.44 per token). The scales are initializers named for their nodes, so ORT replaces
     * them as the session is made. The stage's side is the image's over 4, then halved at each stage after.
     */
    public static OrtSession.Options visionOptions(OrtSession.Options options) {
        var scales = new LinkedHashMap<String, OrtSession.Initializer>();
        for (int stage = 0; stage < STAGE_DEPTHS.length; stage++) {
            int side = Preprocessing.SIDE / (4 << stage);
            var scale = OrtSession.Initializer.scalar((float) (1 / Math.sqrt((double) side * side)));
            for (int block = 0; block < STAGE_DEPTHS[stage]; block++) {
                scales.put("/blocks." + stage + "/blocks." + stage + "." + block + "/channel_block/channel_attn/fn/Constant_6_output_0", scale);
            }
        }
        return options.withInitializers(scales);
    }

    /**
     * Models and a tokenizer opened by the caller, with the processor's and generation's configs as their files have
     * them; {@code title} names the model to people. onnx-community's vision encoder must be opened with
     * {@link #visionOptions}, or its features are wrong.
     *
     * @throws IllegalArgumentException if a config asks for what this class doesn't do, or the decoder isn't the
     *                                  merged one with a cache
     */
    public Florence2(OnnxModel vision, OnnxModel embed, OnnxModel encoder, OnnxModel decoder, ByteLevelBpe tokenizer,
                     String preprocessorConfig, String generationConfig, String title) {
        this.vision = vision;
        this.embed = embed;
        this.encoder = encoder;
        this.decoder = decoder;
        this.tokenizer = tokenizer;
        this.title = title;
        this.preprocessing = Preprocessing.of(preprocessorConfig);
        var g = generation(generationConfig);
        this.search = g.config();
        this.configBeams = g.beams();
        // the cache's shape, from the decoder's inputs: past_key_values.<layer>.decoder.key is [batch, heads, length, size]
        int count = 0;
        TensorSpec first = null;
        for (var in : decoder.inputs()) {
            if (in.name().matches("past_key_values\\.\\d+\\.decoder\\.key")) {
                count++;
                if (first == null) first = in;
            }
        }
        if (first == null || decoder.inputs().stream().noneMatch(i -> i.name().equals("use_cache_branch"))) {
            throw new IllegalArgumentException("the decoder isn't a merged decoder with a cache");
        }
        this.layers = count;
        this.heads = fixed(first, 1);
        this.headSize = fixed(first, 3);
    }

    private static int fixed(TensorSpec spec, int dim) {
        if (spec.shape().size() == 4 && spec.shape().get(dim) instanceof TensorSpec.Dim.Fixed f) return (int) f.size();
        throw new IllegalArgumentException("the decoder's cache has no fixed size in dimension " + dim);
    }

    /** The model's name, from what was loaded: {@code "Florence-2 base"}. */
    public String title() {
        return title;
    }

    /** {@code task} on {@code image}, decoded as the generation config says (3 beams), up to 1024 new tokens. */
    public Result run(Rgb image, Task task) {
        return run(image, task, new Options(configBeams, Options.MAX_NEW_TOKENS));
    }

    /** {@code task} on {@code image}, decoded as {@code options} say. Boxes and corners are in the image's pixels. */
    public Result run(Rgb image, Task task, Options options) {
        long[] ids = generate(encode(image, task), options);
        String text = tokenizer.decode(ids);
        return new Result(task, ids, text, Florence2Answers.answer(task, text, image.width(), image.height()));
    }

    // ---- the four models

    /** The text encoder's output: the image's features then the prompt's, as one sequence. */
    private record Encoded(float[] states, int length) {}

    /** The preprocessed image, as the vision encoder takes it: CHW floats. */
    float[] pixels(Rgb image) {
        return preprocessing.pixels(image);
    }

    /** The vision encoder's features for {@code image}: [tokens, 768], the tokens 577 at 768 by 768. */
    float[] imageFeatures(Rgb image) {
        try (var arena = Arena.ofConfined()) {
            return features(image, arena).floats();
        }
    }

    private Tensor features(Rgb image, Arena arena) {
        int side = preprocessing.side();
        var pixels = Tensor.ofFloats(arena, pixels(image), 1, 3, side, side);
        return vision.run(Map.of("pixel_values", pixels), arena).get("image_features");
    }

    /** The prompt's token ids: {@code <s>}, the task's words, {@code </s>}, as the processor writes them. */
    long[] prompt(Task task) {
        return tokenizer.encode("<s>" + task.prompt() + "</s>");
    }

    private Encoded encode(Rgb image, Task task) {
        try (var arena = Arena.ofConfined()) {
            Tensor features = features(image, arena);
            long[] ids = prompt(task);
            Tensor text = embed.run(Map.of("input_ids", Tensor.ofLongs(arena, ids, 1, ids.length)), arena).get("inputs_embeds");
            long[] fs = features.shape(), ts = text.shape();
            int width = (int) fs[2], length = (int) (fs[1] + ts[1]);
            if (ts[2] != width) throw new IllegalStateException("the image's features and the prompt's differ in width");
            var embeds = Tensor.of(arena, ElementType.FLOAT32, 1, length, width);
            MemorySegment.copy(features.data(), 0, embeds.data(), 0, features.data().byteSize());
            MemorySegment.copy(text.data(), 0, embeds.data(), features.data().byteSize(), text.data().byteSize());
            long[] mask = new long[length];
            Arrays.fill(mask, 1);
            var out = encoder.run(Map.of("inputs_embeds", embeds, "attention_mask", Tensor.ofLongs(arena, mask, 1, length)), arena);
            return new Encoded(out.get("last_hidden_state").floats(), length);
        }
    }

    /**
     * The decoder's logits for the token after {@code prefix} (the start token first), fed one token a step as greedy
     * search feeds them: for finding where and why a sequence parts from a reference's.
     */
    float[] logitsAfter(Rgb image, Task task, long[] prefix) {
        try (var arena = Arena.ofConfined(); var cache = new Cache(encode(image, task), 1, arena)) {
            float[] logits = null;
            for (int i = 0; i < prefix.length; i++) logits = cache.step(new long[] {prefix[i]}, i == 0 ? null : new int[] {0})[0];
            return logits;
        }
    }

    private long[] generate(Encoded encoded, Options options) {
        int n = options.beams();
        try (var arena = Arena.ofConfined(); var cache = new Cache(encoded, n, arena)) {
            Florence2Search.Step step = cache::step;
            return n == 1 ? Florence2Search.greedy(search, options.maxNewTokens(), step)
                    : Florence2Search.beams(search, n, options.maxNewTokens(), step);
        }
    }

    /**
     * The decoder's inputs for {@code n} sequences, and its keys and values between steps. Each sequence gets its own
     * copy of the encoder's output, as transformers' beam search expands it. The encoder's (cross-attention) part of
     * the cache is computed on the first step and kept: every sequence attends to the same encoded image and prompt,
     * so it is the same for each beam and needs no reordering. The decoder's own part grows a token a step and follows
     * the beams.
     */
    private final class Cache implements AutoCloseable {
        private final int n;
        private final Tensor hidden, attention;
        private Arena first, current;
        private final Map<String, Tensor> encoderPast = new HashMap<>(), decoderPast = new HashMap<>();

        /** The encoder's output repeated for {@code n} sequences, in {@code arena}, which outlives the cache. */
        Cache(Encoded encoded, int n, Arena arena) {
            this.n = n;
            int size = encoded.states().length, width = size / encoded.length();
            float[] states = new float[n * size];
            for (int b = 0; b < n; b++) System.arraycopy(encoded.states(), 0, states, b * size, size);
            long[] mask = new long[n * encoded.length()];
            Arrays.fill(mask, 1);
            hidden = Tensor.ofFloats(arena, states, n, encoded.length(), width);
            attention = Tensor.ofLongs(arena, mask, n, encoded.length());
        }

        float[][] step(long[] last, int[] parents) {
            var run = Arena.ofConfined();
            try {
                boolean start = parents == null;
                var in = new HashMap<String, Tensor>();
                in.put("encoder_hidden_states", hidden);
                in.put("encoder_attention_mask", attention);
                in.put("inputs_embeds", embed.run(Map.of("input_ids", Tensor.ofLongs(run, last, n, 1)), run).get("inputs_embeds"));
                var useCache = Tensor.of(run, ElementType.BOOL, 1);
                useCache.data().set(ValueLayout.JAVA_BYTE, 0, (byte) (start ? 0 : 1));
                in.put("use_cache_branch", useCache);
                for (int l = 0; l < layers; l++) {
                    for (String kv : List.of("key", "value")) {
                        String self = "past_key_values." + l + ".decoder." + kv, cross = "past_key_values." + l + ".encoder." + kv;
                        if (start) {
                            // the branch without a cache ignores these, but the graph takes them: empty, of the right rank
                            in.put(self, Tensor.of(run, ElementType.FLOAT32, n, heads, 0, headSize));
                            in.put(cross, Tensor.of(run, ElementType.FLOAT32, n, heads, 0, headSize));
                        } else {
                            in.put(self, follow(decoderPast.get(self), parents, run));
                            in.put(cross, encoderPast.get(cross));
                        }
                    }
                }
                var out = decoder.run(in, run);
                for (int l = 0; l < layers; l++) {
                    for (String kv : List.of("key", "value")) {
                        decoderPast.put("past_key_values." + l + ".decoder." + kv, out.get("present." + l + ".decoder." + kv));
                        if (start) encoderPast.put("past_key_values." + l + ".encoder." + kv, out.get("present." + l + ".encoder." + kv));
                    }
                }
                Tensor logits = out.get("logits");
                long[] shape = logits.shape();
                int vocab = (int) shape[2], at = (int) shape[1] - 1;
                float[] all = logits.floats();
                float[][] next = new float[n][];
                for (int b = 0; b < n; b++) {
                    int from = (b * (int) shape[1] + at) * vocab;
                    next[b] = Arrays.copyOfRange(all, from, from + vocab);
                }
                // the previous step's tensors are no longer needed, but the first step's hold the encoder's part
                if (current != null && current != first) current.close();
                if (start) first = run;
                current = run;
                return next;
            } catch (RuntimeException | Error e) {
                run.close();
                throw e;
            }
        }

        /** The cache rows of {@code past} reordered to follow the beams: row {@code i} is {@code parents[i]}'s. */
        private Tensor follow(Tensor past, int[] parents, Arena arena) {
            boolean same = true;
            for (int i = 0; i < parents.length; i++) same &= parents[i] == i;
            if (same) return past;
            long[] shape = past.shape();
            long row = past.data().byteSize() / shape[0];
            var out = Tensor.of(arena, ElementType.FLOAT32, shape);
            for (int i = 0; i < parents.length; i++) MemorySegment.copy(past.data(), parents[i] * row, out.data(), i * row, row);
            return out;
        }

        @Override
        public void close() {
            if (current != null && current != first) current.close();
            if (first != null) first.close();
        }
    }

    // ---- the configs

    /**
     * The processor's preprocessing, from preprocessor_config.json: a resize to a square with Pillow's filter, then
     * each channel scaled to 0..1 and normalised. Florence-2's is CLIP's processor: bicubic to 768, ImageNet's mean and
     * standard deviation, no crop. The side must be {@value #SIDE} pixels: the vision encoder's scales are set for it
     * ({@link #visionOptions}).
     */
    record Preprocessing(int side, Rgb.Filter filter, float[] mean, float[] std) {
        static final int SIDE = 768;

        @SuppressWarnings("unchecked")
        static Preprocessing of(String json) {
            var c = (Map<String, Object>) Json.parse(json);
            var size = (Map<String, Object>) c.get("size");
            int h = ((Number) size.get("height")).intValue(), w = ((Number) size.get("width")).intValue();
            var filter = switch (((Number) c.get("resample")).intValue()) {
                case 2 -> Rgb.Filter.BILINEAR;
                case 3 -> Rgb.Filter.BICUBIC;
                default -> throw new IllegalArgumentException("a resampling filter Fornax doesn't have: " + c.get("resample"));
            };
            if (h != SIDE || w != SIDE) throw new IllegalArgumentException("an image side other than " + SIDE + ": " + w + " by " + h);
            if (!Boolean.TRUE.equals(c.get("do_resize")) || !Boolean.TRUE.equals(c.get("do_rescale"))
                    || !Boolean.TRUE.equals(c.get("do_normalize")) || Boolean.TRUE.equals(c.get("do_center_crop"))
                    || Math.abs(((Number) c.get("rescale_factor")).doubleValue() - 1 / 255.0) > 1e-12) {
                throw new IllegalArgumentException("preprocessing other than a square resize, a scale to 0..1 and a normalisation");
            }
            return new Preprocessing(w, filter, floats(c.get("image_mean")), floats(c.get("image_std")));
        }

        float[] pixels(Rgb image) {
            return image.resize(side, side, filter).normalised(mean, std);
        }

        private static float[] floats(Object o) {
            var l = (List<?>) o;
            if (l.size() != 3) throw new IllegalArgumentException("a mean or deviation per channel");
            float[] f = new float[3];
            for (int i = 0; i < 3; i++) f[i] = ((Number) l.get(i)).floatValue();
            return f;
        }
    }

    /** The generation config's decoding, and its number of beams. */
    record Generation(Florence2Search.Config config, int beams) {}

    /**
     * generation_config.json, with transformers' defaults for what it leaves out: one beam, no n-gram limit, a length
     * penalty of 1, no early stopping, no forced tokens.
     */
    @SuppressWarnings("unchecked")
    static Generation generation(String json) {
        var c = (Map<String, Object>) Json.parse(json);
        int start = integer(c, "decoder_start_token_id", -1), eos = integer(c, "eos_token_id", -1);
        if (start < 0 || eos < 0) throw new IllegalArgumentException("the generation config has no start or end token");
        var stopping = switch (c.getOrDefault("early_stopping", false)) {
            case Boolean b -> b ? Florence2Search.EarlyStopping.TRUE : Florence2Search.EarlyStopping.FALSE;
            case String s when s.equals("never") -> Florence2Search.EarlyStopping.NEVER;
            default -> throw new IllegalArgumentException("early_stopping is true, false or \"never\"");
        };
        float lengthPenalty = c.get("length_penalty") instanceof Number p ? p.floatValue() : 1f;
        var config = new Florence2Search.Config(start, integer(c, "forced_bos_token_id", -1), integer(c, "forced_eos_token_id", -1),
                eos, integer(c, "no_repeat_ngram_size", 0), lengthPenalty, stopping);
        return new Generation(config, integer(c, "num_beams", 1));
    }

    private static int integer(Map<String, Object> c, String key, int otherwise) {
        Object v = c.get(key);
        if (v == null) return otherwise;
        if (v instanceof Number n) return n.intValue();
        throw new IllegalArgumentException(key + " isn't a number (a list of end tokens isn't read)");
    }

    @Override
    public void close() {
        for (var m : List.of(vision, embed, encoder, decoder)) m.close();
    }
}
