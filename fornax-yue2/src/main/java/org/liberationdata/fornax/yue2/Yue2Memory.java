package org.liberationdata.fornax.yue2;

import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.SongMemory.Lm;

import java.nio.file.Path;
import java.util.Map;

import static org.liberationdata.fornax.internal.SongMemory.activations;
import static org.liberationdata.fornax.internal.SongMemory.mask;

/**
 * What yue2.cpp holds while it makes a song, besides the weights: {@link Yue2Provider}'s {@code extraBytes}, so the
 * pool admits a YuE2 set at what generating takes, not at its files. Worked out from the model's header
 * ({@code yue2.config_json}) and the song's length ({@link #bytes}); the terms are {@link SongMemory}'s, sized as
 * yue2.cpp sizes its buffers ({@code pipeline.h}):
 * <ul>
 *   <li><b>the KV cache</b> of the model's whole context, 24576 tokens ({@code Yue2PipelineParams.max_seq} 0, as
 *       fornax_yue2.cpp loads it: {@code qwen3-lm.h}'s default), one set: the provider's request leaves {@code cot}
 *       full and {@code cfg_scale} unset, so the guidance is 1.0 ({@code yue2_default_guidance}) and no unconditioned
 *       sequence is kept;</li>
 *   <li><b>the AR half's prefill</b> of as many tokens as the context takes: the prompt with its score, or a later
 *       chunk's codes, which a long song prefills again;</li>
 *   <li><b>the NAR half's</b> activations over a chunk of latent frames, 25 a second, at most half the context (a
 *       chunk's codes and its frames share it), and its attention mask over the context and the chunk;</li>
 *   <li><b>the VAE</b>: one tile's decode, 512 frames and a halo of 16 either side ({@code vae_core},
 *       {@code vae_halo}), or the song's, if fewer, whose last up-sampling block has 64 channels ({@code vae.h});</li>
 *   <li><b>the song's samples</b>.</li>
 * </ul>
 * Left out: the GPU runtime's own memory, which every engine has and no provider counts.
 *
 * <p>Checked against the measured peaks of {@code website/src/data/catalogue-benchmarks.json} by
 * {@code Yue2MemoryTest}.
 */
final class Yue2Memory {
    private Yue2Memory() {}

    /** The KV cache's tokens: {@code qwen3-lm.h}'s {@code max_seq_len}, YuE2's whole context. */
    static final int CONTEXT = 24576;
    /** The KV sets: one, unguided, for one song. */
    static final int SETS = 1;
    /** The frames of a VAE tile: its core and a halo either side. */
    static final int VAE_TILE = 512 + 2 * 16;
    /** The channels of the VAE's last up-sampling block ({@code vae.h}'s {@code out_ch}). */
    static final int VAE_CHANNELS = 64;

    /**
     * The model's shape, from its header's {@code yue2.config_json}.
     *
     * @throws IllegalStateException if the header lacks what it needs
     */
    static Lm shape(Map<String, Path> files) {
        Path model = files.get("model");
        if (model == null) throw new IllegalStateException("a YuE2 set has a model");
        try {
            return Lm.of(GgufHeader.read(model), "yue2.config_json");
        } catch (IllegalStateException e) {
            throw new IllegalStateException(model.getFileName() + ": " + e.getMessage(), e);
        }
    }

    /** The working memory of a model of this shape making a song of {@code seconds}: the sum of the terms above. */
    static long bytes(Lm lm, int seconds) {
        long frames = SongMemory.frames(seconds), chunk = Math.min(frames, (CONTEXT - 3) / 2);
        long ar = activations(CONTEXT, lm.hidden(), lm.ffn()) + mask(CONTEXT, CONTEXT);
        long nar = activations(chunk, lm.hidden(), lm.ffn()) + mask(CONTEXT, chunk);
        long vae = SongMemory.vaeTile(Math.min(frames, VAE_TILE), VAE_CHANNELS);
        return SongMemory.kvBytes(lm, SETS, CONTEXT) + ar + nar + vae + SongMemory.samples(seconds);
    }
}
