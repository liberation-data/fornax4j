package org.liberationdata.fornax.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * The JSON files a server keeps in its data directory ({@link FornaxServer.Builder#dataDir}): the pins
 * ({@link SavedPins}) and the models downloaded by reference ({@link SavedRequested}). Each is read with a cap, so a
 * huge one is refused rather than read whole, and written whole and at once, so that the next start finds the old file
 * or the new, never half of one.
 */
final class DataFiles {
    /** The most of a file read: far more than any of these takes. */
    static final int MAX_BYTES = 1 << 20;

    private DataFiles() {}

    /**
     * The JSON a file holds, parsed.
     *
     * @param what what the file is, for a refusal: "a pins file"
     * @throws NoSuchFileException      for no file
     * @throws IllegalArgumentException for one over {@link #MAX_BYTES}, one that isn't JSON, or one that isn't a regular
     *                                  file: a FIFO no one writes would hold the open, and the start, for ever
     */
    static Object read(Path file, String what) throws IOException {
        if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile())
            throw new IllegalArgumentException("it " + ApiKeys.NOT_REGULAR);
        byte[] content;
        try (InputStream in = Files.newInputStream(file)) { content = in.readNBytes(MAX_BYTES + 1); }
        if (content.length > MAX_BYTES) throw new IllegalArgumentException("it is over 1 MiB, too big to be " + what);
        return org.liberationdata.fornax.Json.parse(new String(content, StandardCharsets.UTF_8));
    }

    /**
     * Writes the JSON to the file at once: a temporary file beside it, flushed to disk, renamed over it, and the
     * directory flushed. Atomic where the platform renames atomically; where it doesn't, a plain replace. The directory
     * is made if need be; the temporary file is gone afterwards, whether or not the write worked.
     */
    static void write(Path file, Object json) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer b = ByteBuffer.wrap((Json.write(json) + "\n").getBytes(StandardCharsets.UTF_8));
                while (b.hasRemaining()) ch.write(b);
                ch.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            ApiKeys.syncDirectory(dir);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** An exception's reason, for a log line: its class and message. */
    static String reason(Exception e) {
        return e.getMessage() != null ? e.getClass().getSimpleName() + ": " + e.getMessage() : e.toString();
    }
}
