package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GgufWeightsTest {
    @TempDir Path dir;

    private final ByteArrayOutputStream head = new ByteArrayOutputStream();
    private int keys;

    private record T(String name, long offset, int type) {
        T(String name, long offset) { this(name, offset, 0); }
    }

    private void u32(long v) { head.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) v).array()); }
    private void u64(long v) { head.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()); }
    private void str(String s) { u64(s.length()); head.writeBytes(s.getBytes(StandardCharsets.UTF_8)); }
    private void key(String k, int type) { str(k); u32(type); keys++; }
    private void number(String k, long v) { key(k, 4); u32(v); }

    /** The file, with data of that many bytes after the header, as a sparse file. */
    private Path file(String name, int align, long data, T... tensors) throws IOException {
        for (T t : tensors) { str(t.name); u32(2); u64(1); u64(1); u32(t.type); u64(t.offset); }
        byte[] rest = head.toByteArray();
        head.reset();
        u32(0x46554747); u32(3); u64(tensors.length); u64(keys);
        head.writeBytes(rest);
        Path p = Files.write(dir.resolve(name), head.toByteArray());
        long start = Math.ceilDiv(head.size(), align) * (long) align;
        try (var f = new java.io.RandomAccessFile(p.toFile(), "rw")) { f.setLength(start + data); }
        head.reset();
        keys = 0;
        return p;
    }

    @Test void theLayersAreCountedAndNotWhatStaysOnTheCpu() throws IOException {
        key("general.architecture", 8); str("qwen3");
        key("tokenizer.ggml.tokens", 9); u32(8); u64(2); str("a"); str("bc");
        key("tokenizer.ggml.scores", 9); u32(6); u64(3); u32(0); u32(0); u32(0);
        key("x.flag", 7); head.write(1);
        number("qwen3.block_count", 3);
        number("qwen3.nextn_predict_layers", 1);
        // out of order in the header, and layer 2 predicts ahead
        Path p = file("m.gguf", 32, 6400, new T("blk.1.a.weight", 3200), new T("token_embd.weight", 0), new T("blk.0.a.weight", 1600),
                new T("output.weight", 6336), new T("blk.2.a.weight", 4800));
        assertEquals(1600 + 1600, GgufWeights.onGpu(p));
    }

    /** The data starts where the file's own alignment says, wherever in it the header ends. */
    @Test void theAlignmentIsTheFiles() throws IOException {
        for (int pad = 1; pad <= 256; pad++) {
            number("general.alignment", 256);
            number("llama.block_count", 1);
            key("general.x", 8); str("x".repeat(pad));
            assertEquals(1000, GgufWeights.onGpu(file("m.gguf", 256, 1000, new T("blk.0.a", 0))), "padded by " + pad);
        }
    }

    @Test void theLastTensorEndsWithTheFile() throws IOException {
        number("general.alignment", 64);
        number("llama.block_count", 1);
        assertEquals(1000, GgufWeights.onGpu(file("m.gguf", 64, 1064, new T("output.weight", 0), new T("blk.0.a", 64))));
    }

    @Test void aTensorReadAsUsedIsNotCounted() throws IOException {
        number("llama.block_count", 1);
        long big = (4L << 30) + 32;
        assertEquals(64, GgufWeights.onGpu(file("m.gguf", 32, big + 64, new T("blk.0.lazy", 0), new T("blk.0.a", big))));
    }

    /** A Vulkan driver must allow a buffer of 1 GiB, and llama.cpp keeps a tensor past its limit on the CPU. */
    @Test void onlyATensorThatFitsInAnyBufferIsCounted() throws IOException {
        long gib = 1L << 30;
        number("llama.block_count", 1);
        assertEquals(gib, GgufWeights.onGpu(file("m.gguf", 32, 2 * gib + 32, new T("blk.0.a", 0), new T("blk.0.b", gib))));
    }

    /** A mixture of experts has them in tensors that may be over 1 GiB: wanted on the GPU, though not certain to be there. */
    @Test void whatIsWantedOnTheGpuIsMoreThanWhatIsCertain() throws IOException {
        long gib = 1L << 30, all = 5 * gib + 96;
        number("llama.block_count", 1);
        Path p = file("m.gguf", 32, all, new T("blk.0.a", 0), new T("blk.0.ffn_gate_exps", 64), new T("token_embd.weight", 5 * gib + 64));
        assertEquals(64 + 32, GgufWeights.wanted(p));   // past 4 GiB it may be read as it is used
        number("llama.block_count", 1);
        p = file("m.gguf", 32, 4 * gib + 96, new T("blk.0.a", 0), new T("blk.0.ffn_gate_exps", 64), new T("token_embd.weight", 4 * gib + 64));
        assertEquals(4 * gib + 64 + 32, GgufWeights.wanted(p));
        var gpu = java.util.Optional.of(true);
        long files = Files.size(p);
        assertEquals(new Memory.Need(64, files + 300, 4 * gib + 64 + 32 + 300), MemoryCheck.need(p, -1, gpu, files, 100, 200));
        for (int some : new int[]{0, 5}) assertEquals(new Memory.Need(0, files + 300), MemoryCheck.need(p, some, gpu, files, 100, 200));
        assertEquals(new Memory.Need(0, files + 300), MemoryCheck.need(p, -1, java.util.Optional.empty(), files, 100, 200));
        Files.writeString(p, "not one");
        assertEquals(new Memory.Need(0, 307), MemoryCheck.need(p, -1, gpu, 7, 100, 200));   // nothing known of its layers
    }

    /** llama.cpp puts it there with the layers, and where it is the token embeddings, a copy of those. */
    @Test void theOutputMatrixIsWantedOnTheGpuToo() throws IOException {
        number("llama.block_count", 1);
        Path p = file("m.gguf", 32, 192, new T("token_embd.weight", 0), new T("blk.0.a", 96), new T("output.weight", 128));
        assertEquals(32 + 64, GgufWeights.wanted(p));
        assertEquals(32, GgufWeights.onGpu(p));   // it refuses nothing
        number("llama.block_count", 1);
        p = file("m.gguf", 32, 192, new T("token_embd.weight", 0), new T("blk.0.a", 96), new T("output_norm.weight", 128));
        assertEquals(32 + 96, GgufWeights.wanted(p));
        assertEquals(32, GgufWeights.onGpu(p));
        number("llama.block_count", 1);   // one of its own that stays on the CPU: the embeddings aren't there in its place
        assertEquals(32, GgufWeights.wanted(file("m.gguf", 32, 192, new T("blk.0.a", 0), new T("token_embd.weight", 32), new T("output.weight", 128, 34))));
        assertEquals(0, GgufWeights.wanted(file("m.gguf", 32, 64, new T("output.weight", 0))));   // nothing known of its layers
        long most = 4L << 30;
        for (long size : new long[]{most, most + 32}) {   // past 4 GiB it may not be
            number("llama.block_count", 1);
            p = file("m.gguf", 32, 32 + size, new T("blk.0.a", 0), new T("output.weight", 32));
            assertEquals(size > most ? 32 : 32 + most, GgufWeights.wanted(p));
        }
    }

    @Test void aTypeThatStaysOnTheCpuIsNotCounted() throws IOException {
        for (int type : new int[]{34, 35, 99}) {   // TQ1_0 and TQ2_0, which CUDA and HIP don't run, and one yet to come
            number("llama.block_count", 1);
            assertEquals(64, GgufWeights.onGpu(file("m.gguf", 32, 1024, new T("blk.0.a", 0, type), new T("blk.0.b", 960, 12))));
        }
    }

    /** One of no bytes is where the next begins, and the header doesn't say which of them has the bytes. */
    @Test void tensorsInOnePlaceAreNotCountedTwice() throws IOException {
        for (int together : new int[]{2, 3}) {
            number("llama.block_count", 1);
            T[] t = new T[together + 1];
            for (int i = 0; i < together; i++) t[i] = new T("blk.0.a" + i, 0);
            t[together] = new T("blk.0.b", 96);
            assertEquals(32, GgufWeights.onGpu(file("m.gguf", 32, 128, t)));
        }
    }

    /**
     * The header's sizes of the tensors (GgufHeader.Contents.tensorBytes, which this class and the song engines' sizing
     * read): to the next tensor's offset in the file, whatever order the table lists them in; to the end of the file
     * for the last; none for tensors that share an offset; refused past the end.
     */
    @Test void eachTensorsBytesAreToTheNextOrTheEnd() throws IOException {
        Path p = file("m.gguf", 32, 1000, new T("c", 900), new T("a", 0), new T("b", 64), new T("b2", 64), new T("d", 96));
        var h = org.liberationdata.fornax.hub.GgufHeader.contents(p);
        assertArrayEquals(new long[] {100, 64, 0, 0, 804}, h.tensorBytes(Files.size(p)));
        assertThrows(IOException.class, () -> h.tensorBytes(Files.size(p) - 101), "c ends past the end");
    }

    @Test void everyFileOfASplitModelIsCounted() throws IOException {
        number("llama.block_count", 2);
        Path first = file("m-00001-of-00002.gguf", 32, 320, new T("blk.0.a", 0));
        file("m-00002-of-00002.gguf", 32, 640, new T("blk.1.a", 0));
        assertEquals(List.of(first, dir.resolve("m-00002-of-00002.gguf")), GgufWeights.files(first));
        assertEquals(960, GgufWeights.onGpu(first));
        Files.delete(dir.resolve("m-00002-of-00002.gguf"));
        assertEquals(0, GgufWeights.onGpu(first));
    }

    /** A name that says it is one of none, which the list of a split model's files would be empty for. */
    @Test void aFileNamedAsOneOfNoneIsTheWholeModel() throws IOException {
        architecture("llama");
        number("llama.block_count", 1);
        Path p = file("m-00001-of-00000.gguf", 32, 64, new T("blk.0.a", 0));
        assertEquals(List.of(p), GgufWeights.files(p));
        assertEquals(64, GgufWeights.onGpu(p));
        assertEquals(true, GgufWeights.kvOfEveryLayer(p));
    }

    @Test void theNamesOfASplitModelsFilesAreInPlainDigits() {
        var before = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"));
        try {
            assertEquals(List.of(dir.resolve("m-00001-of-00002.gguf"), dir.resolve("m-00002-of-00002.gguf")),
                    GgufWeights.files(dir.resolve("m-00001-of-00002.gguf")));
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    /** A decision head's layers are counted apart from the model's. */
    @Test void onlyTheModelsOwnLayerCountIsRead() throws IOException {
        number("lfm2.block_count", 1);
        number("lfm2.decision.block_count", 2);
        assertEquals(64, GgufWeights.onGpu(file("m.gguf", 32, 128, new T("blk.0.a", 0), new T("blk.1.a", 64))));
        number("lfm2.block_count", 2);
        number("lfm2.decision.block_count", 1);
        assertEquals(128, GgufWeights.onGpu(file("m.gguf", 32, 128, new T("blk.0.a", 0), new T("blk.1.a", 64))));
    }

    @Test void nothingIsKnownOfAFileThatIsNotOneOrIsCut() throws IOException {
        assertEquals(0, GgufWeights.onGpu(dir.resolve("absent.gguf")));
        assertEquals(0, GgufWeights.onGpu(Files.writeString(dir.resolve("text.gguf"), "not a GGUF at all")));
        number("llama.block_count", 1);
        Path p = file("m.gguf", 32, 0, new T("blk.0.a", 0));
        byte[] all = Files.readAllBytes(p);
        for (int n = 0; n < all.length - 32; n++)
            assertEquals(0, GgufWeights.onGpu(Files.write(dir.resolve("cut.gguf"), java.util.Arrays.copyOf(all, n))), "cut at " + n);
        number("llama.block_count", 1);
        assertEquals(0, GgufWeights.onGpu(file("past.gguf", 32, 64, new T("blk.0.a", 96))));
        number("llama.block_count", 1);
        number("general.alignment", 0);
        assertEquals(0, GgufWeights.onGpu(file("align.gguf", 32, 64, new T("blk.0.a", 0))));
        number("llama.block_count", 1);
        key("general.x", 9); u32(9); u64(1);
        assertEquals(0, GgufWeights.onGpu(file("nested.gguf", 32, 64, new T("blk.0.a", 0))));
        number("llama.block_count", 1);
        key("general.x", 13);
        assertEquals(0, GgufWeights.onGpu(file("type.gguf", 32, 64, new T("blk.0.a", 0))));
        number("llama.block_count", 1);
        key("general.x", 8); u64(-1);
        assertEquals(0, GgufWeights.onGpu(file("length.gguf", 32, 64, new T("blk.0.a", 0))));
    }

    /** Counts and lengths far past what the file holds: nothing is allocated for them, and nothing is known. */
    @Test void aHeaderThatAsksForTooMuchIsNotBelieved() throws IOException {
        u32(0x46554747); u32(3); u64(1L << 40); u64(0);   // tensors
        assertEquals(0, GgufWeights.onGpu(Files.write(dir.resolve("tensors.gguf"), head.toByteArray())));
        head.reset();
        u32(0x46554747); u32(3); u64(0); u64(Long.MAX_VALUE);   // keys
        assertEquals(0, GgufWeights.onGpu(Files.write(dir.resolve("keys.gguf"), head.toByteArray())));
        head.reset();
        number("llama.block_count", 1);
        u64(1L << 40); keys++;   // a key's name
        assertEquals(0, GgufWeights.onGpu(file("name.gguf", 32, 64, new T("blk.0.a", 0))));
        for (int of : new int[]{4, 8}) {   // numbers, whose bytes overflow a long, and strings
            number("llama.block_count", 1);
            key("general.x", 9); u32(of); u64(Long.MAX_VALUE);
            assertEquals(0, GgufWeights.onGpu(file("array.gguf", 32, 64, new T("blk.0.a", 0))), "of " + of);
        }
    }

    /** ggml refuses a tensor's name of 64 bytes or more, so there is no model to count; and it is read no further. */
    @Test void aTensorNameLongerThanGgmlsIsNotAModel() throws IOException {
        for (int n : new int[]{63, 64}) {
            number("llama.block_count", 1);
            assertEquals(n < 64 ? 64 : 0, GgufWeights.onGpu(file("m.gguf", 32, 64, new T("blk.0." + "a".repeat(n - 6), 0))), n + " bytes");
        }
    }

    @Test void withoutALayerCountNothingIsKnown() throws IOException {
        assertEquals(0, GgufWeights.onGpu(file("m.gguf", 32, 64, new T("blk.0.a", 0))));
    }

    /** A language model with a KV cache estimated at far more than there is, on a made-up GPU whose memory is read. */
    private boolean saidToBeProbable(Path gguf) throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(!GpuCheck.allowCpu() && !MemoryCheck.mayHideGpu(System.getenv()) && !MemoryCheck.off());
        var machine = MadeUp.unified(new Memory.Room(60L << 30, 64L << 30));
        System.setProperty("fornax.fornax_fake.lib", Files.writeString(dir.resolve("fake.so"), "libvulkan.so.1").toString());
        try {
            var said = new java.util.ArrayList<String>();
            MemoryCheck.languageModel("fornax_fake", gguf, List.of(), -1, () -> 1L << 60, said::add, machine);
            assertEquals(1, said.size());
            assertEquals(true, said.get(0).contains("KV cache 1152921504.6 GB, estimated"), said.get(0));   // counted all the same
            return said.get(0).startsWith("m.gguf probably won't fit");
        } finally {
            System.clearProperty("fornax.fornax_fake.lib");
        }
    }

    private void architecture(String name) { key("general.architecture", 8); str(name); }

    @Test void aKvCacheOfEveryLayerCanMakeItProbable() throws IOException {
        architecture("llama");
        number("llama.block_count", 1);
        assertEquals(true, saidToBeProbable(file("m.gguf", 32, 64, new T("blk.0.a", 0))));
    }

    /** The estimate is every layer's, several times what Qwen3.5 takes: three of its four layers are recurrent. */
    @Test void aKvCacheOfSomeLayersDoesNot() throws IOException {
        architecture("qwen35");
        number("qwen35.block_count", 1);
        assertEquals(false, saidToBeProbable(file("m.gguf", 32, 64, new T("blk.0.a", 0))));
    }

    @Test void onlyAKnownArchitecturesKvCacheIsEveryLayers() throws IOException {
        for (String a : List.of("llama", "qwen2", "qwen2moe", "qwen3", "qwen3moe", "qwen3vl", "mistral3", "gemma3", "gpt-oss", "rwkv7", "qwen35", "Llama", "")) {
            architecture(a);
            assertEquals(!List.of("rwkv7", "qwen35", "Llama", "").contains(a), GgufWeights.kvOfEveryLayer(file("m.gguf", 32, 64, new T("blk.0.a", 0))), a);
        }
        number("llama.block_count", 1);   // no architecture
        assertEquals(false, GgufWeights.kvOfEveryLayer(file("m.gguf", 32, 64, new T("blk.0.a", 0))));
        assertEquals(false, GgufWeights.kvOfEveryLayer(dir.resolve("absent.gguf")));
        for (String k : List.of("head_count", "head_count_kv")) {
            architecture("llama");
            number("llama.attention." + k, 8);
            assertEquals(true, GgufWeights.kvOfEveryLayer(file("m.gguf", 32, 64, new T("blk.0.a", 0))), k);
            architecture("llama");
            key("llama.attention." + k, 9); u32(5); u64(2); u32(8); u32(0);
            assertEquals(false, GgufWeights.kvOfEveryLayer(file("m.gguf", 32, 64, new T("blk.0.a", 0))), k);
        }
    }

    /** Layers that predict ahead have no cache, but are in the estimate, which may be a third over. */
    @Test void aKvCacheOfFewerThanThreeQuartersOfTheLayersIsNotEveryLayers() throws IOException {
        for (int ahead : new int[]{1, 2, 3}) {
            number("qwen3.nextn_predict_layers", ahead);
            number("qwen3.block_count", 8);
            architecture("qwen3");   // in any order
            assertEquals(ahead <= 2, GgufWeights.kvOfEveryLayer(file("m.gguf", 32, 64, new T("blk.0.a", 0))), ahead + " ahead");
        }
    }

    @Test void theArchitectureIsTheFirstFilesOfASplitModel() throws IOException {
        for (String first : List.of("qwen35", "llama")) {
            architecture(first);
            Path p = file("m-00001-of-00002.gguf", 32, 64, new T("blk.0.a", 0));
            architecture(first.equals("llama") ? "qwen35" : "llama");
            file("m-00002-of-00002.gguf", 32, 64, new T("blk.1.a", 0));
            assertEquals(first.equals("llama"), GgufWeights.kvOfEveryLayer(p), first);
        }
    }

    /** What must be on the GPU, which is what refuses, doesn't depend on the architecture's name. */
    @Test void anArchitectureOfAnyLengthOrTypeIsPassedOver() throws IOException {
        architecture("llama".repeat(1 << 18));
        number("llama.block_count", 1);
        Path p = file("long.gguf", 32, 64, new T("blk.0.a", 0));
        assertEquals(64, GgufWeights.onGpu(p));
        assertEquals(false, GgufWeights.kvOfEveryLayer(p));
        key("general.architecture", 9); u32(8); u64(1); str("llama");
        number("llama.block_count", 1);
        p = file("array.gguf", 32, 64, new T("blk.0.a", 0));
        assertEquals(64, GgufWeights.onGpu(p));
        assertEquals(false, GgufWeights.kvOfEveryLayer(p));
    }
}
