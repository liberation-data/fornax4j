package org.fornax4j.sd;

import org.fornax4j.MemoryCheck;
import org.fornax4j.hub.ModelSet;

/**
 * Whether a fine-tune's set fits this machine, as {@code fornax pull}'s offer and Studio's plan both judge it (#931,
 * #976): every fine-tunable set is an image or video model's, loaded by stable-diffusion.cpp, and a video model needs
 * its working memory beside its files.
 *
 * <p>Internal to Fornax's own modules (the CLI, Studio's backend); it may change in any release.
 */
public final class FineTuneMemory {
    /** The native library that loads a fine-tune's set. */
    public static final String LIBRARY = "stable-diffusion";

    private FineTuneMemory() {}

    /** The working memory a set of this kind needs beside its files, where it is measured: a video model's. */
    public static long working(ModelSet.Kind kind) {
        return kind == ModelSet.Kind.VIDEO ? VideoGeneration.ACTIVATION_BYTES : 0L;
    }

    /** Whether a set of so many bytes on disk, its working memory added, fits this machine now. */
    public static MemoryCheck.Fit fit(ModelSet.Kind kind, long setBytes) {
        return MemoryCheck.fit(LIBRARY, setBytes + working(kind));
    }
}
