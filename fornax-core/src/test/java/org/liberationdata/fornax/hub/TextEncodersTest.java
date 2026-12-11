package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** {@link TextEncoders}: a replacement text encoder checked against an image set's own, from headers alone (#758). */
class TextEncodersTest {
    @TempDir Path dir;

    Path gguf(String name, String arch, long width, long layers) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", arch,
                arch + ".embedding_length", width, arch + ".block_count", layers));
    }

    /** A safetensors header naming the tensors given (no data after it: the header is all a check reads). */
    Path safetensors(String name, String json) throws Exception {
        byte[] h = json.getBytes(StandardCharsets.UTF_8);
        var out = new ByteArrayOutputStream();
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(h.length).array());
        out.write(h);
        return Files.write(dir.resolve(name), out.toByteArray());
    }

    /** A Qwen3 4B's language model, as Comfy-Org's text encoders name it, with a vision tower whose blocks don't count. */
    Path qwen3Safetensors(String name, int width, int layers) throws Exception {
        var sb = new StringBuilder("{\"__metadata__\": {}, \"model.embed_tokens.weight\": {\"dtype\": \"BF16\", \"shape\": [151936, "
                + width + "], \"data_offsets\": [0, 0]}");
        for (int i = 0; i < layers; i++)
            sb.append(", \"model.layers.").append(i).append(".mlp.up_proj.weight\": {\"dtype\": \"BF16\", \"shape\": [1, 1], \"data_offsets\": [0, 0]}");
        sb.append(", \"visual.blocks.0.attn.weight\": {\"dtype\": \"BF16\", \"shape\": [1, 1], \"data_offsets\": [0, 0]}");
        return safetensors(name, sb.append('}').toString());
    }

    @Test void aGgufsShapeIsItsArchitectureWidthAndLayers() throws Exception {
        assertEquals(Optional.of(new TextEncoders.Shape("qwen3vl", 2560, 36)), TextEncoders.shape(gguf("vl.gguf", "qwen3vl", 2560, 36)));
    }

    @Test void aSafetensorsShapeIsItsEmbeddingWidthAndItsLanguageModelsBlocks() throws Exception {
        assertEquals(Optional.of(new TextEncoders.Shape(null, 2560, 36)), TextEncoders.shape(qwen3Safetensors("q.safetensors", 2560, 36)));
    }

    @Test void aFileOfNeitherKindOrWithoutTheKeysHasNoShape() throws Exception {
        assertEquals(Optional.empty(), TextEncoders.shape(Files.writeString(dir.resolve("x.gguf"), "not a model")));
        assertEquals(Optional.empty(), TextEncoders.shape(Files.write(dir.resolve("arch.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3vl"))));
        assertEquals(Optional.empty(), TextEncoders.shape(safetensors("none.safetensors", "{\"a.weight\": {\"shape\": [1, 2]}}")));
        assertEquals(Optional.empty(), TextEncoders.shape(safetensors("list.safetensors", "[1, 2]")));
    }

    @Test void theSameShapeFits() throws Exception {
        assertEquals(Optional.empty(), TextEncoders.mismatch(gguf("own.gguf", "qwen3vl", 2560, 36), gguf("fine-tune.gguf", "qwen3vl", 2560, 36)));
        // a safetensors encoder names no architecture, so a GGUF of the same width and depth fits it
        assertEquals(Optional.empty(), TextEncoders.mismatch(qwen3Safetensors("own.safetensors", 2560, 36), gguf("q.gguf", "qwen3", 2560, 36)));
    }

    @Test void anotherArchitectureWidthOrDepthIsRefusedNamingBoth() throws Exception {
        Path own = gguf("own.gguf", "qwen3vl", 2560, 36);
        String arch = TextEncoders.mismatch(own, gguf("text-only.gguf", "qwen3", 2560, 36)).orElseThrow();
        assertEquals("text-only.gguf doesn't fit in place of own.gguf: it is qwen3, 2560 wide, 36 layers, and the image "
                + "model was trained with qwen3vl, 2560 wide, 36 layers", arch);
        assertTrue(TextEncoders.mismatch(own, gguf("small.gguf", "qwen3vl", 2048, 28)).orElseThrow().contains("2048 wide, 28 layers"));
        assertTrue(TextEncoders.mismatch(qwen3Safetensors("own.safetensors", 2560, 36), gguf("8b.gguf", "qwen3", 4096, 36)).isPresent());
    }

    @Test void aReplacementThatCantBeReadIsRefusedAndAnUnreadableOwnChecksNothing() throws Exception {
        Path own = gguf("own.gguf", "qwen3vl", 2560, 36);
        String why = TextEncoders.mismatch(own, Files.writeString(dir.resolve("notes.txt"), "hello")).orElseThrow();
        assertTrue(why.startsWith("notes.txt isn't a text encoder Fornax4j can read"), why);
        assertEquals(Optional.empty(), TextEncoders.mismatch(Files.writeString(dir.resolve("odd.bin"), "?"), own));
    }
}
