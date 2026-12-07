package org.liberationdata.fornax.snippets;

// --8<-- [start:open]
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.onnx.OnnxModel;
import org.liberationdata.fornax.onnx.OrtSession;
import org.liberationdata.fornax.onnx.TensorSpec;

import java.util.List;
// --8<-- [end:open]
// --8<-- [start:embed]
import org.liberationdata.fornax.Vectors;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.onnx.Tensor;
import org.liberationdata.fornax.onnx.WordPiece;

import java.lang.foreign.Arena;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
// --8<-- [end:embed]
// --8<-- [start:isolated]
import org.liberationdata.fornax.Isolation;
import org.liberationdata.fornax.WorkerCrashedException;
import org.liberationdata.fornax.onnx.SessionBroken;
// --8<-- [end:isolated]
// --8<-- [start:scan]
import org.liberationdata.fornax.onnx.ModelRefused;
import org.liberationdata.fornax.onnx.OnnxScan;

import java.nio.ByteBuffer;
import java.nio.file.Files;
// --8<-- [end:scan]

/** The snippets of website/src/content/docs/docs/guides/onnx.md: compiled, never run. */
class OnnxGuide {
    void open() {
        // --8<-- [start:open]
        String repo = "onnx-community/sam2.1-hiera-tiny-ONNX";          // SAM 2.1 tiny's image encoder
        var source = new OnnxModel.Source(
                new OnnxModel.Pinned(HfCache.require(repo, "onnx/vision_encoder.onnx"),
                        "4f30aacd3aaefbca81a0b7fe4c1fc96345570ea0a6f80ced599493d1b3be2e8c"),
                List.of(new OnnxModel.Pinned(HfCache.require(repo, "onnx/vision_encoder.onnx_data"),   // its weights
                        "e83df9866a5afe68ea7f0f721f18f65137fc3acbf0da1c74e946d363e09c69cc")));

        try (var encoder = OnnxModel.open(source, OrtSession.Options.defaults())) {
            for (TensorSpec in : encoder.inputs()) {
                System.out.println(in.name() + " " + in.type() + " " + in.shape());   // "pixel_values", FLOAT32, its dimensions
            }
        }
        // --8<-- [end:open]
    }

    void embed() throws Exception {
        // --8<-- [start:embed]
        String repo = "sentence-transformers/all-MiniLM-L6-v2", commit = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41";
        Path modelFile = HfCache.require(new ModelSet.Source(repo, "onnx/model.onnx", commit));
        Path tokenizerFile = HfCache.require(new ModelSet.Source(repo, "tokenizer.json", commit));

        byte[] tokenizerJson = OnnxModel.read(new OnnxModel.Pinned(tokenizerFile,   // checked against its pin as it's read
                "be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037"));
        WordPiece tokenizer = WordPiece.fromTokenizerJson(new String(tokenizerJson, StandardCharsets.UTF_8));
        var source = new OnnxModel.Source(new OnnxModel.Pinned(modelFile,
                "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452"));

        try (var miniLm = OnnxModel.open(source, OrtSession.Options.defaults())) {
            float[] q = embed(miniLm, tokenizer, "How hot does a fornax get?");
            float[] d = embed(miniLm, tokenizer, "A pottery fornax fires stoneware at around 1200 to 1300 degrees Celsius.");
            System.out.println(Vectors.cosine(q, d));
        }
        // --8<-- [end:embed]
    }

    // --8<-- [start:embed]
    /** One text to one vector of 384 floats, length 1, as sentence-transformers makes it. */
    static float[] embed(OnnxModel miniLm, WordPiece tokenizer, String text) {
        WordPiece.Encoding enc = tokenizer.encode(text);              // [CLS] ... [SEP], at most 128 tokens
        int n = enc.ids().length;
        try (var arena = Arena.ofConfined()) {
            Map<String, Tensor> out = miniLm.run(Map.of(
                    "input_ids", Tensor.ofLongs(arena, enc.ids(), 1, n),
                    "attention_mask", Tensor.ofLongs(arena, enc.attentionMask(), 1, n),
                    "token_type_ids", Tensor.ofLongs(arena, enc.typeIds(), 1, n)), arena);
            float[] hidden = out.get("last_hidden_state").floats();  // n tokens × 384
            float[] mean = new float[384];
            for (int t = 0; t < n; t++) for (int i = 0; i < 384; i++) mean[i] += hidden[t * 384 + i];
            for (int i = 0; i < 384; i++) mean[i] /= n;
            return Vectors.normalize(mean);                           // the mean over the tokens, then length 1
        }
    }
    // --8<-- [end:embed]

    void isolated(OnnxModel.Source source, Map<String, Tensor> inputs) {
        // --8<-- [start:isolated]
        try (var model = OnnxModel.open(source, OrtSession.Options.defaults(), Isolation.PROCESS,
                notice -> System.err.println(notice));             // the memory check's warning, if it may not fit
             var arena = Arena.ofConfined()) {
            Map<String, Tensor> out = model.run(inputs, arena);     // tensors cross as bytes; the session lives there
        } catch (SessionBroken e) {
            // the run left ONNX Runtime's state unknown; in a worker, the next run opens the model again
        } catch (WorkerCrashedException e) {
            // ONNX Runtime crashed the worker, not this JVM; the next run starts a new one
        }
        // --8<-- [end:isolated]
    }

    void scan(Path file) throws Exception {
        // --8<-- [start:scan]
        try {
            OnnxScan.Report report = OnnxScan.scan(ByteBuffer.wrap(Files.readAllBytes(file)), OnnxScan.Policy.standard());
            System.out.println(report.opsets() + " " + report.opTypes().keySet());   // opset versions, operator domains
        } catch (ModelRefused e) {
            System.out.println("refused: " + e.getMessage());     // fixed words, never text from the file
        }
        // --8<-- [end:scan]
    }
}
