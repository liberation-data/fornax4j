package org.liberationdata.fornax.server;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A file whose content the server takes as its operator's word, and the check that no one else could have written it,
 * on POSIX ({@link #unsafe}): the keys file ({@link KeysFile}), whose keys open the server, and the plugins file
 * ({@link PluginsFile}), whose plugins run in it. Whoever could write such a file, a directory on its path or a link
 * on the way to it could make it say what they like, so each is held to the same rule, sshd's StrictModes: root's or
 * the server's user's, and written by no one else. One check, so that the two files never drift apart in what they
 * refuse; each refusal names its own file and what its writer could do ({@link Kind}). The keys file's writer
 * ({@link ApiKeys#add}) walks its path with the same rule ({@link #walk}).
 */
final class OwnedFile {
    private OwnedFile() {}

    /**
     * What a refusal calls the file and what someone else who could write it could do. {@code file}: "the keys file";
     * {@code gain}: what they could do, "add a key" (of their own); {@code home}: a directory to keep it in instead,
     * "~/.config/fornax".
     */
    record Kind(String file, String gain, String home) {}

    /** The keys file ({@link KeysFile}, {@link ApiKeys}). */
    static final Kind KEYS = new Kind("the keys file", "add a key", "~/.config/fornax");

    /** The plugins file ({@link PluginsFile}). */
    static final Kind PLUGINS =
            new Kind("the plugins file", "name a plugin", "the plugins folder in the server's data folder");

    /**
     * The plugins file's {@code dir}, where its jars are. Whoever could write it couldn't run a jar of their own, as
     * each is pinned by its SHA-256, but could put one in place of a pinned jar, which stops the server starting.
     */
    static final Kind JARS = new Kind("the jars", "put a jar in place of one pinned", "the plugins file's folder");

    /**
     * Why the file isn't safe to take {@code kind}'s content from, on POSIX, with what fixes it; null when it is, or off
     * POSIX. Not safe when its group or others may write it or the directory it is in (and, for a link, each link's
     * directory, where whoever may write it could point it elsewhere), with the chmod that fixes it; when a directory or
     * link on its path isn't root's or {@code uid}'s, or a directory on it may be written by group or others and isn't
     * sticky ({@link #walk}): whoever could would rename the directory away and put one of theirs, holding their own
     * file, in its place; and when the file itself isn't root's or {@code uid}'s, as its owner may make it say anything.
     * A file root owns, group {@code fornax}, 0640, for a server running as {@code fornax}, passes. Called after the
     * read, so a file or link that can't be followed now is refused with the reason ({@link #reason}), never taken as
     * safe: whoever may write the directory could otherwise put a file of theirs there for the read and take it away
     * before this.
     *
     * @param uid the user the server runs as ({@link ApiKeys#processUid}); a test's may be another
     */
    static String unsafe(Path path, int uid, Kind kind) {
        if (!ApiKeys.posix()) return null;
        try {
            Path real = path.toRealPath();
            String who = othersMayWrite(Files.getPosixFilePermissions(real));
            if (who != null)
                return "can be written by " + who + ", who could " + kind.gain() + " of their own: chmod " + chmodWho(who)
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
                who = othersMayWrite(Files.getPosixFilePermissions(dir));
                if (who != null)
                    return "is in a directory writable by " + who + " (" + dir + "), who could put a file of their own in "
                            + "its place: " + directoryAdvice(dir, who, kind);
            }
            try { real = walk(path, uid, kind); }
            catch (IllegalArgumentException e) { return e.getMessage(); }
            Map<String, Object> a = Files.readAttributes(real, "unix:uid,owner", LinkOption.NOFOLLOW_LINKS);
            return owner((Integer) a.get("uid"), ((UserPrincipal) a.get("owner")).getName(), uid, kind);
        } catch (IOException e) {
            return reason(e);
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /**
     * Why a folder that files of {@code kind} are taken from isn't safe, on POSIX; null when it is, or off POSIX. The
     * rule of a directory on the path ({@link #walk}), applied to the folder too, as each file in it is looked up
     * there: root's or {@code uid}'s, and not writable by group or others unless sticky; and so is every directory and
     * link on the way to it. A folder that can't be looked at is refused with the reason ({@link #reason}).
     */
    static String unsafeFolder(Path dir, int uid, Kind kind) {
        if (!ApiKeys.posix()) return null;
        try {
            Path real = walk(dir, uid, kind);
            Map<String, Object> d = Files.readAttributes(real, "unix:uid,mode,owner", LinkOption.NOFOLLOW_LINKS);
            return unsafeDirectory(real, (Integer) d.get("uid"), ((UserPrincipal) d.get("owner")).getName(),
                    (Integer) d.get("mode"), uid, kind);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        } catch (IOException e) {
            return reason(e);
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    /**
     * Why a file of {@code kind} {@code owner} ({@code fileUid}) owns isn't safe for a server running as {@code uid};
     * null if it is.
     */
    static String owner(int fileUid, String owner, int uid, Kind kind) {
        if (trustedOwner(fileUid, uid)) return null;
        return "belongs to " + owner + ", " + notTrusted(uid) + " (the server's user): " + owner + " could " + kind.gain()
                + " of their own; keep it root's or the server's user's";
    }

    /**
     * Resolves {@code path} as the kernel would, component by component, and checks every directory a name is looked
     * up in, and every link followed, as sshd's StrictModes does: owned by root or by {@code trusted} (the writer, or the
     * server's user), and not writable by its group or others ({@link #unsafeDirectory}). Whoever else could write a
     * directory on the path could rename what is in it and put their own directory, holding their own file, in its
     * place; whoever owns one could make it writable; whoever owns a link could point it elsewhere. One exception: a
     * sticky directory others may write ({@code /tmp}) is safe to pass through, as the sticky bit keeps them from
     * renaming or removing entries they don't own, and the entry's own owner is checked next. Where the file is, the
     * callers refuse a shared directory, sticky or not. POSIX only, and shared by the server and the keys file's writer.
     *
     * @return the real path
     * @throws IllegalArgumentException when a directory or link isn't safe: why, as a phrase after the file's name
     */
    static Path walk(Path path, int trusted, Kind kind) throws IOException {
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
                        (Integer) d.get("mode"), trusted, kind);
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
     * Why a directory on a file's path ({@link #walk}) isn't safe, from its owner's id and name and its mode bits; null
     * when it is: root's or {@code trusted}'s, and not writable by group or others unless sticky.
     */
    static String unsafeDirectory(Path dir, int uid, String owner, int mode, int trusted, Kind kind) {
        if (!trustedOwner(uid, trusted))
            return "has a directory on its path, " + dir + ", that belongs to " + owner + ", " + notTrusted(trusted) + ": "
                    + owner + " could put a directory or file of their own in its place";
        String who = who((mode & 020) != 0, (mode & 02) != 0);
        if (who == null || (mode & 01000) != 0) return null;
        return "has a directory on its path, " + dir + ", that " + who + " can write: they could put a directory or file of "
                + "their own in its place; chmod " + chmodWho(who) + "-w " + dir + ", or keep " + kind.file() + " elsewhere";
    }

    /** Whether a file or directory owned by {@code uid} is trusted: root's, or the trusted user's when known. */
    static boolean trustedOwner(int uid, int trusted) { return uid == 0 || (trusted >= 0 && uid == trusted); }

    /** Who else is trusted, for a refusal: "not root or jo". */
    static String notTrusted(int trusted) {
        return trusted < 0 ? "not root (this process's user can't be found here, so root alone is trusted)"
                : "not root or " + System.getProperty("user.name");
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
    static String directoryAdvice(Path dir, String who, Kind kind) {
        String move = "keep " + kind.file() + " in a directory only its owner can write, such as " + kind.home() + " (0700)";
        return sticky(dir) ? move : move + ", or chmod " + chmodWho(who) + "-w " + dir;
    }

    /** Whether the directory has the sticky bit: shared, as {@code /tmp} is. False where the platform doesn't say. */
    private static boolean sticky(Path dir) {
        try { return (((Integer) Files.getAttribute(dir, "unix:mode", LinkOption.NOFOLLOW_LINKS)) & 01000) != 0; }
        catch (IOException | RuntimeException e) { return false; }
    }

    /** Why a look at a file failed, in words, without the exception's class. */
    static String reason(IOException e) {
        if (e instanceof NoSuchFileException) return "doesn't exist";
        if (e instanceof AccessDeniedException) return "can't be read (permission denied)";
        return "can't be read (" + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()) + ")";
    }
}
