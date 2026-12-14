package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.fornax4j.hub.WeightFiles.safetensors;
import static org.fornax4j.hub.WeightFiles.shape;
import static org.junit.jupiter.api.Assertions.*;

/** What a part's header says of it (#899), read from synthetic GGUF and safetensors headers. */
class PartFactsTest {
    @TempDir Path dir;

    @Test void aGgufsHeaderGivesItsShapeQuantizationAndTokenizer() throws Exception {
        Path f = Files.write(dir.resolve("chat-Q4_K_M.gguf"), GgufHeaderTest.gguf(List.of("token_embd.weight", "blk.0.attn_q.weight", "output.weight"),
                "general.architecture", "qwen3", "qwen3.block_count", 28L, "qwen3.embedding_length", 1024L,
                "qwen3.context_length", 40960L, "general.file_type", 15L, "tokenizer.ggml.model", "gpt2",
                "tokenizer.ggml.tokens", new String[] {"a", "b", "c", "d", "e"}));
        var facts = PartFacts.of(f);
        assertEquals("Q4_K_M", facts.precision());
        assertEquals(Map.of("architecture", "qwen3", "parameters", 3L, "layers", 28L, "width", 1024L, "contextLength", 40960L,
                "vocabSize", 5L, "quantization", "Q4_K_M", "tokenizer", "gpt2"), facts.facts());
        assertEquals(List.of("architecture", "parameters", "layers", "width", "contextLength", "vocabSize", "quantization", "tokenizer"),
                List.copyOf(facts.facts().keySet()));
    }

    @Test void aGgufWithoutAFileTypeHasItsNamesPrecision() throws Exception {
        Path f = Files.write(dir.resolve("tune-Q8_0.gguf"), WeightFiles.gguf(Map.of("general.architecture", "ltxv"),
                "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8)));
        var facts = PartFacts.of(f);
        assertEquals("Q8_0", facts.precision());
        assertEquals(Map.of("architecture", "ltxv", "parameters", 40L), facts.facts());
    }

    @Test void aSafetensorsTextEncodersHeaderGivesItsLayersAndWidth() throws Exception {
        Path f = Files.write(dir.resolve("encoder-int8-convrot.safetensors"), safetensors(
                "model.embed_tokens.weight", "I8", shape(32, 16),
                "model.layers.0.mlp.weight", "I8", shape(16, 16), "model.layers.0.mlp.weight_scale", "F32", shape(16),
                "model.layers.1.mlp.weight", "I8", shape(16, 16)));
        var facts = PartFacts.of(f);
        assertEquals("int8", facts.precision());
        // the scale is quantization's, not the model's
        assertEquals(Map.of("parameters", 32L * 16 + 2 * 16 * 16, "layers", 2L, "width", 16L), facts.facts());
    }

    @Test void aSafetensorsFileWhoseNameSaysNoPrecisionHasItsTensors() throws Exception {
        Path f = Files.write(dir.resolve("ae.safetensors"), safetensors("decoder.conv.weight", "BF16", shape(4, 4, 3, 3),
                "decoder.conv.bias", "F32", shape(4)));
        assertEquals("bf16", PartFacts.of(f).precision());
        assertEquals(Map.of("parameters", 148L), PartFacts.of(f).facts());
    }

    @Test void aFileNotOnDiskOrUnreadableHasItsNameAlone() throws Exception {
        assertEquals(new PartFacts("fp8_e4m3fn", Map.of()), PartFacts.named("split_files/diffusion_models/q_fp8_e4m3fn.safetensors"));
        assertEquals(new PartFacts("Q4_K_M", Map.of()), PartFacts.named("a/model-q4_k_m.gguf"));
        assertEquals(new PartFacts(null, Map.of()), PartFacts.named("onnx/model.onnx"));
        Path damaged = Files.write(dir.resolve("x-bf16.safetensors"), new byte[] {1, 2, 3});
        assertEquals(new PartFacts("bf16", Map.of()), PartFacts.of(damaged));
        assertEquals(new PartFacts(null, Map.of()), PartFacts.of(dir.resolve("missing.gguf")));
    }

    @Test void fileTypesAreLlamaCppsNames() {
        assertEquals("Q8_0", PartFacts.fileType(7L).orElseThrow());
        assertEquals("BF16", PartFacts.fileType(32).orElseThrow());
        assertEquals("Q4_K_M", PartFacts.fileType(15L | 1024).orElseThrow());   // guessed
        assertTrue(PartFacts.fileType(5L).isEmpty());
        assertTrue(PartFacts.fileType("15").isEmpty());
    }
}
