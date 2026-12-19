package org.fornax4j.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The SHA-256 of a model's file, for the server's access rules ({@link Access}), which may allow a model by the hash of
 * its file whatever it is named. A file in the Hugging Face cache is a link in a snapshot to its blob, named by the
 * SHA-256 the Hub gave it, which is read from the name ({@link #hubBlob}); any other (a path the server was started
 * with) is hashed once, and the hash kept while the file's size and modified time are as they were, so a request pays
 * for it at most once a file, and only where a hash is read ({@link Access#decide}).
 */
final class ModelDigests {
    private ModelDigests() {}

    /**
     * A file's hash as last read, with what says it is still the same file: its size and modified time, which a writer
     * can set back, and, where the file system has them, its identity (inode) and its status-change time ({@code ctime}),
     * which no writer can set back without the system's own rights: a file rewritten or replaced in place changes it.
     * So a file kept by its hash isn't trusted on the times a writer chooses alone.
     */
    private record Known(long size, long modified, Object key, Object changed, String sha256) {}

    private static final Map<Path, Known> KNOWN = new ConcurrentHashMap<>();

    /**
     * The file's SHA-256 in lower-case hex, or null when it can't be read (gone, or a folder).
     */
    static String sha256(Path file) {
        try {
            Path real = file.toRealPath();
            String blob = hubBlob(file, real);
            if (blob != null) return blob;
            BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class);
            if (!a.isRegularFile()) return null;
            Object changed = changed(real);
            Known k = KNOWN.get(real);
            if (k != null && k.size() == a.size() && k.modified() == a.lastModifiedTime().toMillis()
                    && java.util.Objects.equals(k.key(), a.fileKey()) && java.util.Objects.equals(k.changed(), changed))
                return k.sha256();
            String sha = hash(real);
            KNOWN.put(real, new Known(a.size(), a.lastModifiedTime().toMillis(), a.fileKey(), changed, sha));
            return sha;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The SHA-256 the Hub named {@code real} by, when {@code file} is a link in a Hugging Face cache's snapshot to its
     * blob: {@code real} is {@code models--*}{@code /blobs/<sha256>} and {@code file}'s folder is in that same
     * {@code models--*}{@code /snapshots}. Null for any other, which is hashed: a file named like a hash in some other
     * {@code blobs} folder is taken for what it holds, not what it is called.
     */
    private static String hubBlob(Path file, Path real) throws IOException {
        Path blobs = real.getParent();
        Path repo = blobs == null ? null : blobs.getParent();
        String name = real.getFileName().toString();
        if (repo == null || repo.getFileName() == null || !blobs.getFileName().toString().equals("blobs")
                || !repo.getFileName().toString().startsWith("models--") || !AllowedModelsFile.sha256(name)) return null;
        Path folder = file.toAbsolutePath().getParent();
        if (folder == null || !folder.toRealPath().startsWith(repo.resolve("snapshots"))) return null;
        return name.toLowerCase(Locale.ROOT);
    }

    /** The file's status-change time, where the file system gives it ({@code unix:ctime}); else null. */
    private static Object changed(Path file) {
        try { return Files.getAttribute(file, "unix:ctime"); }
        catch (IOException | RuntimeException e) { return null; }
    }

    private static String hash(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) { return HexFormat.of().formatHex(ApiKeys.digest(in)); }
    }
}
