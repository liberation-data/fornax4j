package org.fornax4j.api.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;

/**
 * How a file whose content Fornax takes as someone's word is checked before it is read: who could have written it.
 * One check per kind of file, so every reader of that kind refuses the same files, whatever the OS:
 * <ul>
 *   <li>{@link #account}: a file of this account's own, such as its install record or its config. On POSIX, sshd's
 *       StrictModes ({@link StrictModes#walk}, {@link StrictModes#unsafeFile}): it and every folder on its path root's
 *       or this user's, and written by no one else. Elsewhere it is only looked for: on Windows it is in the
 *       account's profile, which its own ACL keeps to the account.</li>
 *   <li>{@link #machine}: a file of the machine's, an administrator's, such as the shared server's machine-wide config.
 *       On POSIX the same StrictModes; on Windows its owner and ACL, and its folder's, by SID
 *       ({@link WindowsOwnership}); on any other file system it is refused, as nothing there says who wrote it. On
 *       Windows alone one another account made, or whose folder another account made, is {@link Skipped} rather than
 *       refused: any user can make a folder in {@code %ProgramData%}, so a refusal would let one user stop what reads
 *       it for every account. On POSIX no user can write in {@code /etc}, so a file there that fails is refused.</li>
 * </ul>
 * Which applies is the file's file system's: the {@code unix} attributes, or Windows' {@code acl} ones.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
@FunctionalInterface
public interface TrustedFile {
    /**
     * The path to read {@code file} at, once it is taken: on POSIX its real path. It is a regular file.
     *
     * @return the path, or null when there is no file there
     * @throws Skipped                  when it is passed over, as another account made it (on Windows only): why, as a
     *                                  phrase after the file's name
     * @throws IllegalArgumentException when it isn't taken: why, as a phrase after the file's name
     * @throws IOException when it couldn't be checked
     */
    Path check(Path file) throws IOException;

    /**
     * A file of this account's, called {@code name} in a refusal ("the Fornax4j install record"): on POSIX taken as
     * sshd's StrictModes has it; elsewhere only looked for.
     *
     * @param could what someone else who could write it could then do, as "name a launcher of theirs in it"
     */
    static TrustedFile account(String name, String could) {
        return file -> unix(file) ? strictModes(file, name, could) : regular(file.toAbsolutePath());
    }

    /**
     * A file of the machine's, which an administrator writes: on POSIX taken as {@link #account} is; on Windows only
     * once it and its folder are an administrator's or the system's, and written by no one else
     * ({@link WindowsOwnership#check}): {@link Skipped} when another account owns either, refused when only the ACL
     * is wrong; elsewhere refused.
     *
     * @param could as {@link #account}'s
     */
    static TrustedFile machine(String name, String could) {
        return file -> {
            if (unix(file)) return strictModes(file, name, could);
            if (views(file).contains("acl")) return WindowsOwnership.check(file, could);
            Path at = regular(file.toAbsolutePath());
            if (at == null) return null;
            throw new IllegalArgumentException("is on a file system that can't say who may write it, so it isn't taken as "
                    + "the machine's");
        };
    }

    /**
     * A machine's file that is passed over rather than refused ({@link #machine}): another account made it or its
     * folder, on Windows. Its message says so, who owns what, that nothing in it is used, and the fix, as a phrase after
     * the file's name. A reader that doesn't know it takes it as the refusal it extends.
     */
    final class Skipped extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public Skipped(String why) { super(why); }
    }

    private static Set<String> views(Path file) { return file.getFileSystem().supportedFileAttributeViews(); }

    private static boolean unix(Path file) { return views(file).contains("unix"); }

    /** StrictModes: every folder on the way ({@link StrictModes#walk}), then the file ({@link StrictModes#unsafeFile}). */
    private static Path strictModes(Path file, String name, String could) throws IOException {
        int me = StrictModes.processUid();
        Path at;
        try {
            at = StrictModes.walk(file.toAbsolutePath(), me, name);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (regular(at) == null) return null;
        String why = StrictModes.unsafeFile(at, me, could);
        if (why != null) throw new IllegalArgumentException(why);
        return at;
    }

    /**
     * {@code at} when it is a regular file, not followed if a link; null when nothing is there.
     *
     * @throws IllegalArgumentException when something else is there
     */
    static Path regular(Path at) throws IOException {
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (!a.isRegularFile()) throw new IllegalArgumentException("isn't a regular file");
        return at;
    }
}
