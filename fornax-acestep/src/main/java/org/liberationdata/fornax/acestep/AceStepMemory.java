package org.liberationdata.fornax.acestep;

import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.SongMemory.Lm;
import org.liberationdata.fornax.internal.Songs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.IntStream;

import static org.liberationdata.fornax.internal.SongMemory.activations;
import static org.liberationdata.fornax.internal.SongMemory.mask;

/**
 * What acestep.cpp holds while it makes a song, besides the weights: {@link AceStepProvider}'s {@code extraBytes}, so
 * the pool admits an ACE-Step set at what generating takes, not at its files. Worked out from the set's headers, the
 * song's length and its lyrics ({@link #bytes}); the terms are {@link SongMemory}'s, sized as acestep.cpp sizes its buffers:
 * <ul>
 *   <li><b>the lyric LM</b>, where the set has one: its KV cache, {@code max_seq} 8192 tokens for two sequences, the
 *       prompt and the classifier-free guidance's unconditioned one ({@code pipeline-lm.cpp}'s defaults, with
 *       {@code max_batch} 1 as fornax_acestep.cpp loads it: {@code n_kv_sets = 2 * max_batch}); the copy of its token
 *       embeddings' rows from {@code <|im_end|>} (151645, {@code prompt.h}) on, the audio codes' head it samples from
 *       ({@code qw3lm_build_partial_head}); and a prefill of as long a prompt as its cache takes, 8192 tokens: the
 *       caption and lyrics may be that long;</li>
 *   <li><b>the lyric encoder</b> (in the DiT's file): its activations and its attention mask over the lyrics' tokens
 *       ({@link #lyricTokens}): as many as the longest lyrics the server takes ({@link Songs#MAX_LYRICS}) can be, or,
 *       in a set with the LM, as many as fit in its context (its outputs, the lyrics' and the caption's states, are made
 *       once its layers' activations are freed, and take less);</li>
 *   <li><b>the DiT</b>, for one sequence (the provider asks for no guidance, {@code guidance_scale} 1.0, so there is no
 *       unconditioned batch), over the song's latent frames, 25 a second, in patches of {@code acestep.patch_size}
 *       ({@link #ditTokens}), and the encoder's states it attends to ({@link #encoderTokens}: the lyrics' tokens, the
 *       timbre's and the caption's): its activations; its sliding-window self-attention mask, and its cross-attention
 *       mask, of the encoder's states by its tokens ({@code dit-graph.h}'s {@code sa_mask_sw} and {@code ca_mask}); and
 *       what its graph keeps to the end ({@link #ditKept}): the encoder's states projected to its width and the tensors
 *       it marks as outputs for debugging. A layer's cross-attention, which projects the encoder's states to its keys
 *       and values ({@code dit_ggml_build_cross_attn}: the product, the keys' copy and their norm, 4 widths of the keys
 *       over them, F32), holds less than its feed-forward block for the longest song, even from the longest lyrics;</li>
 *   <li><b>the VAE</b>: one tile's decode, of {@link #VAE_CHUNK} latent frames (or the song's, if fewer), whose last
 *       up-sampling block has 128 channels ({@code vae.h});</li>
 *   <li><b>the song's samples</b>.</li>
 * </ul>
 * Left out: the caption's own tokens, in the text encoder's activations (1024 wide) and in the DiT's encoder states:
 * the server bounds no caption's length yet, so they are counted at the template around it alone ({@link #TEXT_PROMPT});
 * a bound on the caption, and its term, are left to the issue that adds it. Also the GPU runtime's own memory, which
 * every engine has and no provider counts.
 *
 * <p>Checked against the measured peaks of {@code website/src/data/catalogue-benchmarks.json} by
 * {@code AceStepMemoryTest}, each run sized at the song and the lyrics it made: 1.03–1.09 times the largest rise in GPU
 * memory (HIP's) on the Strix Halo for 30 seconds of song.
 */
final class AceStepMemory {
    private AceStepMemory() {}

    /**
     * The latent frames the VAE decodes a tile at: fornax_acestep.cpp's {@code vae_chunk}, 512, unless
     * {@code FORNAX_ACESTEP_VAE_CHUNK} sets another, as it reads it.
     */
    static final int VAE_CHUNK = chunk(System.getenv("FORNAX_ACESTEP_VAE_CHUNK"));
    /** {@code pipeline-lm.cpp}'s {@code max_seq}: the LM's KV cache, in tokens. */
    static final int LM_CONTEXT = 8192;
    /** The LM's KV sets: the prompt's and the unconditioned one's, for one song. */
    static final int LM_SETS = 2;
    /** {@code <|im_end|>}: the LM's partial head is its embeddings' rows from here on ({@code prompt.h}). */
    static final int IM_END = 151645;
    /** The channels of the VAE's last up-sampling block ({@code vae.h}'s {@code out_ch}). */
    static final int VAE_CHANNELS = 128;
    /**
     * The lyric encoder's width and feed-forward width: {@code cond-enc.h}'s {@code qwen3_lyric_config}, every set's
     * (the XL's too: the engine fixes them, and no header gives them).
     */
    static final int LYRIC_HIDDEN = 2048, LYRIC_FFN = 6144;
    /**
     * The lyric encoder's prompt around the lyrics ({@code # Languages}, the language, {@code # Lyric},
     * {@code <|endoftext|>} and the tokenizer's end of text: {@code build_prompt_strings}), in tokens: under 64.
     */
    static final int LYRIC_PROMPT = 64;
    /**
     * The timbre's tokens in the encoder's states: one ({@code cond-enc.h}'s {@code S_timbre_out}). With no reference
     * audio, as the provider sends none, the timbre is a single frame of silence ({@code pipeline-synth-ops.cpp}'s
     * {@code ops_encode_timbre}), and with one, still one token, its first.
     */
    static final int TIMBRE_TOKENS = 1;
    /**
     * The text encoder's prompt around the caption ({@code build_prompt_strings}: {@code # Instruction}, the
     * text-to-music instruction, {@code # Caption}, {@code # Metas} with the longest bpm, key, time signature and
     * duration the LM writes or the server takes, and {@code <|endoftext|>}), 188 bytes, at most one token a byte, and
     * the tokenizer's end of text, in tokens: under 192. The caption's own aren't counted (above).
     */
    static final int TEXT_PROMPT = 192;
    /**
     * The most tokens the lyric encoder sees in a set without the LM: the lyrics' own, at most one a byte of their
     * UTF-8 (the tokenizer is byte-level BPE), and a {@link Songs#MAX_LYRICS}-character string is at most 3 bytes a
     * character; and {@link #LYRIC_PROMPT}.
     */
    static final int LYRIC_TOKENS = 3 * Songs.MAX_LYRICS + LYRIC_PROMPT;

    /**
     * What sizes an ACE-Step set's working memory, from its files' headers.
     *
     * @param lm          the lyric LM's shape, or null for a set without one
     * @param lmHeadBytes the bytes of the LM's token embeddings ({@code model.embed_tokens.weight}), 0 without an LM
     * @param ditHidden   the DiT's {@code acestep-dit.embedding_length}
     * @param ditFfn      its {@code acestep-dit.feed_forward_length}
     * @param ditLayers   its {@code acestep-dit.block_count}
     * @param ditQ        its queries' width: {@code acestep-dit.attention.head_count} heads of
     *                    {@code acestep-dit.attention.key_length}, as {@code dit.h} reads them
     * @param ditKv       its keys' (and values') width: {@code acestep-dit.attention.head_count_kv} heads of
     *                    {@code acestep-dit.attention.key_length}
     * @param patch       its {@code acestep.patch_size}: latent frames a DiT token covers
     * @param vaeChunk    {@link #VAE_CHUNK}
     */
    record Shape(Lm lm, long lmHeadBytes, int ditHidden, int ditFfn, int ditLayers, int ditQ, int ditKv, int patch,
                 int vaeChunk) {}

    /**
     * The shape of the set with these files (by role: {@code lm}, if it has one, and {@code dit}), read from their
     * headers.
     *
     * @throws IllegalStateException if a header lacks what it needs
     * @throws UncheckedIOException  if a header can't be read
     */
    static Shape shape(Map<String, Path> files) {
        Path dit = files.get("dit");
        if (dit == null) throw new IllegalStateException("an ACE-Step set has a dit");
        Map<String, Object> d = GgufHeader.read(dit);
        String name = dit.getFileName().toString();
        int hidden = SongMemory.positive(d, name, "acestep-dit.embedding_length");
        int ffn = SongMemory.positive(d, name, "acestep-dit.feed_forward_length");
        int layers = SongMemory.positive(d, name, "acestep-dit.block_count");
        long head = SongMemory.positive(d, name, "acestep-dit.attention.key_length");
        int q = Math.toIntExact(SongMemory.positive(d, name, "acestep-dit.attention.head_count") * head);
        int kv = Math.toIntExact(SongMemory.positive(d, name, "acestep-dit.attention.head_count_kv") * head);
        int patch = SongMemory.positive(d, name, "acestep.patch_size");
        Path lmFile = files.get("lm");
        if (lmFile == null) return new Shape(null, 0, hidden, ffn, layers, q, kv, patch, VAE_CHUNK);
        try {
            GgufHeader.Contents h = GgufHeader.contents(lmFile);
            return new Shape(Lm.of(h.metadata(), "acestep.config_json"), tensorBytes(lmFile, h, "model.embed_tokens.weight"),
                    hidden, ffn, layers, q, kv, patch, VAE_CHUNK);
        } catch (IOException e) {
            throw new UncheckedIOException(lmFile.getFileName() + ": " + e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new IllegalStateException(lmFile.getFileName() + ": " + e.getMessage(), e);
        }
    }

    /**
     * The working memory of a set of this shape making a song of {@code seconds} from lyrics of {@code lyricTokens}
     * (the lyric encoder's whole prompt: {@link #lyricTokens} for the longest the set takes): the sum of the terms above.
     */
    static long bytes(Shape s, int seconds, long lyricTokens) {
        long frames = SongMemory.frames(seconds), tokens = ditTokens(s, seconds), enc = encoderTokens(lyricTokens);
        long dit = activations(tokens, s.ditHidden(), s.ditFfn()) + mask(tokens, tokens) + mask(enc, tokens) + ditKept(s, tokens, enc);
        long vae = SongMemory.vaeTile(Math.min(frames, s.vaeChunk()), VAE_CHANNELS);
        return lmBytes(s) + lyricBytes(lyricTokens) + dit + vae + SongMemory.samples(seconds);
    }

    /**
     * The working memory of a set of this shape making the longest song ({@link Songs#MAX_SECONDS}) from the longest
     * lyrics it takes ({@link #lyricTokens}): what its provider sizes it at.
     */
    static long largest(Shape s) { return bytes(s, Songs.MAX_SECONDS, lyricTokens(s)); }

    /**
     * The most tokens the lyric encoder of a set of this shape sees: {@link #LYRIC_TOKENS}; or, with the LM, as many as
     * its context and {@link #LYRIC_PROMPT}, if fewer. With the LM, every song's lyrics, the caller's or its own, are
     * in the prompt it writes the audio codes from ({@code pipeline-lm.cpp}'s {@code run_phase2_batch},
     * {@code prompt.h}'s {@code build_lm_prompt_with_cot}), which fails the song if it is longer than its context
     * (Fornax4j's patch 0006: {@code lm_context_full}, before the lyric encoder runs); and the LM's tokenizer is the
     * text encoder's ({@code AceStepMemoryIT}), which tokenizes the lyrics for the lyric encoder.
     */
    static long lyricTokens(Shape s) { return s.lm() == null ? LYRIC_TOKENS : Math.min(LYRIC_TOKENS, LM_CONTEXT + LYRIC_PROMPT); }

    /** The DiT's tokens for a song of {@code seconds}: its latent frames in patches ({@code S = T / patch_size}). */
    static long ditTokens(Shape s, int seconds) { return Math.ceilDiv(SongMemory.frames(seconds), s.patch()); }

    /**
     * The encoder's states the DiT attends to, for lyrics of {@code lyricTokens}: the lyrics', the timbre's and the
     * text's tokens ({@code cond-enc.h}'s {@code S_total = S_lyric + S_timbre_out + S_text}, its {@code enc_S}):
     * {@link #TIMBRE_TOKENS} and {@link #TEXT_PROMPT}.
     */
    static long encoderTokens(long lyricTokens) { return lyricTokens + TIMBRE_TOKENS + TEXT_PROMPT; }

    /**
     * What the DiT's graph keeps to its end, F32: the tensors it marks as outputs, which ggml's allocator never frees
     * ({@code ggml_gallocr_free_node}). The {@code enc} encoder states projected to the DiT's width
     * ({@code enc_after_cond_emb}); and, over its tokens, the first layer's queries and keys after RoPE, its attention's output,
     * the input and the output of its self-attention, the stream after it and after the cross-attention, the stream
     * after the input projection ({@code hidden_after_proj_in}), and after layers 0, 6, 12, 18 and the last
     * ({@code hidden_after_layer}, those the DiT has).
     */
    static long ditKept(Shape s, long tokens, long enc) {
        long layers = IntStream.of(0, 6, 12, 18, s.ditLayers() - 1).filter(i -> i < s.ditLayers())
                .distinct().count();
        return 4 * (enc * s.ditHidden() + tokens * (2L * s.ditQ() + s.ditKv() + (5 + layers) * s.ditHidden()));
    }

    /** The lyric encoder's part: its activations and its sliding-window mask over {@code tokens}. */
    static long lyricBytes(long tokens) { return activations(tokens, LYRIC_HIDDEN, LYRIC_FFN) + mask(tokens, tokens); }

    /** The lyric LM's part: its KV cache, its partial head and a prefill of its whole context; 0 without one. */
    static long lmBytes(Shape s) {
        Lm lm = s.lm();
        if (lm == null) return 0;
        long head = s.lmHeadBytes() * Math.max(0, lm.vocab() - IM_END) / lm.vocab();
        return SongMemory.kvBytes(lm, LM_SETS, LM_CONTEXT) + head + activations(LM_CONTEXT, lm.hidden(), lm.ffn())
                + mask(LM_CONTEXT, LM_CONTEXT);
    }

    /** A tensor's bytes in the file ({@link GgufHeader.Contents#tensorBytes}). */
    private static long tensorBytes(Path file, GgufHeader.Contents h, String name) throws IOException {
        long[] bytes = h.tensorBytes(Files.size(file));
        for (int i = 0; i < bytes.length; i++) if (h.tensors().get(i).name().equals(name)) return bytes[i];
        throw new IOException("no " + name + " in it");
    }

    static int chunk(String value) {
        try {
            int n = value == null ? 0 : Integer.parseInt(value.strip());
            return n > 0 ? n : 512;
        } catch (NumberFormatException e) {
            return 512;
        }
    }
}
