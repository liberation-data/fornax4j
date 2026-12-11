package org.liberationdata.fornax.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A server's keys file ({@link ApiKeys}), read at start and looked at again while it runs, so that a key revoked
 * stops working without a restart.
 *
 * <p>At start, a file that can't be read or is malformed (over {@link ApiKeys#MAX_BYTES} included) is an
 * {@link IllegalArgumentException} with the reason: the server doesn't start. So is one that isn't a regular file
 * ({@link #notRegular}). So, on POSIX, is one that its group or others may write, that is in a directory they may write,
 * that has a directory or link on its path that isn't root's or the server's user's or that they may write, or that
 * isn't itself root's or the server's user's ({@link OwnedFile#unsafe}, the plugins file's check too): they could add
 * a key of their own. An empty file, or one of comments only, is a server no key opens, never one left open.
 *
 * <p>While it runs, a request looks at the file at most once a second ({@link #current}): it reads it, and compares
 * a hash of its content with the last one's, re-parsing only if it changed. Content rather than the modified time or
 * the size, as an editor can save twice in one second at the same size. One request does the look; the others
 * meanwhile go on with the keys they have rather than wait for it ({@link #looking}), so no request waits on another,
 * and none longer than one read of the file. But not for ever: once a look has gone {@link #STALE_NANOS} without
 * finishing (a stalled network or FUSE file system), every request is refused (503), as a key revoked meanwhile would
 * otherwise keep working as long as the file system hangs. Timed from the look's start, not the last look's end: after
 * a quiet spell the keys are old, but a look just begun isn't a stalled one. A file that turns unreadable,
 * malformed, unsafe or not a regular file, or a look that fails in any other way, leaves no keys: every request is refused
 * (503) until it is good again, and the reason is logged once per change of the file, not per request; the path is
 * checked at each look, as it costs a stat a directory next to the read. A request already under way when its
 * key is revoked runs to its end: a long streaming chat outlives it.
 */
final class KeysFile {
    /** How often a request may look at the file. */
    static final long INTERVAL_NANOS = 1_000_000_000L;

    /** How long a look may be under way before requests are refused rather than given the keys there are. */
    static final long STALE_NANOS = 5 * INTERVAL_NANOS;

    /** How the file is read: {@link ApiKeys#read}, bounded; a test's may block. */
    interface Reader { byte[] read(Path path) throws IOException; }

    private final Path path;
    private final byte[] defaultDigest;
    private final Consumer<String> log;
    private final LongSupplier nanos;
    private final Reader reader;
    /** The user the server runs as ({@link ApiKeys#processUid}), who may own the file and its path besides root. */
    private final int uid;
    /**
     * When the look under way began, by {@link #nanos}; null when none is. Taken by a compare-and-set that carries the
     * start, so a request that finds it taken also finds when, never an earlier look's time.
     */
    private final AtomicReference<Long> looking = new AtomicReference<>();
    /** Whether a stalled look has been logged: once a stall, cleared when a look finishes. */
    private final AtomicBoolean stallLogged = new AtomicBoolean();
    /** When the file was last looked at, by {@link #nanos}. */
    private volatile long lookedAt;
    /** The keys, or null while the file can't be read or is malformed. */
    private volatile KeySet keys;
    /** What the last look found: the content's hash, or the reason it couldn't be used. Under {@link #looking}. */
    private String seen;

    KeysFile(Path path, byte[] defaultDigest, Consumer<String> log, LongSupplier nanos) {
        this(path, defaultDigest, log, nanos, p -> ApiKeys.read(p));
    }

    KeysFile(Path path, byte[] defaultDigest, Consumer<String> log, LongSupplier nanos, Reader reader) {
        this(path, defaultDigest, log, nanos, reader, ApiKeys.processUid());
    }

    /**
     * Reads the file, and logs its keys (and a warning when others may read it).
     *
     * @param defaultDigest the SHA-256 of {@link FornaxServer.Builder#apiKey}'s key, or null
     * @param uid           the user the server runs as; a test's may be another
     * @throws IllegalArgumentException when it can't be read, isn't a regular file, is malformed, or isn't safe
     *                                  ({@link OwnedFile#unsafe}): its path and the reason
     */
    KeysFile(Path path, byte[] defaultDigest, Consumer<String> log, LongSupplier nanos, Reader reader, int uid) {
        this.path = path;
        this.uid = uid;
        this.defaultDigest = defaultDigest == null ? null : defaultDigest.clone();
        this.log = log;
        this.nanos = nanos;
        this.reader = reader;
        String irregular = notRegular(path);
        if (irregular != null) throw new IllegalArgumentException("the API keys file " + path + " " + irregular);
        byte[] content;
        try { content = reader.read(path); }
        catch (IOException e) { throw new IllegalArgumentException("the API keys file " + path + " " + OwnedFile.reason(e)); }
        catch (IllegalArgumentException e) { throw malformed(e); }
        try { keys = KeySet.of(this.defaultDigest, ApiKeys.parse(content)); }
        catch (IllegalArgumentException e) { throw malformed(e); }
        String unsafe = OwnedFile.unsafe(path, uid, OwnedFile.KEYS);
        if (unsafe != null) throw new IllegalArgumentException("the API keys file " + path + " " + unsafe);
        seen = fingerprint(content);
        lookedAt = nanos.getAsLong();
        log.accept(summary(keys));
        String others = othersMayRead(path);
        if (others != null)
            log.accept("warning: the API keys file " + path + " is readable by " + others + "; " + fix(others));
    }

    private IllegalArgumentException malformed(IllegalArgumentException e) {
        return new IllegalArgumentException("the API keys file " + path + " is malformed: " + e.getMessage());
    }

    /**
     * What to take away: only the bits warned of, never the owner's, and not the group's where the server reads the
     * file through its group (a service user's {@code 0640} file, which {@link ApiKeys} keeps on a rewrite), as a
     * {@code chmod 600} there would leave the server unable to read it, every request a 503.
     */
    private static String fix(String others) {
        return switch (others) {
            case "others" -> "chmod o-r it";
            case "group" -> "chmod g-r it, unless the server reads it through its group";
            default -> "chmod go-r it (o-r if the server reads it through its group)";
        };
    }

    /**
     * The keys to check a request against, the file looked at first if a second has passed since the last look; null
     * while the file can't be read or is malformed, and while another request's look has been under way for
     * {@link #STALE_NANOS}.
     */
    KeySet current() {
        long now = nanos.getAsLong();
        if (now - lookedAt >= INTERVAL_NANOS) {
            Long started = looking.get();
            if (started == null && looking.compareAndSet(null, now)) {
                try {
                    if (nanos.getAsLong() - lookedAt >= INTERVAL_NANOS) {
                        try { look(); }
                        finally { lookedAt = nanos.getAsLong(); stallLogged.set(false); }
                    }
                } finally {
                    looking.set(null);
                }
            } else if ((started = looking.get()) != null && now - started >= STALE_NANOS) {
                if (stallLogged.compareAndSet(false, true))
                    log.accept("the API keys file " + path + " has been read for over " + STALE_NANOS / INTERVAL_NANOS
                            + " s without an answer (a stalled file system?); every request is refused (503) until it answers");
                return null;
            }
        }
        return keys;
    }

    /** Under {@link #looking}. Anything that goes wrong leaves no keys: a revoked key never outlives a failed look. */
    private void look() {
        try {
            String irregular = notRegular(path);
            if (irregular != null) { fail(irregular); return; }
            byte[] content;
            try { content = reader.read(path); }
            catch (IOException e) { fail(OwnedFile.reason(e)); return; }
            catch (IllegalArgumentException e) { fail("is malformed: " + e.getMessage()); return; }
            String unsafe = OwnedFile.unsafe(path, uid, OwnedFile.KEYS);
            if (unsafe != null) { fail(unsafe); return; }
            String now = fingerprint(content);
            if (now.equals(seen)) return;
            try {
                KeySet next = KeySet.of(defaultDigest, ApiKeys.parse(content));
                seen = now;
                keys = next;
                log.accept(summary(next));
            } catch (IllegalArgumentException e) {
                fail("is malformed: " + e.getMessage());
                seen = now;   // the same bad content isn't parsed or logged again
            }
        } catch (RuntimeException | Error e) {
            fail("can't be read (" + e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "") + ")");
        }
    }

    /** No keys, and the reason logged if it isn't the last look's. */
    private void fail(String why) {
        keys = null;
        if (why.equals(seen)) return;
        seen = why;
        log.accept(failed(why));
    }

    /** A hash of the content: tagged, so no reason a read failed can equal one. */
    private static String fingerprint(byte[] content) { return "sha256:" + HexFormat.of().formatHex(ApiKeys.digest(content)); }

    private String failed(String why) {
        return "the API keys file " + path + " " + why + "; every request is refused (503) until it is fixed";
    }

    /** {@code API keys: 2 (default, laptop)}: names only. */
    static String summary(KeySet keys) {
        return "API keys: " + keys.size()
                + (keys.size() == 0 ? " (none: every request is refused)" : " (" + String.join(", ", keys.names()) + ")");
    }

    /**
     * Why the file can't be read as a keys file, or null: when it isn't a regular file (following links, as the read
     * does), or can't be looked at ({@link OwnedFile#reason}). Looked at before the read, as opening a FIFO with no
     * writer waits for ever: the look would hold {@link #looking}, and every request would be a 503 until a restart.
     */
    static String notRegular(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class).isRegularFile() ? null
                    : ApiKeys.NOT_REGULAR + ": a keys file is a plain file";
        } catch (IOException e) {
            return OwnedFile.reason(e);
        }
    }

    /** "group", "others" or "group and others" when they may read the file, on POSIX; null when not, or elsewhere. */
    static String othersMayRead(Path path) {
        if (!ApiKeys.posix()) return null;
        Set<PosixFilePermission> p;
        try { p = Files.getPosixFilePermissions(path); }
        catch (IOException | UnsupportedOperationException e) { return null; }
        return OwnedFile.who(p.contains(PosixFilePermission.GROUP_READ), p.contains(PosixFilePermission.OTHERS_READ));
    }
}
