package org.liberationdata.fornax;

import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelKinds;
import org.liberationdata.fornax.hub.ModelRef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The GGUF models in a Hugging Face cache that {@link LocalModels#here} lists by reference (#747): a model pulled with
 * {@code fornax pull org/name:TAG}, or fetched by any other Hugging Face tool, is listed, and served, as a catalogue
 * set already downloaded is, without a load, a restart or {@code -m}, and stays listed once unloaded. What an
 * administrator puts in the cache is there to use, so it is listed by default (#728, decision (b)).
 *
 * <p>Each is named by the reference {@code fornax} loads it by ({@link HfCache.GgufModel#reference}), with what its
 * header says it is for ({@link LocalModels#use(String, Map)}, with the projector beside it: {@link ModelKinds#beside}).
 * Left out, as nothing can run them by reference: a file a catalogue set uses (listed as that set, when it is
 * downloaded, by its alias); a file whose header can't be read; one {@link LocalModels#noUse} refuses (an encoder for
 * another model, an embedding model's encoder that pools nothing (#748), an image, video or speech model's weights, or
 * a header that doesn't say); a reference that names more than this model; and, as {@link HfCache#ggufModels} finds
 * them, a split model's later parts, a split model not wholly there, a download still under way and a projector.
 *
 * <p>The listing is asked for often (Fornax4j Studio polls it), and a cache may hold hundreds of GGUFs, whose headers
 * take a read of their metadata each: so each header is kept, by its file, with what changes when the file does
 * ({@link LocalModels#stamp}), and only a file new or changed since the last scan is read. What is left each time is a
 * walk of the cache's folders and a stat of each GGUF.
 */
final class CachedGgufs {
    private final Path root;
    /** Each GGUF's header as last read, by its path in the cache: kept while the file is there and unchanged. */
    private final Map<Path, Read> headers = new HashMap<>();
    /** The files a scan under way has read headers of, so those of files gone since can be let go at its end. */
    private final Set<Path> seen = new HashSet<>();

    /** A model the cache has, as listed: the reference that loads it, what it is for, and its file, as the disk has it. */
    record Listed(String reference, Capability use, Path file) {}

    /** A header read, and the stamp of the file it was read from. */
    private record Read(String stamp, Map<String, Object> header) {}

    CachedGgufs(Path root) { this.root = root; }

    /**
     * The models in the cache that run by reference, in the cache's order (by repo, then path). Empty for a cache that
     * isn't there or can't be read, and without a repo that can't be: a listing says what it can, and never fails for
     * the cache.
     */
    synchronized List<Listed> scan() {
        List<HfCache.GgufModel> models;
        try { models = HfCache.ggufModels(root, true); }   // a repo that can't be read doesn't hide the others
        catch (UncheckedIOException e) { return List.of(); }
        seen.clear();
        List<Listed> out = new ArrayList<>();
        for (HfCache.GgufModel m : models) {
            // a catalogue set's file is that set's, listed by its alias, as fornax pull's "Try it" names it; an optional
            // group's (FLUX 3 Image Klein's prompt upsampler) is its set's helper, not a model to serve on its own
            if (!m.named() || ModelKinds.set(m.repo(), m.file()).isPresent()
                    || ModelCatalog.withOptionalFile(m.repo(), m.file()).isPresent()) continue;
            String ref = m.reference();
            // a file whose path the reference grammar doesn't take (a space, a colon) has no reference to list, and
            // one with a control or format character (a right-to-left override) none to show
            if (!ModelRef.tryParse(ref).map(r -> r.repo().equals(m.repo()) && r.revision() == null
                    && m.file().equals(r.tag())).orElse(false) || !printable(ref)) continue;
            Path gguf = m.gguf();
            Map<String, Object> header = ModelKinds.beside(header(gguf), gguf, this::header);
            if (header.isEmpty() || LocalModels.noUse(header).isPresent()) continue;
            out.add(new Listed(ref, LocalModels.use(ref, header), real(gguf)));
        }
        headers.keySet().retainAll(seen);   // a file gone, or no longer a model's, is read again if it comes back
        return List.copyOf(out);
    }

    /** Whether a name has no control or format character, which would move or turn what a terminal or page shows after it. */
    static boolean printable(String name) {
        return name.codePoints().noneMatch(c -> Character.getType(c) == Character.CONTROL || Character.getType(c) == Character.FORMAT);
    }

    /**
     * A GGUF's header ({@link GgufHeader#read}), as kept from the last time the file was read, unless it has changed
     * since; a file that can't be stamped (gone meanwhile) is read and not kept.
     */
    private Map<String, Object> header(Path gguf) {
        seen.add(gguf);
        String stamp = LocalModels.stamp(gguf);
        Read kept = headers.get(gguf);
        if (kept != null && kept.stamp().equals(stamp) && !stamp.isEmpty()) return kept.header();
        Map<String, Object> header = GgufHeader.read(gguf);
        if (!stamp.isEmpty()) headers.put(gguf, new Read(stamp, header));
        return header;
    }

    /**
     * The file as the disk has it, through the cache's links (its blob), so that a listing can tell this model from one
     * listed by another name whose file is the same; the path as given where that can't be read.
     */
    static Path real(Path file) {
        try { return file.toRealPath(); }
        catch (IOException | RuntimeException e) { return file.toAbsolutePath().normalize(); }
    }
}
