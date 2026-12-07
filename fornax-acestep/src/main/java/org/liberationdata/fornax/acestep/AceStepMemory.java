package org.liberationdata.fornax.acestep;

import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.SongMemory.Lm;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.liberationdata.fornax.internal.SongMemory.activations;
import static org.liberationdata.fornax.internal.SongMemory.mask;

/**
 * What acestep.cpp holds while it makes a song, besides the weights: {@link AceStepProvider}'s {@code extraBytes}, so
 * the pool admits an ACE-Step set at what generating takes, not at its files. Worked out from the set's headers and
 * the song's length ({@link #bytes}); the terms are {@link SongMemory}'s, sized as acestep.cpp sizes its buffers:
 * <ul>
 *   <li><b>the lyric LM</b>, where the set has one: its KV cache, {@code max_seq} 8192 tokens for two sequences, the
 *       prompt and the classifier-free guidance's unconditioned one ({@code pipeline-lm.cpp}'s defaults, with
 *       {@code max_batch} 1 as fornax_acestep.cpp loads it: {@code n_kv_sets = 2 * max_batch}); the copy of its token
 *       embeddings' rows from {@code <|im_end|>} (151645, {@code prompt.h}) on, the audio codes' head it samples from
 *       ({@code qw3lm_build_partial_head}); and a prefill of as long a prompt as its cache takes, 8192 tokens: the
 *       caption and lyrics may be that long;</li>
 *   <li><b>the DiT</b>: its activations over the song's latent frames, 25 a second, in patches of
 *       {@code acestep.patch_size}, and its sliding-window self-attention mask over them, for one sequence: the
 *       provider asks for no guidance ({@code guidance_scale} 1.0), so there is no unconditioned batch;</li>
 *   <li><b>the VAE</b>: one tile's decode, of {@link #VAE_CHUNK} latent frames (or the song's, if fewer), whose last
 *       up-sampling block has 128 channels ({@code vae.h});</li>
 *   <li><b>the song's samples</b>.</li>
 * </ul>
 * Left out: the text encoder's and the lyric encoder's activations over the caption and lyrics (1024 and 2048 wide):
 * under 0.1 GiB for a song's few hundred tokens of lyrics, though lyrics as long as the server takes (8192
 * characters) could take some 0.6 GiB, which no context bounds as the LM's is; and the GPU runtime's own memory, which
 * every engine has and no provider counts.
 *
 * <p>Checked against the measured peaks of {@code website/src/data/catalogue-benchmarks.json} by
 * {@code AceStepMemoryTest}: 1.02–1.09 times the largest rise in GPU memory (HIP's) on the Strix Halo for 30 seconds
 * of song.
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
     * What sizes an ACE-Step set's working memory, from its files' headers.
     *
     * @param lm          the lyric LM's shape, or null for a set without one
     * @param lmHeadBytes the bytes of the LM's token embeddings ({@code model.embed_tokens.weight}), 0 without an LM
     * @param ditHidden   the DiT's {@code acestep-dit.embedding_length}
     * @param ditFfn      its {@code acestep-dit.feed_forward_length}
     * @param patch       its {@code acestep.patch_size}: latent frames a DiT token covers
     * @param vaeChunk    {@link #VAE_CHUNK}
     */
    record Shape(Lm lm, long lmHeadBytes, int ditHidden, int ditFfn, int patch, int vaeChunk) {}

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
        int hidden = SongMemory.positive(d, dit.getFileName().toString(), "acestep-dit.embedding_length");
        int ffn = SongMemory.positive(d, dit.getFileName().toString(), "acestep-dit.feed_forward_length");
        int patch = SongMemory.positive(d, dit.getFileName().toString(), "acestep.patch_size");
        Path lmFile = files.get("lm");
        if (lmFile == null) return new Shape(null, 0, hidden, ffn, patch, VAE_CHUNK);
        try {
            GgufHeader.Contents h = GgufHeader.contents(lmFile);
            return new Shape(Lm.of(h.metadata(), "acestep.config_json"), tensorBytes(lmFile, h, "model.embed_tokens.weight"),
                    hidden, ffn, patch, VAE_CHUNK);
        } catch (IOException e) {
            throw new UncheckedIOException(lmFile.getFileName() + ": " + e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new IllegalStateException(lmFile.getFileName() + ": " + e.getMessage(), e);
        }
    }

    /**
     * The working memory of a set of this shape making a song of {@code seconds}: the sum of the terms above.
     */
    static long bytes(Shape s, int seconds) {
        long frames = SongMemory.frames(seconds), tokens = Math.ceilDiv(frames, s.patch());
        long dit = activations(tokens, s.ditHidden(), s.ditFfn()) + mask(tokens, tokens);
        long vae = SongMemory.vaeTile(Math.min(frames, s.vaeChunk()), VAE_CHANNELS);
        return lmBytes(s) + dit + vae + SongMemory.samples(seconds);
    }

    /** The lyric LM's part: its KV cache, its partial head and a prefill of its whole context; 0 without one. */
    static long lmBytes(Shape s) {
        Lm lm = s.lm();
        if (lm == null) return 0;
        long head = s.lmHeadBytes() * Math.max(0, lm.vocab() - IM_END) / lm.vocab();
        return SongMemory.kvBytes(lm, LM_SETS, LM_CONTEXT) + head + activations(LM_CONTEXT, lm.hidden(), lm.ffn())
                + mask(LM_CONTEXT, LM_CONTEXT);
    }

    /** A tensor's bytes in the file: from its offset to the next tensor's, or to the end of the file. */
    private static long tensorBytes(Path file, GgufHeader.Contents h, String name) throws IOException {
        long[] offsets = h.tensors().stream().mapToLong(GgufHeader.Tensor::offset).sorted().toArray();
        long end = Files.size(file) - h.dataStart();
        for (GgufHeader.Tensor t : h.tensors()) {
            if (!t.name().equals(name)) continue;
            int at = Arrays.binarySearch(offsets, t.offset());
            while (at + 1 < offsets.length && offsets[at + 1] == t.offset()) at++;   // another starting here takes nothing
            long to = at + 1 < offsets.length ? offsets[at + 1] : end;
            if (to < t.offset()) throw new IOException(name + " is past the end of the file");
            return to - t.offset();
        }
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
