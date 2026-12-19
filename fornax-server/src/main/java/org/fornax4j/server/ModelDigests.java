package org.fornax4j.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The SHA-256 of a model's file, for the server's access rules ({@link Access}), which may allow a model by the hash of
 * its file whatever it is named. A file in the Hugging Face cache is a link to its blob, named by the SHA-256 the Hub
 * gave it, which is read from the name; any other (a path the server was started with) is hashed once, and the hash
 * kept while the file's size and modified time are as they were, so a request pays for it at most once a file.
 */
final class ModelDigests {
    private ModelDigests() {}

    /** A file's hash as last read, with what says it is still the same file. */
    private record Known(long size, long modified, String sha256) {}

    private static final Map<Path, Known> KNOWN = new ConcurrentHashMap<>();

    /**
     * The file's SHA-256 in lower-case hex, or null when it can't be read (gone, or a folder).
     */
    static String sha256(Path file) {
        try {
            Path real = file.toRealPath();
            Path parent = real.getParent();
            String name = real.getFileName().toString();
            if (parent != null && parent.getFileName() != null && parent.getFileName().toString().equals("blobs")
                    && AllowedModelsFile.sha256(name)) return name.toLowerCase(java.util.Locale.ROOT);
            BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class);
            if (!a.isRegularFile()) return null;
            Known k = KNOWN.get(real);
            if (k != null && k.size() == a.size() && k.modified() == a.lastModifiedTime().toMillis()) return k.sha256();
            String sha = hash(real);
            KNOWN.put(real, new Known(a.size(), a.lastModifiedTime().toMillis(), sha));
            return sha;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String hash(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) { return HexFormat.of().formatHex(ApiKeys.digest(in)); }
    }
}
