package org.liberationdata.fornax.demucs;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.StemSeparator;
import org.liberationdata.fornax.api.Track;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.demucs.internal.Separations;

import java.util.EnumSet;
import java.util.Set;

/**
 * Stem separation in-process, through stems.cpp: with fornax-demucs on the classpath, {@code Fornax.open()} lists and
 * keeps stems.cpp models (a reference such as {@code thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf}, or a GGUF's
 * path) in the one pool its other engines share, and runs it as fornax-api's {@link StemSeparator}; Fornax4j Server
 * separates through it too ({@link Separations}), so a stems model is found, admitted, loaded, pinned and unloaded as
 * every route's model is. {@link InProcessProvider} has the rest: names, downloads, the pool, closing.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}.
 */
public final class DemucsProvider extends InProcessProvider implements Separations {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new DemucsProvider(shared);
        }
    }

    DemucsProvider(Shared shared) {
        super(shared, EnumSet.of(Capability.STEMS));
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /** On the GPU, as every engine the server runs is; with a thread per physical core where it runs on the CPU. */
    @Override protected AutoCloseable load(Found f) { return new DemucsModel(f.file("gguf").toString(), true, 0); }

    @Override protected void stop(AutoCloseable model) { ((DemucsModel) model).cancel(); }

    /**
     * In one deterministic pass with the model's own overlap ({@link DemucsModel.Options#DEFAULT}), holding what it takes
     * beside the model against the budget meanwhile ({@link DemucsModel#workingBytes}).
     */
    @Override public Stems stems(String model, Audio audio) {
        // its own memory held against the budget too: gigabytes for a long song (#460)
        return call(model, Capability.STEMS, (DemucsModel m) -> holding(model, Capability.STEMS,
                String.format(java.util.Locale.ROOT, "separating %.0f s of audio", audio.seconds()), m.workingBytes(audio),
                () -> m.separate(audio)));
    }

    /** A stems.cpp model as a {@link StemSeparator}. */
    final class Handle extends InProcessProvider.Handle implements StemSeparator {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public org.liberationdata.fornax.api.Stems separate(Track song) {
            need(Capability.STEMS);
            return stems(id(), song);
        }
    }
}
