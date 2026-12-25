package org.fornax4j.api.internal;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

import java.io.IOException;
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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether a machine-wide file on Windows is an administrator's word (#1269), as {@link StrictModes} decides it on
 * POSIX: the file, and the folder it is in, are owned by an administrator or the system, and no one else may write
 * either. Whoever else could would decide, for every account, what the file says. Checked by well-known SID, never by
 * name, as Windows names these accounts in the machine's language. The file's keys bind every account's shared server,
 * so an administrator's word is never dropped quietly. What follows when they aren't ({@link #decide}):
 * <ul>
 *   <li>the folder's owner is someone else, and the file isn't an administrator's (or isn't there, or can't be
 *       examined): another account made the folder, which any user can, as {@code %ProgramData%} lets them make a
 *       folder in it. It is skipped ({@link TrustedFile.Skipped}), with a warning, and nothing in it is used: refusing
 *       it would let any user stop every account's shared server;</li>
 *   <li>the folder's owner is someone else, and the file an administrator's: refused. An administrator meant to set
 *       the machine's config, but whoever owns the folder could swap the file;</li>
 *   <li>the folder's owner right, but anything else wrong (an ACL that lets someone else write, the file's owner):
 *       an administrator's own mistake, refused, as on POSIX. Its fix is to delete what is wrong and make it again,
 *       never an {@code icacls} that sets the ACL right: whoever could write may hold a handle opened before, and
 *       Windows checks access only when a handle is opened. A delete with such a handle open fails, saying so, or
 *       leaves the handle on what was deleted;</li>
 *   <li>the file right but held open, or locked, by another program, which any user who can read it can do: tried
 *       again for about two seconds, then refused ({@link #HELD}).</li>
 * </ul>
 * The rules:
 * <ul>
 *   <li>owned by {@code BUILTIN\Administrators} ({@value #ADMINISTRATORS}), {@code LocalSystem} ({@value #SYSTEM}) or
 *       {@code TrustedInstaller} ({@value #TRUSTED_INSTALLER});</li>
 *   <li>no access-allowed rule of its DACL that applies to it (one marked inherit-only, such as {@code CREATOR OWNER}'s
 *       for what is made in a folder, doesn't) gives anyone but those three a right that writes: to change the data
 *       ({@code FILE_WRITE_DATA}, {@code FILE_APPEND_DATA}, which on a folder are adding a file or a folder), to delete
 *       or rename it ({@code DELETE}), to change its ACL or owner ({@code WRITE_DAC}, {@code WRITE_OWNER}),
 *       {@code GENERIC_WRITE} or {@code GENERIC_ALL}; nor, on the folder, {@code FILE_DELETE_CHILD}, which deletes or
 *       renames what is in it, or {@code FILE_WRITE_ATTRIBUTES}, which lets them make it a reparse point, a link to a
 *       folder of theirs. Deny rules are passed over rather than weighed: a grant is refused even where a deny
 *       before it would stop it, so the check never depends on their order;</li>
 *   <li>a DACL at all: none (a NULL DACL) lets everyone do anything.</li>
 * </ul>
 * Only the file's own folder is checked, not the ones above it: {@code %ProgramData%} lets any user make a folder in
 * it, but not delete or rename one that isn't theirs, so a folder an administrator made stays where it is.
 *
 * <p>The folder and the file are each opened once, and judged and read through that handle ({@link #read}): the file
 * opened relative to the folder's handle, so what is judged is what is read, whatever is renamed, deleted or swapped
 * meanwhile. The owners and DACLs come from {@code GetSecurityInfo} on those handles, through the FFM API (restricted
 * methods, as {@link AccountHome}'s calls are); what they say is decided by {@link #decide}, plain Java over
 * {@link Security}, so that the rules, and the order of the calls ({@link Handles}), are tested on any OS.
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

    private static final Set<String> TRUSTED = Set.of(ADMINISTRATORS, SYSTEM, TRUSTED_INSTALLER);

    /** Names for the well-known SIDs a refusal is likely to meet, in English: the SID is given with each, and decides. */
    private static final Map<String, String> NAMES = Map.of(ADMINISTRATORS, "Administrators", SYSTEM, "SYSTEM",
            TRUSTED_INSTALLER, "TrustedInstaller", USERS, "Users", "S-1-5-11", "Authenticated Users", "S-1-1-0",
            "Everyone", "S-1-5-4", "INTERACTIVE", "S-1-3-0", "CREATOR OWNER", "S-1-3-4", "OWNER RIGHTS");

    // ACE types (winnt.h): the allow ones are checked, the deny ones passed over, any other refused
    static final int ACCESS_ALLOWED = 0x0, ACCESS_DENIED = 0x1, ACCESS_ALLOWED_OBJECT = 0x5,
            ACCESS_DENIED_OBJECT = 0x6, ACCESS_ALLOWED_CALLBACK = 0x9, ACCESS_DENIED_CALLBACK = 0xA,
            ACCESS_ALLOWED_CALLBACK_OBJECT = 0xB, ACCESS_DENIED_CALLBACK_OBJECT = 0xC;

    // ACE flags
    static final int INHERIT_ONLY = 0x08, INHERITED = 0x10;

    // access rights (winnt.h): FILE_WRITE_DATA is FILE_ADD_FILE on a folder, FILE_APPEND_DATA FILE_ADD_SUBDIRECTORY
    static final int FILE_WRITE_DATA = 0x2, FILE_APPEND_DATA = 0x4, FILE_DELETE_CHILD = 0x40,
            FILE_WRITE_ATTRIBUTES = 0x100, DELETE = 0x10000, WRITE_DAC = 0x40000, WRITE_OWNER = 0x80000,
            GENERIC_ALL = 0x10000000, GENERIC_WRITE = 0x40000000;

    private static final int WRITES = FILE_WRITE_DATA | FILE_APPEND_DATA | DELETE | WRITE_DAC | WRITE_OWNER | GENERIC_ALL
            | GENERIC_WRITE;

    /**
     * What writes a folder besides {@link #WRITES}: {@code FILE_DELETE_CHILD}, deleting or renaming what is in it, and
     * {@code FILE_WRITE_ATTRIBUTES}, with which its reparse point can be set, making it a link to a folder of theirs.
     */
    private static final int FOLDER_WRITES = WRITES | FILE_DELETE_CHILD | FILE_WRITE_ATTRIBUTES;

    /** Where the docs say how an administrator makes the folder. */
    static final String DOCS = "https://fornax4j.org/docs/guides/shared-server-config/#on-windows";

    /**
     * One rule of a DACL, as Windows has it.
     *
     * @param type  its {@code AceType}: {@link #ACCESS_ALLOWED}, {@link #ACCESS_DENIED} and the rest
     * @param flags its {@code AceFlags}: {@link #INHERIT_ONLY}, {@link #INHERITED} and the rest
     * @param mask  the rights it gives or takes
     * @param sid   whom it is for, as {@code S-1-...}
     */
    public record Ace(int type, int flags, int mask, String sid) {}

    /**
     * What Windows says of a file or folder: its owner, and its DACL's rules in order.
     *
     * @param owner its owner's SID, {@code S-1-...}; null when it has none
     * @param dacl  its DACL's rules; null for a NULL DACL, which lets everyone do anything
     */
    public record Security(String owner, List<Ace> dacl) {
        public Security { dacl = dacl == null ? null : List.copyOf(dacl); }
    }

    /**
     * What to do with a machine's file on Windows ({@link #decide}).
     *
     * @param read whether it is read: its owners and ACLs are right
     * @param why  when it isn't, why, as a phrase after the file's name: for a skip, who made what, that nothing in it
     *             is used, and the fix; for a refusal, what is wrong and the fix
     * @param skip whether, not read, it is skipped (another account made its folder, and nothing in it shows an
     *             administrator's word) rather than refused
     */
    public record Outcome(boolean read, String why, boolean skip) {
        static final Outcome READ = new Outcome(true, null, false);

        static Outcome skip(String why) { return new Outcome(false, why, true); }

        static Outcome refuse(String why) { return new Outcome(false, why, false); }
    }

    /**
     * The content of {@code file}, a full path, at most {@code max} bytes and one more (so that a longer one shows),
     * once it and its folder are taken as the machine's; null when there is no file. Checked and read through one
     * handle each ({@link Handles}), so that what is judged is what is read:
     * <ol>
     *   <li>the folder is opened, not followed if a link, and kept open to the end. A link or junction there is
     *       skipped; nothing, or something that isn't a folder, is no config;</li>
     *   <li>its owner and DACL come from that handle. Unreadable: skipped;</li>
     *   <li>the file is opened relative to that handle, by its name in it, never by its path again, so it is in the
     *       folder that was judged whatever is renamed meanwhile. Not followed if a link, and shared for reading only,
     *       so that no one writes it while it is read;</li>
     *   <li>its owner and DACL come from that handle, and {@link #decide} decides from the two;</li>
     *   <li>when it is read, its content comes from the same handle.</li>
     * </ol>
     * In a folder another account owns, any failure with what is in it (gone, kept from this user, held open, not a
     * regular file, a hard link to a file elsewhere) is a skip: it showed nothing of an administrator's. In an
     * administrator's folder only an administrator can add to, a file held open or locked by another program, which any
     * user who can read it can do, is tried again for about two seconds, then refused ({@link #HELD}), never skipped:
     * the file's keys bind every account's shared server, so a skip would let any user drop them.
     *
     * @param could what someone else who could write it could then do, as "move the shared server's data and models"
     * @throws TrustedFile.Skipped      when another account made its folder, and the file isn't an administrator's: why,
     *                                  who, and the fix
     * @throws IllegalArgumentException when it isn't taken: why, and the fix, as a phrase after the file's name
     * @throws IOException when Windows can't say who owns it
     */
    static byte[] read(Path file, String could, int max) throws IOException {
        return read(file.toAbsolutePath(), could, max, Native.handles(), Thread::sleep);
    }

    /** How long to wait before each try again, in milliseconds, for a file held open: about two seconds in all. */
    static final long[] RETRIES = {100, 200, 300, 600, 800};

    /** What a refusal says, after the file's name, of a file still held open or locked after {@link #RETRIES}. */
    static final String HELD = "is held open, or locked, by another program, so it couldn't be read: only a shared "
            + "server starting while it is held is affected; try again, or have an administrator find what holds it";

    /** Waits, between tries of a file held open; another in tests. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** {@link #read(Path, String, int)} of {@code at}, a full path, through {@code handles}, waiting with {@code sleeper}. */
    static byte[] read(Path at, String could, int max, Handles handles, Sleeper sleeper) throws IOException {
        for (int i = 0; ; i++) {
            try {
                return once(at, could, max, handles);
            } catch (Held e) {
                if (i == RETRIES.length) throw new IllegalArgumentException(HELD);
                try {
                    sleeper.sleep(RETRIES[i]);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException("interrupted while waiting for " + at + " to be let go");
                }
            }
        }
    }

    /** {@code FILE_ATTRIBUTE_DIRECTORY}, {@code FILE_ATTRIBUTE_REPARSE_POINT}. */
    static final int DIRECTORY = 0x10, REPARSE_POINT = 0x400;

    /** One try of {@link #read(Path, String, int, Handles, Sleeper)}. */
    private static byte[] once(Path at, String could, int max, Handles h) throws IOException {
        Path folder = at.getParent();
        Handle dir;
        try {
            dir = h.openFolder(folder);
        } catch (NoSuchFileException e) {
            return null;
        } catch (AccessDeniedException e) {   // the docs' folder lets Users read it: this one isn't that
            throw new TrustedFile.Skipped(decide(folder, null, at, null, could).why());
        }
        try (dir) {
            // a link or junction: its owner says nothing of where it leads, and any user could have made it
            if ((dir.attributes() & REPARSE_POINT) != 0)
                throw new TrustedFile.Skipped("is skipped: its folder, " + folder + ", is a link or junction, not a "
                        + "folder of its own, which another account could have made" + NOT_USED + fix(folder));
            if ((dir.attributes() & DIRECTORY) == 0) return null;
            Security folderSecurity;
            try {
                folderSecurity = h.security(dir);
            } catch (AccessDeniedException e) {
                folderSecurity = null;
            }
            if (folderSecurity == null) throw new TrustedFile.Skipped(decide(folder, null, at, null, could).why());
            boolean owned = owned(folderSecurity), right = owned && unsafe(folder, true, folderSecurity, could) == null;
            Handle file;
            try {
                file = h.openEntry(dir, at.getFileName().toString());
            } catch (NoSuchFileException e) {
                if (owned) return null;   // no file in an administrator's folder: no config
                return outcome(decide(folder, folderSecurity, at, null, could));   // a skip
            } catch (IOException e) {
                // in an administrator's right folder, what is there is theirs: held open is tried again, then refused
                if (right && !(e instanceof AccessDeniedException)) throw e;
                // kept from this user: refused there; elsewhere decided by the folder: its ACL, or another's folder
                return outcome(decide(folder, folderSecurity, at, null, could));
            }
            try (file) {
                Security fileSecurity = null;
                // a folder, a link, or a hard link a folder's maker could make to an administrator's file elsewhere
                boolean regular = (file.attributes() & (DIRECTORY | REPARSE_POINT)) == 0 && (right || file.links() == 1);
                if (regular) {
                    try {
                        fileSecurity = h.security(file);
                    } catch (IOException e) {
                        if (right && !(e instanceof AccessDeniedException)) throw e;
                    }
                }
                outcome(decide(folder, folderSecurity, at, fileSecurity, could));
                return h.read(file, max);
            }
        }
    }

    /** Nothing when {@code o} reads; else what it says, thrown: a skip, or a refusal. */
    private static byte[] outcome(Outcome o) {
        if (o.read()) return null;
        if (o.skip()) throw new TrustedFile.Skipped(o.why());
        throw new IllegalArgumentException(o.why());
    }

    /** A file or folder held open, as Windows opened it: what it is, and closed once done. */
    interface Handle extends AutoCloseable {
        /** Its {@code FileAttributes}: {@link #DIRECTORY}, {@link #REPARSE_POINT} and the rest. */
        int attributes();

        /** How many names it has: more than one for a hard link. */
        int links();

        @Override
        void close() throws IOException;
    }

    /**
     * What {@link #read} asks of Windows, in order; another in tests, so that its order and outcomes are tested on any
     * OS. Each throws {@link NoSuchFileException} for nothing there, {@link AccessDeniedException} when this user may
     * not, and {@link Held} when another program holds the file open, or locked, so that it can't be opened or read.
     */
    interface Handles {
        /** {@code folder}, opened to read its owner and DACL, not followed if a link. */
        Handle openFolder(Path folder) throws IOException;

        /** {@code name} in {@code folder}, opened by that handle, to read, shared for reading only, not followed if a link. */
        Handle openEntry(Handle folder, String name) throws IOException;

        /** The owner and DACL of what {@code handle} holds. */
        Security security(Handle handle) throws IOException;

        /** At most {@code max} bytes and one more, from the start of what {@code handle} holds. */
        byte[] read(Handle handle, int max) throws IOException;
    }

    /** A file another program holds open with no sharing, or a range of it locked: it can't be opened or read now. */
    static final class Held extends IOException {
        private static final long serialVersionUID = 1L;

        Held(String what) { super(what + " is held open or locked by another program"); }
    }

    private static boolean owned(Security s) { return s != null && s.owner() != null && TRUSTED.contains(s.owner()); }

    /** What a skip says after who made what: that nothing is used, and the start of its fix. */
    private static final String NOT_USED = ", so nothing in it is used: the shared server runs as if there were no "
            + "machine's config";

    /**
     * The fix a skip, or a refusal for the folder, names: an administrator deletes {@code folder} and makes it again as
     * the docs say. Never an {@code icacls} that sets its owner and ACL right: whoever could write it, or add to it, may
     * hold a handle opened before, to it or to a file in it, and Windows checks access only when a handle is opened, so
     * they could still write the file that would then be read. A delete with such a handle open fails, saying so, or
     * leaves the handle on what was deleted, never on what is made again.
     */
    private static String fix(Path folder) {
        return "; to fix it, an administrator should delete " + folder + " and re-create it as the docs say (" + DOCS
                + ")";
    }

    /**
     * The fix a refusal for the file alone names: an administrator deletes it and writes it again in its folder, which
     * gives it the folder's inherited ACL. Never {@code icacls}, as for {@link #fix(Path) the folder}.
     */
    private static String fix(Path file, Path folder) {
        return "; to fix it, an administrator should delete " + file + " and write it again in " + folder;
    }

    /**
     * What to do with the machine's file {@code file} in {@code folder}, from what Windows says of each, decided in
     * plain Java so that it is tested on any OS. The file's keys bind every account's shared server, so an
     * administrator's word is never dropped quietly: what shows one is read or refused, and only what shows none is
     * skipped. The folder is judged before what is in it:
     * <ol>
     *   <li>the folder's security unreadable ({@code folderSecurity} null): skipped. The docs' folder lets Users read
     *       it, so another account may have made it;</li>
     *   <li>the folder's owner isn't Administrators, SYSTEM or TrustedInstaller: another account made it, which any user
     *       can. With no file there, or one that isn't an administrator's, or one that couldn't be examined, nothing
     *       shows an administrator's word: skipped, with a warning naming who owns what and the fix, as a refusal would
     *       let one user stop every account's shared server;</li>
     *   <li>that folder, with a file an administrator owns in it: refused. An administrator meant to set the machine's
     *       config, but whoever owns the folder could swap the file for one of theirs;</li>
     *   <li>the folder's owner right, but its ACL lets someone else write ({@link #unsafe}): refused for the folder,
     *       whatever is in it: whoever else could add to the folder could have put it there;</li>
     *   <li>the folder right in both, and the file there but unexaminable ({@code fileSecurity} null): refused, as only
     *       an administrator could have put it there;</li>
     *   <li>the file's owner wrong, or its ACL letting someone else write: refused, as only an administrator could have
     *       let that be in a folder only they can add to;</li>
     *   <li>both right: read.</li>
     * </ol>
     * Every fix is to delete what is wrong and make it again ({@link #unsafe}).
     *
     * @param folderSecurity what Windows says of the folder; null when this user can't read it
     * @param fileSecurity   what Windows says of the file; null when there is none in a folder another account owns,
     *                       or it is there but couldn't be examined: it isn't a regular file, or its owner and ACL can't
     *                       be read by this user
     * @param could          what someone else who could write the file could then do
     */
    public static Outcome decide(Path folder, Security folderSecurity, Path file, Security fileSecurity, String could) {
        if (folderSecurity == null)
            return Outcome.skip("is skipped: who owns its folder, " + folder + ", can't be read by this user, as it "
                    + "could be if an administrator had made it as the docs say, so another account may have made it, or "
                    + "an administrator kept Users from reading it" + NOT_USED + fix(folder));
        if (!owned(folderSecurity)) {
            if (owned(fileSecurity))
                return Outcome.refuse("belongs to " + owner(fileSecurity) + ", but its folder, " + folder
                        + ", belongs to " + owner(folderSecurity) + ", not Administrators, SYSTEM or TrustedInstaller: "
                        + "an administrator meant to set the machine's config, but whoever owns the folder could swap "
                        + "the file for one of their own" + fix(folder));
            String why = fileSecurity == null
                    ? "is skipped, as another account made its folder, " + folder + ": the folder belongs to "
                            + owner(folderSecurity) + ", not Administrators, SYSTEM or TrustedInstaller"
                    : "is skipped, as another account made it: it belongs to " + owner(fileSecurity) + ", and its folder, "
                            + folder + ", to " + owner(folderSecurity) + ", not Administrators, SYSTEM or TrustedInstaller";
            return Outcome.skip(why + NOT_USED + fix(folder));
        }
        String why = unsafe(folder, true, folderSecurity, could);
        if (why != null) return Outcome.refuse(why);
        if (fileSecurity == null)
            return Outcome.refuse("isn't a regular file whose owner and access list this user can read, in a folder "
                    + "only an administrator can add to" + fix(file, folder));
        why = unsafe(file, false, fileSecurity, could);
        return why == null ? Outcome.READ : Outcome.refuse(why);
    }

    /** {@code security}'s owner as a warning names it: its SID, with its name when it is a well-known one. */
    private static String owner(Security security) {
        return security.owner() == null ? "no one" : name(security.owner());
    }

    /**
     * Why {@code security}, a file's or, when {@code folder}, its folder's, isn't the machine's; null when it is. As
     * {@link StrictModes#unsafeFile} and {@link StrictModes#unsafeDirectory} have it, a phrase after the file's name:
     * what is wrong, who could then do what, and the fix: for a folder, an administrator deletes it and makes it again
     * as the docs say; for a file, deletes it and writes it again in its folder. Never {@code icacls}: whoever could
     * write may hold a handle opened before the ACL was set right, and keep writing through it ({@link #fix(Path)}).
     *
     * @param path  the file or folder, named in the refusal and its fix
     * @param could what someone else who could write the file could then do
     */
    public static String unsafe(Path path, boolean folder, Security security, String could) {
        Rules r = rules(folder, security);
        if (r.owned() && !r.nullDacl() && r.writers().isEmpty() && r.unknownRule() == null) return null;
        String fix = folder ? fix(path) : fix(path, path.getParent());

        String what = folder ? "is in a folder, " + path + ", that " : "";
        String done = folder ? "could put a file of their own in its place" : "could " + could;
        if (!r.owned()) {
            String owner = owner(security);
            return what + "belongs to " + owner + ", not Administrators, SYSTEM or TrustedInstaller: "
                    + (security.owner() == null ? "anyone with the right to take it" : owner) + " " + done + fix;
        }
        if (r.nullDacl())
            return what + "has no access list (a NULL DACL), so anyone can write it: they " + done + fix;
        if (!r.writers().isEmpty()) {
            String who = String.join(", ", r.writers().stream().map(WindowsOwnership::name).toList());
            return folder ? what + who + " can write: they " + done + fix
                    : "can be written by " + who + ", who " + done + fix;
        }
        return what + "has an access rule of a type Fornax4j doesn't check (" + r.unknownRule() + "): someone else might "
                + done.replace("could ", "") + fix;
    }

    /**
     * What is wrong with {@code security}, a file's or, when {@code folder}, its folder's.
     *
     * @param owned       whether its owner is Administrators, SYSTEM or TrustedInstaller
     * @param nullDacl    whether it has no DACL
     * @param writers     whom its allow rules let write it, in order
     * @param unknownRule the first rule of a type not checked, as {@code 0x..}; null for none
     */
    private record Rules(boolean owned, boolean nullDacl, Set<String> writers, String unknownRule) {}

    private static Rules rules(boolean folder, Security security) {
        boolean nullDacl = security.dacl() == null;
        Set<String> writers = new LinkedHashSet<>();
        String unknownRule = null;
        if (!nullDacl) {
            int writes = folder ? FOLDER_WRITES : WRITES;
            for (Ace a : security.dacl()) {
                if ((a.flags() & INHERIT_ONLY) != 0) continue;   // for what is made in it, not for itself
                switch (a.type()) {
                    case ACCESS_DENIED, ACCESS_DENIED_OBJECT, ACCESS_DENIED_CALLBACK, ACCESS_DENIED_CALLBACK_OBJECT -> {}
                    case ACCESS_ALLOWED, ACCESS_ALLOWED_OBJECT, ACCESS_ALLOWED_CALLBACK, ACCESS_ALLOWED_CALLBACK_OBJECT -> {
                        if ((a.mask() & writes) != 0 && !TRUSTED.contains(a.sid())) writers.add(a.sid());
                    }
                    default -> { if (unknownRule == null) unknownRule = "0x" + Integer.toHexString(a.type()); }
                }
            }
        }
        return new Rules(owned(security), nullDacl, writers, unknownRule);
    }

    /** {@code sid} with its English name when it is a well-known one: "Users (S-1-5-32-545)". */
    static String name(String sid) {
        String n = NAMES.get(sid);
        return n == null ? sid : n + " (" + sid + ")";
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
            String sid = null;
            switch (type) {
                case ACCESS_ALLOWED, ACCESS_DENIED, ACCESS_ALLOWED_CALLBACK, ACCESS_DENIED_CALLBACK ->
                        sid = sid(acl, at + 8, end);
                case ACCESS_ALLOWED_OBJECT, ACCESS_DENIED_OBJECT, ACCESS_ALLOWED_CALLBACK_OBJECT,
                        ACCESS_DENIED_CALLBACK_OBJECT -> {
                    if (at + 12 > end) throw new IllegalArgumentException("an ACL whose rule " + i + " runs past its end");
                    int objectFlags = le.getInt(at + 8);
                    int sidAt = at + 12 + ((objectFlags & 1) != 0 ? 16 : 0) + ((objectFlags & 2) != 0 ? 16 : 0);
                    sid = sid(acl, sidAt, end);
                }
                default -> {}   // of a type not checked: unsafe() refuses it, whoever it is for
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
     * {@code RootDirectory} names the folder's handle, so the file is looked up in the folder that was judged, never by
     * its path again: a folder renamed, deleted or swapped for a link meanwhile changes nothing of what is opened.
     * Windows' last error is captured with each call ({@link Linker.Option#captureCallState}), as the JVM may change
     * it between a call and a {@code GetLastError} of its own. Windows on x64 and arm64 alone: pointers of 8 bytes.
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
        private static final int READ_CONTROL = 0x20000, FILE_READ_ATTRIBUTES = 0x80,
                FILE_GENERIC_READ = 0x120089;   // FILE_READ_DATA, _ATTRIBUTES, _EA, READ_CONTROL, SYNCHRONIZE
        private static final int FILE_SHARE_READ = 0x1, FILE_SHARE_WRITE = 0x2, FILE_SHARE_DELETE = 0x4;
        private static final int OPEN_EXISTING = 3, FILE_FLAG_BACKUP_SEMANTICS = 0x02000000,
                FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000;
        private static final int FILE_OPEN = 1, FILE_SYNCHRONOUS_IO_NONALERT = 0x20, FILE_OPEN_REPARSE_POINT = 0x00200000,
                OBJ_CASE_INSENSITIVE = 0x40;
        /** {@code FILE_INFO_BY_HANDLE_CLASS}: {@code FileStandardInfo}, {@code FileAttributeTagInfo}. */
        private static final int FILE_STANDARD_INFO = 1, FILE_ATTRIBUTE_TAG_INFO = 9;
        /** {@code SE_FILE_OBJECT}, of {@code SE_OBJECT_TYPE}. */
        private static final int SE_FILE_OBJECT = 1;
        /** {@code OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION}. */
        private static final int OWNER_AND_DACL = 0x1 | 0x4;
        private static final int ERROR_FILE_NOT_FOUND = 2, ERROR_PATH_NOT_FOUND = 3, ERROR_ACCESS_DENIED = 5,
                ERROR_SHARING_VIOLATION = 32, ERROR_LOCK_VIOLATION = 33;
        private static final int STATUS_ACCESS_DENIED = 0xC0000022, STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034,
                STATUS_OBJECT_PATH_NOT_FOUND = 0xC000003A, STATUS_SHARING_VIOLATION = 0xC0000043,
                STATUS_DELETE_PENDING = 0xC0000056;

        private final MethodHandle createFile, ntCreateFile, getInfo, getSecurity, readFile, closeHandle, localFree;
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
        }

        private static MemorySegment find(SymbolLookup library, String name) {
            return library.find(name).orElseThrow(() -> new IllegalStateException("no " + name));
        }

        /** An open handle: its address, what it is, and how many names it has. */
        private record Open(Native natives, MemorySegment address, int attributes, int links) implements Handle {
            @Override
            public void close() throws IOException { natives.close(address); }
        }

        private int lastError(MemorySegment state) { return (int) lastError.get(state, 0L); }

        /**
         * {@code CreateFileW}: to read its owner and DACL ({@code READ_CONTROL}) and attributes, not followed if a link
         * ({@code FILE_FLAG_OPEN_REPARSE_POINT}), a folder too ({@code FILE_FLAG_BACKUP_SEMANTICS}). Shared for
         * everything: no right to its data is asked, so Windows neither checks nor records a share mode for it, and
         * leaving out {@code FILE_SHARE_DELETE} wouldn't keep the folder from being renamed. Nor need it: the file is
         * opened relative to this handle, which stays on this folder whatever its name.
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
         * {@code NtCreateFile} with {@code RootDirectory} the folder's handle and {@code ObjectName} the file's name in
         * it: to read ({@code FILE_GENERIC_READ}, which has {@code READ_CONTROL}), shared for reading only, so that no
         * one writes it while it is read, not followed if a link ({@code FILE_OPEN_REPARSE_POINT}), and synchronous,
         * for {@code ReadFile}.
         */
        @Override
        public Handle openEntry(Handle folder, String name) throws IOException {
            MemorySegment h;
            try (Arena a = Arena.ofConfined()) {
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
                attributes.set(ADDRESS, 8, ((Open) folder).address());
                attributes.set(ADDRESS, 16, unicode);
                attributes.set(JAVA_INT, 24, OBJ_CASE_INSENSITIVE);
                MemorySegment handle = a.allocate(ADDRESS), ioStatus = a.allocate(16, 8);
                int status = (int) ntCreateFile.invokeExact(handle, FILE_GENERIC_READ, attributes, ioStatus,
                        MemorySegment.NULL, 0, FILE_SHARE_READ, FILE_OPEN,
                        FILE_SYNCHRONOUS_IO_NONALERT | FILE_OPEN_REPARSE_POINT, MemorySegment.NULL, 0);
                String what = name + " in its folder";
                switch (status) {
                    case 0 -> {}
                    case STATUS_OBJECT_NAME_NOT_FOUND, STATUS_OBJECT_PATH_NOT_FOUND, STATUS_DELETE_PENDING ->
                            throw new NoSuchFileException(what);
                    case STATUS_ACCESS_DENIED -> throw new AccessDeniedException(what);
                    case STATUS_SHARING_VIOLATION -> throw new Held(what);
                    default -> throw new IOException("NtCreateFile failed for " + what + " with status 0x"
                            + Integer.toHexString(status));
                }
                h = handle.get(ADDRESS, 0);
            } catch (IOException | RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
            return opened(h);
        }

        /** {@code h}, with its attributes and links from {@code GetFileInformationByHandleEx}; closed if they fail. */
        private Handle opened(MemorySegment h) throws IOException {
            boolean taken = false;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                // FILE_ATTRIBUTE_TAG_INFO: FileAttributes, ReparseTag (DWORDs)
                MemorySegment tag = a.allocate(8, 8);
                if ((int) getInfo.invokeExact(state, h, FILE_ATTRIBUTE_TAG_INFO, tag, 8) == 0)
                    throw failure(lastError(state), "an open handle", "GetFileInformationByHandleEx");
                // FILE_STANDARD_INFO: AllocationSize, EndOfFile (LARGE_INTEGERs), NumberOfLinks (DWORD at 16),
                // DeletePending, Directory (BOOLEANs); 24 bytes
                MemorySegment standard = a.allocate(24, 8);
                if ((int) getInfo.invokeExact(state, h, FILE_STANDARD_INFO, standard, 24) == 0)
                    throw failure(lastError(state), "an open handle", "GetFileInformationByHandleEx");
                Handle opened = new Open(this, h, tag.get(JAVA_INT, 0), standard.get(JAVA_INT, 16));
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
         * {@code GetSecurityInfo} on the handle: its owner and DACL. The security descriptor it returns, which the owner
         * and DACL point into, is freed with {@code LocalFree} once they are copied.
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
                    if (!o.equals(MemorySegment.NULL)) {
                        byte[] sid = o.reinterpret(sidLength(o.reinterpret(8).get(JAVA_BYTE, 1))).toArray(JAVA_BYTE);
                        ownerSid = sid(sid, 0, sid.length);
                    }
                    List<Ace> aces = null;
                    if (!d.equals(MemorySegment.NULL))
                        aces = aces(d.reinterpret(Short.toUnsignedInt(d.reinterpret(8).get(JAVA_SHORT, 2))).toArray(JAVA_BYTE));
                    return new Security(ownerSid, aces);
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
                case ERROR_SHARING_VIOLATION, ERROR_LOCK_VIOLATION -> new Held(what);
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
