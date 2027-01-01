package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.onnx.OnnxScanTest.Pb;

/**
 * The FFM binding against ONNX Runtime 1.29.0, checked against ORT's own Java API from the same jar. Needs
 * {@code -Pfornax.onnx.library=<libonnxruntime>}, and for the embedding test MiniLM at its pinned commit in the
 * Hugging Face cache; skips without them.
 */
@Models({})   // none but what a method names
class OrtSessionIT {

    static final Path MINILM = org.fornax4j.HfCache.root().resolve(
            "models--sentence-transformers--all-MiniLM-L6-v2/snapshots/1110a243fdf4706b3f48f1d95db1a4f5529b4d41",
            "onnx/model.onnx");

    static Ort ort;

    @BeforeAll
    static void load() {
        OrtAvailable.assume();
        ort = Ort.shared();
    }

    @Test
    void theLibraryIsTheVersionTheSlotsAssume() {
        assertTrue(Ort.atLeast(ort.version, 1, Ort.API_VERSION), ort.version);
        System.out.println("ONNX Runtime " + ort.version);
    }

    @Test
    @Models("sentence-transformers/all-MiniLM-L6-v2/onnx/model.onnx@1110a243fdf4706b3f48f1d95db1a4f5529b4d41")
    void miniLmMatchesOrtsOwnJavaApi() throws Exception {
        assumeTrue(Files.exists(MINILM), "MiniLM isn't in the HF cache");
        // "hello world" in BERT's uncased WordPiece: [CLS] hello world [SEP]
        long[] ids = {101, 7592, 2088, 102};
        long[] mask = {1, 1, 1, 1};
        long[] types = {0, 0, 0, 0};
        byte[] model = Files.readAllBytes(MINILM);

        float[] ours;
        long t0 = System.nanoTime();
        try (var session = OrtSession.open(ort, model, Map.of(), OrtSession.Options.defaults());
             var arena = Arena.ofConfined()) {
            long t1 = System.nanoTime();
            System.out.println("inputs " + session.inputs() + "\noutputs " + session.outputs());
            assertEquals(List.of("input_ids", "attention_mask", "token_type_ids"),
                    session.inputs().stream().map(TensorSpec::name).toList());
            var out = session.run(Map.of(
                    "input_ids", Tensor.ofLongs(arena, ids, 1, 4),
                    "attention_mask", Tensor.ofLongs(arena, mask, 1, 4),
                    "token_type_ids", Tensor.ofLongs(arena, types, 1, 4)), arena);
            long t2 = System.nanoTime();
            var hidden = out.get("last_hidden_state");
            assertArrayEquals(new long[] {1, 4, 384}, hidden.shape());
            ours = hidden.floats();
            System.out.printf("FFM: load %.0f ms, first run %.1f ms%n", (t1 - t0) / 1e6, (t2 - t1) / 1e6);
        }

        float[] theirs;
        var env = OrtEnvironment.getEnvironment();
        long t3 = System.nanoTime();
        try (var session = env.createSession(model, new ai.onnxruntime.OrtSession.SessionOptions());
             var a = OnnxTensor.createTensor(env, new long[][] {ids});
             var b = OnnxTensor.createTensor(env, new long[][] {mask});
             var c = OnnxTensor.createTensor(env, new long[][] {types})) {
            long t4 = System.nanoTime();
            try (var result = session.run(Map.of("input_ids", a, "attention_mask", b, "token_type_ids", c))) {
                long t5 = System.nanoTime();
                var fb = ((OnnxTensor) result.get("last_hidden_state").get()).getFloatBuffer();
                theirs = new float[fb.remaining()];
                fb.get(theirs);
                System.out.printf("JNI: load %.0f ms, first run %.1f ms%n", (t4 - t3) / 1e6, (t5 - t4) / 1e6);
            }
        }

        assertEquals(theirs.length, ours.length);
        double maxDiff = 0;
        for (int i = 0; i < ours.length; i++) maxDiff = Math.max(maxDiff, Math.abs(ours[i] - theirs[i]));
        System.out.println("max |FFM - JNI| = " + maxDiff);
        assertTrue(maxDiff <= 1e-5, "max difference " + maxDiff);

        float[] pooled = meanPoolNormalised(ours, mask, 384);
        System.out.printf("embedding[0..4] = %.6f %.6f %.6f %.6f%n", pooled[0], pooled[1], pooled[2], pooled[3]);
    }

    /**
     * Fornax's whole path (WordPiece in Java, ORT 1.29.0 through FFM, mean pooling) against Embabel's
     * OnnxEmbeddingService (DJL's tokenizer, ORT 1.22.0 through JNI), pooled the same way. Its vectors are in
     * minilm-embabel-vectors.json, recorded from embabel-agent-onnx 1.5.5-SNAPSHOT on 3 December 2026.
     */
    @Test
    @SuppressWarnings("unchecked")
    @Models("sentence-transformers/all-MiniLM-L6-v2/onnx/model.onnx@1110a243fdf4706b3f48f1d95db1a4f5529b4d41")
    void miniLmVectorsMatchEmbabels() throws Exception {
        assumeTrue(Files.exists(MINILM), "MiniLM isn't in the HF cache");
        var wp = WordPiece.fromTokenizerJson(WordPieceIT.TOKENIZER);
        String json;
        try (var in = OrtSessionIT.class.getResourceAsStream("/minilm-embabel-vectors.json")) {
            json = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        var cases = (List<Map<String, Object>>) ((Map<String, Object>) org.fornax4j.Json.parse(json))
                .get("cases");
        double worst = 0;
        int differ = 0;
        try (var session = OrtSession.open(ort, Files.readAllBytes(MINILM), Map.of(), OrtSession.Options.defaults())) {
            for (var c : cases) {
                String text = (String) c.get("text");
                var expected = (List<Object>) c.get("vector");
                var enc = wp.encode(text);
                int n = enc.ids().length;
                float[] v;
                try (var arena = Arena.ofConfined()) {
                    var out = session.run(Map.of(
                            "input_ids", Tensor.ofLongs(arena, enc.ids(), 1, n),
                            "attention_mask", Tensor.ofLongs(arena, enc.attentionMask(), 1, n),
                            "token_type_ids", Tensor.ofLongs(arena, enc.typeIds(), 1, n)), arena);
                    v = meanPool(out.get("last_hidden_state").floats(), enc.attentionMask(), 384);
                }
                double max = 0, dot = 0, nv = 0, ne = 0;
                for (int d = 0; d < 384; d++) {
                    double e = ((Number) expected.get(d)).doubleValue();
                    max = Math.max(max, Math.abs(v[d] - e));
                    dot += v[d] * e;
                    nv += v[d] * v[d];
                    ne += e * e;
                }
                System.out.printf("%-50.50s tokens %3d  max|diff| %.2e  cosine %.7f  |embabel| %.3f%n", text, n, max,
                        dot / Math.sqrt(nv * ne), Math.sqrt(ne));
                worst = Math.max(worst, max);
                if (max > 1e-5) differ++;
            }
        }
        System.out.println("worst max|diff| " + worst);
        assertEquals(0, differ, "vectors that differ from Embabel's by more than 1e-5");
    }

    /** The mean over the attended tokens, as Embabel's OnnxEmbeddingService pools. */
    static float[] meanPool(float[] hidden, long[] mask, int dim) {
        float[] v = new float[dim];
        int n = 0;
        for (int t = 0; t < mask.length; t++) {
            if (mask[t] == 0) continue;
            n++;
            for (int d = 0; d < dim; d++) v[d] += hidden[t * dim + d];
        }
        for (int d = 0; d < dim; d++) v[d] /= n;
        return v;
    }

    /** As sentence-transformers' pipeline for MiniLM: the mean, then L2-normalised. */
    static float[] meanPoolNormalised(float[] hidden, long[] mask, int dim) {
        float[] v = new float[dim];
        int n = 0;
        for (int t = 0; t < mask.length; t++) {
            if (mask[t] == 0) continue;
            n++;
            for (int d = 0; d < dim; d++) v[d] += hidden[t * dim + d];
        }
        double norm = 0;
        for (int d = 0; d < dim; d++) {
            v[d] /= n;
            norm += v[d] * v[d];
        }
        norm = Math.sqrt(norm);
        for (int d = 0; d < dim; d++) v[d] /= (float) norm;
        return v;
    }

    // ---- external data: what ORT itself does, and what Fornax does

    /** Identity(w) -> y, where w's four floats are said to be in {@code location}. */
    static byte[] externalModel(String location) {
        var w = new Pb().varint(1, 4).varint(2, 1).str(8, "w").varint(14, 1)
                .msg(13, new Pb().str(1, "location").str(2, location))
                .msg(13, new Pb().str(1, "offset").str(2, "0"))
                .msg(13, new Pb().str(1, "length").str(2, "16"));
        var floats4 = new Pb().msg(1, new Pb().varint(1, 1)
                .msg(2, new Pb().msg(1, new Pb().varint(1, 4))));
        var graph = new Pb().msg(1, new Pb().str(1, "w").str(2, "y").str(4, "Identity"))
                .str(2, "g").msg(5, w).msg(12, new Pb().str(1, "y").msg(2, floats4));
        return new Pb().varint(1, 8).msg(8, new Pb().str(1, "").varint(2, 17)).msg(7, graph).build();
    }

    static byte[] fourFloats(float... f) {
        var b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : f) b.putFloat(x);
        return b.array();
    }

    @Test
    void ortGivenAnAbsolutePathFromBytes(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.bin");
        Files.write(secret, fourFloats(1, 2, 3, 4));
        byte[] model = externalModel(secret.toString());

        assertThrows(ModelRefused.class, () -> OrtSession.open(ort, model, Map.of(), OrtSession.Options.defaults()));

        // Without the scan: does ORT open a file the model names, when the model came as bytes?
        try (var session = OrtSession.openUnscanned(ort, model, Map.of(), OrtSession.Options.defaults());
             var arena = Arena.ofConfined()) {
            float[] y = session.run(Map.of(), arena).get("y").floats();
            System.out.println("ORT OPENED the absolute path from a model loaded from bytes: canary read = " + java.util.Arrays.equals(y, new float[] {1, 2, 3, 4}));
        } catch (RuntimeFailure | SessionBroken e) {
            System.out.println("ORT refused the absolute path: " + e.getMessage());
        }
    }

    /** A canary of our own, named by a path that climbs out of the working directory with {@code ..}. */
    @Test
    void ortGivenARelativeEscapeFromBytes(@TempDir Path dir) throws Exception {
        Path canary = dir.resolve("canary.bin");
        Files.write(canary, fourFloats(9, 10, 11, 12));
        String upward = Path.of("").toAbsolutePath().relativize(canary).toString();
        assertTrue(upward.startsWith(".."), upward);
        byte[] model = externalModel(upward);

        assertThrows(ModelRefused.class, () -> OrtSession.open(ort, model, Map.of(), OrtSession.Options.defaults()));
        try (var session = OrtSession.openUnscanned(ort, model, Map.of(), OrtSession.Options.defaults());
             var arena = Arena.ofConfined()) {
            float[] y = session.run(Map.of(), arena).get("y").floats();
            System.out.println("ORT OPENED the upward path from a model loaded from bytes: canary read = "
                    + java.util.Arrays.equals(y, new float[] {9, 10, 11, 12}));
        } catch (RuntimeFailure | SessionBroken e) {
            System.out.println("ORT refused the upward path: " + e.getMessage());
        }
    }

    /** Names the scan doesn't read (inputs, symbolic dimensions) can be any length; they are read to their end. */
    @Test
    void longNamesAreReadWhole() {
        String name = "x".repeat(5000);
        String dim = "n".repeat(5000);
        var vector = new Pb().msg(1, new Pb().varint(1, 1).msg(2, new Pb().msg(1, new Pb().str(2, dim))));
        var graph = new Pb().msg(1, new Pb().str(1, name).str(2, "y").str(4, "Identity"))
                .str(2, "g").msg(11, new Pb().str(1, name).msg(2, vector))
                .msg(12, new Pb().str(1, "y").msg(2, new Pb().msg(1, new Pb().varint(1, 1))));
        byte[] model = new Pb().varint(1, 8).msg(8, new Pb().str(1, "").varint(2, 17)).msg(7, graph).build();
        try (var session = OrtSession.open(ort, model, Map.of(), OrtSession.Options.defaults());
             var arena = Arena.ofConfined()) {
            assertEquals(List.of(new TensorSpec(name, ElementType.FLOAT32, List.of(new TensorSpec.Dim.Named(dim)))),
                    session.inputs());
            var x = Tensor.ofFloats(arena, new float[] {1, 2}, 2);
            assertArrayEquals(new float[] {1, 2}, session.run(Map.of(name, x), arena).get("y").floats());
        }
    }

    /** A NUL in an input's name would end it early in C: refused, not run under a shorter name. */
    @Test
    void anInputNameWithANulIsRefused() {
        byte[] model = OnnxModelIT.reshapeTo3();
        try (var session = OrtSession.open(ort, model, Map.of(), OrtSession.Options.defaults());
             var arena = Arena.ofConfined()) {
            var x = Tensor.ofFloats(arena, new float[] {1, 2, 3}, 3);
            assertThrows(IllegalArgumentException.class, () -> session.run(Map.of("x\0ignored", x), arena));
            assertEquals(null, session.broken());
        }
    }

    @Test
    void aPinnedSiblingIsHandedOverAsBytes() {
        byte[] model = externalModel("model.onnx_data");
        try (var session = OrtSession.open(ort, model, Map.of("model.onnx_data", fourFloats(5, 6, 7, 8)),
                OrtSession.Options.defaults()); var arena = Arena.ofConfined()) {
            assertArrayEquals(new float[] {5, 6, 7, 8}, session.run(Map.of(), arena).get("y").floats());
        }
    }
}
