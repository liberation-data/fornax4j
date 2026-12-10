package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.PartialDownload;
import org.liberationdata.fornax.hub.Removal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The model files on this computer, for the Models screen's files view (fornax-studio#203): every file in the Hugging
 * Face cache with its size and state ({@code ready}, or {@code unreadable} with why, as {@link Catalog#unreadable} finds
 * it), the interrupted downloads ({@link FornaxHub#partials}) with the id a pull resumes each with, and deleting either.
 *
 * <p>Only the cache: a model folder (ComfyUI's) is the person's own, and isn't listed or deleted here. A file of a model
 * the pool holds isn't deleted ({@link InUse}), nor one a download holds ({@link Removal#downloading}).
 */
final class CachedFiles {
    private final Catalog catalog;
    private final Supplier<FornaxHub> hub;
    private final List<ModelSet> sets;
    private final Supplier<Set<RepoFile>> inUse;

    /** A file by its repo and its path in the repo. */
    record RepoFile(String repo, String file) {}

    /** A delete refused because a model the pool holds (loaded, or loading) uses the file. */
    static final class InUse extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InUse(String repo, String file) { super(repo + " " + file + " is in use by a loaded model: unload it first"); }
    }

    /** {@code sets}: the catalogue's sets this computer gets, for the id a partial resumes with. */
    CachedFiles(Catalog catalog, Supplier<FornaxHub> hub, List<ModelSet> sets, Supplier<Set<RepoFile>> inUse) {
        this.catalog = catalog;
        this.hub = hub;
        this.sets = List.copyOf(sets);
        this.inUse = inUse;
    }

    /**
     * {@code files}: [{repo, file, size, state, reason}] by repo and path, {@code reason} null but for an unreadable one;
     * {@code partials}: [{repo, file, etag, bytesSoFar, size, downloading, resume}].
     */
    Map<String, Object> list() throws IOException {
        Map<RepoFile, String> unreadable = new HashMap<>();
        for (Catalog.Unreadable u : catalog.unreadable()) unreadable.put(new RepoFile(u.repo(), u.file()), u.reason());
        List<Object> files = new ArrayList<>();
        for (String repo : HfCache.repos(catalog.root())) {
            for (var e : HfCache.files(catalog.root(), repo).entrySet()) {
                String why = unreadable.get(new RepoFile(repo, e.getKey()));
                files.add(Json.obj("repo", repo, "file", e.getKey(), "size", sizeOrZero(e.getValue()),
                        "state", why == null ? "ready" : "unreadable", "reason", why));
            }
        }
        List<Object> partials = new ArrayList<>();
        for (PartialDownload p : hub.get().partials())
            partials.add(Json.obj("repo", p.repo(), "file", p.path(), "etag", p.etag(), "bytesSoFar", p.bytesSoFar(),
                    "size", p.size(), "downloading", p.downloading(), "resume", resumeId(p.repo(), p.path())));
        return Json.obj("onServer", false, "files", files, "partials", partials);
    }

    /**
     * The id a pull of this file goes by: the catalogue set that uses it, so the whole set resumes, else the reference
     * {@code repo:file} (a tag that is a file's path takes that file, and a split GGUF's other parts).
     */
    String resumeId(String repo, String file) {
        return sets.stream().filter(Pulls::offered).filter(s -> s.parts().stream().anyMatch(p -> p.uses(repo, file)))
                .map(ModelSet::id).findFirst().orElse(repo + ":" + file);
    }

    /**
     * Deletes a cached file ({@link FornaxHub#deleteFile}), unless a model the pool holds uses it.
     *
     * @throws InUse when a loaded model uses it
     * @throws IllegalArgumentException for a repo or path that isn't one
     */
    Removal delete(String repo, String file) throws IOException {
        // ignoring case: on a case-insensitive disk (macOS, Windows) o/FINE names o/fine's folder, and the same file
        if (inUse.get().stream().anyMatch(f -> f.repo().equalsIgnoreCase(repo) && f.file().equalsIgnoreCase(file)))
            throw new InUse(repo, file);
        return hub.get().deleteFile(repo, file);
    }

    /** Discards an interrupted download ({@link FornaxHub#discardPartial(String, String)}). */
    Removal discard(String repo, String etag) throws IOException { return hub.get().discardPartial(repo, etag); }

    private static long sizeOrZero(Path p) {
        try { return Files.size(p); }
        catch (IOException gone) { return 0; }   // deleted since it was listed: the next listing drops it
    }
}
