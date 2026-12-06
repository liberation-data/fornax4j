package org.liberationdata.fornax.demucs.internal;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.demucs.Stems;

/**
 * A song split into stems, for Fornax4j Server's {@code /v1/audio/stems}, on fornax-demucs' in-process provider
 * ({@link org.liberationdata.fornax.demucs.DemucsProvider}), its pool and its {@code close()}: the server reaches every
 * engine through a provider, so that its models load, unload and are pinned as every route's are. fornax-api has no
 * interface for stems yet, so the server calls this one.
 *
 * <p>Here rather than in fornax-api or fornax-core, which can't name fornax-demucs' {@link Stems}: fornax-api is the
 * JDK-only API, and neither depends on fornax-demucs.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications separate with
 * {@link org.liberationdata.fornax.demucs.DemucsModel}.
 */
public interface Separations {

    /**
     * The model by this name splitting the audio into its stems, at the audio's sample rate and length. The model is
     * found for stem separation whatever its name says, as the server finds it.
     *
     * @throws IllegalArgumentException as the provider's calls throw: {@code ModelRefusedException} for a model the
     *                                  lookup refuses, {@code UnknownModelException} for one not here, and a plain one
     *                                  for audio with no samples
     * @throws IllegalStateException    "this Fornax is closed", once the provider is closed or it cut the call off
     */
    Stems stems(String model, Audio audio);
}
