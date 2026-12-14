package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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

    /** A file in the cache is anyone's: one cut short, or garbage after the magic, has its name's facts alone. */
    @Test void aTruncatedOrGarbageGgufHasItsNameAlone() throws Exception {
        byte[] whole = GgufHeaderTest.gguf(List.of("token_embd.weight"), "general.architecture", "qwen3", "general.file_type", 15L);
        Path cut = Files.write(dir.resolve("cut-Q8_0.gguf"), java.util.Arrays.copyOf(whole, whole.length / 2));
        assertEquals(new PartFacts("Q8_0", Map.of()), PartFacts.of(cut));
        byte[] garbage = new byte[4096];
        new java.util.Random(7).nextBytes(garbage);
        System.arraycopy("GGUF".getBytes(StandardCharsets.US_ASCII), 0, garbage, 0, 4);
        assertEquals(new PartFacts(null, Map.of()), PartFacts.of(Files.write(dir.resolve("garbage.gguf"), garbage)));
        byte[] notJson = new byte[64];
        notJson[0] = 40;   // a header of 40 bytes, of zeros
        assertEquals(new PartFacts(null, Map.of()), PartFacts.of(Files.write(dir.resolve("zeros.safetensors"), notJson)));
    }

    /**
     * A GGUF whose header runs past what a header read takes ({@link RepoIndex#MAX_TABLE_BYTES}, as from the Hub) isn't
     * read: its metadata's strings, each up to a MiB, would otherwise all be kept. Sparse, so it costs no disk.
     */
    @Test void aHeaderOverTheCapIsntRead() throws Exception {
        Path f = dir.resolve("huge-Q8_0.gguf");
        int strings = (int) (RepoIndex.MAX_TABLE_BYTES >> 20) + 2, mib = 1 << 20;
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
            b.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(1).putLong(strings + 1);
            write(ch, b);
            for (int i = 0; i < strings; i++) {
                string(ch, "k" + i);
                write(ch, ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(8).putLong(mib));
                ch.position(ch.position() + mib);   // a MiB of zeros, as a hole
            }
            string(ch, "general.architecture");
            write(ch, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(8));
            string(ch, "qwen3");
            string(ch, "a.weight");
            write(ch, ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putLong(4).putInt(0).putLong(0));
        }
        try (var in = Files.newInputStream(f)) {   // uncapped, the file is a GGUF whose header says it is qwen3's
            assertEquals("qwen3", GgufHeader.table(in).orElseThrow().metadata().get("general.architecture"));
        }
        assertEquals(new PartFacts("Q8_0", Map.of()), PartFacts.of(f));
    }

    /**
     * A GGUF's header is read through the Hub's cap ({@link RepoIndex#maxRead}), not a safetensors file's 8 bytes more:
     * one whose header ends at exactly the cap has its facts, one a byte longer only what its name says.
     */
    @Test void aGgufHeaderIsReadUpToTheHubsCapAndNoFurther() throws Exception {
        long cap = RepoIndex.maxRead(true);
        assertEquals(new PartFacts("Q8_0", Map.of("parameters", 4L)), PartFacts.of(WeightFiles.paddedGguf(dir.resolve("at-cap-Q8_0.gguf"), cap)));
        assertEquals(new PartFacts("Q8_0", Map.of()), PartFacts.of(WeightFiles.paddedGguf(dir.resolve("over-Q8_0.gguf"), cap + 1)));
    }

    private static void string(FileChannel ch, String s) throws java.io.IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        write(ch, ByteBuffer.allocate(8 + b.length).order(ByteOrder.LITTLE_ENDIAN).putLong(b.length).put(b));
    }

    private static void write(FileChannel ch, ByteBuffer b) throws java.io.IOException {
        b.flip();
        while (b.hasRemaining()) ch.write(b);
    }

    @Test void fileTypesAreLlamaCppsNames() {
        assertEquals("Q8_0", PartFacts.fileType(7L).orElseThrow());
        assertEquals("BF16", PartFacts.fileType(32).orElseThrow());
        assertEquals("F8_E4M3", PartFacts.fileType(42L).orElseThrow());   // the newest of the pinned llama.cpp's
        assertEquals("Q4_K_M", PartFacts.fileType(15L | 1024).orElseThrow());   // guessed
        assertTrue(PartFacts.fileType(5L).isEmpty());
        assertTrue(PartFacts.fileType("15").isEmpty());
    }
}
