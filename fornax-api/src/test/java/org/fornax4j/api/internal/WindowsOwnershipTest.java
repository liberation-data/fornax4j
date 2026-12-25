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

    /** A file another account owns is skipped, never refused: any user can make the folder and put one in it. */
    @Test void aFileAnotherAccountOwnsIsSkipped() {
        var o = decide(new Security(ADMINISTRATORS, fixed()), new Security(ME, fixed()));
        assertFalse(o.read());
        assertTrue(o.skip());
        assertEquals("is skipped, as another account made it: it belongs to " + ME + ", not Administrators, SYSTEM or "
                + "TrustedInstaller" + NOT_USED + SKIP_FIX, o.why());
        // a file in the folder of a user who made it: CREATOR OWNER's rule became one for them
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        o = decide(new Security(ME, made), new Security(ME, made));
        assertTrue(o.skip());
        assertEquals("is skipped, as another account made it: it belongs to " + ME + ", and its folder, " + FOLDER
                + ", to " + ME + ", not Administrators, SYSTEM or TrustedInstaller" + NOT_USED + SKIP_FIX, o.why());
        assertTrue(decide(new Security(ADMINISTRATORS, fixed()), new Security(null, fixed())).why()
                .startsWith("is skipped, as another account made it: it belongs to no one, "), "no owner at all");
    }

    /**
     * The squat: a user made the folder before an administrator did, and an administrator later wrote the file into it.
     * The file is an administrator's, but whoever made the folder could swap it: skipped, saying so.
     */
    @Test void aFolderAnotherAccountMadeIsSkippedThoughAnAdministratorOwnsTheFile() {
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        var o = decide(new Security(ME, made), new Security(ADMINISTRATORS, fixed()));
        assertTrue(o.skip());
        assertEquals("is skipped, though an administrator owns it: its folder, " + FOLDER + ", belongs to " + ME
                + ", not Administrators, SYSTEM or TrustedInstaller, so another account made the folder and an "
                + "administrator wrote the file into it later; whoever made the folder could put a file of their own in "
                + "its place" + NOT_USED + SKIP_FIX, o.why());
        // a file the folder's maker keeps from this user: skipped by the folder alone
        o = decide(new Security(ME, made), null);
        assertTrue(o.skip());
        assertTrue(o.why().startsWith("is skipped, as another account made its folder, " + FOLDER + ": the folder belongs to "
                + ME + ", not Administrators"), o.why());
    }

    /**
     * A skip's only fix is to delete the folder and make it again: whoever made it may hold a handle opened while it was
     * theirs, to it or to a file in it, and Windows checks access only when a handle is opened, so an icacls that sets
     * the owner and ACL right would leave them writing a file that is then read.
     */
    @Test void aSkipsFixIsToDeleteTheFolderNeverIcacls() {
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        for (var o : List.of(decide(new Security(ME, made), new Security(ADMINISTRATORS, made)),
                decide(new Security(ME, made), new Security(ME, made)),
                decide(new Security(ADMINISTRATORS, fixed()), new Security(ME, made)),
                decide(new Security(ME, made), null))) {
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
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        var refusals = List.of(decide(new Security(ADMINISTRATORS, plainMkdir()), null),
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

    // ---- check's order, with what Windows would say given in its place ----

    /** A folder of the machine's in {@code tmp}, read as having {@code folder}'s security and {@code file} as the file's. */
    Path machineFolder() throws IOException { return Files.createDirectories(tmp.resolve("fornax4j")); }

    /** What {@code folder} and its {@code shared-server.properties} say; the file AccessDenied when {@code file} is null. */
    static SecurityReader reader(Path dir, Security folder, Security file) {
        return path -> {
            if (path.equals(dir.toAbsolutePath())) return folder;
            if (file == null) throw new java.nio.file.AccessDeniedException(path.toString());
            return file;
        };
    }

    Path check(Path f, Security folder, Security file) throws IOException {
        return WindowsOwnership.check(f, COULD, reader(f.getParent(), folder, file));
    }

    static String folderRefusal(Path dir) {
        return "is in a folder, " + dir + ", that Users (S-1-5-32-545) can write: they could put a file of their own in "
                + "its place; to fix it, an administrator should delete " + dir + " and re-create it as the docs say ("
                + DOCS + ")";
    }

    /**
     * An administrator's folder that Users may add to, as a plain mkdir in ProgramData makes it: a directory a user put
     * under the file's name is refused for the folder's ACL, not as "isn't a regular file".
     */
    @Test void aDirectoryInAFolderOthersCanAddToIsRefusedForTheFolder() throws IOException {
        Path dir = machineFolder(), f = Files.createDirectory(dir.resolve(SharedLocations.FILE));
        var x = assertThrows(IllegalArgumentException.class,
                () -> check(f, new Security(ADMINISTRATORS, plainMkdir()), new Security(ADMINISTRATORS, fixed())));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals(folderRefusal(dir), x.getMessage());
    }

    /** The same folder, and a file a user keeps from this user (its security can't be read): refused for the folder. */
    @Test void anUnreadableFileInAFolderOthersCanAddToIsRefusedForTheFolder() throws IOException {
        Path dir = machineFolder(), f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        var x = assertThrows(IllegalArgumentException.class,
                () -> check(f, new Security(ADMINISTRATORS, plainMkdir()), null));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals(folderRefusal(dir), x.getMessage());
        // and one a user owns, which in a folder only an administrator can add to would be skipped
        x = assertThrows(IllegalArgumentException.class,
                () -> check(f, new Security(ADMINISTRATORS, plainMkdir()), new Security(ME, fixed())));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals(folderRefusal(dir), x.getMessage());
    }

    /** The same folder with nothing named as the file in it: no machine's config, as with no folder. */
    @Test void aFolderOthersCanAddToWithNoFileIsNoConfig() throws IOException {
        Path dir = machineFolder();
        assertNull(check(dir.resolve(SharedLocations.FILE), new Security(ADMINISTRATORS, plainMkdir()), null));
    }

    /**
     * A folder only an administrator can add to: a directory under the file's name, or a file whose security this user
     * can't read, is the administrator's own doing, refused as it is.
     */
    @Test void anEntryInAFolderOnlyAnAdministratorCanAddToIsRefusedAsItIs() throws IOException {
        Path dir = machineFolder(), d = Files.createDirectory(dir.resolve(SharedLocations.FILE));
        var x = assertThrows(IllegalArgumentException.class,
                () -> check(d, new Security(ADMINISTRATORS, fixed()), new Security(ADMINISTRATORS, fixed())));
        assertFalse(x instanceof TrustedFile.Skipped, x.getMessage());
        assertEquals("isn't a regular file", x.getMessage());
        Files.delete(d);
        Path f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        assertThrows(java.nio.file.AccessDeniedException.class, () -> check(f, new Security(ADMINISTRATORS, fixed()), null));
        assertEquals(f.toAbsolutePath(), check(f, new Security(ADMINISTRATORS, fixed()), new Security(SYSTEM, fixed())));
        assertNull(check(dir.resolve("none"), new Security(ADMINISTRATORS, fixed()), null), "none there");
    }

    /** Another account's folder: what is in it, a directory or a file kept from this user, is skipped, never refused. */
    @Test void anEntryInAnotherAccountsFolderIsSkipped() throws IOException {
        Path dir = machineFolder(), d = Files.createDirectory(dir.resolve(SharedLocations.FILE));
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        var x = assertThrows(TrustedFile.Skipped.class, () -> check(d, new Security(ME, made), null));
        assertTrue(x.getMessage().startsWith("is skipped, as another account made its folder, " + dir), x.getMessage());
        Files.delete(d);
        Path f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        x = assertThrows(TrustedFile.Skipped.class, () -> check(f, new Security(ME, made), null));
        assertTrue(x.getMessage().startsWith("is skipped, as another account made its folder, " + dir), x.getMessage());
    }

    /**
     * Another account's folder, whose maker deletes the file, or the folder, between the look and the security read:
     * skipped, or no config, never a refusal that would stop every account's shared server.
     */
    @Test void aRaceInAnotherAccountsFolderIsNeverARefusal() throws IOException {
        Path dir = machineFolder(), f = Files.writeString(dir.resolve(SharedLocations.FILE), "offline = true\n");
        var made = new ArrayList<>(fixed());
        made.add(inherited(ME, FULL));
        SecurityReader fileGone = path -> {
            if (path.equals(dir.toAbsolutePath())) return new Security(ME, made);
            throw new java.nio.file.NoSuchFileException(path.toString());
        };
        var x = assertThrows(TrustedFile.Skipped.class, () -> WindowsOwnership.check(f, COULD, fileGone));
        assertTrue(x.getMessage().startsWith("is skipped, as another account made its folder, " + dir), x.getMessage());
        SecurityReader folderGone = path -> { throw new java.nio.file.NoSuchFileException(path.toString()); };
        assertNull(WindowsOwnership.check(f, COULD, folderGone), "the folder gone: no config");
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
        assertNull(TrustedFile.machine("the config", COULD).check(dir.resolve("none")), "none there");
        // and through SharedLocations, as the shared server reads it: the defaults, and the warning
        var l = SharedLocations.resolve(dir, tmp.resolve("user"), "Windows 11", tmp.toString());
        assertFalse(l.offline(), "nothing in it is used");
        assertEquals(SharedLocations.DEFAULT, l.offlineFrom());
        assertEquals("the Fornax4j shared server's config " + f + " " + x.getMessage(), l.machineConfigSkipped());
    }

    /**
     * The docs' fix, run as they say: an administrator's folder with SYSTEM and Administrators in full and Users
     * reading, and a file in it of Administrators'. Only an elevated process can give Administrators a file, so
     * elsewhere this is skipped. GitHub's Windows runners are elevated: on CI it must run, never skip unseen.
     */
    @Test @EnabledOnOs(OS.WINDOWS)
    void aFolderFixedAsTheDocsSayIsTaken() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("fornax4j"));
        boolean elevated = elevated();
        if ("true".equals(System.getenv("CI"))) assertTrue(elevated, "CI's Windows runner isn't elevated: this would skip");
        assumeTrue(elevated, "not elevated: can't give Administrators a folder");
        assertEquals(0, icacls(dir.toString(), "/setowner", "*S-1-5-32-544"), "elevated, yet /setowner failed");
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
        // the squat: the folder given to this user, as if they had made it first; the file still Administrators'

        assertEquals(0, icacls(dir.toString(), "/setowner", "*" + mySid()));
        var squat = assertThrows(TrustedFile.Skipped.class, () -> TrustedFile.machine("the config", COULD).check(f));
        assertTrue(squat.getMessage().startsWith("is skipped, though an administrator owns it: its folder, " + dir
                + ", belongs to " + mySid()), squat.getMessage());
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
