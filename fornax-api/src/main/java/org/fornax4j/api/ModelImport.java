package org.fornax4j.api;

import java.util.Objects;

/**
 * What {@link Fornax#importModel} did with a model file a caller has on disk (one an app ships), put into the Hugging
 * Face cache only once its bytes are the ones Fornax4j's catalogue pins: what is in the cache for it now, and the model
 * as {@link Fornax#models} lists it after (pinned, where the import asked for that).
 *
 * @param id      the model, as {@link Fornax#models} lists it
 * @param outcome what was found and done
 * @param model   the model as listed after the import (and the pin, if asked)
 * @param message what was found, in words; for {@link Outcome#WRONG} and {@link Outcome#OTHER}, what is in the way
 */
public record ModelImport(String id, Outcome outcome, ModelInfo model, String message) {
    public ModelImport {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(message, "message");
    }

    /** What an import found in the cache, and so what it did. */
    public enum Outcome {
        /** The file's bytes matched the catalogue's sha256, and are in the cache now: placed by this import. */
        WRITTEN,
        /** The file was in the cache already, whole: nothing was read or written. */
        PRESENT,
        /**
         * The cache has an entry for the file whose bytes aren't the catalogue's (another blob, or a copy with another
         * hash or size): left as it is, and nothing was written.
         */
        WRONG,
        /**
         * The cache has something in the file's place that isn't a file of its layout (a folder, a link out of the cache):
         * left as it is, and nothing was written.
         */
        OTHER
    }

    /** Whether the cache has the catalogue's bytes for the file now: {@link Outcome#WRITTEN} or {@link Outcome#PRESENT}. */
    public boolean inCache() { return outcome == Outcome.WRITTEN || outcome == Outcome.PRESENT; }
}
