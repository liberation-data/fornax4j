package org.fornax4j.onnx.vision;

import java.lang.foreign.Arena;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.onnx.OnnxModel;
import org.fornax4j.onnx.OrtSession;
import org.fornax4j.onnx.Tensor;

/**
 * Segmentation with SAM 2.1 (as onnx-community exports it: a vision encoder and a prompt encoder with mask decoder):
 * an image and a box in, the mask of the thing in the box out.
 *
 * <p>The encoder runs once per image ({@link #encode}); each box then runs only the decoder ({@link Encoded#mask}), so
 * masking every detection in an image costs one encoder run. Preprocessing follows Hugging Face's Sam2 processor: resized
 * to 1024 by 1024, scaled to 0..1, normalised with ImageNet's mean and standard deviation, the box scaled to match. The
 * decoder's three candidate masks are 256 by 256; the one it scores best (its predicted IoU) is scaled to 1024 and then to
 * the image (bilinear, as {@code post_process_masks}) and cut at 0.
 */
public final class Sam2 implements AutoCloseable {

    static final int SIDE = 1024;

    private final OnnxModel encoder, decoder;
    private final String title;

    /** SAM 2.1 from the catalogue, its files checked against their pins: {@link VisionWeights#SAM2_1_TINY} or small. */
    public static Sam2 open(VisionWeights weights, OrtSession.Options options) {
        if (weights.set().kind() != ModelSet.Kind.SEGMENTATION) throw new IllegalArgumentException(weights.title() + " isn't a segmenter");
        var encoder = OnnxModel.open(weights.source("encoder"), options);
        try {
            return new Sam2(encoder, OnnxModel.open(weights.source("decoder"), options), weights.title());
        } catch (RuntimeException | Error e) {
            encoder.close();
            throw e;
        }
    }

    /** An encoder and decoder opened by the caller; {@code title} names the model to people. */
    public Sam2(OnnxModel encoder, OnnxModel decoder, String title) {
        this.encoder = encoder;
        this.decoder = decoder;
        this.title = title;
    }

    /** The model's name, from what was loaded: {@code "SAM 2.1 tiny"}. */
    public String title() {
        return title;
    }

    /** Runs the encoder on {@code image}. Close what it returns to free its features. */
    public Encoded encode(Rgb image) {
        float[] pixels = image.resize(SIDE, SIDE).normalised(Rgb.IMAGENET_MEAN, Rgb.IMAGENET_STD);
        var arena = Arena.ofShared();
        try {
            Map<String, Tensor> out;
            try (var in = Arena.ofConfined()) {
                out = encoder.run(Map.of("pixel_values", Tensor.ofFloats(in, pixels, 1, 3, SIDE, SIDE)), arena);
            }
            var features = new HashMap<String, Tensor>();
            for (String k : new String[] {"image_embeddings.0", "image_embeddings.1", "image_embeddings.2"}) {
                Tensor t = out.get(k);
                if (t == null) throw new IllegalStateException("the encoder gave no " + k);
                features.put(k, t);
            }
            return new Encoded(image.width(), image.height(), features, arena);
        } catch (RuntimeException | Error e) {
            arena.close();
            throw e;
        }
    }

    /** One image's features, for as many boxes as wanted. */
    public final class Encoded implements AutoCloseable {
        private final int width, height;
        private final Map<String, Tensor> features;
        private final Arena arena;

        private Encoded(int width, int height, Map<String, Tensor> features, Arena arena) {
            this.width = width;
            this.height = height;
            this.features = features;
            this.arena = arena;
        }

        /** The mask of what is in {@code box} (in the image's pixels). */
        public Mask mask(Box box) {
            float sx = (float) SIDE / width, sy = (float) SIDE / height;
            float[] b = {box.x0() * sx, box.y0() * sy, box.x1() * sx, box.y1() * sy};
            float[] logits;
            float[] iou;
            long[] shape;
            try (var a = Arena.ofConfined()) {
                var in = new HashMap<String, Tensor>(features);
                // a box alone: one padding point, label -1, which the prompt encoder treats as no point
                in.put("input_points", Tensor.ofFloats(a, new float[] {0, 0}, 1, 1, 1, 2));
                in.put("input_labels", Tensor.ofLongs(a, new long[] {-1}, 1, 1, 1));
                in.put("input_boxes", Tensor.ofFloats(a, b, 1, 1, 4));
                var out = decoder.run(in, a);
                var masks = out.get("pred_masks");
                logits = masks.floats();
                shape = masks.shape();
                iou = out.get("iou_scores").floats();
            }
            int candidates = (int) shape[2], mh = (int) shape[3], mw = (int) shape[4];
            int best = 0;
            for (int i = 1; i < candidates; i++) if (iou[i] > iou[best]) best = i;
            float[] low = new float[mh * mw];
            System.arraycopy(logits, best * mh * mw, low, 0, low.length);
            float[] full = bilinear(low, mw, mh, SIDE, SIDE);
            float[] image = bilinear(full, SIDE, SIDE, width, height);
            var bits = new BitSet(width * height);
            for (int i = 0; i < image.length; i++) if (image[i] > 0) bits.set(i);
            return new Mask(width, height, bits);
        }

        @Override
        public void close() {
            arena.close();
        }
    }

    /** Resized as {@code torch.nn.functional.interpolate(mode="bilinear", align_corners=False)} does. */
    static float[] bilinear(float[] in, int inW, int inH, int outW, int outH) {
        float[] out = new float[outW * outH];
        float sx = (float) inW / outW, sy = (float) inH / outH;
        for (int y = 0; y < outH; y++) {
            float fy = Math.max((y + 0.5f) * sy - 0.5f, 0);
            int y0 = Math.min((int) fy, inH - 1), y1 = Math.min(y0 + 1, inH - 1);
            float wy = fy - y0;
            for (int x = 0; x < outW; x++) {
                float fx = Math.max((x + 0.5f) * sx - 0.5f, 0);
                int x0 = Math.min((int) fx, inW - 1), x1 = Math.min(x0 + 1, inW - 1);
                float wx = fx - x0;
                float top = in[y0 * inW + x0] * (1 - wx) + in[y0 * inW + x1] * wx;
                float bottom = in[y1 * inW + x0] * (1 - wx) + in[y1 * inW + x1] * wx;
                out[y * outW + x] = top * (1 - wy) + bottom * wy;
            }
        }
        return out;
    }

    @Override
    public void close() {
        encoder.close();
        decoder.close();
    }
}
