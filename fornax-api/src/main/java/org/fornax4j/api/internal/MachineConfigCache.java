package org.fornax4j.api.internal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * This account's copy of the machine's config, as last read (#1269): the settings it made, not its bytes, kept with
 * the key of the file they were read from ({@link TrustedFile.Content#key}). Used only when the machine's file is
 * taken but another program keeps it from being read in time ({@link TrustedFile.Blocked}), and only when the file's
 * key now is the one kept. A properties file in the account's own Fornax4j folder, never the machine's:
 * <pre>
 * format = 1
 * file = C:\ProgramData\fornax4j\shared-server.properties
 * key = id=...;change=...;size=...;acl=...
 * read-at = 2026-12-26T09:00:00Z
 * value.offline = true
 * </pre>
 * The account could edit it, as it could start its own JVM with any settings: the machine's config binds the shared
 * server across accounts, never one account's own processes. Anything wrong with it, of any kind, is as if there were
 * none.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class MachineConfigCache {
    private MachineConfigCache() {}

    /** The copy's name, in the account's config folder. */
    public static final String FILE = "machine-config-cache.properties";

    /** The most of a copy read: anything far past what a config's settings take is no copy. */
    static final int MAX_BYTES = 64 << 10;

    private static final String FORMAT = "format", SOURCE = "file", KEY = "key", READ_AT = "read-at",
            VALUE = "value.";

    /**
     * A copy kept.
     *
     * @param values the settings, by key
     * @param readAt when the file was read
     */
    public record Copy(Map<String, String> values, Instant readAt) {
        public Copy { values = Map.copyOf(values); }
    }

    /**
     * Keeps {@code values}, read from {@code file} with {@code key}, in {@code cache}: written whole to a file beside
     * it, then moved over it, so that a reader finds the last copy or this one, never part of one. A failure is passed
     * over: with no copy, a file held open is refused, as it would be anyway.
     */
    public static void store(Path cache, Path file, String key, Map<String, String> values) {
        Properties p = new Properties();
        p.setProperty(FORMAT, "1");
        p.setProperty(SOURCE, file.toString());
        p.setProperty(KEY, key);
        p.setProperty(READ_AT, Instant.now().toString());
        values.forEach((k, v) -> p.setProperty(VALUE + k, v));
        Path temp = null;
        try {
            Files.createDirectories(cache.getParent());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            p.store(out, "Fornax4j: this account's copy of the machine's shared-server config, as last read; used only "
                    + "while that file is held open by another program");
            temp = Files.createTempFile(cache.getParent(), "." + FILE, ".tmp");
            Files.write(temp, out.toByteArray());
            try {
                Files.move(temp, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, cache, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (IOException | RuntimeException e) {   // no copy kept: nothing else changes
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * The copy in {@code cache} of {@code file}'s settings, when it was kept under {@code key}; null when there is
     * none, it is of another file or another key, or anything about it is wrong.
     */
    public static Copy load(Path cache, Path file, String key) {
        try {
            if (!Files.isRegularFile(cache, LinkOption.NOFOLLOW_LINKS)) return null;
            byte[] bytes;
            try (InputStream in = Files.newInputStream(cache, LinkOption.NOFOLLOW_LINKS)) {
                bytes = in.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) return null;
            Properties p = new Properties();
            p.load(new ByteArrayInputStream(bytes));
            if (!"1".equals(p.getProperty(FORMAT)) || !file.toString().equals(p.getProperty(SOURCE))
                    || key == null || !key.equals(p.getProperty(KEY)))
                return null;
            Instant readAt = Instant.parse(p.getProperty(READ_AT, ""));
            Map<String, String> values = new TreeMap<>();
            for (String k : p.stringPropertyNames()) {
                if (k.startsWith(VALUE)) values.put(k.substring(VALUE.length()), p.getProperty(k));
                else if (!k.equals(FORMAT) && !k.equals(SOURCE) && !k.equals(KEY) && !k.equals(READ_AT)) return null;
            }
            return new Copy(values, readAt);
        } catch (IOException | RuntimeException e) {   // a malformed \\uXXXX, a bad time, unreadable: no copy
            return null;
        }
    }
}
