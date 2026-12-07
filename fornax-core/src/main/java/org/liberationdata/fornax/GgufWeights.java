package org.liberationdata.fornax;

import org.liberationdata.fornax.hub.GgufFiles;
import org.liberationdata.fornax.hub.GgufHeader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The bytes of a GGUF language model that llama.cpp must put in GPU memory when every layer goes there, read from the
 * headers of its files. It is the least it can be: the layers' tensors, and not
 * <ul>
 *   <li>the token embeddings, which stay on the CPU, where they can be read from the file;</li>
 *   <li>the layers that predict ahead ({@code nextn_predict_layers}, the last ones), which may be skipped;</li>
 *   <li>a tensor over 1 GiB, which is all a Vulkan driver must allow in one buffer (past its limit llama.cpp keeps the
 *       tensor on the CPU), and over 4 GiB may be read as it is used;</li>
 *   <li>a tensor of a type that not every GPU backend runs (TQ1_0, say), which llama.cpp keeps on the CPU.</li>
 * </ul>
 */
final class GgufWeights {
    private GgufWeights() {}

    /** ggml's types that every GPU backend multiplies: F32 to IQ4_XS but the gone and Q8_1, Q8_K; IQ1_M, BF16, MXFP4. */
    private static final Set<Long> ON_GPU = Set.of(0L, 1L, 2L, 3L, 6L, 7L, 8L, 10L, 11L, 12L, 13L, 14L, 16L, 17L, 18L, 19L, 20L, 21L,
            22L, 23L, 29L, 30L, 39L);
    /** A sliding window (gemma3, gpt-oss) makes no difference: llama.cpp's default, which Fornax keeps, is a full cache for it. */
    private static final Set<String> KV_OF_EVERY_LAYER = Set.of("llama", "qwen2", "qwen2moe", "qwen3", "qwen3moe", "qwen3vl", "mistral3",
            "gemma3", "gpt-oss");
    private static final long LARGEST = 1L << 30, LAZY = 4L << 30;
    private static final Pattern LAYER = Pattern.compile("blk\\.(\\d{1,9})\\..*");

    /** Every file of the model gguf is, or is the first of. */
    static List<Path> files(Path gguf) {
        List<Path> out = GgufFiles.allParts(List.of(gguf.getFileName().toString())).stream().map(gguf::resolveSibling).toList();
        return out.isEmpty() ? List.of(gguf) : out;
    }

    /** The bytes; 0 when the files can't be read as a GGUF model's, so nothing is known. */
    static long onGpu(Path gguf) { return onGpu(gguf, LARGEST); }

    /**
     * What is wanted there rather than certain to be: with the tensors up to 4 GiB, as a mixture of experts' are, which most
     * drivers allow, and the output matrix, which is the token embeddings again where a model has none of its own.
     */
    static long wanted(Path gguf) { return onGpu(gguf, LAZY); }

    private static long onGpu(Path gguf, long largest) {
        try {
            List<Tensor> all = new ArrayList<>();
            long[] layers = new long[4];   // all of them, the last that predict ahead; then kvOfEveryLayer's two
            for (Path f : files(gguf)) read(f, all, layers);
            long end = layers[0] - layers[1], bytes = 0;
            for (Tensor t : all) {
                Matcher m = LAYER.matcher(t.name);
                if (m.matches() && Long.parseLong(m.group(1)) < end && t.bytes <= largest) bytes += t.bytes;
            }
            if (largest > LARGEST && bytes > 0) {
                String output = all.stream().anyMatch(t -> t.name.equals("output.weight")) ? "output.weight" : "token_embd.weight";
                for (Tensor t : all) if (t.name.equals(output) && t.bytes <= largest) bytes += t.bytes;
            }
            return bytes;
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return 0;
        }
    }

    /**
     * Whether the KV cache is every layer's at one size, as it is estimated: an architecture llama.cpp's source says so
     * of, whose layers have the same number of heads, all but a quarter at most a cache. Not known to be, for any other or when the files can't be read.
     */
    static boolean kvOfEveryLayer(Path gguf) {
        try {
            long[] layers = new long[4];
            read(files(gguf).get(0), new ArrayList<>(), layers);   // llama.cpp goes by the first file's keys
            return layers[2] == 1 && layers[3] == 0 && layers[1] <= layers[0] / 4;   // those that predict ahead have none
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return false;
        }
    }

    private record Tensor(String name, long bytes) {}

    /** The file's tensors into out, with the bytes each takes on the GPU; its layer counts into layers, as onGpu says. */
    private static void read(Path file, List<Tensor> out, long[] layers) throws IOException {
        long size = Files.size(file);
        GgufHeader.Contents h = GgufHeader.contents(file);
        for (var e : h.metadata().entrySet()) {
            String key = e.getKey();
            if (!(e.getValue() instanceof Number n) || e.getValue() instanceof Float || e.getValue() instanceof Double) continue;
            if (ofModel(key, ".block_count")) layers[0] = n.longValue();
            else if (ofModel(key, ".nextn_predict_layers")) layers[1] = n.longValue();
        }
        if (KV_OF_EVERY_LAYER.contains(String.valueOf(h.metadata().get("general.architecture")))) layers[2] = 1;
        for (String key : h.arrays())
            if (ofModel(key, ".attention.head_count") || ofModel(key, ".attention.head_count_kv")) layers[3] = 1;
        long[] bytes = h.tensorBytes(size);
        for (int i = 0; i < bytes.length; i++) {
            GgufHeader.Tensor t = h.tensors().get(i);
            out.add(new Tensor(t.name(), ON_GPU.contains(t.type()) ? bytes[i] : 0));
        }
    }

    /** Whether the key is the architecture's own, and not a part's ({@code lfm2.decision.block_count}). */
    private static boolean ofModel(String key, String name) { return key.endsWith(name) && key.indexOf('.') == key.length() - name.length(); }
}
