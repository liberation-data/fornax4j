package org.fornax4j.api.internal;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Whether a machine-wide file on Windows is an administrator's word (#1269), as {@link StrictModes} decides it on
 * POSIX. The rule: refuse whenever there is evidence an administrator was involved (an administrator-owned folder or
 * file) and the result can't be trusted or read; skip only when no administrator was involved. Administrators are
 * {@code BUILTIN\Administrators} ({@value #ADMINISTRATORS}), {@code LocalSystem} ({@value #SYSTEM}) and
 * {@code TrustedInstaller} ({@value #TRUSTED_INSTALLER}), compared by SID, never by name, as Windows names these
 * accounts in the machine's language. What follows from what is found is {@link #decide}'s, plain Java, tested on any
 * OS.
 *
 * <p>Policy is never a boundary against an account's own process, which can start its own JVM with any settings. The
 * boundaries are across accounts, and against one account hiding an administrator's policy from the others.
 *
 * <p>An ACL is right when no access-allowed rule of it that applies to the object itself (one marked inherit-only
 * doesn't) gives anyone but those three a right that writes ({@link #WRITES}): {@code FILE_GENERIC_WRITE}'s
 * ({@code FILE_WRITE_DATA}, {@code FILE_APPEND_DATA}, which on a folder are adding a file or a folder,
 * {@code FILE_WRITE_EA}, {@code FILE_WRITE_ATTRIBUTES}), {@code FILE_DELETE_CHILD}, {@code DELETE}, {@code WRITE_DAC},
 * {@code WRITE_OWNER}, {@code GENERIC_WRITE} or {@code GENERIC_ALL}. {@code OWNER RIGHTS} counts as an administrator
 * when the object's owner is one; {@code CREATOR OWNER}, in a rule that applies to the object, as anyone else. A
 * conditional (callback) allow rule, or a rule of a kind not known, makes it wrong, whoever it names. Deny rules are
 * passed over rather than weighed: a grant is refused even where a deny before it would stop it. A NULL DACL, which
 * lets everyone do anything, is wrong.
 *
 * <p>How it is read ({@link #read}): the folder is opened, and the file in it relative to the folder's handle, each
 * for its metadata alone (its owner, DACL, attributes, links, ID, change time and size), which no share mode, byte
 * lock or oplock can block. Only when {@link #decide} reads it is the file opened again for its data, through the
 * metadata handle, by no name, and read within about two seconds ({@link Timing}); still blocked then, it is
 * {@link TrustedFile.Blocked}, carrying the key ({@link #key}) its reader matches against this account's cached copy.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class WindowsOwnership {
    private WindowsOwnership() {}

    /** {@code BUILTIN\Administrators}. */
    public static final String ADMINISTRATORS = "S-1-5-32-544";
    /** {@code NT AUTHORITY\SYSTEM}, LocalSystem. */
    public static final String SYSTEM = "S-1-5-18";
    /** {@code NT SERVICE\TrustedInstaller}, which owns what Windows installs. */
    public static final String TRUSTED_INSTALLER = "S-1-5-80-956008885-3425870120-2394578227-3539581890-3437007066";
    /** {@code BUILTIN\Users}, given read access by the docs' folder, so that every account can read the file. */
    static final String USERS = "S-1-5-32-545";
    /** {@code OWNER RIGHTS}: whoever owns the object. */
    static final String OWNER_RIGHTS = "S-1-3-4";
    /** {@code CREATOR OWNER}: in a rule that applies to the object itself, a SID like anyone else's. */
    static final String CREATOR_OWNER = "S-1-3-0";

    private static final Set<String> TRUSTED = Set.of(ADMINISTRATORS, SYSTEM, TRUSTED_INSTALLER);

    /** Names for the well-known SIDs a refusal is likely to meet, in English: the SID is given with each, and decides. */
    private static final Map<String, String> NAMES = Map.of(ADMINISTRATORS, "Administrators", SYSTEM, "SYSTEM",
            TRUSTED_INSTALLER, "TrustedInstaller", USERS, "Users", "S-1-5-11", "Authenticated Users", "S-1-1-0",
            "Everyone", "S-1-5-4", "INTERACTIVE", CREATOR_OWNER, "CREATOR OWNER", OWNER_RIGHTS, "OWNER RIGHTS");

    // ACE types (winnt.h): the plain and object allow ones are checked, the deny ones passed over, any other refused
    static final int ACCESS_ALLOWED = 0x0, ACCESS_DENIED = 0x1, ACCESS_ALLOWED_OBJECT = 0x5,
            ACCESS_DENIED_OBJECT = 0x6, ACCESS_ALLOWED_CALLBACK = 0x9, ACCESS_DENIED_CALLBACK = 0xA,
            ACCESS_ALLOWED_CALLBACK_OBJECT = 0xB, ACCESS_DENIED_CALLBACK_OBJECT = 0xC;

    // ACE flags
    static final int INHERIT_ONLY = 0x08, INHERITED = 0x10;

    // access rights (winnt.h): FILE_WRITE_DATA is FILE_ADD_FILE on a folder, FILE_APPEND_DATA FILE_ADD_SUBDIRECTORY
    static final int FILE_WRITE_DATA = 0x2, FILE_APPEND_DATA = 0x4, FILE_WRITE_EA = 0x10, FILE_DELETE_CHILD = 0x40,
            FILE_WRITE_ATTRIBUTES = 0x100, DELETE = 0x10000, WRITE_DAC = 0x40000, WRITE_OWNER = 0x80000,
            GENERIC_ALL = 0x10000000, GENERIC_WRITE = 0x40000000;

    /**
     * The rights that write, on a file and on a folder alike: {@code FILE_GENERIC_WRITE}'s own (data, append, extended
     * attributes, attributes, with which a folder's reparse point can be set), adding a file or folder and deleting
     * what is in one, delete, and changing the ACL or the owner.
     */
    static final int WRITES = FILE_WRITE_DATA | FILE_APPEND_DATA | FILE_WRITE_EA | FILE_WRITE_ATTRIBUTES
            | FILE_DELETE_CHILD | DELETE | WRITE_DAC | WRITE_OWNER | GENERIC_ALL | GENERIC_WRITE;

    /** Where the docs say how an administrator makes the folder. */
    static final String DOCS = "https://fornax4j.org/docs/guides/shared-server-config/#on-windows";

    /** {@code FILE_ATTRIBUTE_DIRECTORY}, {@code FILE_ATTRIBUTE_REPARSE_POINT}. */
    public static final int DIRECTORY = 0x10, REPARSE_POINT = 0x400;

    /**
     * One rule of a DACL, as Windows has it.
     *
     * @param type  its {@code AceType}: {@link #ACCESS_ALLOWED}, {@link #ACCESS_DENIED} and the rest
     * @param flags its {@code AceFlags}: {@link #INHERIT_ONLY}, {@link #INHERITED} and the rest
     * @param mask  the rights it gives or takes
     * @param sid   whom it is for, as {@code S-1-...}; null for a kind whose SID isn't read, or one whose SID can't be
     */
    public record Ace(int type, int flags, int mask, String sid) {}

    /**
     * What Windows says of a file or folder: its owner, and its DACL's rules in order.
     *
     * @param owner its owner's SID, {@code S-1-...}; null when it has none
     * @param dacl  its DACL's rules; null for a NULL DACL, which lets everyone do anything
     * @param bytes the owner SID's and the DACL's bytes, as Windows gave them, for {@link #key}; null when not known,
     *              when the key is made from the two above
     */
    public record Security(String owner, List<Ace> dacl, byte[] bytes) {
        public Security {
            dacl = dacl == null ? null : List.copyOf(dacl);
            bytes = bytes == null ? null : bytes.clone();
        }

        public Security(String owner, List<Ace> dacl) { this(owner, dacl, null); }

        @Override public byte[] bytes() { return bytes == null ? null : bytes.clone(); }
    }

    /**
     * What is found under a name: nothing, something that couldn't be examined, or what Windows says of it.
     *
     * @param there      whether anything is there
     * @param failure    why it couldn't be opened or examined, as a phrase ("this user may not open it"); null when it
     *                   was, or nothing is there
     * @param security   its owner and DACL; null when they couldn't be read (with {@code failure} saying why) or
     *                   nothing is there
     * @param attributes its {@code FileAttributes}: {@link #DIRECTORY}, {@link #REPARSE_POINT} and the rest
     * @param links      how many names it has: more than one for a hard link
     */
    public record Found(boolean there, String failure, Security security, int attributes, int links) {
        /** Nothing there. */
        public static final Found NONE = new Found(false, null, null, 0, 0);

        /** Something there that couldn't be opened or examined, and why. */
        public static Found failed(String why) { return new Found(true, why, null, 0, 0); }

        /** What Windows says of what is there. */
        public static Found seen(Security security, int attributes, int links) {
            return new Found(true, null, security, attributes, links);
        }

        boolean directory() { return (attributes & DIRECTORY) != 0; }

        boolean reparse() { return (attributes & REPARSE_POINT) != 0; }

        /** Whether its owner is known and is an administrator's. */
        boolean administrators() { return security != null && owned(security); }
    }

    /** What to do with a machine's file ({@link #decide}). */
    public enum Kind {
        /** There is no config: nothing there. */
        NONE,
        /** It is read. */
        READ,
        /** Skipped, with a warning: no administrator was involved. */
        SKIP,
        /** Refused: an administrator was involved, and it can't be trusted or read. */
        REFUSE
    }

    /**
     * What to do with a machine's file, and why.
     *
     * @param kind what to do
     * @param why  for a skip or refusal, why, as a phrase after the file's name: what was found, who owns what, and the
     *             fix; else null
     */
    public record Outcome(Kind kind, String why) {
        static final Outcome NO_CONFIG = new Outcome(Kind.NONE, null), READ = new Outcome(Kind.READ, null);

        static Outcome skip(String why) { return new Outcome(Kind.SKIP, why); }

        static Outcome refuse(String why) { return new Outcome(Kind.REFUSE, why); }

        public boolean read() { return kind == Kind.READ; }

        public boolean skip() { return kind == Kind.SKIP; }
    }

    // ---- the decision ----

    private static boolean owned(Security s) { return s != null && s.owner() != null && TRUSTED.contains(s.owner()); }

    /** What a skip says after who made what: that nothing is used, and the start of its fix. */
    private static final String NOT_USED = ", so nothing in it is used: the shared server runs as if there were no "
            + "machine's config";

    /** The fix a skip names: an administrator deletes {@code folder} and makes it again as the docs say. */
    private static String fix(Path folder) {
        return "; to fix it, an administrator should delete " + folder + " and re-create it as the docs say (" + DOCS
                + ")";
    }

    /**
     * The fix for an administrator's file in a folder another account owns: delete the folder and all in it, make it
     * again elevated, and write the file again.
     */
    private static String squatFix(Path folder) {
        return "; to fix it, an administrator should delete " + folder + " and everything in it, re-create it from an "
                + "elevated prompt as the docs say (" + DOCS + "), and write the file again";
    }

    /**
     * The fix for an administrator's folder whose ACL lets others write: the docs' {@code icacls}, which leaves
     * {@code SYSTEM} and {@code Administrators} in full control and {@code Users} reading, then any file there deleted
     * and written again, so that no handle opened while the ACL was wrong is on what is read.
     */
    static String aclFix(Path folder, String fileName) {
        return "; to fix it, an administrator should run, from an elevated prompt: icacls \"" + folder + "\" /reset, "
                + "then icacls \"" + folder + "\" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F "
                + "*S-1-5-32-545:(OI)(CI)RX; then delete " + fileName + " in it, if it is there, and write it again ("
                + DOCS + ")";
    }

    /** The fix for a file that is wrong in a folder that is right: delete it, and write it again elevated. */
    private static String fileFix(Path file, Path folder) {
        return "; to fix it, an administrator should delete " + file + " and write it again in " + folder
                + " from an elevated prompt";
    }

    /**
     * What to do with the machine's file {@code file} in {@code folder}, from what is found of each. The rule: refuse
     * whenever there is evidence an administrator was involved (an administrator-owned folder or file) and the result
     * can't be trusted or read; skip only when no administrator was involved.
     * <table>
     *   <caption>The outcomes</caption>
     *   <tr><th>Folder</th><th>File</th><th>Outcome</th></tr>
     *   <tr><td>missing</td><td>-</td><td>no config</td></tr>
     *   <tr><td>not an administrator's, or its owner unknown, or one of those that is a link or not a folder</td>
     *       <td>absent, not an administrator's, unknown, any failure, a folder, a link, or more than one link</td>
     *       <td>skipped, with a warning</td></tr>
     *   <tr><td>the same</td><td>an administrator's, one link</td><td>refused</td></tr>
     *   <tr><td>an administrator's, but a link or not a folder</td><td>any</td><td>refused (not followed)</td></tr>
     *   <tr><td>an administrator's, its ACL wrong</td><td>anything, none included</td><td>refused</td></tr>
     *   <tr><td>an administrator's, its ACL right</td><td>absent</td><td>no config</td></tr>
     *   <tr><td>the same</td><td>not an administrator's</td><td>refused</td></tr>
     *   <tr><td>the same</td><td>its ACL wrong, unreadable, couldn't be examined, a folder or a link</td>
     *       <td>refused</td></tr>
     *   <tr><td>the same</td><td>an administrator's, its ACL right (its links not counted)</td><td>read</td></tr>
     * </table>
     *
     * @param dir   what is found at {@code folder}
     * @param entry what is found at {@code file}, in it
     * @param could what someone else who could write the file could then do
     */
    public static Outcome decide(Path folder, Found dir, Path file, Found entry, String could) {
        if (!dir.there()) return Outcome.NO_CONFIG;
        if (!dir.administrators()) {
            boolean administratorsFile = entry.there() && entry.failure() == null && entry.administrators()
                    && !entry.directory() && !entry.reparse() && entry.links() == 1;
            String folderOwner = dir.security() == null ? "an owner this user can't read" : owner(dir.security());
            if (administratorsFile)
                return Outcome.refuse("belongs to " + owner(entry.security()) + ", but its folder, " + folder
                        + ", belongs to " + folderOwner + ", not Administrators, SYSTEM or TrustedInstaller: an "
                        + "administrator meant to set the machine's config in a folder whose owner can replace it"
                        + squatFix(folder));
            String what;
            if (dir.security() == null)
                what = "is skipped: who owns its folder, " + folder + ", can't be read by this user"
                        + (dir.failure() != null ? " (" + dir.failure() + ")" : "") + ", as it could be if an "
                        + "administrator had made it as the docs say, so another account may have made it";
            else if (dir.reparse())
                what = "is skipped: its folder, " + folder + ", is a link or junction that belongs to " + folderOwner
                        + ", not Administrators, SYSTEM or TrustedInstaller";
            else if (!dir.directory())
                what = "is skipped: " + folder + ", where its folder should be, isn't a folder, and belongs to "
                        + folderOwner + ", not Administrators, SYSTEM or TrustedInstaller";
            else if (entry.there() && entry.security() != null)
                what = "is skipped, as another account made it: it belongs to " + owner(entry.security())
                        + ", and its folder, " + folder + ", to " + folderOwner
                        + ", not Administrators, SYSTEM or TrustedInstaller";
            else
                what = "is skipped, as another account made its folder, " + folder + ": the folder belongs to "
                        + folderOwner + ", not Administrators, SYSTEM or TrustedInstaller";
            return Outcome.skip(what + NOT_USED + fix(folder));
        }
        if (dir.reparse() || !dir.directory())
            return Outcome.refuse("is in " + folder + ", which belongs to " + owner(dir.security()) + " but "
                    + (dir.reparse() ? "is a link or junction" : "isn't a folder") + ", which Fornax4j doesn't follow"
                    + fix(folder));
        String why = unsafe(folder, true, dir.security(), could);
        if (why != null) return Outcome.refuse(why);
        if (!entry.there()) return Outcome.NO_CONFIG;
        if (entry.failure() != null)
            return Outcome.refuse("couldn't be examined (" + entry.failure() + "), in a folder only an administrator "
                    + "can add to" + fileFix(file, folder));
        if (entry.security() == null)
            return Outcome.refuse("has an owner and access list this user can't read, in a folder only an "
                    + "administrator can add to" + fileFix(file, folder));
        if (entry.directory() || entry.reparse())
            return Outcome.refuse("isn't a regular file (it is " + (entry.reparse() ? "a link or junction" : "a folder")
                    + "), in a folder only an administrator can add to" + fileFix(file, folder));
        why = unsafe(file, false, entry.security(), could);
        return why == null ? Outcome.READ : Outcome.refuse(why);
    }

    /** {@code security}'s owner as a warning names it: its SID, with its name when it is a well-known one. */
    private static String owner(Security security) {
        return security.owner() == null ? "no one" : name(security.owner());
    }

    /**
     * Why {@code security}, a file's or, when {@code folder}, its folder's, isn't the machine's; null when it is. A
     * phrase after the file's name: what is wrong, who could then do what, and the fix. A folder an administrator owns
     * is fixed with the docs' {@code icacls} ({@link #aclFix}); one another account owns, and any file, is deleted and
     * made again from an elevated prompt.
     *
     * @param path  the file or folder, named in the refusal and its fix
     * @param could what someone else who could write the file could then do
     */
    public static String unsafe(Path path, boolean folder, Security security, String could) {
        Rules r = rules(security);
        if (r.owned() && !r.nullDacl() && r.writers().isEmpty() && r.unknownRule() == null) return null;
        String what = folder ? "is in a folder, " + path + ", that " : "";
        String done = folder ? "could put a file of their own in its place" : "could " + could;
        if (!r.owned()) {
            String owner = owner(security);
            return what + "belongs to " + owner + ", not Administrators, SYSTEM or TrustedInstaller: "
                    + (security.owner() == null ? "anyone with the right to take it" : owner) + " " + done
                    + (folder ? fix(path) : fileFix(path, path.getParent()));
        }
        String fix = folder ? aclFix(path, "shared-server.properties") : fileFix(path, path.getParent());
        if (r.nullDacl())
            return what + "has no access list (a NULL DACL), so anyone can write it: they " + done + fix;
        if (!r.writers().isEmpty()) {
            String who = String.join(", ", r.writers().stream().map(WindowsOwnership::name).toList());
            return folder ? what + who + " can write: they " + done + fix
                    : "can be written by " + who + ", who " + done + fix;
        }
        return what + "has an access rule Fornax4j doesn't judge (" + r.unknownRule() + "): someone else might "
                + done.replace("could ", "") + fix;
    }

    /**
     * What is wrong with {@code security}.
     *
     * @param owned       whether its owner is Administrators, SYSTEM or TrustedInstaller
     * @param nullDacl    whether it has no DACL
     * @param writers     whom its allow rules let write it, in order
     * @param unknownRule the first rule of a kind not judged, as a phrase; null for none
     */
    private record Rules(boolean owned, boolean nullDacl, Set<String> writers, String unknownRule) {}

    private static Rules rules(Security security) {
        boolean nullDacl = security.dacl() == null, owned = owned(security);
        Set<String> writers = new LinkedHashSet<>();
        String unknownRule = null;
        if (!nullDacl) {
            for (Ace a : security.dacl()) {
                if ((a.flags() & INHERIT_ONLY) != 0) continue;   // for what is made in it, not for itself
                switch (a.type()) {
                    case ACCESS_DENIED, ACCESS_DENIED_OBJECT, ACCESS_DENIED_CALLBACK, ACCESS_DENIED_CALLBACK_OBJECT -> {}
                    case ACCESS_ALLOWED, ACCESS_ALLOWED_OBJECT -> {
                        if (a.sid() == null) {   // its SID unreadable: whom it lets write isn't known
                            if (unknownRule == null) unknownRule = "an allow rule whose SID can't be read";
                            continue;
                        }
                        boolean administrators = TRUSTED.contains(a.sid()) || OWNER_RIGHTS.equals(a.sid()) && owned;
                        if ((a.mask() & WRITES) != 0 && !administrators) writers.add(a.sid());
                    }
                    case ACCESS_ALLOWED_CALLBACK, ACCESS_ALLOWED_CALLBACK_OBJECT -> {
                        if (unknownRule == null)
                            unknownRule = "a conditional allow rule, type 0x" + Integer.toHexString(a.type());
                    }
                    default -> {
                        if (unknownRule == null) unknownRule = "a rule of type 0x" + Integer.toHexString(a.type());
                    }
                }
            }
        }
        return new Rules(owned, nullDacl, writers, unknownRule);
    }

    /** {@code sid} with its English name when it is a well-known one: "Users (S-1-5-32-545)". */
    static String name(String sid) {
        String n = NAMES.get(sid);
        return n == null ? sid : n + " (" + sid + ")";
    }

    // ---- the reading ----

    /** A file or folder held open, as Windows opened it, and closed once done. */
    public interface Handle extends AutoCloseable {
        /** What Windows says of it, from the handle. */
        Info info();

        @Override
        void close() throws IOException;
    }

    /**
     * What a handle says of what it holds.
     *
     * @param attributes its {@code FileAttributes}
     * @param links      how many names it has
     * @param id         its volume's serial number and its file ID ({@code FileIdInfo}), as hex
     * @param changeTime its {@code ChangeTime} ({@code FileBasicInfo}): any change to its data or metadata moves it
     * @param size       its {@code EndOfFile} ({@code FileStandardInfo})
     */
    public record Info(int attributes, int links, String id, long changeTime, long size) {}

    /** Another thread's blocking call cancelled ({@code CancelSynchronousIo}); closed by the thread it is for. */
    public interface Canceller extends AutoCloseable {
        void cancel();

        @Override
        void close();
    }

    /**
     * What {@link #read} asks of Windows; another in tests, so that its order and outcomes are tested on any OS. Each
     * throws {@link NoSuchFileException} for nothing there, {@link AccessDeniedException} when this user may not, and
     * {@link Held} when another program's share mode, byte lock or oplock keeps it from being opened or read now.
     */
    public interface Handles {
        /** {@code folder}, opened for its metadata alone, not followed if a link. */
        Handle openFolder(Path folder) throws IOException;

        /**
         * {@code name} in {@code folder}, opened relative to that handle for its metadata alone ({@code READ_CONTROL},
         * {@code FILE_READ_ATTRIBUTES}, {@code SYNCHRONIZE}), not followed if a link.
         */
        Handle openEntry(Handle folder, String name) throws IOException;

        /** The owner and DACL of what {@code handle} holds. */
        Security security(Handle handle) throws IOException;

        /** What {@code entry} holds, opened again by no name to read its data, shared for reading only. */
        Handle reopen(Handle entry) throws IOException;

        /** At most {@code max} bytes and one more, from the start of what {@code data} holds. */
        byte[] read(Handle data, int max) throws IOException;

        /** A way for another thread to cancel this thread's blocking call; closed by this thread when done. */
        Canceller canceller() throws IOException;
    }

    /** A file another program holds open with no sharing, or locked, or whose oplock is breaking: not readable now. */
    public static final class Held extends IOException {
        private static final long serialVersionUID = 1L;

        public Held(String what) { super(what + " is held open or locked by another program"); }
    }

    /** Waits, between tries of a file held open; another in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * How long the data's open and read may take, about two seconds in all, the waits between tries included; and how
     * it waits. A blocking call still going at {@code budgetMillis} and {@link #GRACE_MILLIS} more is cancelled.
     */
    public record Timing(long budgetMillis, Sleeper sleeper) {
        public static final Timing REAL = new Timing(2000, Thread::sleep);
    }

    /** How long past the budget a blocking call may run before it is cancelled. */
    static final long GRACE_MILLIS = 250;

    /** How long to wait before each try again of a file held open, in milliseconds; the last again until the budget. */
    static final long[] RETRIES = {50, 100, 150, 200, 250, 300, 350, 400};

    /** What a refusal says, after the file's name, of a file still held open or locked after the budget. */
    public static final String HELD = "is held open, or locked, by another program, so it couldn't be read: only a "
            + "shared server starting while it is held is affected; to find which program holds it, search Resource "
            + "Monitor's CPU tab, Associated Handles, for shared-server.properties, or run Sysinternals' handle "
            + "shared-server.properties, then close that program and start again";

    /**
     * The content of {@code file}, a full path, at most {@code max} bytes and one more (so that a longer one shows),
     * with its {@link #key}, once {@link #decide} reads it; null when there is no config.
     *
     * @param could what someone else who could write it could then do, as "move the shared server's data and models"
     * @throws TrustedFile.Skipped      when it is skipped: why, who, and the fix
     * @throws TrustedFile.Blocked      when it is read, but another program kept it from being read in time
     * @throws IllegalArgumentException when it is refused: why, and the fix, as a phrase after the file's name
     * @throws IOException when Windows can't be asked
     */
    static TrustedFile.Content read(Path file, String could, int max) throws IOException {
        return read(file.toAbsolutePath(), could, max, Native.handles(), Timing.REAL);
    }

    /** {@link #read(Path, String, int)} of {@code at}, a full path, through {@code h}, timed by {@code timing}. */
    public static TrustedFile.Content read(Path at, String could, int max, Handles h, Timing timing) throws IOException {
        Path folder = at.getParent();
        Handle dir;
        try {
            dir = h.openFolder(folder);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {   // there, but not to be opened: its owner unknown
            apply(decide(folder, Found.failed(describe(e)), at, Found.failed("its folder couldn't be opened"), could));
            return null;
        }
        Security dirSecurity = null;
        Found dirFound = null;
        Outcome o = null;
        try {
            Handle file = null;
            try {
                try {
                    dirSecurity = h.security(dir);
                } catch (IOException | RuntimeException e) {   // unreadable, or not to be parsed: its owner unknown
                }
                Info dirInfo = dir.info();
                dirFound = dirSecurity == null ? new Found(true, null, null, dirInfo.attributes(), dirInfo.links())
                        : Found.seen(dirSecurity, dirInfo.attributes(), dirInfo.links());
                // an administrator's folder that is a link, not a folder, or wrong: refused whatever is in it; and
                // nothing is opened through a link, nor in what isn't a folder
                boolean decided = dirFound.administrators() && (dirFound.reparse() || !dirFound.directory()
                        || unsafe(folder, true, dirSecurity, could) != null);
                Found entry;
                if (decided) entry = Found.NONE;
                else if (dirFound.reparse()) entry = Found.failed("its folder is a link, not followed");
                else if (!dirFound.directory()) entry = Found.failed("its folder isn't a folder");
                else {
                    try {
                        file = h.openEntry(dir, at.getFileName().toString());
                        entry = seen(h, file);
                    } catch (NoSuchFileException e) {
                        entry = Found.NONE;
                    } catch (IOException e) {
                        entry = Found.failed(describe(e));
                    }
                }
                o = decide(folder, dirFound, at, entry, could);
                if (o.read()) {   // only ever in an administrator's folder
                    String key = key(dirSecurity, file.info(), entry.security());
                    Handle handed = file;
                    file = null;   // the data's reading closes it
                    return new TrustedFile.Content(data(h, handed, max, timing, key), key);
                }
            } finally {
                try {
                    if (file != null) file.close();
                } finally {
                    dir.close();
                }
            }
        } catch (IOException | RuntimeException e) {
            // The rule: where no administrator owns the folder, or its owner can't be read, nothing in it is the
            // machine's, so any failure past that point, of a call or of judging what it gave, is a skip, never a
            // refusal; where an administrator owns it, it stays what it is, a refusal (fail closed). Errors pass.
            if (owned(dirSecurity)) throw e;
            if (e instanceof InterruptedIOException) Thread.currentThread().interrupt();
            Found d = dirFound != null ? dirFound : dirSecurity == null ? new Found(true, null, null, 0, 0)
                    : Found.seen(dirSecurity, DIRECTORY, 1);
            if (o == null) o = decide(folder, d, at, Found.failed(describe(e)), could);   // else a close failed after
        }
        apply(o);   // outside the catch: a refusal decide() makes in another account's folder stays one
        return null;
    }

    /** What {@code file}'s handle says of it: its owner and DACL, attributes and links; a failure to read them, said. */
    private static Found seen(Handles h, Handle file) {
        Info info = file.info();
        try {
            return Found.seen(h.security(file), info.attributes(), info.links());
        } catch (IOException e) {
            return Found.failed("its owner and access list couldn't be read: " + describe(e));
        }
    }

    /** An open or a read that failed, as a phrase. */
    private static String describe(Exception e) {
        if (e instanceof AccessDeniedException) return "this user may not open it";
        if (e instanceof Held) return "another program holds it open";
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** Nothing when {@code o} reads or is no config; else what it says, thrown: a skip, or a refusal. */
    private static void apply(Outcome o) {
        switch (o.kind()) {
            case SKIP -> throw new TrustedFile.Skipped(o.why());
            case REFUSE -> throw new IllegalArgumentException(o.why());
            default -> {}
        }
    }

    /**
     * What a reading of the file is cached under, so that a copy is used only for the file as it is now: its ID, its
     * change time and size, and a SHA-256 of the folder's and the file's owners and DACLs, each as read through the
     * metadata handles.
     */
    static String key(Security folder, Info file, Security entry) {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        for (Security s : new Security[] {folder, entry}) {
            byte[] b = s.bytes() != null ? s.bytes()
                    : (s.owner() + "|" + s.dacl()).getBytes(StandardCharsets.UTF_8);
            sha.update(ByteBuffer.allocate(4).putInt(b.length).array());
            sha.update(b);
        }
        return "id=" + file.id() + ";change=" + file.changeTime() + ";size=" + file.size() + ";acl="
                + HexFormat.of().formatHex(sha.digest());
    }

    /**
     * The data of what {@code entry} holds: opened again through it ({@link Handles#reopen}) and read, tried again while
     * held, all on a thread of its own, within {@code timing}'s budget. A call still blocked after it is cancelled
     * ({@link Handles#canceller}), and the file taken as held. {@code entry} is closed here, whatever happens: by the
     * thread that reads, once it is done, so that no call is ever made through a handle closed under it.
     *
     * @throws TrustedFile.Blocked when it couldn't be read in time
     */
    static byte[] data(Handles h, Handle entry, int max, Timing timing, String key) throws IOException {
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        Object lock = new Object();
        Canceller[] canceller = new Canceller[1];
        boolean[] done = new boolean[1];
        Runnable work = () -> {
            byte[] bytes = null;
            Throwable failed = null;
            try {
                try {
                    Canceller c = h.canceller();
                    synchronized (lock) { canceller[0] = c; }
                } catch (IOException | RuntimeException e) {   // no way to cancel: the budget still holds
                }
                bytes = tries(h, entry, max, timing, cancelled);
            } catch (Throwable e) {
                failed = e;
            } finally {
                synchronized (lock) {
                    done[0] = true;
                    if (canceller[0] != null) canceller[0].close();
                }
                try {
                    entry.close();
                } catch (IOException | RuntimeException ignored) {   // what was read, or why not, is what matters
                }
            }
            // said only once every handle of this thread's is closed
            if (failed != null) result.completeExceptionally(failed);
            else result.complete(bytes);
        };
        Thread reader;
        try {
            reader = Thread.ofPlatform().daemon().name("fornax4j-machine-config-read").unstarted(work);
            reader.start();
        } catch (RuntimeException | OutOfMemoryError e) {
            entry.close();
            throw e;
        }
        try {
            return result.get(timing.budgetMillis() + GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            cancelled.set(true);
            for (int i = 0; i < 20 && reader.isAlive(); i++) {
                synchronized (lock) {
                    if (!done[0] && canceller[0] != null) canceller[0].cancel();
                }
                reader.interrupt();
                try {
                    reader.join(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (result.isDone() && !result.isCompletedExceptionally()) return result.join();
            throw new TrustedFile.Blocked(HELD, key);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof Held) throw new TrustedFile.Blocked(HELD, key);
            if (c instanceof IOException io) throw io;
            if (c instanceof RuntimeException r) throw r;
            if (c instanceof Error x) throw x;
            throw new IOException(c);
        } catch (InterruptedException e) {
            cancelled.set(true);
            synchronized (lock) {
                if (!done[0] && canceller[0] != null) canceller[0].cancel();
            }
            reader.interrupt();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while reading the machine's config");
        }
    }

    /** The opens and reads of {@link #data}, tried again while held, until the budget is spent or it is cancelled. */
    private static byte[] tries(Handles h, Handle entry, int max, Timing timing, AtomicBoolean cancelled)
            throws IOException {
        long start = System.nanoTime(), slept = 0;
        for (int i = 0; ; i++) {
            if (cancelled.get()) throw new Held("the file");
            try (Handle data = h.reopen(entry)) {
                return h.read(data, max);
            } catch (Held e) {
                long wait = RETRIES[Math.min(i, RETRIES.length - 1)];
                long spent = Math.max(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), slept);
                if (cancelled.get() || spent + wait > timing.budgetMillis()) throw e;
                try {
                    timing.sleeper().sleep(wait);
                } catch (InterruptedException x) {
                    throw e;
                }
                slept += wait;
            }
        }
    }

    // ---- reading them: the SID and ACL structures, as Windows lays them out (little-endian, on x64 and arm64) ----

    /**
     * The SID at {@code offset} in {@code b}, as {@code ConvertSidToStringSidW} writes it: {@code S-1-}, its
     * authority (decimal below 2^32, else hex), then each sub-authority, unsigned. {@code SID}: {@code Revision} (a
     * byte, 1), {@code SubAuthorityCount} (a byte, at most 15), {@code IdentifierAuthority} (6 bytes, big-endian),
     * then {@code SubAuthority[]} (DWORDs, little-endian) from byte 8.
     *
     * @param end where the bytes it may take end
     * @throws IllegalArgumentException for one that isn't a SID, or runs past {@code end}
     */
    static String sid(byte[] b, int offset, int end) {
        if (offset + 8 > end) throw new IllegalArgumentException("a SID runs past its bounds");
        int revision = b[offset] & 0xFF, count = b[offset + 1] & 0xFF;
        if (revision != 1 || count > 15 || offset + 8 + 4 * count > end)
            throw new IllegalArgumentException("not a SID (revision " + revision + ", " + count + " sub-authorities)");
        long authority = 0;
        for (int i = 2; i < 8; i++) authority = authority << 8 | (b[offset + i] & 0xFF);
        StringBuilder s = new StringBuilder("S-1-").append(authority < 1L << 32 ? Long.toString(authority)
                : String.format("0x%012X", authority));
        ByteBuffer le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) s.append('-').append(Integer.toUnsignedString(le.getInt(offset + 8 + 4 * i)));
        return s.toString();
    }

    /** A SID's length in bytes from its first two: 8, and 4 for each sub-authority. */
    static int sidLength(byte subAuthorityCount) { return 8 + 4 * (subAuthorityCount & 0xFF); }

    /**
     * The rules of the ACL in {@code acl}, in order. {@code ACL}: {@code AclRevision} (a byte), {@code Sbz1},
     * {@code AclSize} (a WORD at 2), {@code AceCount} (a WORD at 4), {@code Sbz2}; 8 bytes, the rules after it. Each
     * starts with an {@code ACE_HEADER}: {@code AceType} (a byte), {@code AceFlags} (a byte), {@code AceSize} (a WORD
     * at 2); then, in {@code ACCESS_ALLOWED_ACE} and the other plain types, {@code Mask} (a DWORD at 4) and the SID at
     * 8. The object types ({@code ACCESS_ALLOWED_OBJECT_ACE}) have {@code Flags} (a DWORD at 8), then
     * {@code ObjectType} and {@code InheritedObjectType} (16-byte GUIDs, each there only when its flag, 1 and 2, is
     * set), then the SID.
     *
     * @throws IllegalArgumentException for an ACL whose sizes don't add up
     */
    static List<Ace> aces(byte[] acl) {
        ByteBuffer le = ByteBuffer.wrap(acl).order(ByteOrder.LITTLE_ENDIAN);
        if (acl.length < 8) throw new IllegalArgumentException("an ACL shorter than its header");
        int size = Short.toUnsignedInt(le.getShort(2)), count = Short.toUnsignedInt(le.getShort(4));
        if (size < 8 || size > acl.length) throw new IllegalArgumentException("an ACL of " + size + " bytes in " + acl.length);
        List<Ace> aces = new ArrayList<>(count);
        int at = 8;
        for (int i = 0; i < count; i++) {
            if (at + 4 > size) throw new IllegalArgumentException("an ACL whose rule " + i + " runs past its end");
            int type = acl[at] & 0xFF, flags = acl[at + 1] & 0xFF, aceSize = Short.toUnsignedInt(le.getShort(at + 2));
            int end = at + aceSize;
            if (aceSize < 8 || end > size) throw new IllegalArgumentException("an ACL whose rule " + i + " runs past its end");
            int mask = le.getInt(at + 4);
            // Windows checks the SID of a plain rule alone: one that can't be read here is left null, a rule not judged,
            // so that it is refused where an administrator owns it and skipped where another account does
            String sid = null;
            try {
                switch (type) {
                    case ACCESS_ALLOWED, ACCESS_DENIED, ACCESS_ALLOWED_CALLBACK, ACCESS_DENIED_CALLBACK ->
                            sid = sid(acl, at + 8, end);
                    case ACCESS_ALLOWED_OBJECT, ACCESS_DENIED_OBJECT, ACCESS_ALLOWED_CALLBACK_OBJECT,
                            ACCESS_DENIED_CALLBACK_OBJECT -> {
                        int objectFlags = at + 12 > end ? 0 : le.getInt(at + 8);
                        int sidAt = at + 12 + ((objectFlags & 1) != 0 ? 16 : 0) + ((objectFlags & 2) != 0 ? 16 : 0);
                        sid = sid(acl, sidAt, end);
                    }
                    default -> {}   // of a kind not judged: unsafe() refuses it, whoever it is for
                }
            } catch (IllegalArgumentException e) {
                sid = null;
            }
            aces.add(new Ace(type, flags, mask, sid));
            at = end;
        }
        return aces;
    }

    // ---- the calls ----

    /**
     * What Windows says of {@code path}'s owner and DACL, through a handle opened to read them alone, not followed if a
     * link ({@link Native#openFolder}, which opens a file as well as a folder).
     *
     * @throws IOException when Windows can't say: {@link NoSuchFileException} for nothing there,
     *                     {@link AccessDeniedException} when this user may not read it
     */
    static Security security(Path path) throws IOException {
        Handles h = Native.handles();
        try (Handle handle = h.openFolder(path)) {
            return h.security(handle);
        }
    }

    /**
     * {@link Handles} as Windows has them, through the FFM API (restricted methods, as {@link AccountHome}'s calls
     * are). The folder is opened with {@code CreateFileW}; the file in it with {@code NtCreateFile}, whose
     * {@code RootDirectory} is the folder's handle, so the file is looked up in the folder that was judged, never by
     * its path again. Both for their metadata alone. The data is opened with {@code NtCreateFile} again, its
     * {@code RootDirectory} the file's metadata handle and its name empty: the same file, by no name. Windows' last
     * error is captured with each call ({@link Linker.Option#captureCallState}), as the JVM may change it between a
     * call and a {@code GetLastError} of its own. Windows on x64 and arm64 alone: pointers of 8 bytes.
     */
    private static final class Native implements Handles {
        private static volatile Native instance;

        /** The calls, linked on first use. */
        static Native handles() throws IOException {
            Native n = instance;
            if (n == null) {
                try {
                    instance = n = new Native();
                } catch (RuntimeException e) {   // denied native access, or no kernel32: not a refusal of the file
                    String why = e instanceof IllegalCallerException ? AccountHome.denied(Runtime.version().feature())
                            : e.getMessage() == null ? e.toString() : e.getMessage();
                    throw new IOException("Windows can't be asked who owns it: " + why, e);
                }
            }
            return n;
        }

        private static final StructLayout CALL_STATE = Linker.Option.captureStateLayout();

        // access rights, share modes and flags (winnt.h, fileapi.h, winternl.h)
        private static final int READ_CONTROL = 0x20000, FILE_READ_ATTRIBUTES = 0x80, SYNCHRONIZE = 0x100000,
                FILE_GENERIC_READ = 0x120089;   // FILE_READ_DATA, _ATTRIBUTES, _EA, READ_CONTROL, SYNCHRONIZE
        private static final int FILE_SHARE_READ = 0x1, FILE_SHARE_WRITE = 0x2, FILE_SHARE_DELETE = 0x4;
        private static final int OPEN_EXISTING = 3, FILE_FLAG_BACKUP_SEMANTICS = 0x02000000,
                FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000;
        private static final int FILE_OPEN = 1, FILE_SYNCHRONOUS_IO_NONALERT = 0x20, FILE_NON_DIRECTORY_FILE = 0x40,
                FILE_COMPLETE_IF_OPLOCKED = 0x100, FILE_OPEN_REPARSE_POINT = 0x00200000, OBJ_CASE_INSENSITIVE = 0x40;
        /** {@code FILE_INFO_BY_HANDLE_CLASS}: {@code FileBasicInfo}, {@code FileStandardInfo}, {@code FileIdInfo}. */
        private static final int FILE_BASIC_INFO = 0, FILE_STANDARD_INFO = 1, FILE_ID_INFO = 18;
        /** {@code SE_FILE_OBJECT}, of {@code SE_OBJECT_TYPE}. */
        private static final int SE_FILE_OBJECT = 1;
        /** {@code OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION}. */
        private static final int OWNER_AND_DACL = 0x1 | 0x4;
        /** {@code THREAD_TERMINATE}: what {@code CancelSynchronousIo} needs of a thread's handle. */
        private static final int THREAD_TERMINATE = 0x1;
        private static final int ERROR_FILE_NOT_FOUND = 2, ERROR_PATH_NOT_FOUND = 3, ERROR_ACCESS_DENIED = 5,
                ERROR_SHARING_VIOLATION = 32, ERROR_LOCK_VIOLATION = 33, ERROR_OPERATION_ABORTED = 995;
        private static final int STATUS_OPLOCK_BREAK_IN_PROGRESS = 0x108, STATUS_ACCESS_DENIED = 0xC0000022,
                STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034, STATUS_OBJECT_PATH_NOT_FOUND = 0xC000003A,
                STATUS_SHARING_VIOLATION = 0xC0000043, STATUS_FILE_LOCK_CONFLICT = 0xC0000054,
                STATUS_LOCK_NOT_GRANTED = 0xC0000055, STATUS_DELETE_PENDING = 0xC0000056,
                STATUS_CANCELLED = 0xC0000120;

        private final MethodHandle createFile, ntCreateFile, getInfo, getSecurity, readFile, closeHandle, localFree,
                currentThreadId, openThread, cancelSynchronousIo;
        private final java.lang.invoke.VarHandle lastError;

        private Native() {
            Linker linker = Linker.nativeLinker();
            Arena global = Arena.global();
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", global),
                    advapi32 = SymbolLookup.libraryLookup("advapi32", global),
                    ntdll = SymbolLookup.libraryLookup("ntdll", global);
            Linker.Option lastErrorCaptured = Linker.Option.captureCallState("GetLastError");
            lastError = CALL_STATE.varHandle(MemoryLayout.PathElement.groupElement("GetLastError"));
            // HANDLE CreateFileW(LPCWSTR lpFileName, DWORD dwDesiredAccess, DWORD dwShareMode,
            //         LPSECURITY_ATTRIBUTES lpSecurityAttributes, DWORD dwCreationDisposition,
            //         DWORD dwFlagsAndAttributes, HANDLE hTemplateFile)
            createFile = linker.downcallHandle(find(kernel32, "CreateFileW"), FunctionDescriptor.of(ADDRESS, ADDRESS,
                    JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS), lastErrorCaptured);
            // NTSTATUS NtCreateFile(PHANDLE FileHandle, ACCESS_MASK DesiredAccess, POBJECT_ATTRIBUTES ObjectAttributes,
            //         PIO_STATUS_BLOCK IoStatusBlock, PLARGE_INTEGER AllocationSize, ULONG FileAttributes,
            //         ULONG ShareAccess, ULONG CreateDisposition, ULONG CreateOptions, PVOID EaBuffer, ULONG EaLength)
            ntCreateFile = linker.downcallHandle(find(ntdll, "NtCreateFile"), FunctionDescriptor.of(JAVA_INT, ADDRESS,
                    JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
            // BOOL GetFileInformationByHandleEx(HANDLE hFile, FILE_INFO_BY_HANDLE_CLASS FileInformationClass,
            //         LPVOID lpFileInformation, DWORD dwBufferSize)
            getInfo = linker.downcallHandle(find(kernel32, "GetFileInformationByHandleEx"),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT), lastErrorCaptured);
            // DWORD GetSecurityInfo(HANDLE handle, SE_OBJECT_TYPE ObjectType, SECURITY_INFORMATION SecurityInfo,
            //         PSID *ppsidOwner, PSID *ppsidGroup, PACL *ppDacl, PACL *ppSacl,
            //         PSECURITY_DESCRIPTOR *ppSecurityDescriptor): returns its error, rather than setting the last one
            getSecurity = linker.downcallHandle(find(advapi32, "GetSecurityInfo"), FunctionDescriptor.of(JAVA_INT,
                    ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
            // BOOL ReadFile(HANDLE hFile, LPVOID lpBuffer, DWORD nNumberOfBytesToRead, LPDWORD lpNumberOfBytesRead,
            //         LPOVERLAPPED lpOverlapped)
            readFile = linker.downcallHandle(find(kernel32, "ReadFile"), FunctionDescriptor.of(JAVA_INT, ADDRESS,
                    ADDRESS, JAVA_INT, ADDRESS, ADDRESS), lastErrorCaptured);
            // BOOL CloseHandle(HANDLE hObject)
            closeHandle = linker.downcallHandle(find(kernel32, "CloseHandle"), FunctionDescriptor.of(JAVA_INT, ADDRESS),
                    lastErrorCaptured);
            // HLOCAL LocalFree(HLOCAL hMem)
            localFree = linker.downcallHandle(find(kernel32, "LocalFree"), FunctionDescriptor.of(ADDRESS, ADDRESS));
            // DWORD GetCurrentThreadId(void)
            currentThreadId = linker.downcallHandle(find(kernel32, "GetCurrentThreadId"), FunctionDescriptor.of(JAVA_INT));
            // HANDLE OpenThread(DWORD dwDesiredAccess, BOOL bInheritHandle, DWORD dwThreadId)
            openThread = linker.downcallHandle(find(kernel32, "OpenThread"), FunctionDescriptor.of(ADDRESS, JAVA_INT,
                    JAVA_INT, JAVA_INT), lastErrorCaptured);
            // BOOL CancelSynchronousIo(HANDLE hThread)
            cancelSynchronousIo = linker.downcallHandle(find(kernel32, "CancelSynchronousIo"),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS));
        }

        private static MemorySegment find(SymbolLookup library, String name) {
            return library.find(name).orElseThrow(() -> new IllegalStateException("no " + name));
        }

        /** An open handle: its address, and what it says of what it holds. */
        private record Open(Native natives, MemorySegment address, Info info) implements Handle {
            @Override
            public void close() throws IOException { natives.close(address); }
        }

        private int lastError(MemorySegment state) { return (int) lastError.get(state, 0L); }

        /**
         * {@code CreateFileW}: to read its owner and DACL ({@code READ_CONTROL}) and attributes, not followed if a link
         * ({@code FILE_FLAG_OPEN_REPARSE_POINT}), a folder too ({@code FILE_FLAG_BACKUP_SEMANTICS}). Shared for
         * everything: no right to its data is asked, so no share mode is checked.
         */
        @Override
        public Handle openFolder(Path folder) throws IOException {
            MemorySegment h;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                h = (MemorySegment) createFile.invokeExact(state, a.allocateFrom(folder.toString(),
                                StandardCharsets.UTF_16LE), READ_CONTROL | FILE_READ_ATTRIBUTES,
                        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, MemorySegment.NULL, OPEN_EXISTING,
                        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, MemorySegment.NULL);
                if (h.address() == -1L) throw failure(lastError(state), folder.toString(), "CreateFileW");   // INVALID_HANDLE_VALUE
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
            return opened(h);
        }

        /**
         * {@code NtCreateFile}, {@code RootDirectory} the folder's handle and {@code ObjectName} the file's name in it,
         * for its metadata alone ({@code READ_CONTROL | FILE_READ_ATTRIBUTES | SYNCHRONIZE}), which neither a share
         * mode nor a byte lock can block; shared for everything; not followed if a link; and
         * {@code FILE_COMPLETE_IF_OPLOCKED}, so that an oplock's break is never waited for.
         */
        @Override
        public Handle openEntry(Handle folder, String name) throws IOException {
            return opened(create(((Open) folder).address(), name, READ_CONTROL | FILE_READ_ATTRIBUTES | SYNCHRONIZE,
                    FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                    FILE_SYNCHRONOUS_IO_NONALERT | FILE_OPEN_REPARSE_POINT | FILE_COMPLETE_IF_OPLOCKED, true,
                    name + " in its folder"));
        }

        /**
         * {@code NtCreateFile}, {@code RootDirectory} the file's metadata handle and {@code ObjectName} empty: the same
         * file opened again, by no name, as {@code ReOpenFile} does, to read ({@code FILE_GENERIC_READ}), shared for
         * reading only, so that no one writes it while it is read. {@code FILE_COMPLETE_IF_OPLOCKED}: an oplock being
         * broken ({@code STATUS_OPLOCK_BREAK_IN_PROGRESS}) is held, tried again, never waited for. Its file ID is
         * checked against the metadata handle's.
         */
        @Override
        public Handle reopen(Handle entry) throws IOException {
            Handle data = opened(create(((Open) entry).address(), "", FILE_GENERIC_READ, FILE_SHARE_READ,
                    FILE_SYNCHRONOUS_IO_NONALERT | FILE_NON_DIRECTORY_FILE | FILE_OPEN_REPARSE_POINT
                            | FILE_COMPLETE_IF_OPLOCKED, false, "the file"));
            if (!data.info().id().equals(entry.info().id())) {
                data.close();
                throw new IOException("the file opened again by its handle isn't the one examined");
            }
            return data;
        }

        /**
         * {@code NtCreateFile} of {@code name} relative to {@code root}; an oplock's break in progress is taken as
         * success when {@code oplockOk}, else as held, its handle closed.
         */
        private MemorySegment create(MemorySegment root, String name, int access, int share, int options,
                boolean oplockOk, String what) throws IOException {
            try (Arena a = Arena.ofConfined()) {
                // the name, and a terminator for an empty one so that Buffer is never NULL
                MemorySegment buffer = a.allocateFrom(name, StandardCharsets.UTF_16LE);
                // UNICODE_STRING: Length, MaximumLength (USHORTs, in bytes, no terminator), Buffer (at 8)
                MemorySegment unicode = a.allocate(16, 8);
                unicode.set(JAVA_SHORT, 0, (short) (name.length() * 2));
                unicode.set(JAVA_SHORT, 2, (short) (name.length() * 2));
                unicode.set(ADDRESS, 8, buffer);
                // OBJECT_ATTRIBUTES: Length (ULONG), RootDirectory (at 8), ObjectName (16), Attributes (ULONG at 24),
                // SecurityDescriptor (32), SecurityQualityOfService (40); 48 bytes
                MemorySegment attributes = a.allocate(48, 8);
                attributes.set(JAVA_INT, 0, 48);
                attributes.set(ADDRESS, 8, root);
                attributes.set(ADDRESS, 16, unicode);
                attributes.set(JAVA_INT, 24, name.isEmpty() ? 0 : OBJ_CASE_INSENSITIVE);
                MemorySegment handle = a.allocate(ADDRESS), ioStatus = a.allocate(16, 8);
                int status = (int) ntCreateFile.invokeExact(handle, access, attributes, ioStatus, MemorySegment.NULL, 0,
                        share, FILE_OPEN, options, MemorySegment.NULL, 0);
                switch (status) {
                    case 0 -> {}
                    case STATUS_OPLOCK_BREAK_IN_PROGRESS -> {
                        if (!oplockOk) {
                            close(handle.get(ADDRESS, 0));
                            throw new Held(what);
                        }
                    }
                    case STATUS_OBJECT_NAME_NOT_FOUND, STATUS_OBJECT_PATH_NOT_FOUND, STATUS_DELETE_PENDING ->
                            throw new NoSuchFileException(what);
                    case STATUS_ACCESS_DENIED -> throw new AccessDeniedException(what);
                    case STATUS_SHARING_VIOLATION, STATUS_FILE_LOCK_CONFLICT, STATUS_LOCK_NOT_GRANTED,
                            STATUS_CANCELLED -> throw new Held(what);
                    default -> throw new IOException("NtCreateFile failed for " + what + " with status 0x"
                            + Integer.toHexString(status));
                }
                return handle.get(ADDRESS, 0);
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * {@code h}, with what {@code GetFileInformationByHandleEx} says of it: {@code FileBasicInfo} (attributes,
         * change time), {@code FileStandardInfo} (links, size), {@code FileIdInfo} (volume and file ID). Closed if
         * they fail.
         */
        private Handle opened(MemorySegment h) throws IOException {
            boolean taken = false;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                // FILE_BASIC_INFO: CreationTime, LastAccessTime, LastWriteTime, ChangeTime (LARGE_INTEGERs),
                // FileAttributes (DWORD at 32); 40 bytes
                MemorySegment basic = a.allocate(40, 8);
                if ((int) getInfo.invokeExact(state, h, FILE_BASIC_INFO, basic, 40) == 0)
                    throw failure(lastError(state), "an open handle", "GetFileInformationByHandleEx");
                // FILE_STANDARD_INFO: AllocationSize, EndOfFile (LARGE_INTEGERs), NumberOfLinks (DWORD at 16),
                // DeletePending, Directory (BOOLEANs); 24 bytes
                MemorySegment standard = a.allocate(24, 8);
                if ((int) getInfo.invokeExact(state, h, FILE_STANDARD_INFO, standard, 24) == 0)
                    throw failure(lastError(state), "an open handle", "GetFileInformationByHandleEx");
                // FILE_ID_INFO: VolumeSerialNumber (ULONGLONG), FileId (FILE_ID_128, 16 bytes at 8); 24 bytes
                MemorySegment id = a.allocate(24, 8);
                if ((int) getInfo.invokeExact(state, h, FILE_ID_INFO, id, 24) == 0)
                    throw failure(lastError(state), "an open handle", "GetFileInformationByHandleEx");
                Info info = new Info(basic.get(JAVA_INT, 32), standard.get(JAVA_INT, 16),
                        HexFormat.of().formatHex(id.toArray(JAVA_BYTE)), basic.get(JAVA_LONG, 24),
                        standard.get(JAVA_LONG, 8));
                Handle opened = new Open(this, h, info);
                taken = true;
                return opened;
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            } finally {
                if (!taken) {
                    try {
                        close(h);
                    } catch (IOException ignored) {   // the failure that got here is the one to say
                    }
                }
            }
        }

        /**
         * {@code GetSecurityInfo} on the handle: its owner and DACL, and their bytes. The security descriptor it
         * returns, which the owner and DACL point into, is freed with {@code LocalFree} once they are copied.
         */
        @Override
        public Security security(Handle handle) throws IOException {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment owner = a.allocate(ADDRESS), dacl = a.allocate(ADDRESS), descriptor = a.allocate(ADDRESS);
                int err = (int) getSecurity.invokeExact(((Open) handle).address(), SE_FILE_OBJECT, OWNER_AND_DACL, owner,
                        MemorySegment.NULL, dacl, MemorySegment.NULL, descriptor);
                MemorySegment sd = descriptor.get(ADDRESS, 0);
                try {
                    if (err != 0) throw failure(err, "an open handle", "GetSecurityInfo");
                    MemorySegment o = owner.get(ADDRESS, 0), d = dacl.get(ADDRESS, 0);
                    String ownerSid = null;
                    byte[] sidBytes = new byte[0], daclBytes = new byte[0];
                    if (!o.equals(MemorySegment.NULL)) {
                        sidBytes = o.reinterpret(sidLength(o.reinterpret(8).get(JAVA_BYTE, 1))).toArray(JAVA_BYTE);
                        ownerSid = sid(sidBytes, 0, sidBytes.length);
                    }
                    List<Ace> aces = null;
                    if (!d.equals(MemorySegment.NULL)) {
                        daclBytes = d.reinterpret(Short.toUnsignedInt(d.reinterpret(8).get(JAVA_SHORT, 2))).toArray(JAVA_BYTE);
                        aces = aces(daclBytes);
                    }
                    ByteBuffer bytes = ByteBuffer.allocate(10 + sidBytes.length + daclBytes.length);
                    bytes.put((byte) (o.equals(MemorySegment.NULL) ? 0 : 1)).putInt(sidBytes.length).put(sidBytes)
                            .put((byte) (d.equals(MemorySegment.NULL) ? 0 : 1)).putInt(daclBytes.length).put(daclBytes);
                    return new Security(ownerSid, aces, bytes.array());
                } finally {
                    if (!sd.equals(MemorySegment.NULL)) {
                        MemorySegment ignored = (MemorySegment) localFree.invokeExact(sd);
                    }
                }
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        /** {@code ReadFile} from the start, until the file ends or {@code max} bytes and one more are read. */
        @Override
        public byte[] read(Handle handle, int max) throws IOException {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE), buffer = a.allocate(max + 1L), count = a.allocate(JAVA_INT);
                int total = 0;
                while (total <= max) {
                    int ok = (int) readFile.invokeExact(state, ((Open) handle).address(), buffer.asSlice(total),
                            max + 1 - total, count, MemorySegment.NULL);
                    if (ok == 0) throw failure(lastError(state), "the file", "ReadFile");
                    int n = count.get(JAVA_INT, 0);
                    if (n == 0) break;
                    total += n;
                }
                return buffer.asSlice(0, total).toArray(JAVA_BYTE);
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * This thread's handle, from {@code OpenThread(THREAD_TERMINATE, FALSE, GetCurrentThreadId())}: a real handle,
         * which keeps its thread ID from being reused until it is closed, for another thread's
         * {@code CancelSynchronousIo}.
         */
        @Override
        public Canceller canceller() throws IOException {
            MemorySegment thread;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int id = (int) currentThreadId.invokeExact();
                thread = (MemorySegment) openThread.invokeExact(state, THREAD_TERMINATE, 0, id);
                if (thread.equals(MemorySegment.NULL)) throw failure(lastError(state), "this thread", "OpenThread");
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
            return new Canceller() {
                @Override public void cancel() {
                    try {
                        int ignored = (int) cancelSynchronousIo.invokeExact(thread);   // none pending: ERROR_NOT_FOUND
                    } catch (Throwable e) {
                        throw new IllegalStateException(e);
                    }
                }

                @Override public void close() {
                    try {
                        Native.this.close(thread);
                    } catch (IOException ignored) {   // nothing to do about it
                    }
                }
            };
        }

        private void close(MemorySegment h) throws IOException {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                if ((int) closeHandle.invokeExact(state, h) == 0)
                    throw failure(lastError(state), "a handle", "CloseHandle");
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        /** Windows' error {@code err} from {@code call} on {@code what}, as an exception {@link #read} tells apart. */
        private static IOException failure(int err, String what, String call) {
            return switch (err) {
                case ERROR_FILE_NOT_FOUND, ERROR_PATH_NOT_FOUND -> new NoSuchFileException(what);
                case ERROR_ACCESS_DENIED -> new AccessDeniedException(what);
                case ERROR_SHARING_VIOLATION, ERROR_LOCK_VIOLATION, ERROR_OPERATION_ABORTED -> new Held(what);
                default -> new IOException(call + " failed for " + what + " with error " + err);
            };
        }
    }

    /**
     * The machine's {@code ProgramData} folder, where its machine-wide files go: from
     * {@code SHGetKnownFolderPath(FOLDERID_ProgramData)}, never from {@code %ProgramData%}, which whoever starts the
     * JVM sets as it likes.
     *
     * @throws IllegalStateException when Windows can't give it
     */
    public static Path programData() {
        try {
            return Path.of(AccountHome.Windows.knownFolder(AccountHome.Windows.PROGRAM_DATA));
        } catch (RuntimeException e) {
            String why = e instanceof IllegalCallerException ? AccountHome.denied(Runtime.version().feature())
                    : e.getMessage() == null ? e.toString() : e.getMessage();
            throw new IllegalStateException("can't find the machine's ProgramData folder from the OS: " + why, e);
        }
    }
}
