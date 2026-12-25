package org.fornax4j.api.internal;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether a machine-wide file on Windows is an administrator's word (#1269), as {@link StrictModes} decides it on
 * POSIX: the file, and the folder it is in, are owned by an administrator or the system, and no one else may write
 * either. Whoever else could would decide, for every account, what the file says. Checked by well-known SID, never by
 * name, as Windows names these accounts in the machine's language. What follows when they aren't ({@link #decide}):
 * <ul>
 *   <li>the file's or its folder's owner is someone else: another account made it, which any user can, as
 *       {@code %ProgramData%} lets them make a folder in it. It is skipped ({@link TrustedFile.Skipped}), with a
 *       warning, and nothing in it is used: refusing it would let any user stop every account's shared server;</li>
 *   <li>both owners are right, but the ACL lets someone else write: an administrator's own mistake, refused, as on
 *       POSIX. Its fix is to delete what is wrong and make it again, never an {@code icacls} that sets the ACL right:
 *       whoever could write may hold a handle opened before, and Windows checks access only when a handle is opened.
 *       A delete with such a handle open fails, saying so, or leaves the handle on what was deleted.</li>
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
 * <p>The owner and DACL come from {@code GetNamedSecurityInfoW}, through the FFM API (a restricted method, as
 * {@link AccountHome}'s calls are); what they say is decided by {@link #unsafe}, plain Java over {@link Security}, so
 * that the rules are tested on any OS.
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
     * @param skip whether, not read, it is skipped (another account made it or its folder) rather than refused
     */
    public record Outcome(boolean read, String why, boolean skip) {
        static final Outcome READ = new Outcome(true, null, false);

        static Outcome skip(String why) { return new Outcome(false, why, true); }

        static Outcome refuse(String why) { return new Outcome(false, why, false); }
    }

    /**
     * {@code file}, a full path, once it and its folder are taken as the machine's; null when there is no file.
     * The folder is looked at first, then what is in it, in this order:
     * <ol>
     *   <li>the folder's owner, wrong: whatever is in it is another account's too, and is skipped, never refused, even
     *       what it keeps this user from seeing or isn't a regular file;</li>
     *   <li>its owner right, but its ACL lets others add to it: anything named {@code file}, a file, a folder, a link or
     *       one this user can't look at, is refused for the folder's ACL, an administrator's own mistake, not for what
     *       someone else may have put there;</li>
     *   <li>the folder right in both: no one else can add to it, so what is there is an administrator's doing, and one
     *       that isn't a regular file, or whose owner and ACL this user can't read, is refused as it is.</li>
     * </ol>
     * Then {@link #decide}.
     *
     * @param could what someone else who could write it could then do, as "move the shared server's data and models"
     * @throws TrustedFile.Skipped      when another account made it or its folder: why, who, and the fix
     * @throws IllegalArgumentException when it isn't taken: why, and the fix, as a phrase after the file's name
     * @throws IOException when Windows can't say who owns it
     */
    static Path check(Path file, String could) throws IOException {
        return check(file, could, WindowsOwnership::security);
    }

    /** What Windows says of a path ({@link #security}); another in tests, so {@link #check}'s order runs anywhere. */
    @FunctionalInterface
    interface SecurityReader {
        Security read(Path path) throws IOException;
    }

    /** {@link #check(Path, String)}, with what Windows says of each path from {@code security}. */
    static Path check(Path file, String could, SecurityReader security) throws IOException {
        Path at = file.toAbsolutePath();
        Path folder = at.getParent();
        BasicFileAttributes f;
        try {
            f = Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
        // a link or junction: its owner says nothing of where it leads, and any user could have made it
        if (f.isSymbolicLink() || f.isOther())
            throw new TrustedFile.Skipped("is skipped: its folder, " + folder + ", is a link or junction, not a folder "
                    + "of its own, which another account could have made" + NOT_USED + fix(folder));
        if (!f.isDirectory()) return null;
        Security folderSecurity;
        try {
            folderSecurity = security.read(folder);
        } catch (NoSuchFileException e) {   // gone since the look: no config, never a refusal
            return null;
        } catch (AccessDeniedException e) {   // the docs' folder lets Users read it: this one isn't that
            throw new TrustedFile.Skipped("is skipped: who owns its folder, " + folder + ", can't be read by this "
                    + "user, as it could be if an administrator had made it as the docs say, so another account may "
                    + "have made it, or an administrator kept Users from reading it" + NOT_USED + fix(folder));
        }
        boolean folderOwned = owned(folderSecurity);
        Security fileSecurity = null;
        if (folderOwned && unsafe(folder, true, folderSecurity, could) == null) {
            // no one else can add to the folder: what is in it is an administrator's doing, refused as it is
            if (TrustedFile.regular(at) == null) return null;
            fileSecurity = security.read(at);
        } else {
            // whoever else could add to the folder may have put anything there: decided by the folder, never the entry
            if (!there(at)) return null;
            if (!folderOwned) {
                try {
                    if (TrustedFile.regular(at) != null) fileSecurity = security.read(at);
                } catch (IOException | IllegalArgumentException e) {
                    // what another account's folder holds, keeps from this user or deletes while looked at, is theirs
                    // too: skipped, as it is, as a refusal here would let them stop every account's shared server
                }
            }
        }
        Outcome o = decide(folder, folderSecurity, at, fileSecurity, could);
        if (o.read()) return at;
        if (o.skip()) throw new TrustedFile.Skipped(o.why());
        throw new IllegalArgumentException(o.why());
    }

    /**
     * Whether anything is at {@code at}, not followed if a link: a file, a folder, a link or anything else, and one this
     * user may not look at, which is there too.
     */
    private static boolean there(Path at) throws IOException {
        try {
            Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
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
     * plain Java so that it is tested on any OS:
     * <ol>
     *   <li>either's owner isn't Administrators, SYSTEM or TrustedInstaller: skipped. Another account made it, and
     *       any user can make the folder, so a refusal would let one user stop every account's shared server. The
     *       warning names the path, the owner found and the fix. When only the folder's owner is wrong, a user made
     *       the folder and an administrator wrote the file in it later: the warning says so, as the file itself is an
     *       administrator's;</li>
     *   <li>the folder's owner right, but its ACL lets someone else write ({@link #unsafe}): refused for the folder, as
     *       an administrator's own mistake, whatever is in it: whoever else could add to the folder could have put it
     *       there, so neither its owner nor whether it can be examined says anything;</li>
     *   <li>the folder right in both, and the file there but unexaminable ({@code fileSecurity} null): refused, as only
     *       an administrator could have put it there;</li>
     *   <li>the file's owner wrong: skipped, as above;</li>
     *   <li>both owners right, but the file's ACL lets someone else write: refused, as an administrator's own
     *       mistake;</li>
     *   <li>both right: read.</li>
     * </ol>
     * A refusal's fix is to delete what is wrong and make it again ({@link #unsafe}).
     *
     * @param fileSecurity what Windows says of the file; null when it is there but couldn't be examined: it isn't a
     *                     regular file, or its owner and ACL can't be read by this user
     * @param could        what someone else who could write the file could then do
     */
    public static Outcome decide(Path folder, Security folderSecurity, Path file, Security fileSecurity, String could) {
        boolean folderOwned = owned(folderSecurity), fileOwned = owned(fileSecurity);
        if (folderOwned) {
            String why = unsafe(folder, true, folderSecurity, could);
            if (why != null) return Outcome.refuse(why);
            if (fileSecurity == null)
                return Outcome.refuse("isn't a regular file whose owner and access list this user can read, in a folder "
                        + "only an administrator can add to" + fix(file, folder));
        }
        if (!folderOwned || !fileOwned) {
            String why;
            if (fileOwned)
                why = "is skipped, though an administrator owns it: its folder, " + folder + ", belongs to "
                        + owner(folderSecurity) + ", not Administrators, SYSTEM or TrustedInstaller, so another account "
                        + "made the folder and an administrator wrote the file into it later; whoever made the folder "
                        + "could put a file of their own in its place";
            else if (fileSecurity == null)
                why = "is skipped, as another account made its folder, " + folder + ": the folder belongs to "
                        + owner(folderSecurity) + ", not Administrators, SYSTEM or TrustedInstaller";
            else
                why = "is skipped, as another account made it: it belongs to " + owner(fileSecurity)
                        + (folderOwned ? "" : ", and its folder, " + folder + ", to " + owner(folderSecurity))
                        + ", not Administrators, SYSTEM or TrustedInstaller";
            return Outcome.skip(why + NOT_USED + fix(folder));
        }
        String why = unsafe(file, false, fileSecurity, could);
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

    /** {@code SE_FILE_OBJECT}, of {@code SE_OBJECT_TYPE}. */
    private static final int SE_FILE_OBJECT = 1;
    /** {@code OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION}. */
    private static final int OWNER_AND_DACL = 0x1 | 0x4;
    private static final int ERROR_FILE_NOT_FOUND = 2, ERROR_PATH_NOT_FOUND = 3, ERROR_ACCESS_DENIED = 5;

    /**
     * What Windows says of {@code path}'s owner and DACL, from {@code GetNamedSecurityInfoW}; the security descriptor
     * it returns, which the owner and DACL point into, freed with {@code LocalFree} once they are copied.
     *
     * @throws IOException when Windows can't say: {@link NoSuchFileException} for nothing there,
     *                     {@link AccessDeniedException} when this user may not read it
     */
    static Security security(Path path) throws IOException {
        MethodHandle get, free;
        try {
            Linker linker = Linker.nativeLinker();
            Arena global = Arena.global();
            SymbolLookup advapi32 = SymbolLookup.libraryLookup("advapi32", global),
                    kernel32 = SymbolLookup.libraryLookup("kernel32", global);
            // DWORD GetNamedSecurityInfoW(LPCWSTR pObjectName, SE_OBJECT_TYPE ObjectType,
            //         SECURITY_INFORMATION SecurityInfo, PSID *ppsidOwner, PSID *ppsidGroup, PACL *ppDacl, PACL *ppSacl,
            //         PSECURITY_DESCRIPTOR *ppSecurityDescriptor)
            get = linker.downcallHandle(advapi32.find("GetNamedSecurityInfoW")
                    .orElseThrow(() -> new IllegalStateException("no GetNamedSecurityInfoW")),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
            // HLOCAL LocalFree(HLOCAL hMem)
            free = linker.downcallHandle(kernel32.find("LocalFree")
                    .orElseThrow(() -> new IllegalStateException("no LocalFree")), FunctionDescriptor.of(ADDRESS, ADDRESS));
        } catch (RuntimeException e) {   // denied native access, or no advapi32: not a refusal of the file
            String why = e instanceof IllegalCallerException ? AccountHome.denied(Runtime.version().feature())
                    : e.getMessage() == null ? e.toString() : e.getMessage();
            throw new IOException("Windows can't be asked who owns it: " + why, e);
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment name = a.allocateFrom(path.toString(), StandardCharsets.UTF_16LE);
            MemorySegment owner = a.allocate(ADDRESS), dacl = a.allocate(ADDRESS), descriptor = a.allocate(ADDRESS);
            int err = (int) get.invokeExact(name, SE_FILE_OBJECT, OWNER_AND_DACL, owner, MemorySegment.NULL, dacl,
                    MemorySegment.NULL, descriptor);
            MemorySegment sd = descriptor.get(ADDRESS, 0);
            try {
                if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND) throw new NoSuchFileException(path.toString());
                if (err == ERROR_ACCESS_DENIED) throw new AccessDeniedException(path.toString());
                if (err != 0) throw new IOException("GetNamedSecurityInfoW failed for " + path + " with error " + err);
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
                    MemorySegment ignored = (MemorySegment) free.invokeExact(sd);
                }
            }
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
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
