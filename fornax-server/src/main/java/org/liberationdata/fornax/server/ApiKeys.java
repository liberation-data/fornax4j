package org.liberationdata.fornax.server;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * A file of named API keys for {@link FornaxServer.Builder#keysFile}, which {@code fornax server keys} writes: one
 * line per key,
 *
 * <pre>
 * # who may call this server
 * laptop sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08 created=2026-12-06
 * </pre>
 *
 * a name, the SHA-256 of the key, and the day it was made; blank lines and {@code #} comments are kept as they are.
 * The file holds only hashes, so reading it gives no key away and grants no access, and a key is shown once, when it
 * is made ({@link #add}). It does let its reader impersonate the server to clients that check its attestation, as a
 * key's hash is what the server proves it holds (the {@code X-Desk-Attestation} header): keep the file private. A
 * name is a label for the logs and for revoking, not a permission: every key may do everything.
 *
 * <p>The hash is tagged ({@code sha256:}) so that another can be told apart later; a tag this version doesn't know
 * makes the file malformed rather than a line that is skipped, since a skipped line would be a key silently not
 * working, or, worse, read some other way. A fast hash is right here, where a password would need a slow one: a key
 * is 256 random bits, so there is no dictionary to try and nothing a slow hash would protect; and the server hashes
 * the presented token on every request, which a slow hash would make a cost an unauthenticated caller could impose.
 *
 * <p>{@link #add} and {@link #revoke} rewrite the file through a temporary file in its directory and a rename, so the
 * server, which re-reads it while it runs, sees the old file or the new one, never half of one; and they hold a lock
 * ({@code FILE.lock}, next to it) while they read and write, so two at once can't lose each other's line. A file they
 * create is readable by its owner alone (0600, and a directory {@code add} makes for it 0700) on POSIX systems; one they
 * rewrite keeps its permissions, and its group where the writer may set it.
 *
 * <p>They are often run as root ({@code sudo}), so they trust nothing in the file's directory that someone else could
 * have put there ({@link #checked}): on POSIX they work only in a directory the writer owns and no one else may write,
 * reached through directories and links that are root's or the writer's and that no one else may write, sticky ones
 * such as {@code /tmp} aside ({@link #walk}, as sshd's StrictModes); they refuse a keys file that is a symbolic link,
 * isn't a regular file, or that someone else owns; and they work in the directory checked by its file descriptor, so a
 * rename on its path afterwards can't send the write elsewhere ({@link Target}). A file over {@link #MAX_BYTES} isn't
 * a keys file, and is refused without being read whole.
 */
public final class ApiKeys {
    private ApiKeys() {}

    /** What every key starts with, so that one is recognisable in a config file or a leak scanner. */
    public static final String PREFIX = "fxk_";

    /** The name {@link FornaxServer.Builder#apiKey}'s key goes by: refused in a file, where it would be ambiguous. */
    public static final String DEFAULT_NAME = "default";

    /**
     * The most a keys file may hold, 1 MiB: some ten thousand keys. More is a file that isn't a keys file (a log, a
     * device, a FIFO someone keeps writing), and reading it whole would let it stall the server or fill its memory.
     */
    static final int MAX_BYTES = 1 << 20;

    /**
     * A key's name: what is logged, so nothing a terminal or a log reader would act on (no spaces, no control
     * characters), and not starting with {@link #PREFIX}, which would put the key prefix in every log line it names.
     */
    private static final Pattern NAME = Pattern.compile("(?!" + PREFIX + ")[a-z0-9][a-z0-9._-]{0,63}");
    private static final String NAME_RULE = "1 to 64 of a-z 0-9 . _ - , starting with a letter or digit, and not with " + PREFIX;
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");
    private static final String TAG = "sha256";
    private static final SecureRandom RANDOM = new SecureRandom();
    /** A FileChannel lock is the process's, and a second channel's lock in the same JVM throws: one writer per JVM first. */
    private static final ReentrantLock WRITING = new ReentrantLock();

    /** A key in the file: its name and the day it was made, never its hash. */
    public record Entry(String name, LocalDate created) {
        public Entry {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(created, "created");
        }
    }

    /** A line of a file: its text as it was, and the key on it (null for a blank line or a comment). */
    record Line(String text, String name, byte[] digest, LocalDate created) {
        /** The name and date only: a record's own would print the text and the digest, a key's hash, into a log. */
        @Override public String toString() {
            return name == null ? "Line[no key]" : "Line[" + name + ", created " + created + "]";
        }
    }

    /**
     * Whether a key may be called this: 1 to 64 of {@code a-z 0-9 . _ -}, starting with a letter or digit but not with
     * {@value #PREFIX}, and not {@value #DEFAULT_NAME}.
     */
    public static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches() && !name.equals(DEFAULT_NAME);
    }

    /**
     * Makes a key named {@code name} and adds its line to the file, creating the file, and its directories, if missing.
     *
     * @return the key, which isn't kept anywhere: the caller shows it once
     * @throws IllegalArgumentException for a name that isn't {@link #validName valid}, one the file already has, a
     *                                  file that is malformed (its reason), or one this user may not write
     *                                  ({@link #checked}: a link, not a regular file, someone else's, or on an unsafe
     *                                  path)
     * @throws IOException              when the file can't be read or written
     */
    public static String add(Path file, String name) throws IOException {
        checkName(name);
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) makeDirectories(file, parent);
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String key = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String line = name + " " + TAG + ":" + HexFormat.of().formatHex(digest(key)) + " created=" + LocalDate.now();
        try (Target target = checked(file)) {
            afterCheck.run();
            target.locked(() -> {
                String old = target.exists() ? decode(target.read()) : "";
                for (Line l : lines(old))
                    if (name.equals(l.name()))
                        throw new IllegalArgumentException("there is already a key of that name in " + file);
                target.write(old + (old.isEmpty() || old.endsWith("\n") ? "" : "\n") + line + "\n");
            });
        }
        return key;
    }

    /**
     * Removes the key named {@code name}, leaving every other line as it was. A server reading the file refuses the key
     * from its next look at the file, within a second, though a request already under way runs to its end.
     *
     * @throws IllegalArgumentException when the file has no key of that name, is malformed, or is one this user may
     *                                  not write ({@link #checked})
     * @throws IOException              when the file can't be read or written (a missing one: {@link NoSuchFileException})
     */
    public static void revoke(Path file, String name) throws IOException {
        Objects.requireNonNull(name, "name");
        try (Target target = checked(file)) {
            afterCheck.run();
            target.locked(() -> {
                List<Line> lines = lines(decode(target.read()));
                StringBuilder kept = new StringBuilder();
                boolean found = false;
                for (Line l : lines) {
                    if (name.equals(l.name())) found = true;
                    else kept.append(l.text()).append('\n');
                }
                if (!found) throw new IllegalArgumentException("there is no key of that name in " + file);
                target.write(kept.toString());
            });
        }
    }

    /**
     * The keys in the file, in its order: names and dates, never hashes. Only a regular file is read: opening a FIFO
     * would wait for a writer for ever.
     *
     * @throws IllegalArgumentException when the file is malformed (its reason, or over {@link #MAX_BYTES}) or isn't a
     *                                  regular file
     * @throws IOException              when it can't be read (a missing one: {@link NoSuchFileException})
     */
    public static List<Entry> list(Path file) throws IOException {
        if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) throw notRegular(file);
        List<Entry> out = new ArrayList<>();
        for (Line l : parse(read(file))) if (l.name() != null) out.add(new Entry(l.name(), l.created()));
        return out;
    }

    private static IllegalArgumentException notRegular(Path file) {
        return new IllegalArgumentException("the keys file " + file + " " + NOT_REGULAR + ": pass the keys file itself");
    }

    /**
     * Why a keys file that isn't a regular file is refused, by the server too: a FIFO with no writer would hold the open
     * for ever, and a device or directory isn't a keys file.
     */
    static final String NOT_REGULAR = "isn't a regular file (a directory, a FIFO or a device, say)";

    /**
     * The file's bytes, at most {@link #MAX_BYTES} of them, so that a huge or endless file ({@code /dev/zero}) is
     * refused after that much rather than read whole; {@code options} may add {@link LinkOption#NOFOLLOW_LINKS}.
     *
     * @throws IllegalArgumentException when it holds more: not a keys file
     */
    static byte[] read(Path file, OpenOption... options) throws IOException {
        try (InputStream in = Files.newInputStream(file, options)) { return bounded(in); }
    }

    private static byte[] bounded(InputStream in) throws IOException {
        byte[] content = in.readNBytes(MAX_BYTES + 1);
        if (content.length > MAX_BYTES) throw new IllegalArgumentException("it is over 1 MiB, too big to be a keys file");
        return content;
    }

    // ---- the format ----

    /**
     * A file's lines, each checked: the reason for the first that is wrong, by its number, as an
     * {@link IllegalArgumentException}. A reason never quotes the line, which may be a key pasted where its hash belongs.
     */
    static List<Line> parse(byte[] content) { return lines(decode(content)); }

    private static List<Line> lines(String text) {
        List<Line> out = new ArrayList<>();
        Map<String, Integer> names = new HashMap<>();
        Map<String, Integer> hashes = new HashMap<>();   // one key under two names: revoking one would leave it working
        int number = 0;
        for (String raw : text.lines().toList()) {
            number++;
            String s = raw.strip();
            if (s.isEmpty() || s.startsWith("#")) { out.add(new Line(raw, null, null, null)); continue; }
            String[] f = s.split("[ \\t]+");
            if (f.length != 3)
                throw malformed(number, "expected NAME sha256:HASH created=DATE");
            if (!NAME.matcher(f[0]).matches())
                throw malformed(number, "a name is " + NAME_RULE);
            if (f[0].equals(DEFAULT_NAME))
                throw malformed(number, "the name " + DEFAULT_NAME + " is reserved for --api-key's key");
            Integer first = names.putIfAbsent(f[0], number);
            if (first != null) throw malformed(number, "a duplicate name: line " + first + " has it too");
            int colon = f[1].indexOf(':');
            if (colon < 0) throw malformed(number, "expected a tagged hash, sha256:HASH");
            if (!f[1].substring(0, colon).equals(TAG)) throw malformed(number, "an unknown hash tag (only sha256: is known)");
            String hex = f[1].substring(colon + 1);
            if (!HEX.matcher(hex).matches()) throw malformed(number, "a sha256: hash is 64 lowercase hex digits");
            Integer same = hashes.putIfAbsent(hex, number);
            if (same != null) throw malformed(number, "the same key as line " + same + ": revoking one name would leave it working");
            if (!f[2].startsWith("created=")) throw malformed(number, "expected created=DATE");
            LocalDate created;
            try { created = LocalDate.parse(f[2].substring("created=".length())); }
            catch (DateTimeParseException e) { throw malformed(number, "created= is a date, as 2026-12-06"); }
            out.add(new Line(raw, f[0], HexFormat.of().parseHex(hex), created));
        }
        return out;
    }

    private static IllegalArgumentException malformed(int line, String why) {
        return new IllegalArgumentException("line " + line + ": " + why);
    }

    /** UTF-8, strictly: a file that isn't is refused rather than read with replacement characters in its names. */
    private static String decode(byte[] content) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("it isn't UTF-8 text");
        }
    }

    private static void checkName(String name) {
        if (DEFAULT_NAME.equals(name))
            throw new IllegalArgumentException("the name " + DEFAULT_NAME + " is reserved for --api-key's key; choose another");
        if (!validName(name))
            throw new IllegalArgumentException("a key's name is " + NAME_RULE);
    }

    /** SHA-256 of the token's UTF-8 bytes: what the file holds, and what the server compares. */
    static byte[] digest(String token) { return digest(token.getBytes(StandardCharsets.UTF_8)); }

    /** SHA-256 of bytes, for the server's look at whether the file changed. */
    static byte[] digest(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JDK has SHA-256", e);
        }
    }

    // ---- where it may be written ----

    /** Test seams: run after {@link #checked} and before the lock, and before each directory {@code add} makes. */
    static volatile Runnable afterCheck = () -> {};
    static volatile Consumer<Path> beforeMaking = p -> {};
    /** A test seam: false works by path, as a platform without a {@link SecureDirectoryStream} does. */
    static volatile boolean secureStreams = true;

    /**
     * The keys file to write, its directory checked and held open, once it is known to be safe to: on POSIX, every
     * directory on the way to it root's or the writer's and shared with no one ({@link #walk}), the directory itself
     * the writer's and written by no one else ({@link #safeDirectory}), and the file owned by the writer
     * ({@link #sameOwner}); everywhere, the file not a symbolic link, and a regular file if it exists.
     *
     * <p>The writer is often root, and whoever else could write the directory, or one above it, could otherwise point
     * root's rewrite, its lock file or a later check at any file on the machine: through a link, or by renaming a
     * directory away and putting one of theirs in its place. A path only root and the writer can change has no one
     * else's links or renames in it. The keys file itself may not be a link even there: a rewrite would replace the link
     * with a file, or, followed, write wherever it points, and saying "use the file itself" is simpler and safer than
     * deciding which links are harmless. Links on the directory's own path are followed ({@code ~/.config} may be a link
     * into a dotfiles repository) if they, and the directories they are in, are root's or the writer's, and everything
     * after works in the real directory, held open ({@link Target}), so a rename on the path later changes nothing.
     *
     * @throws IllegalArgumentException when it isn't safe: why, and what to do instead
     */
    static Target checked(Path file) throws IOException {
        Path abs = file.toAbsolutePath();
        if (abs.getParent() == null) throw new IllegalArgumentException("the keys file " + file + " is a directory");
        Path dir = posix() ? walked(abs.getParent(), file) : abs.getParent().toRealPath();
        UserPrincipal writer = safeDirectory(dir);
        Target target = Target.open(file, dir, abs.getFileName().toString());
        try {
            BasicFileAttributes a = target.attributes(target.name);
            if (a != null && a.isSymbolicLink())
                throw new IllegalArgumentException("the keys file " + file + " is a symbolic link: pass the file it points "
                        + "to, as links to a keys file are refused (a link could send this rewrite to any file)");
            if (a != null && !a.isRegularFile()) throw notRegular(file);
            if (writer != null && a instanceof PosixFileAttributes p) sameOwner(writer, p.owner(), "the keys file");
            return target;
        } catch (IOException | RuntimeException e) {
            target.close();
            throw e;
        }
    }

    /** {@link #walk} for this process's user, its reason given as the keys file's. */
    private static Path walked(Path path, Path file) throws IOException {
        try {
            return walk(path, processUid());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the keys file " + file + " " + e.getMessage());
        }
    }

    /**
     * Makes the keys file's missing directories, each 0700: {@code ~/.config/fornax} is often missing for a first key.
     * Only in a directory that is the writer's and that neither its group nor others may write, reached by a safe path
     * ({@link #walk}): whoever else could write it could put a link where a directory is to be made, and root would
     * make the file wherever that points. Its group is refused too, rather than reasoning about which groups are a
     * user's own. Each level is made with {@code mkdir}, which never follows a link at the name it makes: one put there
     * is refused, not followed. What is made is checked again with the rest of the path ({@link #checked}).
     */
    private static void makeDirectories(Path file, Path parent) throws IOException {
        Deque<String> missing = new ArrayDeque<>();
        Path p = parent;
        while (p.getParent() != null && !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            missing.push(p.getFileName().toString());
            p = p.getParent();
        }
        if (missing.contains(".") || missing.contains(".."))   // mkdir would make the level before it, then fail
            throw new IllegalArgumentException("the keys file " + file + "'s directory is missing, and its path has . or .. "
                    + "in it: make the directory first, or pass a path without them");
        Path base = p;
        if (posix()) {
            base = walked(p, file);
            Set<PosixFilePermission> mode = Files.readAttributes(base, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .permissions();
            if (mode.contains(PosixFilePermission.OTHERS_WRITE)) throw writableDirectory(base, othersMayWrite(mode));
            if (mode.contains(PosixFilePermission.GROUP_WRITE))
                throw new IllegalArgumentException("the directory " + base + ", where the keys file's directory would be "
                        + "made, can be written by group, who could put a link where it is to be made: chmod g-w " + base
                        + " (a umask of 002 leaves ~/.config so), then run this again");
            ownedByWriter(base);
        }
        Path made = base;
        for (String name : missing) {
            made = made.resolve(name);
            beforeMaking.accept(made);
            try {
                Files.createDirectory(made, ownerOnly(true));
            } catch (FileAlreadyExistsException e) {
                throw new IllegalArgumentException("the keys file's directory " + made + " appeared while it was being made "
                        + "(a link or a file put there?): look at what is there before running this again");
            }
        }
    }

    /**
     * This process's user, as the kernel has it ({@code getuid}), or -1 where it can't be found: the user the server
     * runs as, or that {@code add} and {@code revoke} write as. Asked of the kernel rather than found from
     * {@code user.name}, which a missing password entry (a container's arbitrary user) leaves unknown, or rather than a
     * probe file, which a server may have nowhere to write. Real rather than effective, which a JVM never sets apart.
     * Unknown (a runtime without the {@code jdk.security.auth} module): root alone is trusted, refusing more, never less.
     */
    static int processUid() {
        try { return (int) new com.sun.security.auth.module.UnixSystem().getUid(); }
        catch (LinkageError | RuntimeException e) { return -1; }
    }

    /**
     * Resolves {@code path} as the kernel would, component by component, and checks every directory a name is looked
     * up in, and every link followed, as sshd's StrictModes does: owned by root or by {@code trusted} (the writer, or the
     * server's user), and not writable by its group or others ({@link #unsafeDirectory}). Whoever else could write a
     * directory on the path could rename what is in it and put their own directory, holding their own keys file, in
     * its place; whoever owns one could make it writable; whoever owns a link could point it elsewhere. One exception: a
     * sticky directory others may write ({@code /tmp}) is safe to pass through, as the sticky bit keeps them from
     * renaming or removing entries they don't own, and the entry's own owner is checked next. Where the keys file is,
     * the callers refuse a shared directory, sticky or not. POSIX only, and shared by the server and the writer.
     *
     * @return the real path
     * @throws IllegalArgumentException when a directory or link isn't safe: why, as a phrase after the file's name
     */
    static Path walk(Path path, int trusted) throws IOException {
        Path abs = path.toAbsolutePath();
        Path at = abs.getRoot();
        Deque<String> names = new ArrayDeque<>();
        for (Path n : abs) names.add(n.toString());
        Set<Path> checked = new HashSet<>();
        int links = 0;
        while (!names.isEmpty()) {
            String n = names.pop();
            if (n.equals(".")) continue;
            if (n.equals("..")) { if (at.getParent() != null) at = at.getParent(); continue; }   // at is real: no link
            if (checked.add(at)) {
                Map<String, Object> d = Files.readAttributes(at, "unix:uid,mode,owner", LinkOption.NOFOLLOW_LINKS);
                String why = unsafeDirectory(at, (Integer) d.get("uid"), ((UserPrincipal) d.get("owner")).getName(),
                        (Integer) d.get("mode"), trusted);
                if (why != null) throw new IllegalArgumentException(why);
            }
            Path next = at.resolve(n);
            Map<String, Object> e = Files.readAttributes(next, "unix:uid,owner,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
            if (!(Boolean) e.get("isSymbolicLink")) { at = next; continue; }
            if (++links > 40) throw new FileSystemException(abs.toString(), null, "too many levels of symbolic links");
            String owner = ((UserPrincipal) e.get("owner")).getName();
            if (!trustedOwner((Integer) e.get("uid"), trusted))
                throw new IllegalArgumentException("has a symbolic link on its path, " + next + ", that belongs to " + owner
                        + ", " + notTrusted(trusted) + ": " + owner + " could point it anywhere");
            Path target = Files.readSymbolicLink(next);
            List<String> t = new ArrayList<>();
            for (Path c : target) t.add(c.toString());
            for (int i = t.size() - 1; i >= 0; i--) names.push(t.get(i));
            if (target.isAbsolute()) at = target.getRoot();
        }
        return at;
    }

    /**
     * Why a directory on a keys file's path ({@link #walk}) isn't safe, from its owner's id and name and its mode bits;
     * null when it is: root's or {@code trusted}'s, and not writable by group or others unless sticky.
     */
    static String unsafeDirectory(Path dir, int uid, String owner, int mode, int trusted) {
        if (!trustedOwner(uid, trusted))
            return "has a directory on its path, " + dir + ", that belongs to " + owner + ", " + notTrusted(trusted) + ": "
                    + owner + " could put a directory or file of their own in its place";
        String who = who((mode & 020) != 0, (mode & 02) != 0);
        if (who == null || (mode & 01000) != 0) return null;
        return "has a directory on its path, " + dir + ", that " + who + " can write: they could put a directory or file of "
                + "their own in its place; chmod " + chmodWho(who) + "-w " + dir + ", or keep the keys file elsewhere";
    }

    /** Whether a file or directory owned by {@code uid} is trusted: root's, or the trusted user's when known. */
    static boolean trustedOwner(int uid, int trusted) { return uid == 0 || (trusted >= 0 && uid == trusted); }

    /** Who else is trusted, for a refusal: "not root or jo". */
    static String notTrusted(int trusted) {
        return trusted < 0 ? "not root (this process's user can't be found here, so root alone is trusted)"
                : "not root or " + System.getProperty("user.name");
    }

    /**
     * Refuses a directory that its group or others may write or that the writer doesn't own ({@link #ownedByWriter}),
     * on POSIX, and gives the writer; null off POSIX, where nothing is checked. The sticky bit ({@code /tmp})
     * changes nothing here, where the file is: a sticky directory others may write is refused as others' (they can
     * still make a {@code keys.lock} link before the first {@code add}), and one only its owner may write needs no
     * sticky bit to be safe. Through the real path, never a link ({@link #checked}).
     */
    static UserPrincipal safeDirectory(Path dir) throws IOException {
        if (!posix()) return null;
        var mode = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).permissions();
        String who = othersMayWrite(mode);
        if (who != null) throw writableDirectory(dir, who);
        return ownedByWriter(dir);
    }

    private static IllegalArgumentException writableDirectory(Path dir, String who) {
        return new IllegalArgumentException("the keys file's directory " + dir + " can be written by " + who
                + ", who could put a link or a file of their own in it: " + directoryAdvice(dir, who));
    }

    /**
     * Refuses a directory the writer doesn't own, on POSIX, and gives the writer, as a file it makes there shows; null
     * off POSIX. This also keeps {@code sudo fornax server keys add} from making a file, or a directory for one, that
     * the service whose directory it is couldn't read: root is refused, and told to run it as the directory's owner.
     */
    static UserPrincipal ownedByWriter(Path dir) throws IOException {
        if (!posix()) return null;
        PosixFileAttributes a = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Path probe;
        try {
            probe = Files.createTempFile(dir, ".fornax-keys.", ".tmp", ownerOnly(false));
        } catch (AccessDeniedException e) {   // not this user's: say whose, unless it is this user's and only read-only
            // named as the directory: the probe's own name is of a file that was never made
            if (a.owner().getName().equals(System.getProperty("user.name"))) throw new AccessDeniedException(dir.toString());
            throw notTheOwner("the keys file's directory " + dir, a.owner());
        }
        UserPrincipal writer;
        try { writer = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS); }
        finally { Files.deleteIfExists(probe); }
        sameOwner(writer, a.owner(), "the keys file's directory " + dir);   // root in a user's directory, say
        return writer;
    }

    /** "group", "others" or "group and others" when they may write; null when neither may. */
    static String othersMayWrite(Set<PosixFilePermission> p) {
        return who(p.contains(PosixFilePermission.GROUP_WRITE), p.contains(PosixFilePermission.OTHERS_WRITE));
    }

    /** "group", "others" or "group and others", as a warning or a refusal names them; null for neither. */
    static String who(boolean group, boolean others) {
        return group && others ? "group and others" : group ? "group" : others ? "others" : null;
    }

    /** chmod's letters for {@link #who}'s words: {@code g}, {@code o} or {@code go}. */
    static String chmodWho(String who) {
        return who.equals("group") ? "g" : who.equals("others") ? "o" : "go";
    }

    /**
     * What to do about a directory others may write: take their write away, unless it is a shared one, sticky as
     * {@code /tmp} is, where that would break everyone else's use of it, and the file belongs elsewhere.
     */
    static String directoryAdvice(Path dir, String who) {
        String move = "keep the keys file in a directory only its owner can write, such as ~/.config/fornax (0700)";
        return sticky(dir) ? move : move + ", or chmod " + chmodWho(who) + "-w " + dir;
    }

    /** Whether the directory has the sticky bit: shared, as {@code /tmp} is. False where the platform doesn't say. */
    private static boolean sticky(Path dir) {
        try { return (((Integer) Files.getAttribute(dir, "unix:mode", LinkOption.NOFOLLOW_LINKS)) & 01000) != 0; }
        catch (IOException | RuntimeException e) { return false; }
    }

    // ---- writing ----

    private interface Edit { void run() throws IOException; }

    /**
     * The keys file's directory, checked ({@link #checked}) and held open: every step after the check (the lock, the
     * read, the temporary file, its group and permissions, the rename and the flush) goes through a
     * {@link SecureDirectoryStream} on it, by its file descriptor and the file's name alone ({@code openat},
     * {@code renameat}), never a link followed. So a directory on the path renamed after the check, and another put in
     * its place, changes nothing: the write still lands in the directory checked.
     *
     * <p>Where the platform has no {@link SecureDirectoryStream} (Windows, which has none of these checks, or a POSIX
     * JDK without the {@code *at} calls), it works by path, as before; on POSIX it then looks again, once the lock is
     * held and before the rename, that the path still leads to the directory checked (its file key), and stops if not.
     * A rename between the check and that look could still put the lock file, or the temporary file, in another
     * directory, though never the keys; and only root or the writer could make one, as {@link #walk} saw to.
     */
    static final class Target implements Closeable {
        private final Path file;
        private final Path dir;
        private final Path name;
        private final SecureDirectoryStream<Path> secure;
        private final Object key;

        private Target(Path file, Path dir, Path name, SecureDirectoryStream<Path> secure, Object key) {
            this.file = file;
            this.dir = dir;
            this.name = name;
            this.secure = secure;
            this.key = key;
        }

        static Target open(Path file, Path dir, String name) throws IOException {
            Object key = posix()
                    ? Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey() : null;
            DirectoryStream<Path> stream = Files.newDirectoryStream(dir);
            if (secureStreams && stream instanceof SecureDirectoryStream<Path> s)
                return new Target(file, dir, dir.getFileSystem().getPath(name), s, key);
            stream.close();
            return new Target(file, dir, dir.getFileSystem().getPath(name), null, key);
        }

        /** An entry's attributes, never following a link (POSIX's where there are any); null when there is none. */
        BasicFileAttributes attributes(Path entry) throws IOException {
            try {
                if (secure != null)
                    return secure.getFileAttributeView(entry, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                            .readAttributes();
                Class<? extends BasicFileAttributes> type = posix() ? PosixFileAttributes.class : BasicFileAttributes.class;
                return Files.readAttributes(dir.resolve(entry), type, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                return null;
            }
        }

        boolean exists() throws IOException { return attributes(name) != null; }

        /** Always a {@link FileChannel}, which locking and flushing need: the only kind a Unix JDK's stream opens. */
        private FileChannel channel(Path entry, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
                throws IOException {
            return secure != null ? (FileChannel) secure.newByteChannel(entry, options, attrs)
                    : FileChannel.open(dir.resolve(entry), options, attrs);
        }

        private PosixFileAttributeView view(Path entry) {
            return secure != null
                    ? secure.getFileAttributeView(entry, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    : Files.getFileAttributeView(dir.resolve(entry), PosixFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS);
        }

        /**
         * Runs an edit under {@code FILE.lock}: this JVM's writers one at a time, then the file lock against other
         * processes (another {@code fornax server keys add}), so a read-then-write can't lose another's line. The lock
         * is opened without following a link ({@code O_NOFOLLOW}), dangling or not: a {@code keys.lock} link to
         * {@code /etc/nologin} would otherwise have root create that file. {@link #checked}'s directory already has no
         * one else's links; this is the second line.
         */
        void locked(Edit edit) throws IOException {
            WRITING.lock();
            try (FileChannel ch = channel(dir.getFileSystem().getPath(name + ".lock"), Set.of(StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ownerOnly(false))) {
                ch.lock();   // released as the channel closes
                stillThere();
                edit.run();
            } finally {
                WRITING.unlock();
            }
        }

        /** The file's bytes, bounded ({@link #read(Path, OpenOption...)}); a regular file only, never a link followed. */
        byte[] read() throws IOException {
            BasicFileAttributes a = attributes(name);
            if (a == null) throw new NoSuchFileException(file.toString());
            if (!a.isRegularFile()) throw notRegular(file);
            try (FileChannel ch = channel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                return bounded(Channels.newInputStream(ch));
            }
        }

        /**
         * Replaces the file's content all at once: a temporary file in the same directory, flushed to disk, renamed over
         * it, then the directory flushed too ({@link #syncDirectory}). Atomic where the platform renames atomically
         * (POSIX rename, Windows MoveFileEx); where it doesn't, a plain replace, which a reader may catch between the old
         * file's removal and the new one's arrival (the server then answers 503 for that second, and recovers at its next
         * look).
         */
        void write(String content) throws IOException {
            PosixFileAttributes keep = attributes(name) instanceof PosixFileAttributes a ? a : null;
            byte[] random = new byte[8];
            RANDOM.nextBytes(random);
            Path tmp = dir.getFileSystem().getPath("." + name + "." + HexFormat.of().formatHex(random) + ".tmp");
            boolean made = false;
            try {
                try (FileChannel ch = channel(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS), ownerOnly(false))) {
                    made = true;
                    if (keep != null)
                        sameOwner(((PosixFileAttributes) attributes(tmp)).owner(), keep.owner(), "the keys file");
                    ByteBuffer b = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                    while (b.hasRemaining()) ch.write(b);
                    ch.force(true);
                }
                if (keep != null) keepAccess(dir.resolve(tmp), view(tmp), keep);
                rename(tmp);
                made = false;
                if (secure == null) { syncDirectory(dir); return; }
                try (FileChannel d = channel(dir.getFileSystem().getPath("."), Set.of(StandardOpenOption.READ))) {
                    d.force(true);
                }
            } finally {
                if (made && secure == null) Files.deleteIfExists(dir.resolve(tmp));
                else if (made) {
                    try { secure.deleteFile(tmp); }
                    catch (NoSuchFileException e) { /* gone already: nothing to clear up */ }
                }
            }
        }

        private void rename(Path tmp) throws IOException {
            if (secure != null) { secure.move(tmp, secure, name); return; }   // renameat: atomic, replacing the old file
            stillThere();
            Path from = dir.resolve(tmp), to = dir.resolve(name);
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        /** Without a stream, on POSIX: stops if the path no longer leads to the directory checked. */
        private void stillThere() throws IOException {
            if (secure != null || key == null) return;
            Object now;
            try { now = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey(); }
            catch (NoSuchFileException e) { now = null; }
            if (!key.equals(now))
                throw new IOException("the keys file's directory " + dir + " was moved or replaced while this was working in "
                        + "it, so nothing was written: look at what is there before running this again");
        }

        @Override public void close() throws IOException { if (secure != null) secure.close(); }
    }

    /**
     * Flushes the directory, so the rename is on disk before {@code revoke} says the key is gone: without it, a crash
     * soon after could bring back the old file, and the revoked key with it. Skipped, quietly, where a directory can't
     * be opened (Windows); a directory that opens but can't be flushed is an error, as the revocation may not last.
     */
    static void syncDirectory(Path dir) throws IOException {
        FileChannel ch;
        try { ch = FileChannel.open(dir, StandardOpenOption.READ); }
        catch (IOException | UnsupportedOperationException e) { return; }
        try (ch) { ch.force(true); }
    }

    /**
     * Refuses to write a keys file, or in a directory ({@code what}), that someone else owns. A rewrite is a new file,
     * owned by whoever writes it; run as another user (root, say, through {@code sudo}), it would take the file from a
     * server reading it as its owner, and every request would be a 503. Giving it back with chown would mean root
     * changing ownership in a directory others may write, where a swapped link turns that into a chown of any file on
     * the machine. So the owner runs it. Refused before the lock is taken: a refused writer must leave nothing behind,
     * and a {@code FILE.lock} it made would be its own, 0600, which the owner, running the command this names, could
     * then not open. An IAE, as a bad name is: the caller's to fix, said in words.
     */
    static void sameOwner(UserPrincipal writer, UserPrincipal owner, String what) {
        if (!writer.equals(owner)) throw notTheOwner(what, owner);
    }

    private static IllegalArgumentException notTheOwner(String what, UserPrincipal owner) {
        return new IllegalArgumentException(what + " belongs to " + owner.getName() + ": run this as that user (sudo -u "
                + owner.getName() + " fornax server keys ...), so that the file stays theirs and the server can read it");
    }

    /**
     * {@link #keepAccess(Path, PosixFileAttributeView, PosixFileAttributes)} for a file by its path: through its directory
     * where there is a {@link SecureDirectoryStream} and {@link #secureStreams} allows one, by path otherwise.
     */
    static void keepAccess(Path tmp, PosixFileAttributes old) throws IOException {
        try (DirectoryStream<Path> dir = Files.newDirectoryStream(tmp.toAbsolutePath().getParent())) {
            keepAccess(tmp, secureStreams && dir instanceof SecureDirectoryStream<Path> secure
                    ? secure.getFileAttributeView(tmp.getFileName(), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    : Files.getFileAttributeView(tmp, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS), old);
        }
    }

    /**
     * Gives a rewrite the old file's group and permissions: a server that reads the file through its group (a
     * {@code 0640} shared with a service) must still read it after a rewrite. The group is kept where this user may set
     * it (one they are in); where not, the rename goes ahead, as revoking must not wait on it, but without the group's
     * permissions, which would otherwise go to the writer's group, one the old file never let in. The owner is the
     * writer's, who is the old owner ({@link #sameOwner}).
     *
     * <p>Through the directory ({@link SecureDirectoryStream}, where the platform has one) and never following a link:
     * whoever may write the directory could swap the temporary file for a link to another file, and a path's chgrp and
     * chmod would follow it. A link is then refused, and the write with it. It is refused here, from the view's own
     * attributes (read without following it), rather than left to chgrp and chmod to fail on: they don't everywhere.
     * macOS changes a link's own mode, so a chmod through the directory succeeds there, and a view by path, where there
     * is no {@link SecureDirectoryStream}, follows the link even when told not to. A swap after that look could still
     * get past it, but only root or the writer could make one, as {@link #walk} and {@link #safeDirectory} saw to.
     * {@code tmp} is the file's path, for the message.
     */
    static void keepAccess(Path tmp, PosixFileAttributeView view, PosixFileAttributes old) throws IOException {
        PosixFileAttributes now = view.readAttributes();
        if (now.isSymbolicLink())
            throw new IOException("the temporary file " + tmp + " was replaced by a symbolic link while this was working "
                    + "in its directory, so nothing was written: look at what is there before running this again");
        boolean group = now.group().equals(old.group());
        try { if (!group) { view.setGroup(old.group()); group = true; } }
        catch (IOException e) { /* not permitted: the writer's own, which gets no access */ }
        Set<PosixFilePermission> mode = EnumSet.noneOf(PosixFilePermission.class);
        mode.addAll(old.permissions());
        if (!group) mode.removeAll(EnumSet.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
                PosixFilePermission.GROUP_EXECUTE));
        view.setPermissions(mode);   // last: until now the file is 0600
    }

    static boolean posix() { return FileSystems.getDefault().supportedFileAttributeViews().contains("posix"); }

    /** 0600 (0700 for a directory) as it is created, on POSIX: never a moment when others could open it. None elsewhere. */
    private static FileAttribute<?>[] ownerOnly(boolean directory) {
        if (!posix()) return new FileAttribute<?>[0];
        String mode = directory ? "rwx------" : "rw-------";
        return new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))};
    }
}
