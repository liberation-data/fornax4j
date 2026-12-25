package org.fornax4j.api.internal;

import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.internal.WindowsOwnership.Ace;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.fornax4j.api.internal.WindowsOwnership.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The Windows check of a machine-wide file (#1269): its rules over the owner and DACL as plain data, and the reading of
 * Windows' SID and ACL layouts, on any OS; the calls themselves, on Windows only (CI's Windows job runs this class).
 */
class WindowsOwnershipTest {
    @TempDir Path tmp;

    static final String ME = "S-1-5-21-1004336348-1177238915-682003330-1001", AUTHENTICATED_USERS = "S-1-5-11",
            CREATOR_OWNER = "S-1-3-0";
    static final String COULD = "move the shared server's data and models";
    /** The file within its folder, so that it has one on any OS, where {@code C:\\...} is a single name. */
    static final Path FOLDER = Path.of("C:\\ProgramData\\fornax4j"), FILE = FOLDER.resolve("shared-server.properties");
    static final int FULL = 0x1F01FF, READ_EXECUTE = 0x1200A9, MODIFY = 0x1301BF;

    static Ace allow(String sid, int mask) { return new Ace(ACCESS_ALLOWED, 0, mask, sid); }

    static Ace inherited(String sid, int mask) { return new Ace(ACCESS_ALLOWED, INHERITED, mask, sid); }

    /** What a folder an administrator made and fixed as the docs say has: SYSTEM and Administrators full, Users read. */
    static List<Ace> fixed() {
        return List.of(allow(SYSTEM, FULL), allow(ADMINISTRATORS, FULL), allow(USERS, READ_EXECUTE));
    }

    /** The fixes a refusal names: delete and make again, never icacls (a handle opened before would keep writing). */
    static final String FOLDER_FIX = "; to fix it, an administrator should delete " + FOLDER + " and re-create it as "
            + "the docs say (" + DOCS + ")",
            FILE_FIX = "; to fix it, an administrator should delete " + FILE + " and write it again in " + FOLDER;

    static String file(String owner, List<Ace> dacl) { return unsafe(FILE, false, new Security(owner, dacl), COULD); }

    static String folder(String owner, List<Ace> dacl) { return unsafe(FOLDER, true, new Security(owner, dacl), COULD); }

    @Test void anAdministratorsFileIsTaken() {
        assertNull(file(ADMINISTRATORS, fixed()));
        assertNull(folder(ADMINISTRATORS, fixed()));
        assertNull(file(SYSTEM, fixed()), "LocalSystem's");
        assertNull(file(TRUSTED_INSTALLER, fixed()), "TrustedInstaller's");
        assertNull(file(ADMINISTRATORS, List.of()), "an empty DACL: no one but its owner");
    }

    @Test void aUsersFolderIsRefused() {
        String why = folder(ME, fixed());
        assertEquals("is in a folder, " + FOLDER + ", that belongs to " + ME + ", not Administrators, SYSTEM or "
                + "TrustedInstaller: " + ME + " could put a file of their own in its place" + FOLDER_FIX, why);
        String file = file(ME, fixed());
        assertTrue(file.startsWith("belongs to " + ME + ", not Administrators, SYSTEM or TrustedInstaller: " + ME
                + " could " + COULD + FILE_FIX), file);
        assertTrue(file(null, fixed()).startsWith("belongs to no one, "), "no owner at all");
    }

    /** A user-made folder in ProgramData: its maker owns it, and CREATOR OWNER's rule became one for them. */
    @Test void aUserMadeFolderIsRefusedForAllThatIsWrong() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(inherited(ME, FULL));
        dacl.add(new Ace(ACCESS_ALLOWED, INHERITED | INHERIT_ONLY | 0x3, 0x10000000, CREATOR_OWNER));
        String why = folder(ME, dacl);
        assertTrue(why.startsWith("is in a folder, " + FOLDER + ", that belongs to " + ME), why);
        assertTrue(why.endsWith(FOLDER_FIX), why);
    }

    @Test void aFileOthersCanWriteIsRefused() {
        for (String sid : List.of(USERS, AUTHENTICATED_USERS, ME, "S-1-1-0"))
            for (int right : new int[] {FILE_WRITE_DATA, FILE_APPEND_DATA, DELETE, WRITE_DAC, WRITE_OWNER, GENERIC_ALL,
                    GENERIC_WRITE, MODIFY, FULL}) {
                var dacl = new ArrayList<>(fixed());
                dacl.add(inherited(sid, right));
                String why = file(ADMINISTRATORS, dacl);
                assertNotNull(why, sid + " " + Integer.toHexString(right));
                assertEquals("can be written by " + name(sid) + ", who could " + COULD + FILE_FIX, why);
            }
        assertEquals("can be written by Users (S-1-5-32-545), who could " + COULD + FILE_FIX,
                file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), inherited(USERS, MODIFY))));
    }

    /** Everyone who can write is named, whether the right is given on the file itself or inherited. */
    @Test void everyWriterIsNamed() {
        String why = file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), allow(AUTHENTICATED_USERS, GENERIC_WRITE),
                inherited(ME, DELETE)));
        assertEquals("can be written by Authenticated Users (S-1-5-11), " + ME + ", who could " + COULD + FILE_FIX, why);
    }

    /** Reading, and what no one may do with a file (attributes, extended attributes), isn't writing it. */
    @Test void readingIsNotWriting() {
        assertNull(file(ADMINISTRATORS, List.of(allow(USERS, READ_EXECUTE), allow(AUTHENTICATED_USERS, 0x100 | 0x10))));
    }

    /**
     * FILE_WRITE_ATTRIBUTES on a folder lets its reparse point be set, making it a link to a folder of theirs: a write
     * there. On a file it changes only its times and read-only flag (readingIsNotWriting).
     */
    @Test void writeAttributesCountsOnAFolder() {
        var dacl = List.of(allow(SYSTEM, FULL), allow(USERS, READ_EXECUTE | FILE_WRITE_ATTRIBUTES));
        assertEquals("is in a folder, " + FOLDER + ", that Users (S-1-5-32-545) can write: they could put a file of "
                + "their own in its place" + FOLDER_FIX, folder(ADMINISTRATORS, dacl));
        assertNull(file(ADMINISTRATORS, dacl));
        // as ProgramData itself gives Users: add a file or folder, write extended attributes and attributes
        var programData = List.of(allow(SYSTEM, FULL), allow(USERS, 0x100 | 0x10 | READ_EXECUTE));
        assertNotNull(folder(ADMINISTRATORS, programData));
    }

    // ---- what follows: skip, refuse or read (decide) ----

    static final String SKIP_FIX = "; to fix it, an administrator should delete " + FOLDER + " and re-create it as the "
            + "docs say (" + DOCS + ")";
    static final String NOT_USED = ", so nothing in it is used: the shared server runs as if there were no machine's config";

    static Outcome decide(Security folder, Security file) { return WindowsOwnership.decide(FOLDER, folder, FILE, file, COULD); }

    /** A folder of the user who made it: CREATOR OWNER's rule became one for them. */
    static List<Ace> made() {
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        return made;
    }

    /** Row 1: a folder whose security this user can't read shows no administrator's word: skipped. */
    @Test void aFolderWhoseSecurityCantBeReadIsSkipped() {
        var o = decide(null, null);
        assertTrue(o.skip());
        assertEquals("is skipped: who owns its folder, " + FOLDER + ", can't be read by this user, as it could be if an "
                + "administrator had made it as the docs say, so another account may have made it, or an administrator "
                + "kept Users from reading it" + NOT_USED + SKIP_FIX, o.why());
        assertTrue(decide(null, new Security(ADMINISTRATORS, fixed())).skip(), "decided before the file");
    }

    /**
     * Row 1: another account's folder, with no file in it, or one that isn't an administrator's, or one that couldn't
     * be examined: nothing shows an administrator's word, so it is skipped, never refused: any user can make the folder.
     */
    @Test void anotherAccountsFolderWithNoAdministratorsFileIsSkipped() {
        var o = decide(new Security(ME, made()), new Security(ME, made()));
        assertFalse(o.read());
        assertTrue(o.skip());
        assertEquals("is skipped, as another account made it: it belongs to " + ME + ", and its folder, " + FOLDER
                + ", to " + ME + ", not Administrators, SYSTEM or TrustedInstaller" + NOT_USED + SKIP_FIX, o.why());
        assertTrue(decide(new Security(ME, made()), new Security(null, fixed())).why()
                .startsWith("is skipped, as another account made it: it belongs to no one, "), "no owner at all");
        // none there, or one kept from this user: skipped by the folder alone
        o = decide(new Security(ME, made()), null);
        assertTrue(o.skip());
        assertEquals("is skipped, as another account made its folder, " + FOLDER + ": the folder belongs to " + ME
                + ", not Administrators, SYSTEM or TrustedInstaller" + NOT_USED + SKIP_FIX, o.why());
    }

    /** What the squat's refusal says: who owns the folder, that an administrator meant it, and to make the folder again. */
    static String squat(String folderOwner) {
        return "belongs to Administrators (S-1-5-32-544), but its folder, " + FOLDER + ", belongs to " + folderOwner
                + ", not Administrators, SYSTEM or TrustedInstaller: an administrator meant to set the machine's "
                + "config, but whoever owns the folder could swap the file for one of their own" + FOLDER_FIX;
    }

    /**
     * Row 2, the squat: a user made the folder before an administrator did, and an administrator later wrote the file
     * into it. The file shows an administrator's word, which binds every account, so it is refused, never skipped; but
     * whoever made the folder could swap it, so it isn't read either.
     */
    @Test void anAdministratorsFileInAnotherAccountsFolderIsRefused() {
        var o = decide(new Security(ME, made()), new Security(ADMINISTRATORS, fixed()));
        assertFalse(o.read());
        assertFalse(o.skip());
        assertEquals(squat(ME), o.why());
        // whatever the file's ACL: whoever owns the folder decides what is in it anyway
        assertFalse(decide(new Security(ME, made()), new Security(SYSTEM, made())).skip());
        assertFalse(decide(new Security(null, fixed()), new Security(TRUSTED_INSTALLER, fixed())).skip());
    }

    /** Row 4: an administrator's right folder with a file another account owns: only an administrator could allow it. */
    @Test void aFileAnotherAccountOwnsInAnAdministratorsFolderIsRefused() {
        var o = decide(new Security(ADMINISTRATORS, fixed()), new Security(ME, fixed()));
        assertFalse(o.read());
        assertFalse(o.skip());
        assertEquals("belongs to " + ME + ", not Administrators, SYSTEM or TrustedInstaller: " + ME + " could " + COULD
                + FILE_FIX, o.why());
        assertTrue(decide(new Security(ADMINISTRATORS, fixed()), new Security(null, fixed())).why()
                .startsWith("belongs to no one, "), "no owner at all");
    }

    /**
     * A skip's only fix is to delete the folder and make it again: whoever made it may hold a handle opened while it was
     * theirs, to it or to a file in it, and Windows checks access only when a handle is opened, so an icacls that sets
     * the owner and ACL right would leave them writing a file that is then read.
     */
    @Test void aSkipsFixIsToDeleteTheFolderNeverIcacls() {
        for (var o : List.of(decide(null, null), decide(new Security(ME, made()), new Security(ME, made())),
                decide(new Security(ME, made()), null))) {
            assertTrue(o.skip());
            assertFalse(o.why().contains("icacls"), o.why());
            assertTrue(o.why().endsWith(SKIP_FIX), o.why());
        }
    }

    /** Both owners right, but an ACL lets others write: an administrator's own mistake, refused with its fix. */
    @Test void anAdministratorsFileOthersCanWriteIsRefused() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(inherited(USERS, MODIFY));
        var o = decide(new Security(ADMINISTRATORS, fixed()), new Security(ADMINISTRATORS, dacl));
        assertFalse(o.read());
        assertFalse(o.skip());
        assertEquals(file(ADMINISTRATORS, dacl), o.why());
        assertTrue(o.why().startsWith("can be written by Users (S-1-5-32-545), who could " + COULD), o.why());
        o = decide(new Security(SYSTEM, dacl), new Security(ADMINISTRATORS, fixed()));
        assertFalse(o.skip(), "the folder's ACL: refused too");
        assertTrue(o.why().startsWith("is in a folder, " + FOLDER + ", that Users (S-1-5-32-545) can write"), o.why());
    }

    /** What ProgramData gives a folder made in it with a plain mkdir: Users may add files and folders to it. */
    static List<Ace> plainMkdir() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(inherited(USERS, FILE_WRITE_DATA | FILE_APPEND_DATA));
        return dacl;
    }

    static final String FOLDER_REFUSAL = "is in a folder, " + FOLDER + ", that Users (S-1-5-32-545) can write: they "
            + "could put a file of their own in its place" + FOLDER_FIX;

    /**
     * An administrator's folder that Users may add to: whatever is in it is refused for the folder's ACL, the
     * administrator's own mistake, never for what a user may have put there: a directory or junction under its name, a
     * file they keep from this user, or one they own, which would otherwise be skipped.
     */
    @Test void aFolderOthersCanAddToIsRefusedForItsAclWhateverIsInIt() {
        var folder = new Security(ADMINISTRATORS, plainMkdir());
        for (Security file : java.util.Arrays.asList(null, new Security(ME, fixed()), new Security(ADMINISTRATORS, fixed()),
                new Security(ADMINISTRATORS, List.of(allow(USERS, MODIFY))))) {
            var o = decide(folder, file);
            assertFalse(o.read(), String.valueOf(file));
            assertFalse(o.skip(), String.valueOf(file));
            assertEquals(FOLDER_REFUSAL, o.why());
        }
    }

    /** A folder only an administrator can add to: what is in it that can't be examined is theirs, refused as it is. */
    @Test void anUnexaminableEntryInAFolderOnlyAnAdministratorCanAddToIsRefused() {
        var o = decide(new Security(ADMINISTRATORS, fixed()), null);
        assertFalse(o.read());
        assertFalse(o.skip());
        assertEquals("isn't a regular file whose owner and access list this user can read, in a folder only an "
                + "administrator can add to" + FILE_FIX, o.why());
    }

    /** No refusal's fix is icacls: whoever could write may hold a handle opened before the ACL is set right. */
    @Test void noRefusalsFixIsIcacls() {
        var made = made();
        var refusals = List.of(decide(new Security(ADMINISTRATORS, plainMkdir()), null),
                decide(new Security(ME, made), new Security(ADMINISTRATORS, fixed())),
                decide(new Security(ADMINISTRATORS, fixed()), new Security(ME, fixed())),
                decide(new Security(ADMINISTRATORS, fixed()), null),
                decide(new Security(ADMINISTRATORS, fixed()), new Security(ADMINISTRATORS, made)),
                decide(new Security(SYSTEM, null), new Security(ADMINISTRATORS, fixed())),
                decide(new Security(ADMINISTRATORS, fixed()), new Security(ADMINISTRATORS, null)),
                decide(new Security(ADMINISTRATORS, fixed()), new Security(SYSTEM, List.of(new Ace(0x11, 0, 0, null)))));
        for (var o : refusals) {
            assertFalse(o.read() || o.skip(), o.toString());
            assertFalse(o.why().contains("icacls"), o.why());
            assertTrue(o.why().endsWith(FOLDER_FIX) || o.why().endsWith(FILE_FIX), o.why());
        }
        for (String why : List.of(folder(ME, made), file(ME, made)))
            assertFalse(why.contains("icacls"), why);
    }

    @Test void anAdministratorsFileAndFolderAreRead() {
        var o = decide(new Security(ADMINISTRATORS, fixed()), new Security(TRUSTED_INSTALLER, fixed()));
        assertTrue(o.read());
        assertNull(o.why());
        assertFalse(o.skip());
    }

    /** FILE_DELETE_CHILD deletes or renames what is in a folder: refused there, meaningless on a file. */
    @Test void deleteChildCountsOnlyOnAFolder() {
        var dacl = List.of(allow(SYSTEM, FULL), allow(USERS, READ_EXECUTE | FILE_DELETE_CHILD));
        assertEquals("is in a folder, " + FOLDER + ", that Users (S-1-5-32-545) can write: they could put a file of "
                + "their own in its place" + FOLDER_FIX, folder(ADMINISTRATORS, dacl));
        assertNull(file(ADMINISTRATORS, dacl));
    }

    /** CREATOR OWNER's rule is for what is made in the folder, marked inherit-only: it gives no one the folder itself. */
    @Test void anInheritOnlyCreatorOwnerRuleIsPassedOver() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(new Ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x3, GENERIC_ALL, CREATOR_OWNER));
        dacl.add(new Ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x2, FILE_WRITE_DATA, USERS));
        assertNull(folder(ADMINISTRATORS, dacl));
        assertNull(file(ADMINISTRATORS, dacl));
        // one that applies to the object itself is checked, whoever it names
        dacl.add(new Ace(ACCESS_ALLOWED, 0x3, GENERIC_ALL, CREATOR_OWNER));
        assertTrue(folder(ADMINISTRATORS, dacl).contains("CREATOR OWNER (S-1-3-0) can write"), folder(ADMINISTRATORS, dacl));
    }

    @Test void aNullDaclIsRefused() {
        assertEquals("has no access list (a NULL DACL), so anyone can write it: they could " + COULD + FILE_FIX,
                file(ADMINISTRATORS, null));
        assertEquals("is in a folder, " + FOLDER + ", that has no access list (a NULL DACL), so anyone can write it: they "
                + "could put a file of their own in its place" + FOLDER_FIX, folder(SYSTEM, null));
    }

    /** A deny rule never makes a grant safe, and is no grant itself: the check never weighs rules' order. */
    @Test void denyRulesArePassedOver() {
        assertNull(file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), new Ace(ACCESS_DENIED, 0, FULL, USERS))));
        assertNotNull(file(ADMINISTRATORS, List.of(new Ace(ACCESS_DENIED, 0, FULL, USERS), allow(USERS, FULL))));
    }

    /** The object and callback kinds of allow rule are checked as the plain one; a kind of rule it doesn't know, refused. */
    @Test void otherKindsOfRule() {
        for (int type : new int[] {ACCESS_ALLOWED_OBJECT, ACCESS_ALLOWED_CALLBACK, ACCESS_ALLOWED_CALLBACK_OBJECT})
            assertNotNull(file(ADMINISTRATORS, List.of(new Ace(type, 0, GENERIC_WRITE, USERS))), "type " + type);
        String why = file(ADMINISTRATORS, List.of(allow(SYSTEM, FULL), new Ace(0x11, 0, 0, null)));
        assertEquals("has an access rule of a type Fornax4j doesn't check (0x11): someone else might " + COULD + FILE_FIX,
                why);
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
                ace(ACCESS_DENIED, 0, FULL, 0, sid(1, 0)));
        assertEquals(List.of(new Ace(ACCESS_ALLOWED, INHERITED, FULL, SYSTEM),
                new Ace(ACCESS_ALLOWED, INHERIT_ONLY | 0x3, GENERIC_ALL, CREATOR_OWNER),
                new Ace(ACCESS_ALLOWED_OBJECT, 0, FILE_WRITE_DATA, USERS),
                new Ace(ACCESS_ALLOWED_OBJECT, 0, DELETE, AUTHENTICATED_USERS),
                new Ace(ACCESS_DENIED, 0, FULL, "S-1-1-0")), aces(acl));
        assertEquals(List.of(), aces(acl(0)));
        byte[] unknown = acl(0, ace(0x11, 0, 1, 0, sid(16, 4096)));
        assertEquals(List.of(new Ace(0x11, 0, 1, null)), aces(unknown), "a kind not checked: its SID isn't read");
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

    // ---- read's order, through handles, with what Windows would say given in its place ----

    /**
     * Windows' handles, faked: what each call says, and each call made, in order. Every handle it opens is counted
     * until it is closed, so a test sees that read closes them all, whatever the outcome.
     */
    static final class Fake implements Handles {
        IOException folderOpen, folderSecurityFailure, entryOpen, fileSecurityFailure;
        int folderAttributes = DIRECTORY, entryAttributes = 0x20, links = 1;   // FILE_ATTRIBUTE_ARCHIVE: a plain file
        Security folderSecurity = new Security(ADMINISTRATORS, fixed()), fileSecurity = new Security(ADMINISTRATORS, fixed());
        byte[] content = "offline = true\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        /** How many tries, from the first, find the file held open, and how many find it locked when read. */
        int heldOpens, heldReads;
        final List<String> calls = new ArrayList<>();
        int open;

        @Override public Handle openFolder(Path folder) throws IOException {
            assertEquals(FOLDER, folder);
            calls.add("openFolder");
            if (folderOpen != null) throw folderOpen;
            return handle("folder", folderAttributes, 1);
        }

        @Override public Handle openEntry(Handle folder, String name) throws IOException {
            assertEquals("folder", ((Counted) folder).what(), "opened in the folder's handle");
            calls.add("openEntry " + name);
            if (heldOpens > 0) {
                heldOpens--;
                throw new Held(name);
            }
            if (entryOpen != null) throw entryOpen;
            return handle("file", entryAttributes, links);
        }

        @Override public Security security(Handle h) throws IOException {
            String what = ((Counted) h).what();
            calls.add("security " + what);
            if (what.equals("folder")) {
                if (folderSecurityFailure != null) throw folderSecurityFailure;
                return folderSecurity;
            }
            if (fileSecurityFailure != null) throw fileSecurityFailure;
            return fileSecurity;
        }

        @Override public byte[] read(Handle h, int max) throws IOException {
            assertEquals("file", ((Counted) h).what(), "read from the file's handle");
            calls.add("read");
            if (heldReads > 0) {
                heldReads--;
                throw new Held("the file");
            }
            return java.util.Arrays.copyOf(content, Math.min(content.length, max + 1));
        }

        /** A handle, counted open until closed. */
        final class Counted implements Handle {
            private final String what;
            private final int attributes, links;
            private boolean closed;

            Counted(String what, int attributes, int links) {
                this.what = what;
                this.attributes = attributes;
                this.links = links;
            }

            String what() { return what; }

            @Override public int attributes() { return attributes; }

            @Override public int links() { return links; }

            @Override public void close() {
                assertFalse(closed, "closed twice");
                closed = true;
                open--;
                calls.add("close " + what);
            }
        }

        private Handle handle(String what, int attributes, int links) {
            open++;
            return new Counted(what, attributes, links);
        }
    }

    /** What a refusal for an administrator's folder {@code dir} that Users can add to says. */
    static String folderRefusal(Path dir) {
        return "is in a folder, " + dir + ", that Users (S-1-5-32-545) can write: they could put a file of their own in "
                + "its place; to fix it, an administrator should delete " + dir + " and re-create it as the docs say ("
                + DOCS + ")";
    }

    /** The waits read makes between tries of a file held open. */
    final List<Long> waits = new ArrayList<>();

    /** {@code read} of {@link #FILE} through {@code fake}, as text; every handle closed after, whatever the outcome. */
    String read(Fake fake) throws IOException {
        try {
            byte[] b = WindowsOwnership.read(FILE, COULD, 1024, fake, waits::add);
            return b == null ? null : new String(b, java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            assertEquals(0, fake.open, "every handle closed: " + fake.calls);
        }
    }

    /** The docs' folder and file: checked and read through one handle each, the file opened in the folder's. */
    @Test void anAdministratorsFileIsReadThroughTheHandleItWasCheckedBy() throws IOException {
        var fake = new Fake();
        assertEquals("offline = true\n", read(fake));
        assertEquals(List.of("openFolder", "security folder", "openEntry shared-server.properties",
                "security file", "read", "close file", "close folder"), fake.calls);
        assertEquals(List.of(), waits);
    }

    /** No folder, or something there that isn't a folder, or no file in an administrator's folder: no config. */
    @Test void noFolderOrNoFileIsNoConfig() throws IOException {
        var fake = new Fake();
        fake.folderOpen = new java.nio.file.NoSuchFileException("fornax4j");
        assertNull(read(fake));
        fake = new Fake();
        fake.folderAttributes = 0x20;
        assertNull(read(fake), "a file named as the folder");
        assertEquals(List.of("openFolder", "close folder"), fake.calls);
        fake = new Fake();
        fake.entryOpen = new java.nio.file.NoSuchFileException("shared-server.properties");
        assertNull(read(fake));
        fake.folderSecurity = new Security(ADMINISTRATORS, plainMkdir());
        assertNull(read(fake), "and in one others can add to: nothing to refuse");
    }

    /** Row 1: the folder a link or junction, or one whose security can't be read: skipped, before its entry is opened. */
    @Test void aFolderThatIsALinkOrUnreadableIsSkipped() throws IOException {
        var fake = new Fake();
        fake.folderAttributes = DIRECTORY | REPARSE_POINT;
        var x = assertThrows(TrustedFile.Skipped.class, () -> read(fake));
        assertTrue(x.getMessage().startsWith("is skipped: its folder, " + FOLDER + ", is a link or junction"),
                x.getMessage());
        assertEquals(List.of("openFolder", "close folder"), fake.calls);
        var denied = new Fake();
        denied.folderOpen = new java.nio.file.AccessDeniedException("fornax4j");
        x = assertThrows(TrustedFile.Skipped.class, () -> read(denied));
        assertTrue(x.getMessage().startsWith("is skipped: who owns its folder, " + FOLDER + ", can't be read"),
                x.getMessage());
        var unreadable = new Fake();
        unreadable.folderSecurityFailure = new java.nio.file.AccessDeniedException("fornax4j");
        x = assertThrows(TrustedFile.Skipped.class, () -> read(unreadable));
        assertTrue(x.getMessage().startsWith("is skipped: who owns its folder, " + FOLDER + ", can't be read"),
                x.getMessage());
        assertFalse(unreadable.calls.contains("openEntry shared-server.properties"), unreadable.calls.toString());
    }

    /**
     * Row 1: another account's folder, with no file, one of theirs, or one that fails in any way: kept from this user,
     * held open, gone, not a regular file, a hard link: skipped, never refused, never tried again, never read.
     */
    @Test void anythingButAnAdministratorsFileInAnotherAccountsFolderIsSkipped() throws IOException {
        List<java.util.function.Consumer<Fake>> cases = List.of(
                f -> f.entryOpen = new java.nio.file.NoSuchFileException("shared-server.properties"),
                f -> f.fileSecurity = new Security(ME, made()),
                f -> f.entryOpen = new java.nio.file.AccessDeniedException("shared-server.properties"),
                f -> f.entryOpen = new IOException("something else"),
                f -> f.heldOpens = 100,
                f -> f.fileSecurityFailure = new java.nio.file.AccessDeniedException("the file"),
                f -> f.fileSecurityFailure = new IOException("something else"),
                f -> f.entryAttributes = DIRECTORY,
                f -> f.entryAttributes = REPARSE_POINT,
                f -> f.links = 2);   // a hard link the folder's maker made to an administrator's file elsewhere
        for (var c : cases) {
            var fake = new Fake();
            fake.folderSecurity = new Security(ME, made());
            c.accept(fake);
            var x = assertThrows(TrustedFile.Skipped.class, () -> read(fake), fake.calls::toString);
            assertTrue(x.getMessage().startsWith("is skipped, as another account made "), x.getMessage());
            assertFalse(fake.calls.contains("read"), fake.calls.toString());
        }
        assertEquals(List.of(), waits, "a file held open there is skipped at once");
    }

    /**
     * Row 2, through the handles: an administrator's file in another account's folder is refused, naming the folder's
     * owner, and never read.
     */
    @Test void anAdministratorsFileInAnotherAccountsFolderIsRefusedThroughTheHandles() {
        var fake = new Fake();
        fake.folderSecurity = new Security(ME, made());
        var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals(squat(ME), x.getMessage());
        assertEquals(List.of("openFolder", "security folder", "openEntry shared-server.properties",
                "security file", "close file", "close folder"), fake.calls);
    }

    /**
     * Row 3: an administrator's folder that Users may add to, as a plain mkdir in ProgramData makes it: whatever is
     * under the file's name, a directory, a file kept from this user, one held open or a user's, is refused for the
     * folder's ACL, never tried again.
     */
    @Test void anythingInAFolderOthersCanAddToIsRefusedForTheFolder() {
        List<java.util.function.Consumer<Fake>> cases = List.of(f -> {}, f -> f.entryAttributes = DIRECTORY,
                f -> f.entryOpen = new java.nio.file.AccessDeniedException("shared-server.properties"),
                f -> f.heldOpens = 100, f -> f.fileSecurity = new Security(ME, fixed()));
        for (var c : cases) {
            var fake = new Fake();
            fake.folderSecurity = new Security(ADMINISTRATORS, plainMkdir());
            c.accept(fake);
            var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
            assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
            assertEquals(FOLDER_REFUSAL, x.getMessage());
        }
        assertEquals(List.of(), waits);
    }

    /**
     * Rows 4 and 5: an administrator's right folder: a file another account owns, one others can write, a directory, or
     * one kept from this user, is an administrator's own doing, refused as it is, never read.
     */
    @Test void whatIsWrongInAnAdministratorsFolderIsRefusedAsItIs() {
        var dacl = new ArrayList<>(fixed());
        dacl.add(inherited(USERS, MODIFY));
        List<java.util.function.Consumer<Fake>> cases = List.of(f -> f.fileSecurity = new Security(ME, fixed()),
                f -> f.fileSecurity = new Security(ADMINISTRATORS, dacl), f -> f.entryAttributes = DIRECTORY,
                f -> f.entryOpen = new java.nio.file.AccessDeniedException("shared-server.properties"),
                f -> f.fileSecurityFailure = new java.nio.file.AccessDeniedException("the file"));
        List<String> said = List.of("belongs to " + ME + ", not Administrators", "can be written by Users",
                "isn't a regular file", "isn't a regular file", "isn't a regular file");
        for (int i = 0; i < cases.size(); i++) {
            var fake = new Fake();
            cases.get(i).accept(fake);
            var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
            assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
            assertTrue(x.getMessage().startsWith(said.get(i)), x.getMessage());
            assertTrue(x.getMessage().endsWith(FILE_FIX), x.getMessage());
            assertFalse(fake.calls.contains("read"), fake.calls.toString());
        }
        // what else fails there, as no outcome: said as it is
        var fake = new Fake();
        fake.entryOpen = new IOException("the disk");
        assertEquals("the disk", assertThrows(IOException.class, () -> read(fake)).getMessage());
    }

    /**
     * Row 7, the lock rule: the file right, but held open with no sharing, or locked, by another program, which any user
     * who can read it can do. Tried again, about two seconds in all, then refused for this server, naming no one:
     * skipping it would let any user drop the machine's keys, which bind every account.
     */
    @Test void aFileHeldOpenIsTriedAgainThenRefused() throws IOException {
        var fake = new Fake();
        fake.heldOpens = 100;
        var x = assertThrows(IllegalArgumentException.class, () -> read(fake));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals(HELD, x.getMessage());
        assertEquals("is held open, or locked, by another program, so it couldn't be read: only a shared server starting "
                + "while it is held is affected; try again, or have an administrator find what holds it", HELD);
        assertEquals(List.of(100L, 200L, 300L, 600L, 800L), waits);
        assertEquals(2000L, waits.stream().mapToLong(Long::longValue).sum(), "about two seconds");
        assertEquals(RETRIES.length + 1, fake.calls.stream().filter(c -> c.startsWith("openFolder")).count(),
                "each try from the folder again");
        // locked when read: the same
        waits.clear();
        var locked = new Fake();
        locked.heldReads = 100;
        assertEquals(HELD, assertThrows(IllegalArgumentException.class, () -> read(locked)).getMessage());
        assertEquals(RETRIES.length, waits.size());
        // let go while tried again: read
        waits.clear();
        var letGo = new Fake();
        letGo.heldOpens = 2;
        letGo.heldReads = 1;
        assertEquals("offline = true\n", read(letGo));
        assertEquals(List.of(100L, 200L, 300L), waits);
    }

    /** At most max bytes and one more are asked for, so that the reader sees one too long. */
    @Test void atMostOneByteMoreIsRead() throws IOException {
        var fake = new Fake();
        fake.content = new byte[5000];
        assertEquals(1025, WindowsOwnership.read(FILE, COULD, 1024, fake, waits::add).length);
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
        x = assertThrows(TrustedFile.Skipped.class, () -> TrustedFile.machine("the config", COULD).check(dir.resolve("none")));
        assertTrue(x.getMessage().startsWith("is skipped, as another account made its folder, " + dir), x.getMessage());
        x = assertThrows(TrustedFile.Skipped.class, () -> TrustedFile.machine("the config", COULD).check(f));
        // and through SharedLocations, as the shared server reads it: the defaults, and the warning
        var l = SharedLocations.resolve(dir, tmp.resolve("user"), "Windows 11", tmp.toString());
        assertFalse(l.offline(), "nothing in it is used");
        assertEquals(SharedLocations.DEFAULT, l.offlineFrom());
        assertEquals("the Fornax4j shared server's config " + f + " " + x.getMessage(), l.machineConfigSkipped());
    }

    /**
     * The docs' fix, run as they say: an administrator's folder with SYSTEM and Administrators in full and Users
     * reading, and a file in it of Administrators'. Its {@code /reset} matters: the folder this makes in the runner's
     * temp folder has a rule of its own, not inherited, giving the runner's account full control, which
     * {@code /inheritance:r} leaves and {@code /grant:r} replaces only for the SIDs it names. Only an elevated process can give Administrators a file, so
     * elsewhere this is skipped. GitHub's Windows runners are elevated: on CI it must run, never skip unseen.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void aFolderFixedAsTheDocsSayIsTaken() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("fornax4j"));
        boolean elevated = elevated();
        if ("true".equals(System.getenv("CI"))) assertTrue(elevated, "CI's Windows runner isn't elevated: this would skip");
        assumeTrue(elevated, "not elevated: can't give Administrators a folder");
        assertEquals(0, icacls(dir.toString(), "/setowner", "*S-1-5-32-544"), "elevated, yet /setowner failed");
        assertEquals(0, icacls(dir.toString(), "/reset"));
        assertEquals(0, icacls(dir.toString(), "/inheritance:r", "/grant:r", "*S-1-5-18:(OI)(CI)F",
                "*S-1-5-32-544:(OI)(CI)F", "*S-1-5-32-545:(OI)(CI)RX"));
        Path f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        assertEquals(0, icacls(f.toString(), "/setowner", "*S-1-5-32-544"));
        assertEquals(f, assertDoesNotThrow(() -> TrustedFile.machine("the config", COULD).check(f),
                () -> said(dir, f)), () -> said(dir, f));
        var l = SharedLocations.resolve(dir, tmp.resolve("user"), "Windows 11", tmp.toString());
        assertTrue(l.offline());
        assertEquals(f.toString(), l.offlineFrom());
        assertNull(l.machineConfigSkipped());
        // Users given Modify on it: an administrator's own mistake, refused, never skipped
        assertEquals(0, icacls(f.toString(), "/grant", "*" + USERS + ":(M)"));
        var x = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertTrue(x.getMessage().startsWith("can be written by Users (S-1-5-32-545), who could"), x.getMessage());
        assertTrue(x.getMessage().endsWith("; to fix it, an administrator should delete " + f + " and write it again in "
                + dir), x.getMessage());
        assertFalse(x.getMessage().contains("icacls"), x.getMessage());
        var refused = assertThrows(IllegalStateException.class, () -> SharedLocations.resolve(dir, tmp.resolve("user"),
                "Windows 11", tmp.toString()));
        assertTrue(refused.getMessage().startsWith("the Fornax4j shared server's config " + f + " can be written by "),
                refused.getMessage());
        // fixed again as the refusal says: deleted, and written again in the folder, whose ACL it inherits
        Files.delete(f);
        Files.writeString(f, "offline = true\n");
        assertEquals(0, icacls(f.toString(), "/setowner", "*S-1-5-32-544"));
        assertEquals(f, TrustedFile.machine("the config", COULD).check(f), "fixed again: " + security(f));
        // held open by another program with no sharing for writing, as any user who can read it can: tried again for
        // about two seconds, then refused, never skipped. A reader that shares, as Java's do, stops nothing.
        try (var reader = Files.newInputStream(f)) {
            assertNotNull(reader);
            assertEquals(f, TrustedFile.machine("the config", COULD).check(f), "a reader sharing it");
        }
        try (var held = java.nio.channels.FileChannel.open(f, java.nio.file.StandardOpenOption.READ,
                java.nio.file.StandardOpenOption.WRITE); var lock = held.lock()) {
            assertTrue(lock.isValid());
            long start = System.nanoTime();
            var x2 = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
            assertFalse(x2 instanceof TrustedFile.Skipped, x2.getMessage());
            assertEquals(HELD, x2.getMessage());
            assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(1900), "tried again first");
        }
        assertEquals(f, TrustedFile.machine("the config", COULD).check(f), "let go: read");
        // the squat: the folder given to this user, as if they had made it first; the file still Administrators':
        // an administrator's word that whoever owns the folder could swap, so refused, never skipped
        assertEquals(0, icacls(dir.toString(), "/setowner", "*" + mySid()));
        var squat = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertFalse(squat instanceof TrustedFile.Skipped, squat.getMessage());
        assertTrue(squat.getMessage().startsWith("belongs to Administrators (S-1-5-32-544), but its folder, " + dir
                + ", belongs to " + mySid() + ", not Administrators, SYSTEM or TrustedInstaller: an administrator meant "
                + "to set the machine's config"), squat.getMessage());
        assertTrue(squat.getMessage().contains("an administrator should delete " + dir + " and re-create it"),
                squat.getMessage());
    }

    /**
     * The docs' folder, then given Users' add-a-file and add-a-folder, as a plain mkdir in ProgramData would leave it: a
     * folder a user put under the file's name is refused for the folder's ACL, and with nothing there there is no config.
     * Elevated only, as {@link #aFolderFixedAsTheDocsSayIsTaken}.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void anAdministratorsFolderOthersCanAddToIsRefusedForItsAcl() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("fornax4j"));
        boolean elevated = elevated();
        if ("true".equals(System.getenv("CI"))) assertTrue(elevated, "CI's Windows runner isn't elevated: this would skip");
        assumeTrue(elevated, "not elevated: can't give Administrators a folder");
        assertEquals(0, icacls(dir.toString(), "/setowner", "*S-1-5-32-544"));
        assertEquals(0, icacls(dir.toString(), "/reset"));
        assertEquals(0, icacls(dir.toString(), "/inheritance:r", "/grant:r", "*S-1-5-18:(OI)(CI)F",
                "*S-1-5-32-544:(OI)(CI)F", "*S-1-5-32-545:(OI)(CI)RX"));
        assertEquals(0, icacls(dir.toString(), "/grant", "*" + USERS + ":(WD,AD)"));
        Path f = dir.resolve(SharedLocations.FILE);
        assertNull(TrustedFile.machine("the config", COULD).check(f), "nothing there: no config");
        Files.createDirectory(f);
        var x = assertThrows(IllegalArgumentException.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals(folderRefusal(dir), x.getMessage(), () -> said(dir, f));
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
