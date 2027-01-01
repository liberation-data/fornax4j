package org.fornax4j.hub;

import org.fornax4j.HfCache;
import org.fornax4j.hub.ModelSet.Source;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

/**
 * The Hugging Face hub cache's layout, as {@code huggingface_hub} (and so {@code hf download}, transformers and
 * diffusers) writes and reads it, so that what Fornax downloads Python tools find, and the reverse:
 * <pre>
 * &lt;root&gt;/models--org--name/
 *   blobs/&lt;etag&gt;                   file contents, named by the sha256 (LFS files) or git blob id (others)
 *   blobs/&lt;etag&gt;.incomplete        a download in progress; resumed from where it stopped
 *   snapshots/&lt;commit&gt;/&lt;path&gt;     relative symlinks into blobs/ (copies of them where links fail)
 *   snapshots/&lt;commit&gt;/&lt;path&gt;.copying   Fornax's: a copy not yet whole, moved into place when it is
 *   refs/&lt;branch&gt;                  the commit the branch pointed at when last downloaded
 * &lt;root&gt;/.locks/models--org--name/&lt;etag&gt;.lock      held while a blob is downloaded
 * &lt;root&gt;/.locks/models--org--name/&lt;etag&gt;.pending   Fornax's: which file a blob being fetched is (downloaded,
 *                                                      or copied into its snapshot), for status and evict
 * </pre>
 * The lock files are where {@code huggingface_hub} keeps its own, and its cache scan skips {@code .locks/}. Whether
 * links work is found once per cache, in a {@code .fornax-links-*} folder in the root that is deleted at once.
 */
final class CacheLayout {
    private final Path root;
    /** Whether links work here; null until {@link #links()} has tried. */
    private volatile Boolean links;

    CacheLayout(Path root) { this.root = root; }

    Path root() { return root; }

    static String folderName(String repo) { return "models--" + repo.replace("/", "--"); }

    static boolean isCommit(String revision) { return revision.matches("[0-9a-f]{40}"); }

    /** An LFS file's etag, and so its blob's name: the sha256 of its contents. */
    static boolean isSha256(String s) { return s.matches("[0-9a-f]{64}"); }

    Path repoDir(String repo) { return root.resolve(folderName(repo)); }

    Path blob(String repo, String etag) { return repoDir(repo).resolve("blobs").resolve(etag); }

    /** The repo's blobs folder, absolute: {@link #blobOf} gives blobs in it. */
    Path blobs(String repo) { return repoDir(repo).resolve("blobs").toAbsolutePath().normalize(); }

    Path incomplete(String repo, String etag) { return repoDir(repo).resolve("blobs").resolve(etag + ".incomplete"); }

    Path lockDir(String repo) { return root.resolve(".locks").resolve(folderName(repo)); }

    Path lock(String repo, String etag) { return lockDir(repo).resolve(etag + ".lock"); }

    Path pending(String repo, String etag) { return lockDir(repo).resolve(etag + ".pending"); }

    Path snapshots(String repo) { return repoDir(repo).resolve("snapshots"); }

    Path snapshotFile(String repo, String commit, String path) { return snapshots(repo).resolve(commit).resolve(path); }

    Optional<String> ref(String repo, String name) {
        Path p = repoDir(repo).resolve("refs").resolve(name);
        try { return Files.isRegularFile(p) ? Optional.of(Files.readString(p).trim()) : Optional.empty(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** Records that {@code name} pointed at {@code commit}; atomically, as two pulls may write it at once. */
    void writeRef(String repo, String name, String commit) throws IOException {
        Path p = repoDir(repo).resolve("refs").resolve(name);
        Files.createDirectories(p.getParent());
        writeWhole(p, commit);   // no trailing newline, like huggingface_hub
    }

    /**
     * Writes a small file whole and then moves it into place, so a reader never sees half of one: from a temporary file
     * of its own beside it, so that two writers at once (two pulls of one ref, of one fine-tune) each move a whole file
     * into place, the last one's staying. The temporary file starts with a dot, so that a scan of the folder (a ref's,
     * the fine-tunes') passes over one a killed writer left. A ref ({@link #writeRef}) and a fine-tune's manifest
     * ({@link FineTunes}) are written so.
     */
    static void writeWhole(Path target, String text) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".tmp");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Points {@code snapshots/<commit>/<path>} at {@code blobs/<etag>} with a relative symlink, or a copy where links fail. */
    Path link(String repo, String commit, String path, String etag) throws IOException { return link(repo, commit, path, etag, n -> {}); }

    /**
     * {@link #link(String, String, String, String)}, with {@code copied} told the bytes copied so far when links fail
     * here and the blob is copied instead. A copy is made beside the entry and moved into place, so an interrupted one
     * is never taken for the file. A whole copy already there (a pull this one waited for made it) is kept, not made again.
     */
    Path link(String repo, String commit, String path, String etag, LongConsumer copied) throws IOException {
        Path file = snapshotFile(repo, commit, path), blob = blob(repo, etag);
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == Files.size(blob)) return file;
        Files.createDirectories(file.getParent());
        Files.deleteIfExists(file);
        for (int tries = 0; tries < 2 && links(); tries++) {
            beforeLinking.run();
            try {
                Files.createSymbolicLink(file, file.getParent().relativize(blob));
                return file;
            } catch (FileAlreadyExistsException e) {   // another process (huggingface_hub) made it meanwhile: links work
                Files.deleteIfExists(file);              // once more, then this one file is copied
            } catch (UnsupportedOperationException | FileSystemException e) {
                links = false;
            }
        }
        Path part = copying(file);
        copy(blob, part, (b, n) -> {}, copied, Long.MAX_VALUE);
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return file;
    }

    /** What sees each chunk {@link #copy} copies, in order: a digest, for a copy checked as it is made. */
    interface Chunks { void seen(byte[] chunk, int length); }

    /**
     * Copies {@code from} into {@code to} (made, or emptied), {@link FornaxHub#COPY_CHUNK} at a time: each chunk given to
     * {@code seen}, then {@code copied} told the bytes so far, which may throw to stop it (a cancel). Whatever it throws,
     * {@code to} is deleted. A blob copied into its snapshot where links fail ({@link #link}), and a file imported into
     * the cache, hashed as it is copied ({@link FornaxHub#importFile}), are copied so. No more than {@code max} bytes are
     * read, so a file that never ends ({@code /dev/zero}) or grew after it was checked is not read on.
     *
     * @return the bytes copied
     */
    static long copy(Path from, Path to, Chunks seen, LongConsumer copied, long max) throws IOException {
        try (InputStream in = Files.newInputStream(from); OutputStream out = Files.newOutputStream(to)) {
            byte[] buf = new byte[FornaxHub.COPY_CHUNK];
            long done = 0;
            for (int n; done < max && (n = in.read(buf, 0, (int) Math.min(buf.length, max - done))) > 0; ) {
                seen.seen(buf, n);
                out.write(buf, 0, n);
                copied.accept(done += n);
            }
            return done;
        } catch (IOException | RuntimeException | Error e) {
            Files.deleteIfExists(to);
            throw e;
        }
    }

    /** How a file is cloned into the cache where its file system can ({@link Reflink#cloneFile}): replaced in tests. */
    interface Cloner { boolean cloneFile(Path from, Path to); }

    /** {@link Reflink#cloneFile}, unless a test has put another in its place. */
    volatile Cloner cloner = Reflink::cloneFile;

    /**
     * Refuses a cache whose folders for {@code repo}'s file {@code path} at {@code commit} are links (or junctions, or
     * anything but folders) where they exist: {@code models--org--name}, its {@code blobs}, its {@code snapshots}, the
     * commit's snapshot and the folders in it on the way to the file, and {@code .locks} and the repo's folder in it. A
     * link there would have the folders made and the files moved through it, outside the cache. Only the root itself may
     * be a link, as a cache moved to another disk is. A stat of each, no more: an import that finds its file in place
     * makes this check each time ({@link FornaxHub#importFile}).
     *
     * @throws HubException ({@link HubException.Reason#CACHE_NOT_WRITABLE}) naming the first such folder
     */
    void refuseLinkedFolders(String repo, String commit, String path) throws HubException {
        List<Path> folders = new ArrayList<>(List.of(root.resolve(".locks"), lockDir(repo), repoDir(repo),
                repoDir(repo).resolve("blobs"), snapshots(repo)));
        Path snapshot = snapshots(repo).resolve(commit);
        folders.add(snapshot);
        Path entry = snapshot.resolve(path);
        for (Path p = entry.getParent(); p != null && p.startsWith(snapshot) && !p.equals(snapshot); p = p.getParent())
            folders.add(p);
        for (Path f : folders) {
            java.nio.file.attribute.BasicFileAttributes a;
            try { a = Files.readAttributes(f, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException absent) { continue; }
            catch (IOException e) {
                throw new HubException(HubException.Reason.CACHE_NOT_WRITABLE, repo, f + " can't be read: " + why(e), e);
            }
            if (!a.isDirectory() || a.isSymbolicLink() || a.isOther())
                throw new HubException(HubException.Reason.CACHE_NOT_WRITABLE, repo, f + (a.isSymbolicLink() || a.isOther()
                        ? " is a link: only the cache's folder itself may be one, not the folders in it" : " isn't a folder")
                        + ", so nothing is placed through it. Nothing was written.");
        }
    }

    /** Where {@link #link} copies a snapshot entry before moving it into place; a JVM killed mid-copy leaves it. */
    static Path copying(Path entry) { return entry.resolveSibling(entry.getFileName() + HfCache.COPYING); }

    /**
     * Whether a snapshot entry here can be a symbolic link to its blob. Not on Windows without Developer Mode, where
     * {@link #link} copies the blob instead, so a file takes its size twice: a pull counts it when it checks free space.
     * Found once, by making a link in the cache.
     */
    boolean links() throws IOException {
        Boolean l = links;
        if (l != null) return l;
        Path dir;
        try {
            Files.createDirectories(root);
            dir = Files.createTempDirectory(root, ".fornax-links-");
        } catch (IOException e) {
            throw new HubException(HubException.Reason.CACHE_NOT_WRITABLE, null, "the cache can't be written: " + root + ": " + why(e));
        }
        try {
            Path target = Files.createFile(dir.resolve("target"));
            try {
                Files.createSymbolicLink(dir.resolve("link"), target.getFileName());
                l = true;
            } catch (UnsupportedOperationException | FileSystemException e) {
                l = false;
            }
        } finally {
            Files.deleteIfExists(dir.resolve("link"));
            Files.deleteIfExists(dir.resolve("target"));
            Files.deleteIfExists(dir);
        }
        links = l;
        return l;
    }

    /** What a local IO failure was, in words: an {@link AccessDeniedException}'s message is only its path. */
    static String why(IOException e) {
        if (e instanceof AccessDeniedException) return "permission denied";
        if (e instanceof FileSystemException f && f.getReason() != null) return f.getReason();
        return e.toString();
    }

    /** For tests: as on a disk where links fail. */
    void copyInsteadOfLinking() { links = false; }

    /** For tests: run before each try at linking a snapshot entry, as another process could make it then. */
    volatile Runnable beforeLinking = () -> {};

    /**
     * The file in a snapshot of the source's repo. A commit revision is that snapshot only, unless the source has the
     * file's sha256: then another snapshot's file is it too when it links to the blob of that name (the repo moved on, the
     * file didn't). A branch prefers the snapshot its ref names, then {@code main}'s, then any other, as
     * {@link org.fornax4j.HfCache#find} accepts any: an older snapshot's file is still the model, and offline
     * it is the only one there is.
     */
    Optional<Path> find(Source s) {
        boolean commit = isCommit(s.revision());
        if (commit) {
            Path p = snapshotFile(s.repo(), s.revision(), s.file());
            if (Files.isRegularFile(p)) return Optional.of(p);
            if (s.sha256() == null) return Optional.empty();
        }
        Path snaps = snapshots(s.repo());
        if (!Files.isDirectory(snaps)) return Optional.empty();
        List<String> order = new ArrayList<>();
        if (!commit) {
            ref(s.repo(), s.revision()).ifPresent(order::add);
            ref(s.repo(), "main").ifPresent(order::add);
        }
        try (Stream<Path> l = Files.list(snaps)) {
            l.map(p -> p.getFileName().toString()).sorted().forEach(order::add);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        for (String c : order) {
            Path p = snapshotFile(s.repo(), c, s.file());
            if (!Files.isRegularFile(p)) continue;   // follows the link; a dangling one doesn't count
            if (!commit || isBlob(s.repo(), p, s.sha256())) return Optional.of(p);
        }
        return Optional.empty();
    }

    /** Whether the snapshot entry links to the blob named {@code sha256} (a copy, where links failed, isn't known to be it). */
    private boolean isBlob(String repo, Path entry, String sha256) {
        try { return blob(repo, sha256).toAbsolutePath().normalize().equals(blobOf(repo, entry)); }
        catch (IOException e) { return false; }
    }

    /** A download in progress for {@code path} of {@code repo}: its etag and expected size, from the .pending note. */
    record Pending(String etag, String path, long size) {}

    void writePending(String repo, String etag, String path, long size) throws IOException {
        Path p = pending(repo, etag);
        Files.createDirectories(p.getParent());
        Files.writeString(p, path + "\n" + size + "\n", StandardCharsets.UTF_8);
    }

    List<Pending> pendings(String repo) {
        Path dir = lockDir(repo);
        if (!Files.isDirectory(dir)) return List.of();
        List<Pending> out = new ArrayList<>();
        try (Stream<Path> l = Files.list(dir)) {
            for (Path p : l.filter(x -> x.getFileName().toString().endsWith(".pending")).sorted().toList()) {
                String name = p.getFileName().toString();
                try {
                    String[] lines = Files.readString(p, StandardCharsets.UTF_8).split("\n");
                    if (lines.length >= 2)
                        out.add(new Pending(name.substring(0, name.length() - ".pending".length()), lines[0], Long.parseLong(lines[1].trim())));
                } catch (NoSuchFileException | NumberFormatException ignored) {   // finished (or garbled) meanwhile
                }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return out;
    }

    /** Every snapshot entry of {@code repo} (links and copies alike), deepest first, for eviction. */
    List<Path> snapshotEntries(String repo) throws IOException {
        Path snaps = snapshots(repo);
        if (!Files.isDirectory(snaps)) return List.of();
        try (Stream<Path> w = Files.walk(snaps)) {
            return w.filter(p -> !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).sorted(Comparator.reverseOrder()).toList();
        }
    }

    /** The blob a snapshot entry links to, or null for a copy (or a link outside blobs/). */
    Path blobOf(String repo, Path entry) throws IOException {
        if (!Files.isSymbolicLink(entry)) return null;
        Path target = entry.getParent().resolve(Files.readSymbolicLink(entry)).toAbsolutePath().normalize();
        return blobs(repo).equals(target.getParent()) ? target : null;
    }
}
