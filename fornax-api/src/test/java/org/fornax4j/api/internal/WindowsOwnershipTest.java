package org.fornax4j.api.internal;

import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.internal.WindowsOwnership.Ace;
import org.fornax4j.api.internal.WindowsOwnership.Found;
import org.fornax4j.api.internal.WindowsOwnership.Security;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.fornax4j.api.internal.WindowsOwnership.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The Windows check of a machine-wide file (#1269): its rules over the owner and DACL as plain data, the outcome of
 * each row of {@link WindowsOwnership#decide}, the order of the calls and the data's deadline through a fake, and the
 * reading of Windows' SID and ACL layouts, on any OS; the calls themselves, on Windows only (CI's Windows job runs this
 * class).
 */
public class WindowsOwnershipTest {
    @TempDir Path tmp;

    static final String ME = "S-1-5-21-1004336348-1177238915-682003330-1001", AUTHENTICATED_USERS = "S-1-5-11";
    static final String COULD = "move the shared server's data and models";
    /** The file within its folder, so that it has one on any OS, where {@code C:\\...} is a single name. */
    public static final Path FOLDER = Path.of("C:\\ProgramData\\fornax4j"),
            FILE = FOLDER.resolve("shared-server.properties");
    static final int FULL = 0x1F01FF, READ_EXECUTE = 0x1200A9, MODIFY = 0x1301BF;

    static Ace allow(String sid, int mask) { return new Ace(ACCESS_ALLOWED, 0, mask, sid); }

    static Ace inherited(String sid, int mask) { return new Ace(ACCESS_ALLOWED, INHERITED, mask, sid); }

    /** What a folder an administrator made as the docs say has: SYSTEM and Administrators full, Users read. */
    static List<Ace> fixed() {
        return List.of(allow(SYSTEM, FULL), allow(ADMINISTRATORS, FULL), allow(USERS, READ_EXECUTE));
    }

    /** The fixes a refusal names. */
    static final String FOLDER_FIX = "; to fix it, an administrator should delete " + FOLDER + " and re-create it as "
            + "the docs say (" + DOCS + ")",
            FILE_FIX = "; to fix it, an administrator should delete " + FILE + " and write it again in " + FOLDER
                    + " from an elevated prompt",
            ACL_FIX = aclFix(FOLDER, "shared-server.properties");

    static String file(String owner, List<Ace> dacl) { return unsafe(FILE, false, new Security(owner, dacl), COULD); }

    static String folder(String owner, List<Ace> dacl) { return unsafe(FOLDER, true, new Security(owner, dacl), COULD); }

    // ---- the ACL rules ----

    @Test void anAdministratorsFileIsTaken() {
        assertNull(file(ADMINISTRATORS, fixed()));
        assertNull(folder(ADMINISTRATORS, fixed()));
        assertNull(file(SYSTEM, fixed()), "LocalSystem's");
        assertNull(file(TRUSTED_INSTALLER, fixed()), "TrustedInstaller's");
        assertNull(file(ADMINISTRATORS, List.of()), "an empty DACL: no one but its owner");
    }

    @Test void aUsersFolderOrFileIsRefused() {
        assertEquals("is in a folder, " + FOLDER + ", that belongs to " + ME + ", not Administrators, SYSTEM or "
                + "TrustedInstaller: " + ME + " could put a file of their own in its place" + FOLDER_FIX, folder(ME, fixed()));
        assertEquals("belongs to " + ME + ", not Administrators, SYSTEM or TrustedInstaller: " + ME + " could " + COULD
                + FILE_FIX, file(ME, fixed()));
        assertTrue(file(null, fixed()).startsWith("belongs to no one, "), "no owner at all");
    }

    /** Every right of FILE_GENERIC_WRITE's, and delete, the ACL, the owner, and adding to or deleting in a folder. */
    @Test void everyRightThatWritesIsRefused() {
        for (String sid : List.of(USERS, AUTHENTICATED_USERS, ME, "S-1-1-0"))
            for (int right : new int[] {FILE_WRITE_DATA, FILE_APPEND_DATA, FILE_WRITE_EA, FILE_WRITE_ATTRIBUTES,
                    FILE_DELETE_CHILD, DELETE, WRITE_DAC, WRITE_OWNER, GENERIC_ALL, GENERIC_WRITE, MODIFY, FULL}) {
                var dacl = new ArrayList<>(fixed());
                dacl.add(inherited(sid, right));
                assertEquals("can be written by " + name(sid) + ", who could " + COULD + FILE_FIX,
                        file(ADMINISTRATORS, dacl), sid + " " + Integer.toHexString(right));
                assertEquals("is in a folder, " + FOLDER + ", that " + name(sid) + " can write: they could put a file "
                        + "of their own in its place" + ACL_FIX, folder(ADMINISTRATORS, dacl));
            }
    }

    /** FILE_WRITE_EA alone writes: extended attributes are the file's to whoever reads them. */
    @Test void writingExtendedAttributesIsWriting() {
        assertNotNull(file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), allow(USERS, READ_EXECUTE | FILE_WRITE_EA))));
        assertNotNull(folder(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), allow(USERS, FILE_WRITE_EA))));
    }

    /** Everyone who can write is named, whether the right is given on the file itself or inherited. */
    @Test void everyWriterIsNamed() {
        String why = file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), allow(AUTHENTICATED_USERS, GENERIC_WRITE),
                inherited(ME, DELETE)));
        assertEquals("can be written by Authenticated Users (S-1-5-11), " + ME + ", who could " + COULD + FILE_FIX, why);
    }

    /** Reading data, attributes, extended attributes and the ACL, and waiting on it, isn't writing. */
    @Test void readingIsNotWriting() {
        int reads = READ_EXECUTE | 0x8 | 0x80 | 0x20000 | 0x100000;   // FILE_READ_EA, _ATTRIBUTES, READ_CONTROL, SYNCHRONIZE
        assertNull(file(ADMINISTRATORS, List.of(allow(USERS, reads), allow(AUTHENTICATED_USERS, reads))));
        assertNull(folder(ADMINISTRATORS, List.of(allow(USERS, reads))));
    }

    /** ProgramData gives Users add-a-file, add-a-folder, write extended attributes and attributes: a folder they write. */
    @Test void programDatasOwnRulesWrite() {
        assertNotNull(folder(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), allow(USERS, 0x100 | 0x10 | 0x4 | 0x2
                | READ_EXECUTE))));
    }

    /** OWNER RIGHTS is whoever owns the object: an administrator when the owner is one, anyone else otherwise. */
    @Test void ownerRightsIsTheOwner() {
        var dacl = List.of(allow(SYSTEM, FULL), allow(OWNER_RIGHTS, FULL), allow(USERS, READ_EXECUTE));
        assertNull(file(ADMINISTRATORS, dacl), "an administrator's: OWNER RIGHTS is an administrator");
        assertNull(folder(SYSTEM, dacl));
        assertNotNull(file(ME, dacl), "a user's");
        assertNotNull(folder(ME, dacl));
    }

    /** CREATOR OWNER in a rule for the object itself is a SID like any other's; inherit-only, for what is made in it. */
    @Test void creatorOwnerAndInheritOnlyRules() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(new Ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x3, GENERIC_ALL, CREATOR_OWNER));
        dacl.add(new Ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x2, FILE_WRITE_DATA, USERS));
        dacl.add(new Ace(ACCESS_ALLOWED_CALLBACK, INHERIT_ONLY, GENERIC_ALL, USERS));
        dacl.add(new Ace(0x11, INHERIT_ONLY, 0, null));
        assertNull(folder(ADMINISTRATORS, dacl), "inherit-only rules, of any kind, are passed over");
        assertNull(file(ADMINISTRATORS, dacl));
        dacl.add(new Ace(ACCESS_ALLOWED, 0x3, GENERIC_ALL, CREATOR_OWNER));
        assertTrue(folder(ADMINISTRATORS, dacl).contains("CREATOR OWNER (S-1-3-0) can write"), folder(ADMINISTRATORS, dacl));
    }

    @Test void aNullDaclIsRefused() {
        assertEquals("has no access list (a NULL DACL), so anyone can write it: they could " + COULD + FILE_FIX,
                file(ADMINISTRATORS, null));
        assertEquals("is in a folder, " + FOLDER + ", that has no access list (a NULL DACL), so anyone can write it: they "
                + "could put a file of their own in its place" + ACL_FIX, folder(SYSTEM, null));
    }

    /** A deny rule never makes a grant safe, and is no grant itself: the check never weighs rules' order. */
    @Test void denyRulesArePassedOver() {
        assertNull(file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), new Ace(ACCESS_DENIED, 0, FULL, USERS))));
        assertNull(file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), new Ace(ACCESS_DENIED_CALLBACK, 0, FULL, USERS))));
        assertNotNull(file(ADMINISTRATORS, List.of(new Ace(ACCESS_DENIED, 0, FULL, USERS), allow(USERS, FULL))));
    }

    /**
     * The object allow rule is checked as the plain one; a conditional (callback) allow rule, or one of a kind not
     * known, is refused whoever it names and whatever it gives.
     */
    @Test void conditionalAndUnknownRulesAreRefused() {
        assertNotNull(file(ADMINISTRATORS, List.of(new Ace(ACCESS_ALLOWED_OBJECT, 0, GENERIC_WRITE, USERS))));
        assertNull(file(ADMINISTRATORS, List.of(new Ace(ACCESS_ALLOWED_OBJECT, 0, GENERIC_WRITE, SYSTEM))));
        for (int type : new int[] {ACCESS_ALLOWED_CALLBACK, ACCESS_ALLOWED_CALLBACK_OBJECT})
            assertEquals("has an access rule Fornax4j doesn't judge (a conditional allow rule, type 0x"
                    + Integer.toHexString(type) + "): someone else might " + COULD + FILE_FIX,
                    file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), new Ace(type, 0, READ_EXECUTE, SYSTEM))));
        assertEquals("has an access rule Fornax4j doesn't judge (a rule of type 0x11): someone else might " + COULD
                + FILE_FIX, file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), new Ace(0x11, 0, 0, null))));
    }

    /** The folder's ACL fix is the docs' icacls, then the file written again; never a change of owner. */
    @Test void theAclFixIsTheDocsIcacls() {
        assertEquals("; to fix it, an administrator should run, from an elevated prompt: icacls \"" + FOLDER + "\" /reset, "
                + "then icacls \"" + FOLDER + "\" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F "
                + "*S-1-5-32-545:(OI)(CI)RX; then delete shared-server.properties in it, if it is there, and write it "
                + "again (" + DOCS + ")", ACL_FIX);
    }

    // ---- decide: one test per row ----

    static Outcome decide(Found folder, Found file) { return WindowsOwnership.decide(FOLDER, folder, FILE, file, COULD); }

    static Found dir(String owner, List<Ace> dacl) { return Found.seen(new Security(owner, dacl), DIRECTORY, 1); }

    static Found plain(String owner, List<Ace> dacl) { return Found.seen(new Security(owner, dacl), 0x20, 1); }

    /** A folder of the user who made it: CREATOR OWNER's rule became one for them. */
    static List<Ace> made() {
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        return made;
    }

    /** What ProgramData gives a folder made in it with a plain mkdir: Users may add files and folders to it. */
    static List<Ace> plainMkdir() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(inherited(USERS, FILE_WRITE_DATA | FILE_APPEND_DATA));
        return dacl;
    }

    static final String NOT_USED = ", so nothing in it is used: the shared server runs as if there were no machine's config";

    /** Row 1: no folder: no config. */
    @Test void row1NoFolderIsNoConfig() {
        assertEquals(Kind.NONE, decide(Found.NONE, Found.NONE).kind());
    }

    /**
     * Row 2: no administrator was involved: the folder not an administrator's (or its owner unknown, or one of those
     * that is a link or not a folder), and the file absent, not an administrator's, unknown, failed, a folder, a link,
     * or with more than one name. Skipped, naming the owner, and the fix: delete the folder.
     */
    @Test void row2NoAdministratorInvolvedIsSkipped() {
        var folders = List.of(dir(ME, made()), new Found(true, null, null, DIRECTORY, 1), Found.failed("access denied"),
                Found.seen(new Security(ME, made()), DIRECTORY | REPARSE_POINT, 1), plain(ME, made()));
        var files = List.of(Found.NONE, plain(ME, made()), plain(null, fixed()), new Found(true, null, null, 0x20, 1),
                Found.failed("this user may not open it"), Found.seen(new Security(ADMINISTRATORS, fixed()), DIRECTORY, 1),
                Found.seen(new Security(ADMINISTRATORS, fixed()), REPARSE_POINT, 1),
                Found.seen(new Security(ADMINISTRATORS, fixed()), 0x20, 2));
        for (Found d : folders)
            for (Found f : files) {
                var o = decide(d, f);
                assertEquals(Kind.SKIP, o.kind(), d + " " + f);
                assertTrue(o.why().endsWith(NOT_USED + FOLDER_FIX), o.why());
            }
        assertEquals("is skipped, as another account made it: it belongs to " + ME + ", and its folder, " + FOLDER
                + ", to " + ME + ", not Administrators, SYSTEM or TrustedInstaller" + NOT_USED + FOLDER_FIX,
                decide(dir(ME, made()), plain(ME, made())).why());
        assertEquals("is skipped, as another account made its folder, " + FOLDER + ": the folder belongs to " + ME
                + ", not Administrators, SYSTEM or TrustedInstaller" + NOT_USED + FOLDER_FIX,
                decide(dir(ME, made()), Found.NONE).why());
        assertEquals("is skipped: who owns its folder, " + FOLDER + ", can't be read by this user (access denied), as it "
                + "could be if an administrator had made it as the docs say, so another account may have made it"
                + NOT_USED + FOLDER_FIX, decide(Found.failed("access denied"), Found.NONE).why());
        assertTrue(decide(Found.seen(new Security(ME, made()), DIRECTORY | REPARSE_POINT, 1), Found.NONE).why()
                .startsWith("is skipped: its folder, " + FOLDER + ", is a link or junction that belongs to " + ME));
        assertTrue(decide(plain(ME, made()), Found.NONE).why().startsWith("is skipped: " + FOLDER + ", where its "
                + "folder should be, isn't a folder, and belongs to " + ME));
    }

    /**
     * Row 3: an administrator's file, one name, in a folder that isn't an administrator's: an administrator was
     * involved, but the folder's owner can replace the file. Refused, naming the folder's owner; the fix deletes the
     * folder and all in it, makes it again elevated, and writes the file again.
     */
    @Test void row3AnAdministratorsFileInAnotherAccountsFolderIsRefused() {
        for (String admin : List.of(ADMINISTRATORS, SYSTEM, TRUSTED_INSTALLER))
            for (Found d : List.of(dir(ME, made()), new Found(true, null, null, DIRECTORY, 1), dir(null, fixed()))) {
                var o = decide(d, plain(admin, made()));
                assertEquals(Kind.REFUSE, o.kind(), d.toString());
            }
        assertEquals("belongs to Administrators (S-1-5-32-544), but its folder, " + FOLDER + ", belongs to " + ME + ", not "
                + "Administrators, SYSTEM or TrustedInstaller: an administrator meant to set the machine's config in a "
                + "folder whose owner can replace it; to fix it, an administrator should delete " + FOLDER + " and "
                + "everything in it, re-create it from an elevated prompt as the docs say (" + DOCS + "), and write the "
                + "file again", decide(dir(ME, made()), plain(ADMINISTRATORS, fixed())).why());
        assertTrue(decide(new Found(true, null, null, DIRECTORY, 1), plain(ADMINISTRATORS, fixed())).why()
                .contains("belongs to an owner this user can't read"));
    }

    /** Row 4: an administrator's folder that is a link or not a folder: refused, never followed. */
    @Test void row4AnAdministratorsLinkOrNonFolderIsRefused() {
        var link = decide(Found.seen(new Security(ADMINISTRATORS, fixed()), DIRECTORY | REPARSE_POINT, 1), Found.NONE);
        assertEquals(Kind.REFUSE, link.kind());
        assertEquals("is in " + FOLDER + ", which belongs to Administrators (S-1-5-32-544) but is a link or junction, "
                + "which Fornax4j doesn't follow" + FOLDER_FIX, link.why());
        var file = decide(plain(SYSTEM, fixed()), plain(ADMINISTRATORS, fixed()));
        assertEquals(Kind.REFUSE, file.kind());
        assertTrue(file.why().contains("but isn't a folder, which Fornax4j doesn't follow"), file.why());
    }

    /** Row 5: an administrator's folder whose ACL lets others write: refused whatever is in it, nothing included. */
    @Test void row5AnAdministratorsFolderWithAWrongAclIsRefusedEvenEmpty() {
        String why = "is in a folder, " + FOLDER + ", that Users (S-1-5-32-545) can write: they could put a file of "
                + "their own in its place" + ACL_FIX;
        for (Found f : List.of(Found.NONE, plain(ADMINISTRATORS, fixed()), plain(ME, fixed()), Found.failed("held"),
                Found.seen(new Security(ADMINISTRATORS, fixed()), DIRECTORY, 1))) {
            var o = decide(dir(ADMINISTRATORS, plainMkdir()), f);
            assertEquals(Kind.REFUSE, o.kind(), f.toString());
            assertEquals(why, o.why());
        }
        assertEquals(Kind.REFUSE, decide(dir(SYSTEM, null), Found.NONE).kind(), "a NULL DACL");
        assertEquals(Kind.REFUSE, decide(dir(SYSTEM, List.of(new Ace(ACCESS_ALLOWED_CALLBACK, 0, FULL, SYSTEM))),
                Found.NONE).kind(), "a conditional rule");
    }

    /** Row 6: an administrator's right folder with nothing of the name: no config. */
    @Test void row6AnAdministratorsRightFolderWithNoFileIsNoConfig() {
        assertEquals(Kind.NONE, decide(dir(ADMINISTRATORS, fixed()), Found.NONE).kind());
    }

    /** Row 7: a file another account owns in an administrator's right folder: refused; delete it, write it elevated. */
    @Test void row7AnotherAccountsFileInAnAdministratorsFolderIsRefused() {
        var o = decide(dir(ADMINISTRATORS, fixed()), plain(ME, fixed()));
        assertEquals(Kind.REFUSE, o.kind());
        assertEquals("belongs to " + ME + ", not Administrators, SYSTEM or TrustedInstaller: " + ME + " could " + COULD
                + FILE_FIX, o.why());
        assertTrue(decide(dir(ADMINISTRATORS, fixed()), plain(null, fixed())).why().startsWith("belongs to no one, "));
    }

    /**
     * Row 8: in an administrator's right folder, an administrator's file that can't be trusted: an ACL others can
     * write, a NULL DACL, a conditional or unknown rule, owner and ACL unreadable, access denied, a folder or a link.
     */
    @Test void row8AnUntrustworthyFileInAnAdministratorsFolderIsRefused() {
        var writable = new ArrayList<>(fixed());
        writable.add(inherited(USERS, MODIFY));
        var cases = List.of(plain(ADMINISTRATORS, writable), plain(ADMINISTRATORS, null),
                plain(ADMINISTRATORS, List.of(new Ace(ACCESS_ALLOWED_CALLBACK, 0, READ_EXECUTE, USERS))),
                plain(ADMINISTRATORS, List.of(new Ace(0x11, 0, 0, null))), new Found(true, null, null, 0x20, 1),
                Found.failed("this user may not open it"), Found.seen(new Security(ADMINISTRATORS, fixed()), DIRECTORY, 1),
                Found.seen(new Security(ADMINISTRATORS, fixed()), REPARSE_POINT, 1));
        var said = List.of("can be written by Users", "has no access list", "has an access rule Fornax4j doesn't judge",
                "has an access rule Fornax4j doesn't judge", "has an owner and access list this user can't read",
                "couldn't be examined (this user may not open it)", "isn't a regular file (it is a folder)",
                "isn't a regular file (it is a link or junction)");
        for (int i = 0; i < cases.size(); i++) {
            var o = decide(dir(ADMINISTRATORS, fixed()), cases.get(i));
            assertEquals(Kind.REFUSE, o.kind(), cases.get(i).toString());
            assertTrue(o.why().startsWith(said.get(i)), o.why());
            assertTrue(o.why().endsWith(FILE_FIX), o.why());
        }
    }

    /** Row 10: an administrator's right file in an administrator's right folder: read, whatever its links. */
    @Test void row10AnAdministratorsRightFileIsRead() {
        assertEquals(Outcome.READ, decide(dir(ADMINISTRATORS, fixed()), plain(TRUSTED_INSTALLER, fixed())));
        assertEquals(Outcome.READ, decide(dir(SYSTEM, fixed()), Found.seen(new Security(ADMINISTRATORS, fixed()), 0x20, 3)),
                "links not counted where only an administrator can add");
    }

    /** No skip or refusal tells anyone to take ownership: an administrator's takeown of another's file would read it. */
    @Test void noFixTakesOwnership() {
        List<String> whys = new ArrayList<>();
        for (Found d : List.of(dir(ME, made()), dir(ADMINISTRATORS, plainMkdir()), dir(ADMINISTRATORS, fixed()),
                Found.failed("x"), Found.seen(new Security(SYSTEM, fixed()), DIRECTORY | REPARSE_POINT, 1)))
            for (Found f : List.of(Found.NONE, plain(ME, made()), plain(ADMINISTRATORS, made()), Found.failed("x"),
                    plain(ADMINISTRATORS, null)))
                if (decide(d, f).why() != null) whys.add(decide(d, f).why());
        whys.add(folder(ME, made()));
        whys.add(file(ME, made()));
        assertTrue(whys.size() > 10);
        for (String why : whys)
            for (String bad : List.of("take ownership", "takeown", "/setowner", "ownership"))
                assertFalse(why.toLowerCase(java.util.Locale.ROOT).contains(bad), why);
    }

    // ---- the layouts ----

    /** A SID's bytes: revision 1, count, the 6-byte authority big-endian, the sub-authorities little-endian. */
    static byte[] sid(long authority, long... subs) {
        ByteBuffer b = ByteBuffer.allocate(8 + 4 * subs.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 1).put((byte) subs.length);
        for (int i = 5; i >= 0; i--) b.put((byte) (authority >>> (8 * i)));
        for (long s : subs) b.putInt((int) s);
        return b.array();
    }

    @Test void sidsReadAsConvertSidToStringSidWritesThem() {
        assertEquals(ADMINISTRATORS, WindowsOwnership.sid(sid(5, 32, 544), 0, 16));
        assertEquals(SYSTEM, WindowsOwnership.sid(sid(5, 18), 0, 12));
        assertEquals(TRUSTED_INSTALLER, WindowsOwnership.sid(sid(5, 80, 956008885L, 3425870120L, 2394578227L, 3539581890L,
                3437007066L), 0, 32), "sub-authorities unsigned");
        assertEquals(CREATOR_OWNER, WindowsOwnership.sid(sid(3, 0), 0, 12));
        assertEquals(OWNER_RIGHTS, WindowsOwnership.sid(sid(3, 4), 0, 12));
        assertEquals("S-1-0x010000000000-7", WindowsOwnership.sid(sid(1L << 40, 7), 0, 12), "an authority past 2^32 in hex");
        assertEquals(12, sidLength((byte) 1));
        byte[] bad = sid(5, 18);
        bad[0] = 2;
        assertThrows(IllegalArgumentException.class, () -> WindowsOwnership.sid(bad, 0, 12), "revision 2");
        assertThrows(IllegalArgumentException.class, () -> WindowsOwnership.sid(sid(5, 32, 544), 0, 12), "past its end");
    }

    /** An ACE: AceType, AceFlags, AceSize (a WORD), Mask (a DWORD), then the SID, or for an object one its GUIDs first. */
    static byte[] ace(int type, int flags, int mask, int objectFlags, byte[] sid) {
        boolean object = type == ACCESS_ALLOWED_OBJECT;
        int size = 8 + (object ? 4 + 16 * Integer.bitCount(objectFlags & 3) : 0) + sid.length;
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) type).put((byte) flags).putShort((short) size).putInt(mask);
        if (object) {
            b.putInt(objectFlags);
            for (int i = 0; i < 16 * Integer.bitCount(objectFlags & 3); i++) b.put((byte) 0xEE);
        }
        return b.put(sid).array();
    }

    /** An ACL: AclRevision 2, Sbz1, AclSize, AceCount, Sbz2, then the ACEs; {@code slack} spare bytes at its end. */
    static byte[] acl(int slack, byte[]... aces) {
        var out = new ByteArrayOutputStream();
        for (byte[] a : aces) out.writeBytes(a);
        int size = 8 + out.size() + slack;
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 2).put((byte) 0).putShort((short) size).putShort((short) aces.length).putShort((short) 0);
        return b.put(out.toByteArray()).array();
    }

    @Test void aclsReadAsWindowsLaysThemOut() {
        byte[] acl = acl(4, ace(ACCESS_ALLOWED, INHERITED, FULL, 0, sid(5, 18)),
                ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x3, GENERIC_ALL, 0, sid(3, 0)),
                ace(ACCESS_ALLOWED_OBJECT, 0, FILE_WRITE_DATA, 3, sid(5, 32, 545)),
                ace(ACCESS_ALLOWED_OBJECT, 0, DELETE, 2, sid(5, 11)),
                ace(ACCESS_ALLOWED_CALLBACK, 0, FILE_WRITE_EA, 0, sid(5, 32, 545)),
                ace(ACCESS_DENIED, 0, FULL, 0, sid(1, 0)));
        assertEquals(List.of(new Ace(ACCESS_ALLOWED, INHERITED, FULL, SYSTEM),
                new Ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x3, GENERIC_ALL, CREATOR_OWNER),
                new Ace(ACCESS_ALLOWED_OBJECT, 0, FILE_WRITE_DATA, USERS),
                new Ace(ACCESS_ALLOWED_OBJECT, 0, DELETE, AUTHENTICATED_USERS),
                new Ace(ACCESS_ALLOWED_CALLBACK, 0, FILE_WRITE_EA, USERS),
                new Ace(ACCESS_DENIED, 0, FULL, "S-1-1-0")), aces(acl));
        assertEquals(List.of(), aces(acl(0)));
        byte[] unknown = acl(0, ace(0x11, 0, 1, 0, sid(16, 4096)));
        assertEquals(List.of(new Ace(0x11, 0, 1, null)), aces(unknown), "a kind not judged: its SID isn't read");
    }

    /**
     * Windows' ACL check reads the SID of a plain rule only, so another account may put on a folder of its own an
     * object rule whose flags name GUIDs it hasn't, or a conditional one with no SID: read as a rule not judged, so that
     * its folder is skipped, as any of theirs is, not refused for every account; an administrator's is refused.
     */
    @Test void aRuleWhoseSidCantBeReadIsNotJudged() throws IOException {
        byte[] object = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).put((byte) ACCESS_ALLOWED_OBJECT)
                .put((byte) 0).putShort((short) 16).putInt(FULL).putInt(3).putInt(0).array();
        byte[] callback = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).put((byte) ACCESS_ALLOWED_CALLBACK)
                .put((byte) 0).putShort((short) 8).putInt(FULL).array();
        List<Ace> read = aces(acl(0, object, callback));
        assertEquals(List.of(new Ace(ACCESS_ALLOWED_OBJECT, 0, FULL, null), new Ace(ACCESS_ALLOWED_CALLBACK, 0, FULL, null)),
                read);
        assertTrue(folder(ADMINISTRATORS, List.of(new Ace(ACCESS_ALLOWED_OBJECT, 0, FULL, null))).contains("doesn't judge"));
        assertTrue(file(ADMINISTRATORS, List.of(new Ace(ACCESS_ALLOWED, 0, FULL, null))).contains("doesn't judge"));
        Fake f = new Fake();
        f.folderSecurity = new Security(ME, read);
        f.fileSecurity = new Security(ME, read);
        assertThrows(TrustedFile.Skipped.class, () -> WindowsOwnership.read(FILE, COULD, 1024, f, timing()));
    }

    @Test void anAclWhoseSizesDontAddUpIsRefused() {
        byte[] good = acl(0, ace(ACCESS_ALLOWED, 0, FULL, 0, sid(5, 18)));
        byte[] shortAce = good.clone();
        shortAce[8 + 2] = 4;   // AceSize below a header and mask
        assertThrows(IllegalArgumentException.class, () -> aces(shortAce));
        byte[] longAce = good.clone();
        longAce[8 + 2] = 40;   // past AclSize
        assertThrows(IllegalArgumentException.class, () -> aces(longAce));
        byte[] moreAces = good.clone();
        moreAces[4] = 2;   // AceCount past what is there
        assertThrows(IllegalArgumentException.class, () -> aces(moreAces));
        byte[] bigAcl = good.clone();
        bigAcl[2] = (byte) (good.length + 1);   // AclSize past the bytes copied
        assertThrows(IllegalArgumentException.class, () -> aces(bigAcl));
    }

    // ---- the seam ----

    /** On a file system that says nothing of who may write a file, the machine's is refused; an account's is read. */
    @Test void aFileSystemThatCantSayWhoWritesIsRefusedForTheMachine() throws IOException {
        Path zip = tmp.resolve("c.zip");
        try (var fs = FileSystems.newFileSystem(URI.create("jar:" + zip.toUri()), Map.of("create", "true"))) {
            Path f = fs.getPath("/shared-server.properties");
            assertNull(TrustedFile.machine("the config", COULD).check(f), "none there");
            Files.writeString(f, "offline = true\n");
            var x = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
            assertTrue(x.getMessage().startsWith("is on a file system that can't say who may write it"), x.getMessage());
            assertEquals(f, TrustedFile.account("the config", COULD).check(f));
            Files.createDirectory(fs.getPath("/d"));
            assertEquals("isn't a regular file", assertThrows(IllegalArgumentException.class,
                    () -> TrustedFile.account("the config", COULD).check(fs.getPath("/d"))).getMessage());
        }
    }

    /** Off Windows, nothing read has a key: no copy of it is cached. */
    @Test @EnabledOnOs({OS.LINUX, OS.MAC})
    void nothingReadOffWindowsHasAKey() throws IOException {
        Path f = Files.writeString(tmp.resolve("shared-server.properties"), "offline = true\n");
        assertNull(TrustedFile.account("the config", COULD).read(f, 100).key());
        assertNull(TrustedFile.machine("the config", COULD).read(f, 100).key());
    }

    // ---- read's order, through handles, with what Windows would say given in its place ----

    /**
     * Windows' handles, faked: what each call says, and each call made, in order. Every handle it opens is counted until
     * it is closed, so a test sees that read closes them all, whatever the outcome. Public, for SharedLocationsTest's
     * cache tests.
     */
    public static final class Fake implements Handles {
        public IOException folderOpen, folderSecurityFailure, entryOpen, fileSecurityFailure, reopenFailure;
        public int folderAttributes = DIRECTORY, entryAttributes = 0x20, links = 1;   // FILE_ATTRIBUTE_ARCHIVE: a plain file
        public Security folderSecurity = new Security(ADMINISTRATORS, fixed()),
                fileSecurity = new Security(ADMINISTRATORS, fixed());
        public byte[] content = "offline = true\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        public long changeTime = 133_000_000_000_000_000L;
        /** How many tries, from the first, find the file held open when opened again, and locked when read. */
        public int heldReopens, heldReads;
        /** When set, an open again waits for it, until cancelled: a call that hangs. */
        public CountDownLatch hang;
        public final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        public volatile int open;
        public volatile int cancels;
        /** A step ("info folder", "openEntry", "security entry", "reopen", "close entry" and the rest) that throws. */
        public String faultAt;
        /** What {@link #faultAt} throws: a failure that isn't an IOException, as a bug or bytes not parsed would be. */
        public java.util.function.Function<String, RuntimeException> fault = at -> new IllegalStateException("a fault at " + at);

        /** The step at which {@link #faultAt} threw, once it did. */
        public volatile String faulted;

        void fault(String step) {
            if (!step.equals(faultAt)) return;
            faulted = step;
            throw fault.apply(step);
        }

        @Override public Handle openFolder(Path folder) throws IOException {
            assertEquals(FOLDER, folder);
            calls.add("openFolder");
            if (folderOpen != null) throw folderOpen;
            return handle("folder", folderAttributes, 1);
        }

        @Override public Handle openEntry(Handle folder, String name) throws IOException {
            assertEquals("folder", ((Counted) folder).what(), "opened in the folder's handle");
            calls.add("openEntry " + name);
            fault("openEntry");
            if (entryOpen != null) throw entryOpen;
            return handle("entry", entryAttributes, links);
        }

        @Override public Security security(Handle h) throws IOException {
            String what = ((Counted) h).what();
            calls.add("security " + what);
            fault("security " + what);
            if (what.equals("folder")) {
                if (folderSecurityFailure != null) throw folderSecurityFailure;
                return folderSecurity;
            }
            assertEquals("entry", what, "judged through the metadata handle");
            if (fileSecurityFailure != null) throw fileSecurityFailure;
            return fileSecurity;
        }

        @Override public Handle reopen(Handle entry) throws IOException {
            assertEquals("entry", ((Counted) entry).what(), "opened again through the metadata handle");
            assertFalse(((Counted) entry).closed, "through a handle still open");
            calls.add("reopen");
            fault("reopen");
            if (hang != null) {
                try {
                    if (!hang.await(30, TimeUnit.SECONDS)) fail("never cancelled");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new Held("the file");   // as Windows' cancelled open says
            }
            if (heldReopens > 0) {
                heldReopens--;
                throw new Held("the file");
            }
            if (reopenFailure != null) throw reopenFailure;
            return handle("data", entryAttributes, links);
        }

        @Override public byte[] read(Handle h, int max) throws IOException {
            assertEquals("data", ((Counted) h).what(), "read from the data handle alone");
            calls.add("read");
            fault("read");
            if (heldReads > 0) {
                heldReads--;
                throw new Held("the file");
            }
            return java.util.Arrays.copyOf(content, Math.min(content.length, max + 1));
        }

        @Override public Canceller canceller() {
            calls.add("canceller");
            synchronized (this) { open++; }
            return new Canceller() {
                private boolean closed;

                @Override public void cancel() {
                    cancels++;
                    if (hang != null) hang.countDown();
                }

                @Override public void close() {
                    assertFalse(closed, "closed twice");
                    closed = true;
                    synchronized (Fake.this) { open--; }
                }
            };
        }

        /** A handle, counted open until closed. */
        final class Counted implements Handle {
            private final String what;
            private final Info info;
            private volatile boolean closed;

            Counted(String what, Info info) {
                this.what = what;
                this.info = info;
            }

            String what() { return what; }

            @Override public Info info() {
                fault("info " + what);
                return info;
            }

            @Override public void close() {
                assertFalse(closed, "closed twice");
                closed = true;
                synchronized (Fake.this) { open--; }
                calls.add("close " + what);
                fault("close " + what);
            }
        }

        private synchronized Handle handle(String what, int attributes, int links) {
            open++;
            return new Counted(what, new Info(attributes, links, "00ab-" + what.length(), changeTime, content.length));
        }
    }

    /** The waits read makes between tries of a file held open. */
    final List<Long> waits = Collections.synchronizedList(new ArrayList<>());

    Timing timing() { return new Timing(2000, waits::add); }

    /** {@code read} of {@link #FILE} through {@code fake}, as text; every handle closed after, whatever the outcome. */
    String read(Fake fake) throws IOException {
        try {
            var c = WindowsOwnership.read(FILE, COULD, 1024, fake, timing());
            return c == null ? null : new String(c.bytes(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            assertEquals(0, fake.open, "every handle closed: " + fake.calls);
        }
    }

    /**
     * The docs' folder and file: judged through metadata handles, the file opened in the folder's; then opened again
     * through the file's metadata handle, by no name, and read from that; every handle closed.
     */
    @Test void anAdministratorsFileIsJudgedThroughMetadataHandlesAndReadThroughItsOwn() throws IOException {
        var fake = new Fake();
        var c = WindowsOwnership.read(FILE, COULD, 1024, fake, timing());
        assertEquals("offline = true\n", new String(c.bytes(), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(List.of("openFolder", "security folder", "openEntry shared-server.properties", "security entry",
                "canceller", "reopen", "read", "close data", "close entry", "close folder"), fake.calls);
        assertEquals(0, fake.open);
        assertEquals(List.of(), waits);
        assertEquals(WindowsOwnership.key(fake.folderSecurity, new Info(0x20, 1, "00ab-5", fake.changeTime,
                fake.content.length), fake.fileSecurity), c.key());
        assertTrue(c.key().startsWith("id=00ab-5;change=" + fake.changeTime + ";size=15;acl="), c.key());
    }

    /** The key changes with the file's ID, change time, size, and either owner or DACL. */
    @Test void theKeyIsTheFileAsItIsNow() {
        var info = new Info(0x20, 1, "id", 1, 2);
        var s = new Security(ADMINISTRATORS, fixed());
        String k = WindowsOwnership.key(s, info, s);
        assertEquals(k, WindowsOwnership.key(new Security(ADMINISTRATORS, fixed()), info, s));
        for (String other : List.of(WindowsOwnership.key(s, new Info(0x20, 1, "id2", 1, 2), s),
                WindowsOwnership.key(s, new Info(0x20, 1, "id", 9, 2), s), WindowsOwnership.key(s, new Info(0x20, 1, "id", 1, 9), s),
                WindowsOwnership.key(new Security(SYSTEM, fixed()), info, s),
                WindowsOwnership.key(s, info, new Security(ADMINISTRATORS, plainMkdir())),
                WindowsOwnership.key(s, info, new Security(ADMINISTRATORS, fixed(), new byte[] {1}))))
            assertNotEquals(k, other);
    }

    /** Each step after the folder's owner is read, in another account's folder, where there's a file to examine. */
    static final List<String> PAST_THE_OWNER = List.of("info folder", "openEntry", "security entry", "info entry",
            "close entry", "close folder");

    /**
     * Where no administrator owns the folder, or its owner can't be read, any failure past that point, of a call or of
     * judging what it gave, is a skip: another account can't turn its own folder into a refusal for every account.
     */
    @Test void anyFailureInAFolderNoAdministratorOwnsIsASkip() {
        for (boolean unknown : new boolean[] {false, true}) {
            for (String step : PAST_THE_OWNER) {
                var fake = new Fake();
                fake.folderSecurity = new Security(ME, made());
                if (unknown) fake.folderSecurityFailure = new java.nio.file.AccessDeniedException("fornax4j");
                fake.fileSecurity = new Security(ME, made());
                fake.faultAt = step;
                var x = assertThrows(TrustedFile.Skipped.class, () -> read(fake), step + (unknown ? ", owner unknown" : ""));
                assertEquals(step, fake.faulted, "the step was reached");
                assertTrue(x.getMessage().endsWith(NOT_USED + FOLDER_FIX), x.getMessage());
            }
        }
    }

    /** An administrator's file in another account's folder: a failure after decide() refuses it leaves it refused. */
    @Test void aCloseFailureAfterASquatIsRefusedStill() {
        for (String step : List.of("close entry", "close folder")) {
            var fake = new Fake();
            fake.folderSecurity = new Security(ME, made());
            fake.faultAt = step;
            var x = assertThrows(IllegalArgumentException.class, () -> read(fake), step);
            assertEquals(step, fake.faulted, "the step was reached");
            assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
            assertTrue(x.getMessage().startsWith("belongs to Administrators (S-1-5-32-544), but its folder, " + FOLDER),
                    x.getMessage());
        }
    }

    /** The reading thread's close of the file failing, as a bug would, doesn't lose what it read. */
    @Test void aFailedCloseOfTheReadFileKeepsWhatWasRead() throws IOException {
        var fake = new Fake();
        fake.faultAt = "close entry";
        assertEquals("offline = true\n", read(fake));
        assertEquals("close entry", fake.faulted);
    }

    /** Where an administrator owns the folder, a failure that isn't foreseen stays a refusal: fail closed. */
    @Test void anUnforeseenFailureInAnAdministratorsFolderIsRefused() {
        for (String step : List.of("info folder", "openEntry", "security entry", "info entry", "reopen", "read",
                "close folder")) {
            var fake = new Fake();
            fake.faultAt = step;
            var x = assertThrows(IllegalStateException.class, () -> read(fake), step);
            assertEquals("a fault at " + step, x.getMessage());
        }
    }

    /**
     * A folder whose owner and ACL can't be parsed has an owner not known, so a user's file in it is skipped; an
     * administrator's file in it, with one link, is refused, as in any folder whose owner can't be read.
     */
    @Test void aFolderWhoseOwnerAndAclCantBeParsedIsOfAnOwnerUnknown() {
        var fake = new Fake();
        fake.faultAt = "security folder";
        fake.fault = at -> new IllegalArgumentException("not a SID (revision 7, 1 sub-authorities)");
        fake.fileSecurity = new Security(ME, made());
        var x = assertThrows(TrustedFile.Skipped.class, () -> read(fake));
        assertTrue(x.getMessage().startsWith("is skipped: who owns its folder, " + FOLDER + ", can't be read"),
                x.getMessage());
        var administrators = new Fake();
        administrators.faultAt = "security folder";
        administrators.fault = fake.fault;
        var refused = assertThrows(IllegalArgumentException.class, () -> read(administrators));
        assertFalse(refused instanceof TrustedFile.Skipped, refused.getMessage());
        assertTrue(refused.getMessage().contains("an owner this user can't read"), refused.getMessage());
    }

    /** No folder, or no file in an administrator's right folder: no config. */
    @Test void noFolderOrNoFileIsNoConfig() throws IOException {
        var fake = new Fake();
        fake.folderOpen = new java.nio.file.NoSuchFileException("fornax4j");
        assertNull(read(fake));
        fake = new Fake();
        fake.entryOpen = new java.nio.file.NoSuchFileException("shared-server.properties");
        assertNull(read(fake));
    }

    /** An administrator's folder whose ACL is wrong is refused before anything in it is opened, nothing there or not. */
    @Test void anAdministratorsWrongFolderIsRefusedBeforeItsEntryIsOpened() {
        for (var entry : java.util.Arrays.asList(null, new java.nio.file.NoSuchFileException("x"))) {
            var fake = new Fake();
            fake.folderSecurity = new Security(ADMINISTRATORS, plainMkdir());
            fake.entryOpen = entry;
            var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
            assertFalse(x instanceof TrustedFile.Skipped);
            assertTrue(x.getMessage().contains("icacls"), x.getMessage());
            assertEquals(List.of("openFolder", "security folder", "close folder"), fake.calls);
        }
        var link = new Fake();
        link.folderAttributes = DIRECTORY | REPARSE_POINT;
        assertThrows(IllegalArgumentException.class, () -> read(link));
        assertEquals(List.of("openFolder", "security folder", "close folder"), link.calls, "never opened through");
    }

    /** Another account's folder: nothing opened through a link, nor in what isn't a folder; skipped. */
    @Test void anotherAccountsLinkOrFileIsSkippedWithoutLookingIn() {
        for (int attributes : new int[] {DIRECTORY | REPARSE_POINT, 0x20}) {
            var fake = new Fake();
            fake.folderSecurity = new Security(ME, made());
            fake.folderAttributes = attributes;
            assertThrows(TrustedFile.Skipped.class, () -> read(fake));
            assertEquals(List.of("openFolder", "security folder", "close folder"), fake.calls);
        }
        var denied = new Fake();
        denied.folderOpen = new java.nio.file.AccessDeniedException("fornax4j");
        var x = assertThrows(TrustedFile.Skipped.class, () -> read(denied));
        assertTrue(x.getMessage().startsWith("is skipped: who owns its folder, " + FOLDER + ", can't be read"));
        var unreadable = new Fake();
        unreadable.folderSecurityFailure = new java.nio.file.AccessDeniedException("fornax4j");
        unreadable.fileSecurity = new Security(ME, made());
        assertThrows(TrustedFile.Skipped.class, () -> read(unreadable), "its owner unknown, the file a user's");
    }

    /** A folder whose owner is unknown, with an administrator's file in it: an administrator was involved: refused. */
    @Test void anAdministratorsFileInAFolderWhoseOwnerIsUnknownIsRefused() {
        var fake = new Fake();
        fake.folderSecurityFailure = new java.nio.file.AccessDeniedException("fornax4j");
        var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertFalse(fake.calls.contains("reopen"), fake.calls.toString());
    }

    /**
     * Another account's folder, with no file, one of theirs, or one that fails in any way: kept from this user, gone,
     * not a regular file, a hard link, its owner and ACL unreadable: skipped, never opened for its data.
     */
    @Test void anythingButAnAdministratorsFileInAnotherAccountsFolderIsSkipped() {
        List<java.util.function.Consumer<Fake>> cases = List.of(
                f -> f.entryOpen = new java.nio.file.NoSuchFileException("shared-server.properties"),
                f -> f.fileSecurity = new Security(ME, made()),
                f -> f.entryOpen = new java.nio.file.AccessDeniedException("shared-server.properties"),
                f -> f.entryOpen = new IOException("something else"),
                f -> f.fileSecurityFailure = new java.nio.file.AccessDeniedException("the file"),
                f -> f.fileSecurityFailure = new IOException("something else"),
                f -> f.entryAttributes = DIRECTORY,
                f -> f.entryAttributes = REPARSE_POINT,
                f -> f.links = 2);
        for (var c : cases) {
            var fake = new Fake();
            fake.folderSecurity = new Security(ME, made());
            c.accept(fake);
            var x = assertThrows(TrustedFile.Skipped.class, () -> read(fake), fake.calls::toString);
            assertTrue(x.getMessage().startsWith("is skipped, as another account made "), x.getMessage());
            assertFalse(fake.calls.contains("reopen"), fake.calls.toString());
        }
    }

    /** The squat, through the handles: refused, naming the folder's owner, never opened for its data. */
    @Test void anAdministratorsFileInAnotherAccountsFolderIsRefusedThroughTheHandles() {
        var fake = new Fake();
        fake.folderSecurity = new Security(ME, made());
        var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertTrue(x.getMessage().startsWith("belongs to Administrators (S-1-5-32-544), but its folder, " + FOLDER
                + ", belongs to " + ME), x.getMessage());
        assertEquals(List.of("openFolder", "security folder", "openEntry shared-server.properties", "security entry",
                "close entry", "close folder"), fake.calls);
    }

    /** In an administrator's right folder, what is wrong with the file is refused as it is, never opened for its data. */
    @Test void whatIsWrongInAnAdministratorsFolderIsRefusedAsItIs() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(inherited(USERS, MODIFY));
        List<java.util.function.Consumer<Fake>> cases = List.of(f -> f.fileSecurity = new Security(ME, fixed()),
                f -> f.fileSecurity = new Security(ADMINISTRATORS, dacl), f -> f.entryAttributes = DIRECTORY,
                f -> f.entryOpen = new java.nio.file.AccessDeniedException("shared-server.properties"),
                f -> f.entryOpen = new IOException("the disk"),
                f -> f.fileSecurityFailure = new java.nio.file.AccessDeniedException("the file"));
        List<String> said = List.of("belongs to " + ME + ", not Administrators", "can be written by Users",
                "isn't a regular file", "couldn't be examined (this user may not open it)",
                "couldn't be examined (the disk)", "couldn't be examined (its owner and access list couldn't be read");
        for (int i = 0; i < cases.size(); i++) {
            var fake = new Fake();
            cases.get(i).accept(fake);
            var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
            assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
            assertTrue(x.getMessage().startsWith(said.get(i)), x.getMessage());
            assertTrue(x.getMessage().endsWith(FILE_FIX), x.getMessage());
            assertFalse(fake.calls.contains("reopen"), fake.calls.toString());
        }
    }

    /**
     * Held open with no sharing, locked, or its oplock breaking, which any user who can read it can do: only the open
     * for its data and the read are tried again, within about two seconds, then it is blocked, carrying the file's key
     * for the account's cached copy.
     */
    @Test void aFileHeldOpenIsTriedAgainWithinTheBudgetThenBlocked() throws IOException {
        var fake = new Fake();
        fake.heldReopens = 1000;
        var x = assertThrows(TrustedFile.Blocked.class, () -> read(fake));
        assertEquals(HELD, x.getMessage());
        assertEquals(WindowsOwnership.key(fake.folderSecurity, new Info(0x20, 1, "00ab-5", fake.changeTime,
                fake.content.length), fake.fileSecurity), x.key());
        long slept = waits.stream().mapToLong(Long::longValue).sum();
        assertTrue(slept <= 2000 && slept >= 1500, "about two seconds: " + waits);
        assertEquals(waits.size() + 1, fake.calls.stream().filter("reopen"::equals).count());
        assertEquals(1, fake.calls.stream().filter("openEntry shared-server.properties"::equals).count(),
                "judged once; only the data opened again");
        // locked when read: the same
        waits.clear();
        var locked = new Fake();
        locked.heldReads = 1000;
        assertThrows(TrustedFile.Blocked.class, () -> read(locked));
        // let go while tried again: read
        waits.clear();
        var letGo = new Fake();
        letGo.heldReopens = 2;
        letGo.heldReads = 1;
        assertEquals("offline = true\n", read(letGo));
        assertEquals(List.of(50L, 100L, 150L), waits);
        // access denied to the data, or any other failure: refused as it is, not blocked
        var denied = new Fake();
        denied.reopenFailure = new java.nio.file.AccessDeniedException("the file");
        assertThrows(java.nio.file.AccessDeniedException.class, () -> read(denied));
    }

    /**
     * A call that never returns: past the budget it is cancelled from the caller's thread (CancelSynchronousIo on
     * Windows), and the file is blocked; every handle is still closed, by the thread that reads, once it returns.
     */
    @Test void aCallThatHangsIsCancelledAtTheDeadline() throws Exception {
        var fake = new Fake();
        fake.hang = new CountDownLatch(1);
        long start = System.nanoTime();
        var x = assertThrows(TrustedFile.Blocked.class,
                () -> WindowsOwnership.read(FILE, COULD, 1024, fake, new Timing(100, waits::add)));
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(HELD, x.getMessage());
        assertTrue(took >= 100 && took < 5000, took + " ms");
        assertTrue(fake.cancels >= 1, "cancelled");
        for (int i = 0; i < 100 && fake.open != 0; i++) Thread.sleep(20);
        assertEquals(0, fake.open, "every handle closed: " + fake.calls);
    }

    /** At most max bytes and one more are read, so that the reader sees one too long. */
    @Test void atMostOneByteMoreIsRead() throws IOException {
        var fake = new Fake();
        fake.content = new byte[5000];
        assertEquals(1025, WindowsOwnership.read(FILE, COULD, 1024, fake, timing()).bytes().length);
    }

    // ---- the calls, on Windows ----

    /**
     * ProgramData itself, as Windows sets it up: SYSTEM's, and any user may add a file or folder to it (Users'
     * {@code (CI)(WD,AD,WEA,WA)}), while CREATOR OWNER's full control is inherit-only. So it is no folder to keep the
     * file in itself, only to make one in. And SHGetKnownFolderPath's folder is the one the environment names.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void programDataAsWindowsHasIt() throws IOException {
        Path programData = WindowsOwnership.programData();
        assertEquals(Path.of(System.getenv("ProgramData")), programData, "the runner's, which nothing here moves");
        assertEquals(programData.resolve("fornax4j"), SharedLocations.machineConfigDir("Windows 11"));
        Security s = security(programData);
        assertEquals(SYSTEM, s.owner());
        assertNotNull(s.dacl());
        assertTrue(s.dacl().stream().anyMatch(a -> SYSTEM.equals(a.sid()) && a.type() == ACCESS_ALLOWED
                && (a.flags() & INHERIT_ONLY) == 0), s.toString());
        assertTrue(s.dacl().stream().anyMatch(a -> CREATOR_OWNER.equals(a.sid()) && (a.flags() & INHERIT_ONLY) != 0),
                s.toString());
        String why = unsafe(programData, true, s, COULD);
        assertNotNull(why, s.toString());
        assertTrue(why.contains("Users (S-1-5-32-545) can write"), why);
        assertFalse(why.contains("CREATOR OWNER"), why);
    }

    /**
     * A file in a folder of this user's (a temp folder, given to this user's own SID, as an elevated process's would
     * otherwise be Administrators') is skipped, never refused: another account made it, as a user could make
     * {@code %ProgramData%\fornax4j}. The shared server runs as if there were none, saying so.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void aFileInAUsersFolderIsSkipped() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("fornax4j"));
        Path f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        String me = mySid();
        assertEquals(0, icacls(dir.toString(), "/setowner", "*" + me));
        assertEquals(0, icacls(f.toString(), "/setowner", "*" + me));
        var x = assertThrows(TrustedFile.Skipped.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertTrue(x.getMessage().startsWith("is skipped, as another account made it: it belongs to " + me + ", and its "
                + "folder, " + dir + ", to " + me + ", not Administrators"), x.getMessage());
        assertTrue(x.getMessage().contains("an administrator should delete " + dir + " and re-create it"), x.getMessage());
        // none there: skipped too, saying another account made the folder
        var none = assertThrows(TrustedFile.Skipped.class,
                () -> TrustedFile.machine("the config", COULD).check(dir.resolve("none")));
        assertTrue(none.getMessage().startsWith("is skipped, as another account made its folder, " + dir), none.getMessage());
        // and through SharedLocations, as the shared server reads it: the defaults, and the warning
        var l = SharedLocations.resolve(dir, tmp.resolve("user"), "Windows 11", tmp.toString());
        assertFalse(l.offline(), "nothing in it is used");
        assertEquals(SharedLocations.DEFAULT, l.offlineFrom());
        assertEquals("the Fornax4j shared server's config " + f + " " + x.getMessage(), l.machineConfigNote());
    }

    /**
     * The docs' recipe, run as they say from an elevated prompt: mkdir, then {@code icacls /reset} and
     * {@code /inheritance:r /grant:r}, with no change of owner: an elevated process's folder and file are
     * Administrators' already. Its {@code /reset} matters: the folder this makes in the runner's temp folder has a rule
     * of its own, not inherited, giving the runner's account full control, which {@code /inheritance:r} leaves and
     * {@code /grant:r} replaces only for the SIDs it names. Only an elevated process makes Administrators' files, so
     * elsewhere this is skipped. GitHub's Windows runners are elevated: on CI it must run, never skip unseen.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void theDocsRecipeIsRead() throws Exception {
        Path dir = recipe();
        Path f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        assertEquals(ADMINISTRATORS, security(f).owner(), "written elevated: Administrators'");
        assertEquals(f, assertDoesNotThrow(() -> TrustedFile.machine("the config", COULD).check(f),
                () -> said(dir, f)), () -> said(dir, f));
        Path user = tmp.resolve("user");
        var l = SharedLocations.resolve(dir, user, "Windows 11", tmp.toString());
        assertTrue(l.offline());
        assertEquals(f.toString(), l.offlineFrom());
        assertNull(l.machineConfigNote());
        assertTrue(Files.isRegularFile(user.resolve(MachineConfigCache.FILE)), "a good read is cached");
        // Users given Modify on it: an administrator's own mistake, refused, never skipped
        assertEquals(0, icacls(f.toString(), "/grant", "*" + USERS + ":(M)"));
        var x = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertTrue(x.getMessage().startsWith("can be written by Users (S-1-5-32-545), who could"), x.getMessage());
        assertTrue(x.getMessage().endsWith("; to fix it, an administrator should delete " + f + " and write it again in "
                + dir + " from an elevated prompt"), x.getMessage());
        var refused = assertThrows(IllegalStateException.class, () -> SharedLocations.resolve(dir, user,
                "Windows 11", tmp.toString()));
        assertTrue(refused.getMessage().startsWith("the Fornax4j shared server's config " + f + " can be written by "),
                refused.getMessage());
        // fixed as the refusal says: deleted, and written again in the folder, whose ACL it inherits
        Files.delete(f);
        Files.writeString(f, "offline = true\n");
        assertEquals(f, TrustedFile.machine("the config", COULD).check(f), "fixed again: " + security(f));
        // the squat: the folder given to this user, as if they had made it first; the file still Administrators':
        // an administrator was involved, and whoever owns the folder can replace it: refused, never skipped
        assertEquals(0, icacls(dir.toString(), "/setowner", "*" + mySid()));
        var squat = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertFalse(squat instanceof TrustedFile.Skipped, squat.getMessage());
        assertTrue(squat.getMessage().startsWith("belongs to Administrators (S-1-5-32-544), but its folder, " + dir
                + ", belongs to " + mySid() + ", not Administrators, SYSTEM or TrustedInstaller: an administrator meant "
                + "to set the machine's config"), squat.getMessage());
        assertTrue(squat.getMessage().contains("an administrator should delete " + dir + " and everything in it"),
                squat.getMessage());
    }

    /**
     * A file held open by another program with no sharing, which any user who can read it can do, and one locked: the
     * metadata handles still judge it, and the data's open or read is blocked. With no copy in the account's cache it
     * is refused; after one good read it is served from the cache, with the warning. The real
     * {@code NtCreateFile} of an empty name relative to the file's handle reads the same file. Elevated only.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void aFileHeldOpenIsServedFromTheCacheAfterAGoodRead() throws Exception {
        Path dir = recipe();
        Path f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        Path user = tmp.resolve("user");
        Path cache = user.resolve(MachineConfigCache.FILE);
        // a reader that shares, as Java's do, stops nothing
        try (var reader = Files.newInputStream(f)) {
            assertNotNull(reader);
            assertEquals(f, TrustedFile.machine("the config", COULD).check(f), "a reader sharing it");
        }
        try (var held = holdWithNoSharing(f)) {
            assertTrue(held.isOpen());
            long start = System.nanoTime();
            var x = assertThrows(IllegalStateException.class, () -> SharedLocations.resolve(dir, user, "Windows 11",
                    tmp.toString()), () -> said(dir, f));
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(x.getMessage().contains(HELD), x.getMessage());
            assertTrue(x.getMessage().contains("this account has no copy"), x.getMessage());
            assertTrue(took >= 1500 && took < 10_000, "tried again for about two seconds: " + took + " ms");
            assertFalse(Files.exists(cache));
        }
        var good = SharedLocations.resolve(dir, user, "Windows 11", tmp.toString());
        assertTrue(good.offline(), "let go: read through the file's own handle, opened again by no name");
        assertNull(good.machineConfigNote());
        assertTrue(Files.isRegularFile(cache));
        try (var held = holdWithNoSharing(f)) {
            assertTrue(held.isOpen());
            var l = SharedLocations.resolve(dir, user, "Windows 11", tmp.toString());
            assertTrue(l.offline(), "from the cache");
            assertEquals(f.toString(), l.offlineFrom());
            assertNotNull(l.machineConfigNote());
            assertTrue(l.machineConfigNote().contains("is held open, or locked, by another program")
                    && l.machineConfigNote().contains(cache.toString()), l.machineConfigNote());
        }
        // a byte range locked: the read is blocked, and the cache serves too
        try (var ch = java.nio.channels.FileChannel.open(f, java.nio.file.StandardOpenOption.READ,
                java.nio.file.StandardOpenOption.WRITE); var lock = ch.lock()) {
            assertTrue(lock.isValid());
            var l = SharedLocations.resolve(dir, user, "Windows 11", tmp.toString());
            assertTrue(l.offline());
            assertNotNull(l.machineConfigNote());
        }
        // the file changed: the copy is of another, so a held file is refused again
        Files.writeString(f, "offline = true\nallow-cpu = false\n");
        try (var held = holdWithNoSharing(f)) {
            assertTrue(held.isOpen());
            assertThrows(IllegalStateException.class, () -> SharedLocations.resolve(dir, user, "Windows 11",
                    tmp.toString()));
        }
    }

    /**
     * A folder made with a plain mkdir in ProgramData, from an elevated prompt: Administrators', but ProgramData's
     * rules let Users add to it. Refused for its ACL even empty, the refusal giving the docs' icacls; never skipped.
     * Elevated only, as {@link #theDocsRecipeIsRead}.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void anEmptyFolderMadeWithPlainMkdirIsRefusedForItsAcl() throws Exception {
        assumeElevated();
        Path dir = WindowsOwnership.programData().resolve("fornax4j-test-" + ProcessHandle.current().pid() + "-"
                + System.nanoTime());
        Files.createDirectory(dir);
        try {
            Path f = dir.resolve(SharedLocations.FILE);
            var x = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f),
                    () -> said(dir, f));
            assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
            assertTrue(x.getMessage().startsWith("is in a folder, " + dir + ", that Users (S-1-5-32-545) can write"),
                    x.getMessage());
            assertTrue(x.getMessage().contains("icacls \"" + dir + "\" /reset"), x.getMessage());
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    /** The docs' recipe in a temp folder: mkdir elevated, then icacls /reset and /inheritance:r /grant:r. */
    private Path recipe() throws Exception {
        assumeElevated();
        Path dir = Files.createDirectories(tmp.resolve("fornax4j"));
        assertEquals(ADMINISTRATORS, security(dir).owner(), "made elevated: Administrators'");
        assertEquals(0, icacls(dir.toString(), "/reset"));
        assertEquals(0, icacls(dir.toString(), "/inheritance:r", "/grant:r", "*S-1-5-18:(OI)(CI)F",
                "*S-1-5-32-544:(OI)(CI)F", "*S-1-5-32-545:(OI)(CI)RX"));
        return dir;
    }

    /** {@code f} opened to read, sharing nothing, as another program could. */
    private static java.nio.channels.SeekableByteChannel holdWithNoSharing(Path f) throws IOException {
        return Files.newByteChannel(f, java.nio.file.StandardOpenOption.READ,
                com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE,
                com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE);
    }

    private static void assumeElevated() throws Exception {
        boolean elevated = elevated();
        if ("true".equals(System.getenv("CI"))) assertTrue(elevated, "CI's Windows runner isn't elevated: this would skip");
        assumeTrue(elevated, "not elevated: can't make an Administrators' folder");
    }

    /** What Windows says of {@code dir} and {@code f}, and the check's refusal, printed for CI's log. */
    private static String said(Path dir, Path f) {
        StringBuilder s = new StringBuilder();
        for (Path p : List.of(dir, f)) {
            s.append(p).append(": ");
            try {
                s.append(security(p));
            } catch (IOException e) {
                s.append(e);
            }
            s.append("; ");
        }
        try {
            TrustedFile.machine("the config", COULD).check(f);
        } catch (Exception e) {
            s.append("check: ").append(e);
        }
        System.err.println(s);   // shown in CI's log (showStandardStreams), where the failure's message isn't
        return s.toString();
    }

    private static int icacls(String... args) throws Exception {
        var command = new ArrayList<>(List.of("icacls"));
        command.addAll(List.of(args));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "icacls hung");
        if (p.exitValue() != 0) System.err.println("icacls " + String.join(" ", args) + ": " + out);
        return p.exitValue();
    }

    /** Whether this process is elevated: its token's integrity level is High (S-1-16-12288) or System (S-1-16-16384). */
    private static boolean elevated() throws Exception {
        Process p = new ProcessBuilder("whoami", "/groups", "/fo", "csv", "/nh").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "whoami hung");
        assertEquals(0, p.exitValue(), out);
        return out.contains("\"S-1-16-12288\"") || out.contains("\"S-1-16-16384\"");
    }

    /** This process's user's SID, as {@code whoami /user /fo csv /nh} prints it: {@code "machine\name","S-1-5-21-..."}. */
    private static String mySid() throws Exception {
        Process p = new ProcessBuilder("whoami", "/user", "/fo", "csv", "/nh").start();
        String out = new String(p.getInputStream().readAllBytes()).strip();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out.substring(out.lastIndexOf(",\"") + 2, out.length() - 1);
    }
}
