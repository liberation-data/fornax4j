package org.liberationdata.fornax.server;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 * isn't itself root's or the server's user's ({@link #unsafe}): they could add a key of their own. An empty file, or
 * one of comments only, is a server no key opens, never one left open.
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
     *                                  ({@link #unsafe}): its path and the reason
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
        catch (IOException e) { throw new IllegalArgumentException("the API keys file " + path + " " + reason(e)); }
        catch (IllegalArgumentException e) { throw malformed(e); }
        try { keys = KeySet.of(this.defaultDigest, ApiKeys.parse(content)); }
        catch (IllegalArgumentException e) { throw malformed(e); }
        String unsafe = unsafe(path, uid);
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
            catch (IOException e) { fail(reason(e)); return; }
            catch (IllegalArgumentException e) { fail("is malformed: " + e.getMessage()); return; }
            String unsafe = unsafe(path, uid);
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

    /** Why a read failed, in words, without the exception's class. */
    private static String reason(IOException e) {
        if (e instanceof NoSuchFileException) return "doesn't exist";
        if (e instanceof AccessDeniedException) return "can't be read (permission denied)";
        return "can't be read (" + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()) + ")";
    }

    /** {@code API keys: 2 (default, laptop)}: names only. */
    static String summary(KeySet keys) {
        return "API keys: " + keys.size()
                + (keys.size() == 0 ? " (none: every request is refused)" : " (" + String.join(", ", keys.names()) + ")");
    }

    /**
     * Why the file can't be read as a keys file, or null: when it isn't a regular file (following links, as the read
     * does), or can't be looked at ({@link #reason}). Looked at before the read, as opening a FIFO with no writer waits
     * for ever: the look would hold {@link #looking}, and every request would be a 503 until a restart.
     */
    static String notRegular(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class).isRegularFile() ? null
                    : ApiKeys.NOT_REGULAR + ": a keys file is a plain file";
        } catch (IOException e) {
            return reason(e);
        }
    }

    /**
     * Why the file isn't safe to take keys from, on POSIX, with what fixes it; null when it is, or off POSIX. Not safe
     * when its group or others may write it or the directory it is in (and, for a link, each link's directory, where
     * whoever may write it could point it elsewhere), with the chmod that fixes it; when a directory or link on its
     * path isn't root's or {@code uid}'s, or a directory on it may be written by group or others and isn't sticky
     * ({@link ApiKeys#walk}): whoever could would rename the directory away and put one of theirs, holding their own
     * keys file, in its place; and when the file itself isn't root's or {@code uid}'s, as its owner may make it say
     * anything. A file root owns, group {@code fornax}, 0640, for a server running as {@code fornax}, passes. Called
     * after the read, so a file or link that can't be followed now is refused with the reason ({@link #reason}), never
     * taken as safe: whoever may write the directory could otherwise put a file of theirs there for the read and take
     * it away before this.
     */
    static String unsafe(Path path, int uid) {
        if (!ApiKeys.posix()) return null;
        try {
            Path real = path.toRealPath();
            String who = ApiKeys.othersMayWrite(Files.getPosixFilePermissions(real));
            if (who != null)
                return "can be written by " + who + ", who could add a key of their own: chmod " + ApiKeys.chmodWho(who)
                        + "-w " + real;
            Set<Path> dirs = new LinkedHashSet<>(List.of(real.getParent()));
            Path link = path.toAbsolutePath();
            dirs.add(link.getParent().toRealPath());
            // each link of a chain: whoever may write the directory of a middle one could repoint it as well as the first's.
            // Bounded as the kernel bounds it, against a loop made after toRealPath
            for (int hops = 0; hops < 40 && Files.isSymbolicLink(link); hops++) {
                link = link.resolveSibling(Files.readSymbolicLink(link));
                dirs.add(link.toAbsolutePath().getParent().toRealPath());
            }
            for (Path dir : dirs) {
                who = ApiKeys.othersMayWrite(Files.getPosixFilePermissions(dir));
                if (who != null)
                    return "is in a directory writable by " + who + " (" + dir + "), who could put a file of their own in "
                            + "its place: " + ApiKeys.directoryAdvice(dir, who);
            }
            try { real = ApiKeys.walk(path, uid); }
            catch (IllegalArgumentException e) { return e.getMessage(); }
            Map<String, Object> a = Files.readAttributes(real, "unix:uid,owner", LinkOption.NOFOLLOW_LINKS);
            return owner((Integer) a.get("uid"), ((UserPrincipal) a.get("owner")).getName(), uid);
        } catch (IOException e) {
            return reason(e);
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /** Why a keys file {@code owner} ({@code fileUid}) owns isn't safe for a server running as {@code uid}; null if it is. */
    static String owner(int fileUid, String owner, int uid) {
        if (ApiKeys.trustedOwner(fileUid, uid)) return null;
        return "belongs to " + owner + ", " + ApiKeys.notTrusted(uid) + " (the server's user): " + owner + " could add a key "
                + "of their own; keep it root's or the server's user's";
    }

    /** "group", "others" or "group and others" when they may read the file, on POSIX; null when not, or elsewhere. */
    static String othersMayRead(Path path) {
        if (!ApiKeys.posix()) return null;
        Set<PosixFilePermission> p;
        try { p = Files.getPosixFilePermissions(path); }
        catch (IOException | UnsupportedOperationException e) { return null; }
        return ApiKeys.who(p.contains(PosixFilePermission.GROUP_READ), p.contains(PosixFilePermission.OTHERS_READ));
    }
}
