package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.Part;

import java.nio.file.Path;
import java.util.List;

/**
 * What {@link FornaxHub#evict} would do, found before it deletes anything, so that an app can show it and ask first.
 * Sets share files (ACE-Step turbo's are all in ACE-Step), and a file another set keeps no other part of on disk isn't
 * kept for it, or two sets that share every file could never be removed. {@link #breaks} names the sets that would lose
 * a file that way.
 *
 * @param files  the snapshot links, blobs and partial files it would delete
 * @param bytes  their size, as {@link Eviction#bytesFreed} would count it
 * @param kept   parts it would leave because another set on disk uses the same file
 * @param breaks other sets, complete on disk now, that would lose a file and have to be pulled again
 */
public record EvictionPlan(ModelSet set, List<Path> files, long bytes, List<Part> kept, List<ModelSet> breaks) {
    public EvictionPlan { files = List.copyOf(files); kept = List.copyOf(kept); breaks = List.copyOf(breaks); }
}
