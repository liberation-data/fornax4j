package org.fornax4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The SHA-256 of files on disk, worked out only when asked ({@link Resolved.File#sha256()}): a model's file is gigabytes,
 * so nothing is hashed until something wants the hash. One hash per file at a time: a second asker of a file being
 * hashed waits for that hash rather than reading the file again. What is worked out is kept for the
 * {@link #DEFAULT_MAX} files asked of most recently, each with what changes when the file does (its file key, which is
 * its inode where there is one, its size, its modification and change times), so a file rewritten in place, even with
 * its old size and modification time put back, is hashed again. For a file the Hub keeps in git, git's hash of it is
 * worked out in the same read ({@link #withGitSha1}), so its git hash can be checked as its SHA-256 is worked out.
 */
final class FileHashes {
    /** How many files' hashes are kept: far more than the models one process serves. */
    static final int DEFAULT_MAX = 1024;

    /** What changes when a file does. */
    private record Stamp(Object fileKey, long size, long modified, long changed) {}

    /** A file's hashes, as lower-case hex: its SHA-256, and git's hash of it where that was asked for, else null. */
    record Hashes(String sha256, String gitSha1) {}

    private record Done(Stamp stamp, Hashes hashes) {}

    private final int max;
    private final Map<Path, Done> done;
    private final ConcurrentHashMap<Path, CompletableFuture<Hashes>> running = new ConcurrentHashMap<>();
    private final AtomicInteger hashed = new AtomicInteger();
    /** Told of each file as it starts to be hashed: for tests, which slow it down to make askers overlap. */
    private final Consumer<Path> starting;

    FileHashes() { this(DEFAULT_MAX, p -> {}); }

    FileHashes(int max, Consumer<Path> starting) {
        if (max < 1) throw new IllegalArgumentException("max " + max);
        this.max = max;
        this.starting = starting;
        this.done = new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Path, Done> eldest) { return size() > FileHashes.this.max; }
        };
    }

    /** How many times a file has been read to hash it: for tests that nothing is hashed twice, or at all. */
    int hashed() { return hashed.get(); }

    /**
     * The SHA-256 of the file, as lower-case hex: the one kept for it if the file hasn't changed since, else read now.
     *
     * @throws UncheckedIOException when the file can't be read
     */
    String sha256(Path file) { return hash(file, false).sha256(); }

    /**
     * The SHA-256 of the file and git's hash of it, {@code sha1("blob " + size + "\0" + bytes)}, both worked out in one
     * read: those kept for it if the file hasn't changed since and git's was worked out then too, else read now.
     *
     * @throws UncheckedIOException when the file can't be read
     */
    Hashes withGitSha1(Path file) { return hash(file, true); }

    private Hashes hash(Path file, boolean git) {
        Path real;
        try { real = file.toRealPath(); }
        catch (IOException e) { throw new UncheckedIOException(file + ": " + e.getMessage(), e); }
        while (true) {
            Optional<Hashes> kept = kept(real, stamp(real), git);
            if (kept.isPresent()) return kept.get();
            CompletableFuture<Hashes> mine = new CompletableFuture<>();
            CompletableFuture<Hashes> other = running.putIfAbsent(real, mine);
            if (other != null) {   // another asker is hashing it: wait, then take what it kept (or hash, if it changed)
                try { other.join(); }
                catch (CompletionException | java.util.concurrent.CancellationException e) { /* asked again below */ }
                continue;
            }
            try {
                Stamp before = stamp(real);
                kept = kept(real, before, git);   // finished between the look above and this one's turn
                if (kept.isPresent()) {
                    mine.complete(kept.get());
                    return kept.get();
                }
                hashed.incrementAndGet();
                starting.accept(real);
                Hashes h = digest(real, git ? before.size() : -1);
                Stamp after = stamp(real);
                if (before.equals(after))   // changed while read: not kept, so the next asker reads it again
                    synchronized (done) { done.put(real, new Done(after, h)); }
                mine.complete(h);
                return h;
            } catch (RuntimeException | Error e) {   // either way, its waiters ask again
                mine.completeExceptionally(e);
                throw e;
            } finally {
                running.remove(real, mine);
            }
        }
    }

    private Optional<Hashes> kept(Path real, Stamp now, boolean git) {
        synchronized (done) {
            Done d = done.get(real);
            return d != null && d.stamp().equals(now) && (!git || d.hashes().gitSha1() != null)
                    ? Optional.of(d.hashes()) : Optional.empty();
        }
    }

    private static Stamp stamp(Path real) {
        try {
            BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class);
            long changed = -1;
            try {   // the change time moves on any write, and on putting a modification time back
                if (Files.getAttribute(real, "unix:ctime") instanceof FileTime t) changed = t.to(TimeUnit.NANOSECONDS);
            } catch (UnsupportedOperationException | IllegalArgumentException e) { /* no unix view: the rest decides */ }
            return new Stamp(a.fileKey(), a.size(), a.lastModifiedTime().to(TimeUnit.NANOSECONDS), changed);
        } catch (IOException e) { throw new UncheckedIOException(real + ": " + e.getMessage(), e); }
    }

    /** Its SHA-256, and for a {@code size} of 0 or more git's hash of it too, as of that size, in one read. */
    private static Hashes digest(Path real, long size) {
        if (size < 0) {
            try { return new Hashes(BundledNatives.sha256(real), null); }
            catch (IOException e) { throw new UncheckedIOException(real + ": " + e.getMessage(), e); }
        }
        try (java.io.InputStream in = Files.newInputStream(real)) {
            var sha256 = java.security.MessageDigest.getInstance("SHA-256");
            var sha1 = java.security.MessageDigest.getInstance("SHA-1");
            sha1.update(("blob " + size + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                sha256.update(buf, 0, n);
                sha1.update(buf, 0, n);
            }
            var hex = java.util.HexFormat.of();
            return new Hashes(hex.formatHex(sha256.digest()), hex.formatHex(sha1.digest()));
        } catch (IOException e) {
            throw new UncheckedIOException(real + ": " + e.getMessage(), e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every JDK has both
        }
    }

    /** Git's hash of a file, {@code sha1("blob " + size + "\0" + bytes)}, as lower-case hex: read whole, for a small file. */
    static String gitSha1(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-1");
            d.update(("blob " + bytes.length + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return java.util.HexFormat.of().formatHex(d.digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /**
     * The name of the blob a file is, when its real path is a blob in the Hugging Face cache at {@code cacheRoot}
     * ({@code <root>/models--<owner>--<name>/blobs/<name>}): a blob there is named for its contents, by the download
     * that checked them, so its name is its hash. Empty for a file anywhere else, however its folders are named: its
     * name says nothing, and it is hashed.
     */
    static Optional<String> blobName(Path file, Path cacheRoot) {
        try {
            Path real = file.toRealPath(), root = cacheRoot.toRealPath();
            Path blobs = real.getParent(), repo = blobs == null ? null : blobs.getParent();
            if (repo == null || !root.equals(repo.getParent()) || !"blobs".equals(String.valueOf(blobs.getFileName()))
                    || !String.valueOf(repo.getFileName()).startsWith("models--"))
                return Optional.empty();
            return Optional.of(real.getFileName().toString());
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
