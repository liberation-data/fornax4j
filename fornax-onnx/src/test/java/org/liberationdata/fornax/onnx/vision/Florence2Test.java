package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.onnx.ByteLevelBpe;
import org.liberationdata.fornax.onnx.OrtSession;

/**
 * Florence-2 without the model: its answers read from generated text as transformers' processor reads them
 * (florence2/answers.json, from scripts/florence2-reference.py), its configs, and its decoding on made-up logits.
 */
class Florence2Test {

    @Test
    @SuppressWarnings("unchecked")
    void answersAreTheProcessors() throws Exception {
        var doc = (Map<String, Object>) Json.parse(Florence2IT.resource("/florence2/answers.json"));
        var failures = new ArrayList<String>();
        for (var c : (List<Map<String, Object>>) doc.get("answers")) {
            var task = Florence2IT.task((String) c.get("task"));
            int w = ((Number) c.get("width")).intValue(), h = ((Number) c.get("height")).intValue();
            var answer = Florence2Answers.answer(task, (String) c.get("text"), w, h);
            String error = sameAnswer(task, c.get("answer"), answer, 0f);
            if (error != null) failures.add(task.token() + " " + w + "x" + h + " " + c.get("text") + ": " + error);
        }
        assertEquals(List.of(), failures);
        // every bin's pixel, at the sizes the script tried
        for (var d : (List<List<Number>>) doc.get("dequantized")) {
            assertEquals(d.get(2).intValue(), Florence2Answers.dequantize(d.get(1).longValue(), d.get(0).intValue()), d.toString());
        }
    }

    /** Florence-2's tokenizer, from the catalogue's pinned file, against transformers' (florence2/tokenizer.json). */
    @Test
    @SuppressWarnings("unchecked")
    void theTokenizerIsTransformers() throws Exception {
        assumeTrue(VisionWeights.FLORENCE_2_BASE.downloaded(), "Florence-2 isn't downloaded");
        var bpe = ByteLevelBpe.fromTokenizerJson(VisionWeights.FLORENCE_2_BASE.text("tokenizer"));
        var doc = (Map<String, Object>) Json.parse(Florence2IT.resource("/florence2/tokenizer.json"));
        var failures = new ArrayList<String>();
        for (var c : (List<Map<String, Object>>) doc.get("encode")) {
            long[] got = bpe.encode((String) c.get("text"));
            if (!Arrays.equals(Florence2IT.longs(c.get("ids")), got)) failures.add("encode " + c.get("text") + ": " + Arrays.toString(got));
        }
        for (var c : (List<Map<String, Object>>) doc.get("decode")) {
            String got = bpe.decode(Florence2IT.longs(c.get("ids")));
            if (!c.get("text").equals(got)) failures.add("decode " + c.get("ids") + ": " + got);
        }
        assertEquals(List.of(), failures);
        assertEquals(50269, bpe.id("<loc_0>"));
        assertEquals(51268, bpe.id("<loc_999>"));
    }

    @Test
    void aBoxWrittenBackwardsHasItsCornersInOrder() {
        var boxes = (Florence2.Boxes) Florence2Answers.answer(Florence2.Task.OD, "</s><s>box<loc_900><loc_800><loc_100><loc_200></s>", 640, 640);
        assertEquals(List.of(new Florence2.Labelled("box", new Box(64, 128, 576, 512))), boxes.boxes());
    }

    @Test
    void textIsStrippedAsPythonStripsIt() {
        assertEquals("a b", Florence2Answers.strip("   a b \u0085\t"));
        assertEquals("​a", Florence2Answers.strip("​a"), "a zero-width space isn't space to Python either");
        assertEquals("caf sign", Florence2Answers.ascii("café sign"));
        var text = (Florence2.Text) Florence2Answers.answer(Florence2.Task.CAPTION, "</s><s> A kiln. </s>", 1, 1);
        assertEquals("A kiln.", text.text());
    }

    @Test
    void eachTaskHasTheProcessorsPrompt() {
        assertEquals("<OD>", Florence2.Task.OD.token());
        assertEquals("Locate the objects with category name in the image.", Florence2.Task.OD.prompt());
        assertEquals("What is the text in the image, with regions?", Florence2.Task.OCR_WITH_REGION.prompt());
        assertEquals(7, Florence2.Task.values().length);
    }

    // ---- the configs

    static final String GENERATION = """
            {"bos_token_id": 0, "decoder_start_token_id": 2, "early_stopping": true, "eos_token_id": 2,
             "forced_bos_token_id": 0, "forced_eos_token_id": 2, "no_repeat_ngram_size": 3, "num_beams": 3,
             "pad_token_id": 1}""";

    @Test
    void theGenerationConfigIsRead() {
        var g = Florence2.generation(GENERATION);
        assertEquals(new Florence2Search.Config(2, 0, 2, 2, 3, 1f, Florence2Search.EarlyStopping.TRUE), g.config());
        assertEquals(3, g.beams());
        // what it leaves out is transformers' default
        var bare = Florence2.generation("{\"decoder_start_token_id\": 2, \"eos_token_id\": 2, \"early_stopping\": \"never\", \"length_penalty\": 2.0}");
        assertEquals(new Florence2Search.Config(2, -1, -1, 2, 0, 2f, Florence2Search.EarlyStopping.NEVER), bare.config());
        assertEquals(1, bare.beams());
        assertThrows(IllegalArgumentException.class, () -> Florence2.generation("{\"decoder_start_token_id\": 2, \"eos_token_id\": [2, 3]}"));
        assertThrows(IllegalArgumentException.class, () -> Florence2.generation("{\"eos_token_id\": 2}"));
        assertThrows(IllegalArgumentException.class,
                () -> Florence2.generation("{\"decoder_start_token_id\": 2, \"eos_token_id\": 2, \"early_stopping\": \"sometimes\"}"));
    }

    static final String PREPROCESSOR = """
            {"crop_size": {"height": 768, "width": 768}, "do_center_crop": false, "do_normalize": true, "do_rescale": true,
             "do_resize": true, "image_mean": [0.485, 0.456, 0.406], "image_std": [0.229, 0.224, 0.225], "resample": 3,
             "rescale_factor": 0.00392156862745098, "size": {"height": 768, "width": 768}}""";

    @Test
    void thePreprocessorConfigIsReadAndAnythingElseRefused() {
        var p = Florence2.Preprocessing.of(PREPROCESSOR);
        assertEquals(768, p.side());
        assertEquals(Rgb.Filter.BICUBIC, p.filter());
        assertArrayEquals(Rgb.IMAGENET_MEAN, p.mean());
        assertArrayEquals(Rgb.IMAGENET_STD, p.std());
        for (String odd : List.of(PREPROCESSOR.replace("\"do_center_crop\": false", "\"do_center_crop\": true"),
                PREPROCESSOR.replace("\"resample\": 3", "\"resample\": 1"),
                PREPROCESSOR.replace("\"size\": {\"height\": 768", "\"size\": {\"height\": 512"),
                PREPROCESSOR.replace("0.00392156862745098", "1.0"))) {
            assertThrows(IllegalArgumentException.class, () -> Florence2.Preprocessing.of(odd), odd);
        }
    }

    /** The vision encoder's twelve channel attentions, each scaled for its stage's tokens at 768 pixels. */
    @Test
    void theVisionEncodersScalesAreSetFor768Pixels() {
        var options = Florence2.visionOptions(new OrtSession.Options(4));
        assertEquals(4, options.threads());
        var scales = options.initializers();
        assertEquals(12, scales.size());
        String name = "/blocks.%d/blocks.%d.%d/channel_block/channel_attn/fn/Constant_6_output_0";
        assertEquals(OrtSession.Initializer.scalar(1 / 192f), scales.get(name.formatted(0, 0, 0)));
        assertEquals(OrtSession.Initializer.scalar(1 / 96f), scales.get(name.formatted(1, 1, 0)));
        for (int b = 0; b < 9; b++) assertEquals(OrtSession.Initializer.scalar(1 / 48f), scales.get(name.formatted(2, 2, b)));
        assertEquals(OrtSession.Initializer.scalar(1 / 24f), scales.get(name.formatted(3, 3, 0)));
    }

    @Test
    void optionsAreBounded() {
        assertThrows(IllegalArgumentException.class, () -> new Florence2.Options(0, 10));
        assertThrows(IllegalArgumentException.class, () -> new Florence2.Options(3, 0));
        assertThrows(IllegalArgumentException.class, () -> new Florence2.Options(3, 1025));
        assertEquals(new Florence2.Options(1, 1024), Florence2.Options.greedy());
    }

    // ---- comparing answers, with the IT

    /** Null if {@code got} is the processor's {@code expected} (its JSON), boxes within {@code tolerance} pixels. */
    @SuppressWarnings("unchecked")
    static String sameAnswer(Florence2.Task task, Object expected, Florence2.Answer got, float tolerance) {
        switch (got) {
            case Florence2.Text t -> {
                return expected.equals(t.text()) ? null : "text " + t.text() + ", expected " + expected;
            }
            case Florence2.Boxes b -> {
                var e = (Map<String, Object>) expected;
                var labels = (List<String>) e.get("labels");
                var boxes = (List<List<Number>>) e.get("bboxes");
                if (labels.size() != b.boxes().size()) return b.boxes().size() + " boxes, expected " + labels.size();
                for (int i = 0; i < labels.size(); i++) {
                    var l = b.boxes().get(i);
                    if (!labels.get(i).equals(l.label())) return "label " + l.label() + ", expected " + labels.get(i);
                    if (boxError(boxes.get(i), l.box()) > tolerance) return "box " + l.box() + ", expected " + boxes.get(i);
                }
                return null;
            }
            case Florence2.Lines ls -> {
                var e = (Map<String, Object>) expected;
                var labels = (List<String>) e.get("labels");
                var quads = (List<List<Number>>) e.get("quad_boxes");
                if (labels.size() != ls.lines().size()) return ls.lines().size() + " lines, expected " + labels.size();
                for (int i = 0; i < labels.size(); i++) {
                    var l = ls.lines().get(i);
                    if (!labels.get(i).equals(l.text())) return "text " + l.text() + ", expected " + labels.get(i);
                    if (quadError(quads.get(i), l.quad()) > tolerance) return "quad " + l.quad() + ", expected " + quads.get(i);
                }
                return null;
            }
        }
    }

    /** The largest corner error of any box or quadrilateral in {@code got}, in pixels; 0 for text. */
    @SuppressWarnings("unchecked")
    static double largestError(Florence2.Task task, Object expected, Florence2.Answer got) {
        double max = 0;
        if (got instanceof Florence2.Boxes b) {
            var boxes = (List<List<Number>>) ((Map<String, Object>) expected).get("bboxes");
            for (int i = 0; i < boxes.size(); i++) max = Math.max(max, boxError(boxes.get(i), b.boxes().get(i).box()));
        } else if (got instanceof Florence2.Lines ls) {
            var quads = (List<List<Number>>) ((Map<String, Object>) expected).get("quad_boxes");
            for (int i = 0; i < quads.size(); i++) max = Math.max(max, quadError(quads.get(i), ls.lines().get(i).quad()));
        }
        return max;
    }

    /** The processor's box [x0, y0, x1, y1], corners as the model wrote them, against ours, corners in order. */
    static float boxError(List<Number> e, Box b) {
        float x0 = Math.min(e.get(0).floatValue(), e.get(2).floatValue()), x1 = Math.max(e.get(0).floatValue(), e.get(2).floatValue());
        float y0 = Math.min(e.get(1).floatValue(), e.get(3).floatValue()), y1 = Math.max(e.get(1).floatValue(), e.get(3).floatValue());
        return Math.max(Math.max(Math.abs(x0 - b.x0()), Math.abs(y0 - b.y0())), Math.max(Math.abs(x1 - b.x1()), Math.abs(y1 - b.y1())));
    }

    static float quadError(List<Number> e, Quad q) {
        float[] ours = {q.x1(), q.y1(), q.x2(), q.y2(), q.x3(), q.y3(), q.x4(), q.y4()};
        float max = 0;
        for (int i = 0; i < 8; i++) max = Math.max(max, Math.abs(e.get(i).floatValue() - ours[i]));
        return max;
    }

    @Test
    void comparingAnswersCatchesADifference() {
        var answer = Florence2Answers.answer(Florence2.Task.OD, "</s><s>car<loc_0><loc_0><loc_500><loc_500></s>", 1000, 1000);
        assertNull(sameAnswer(Florence2.Task.OD, Map.of("labels", List.of("car"), "bboxes", List.of(List.of(0, 0, 500, 500))), answer, 0));
        assertTrue(sameAnswer(Florence2.Task.OD, Map.of("labels", List.of("car"), "bboxes", List.of(List.of(0, 0, 502, 500))), answer, 1) != null);
        assertTrue(sameAnswer(Florence2.Task.OD, Map.of("labels", List.of("bus"), "bboxes", List.of(List.of(0, 0, 500, 500))), answer, 1) != null);
    }
}
