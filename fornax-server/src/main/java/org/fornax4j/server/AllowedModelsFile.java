package org.fornax4j.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The server's allowed-models file ({@link FornaxServer.Builder#allowedModels}, {@code fornax server --allowed-models
 * FILE}): the models it runs for its callers, one to a line, each a model's id as {@code GET /v1/models} lists it (a
 * catalogue alias's catalogue id, a reference or a path as given), or the SHA-256 of a model's file, as
 * {@code sha256sum} prints it; {@code #} starts a comment line. With it, an action on a model on neither list is
 * refused (403), whatever else the server's access rules say ({@link Access}).
 *
 * <p>It says what runs, so it is held to the keys file's rule ({@link OwnedFile#unsafe}): on POSIX, one that someone
 * other than root or the server's user could write, or that is on a path they could change, is refused, as they could
 * allow a model of their own. It is read once, as the server is built: one that can't be read, isn't safe, or is
 * malformed stops the server from starting, and a change to it is seen by the next server started.
 */
final class AllowedModelsFile {
    private final Path path;
    private final KeysFile.Reader reader;
    private final int uid;
    /** The models allowed. */
    private final Set<String> allowed;

    /**
     * Reads the file, and logs how many models it allows.
     *
     * @param reader how it is read: {@link ApiKeys#read}, bounded; a test's may throw
     * @param uid    the user the server runs as ({@link ApiKeys#processUid}); a test's may be another
     * @throws IllegalArgumentException naming the file, when it can't be read, isn't a regular file, is malformed or
     *                                  isn't safe
     */
    AllowedModelsFile(Path path, Consumer<String> log, KeysFile.Reader reader, int uid) {
        this.path = path;
        this.reader = reader;
        this.uid = uid;
        Look first = look();
        if (first.allowed == null) throw new IllegalArgumentException(name() + " " + first.why);
        allowed = first.allowed;
        log.accept(summary(allowed));
    }

    AllowedModelsFile(Path path, Consumer<String> log) {
        this(path, log, p -> ApiKeys.read(p), ApiKeys.processUid());
    }

    private String name() { return "the allowed-models file " + path; }

    /** The models allowed: those the file held at start. */
    Set<String> allowed() { return allowed; }

    /** What a look found: the models, or why there are none. */
    private record Look(Set<String> allowed, String why) {}

    /** Anything that goes wrong is a reason, as {@link KeysFile}'s look's is: a failed look never leaves a list. */
    private Look look() {
        try {
            String irregular = KeysFile.notRegular(path);
            if (irregular != null)
                return new Look(null, irregular.replace("a keys file", "an allowed-models file"));
            byte[] bytes;
            try { bytes = reader.read(path); }
            catch (IOException e) { return new Look(null, OwnedFile.reason(e)); }
            catch (IllegalArgumentException e) { return new Look(null, "is malformed: it is over 1 MiB"); }
            String unsafe = OwnedFile.unsafe(path, uid, OwnedFile.ALLOWED_MODELS);
            if (unsafe != null) return new Look(null, unsafe);
            String content = new String(bytes, StandardCharsets.UTF_8);
            try { return new Look(parse(content), null); }
            catch (IllegalArgumentException e) { return new Look(null, "is malformed: " + e.getMessage()); }
        } catch (RuntimeException | Error e) {
            return new Look(null, "can't be read (" + e.getClass().getSimpleName()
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
