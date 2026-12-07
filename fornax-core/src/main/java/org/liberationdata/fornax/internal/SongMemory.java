package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;

import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

/**
 * The working memory of a song engine (acestep.cpp, yue2.cpp), the terms both song providers size theirs from
 * ({@code AceStepProvider}'s and {@code Yue2Provider}'s {@code extraBytes}): what generating a song holds besides the
 * weights, which the pool counts from the files. Both engines are ggml graphs over the same parts, so the terms are
 * one set of rules, each read off the engines' sources:
 * <ul>
 *   <li>a language model's KV cache ({@link #kvBytes}), F16, as {@code qwen3-lm.h} allocates it;</li>
 *   <li>a transformer's activations ({@link #activations}) and an attention mask ({@link #mask}), the compute buffer
 *       ggml's allocator reserves for one forward pass over so many tokens;</li>
 *   <li>the VAE's decode of one tile ({@link #vaeTile});</li>
 *   <li>the song's samples ({@link #samples}).</li>
 * </ul>
 * Each module keeps its compute buffer, and with {@code keep_loaded}, as the providers load them, every module stays,
 * so the terms add up. A song is 48 kHz stereo, its latents 25 frames a second: both engines' VAEs upsample a latent
 * frame 1920 times ({@code vae.h}'s strides).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the song engines are other
 * modules. Don't build on it: it may change or go in any release.
 */
public final class SongMemory {
    private SongMemory() {}

    /** A song's samples a second, a channel: both engines' 48 kHz. */
    public static final int SAMPLE_RATE = 48_000;
    /** Samples a latent frame decodes to: the product of the VAE's strides, in both engines' {@code vae.h}. */
    public static final int HOP = 1920;
    /** Latent frames a second: {@link #SAMPLE_RATE} / {@link #HOP}, 25. */
    public static final int FRAME_RATE = SAMPLE_RATE / HOP;

    /**
     * The shape of a language model as its engine reads it: {@code config_json}'s {@code num_hidden_layers},
     * {@code num_key_value_heads}, {@code head_dim}, {@code hidden_size}, {@code intermediate_size} and
     * {@code vocab_size}, which both engines' {@code qwen3-lm.h} read from the GGUF.
     */
    public record Lm(int layers, int kvHeads, int headDim, int hidden, int ffn, int vocab) {
        /**
         * The shape in a GGUF's header, from its {@code configKey} ({@code acestep.config_json}, {@code yue2.config_json}).
         *
         * @throws IllegalStateException if the header has no such config, or it lacks one of the keys
         */
        public static Lm of(Map<String, Object> header, String configKey) {
            if (!(header.get(configKey) instanceof String json))
                throw new IllegalStateException("no " + configKey + " in its header");
            Map<?, ?> c;
            try { c = Json.parse(json) instanceof Map<?, ?> m ? m : Map.of(); }
            catch (IllegalArgumentException e) {
                throw new IllegalStateException(configKey + " isn't JSON: " + e.getMessage(), e);
            }
            return new Lm(positive(c, configKey, "num_hidden_layers"), positive(c, configKey, "num_key_value_heads"),
                    positive(c, configKey, "head_dim"), positive(c, configKey, "hidden_size"),
                    positive(c, configKey, "intermediate_size"), positive(c, configKey, "vocab_size"));
        }
    }

    /**
     * A positive whole number of a header's ({@code acestep-dit.embedding_length}) or a config's.
     *
     * @throws IllegalStateException if it isn't there, or isn't a positive whole number up to 2^31 - 1
     */
    public static int positive(Map<?, ?> values, String where, String key) {
        if (values.get(key) instanceof Number n && !(n instanceof Double) && !(n instanceof Float) && n.longValue() > 0
                && n.longValue() <= Integer.MAX_VALUE)
            return n.intValue();
        throw new IllegalStateException("no " + key + " in " + where);
    }

    /**
     * The KV cache of {@code sets} sequences of {@code context} tokens: K and V, F16, for every layer and KV head, as
     * {@code qwen3-lm.h}'s cache allocation sizes it ({@code n_sets * L * 2 * D * S * Nkv * 2}).
     */
    public static long kvBytes(Lm lm, int sets, int context) {
        return (long) sets * lm.layers() * 2 * lm.headDim() * context * lm.kvHeads() * 2;
    }

    /**
     * A transformer's activations for one pass over {@code tokens}, F32: what ggml's allocator holds at a layer's
     * feed-forward block, its widest point: the residual stream ({@code hidden}), the fused gate and up projections
     * ({@code 2 * ffn}) and their SwiGLU ({@code ffn}). Earlier tensors of the layer are freed by then, and the next
     * layer reuses the same memory, so one layer's worth is the pass's.
     */
    public static long activations(long tokens, int hidden, int ffn) { return tokens * 4 * (hidden + 3L * ffn); }

    /** An attention mask of {@code keys} by {@code queries}, F16, as both engines build theirs for flash attention. */
    public static long mask(long keys, long queries) { return keys * queries * 2; }

    /**
     * The VAE's decode of a tile of {@code frames} latent frames, whose last up-sampling block has {@code channels}
     * channels: 5.5 times that block's output, {@code U = frames * HOP * channels * 4} bytes (F32), the largest tensor
     * of the decode. The block's transposed convolution ({@code vae_conv_t1d}: stride 2, kernel 4) holds, in the
     * graph's buffer, its column matrix ({@code mul_mat}'s output, 2U) and the output it scatters to (U): 3U, as much
     * as a residual unit after it holds (its input, the snake's output and the convolution's). A backend that does the
     * column GEMM in half precision (ggml-cuda and HIP, for the VAE's F16 weights) also takes an F16 copy of its input
     * and of its output from its memory pool, which keeps them: on HIP, with no VMM (ggml's default there), a buffer
     * for each block, each about half the next one's, so under twice the last block's: the outputs under 2U, the
     * inputs under 0.5U. 5.5U in all; Vulkan, with no pool, measured 3U.
     */
    public static long vaeTile(long frames, int channels) { return 11L * frames * HOP * channels * 4 / 2; }

    /**
     * A song of {@code seconds}' samples, stereo F32, three times over: the VAE's output, the copy the engine hands
     * out ({@code fornax_engine_output}), and Java's {@code Audio}, which are all held as the call returns.
     */
    public static long samples(int seconds) { return 3L * seconds * SAMPLE_RATE * 2 * 4; }

    /** A song's latent frames: {@link #FRAME_RATE} a second, as both engines turn a duration into frames. */
    public static long frames(int seconds) { return (long) seconds * FRAME_RATE; }

    /**
     * A provider's working memory by its set's files, worked out once while the files stay as they are (by
     * {@link LocalModels#stamp}), as {@code extraBytes} must be: the listings ask it of every song set on disk. A file
     * that can't be stat'ed isn't kept; nor is a failure to work it out, which is thrown again on the next asking.
     */
    public static final class Sized {
        private final Map<String, Long> bytes = new ConcurrentHashMap<>();
        private final ToLongFunction<Map<String, Path>> work;

        /** @param work the working memory of a set with these files, by role */
        public Sized(ToLongFunction<Map<String, Path>> work) { this.work = work; }

        /** The working memory of the set found. */
        public long bytes(Found f) {
            StringBuilder key = new StringBuilder();
            for (var e : new TreeMap<>(f.files()).entrySet()) {
                String stamp = LocalModels.stamp(e.getValue());
                if (stamp.isEmpty()) return work.applyAsLong(f.files());
                key.append(e.getKey()).append('=').append(e.getValue()).append('#').append(stamp).append('\n');
            }
            return bytes.computeIfAbsent(key.toString(), k -> work.applyAsLong(f.files()));
        }
    }
}
