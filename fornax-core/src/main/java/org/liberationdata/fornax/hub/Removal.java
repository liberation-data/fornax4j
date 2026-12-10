package org.liberationdata.fornax.hub;

import java.nio.file.Path;
import java.util.List;

/**
 * What {@link FornaxHub#discardPartial(String, String)} or {@link FornaxHub#deleteFile} did.
 *
 * @param bytesFreed  the size of the files it deleted: 0 when a blob stays because another snapshot entry links it
 * @param removed     the snapshot entries, blobs and partial files it deleted (a partial's note goes too, unlisted)
 * @param downloading true when it deleted nothing because a pull is downloading the file now (its lock is held)
 */
public record Removal(long bytesFreed, List<Path> removed, boolean downloading) {
    public Removal { removed = List.copyOf(removed); }

    static Removal busy() { return new Removal(0, List.of(), true); }
}
