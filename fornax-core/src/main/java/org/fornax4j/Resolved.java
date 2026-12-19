package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * A model's name resolved once to the files it stands for ({@link LocalModels#resolve}): what the model is, however it
 * was named. A name can be spelled several ways (a Hub reference with or without {@code @main}, in another case, with a
 * quant tag or the name of the file the tag picks, before or after it is downloaded, a path to its file in the Hub
 * cache, or a path through a link), and each spelling resolves to the same files, as each file is known by what it
 * holds: a file of the Hub by its content hash, a file on disk outside the Hub cache by its real path. Two values are
 * equal when they are for the same use and the same files in the same roles, whatever names they came from, and
 * whatever repo or commit each file was found at: where a file came from ({@link File#repo()}, {@link File#commit()},
 * {@link File#path()}) is kept beside it, for a rule about a repo or a commit, but isn't what it is.
 *
 * <p>One limit: a model of the Hub whose file is found in a model folder, outside the Hub cache, resolves to that file
 * by its path ({@code file:<real path>}), while the same model not on disk, or in the Hub cache, resolves to it by its
 * content hash ({@code sha256:<hex>}). So two values of one model are not equal across those states, and a rule meant
 * to hold in every state should compare {@link File#sha256()}, which a file by its path gives too (worked out from its
 * contents when asked), rather than {@link #equals}, {@link #identity()} or {@link File#id()}.
 *
 * <p>Git's hash locates a file, SHA-256 pins its contents. A small file the Hub keeps in git (a JSON config, a
 * tokenizer) is known in {@link File#id()} by git's hash ({@code git-sha1:<hex>}), as the Hub names it: that finds the
 * file at its repo and commit, and checks that a download, or a copy on disk, is the file named. But a SHA-1 match
 * doesn't pin a file's exact contents, so a rule, list or record that means "these exact bytes" matches
 * {@link File#contentId()} ({@code sha256:<hex>}), never {@link File#id()}: it is a SHA-256 for every file on disk, a
 * git-kept one's worked out from its bytes. Before a git-kept file is downloaded it has no SHA-256 (the Hub gives only
 * git's hash for it), so a decision needed then is made on its repo, commit and path, and made again on its
 * {@link File#contentId()} once it is on disk, before it is opened.
 *
 * <p>A blob of the Hub cache is known by its name, unread: Fornax4j's own downloads checked that name against its bytes,
 * but a blob another tool wrote into the cache, or a git-kept file downloaded without its size known, is taken by its
 * name all the same. Whoever can write the cache as the server's OS user is trusted for what it holds.
 *
 * <p>A value is resolved before anything is downloaded or loaded, so a caller can decide on it first; then
 * {@link LocalModels#find(Resolved)} (or {@link LocalModels#files(Resolved)}) downloads what isn't on disk yet, checked
 * against what was resolved, and gives the files resolved, with no second lookup by name in between.
 */
public final class Resolved {
    /** How a file is known. */
    public enum By {
        /** By the SHA-256 of its contents: a file the Hub keeps in LFS (a model's weights). */
        SHA256,
        /**
         * By git's hash of its contents, {@code sha1("blob " + size + "\0" + bytes)}: a small file the Hub keeps in git
         * rather than LFS (a JSON config, a tokenizer), whose Hub hash is git's. Git's hash locates it and checks its
         * download; its {@link File#contentId()}, a SHA-256 once it is on disk, is what pins its contents.
         */
        GIT_SHA1,
        /** By its real path: a file on disk outside the Hub cache, which would have to be read whole to be known by content. */
        PATH
    }

    /** The largest file the Hub keeps in git: any larger one is in LFS. */
    static final long GIT_FILE_MAX = 10L << 20;

    /**
     * One file of a resolved model, in its role ({@code gguf}, {@code mmproj}, {@code vae}, ...).
     *
     * <p>{@link #equals} and {@link #hashCode} compare its {@link #id()}, so, as {@link #id()} does, they can throw
     * {@link java.io.UncheckedIOException} the first time they need the id of an LFS file copied into its snapshot and
     * the file can't be read; so can {@link Resolved#equals}, {@link Resolved#hashCode} and {@link Resolved#identity()},
     * which compare its files.
     */
    public static final class File {
        private final String role;
        /** Where it came from. {@code named}: the repo as the Hub was asked for it, which a download asks for again; {@code repo}: in lower case. */
        private final String named, repo, commit, path;
        private final By by;
        /** Its hash as {@link #by} says, known without reading it: null for a file by path, or a copy's SHA-256 not worked out yet. */
        private final String hash;
        private final Path onDisk;
        private final FileHashes hashes;
        /** Its {@link #id()}, set once and fixed from then on: shared with the same file in another role. */
        private final AtomicReference<String> id;

        private File(String role, String repo, String commit, String path, By by, String hash, Path onDisk, FileHashes hashes) {
            this(role, repo, commit, path, by, hash, onDisk, hashes, new AtomicReference<>());
        }

        private File(String role, String repo, String commit, String path, By by, String hash, Path onDisk, FileHashes hashes,
                     AtomicReference<String> id) {
            this.role = Objects.requireNonNull(role, "role");
            this.named = repo;
            this.repo = repo == null ? null : repo.toLowerCase(Locale.ROOT);
            this.commit = commit;
            this.path = path;
            this.by = Objects.requireNonNull(by, "by");
            this.hash = hash;
            this.onDisk = onDisk;
            this.hashes = hashes;
            this.id = id;
            if (id.get() == null) switch (by) {   // known without reading it; else at first need
                case SHA256 -> { if (hash != null) id.set("sha256:" + hash); }
                case GIT_SHA1 -> id.set("git-sha1:" + hash);
                case PATH -> id.set("file:" + onDisk);
            }
        }

        /**
         * A file of the Hub, by its content hash ({@link By#SHA256} or {@link By#GIT_SHA1}), from {@code repo} at
         * {@code commit} (null where that isn't known: a blob named by itself); {@code onDisk} null for one not
         * downloaded yet. A SHA-256 may be null only for a file on disk, worked out from it when asked.
         */
        static File hub(String role, String repo, String commit, String path, By by, String hash, Path onDisk,
                        FileHashes hashes) {
            boolean ok = switch (by) {
                case SHA256 -> hash == null ? onDisk != null && hashes != null : isSha256(hash);
                case GIT_SHA1 -> hash != null && isGitSha1(hash) && (onDisk == null || hashes != null);
                case PATH -> false;
            };
            if (!ok) throw new IllegalArgumentException(repo + " " + path + ": no " + by + " hash, but " + hash);
            return new File(role, repo, commit, path, by, hash, onDisk, hashes);
        }

        /** A file on disk outside the Hub cache, by its real path. */
        static File local(String role, Path real, FileHashes hashes) {
            return new File(role, null, null, null, By.PATH, null, Objects.requireNonNull(real, "real"), hashes);
        }

        /** The same file in another role. */
        File as(String role) { return new File(role, named, commit, path, by, hash, onDisk, hashes, id); }

        /** The repo as the Hub was asked for it, in its own case, which a download of the file asks for. */
        String named() { return named; }

        /** The SHA-256 known without reading the file: the Hub's, or a cache blob's name; null for none. */
        String knownSha256() { return by == By.SHA256 ? hash : null; }

        /** Its role in the model: the key it has in {@link LocalModels.Found#files}'s or a catalogue set's files. */
        public String role() { return role; }

        /**
         * The repo on the Hub it came from, in lower case, as the Hub doesn't tell names apart by case: where it is from,
         * not what it is. Empty for a file outside the Hub cache, or a blob of the cache named by itself.
         */
        public Optional<String> repo() { return Optional.ofNullable(repo); }

        /** The commit of the repo it came from; empty where {@link #repo()} is. */
        public Optional<String> commit() { return Optional.ofNullable(commit); }

        /** Its path in the repo it came from; empty where {@link #repo()} is. */
        public Optional<String> path() { return Optional.ofNullable(path); }

        /**
         * How it is known in {@link #id()}: by its SHA-256, by git's hash (a small file the Hub keeps in git, before it
         * is downloaded and after; on disk it has a SHA-256 too, {@link #sha256()}), or, outside the Hub cache, by its
         * real path.
         */
        public By by() { return by; }

        /** Where it is on disk, as resolved: empty for a file that is downloaded only when the model is found. */
        public Optional<Path> onDisk() { return Optional.ofNullable(onDisk); }

        /**
         * The SHA-256 of its contents, as lower-case hex: the Hub's, for a file it keeps in LFS; for an LFS blob in the
         * Hub cache, its name; for a file by its path, an LFS file copied into its snapshot where links fail, or a file
         * the Hub keeps in git ({@link By#GIT_SHA1}) that is on disk, linked or copied, worked out now from its contents
         * the first time it is asked for, one hash per file at a time and kept while the file is unchanged. A git-kept
         * file's git hash is worked out in that same read and must be the one it is known by, so a blob of the cache
         * whose bytes aren't what its name says is refused here rather than given a SHA-256. Likewise an LFS file copied
         * into its snapshot, once its {@link #id()} is known (worked out from it at first need, and fixed from then on),
         * must still hash to that id: one rewritten since is refused rather than given another SHA-256.
         *
         * <p>Empty only for a git-kept file not downloaded yet, for which the Hub gives git's hash alone: a decision
         * needed before its download is made on its {@link #repo()}, {@link #commit()} and {@link #path()}, and must be
         * made again on this SHA-256 once the file is on disk, before it is opened. Unlike {@link #id()}, it is the same
         * for a Hub file found in a model folder (known by its path) as for that file in the Hub cache, so it is what a
         * rule meant to hold in every state compares; {@link #contentId()} gives it as such a rule matches it.
         *
         * @throws java.io.UncheckedIOException when the file on disk has to be read and can't be, or a git-kept file's
         *                                      bytes don't have the git hash it is known by, or a copy's bytes no
         *                                      longer the SHA-256 its id fixed (a
         *                                      {@link org.fornax4j.hub.HubException} of
         *                                      {@link org.fornax4j.hub.HubException.Reason#CHECKSUM_MISMATCH}, as its cause)
         */
        public Optional<String> sha256() {
            if (hash != null && by == By.SHA256) return Optional.of(hash);
            if (onDisk == null) return Optional.empty();
            if (by == By.SHA256) {   // a copy in its snapshot: its id, once known, is what its bytes must hash to
                String now = hashes.sha256(onDisk);
                if (!id.compareAndSet(null, "sha256:" + now) && !id.get().equals("sha256:" + now))
                    throw new java.io.UncheckedIOException(new org.fornax4j.hub.HubException(
                            org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH, named, onDisk + " is known as "
                            + id.get() + ", but its bytes hash to " + now + ": changed since it was resolved"));
                return Optional.of(now);
            }
            if (by != By.GIT_SHA1) return Optional.of(hashes.sha256(onDisk));
            FileHashes.Hashes h = hashes.withGitSha1(onDisk);
            if (!hash.equals(h.gitSha1()))
                throw new java.io.UncheckedIOException(new org.fornax4j.hub.HubException(
                        org.fornax4j.hub.HubException.Reason.CHECKSUM_MISMATCH, named, onDisk + " is known by git's hash "
                        + hash + ", but its bytes hash to " + h.gitSha1() + ": changed or damaged since it was downloaded"));
            return Optional.of(h.sha256());
        }

        /**
         * What a rule, list or record that pins a file's exact contents matches: {@code sha256:<hex>}, its
         * {@link #sha256()}, for every file on disk (a file the Hub keeps in LFS, one it keeps in git, linked or copied,
         * and a file by its path) and for an LFS file not downloaded yet, whose SHA-256 the Hub gives. Empty for a
         * git-kept file not downloaded yet: match it again once it is on disk, before it is opened. Never git's hash,
         * which {@link #id()} may be: git's hash locates a file and checks a download, but a SHA-1 match doesn't pin a
         * file's exact contents.
         *
         * @throws java.io.UncheckedIOException as {@link #sha256()} throws it
         */
        public Optional<String> contentId() { return sha256().map(h -> "sha256:" + h); }

        /**
         * What it is, as a string: {@code sha256:<hex>} or {@code git-sha1:<hex>} for a file of the Hub, the same at
         * any repo, commit or path and in any state of the cache, or {@code file:<real path>} for one outside the Hub
         * cache. Reads the file only for an LFS file copied into its snapshot where links fail, whose SHA-256 is worked
         * out as {@link #sha256()} works it out, the first time any of this, {@link #equals} or {@link #hashCode} needs
         * it: from then on its id is fixed, so a value's equality and hash code hold for its life, whatever happens to
         * the file after (a {@link #sha256()} of one rewritten since is refused). A Hub file found in a model folder,
         * outside the Hub cache, is known by its path here, so its id differs from the {@code sha256:} one it has when
         * not on disk; compare {@link #sha256()} for a rule meant to hold in every state.
         *
         * <p>A git-kept file's id is git's hash in every state, before its download and after, so values stay equal
         * across states of the cache; that hash locates the file and checks its download, but doesn't pin its exact
         * contents. A rule, list or record that pins contents matches {@link #contentId()}, not this.
         *
         * @throws java.io.UncheckedIOException when its id has to be worked out (a copy whose SHA-256 isn't known yet)
         *                                      and the file can't be read, as {@link #sha256()} throws it
         */
        public String id() {
            String known = id.get();
            if (known != null) return known;
            id.compareAndSet(null, "sha256:" + hashes.sha256(onDisk));   // a copy, at first need: fixed from then on
            return id.get();
        }

        /** The same role and {@link #id()}: what it holds, wherever it came from. */
        @Override public boolean equals(Object o) {
            return o == this || o instanceof File f && role.equals(f.role) && id().equals(f.id());
        }

        @Override public int hashCode() { return Objects.hash(role, id()); }

        /** Its role and {@link #id()}, read from nothing: {@code sha256:?} for a copy whose SHA-256 isn't known yet. */
        @Override public String toString() { String known = id.get(); return role + "=" + (known != null ? known : "sha256:?"); }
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

    /**
     * The model's id, as its name is listed (a catalogue alias's catalogue id, a reference or a path as given), for a
     * host's rules and records; for files run beside a model, their name.
     */
    public String id() { return found != null ? found.id() : name; }

    /** The use it was resolved for; empty for the files an engine runs beside a model ({@link LocalModels#resolveCompanion}). */
    public Optional<Capability> use() { return Optional.ofNullable(use); }

    /** Its files, in their roles, the model's main file first. */
    public List<File> files() { return files; }

    /** Whether every file is on disk already, so finding it downloads nothing. */
    public boolean onDisk() { return files.stream().allMatch(f -> f.onDisk != null); }

    LocalModels.Found found() { return found; }

    /**
     * This value with each file that wasn't on disk at the path {@code at} gives for its role, as downloaded since
     * ({@link LocalModels#files}): what a {@link Gate} decides on again once a git-kept file has a SHA-256.
     */
    Resolved downloaded(Map<String, Path> at) {
        return new Resolved(name, use, files.stream().map(f -> f.onDisk != null || at.get(f.role) == null ? f
                : new File(f.role, f.named, f.commit, f.path, f.by, f.hash, at.get(f.role), f.hashes, f.id)).toList(),
                found, set, path);
    }

    ModelSet set() { return set; }

    boolean path() { return path; }

    /**
     * Its files' roles and ids ({@link File#id}), as one string: the same for every spelling of the model. Works out a
     * copy's SHA-256 if it isn't known yet, as {@link File#id} does.
     */
    public String identity() { return files.stream().map(f -> f.role() + "=" + f.id()).collect(Collectors.joining(", ")); }

    @Override public boolean equals(Object o) { return o instanceof Resolved r && use == r.use && files.equals(r.files); }

    @Override public int hashCode() { return Objects.hash(use, files); }

    /** Its name and files, read from nothing ({@link File#toString}). */
    @Override public String toString() {
        return name + " -> " + files.stream().map(File::toString).collect(Collectors.joining(", "));
    }

    static boolean isSha256(String s) { return s.matches("[0-9a-f]{64}"); }

    static boolean isGitSha1(String s) { return s.matches("[0-9a-f]{40}"); }
}
