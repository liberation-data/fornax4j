package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Crafted GGUF headers, read by the native library. Needs no model. */
@Models({})
class GgufHeaderIT {
    @TempDir Path dir;

    /** A GGUF without tensors, whose one key is general.architecture as a uint32: the engine asserts it's a string. */
    @Test
    void anArchitectureThatIsntAStringDoesntAbort() throws Exception {
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new File(lib, System.mapLibraryName("fornax_llama")).isFile(), "native library not built");
        byte[] key = "general.architecture".getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        b.put("GGUF".getBytes(StandardCharsets.UTF_8)).putInt(3).putLong(0).putLong(1).putLong(key.length).put(key).putInt(4).putInt(7);
        Path f = Files.write(dir.resolve("a.gguf"), b.array());
        // Reading a header needs no GPU, and CI runners have none: don't let Fornax's GPU check refuse the library.
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try {
            assertEquals(0, LlamaModel.kvCacheBytes(f.toString(), 4096));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }

    /**
     * A sliding-window model's KV cache, with its window cache as large as the context and without (#1043): gpt-oss-20b's
     * header (every other layer a window layer of 128 tokens, by llama.cpp's default for the architecture) at 64K tokens
     * comes to about 1.6 GB more with it; its window layers' each sequence's window and a ubatch, 640 cells, rounded up to
     * 768, without. A pattern the header gives layer by layer counts those layers. A model with no window is the same.
     */
    @Test
    void aFullWindowCacheCostsTheWindowLayersTheirWholeContext() throws Exception {
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new File(lib, System.mapLibraryName("fornax_llama")).isFile(), "native library not built");
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try {
            Map<String, Object> keys = new LinkedHashMap<>();
            keys.put("general.architecture", "gpt-oss");
            keys.put("gpt-oss.block_count", 24);
            keys.put("gpt-oss.embedding_length", 2880);
            keys.put("gpt-oss.attention.head_count", 64);
            keys.put("gpt-oss.attention.head_count_kv", 8);
            keys.put("gpt-oss.attention.key_length", 64);
            keys.put("gpt-oss.attention.value_length", 64);
            keys.put("gpt-oss.attention.sliding_window", 128);
            String gptOss = Files.write(dir.resolve("gpt-oss.gguf"), gguf(keys)).toString();
            long perCell = 8 * (64 + 64) * 2;   // a layer's F16 keys and values for one token
            long full = LlamaModel.kvCacheBytes(gptOss, 65536, 1, true), window = LlamaModel.kvCacheBytes(gptOss, 65536, 1, false);
            assertEquals(24 * 65536 * perCell, full);
            assertEquals(LlamaModel.kvCacheBytes(gptOss, 65536), full, "what the other constructors load");
            assertEquals(12 * 65536 * perCell + 12 * 768 * perCell, window);
            assertEquals(1.6, (full - window) / 1e9, 0.05, "gpt-oss-20b at 64K: about 1.6 GB for prompt reuse");
            // four slots of 8192 tokens: each its own window
            assertEquals(12 * 4 * 8192 * perCell + 12 * 4 * 768 * perCell, LlamaModel.kvCacheBytes(gptOss, 4 * 8192, 4, false));
            assertEquals(24 * 4 * 8192 * perCell, LlamaModel.kvCacheBytes(gptOss, 4 * 8192, 4, true));
            // a context no larger than the window and a ubatch: the window cache is the context's size anyway
            assertEquals(LlamaModel.kvCacheBytes(gptOss, 512, 1, true), LlamaModel.kvCacheBytes(gptOss, 512, 1, false));

            // the header's own pattern, a flag a layer: 5 of 6 window layers (Gemma 3's)
            Map<String, Object> maple = new LinkedHashMap<>();
            keys.forEach((k, v) -> maple.put(k.replace("gpt-oss.", "maple."), v));
            maple.put("general.architecture", "maple");
            boolean[] pattern = new boolean[24];
            for (int i = 0; i < 24; i++) pattern[i] = i % 6 != 5;
            maple.put("maple.attention.sliding_window_pattern", pattern);
            String patterned = Files.write(dir.resolve("maple.gguf"), gguf(maple)).toString();
            assertEquals(4 * 65536 * perCell + 20 * 768 * perCell, LlamaModel.kvCacheBytes(patterned, 65536, 1, false));

            // no window: the same either way
            keys.remove("gpt-oss.attention.sliding_window");
            String plain = Files.write(dir.resolve("plain.gguf"), gguf(keys)).toString();
            assertEquals(24 * 65536 * perCell, LlamaModel.kvCacheBytes(plain, 65536, 1, false));
            assertEquals(LlamaModel.kvCacheBytes(plain, 65536, 1, true), LlamaModel.kvCacheBytes(plain, 65536, 1, false));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }

    /** A GGUF of these keys and no tensors: strings, uint32s (as Integer) and bool arrays. */
    static byte[] gguf(Map<String, Object> keys) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("GGUF".getBytes(StandardCharsets.UTF_8));
        out.writeBytes(le(4).putInt(3).array());
        out.writeBytes(le(16).putLong(0).putLong(keys.size()).array());
        keys.forEach((k, v) -> {
            string(out, k);
            switch (v) {
                case String str -> { out.writeBytes(le(4).putInt(8).array()); string(out, str); }
                case Integer i -> out.writeBytes(le(8).putInt(4).putInt(i).array());
                case boolean[] flags -> {
                    out.writeBytes(le(16).putInt(9).putInt(7).putLong(flags.length).array());
                    for (boolean f : flags) out.write(f ? 1 : 0);
                }
                default -> throw new IllegalArgumentException(k + ": " + v);
            }
        });
        return out.toByteArray();
    }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(le(8).putLong(b.length).array());
        out.writeBytes(b);
    }
}
