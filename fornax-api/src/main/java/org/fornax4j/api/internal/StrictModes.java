package org.fornax4j.api.internal;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * sshd's StrictModes, for a file whose content Fornax takes as its own user's word: every directory a name on its path
 * is looked up in, and every link followed, is root's or that user's and written by no one else ({@link #walk}).
 * Whoever else could write one could rename what is in it and put their own directory, holding their own file, in its
 * place. Shared by the server's keys and plugins files and by the discovery file's reader, so they never drift apart
 * in what they refuse. POSIX only: callers skip it where the {@code unix} attributes aren't there.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class StrictModes {
    private StrictModes() {}

    /**
     * Resolves {@code path} as the kernel would, component by component, and checks every directory a name is looked
     * up in, and every link followed, as sshd's StrictModes does: owned by root or by {@code trusted} (the writer, or the
     * server's user), and not writable by its group or others ({@link #unsafeDirectory}). Whoever else could write a
     * directory on the path could rename what is in it and put their own directory, holding their own file, in its
     * place; whoever owns one could make it writable; whoever owns a link could point it elsewhere. One exception: a
     * sticky directory others may write ({@code /tmp}) is safe to pass through, as the sticky bit keeps them from
     * renaming or removing entries they don't own, and the entry's own owner is checked next. Where the file is, the
     * callers refuse a shared directory, sticky or not.
     *
     * @param file what a refusal calls the file, as "keep {@code file} elsewhere"
     * @return the real path
     * @throws IllegalArgumentException when a directory or link isn't safe: why, as a phrase after the file's name
     */
    public static Path walk(Path path, int trusted, String file) throws IOException {
        return walk(path, trusted, file, null);
    }

    /**
     * {@link #walk(Path, int, String)}, except that a directory of root's or {@code trusted}'s that its group or others
     * may write is added to {@code writable}, when that isn't null, and passed rather than refused: the folders a
     * {@code chmod} would make safe, every one on the way, links' own folders too.
     */
    public static Path walk(Path path, int trusted, String file, List<Path> writable) throws IOException {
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
                        (Integer) d.get("mode"), trusted, file);
                if (why != null) {
                    if (writable == null || !trustedOwner((Integer) d.get("uid"), trusted))
                        throw new IllegalArgumentException(why);
                    writable.add(at);
                }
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
     * The real path of {@code dir}, a folder whose files are taken as {@code trusted}'s word, once it is safe: reached
     * by a safe path ({@link #walk}), {@code trusted}'s own, and written by neither its group nor others, sticky or not,
     * as each file in it is looked up there.
     *
     * @param file what a refusal calls a file in it
     * @throws IllegalArgumentException when it isn't safe: why, as a phrase after the folder's name
     */
    public static Path ownFolder(Path dir, int trusted, String file) throws IOException {
        Path real = walk(dir, trusted, file);
        Map<String, Object> d = Files.readAttributes(real, "unix:uid,mode,owner", LinkOption.NOFOLLOW_LINKS);
        int uid = (Integer) d.get("uid"), mode = (Integer) d.get("mode");
        String owner = ((UserPrincipal) d.get("owner")).getName();
        if (trusted < 0 || uid != trusted)
            throw new IllegalArgumentException("belongs to " + owner + ", not " + System.getProperty("user.name") + ": "
                    + owner + " could put " + file + " of their own in it");
        String who = who((mode & 020) != 0, (mode & 02) != 0);
        if (who != null)
            throw new IllegalArgumentException("can be written by " + who + ", who could put " + file + " of their own in "
                    + "it: chmod 700 " + real);
        return real;
    }

    /**
     * Why the file at {@code real}, a real path ({@link #walk}'s), isn't safe to take as {@code trusted}'s word, or
     * null when it is: root's or {@code trusted}'s, and written by neither its group nor others. Its owner could make
     * it say anything, and so could whoever may write it. Shared by the shared server's installed launcher and the
     * install record, so the two never drift apart in what they refuse.
     *
     * @param could what someone else could then do, as "change what it runs"
     * @return why, as a phrase after the file's name ("belongs to ...", "can be written by ...")
     */
    public static String unsafeFile(Path real, int trusted, String could) throws IOException {
        Map<String, Object> a = Files.readAttributes(real, "unix:uid,mode,owner", LinkOption.NOFOLLOW_LINKS);
        int uid = (Integer) a.get("uid"), mode = (Integer) a.get("mode");
        String owner = ((UserPrincipal) a.get("owner")).getName();
        if (!trustedOwner(uid, trusted))
            return "belongs to " + owner + ", " + notTrusted(trusted) + ": " + owner + " could " + could;
        String who = who((mode & 020) != 0, (mode & 02) != 0);
        if (who == null) return null;
        return "can be written by " + who + ", who could " + could + ": chmod " + chmodWho(who) + "-w " + real;
    }

    /**
     * Why a directory on a file's path ({@link #walk}) isn't safe, from its owner's id and name and its mode bits; null
     * when it is: root's or {@code trusted}'s, and not writable by group or others unless sticky.
     */
    public static String unsafeDirectory(Path dir, int uid, String owner, int mode, int trusted, String file) {
        if (!trustedOwner(uid, trusted))
            return "has a directory on its path, " + dir + ", that belongs to " + owner + ", " + notTrusted(trusted) + ": "
                    + owner + " could put a directory or file of their own in its place";
        String who = who((mode & 020) != 0, (mode & 02) != 0);
        if (who == null || (mode & 01000) != 0) return null;
        return "has a directory on its path, " + dir + ", that " + who + " can write: they could put a directory or file of "
                + "their own in its place; chmod " + chmodWho(who) + "-w " + dir + ", or keep " + file + " elsewhere";
    }

    /** Whether a file or directory owned by {@code uid} is trusted: root's, or the trusted user's when known. */
    public static boolean trustedOwner(int uid, int trusted) { return uid == 0 || (trusted >= 0 && uid == trusted); }

    /** Who else is trusted, for a refusal: "not root or jo". */
    public static String notTrusted(int trusted) {
        return trusted < 0 ? "not root (this process's user can't be found here, so root alone is trusted)"
                : "not root or " + System.getProperty("user.name");
    }

    /** "group", "others" or "group and others", as a warning or a refusal names them; null for neither. */
    public static String who(boolean group, boolean others) {
        return group && others ? "group and others" : group ? "group" : others ? "others" : null;
    }

    /** chmod's letters for {@link #who}'s words: {@code g}, {@code o} or {@code go}. */
    public static String chmodWho(String who) {
        return who.equals("group") ? "g" : who.equals("others") ? "o" : "go";
    }

    /**
     * This process's user, as the kernel has it ({@code getuid}), or -1 where it can't be found. Asked of the kernel
     * rather than found from a name, which another user's account could share on some systems.
     */
    public static int processUid() {
        try { return (int) new com.sun.security.auth.module.UnixSystem().getUid(); }
        catch (LinkageError | RuntimeException e) { return -1; }
    }
}
