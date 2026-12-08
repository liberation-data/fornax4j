package org.liberationdata.fornax.demucs.internal;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Track;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.demucs.Stems;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A song split into stems, for Fornax4j Server's {@code /v1/audio/stems}, on fornax-demucs' in-process provider
 * ({@link org.liberationdata.fornax.demucs.DemucsProvider}), its pool and its {@code close()}: the server reaches every
 * engine through a provider, so that its models load, unload and are pinned as every route's are; and fornax-api's
 * {@link org.liberationdata.fornax.api.StemSeparator} in-process, through {@link #stems(String, Track)}.
 *
 * <p>Here rather than in fornax-api or fornax-core, which can't name fornax-demucs' {@link Stems}: fornax-api is the
 * JDK-only API, and neither depends on fornax-demucs.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications separate with fornax-api's {@code StemSeparator},
 * or with {@link org.liberationdata.fornax.demucs.DemucsModel}.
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

    /**
     * fornax-api's stems in-process: the song checked as a server checks it ({@link Requests#stems}) and read through
     * the 16-bit WAV a client sends a server ({@link Track#wav}), so the model separates the samples a server's would;
     * then {@link #stems(String, Audio)}'s, each stem handed back through the WAV a server sends ({@link Audio#track}).
     *
     * @throws IllegalArgumentException as {@link Requests#stems} and {@link #stems(String, Audio)} throw
     */
    default org.liberationdata.fornax.api.Stems stems(String model, Track song) {
        Stems stems = stems(model, Audio.of(Track.of(Requests.stems(song).wav())));
        Map<String, Track> out = new LinkedHashMap<>();
        stems.asMap().forEach((name, stem) -> out.put(name, stem.track()));
        return new org.liberationdata.fornax.api.Stems(out);
    }
}
