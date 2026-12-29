package org.fornax4j.hub;

import org.fornax4j.api.ModelImport.Outcome;

import java.nio.file.Path;
import java.util.Objects;

/**
 * What {@link FornaxHub#importFile} found and did.
 *
 * @param outcome      what was found, and so done
 * @param set          the set the file is a part of, as {@link FornaxHub#importable} named it
 * @param source       the file's pin in the catalogue: its repo, commit, path and sha256
 * @param entry        its snapshot entry ({@code snapshots/<commit>/<path>}), placed or found; for {@link Outcome#WRONG}
 *                     and {@link Outcome#OTHER}, what is in the way
 * @param bytesWritten the bytes this import put in the cache: 0 unless {@link Outcome#WRITTEN}, and 0 for a reflink or
 *                     clone, or a blob that was there already and only needed its snapshot entry
 * @param message      what was found, in words
 */
public record ImportResult(Outcome outcome, ModelSet set, ModelSet.Source source, Path entry, long bytesWritten,
                           String message) {
    public ImportResult {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(message, "message");
    }
}
