package org.fornax4j.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The server's allowed-models file ({@link FornaxServer.Builder#allowedModels}, {@code fornax server --allowed-models
 * FILE}): the models it runs for its callers, one to a line, each a model's id as {@code GET /v1/models} lists it (a
 * catalogue alias's catalogue id, a reference or a path as given), or the SHA-256 of a model's file, as
 * {@code sha256sum} prints it; {@code #} starts a comment line. With it, an action on a model on neither list is
 * refused (403), whatever else the server's access rules say ({@link Access}).
 *
 * <p>It says what runs, so it is held to the keys file's rule ({@link OwnedFile#unsafe}): on POSIX, one that someone
 * other than root or the server's user could write, or that is on a path they could change, is refused, as they could
 * allow a model of their own. At start, a file that can't be read, isn't safe, or is malformed stops the server from
 * starting; while it runs, it is looked at again at most once a second, as the keys file is ({@link KeysFile}), and one
 * that turns unreadable, unsafe or malformed, or a look that fails in any other way, refuses every action (503) until
 * it is good again, the reason logged once per change. As the keys file's, one request does the look while the others
 * go on with the list there is, until a look has gone {@link KeysFile#STALE_NANOS} without finishing (a stalled
 * file system): then every action is refused (503), as a model taken off the list meanwhile would otherwise keep
 * running as long as the file system hangs.
 */
final class AllowedModelsFile {
    private final Path path;
    private final Consumer<String> log;
    private final LongSupplier nanos;
    private final KeysFile.Reader reader;
    private final int uid;
    /** When the look under way began, by {@link #nanos}; null when none is ({@link KeysFile}'s, the same way). */
    private final AtomicReference<Long> looking = new AtomicReference<>();
    /** Whether a stalled look has been logged: once a stall, cleared when a look finishes. */
    private final AtomicBoolean stallLogged = new AtomicBoolean();
    /** When the file was last looked at, by {@link #nanos}. */
    private volatile long lookedAt;
    /** The models allowed, or null while the file isn't good. */
    private volatile Set<String> allowed;
    /** The last look's content, or the reason it failed: under {@link #looking}. */
    private String seen;

    /**
     * Reads the file, and logs how many models it allows.
     *
     * @param reader how it is read: {@link ApiKeys#read}, bounded; a test's may block or throw
     * @param uid    the user the server runs as ({@link ApiKeys#processUid}); a test's may be another
     * @throws IllegalArgumentException naming the file, when it can't be read, isn't a regular file, is malformed or
     *                                  isn't safe
     */
    AllowedModelsFile(Path path, Consumer<String> log, LongSupplier nanos, KeysFile.Reader reader, int uid) {
        this.path = path;
        this.log = log;
        this.nanos = nanos;
        this.reader = reader;
        this.uid = uid;
        Look first = look();
        if (first.allowed == null) throw new IllegalArgumentException(name() + " " + first.why);
        allowed = first.allowed;
        seen = first.content;
        lookedAt = nanos.getAsLong();
        log.accept(summary(allowed));
    }

    AllowedModelsFile(Path path, Consumer<String> log, LongSupplier nanos) {
        this(path, log, nanos, p -> ApiKeys.read(p), ApiKeys.processUid());
    }

    private String name() { return "the allowed-models file " + path; }

    /**
     * The models allowed now, the file looked at again if a second has passed ({@link KeysFile#current}'s way); null
     * while the file isn't good, and while another request's look has been under way for {@link KeysFile#STALE_NANOS}.
     */
    Set<String> current() {
        long now = nanos.getAsLong();
        if (now - lookedAt >= KeysFile.INTERVAL_NANOS) {
            Long started = looking.get();
            if (started == null && looking.compareAndSet(null, now)) {
                try {
                    if (nanos.getAsLong() - lookedAt >= KeysFile.INTERVAL_NANOS) {
                        try { lookAgain(); }
                        finally { lookedAt = nanos.getAsLong(); stallLogged.set(false); }
                    }
                } finally {
                    looking.set(null);
                }
            } else if ((started = looking.get()) != null && now - started >= KeysFile.STALE_NANOS) {
                if (stallLogged.compareAndSet(false, true))
                    log.accept(name() + " has been read for over " + KeysFile.STALE_NANOS / KeysFile.INTERVAL_NANOS
                            + " s without an answer (a stalled file system?); every request for a model is refused "
                            + "(503) until it answers");
                return null;
            }
        }
        return allowed;
    }

    /** Under {@link #looking}: the list the file holds now, or none, the change logged. */
    private void lookAgain() {
        Look l = look();
        String now = l.allowed != null ? l.content : l.why;
        if (!now.equals(seen)) {
            log.accept(l.allowed != null ? summary(l.allowed)
                    : name() + " " + l.why + "; every request for a model is refused (503) until it is fixed");
            seen = now;
        }
        allowed = l.allowed;
    }

    /** What a look found: the models and the content they came from, or why there are none. */
    private record Look(Set<String> allowed, String content, String why) {}

    /** Anything that goes wrong is a reason, as {@link KeysFile}'s look's is: a failed look never leaves a list. */
    private Look look() {
        try {
            String irregular = KeysFile.notRegular(path);
            if (irregular != null)
                return new Look(null, null, irregular.replace("a keys file", "an allowed-models file"));
            byte[] bytes;
            try { bytes = reader.read(path); }
            catch (IOException e) { return new Look(null, null, OwnedFile.reason(e)); }
            catch (IllegalArgumentException e) { return new Look(null, null, "is malformed: it is over 1 MiB"); }
            String unsafe = OwnedFile.unsafe(path, uid, OwnedFile.ALLOWED_MODELS);
            if (unsafe != null) return new Look(null, null, unsafe);
            String content = new String(bytes, StandardCharsets.UTF_8);
            try { return new Look(parse(content), content, null); }
            catch (IllegalArgumentException e) { return new Look(null, null, "is malformed: " + e.getMessage()); }
        } catch (RuntimeException | Error e) {
            return new Look(null, null, "can't be read (" + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "") + ")");
        }
    }

    /**
     * The models a file's content allows: each line stripped, blank lines and those starting {@code #} skipped; a line
     * of 64 hex digits is a SHA-256, kept in lower case; any other is a model's id, as it is.
     *
     * @throws IllegalArgumentException for a line with a control character in it, naming its number
     */
    static Set<String> parse(String content) {
        Set<String> out = new LinkedHashSet<>();
        String[] lines = content.split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("line " + (i + 1) + " has a control character in it");
            out.add(sha256(line) ? line.toLowerCase(Locale.ROOT) : line);
        }
        return Set.copyOf(out);
    }

    /** Whether {@code s} is a SHA-256 as {@code sha256sum} prints it: 64 hex digits. */
    static boolean sha256(String s) {
        return s.length() == 64 && s.chars().allMatch(c -> Character.digit(c, 16) >= 0 && c < 0x80);
    }

    private static String summary(Set<String> allowed) {
        return "allowed models: " + allowed.size() + (allowed.isEmpty() ? " (none: every request for a model is refused)" : "");
    }
}
