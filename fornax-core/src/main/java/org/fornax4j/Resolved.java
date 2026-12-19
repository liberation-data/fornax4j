package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A model's name resolved once to the files it stands for ({@link LocalModels#resolve}): what the model is, however it
 * was named. A name can be spelled several ways (a Hub reference with or without {@code @main}, in another case, with a
 * quant tag or the name of the file the tag picks, before or after it is downloaded, or a path through a link), and
 * each spelling resolves to the same files: for a file on the Hub its repo in lower case, the commit and the path in
 * the repo; for a file on disk outside the Hub cache, its real path. A path to a file of the Hub cache (a snapshot's
 * link, or its blob) is the Hub's file, as the reference resolves, when the cache says which snapshot entry it is; a
 * blob that several entries link to, named by itself, can't say, so it is a file by its real path. Two values are equal
 * when they are for the same use and the same files in the same roles, whatever names they came from. A rule meant to
 * hold for every spelling of a file, a blob named by itself included, matches its {@link File#sha256()} (or, for a
 * file told apart by {@link By#REPO_COMMIT}, its repo, commit and path), which every file has.
 *
 * <p>A value is resolved before anything is downloaded or loaded, so a caller can decide on it first; then
 * {@link LocalModels#find(Resolved)} (or {@link LocalModels#files(Resolved)}) downloads what isn't on disk yet, checked
 * against what was resolved, and gives the files resolved, with no second lookup by name in between.
 */
public final class Resolved {
    /** How a file is told apart from any other. */
    public enum By {
        /** By the SHA-256 of its contents: an LFS file on the Hub, or a file on disk. */
        SHA256,
        /**
         * By its repo, commit and path: a small file the Hub keeps in git rather than LFS (a JSON config, a tokenizer),
         * whose Hub hash is git's, not a SHA-256. A commit's file never changes, so these name its contents as well.
         */
        REPO_COMMIT
    }

    /** One file of a resolved model, in its role ({@code gguf}, {@code mmproj}, {@code vae}, ...). */
    public static final class File {
        private final String role;
        /** {@code named}: the repo as the Hub was asked for it, which a download asks for again; {@code repo}: in lower case. */
        private final String named, repo, commit, path;
        private final By by;
        private final String sha256;
        private final Path onDisk;
        private final FileHashes hashes;
        private final Path cacheRoot;

        private File(String role, String repo, String commit, String path, By by, String sha256, Path onDisk,
                     FileHashes hashes, Path cacheRoot) {
            this.role = Objects.requireNonNull(role, "role");
            this.named = repo;
            this.repo = repo == null ? null : repo.toLowerCase(Locale.ROOT);
            this.commit = commit;
            this.path = path;
            this.by = Objects.requireNonNull(by, "by");
            this.sha256 = sha256;
            this.onDisk = onDisk;
            this.hashes = hashes;
            this.cacheRoot = cacheRoot;
        }

        /** A file of a repo on the Hub at a commit; {@code onDisk} null for one not downloaded yet. */
        static File hub(String role, String repo, String commit, String path, By by, String sha256, Path onDisk,
                        FileHashes hashes, Path cacheRoot) {
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(commit, "commit");
            Objects.requireNonNull(path, "path");
            if (by == By.SHA256 && sha256 == null && onDisk == null)   // nothing to hash it from: it would have no id
                throw new IllegalArgumentException(repo + " " + path + ": no SHA-256, and not on disk to work it out");
            return new File(role, repo, commit, path, by, by == By.SHA256 ? sha256 : null, onDisk, hashes, cacheRoot);
        }

        /** A file on disk outside the Hub's own files, by its real path. */
        static File local(String role, Path real, FileHashes hashes, Path cacheRoot) {
            return new File(role, null, null, null, By.SHA256, null, Objects.requireNonNull(real, "real"), hashes, cacheRoot);
        }

        /** The same file in another role. */
        File as(String role) { return new File(role, named, commit, path, by, sha256, onDisk, hashes, cacheRoot); }

        /** The repo as the Hub was asked for it, in its own case, which a download of the file asks for. */
        String named() { return named; }

        /** The SHA-256 known without reading the file: the Hub's, or a cache blob's name; null for none. */
        String knownSha256() { return sha256; }

        /** Its role in the model: the key it has in {@link LocalModels.Found#files}'s or a catalogue set's files. */
        public String role() { return role; }

        /** The repo on the Hub it is from, in lower case, as the Hub doesn't tell names apart by case; empty for a local file. */
        public Optional<String> repo() { return Optional.ofNullable(repo); }

        /** The commit of the repo it is at; empty for a local file. */
        public Optional<String> commit() { return Optional.ofNullable(commit); }

        /** Its path in the repo; empty for a local file. */
        public Optional<String> path() { return Optional.ofNullable(path); }

        /**
         * How it is told apart: by its SHA-256 ({@link #sha256()}), or by its repo, commit and path. A small file the
         * Hub keeps in git is {@link By#REPO_COMMIT} before it is downloaded and where its blob is named for git's hash,
         * but {@link By#SHA256} where its snapshot holds a copy (links fail): for such a file its repo, commit and path
         * are what tell it apart, whatever this says.
         */
        public By by() { return by; }

        /** Where it is on disk, as resolved: empty for a file that is downloaded only when the model is found. */
        public Optional<Path> onDisk() { return Optional.ofNullable(onDisk); }

        /**
         * The SHA-256 of its contents, as lower-case hex, for a file told apart by it ({@link By#SHA256}): the Hub's,
         * for an LFS file; for a blob in the Hub cache, its name; for any other file on disk, worked out now from its
         * contents the first time it is asked for, one hash per file at a time and kept while the file is unchanged.
         * Empty only for a file told apart by repo and commit ({@link By#REPO_COMMIT}), never for lack of a value. For a
         * small file the Hub keeps in git, its repo, commit and path are what tell it apart: this is empty or present as
         * the cache has the file ({@link #by()}), so a rule for it matches those, not this.
         *
         * @throws java.io.UncheckedIOException when the file on disk has to be read and can't be
         */
        public Optional<String> sha256() {
            if (by == By.REPO_COMMIT) return Optional.empty();
            if (sha256 != null) return Optional.of(sha256);
            Optional<String> blob = FileHashes.blobName(onDisk, cacheRoot).filter(Resolved::isSha256);
            return Optional.of(blob.orElseGet(() -> hashes.sha256(onDisk)));
        }

        /**
         * What tells this file apart, as a string: {@code hf:<repo>@<commit>/<path>} for a file on the Hub,
         * {@code file:<real path>} for one on disk outside the Hub's files, or for a blob of the Hub cache named by
         * itself that several snapshot entries link to. As that blob's id isn't its Hub file's, a rule meant for every
         * spelling matches {@link #sha256()} (with {@link #repo()}, {@link #commit()} and {@link #path()} for
         * {@link By#REPO_COMMIT}). Never reads the file.
         */
        public String id() { return repo != null ? "hf:" + repo + "@" + commit + "/" + path : "file:" + onDisk; }

        /**
         * The same role and id: a Hub file's repo, commit and path name its contents however it is told apart, which a
         * copy in its snapshot (where links fail) can't say.
         */
        @Override public boolean equals(Object o) { return o instanceof File f && role.equals(f.role) && id().equals(f.id()); }

        @Override public int hashCode() { return Objects.hash(role, id()); }

        @Override public String toString() { return role + "=" + id(); }
    }

    private final String name;
    private final Capability use;
    private final List<File> files;
    /** What {@link LocalModels#find} said of the name before it was resolved (its key and id); null for a companion. */
    private final LocalModels.Found found;
    /** The set its files are of: a catalogue set's, or the one a reference or a model known by name stands for. */
    private final ModelSet set;
    /** Whether the name is a path, whose file is taken as it is. */
    private final boolean path;

    Resolved(String name, Capability use, List<File> files, LocalModels.Found found, ModelSet set, boolean path) {
        this.name = Objects.requireNonNull(name, "name");
        this.use = use;
        this.files = List.copyOf(files);
        this.found = found;
        this.set = set;
        this.path = path;
        if (this.files.isEmpty()) throw new IllegalArgumentException(name + ": resolved to no files");
    }

    /** The name it was resolved from, as given: one of the spellings of the model, kept for messages. */
    public String name() { return name; }

    /** The use it was resolved for; empty for the files an engine runs beside a model ({@link LocalModels#resolveCompanion}). */
    public Optional<Capability> use() { return Optional.ofNullable(use); }

    /** Its files, in their roles, the model's main file first. */
    public List<File> files() { return files; }

    /** Whether every file is on disk already, so finding it downloads nothing. */
    public boolean onDisk() { return files.stream().allMatch(f -> f.onDisk != null); }

    LocalModels.Found found() { return found; }

    ModelSet set() { return set; }

    boolean path() { return path; }

    /** Its files' roles and ids ({@link File#id}), as one string: the same for every spelling of the model. */
    public String identity() { return files.stream().map(File::toString).collect(Collectors.joining(", ")); }

    @Override public boolean equals(Object o) { return o instanceof Resolved r && use == r.use && files.equals(r.files); }

    @Override public int hashCode() { return Objects.hash(use, files); }

    @Override public String toString() { return name + " -> " + identity(); }

    static boolean isSha256(String s) { return s.matches("[0-9a-f]{64}"); }

    static boolean isGitSha1(String s) { return s.matches("[0-9a-f]{40}"); }
}
