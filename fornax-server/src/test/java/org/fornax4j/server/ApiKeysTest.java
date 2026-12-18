package org.fornax4j.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The keys file: its format, its names, and how {@code add} and {@code revoke} write it. */
class ApiKeysTest {
    @TempDir Path dir;

    static String hex(String key) { return HexFormat.of().formatHex(ApiKeys.digest(key)); }

    static String line(String name, String key) { return name + " sha256:" + hex(key) + " created=2026-12-06"; }

    static String reason(String content) {
        return assertThrows(IllegalArgumentException.class, () -> ApiKeys.parse(content.getBytes(StandardCharsets.UTF_8))).getMessage();
    }

    @Test void aKeyIsFxkAndBase64urlOf32RandomBytesAndItsHashIsSha256OfItsUtf8() throws Exception {
        Path f = dir.resolve("keys");
        String key = ApiKeys.add(f, "laptop");
        assertTrue(key.startsWith("fxk_"), key);
        String body = key.substring(4);
        assertEquals(43, body.length(), "32 bytes, unpadded");
        assertTrue(body.matches("[A-Za-z0-9_-]+"), body);
        assertEquals(32, Base64.getUrlDecoder().decode(body).length);
        byte[] expected = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        String text = Files.readString(f);
        assertEquals("laptop sha256:" + HexFormat.of().formatHex(expected) + " created=" + LocalDate.now() + "\n", text);
        assertFalse(text.contains(key), "the file holds the hash, never the key");
        assertNotEquals(key, ApiKeys.add(f, "phone"), "each key is new");
    }

    /** A made key prints as {@code fxk_…[hidden]}: shown only by {@code reveal()}, as the CLI shows it once (#886). */
    @Test void aCreatedKeyPrintsOnlyItsPrefix() throws Exception {
        Path f = dir.resolve("keys");
        org.fornax4j.api.Secret key = ApiKeys.create(f, "laptop");
        assertTrue(key.reveal().startsWith(ApiKeys.PREFIX), "a key");
        assertEquals(ApiKeys.PREFIX + "…" + org.fornax4j.api.Secret.HIDDEN, key.toString());
        assertTrue(Files.readString(f).contains(hex(key.reveal())), "the same key as the file's line");
    }

    @Test void parsesCommentsBlanksAndKeys() {
        String text = "# who may call\n\n  # indented comment\nlaptop sha256:" + hex("a") + " created=2026-12-06\r\n"
                + "ci.runner-2\tsha256:" + hex("b") + "   created=2025-01-31\n";
        var lines = ApiKeys.parse(text.getBytes(StandardCharsets.UTF_8));
        assertEquals(5, lines.size());
        assertNull(lines.get(0).name());
        assertEquals("laptop", lines.get(3).name());
        assertArrayEquals(ApiKeys.digest("a"), lines.get(3).digest());
        assertEquals(LocalDate.of(2025, 1, 31), lines.get(4).created());
        assertEquals(0, ApiKeys.parse(new byte[0]).size());
    }

    @Test void eachMalformedLineIsRefusedByNumberWithoutQuotingIt() {
        String h = hex("a");
        assertEquals("line 1: expected NAME sha256:HASH created=DATE [priority=CLASS]", reason("laptop sha256:" + h));
        assertEquals("line 1: expected priority=CLASS after the date", reason("laptop sha256:" + h + " created=2026-12-06 extra"));
        assertEquals("line 1: expected NAME sha256:HASH created=DATE [priority=CLASS]",
                reason("laptop sha256:" + h + " created=2026-12-06 priority=batch extra"));
        assertTrue(reason("Laptop sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertTrue(reason("x".repeat(65) + " sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertTrue(reason("-x sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertTrue(reason("default sha256:" + h + " created=2026-12-06").contains("reserved"));
        assertTrue(reason("fxk_ci sha256:" + h + " created=2026-12-06").startsWith("line 1: a name is"));
        assertEquals("line 3: a duplicate name: line 1 has it too",
                reason(line("a", "1") + "\n# c\n" + line("a", "2")));
        assertEquals("line 2: the same key as line 1: revoking one name would leave it working",
                reason("a sha256:" + h + " created=2026-12-06\nb sha256:" + h + " created=2026-12-06"));
        assertEquals("line 1: an unknown hash tag (only sha256: is known)", reason("a argon2:" + h + " created=2026-12-06"));
        assertEquals("line 1: an unknown hash tag (only sha256: is known)", reason("a SHA256:" + h + " created=2026-12-06"));
        assertEquals("line 1: expected a tagged hash, sha256:HASH", reason("a " + h + " created=2026-12-06"));
        assertTrue(reason("a sha256:" + h.toUpperCase() + " created=2026-12-06").contains("64 lowercase hex"));
        assertTrue(reason("a sha256:" + h.substring(1) + " created=2026-12-06").contains("64 lowercase hex"));
        assertEquals("line 1: expected created=DATE", reason("a sha256:" + h + " made=2026-12-06"));
        assertTrue(reason("a sha256:" + h + " created=2026-13-06").contains("a date"));
        assertEquals("it isn't UTF-8 text", assertThrows(IllegalArgumentException.class,
                () -> ApiKeys.parse(new byte[]{'a', ' ', (byte) 0xff})).getMessage());
        // a key pasted where a line belongs isn't repeated in the reason
        String pasted = "fxk_" + "A".repeat(43);
        assertFalse(reason(pasted).contains(pasted));
    }

    @Test void namesAndTheReservedName() throws Exception {
        for (String ok : List.of("a", "0", "laptop", "ci.runner_2-b", "x".repeat(64))) assertTrue(ApiKeys.validName(ok), ok);
        for (String bad : List.of("", "default", "Laptop", ".a", "_a", "-a", "a b", "a/b", "x".repeat(65), "café", "a\n",
                "fxk_ci"))   // a name is logged, and the logs never have the key prefix in them
            assertFalse(ApiKeys.validName(bad), bad);
        assertFalse(ApiKeys.validName(null));
        Path f = dir.resolve("keys");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "default")).getMessage().contains("reserved"));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "Bad Name"));
        assertFalse(Files.exists(f), "nothing written for a refused name");
        ApiKeys.add(f, "laptop");
        String before = Files.readString(f);
        assertEquals("there is already a key of that name in " + f,
                assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "laptop")).getMessage());
        assertEquals(before, Files.readString(f));
    }

    @Test void addRevokeAndListKeepEveryOtherLine() throws Exception {
        Path f = dir.resolve("keys");
        Files.writeString(f, "# mine\n\n" + line("old", "k"));   // no final newline
        ApiKeys.add(f, "laptop");
        ApiKeys.add(f, "phone");
        assertEquals(List.of("old", "laptop", "phone"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        assertEquals(LocalDate.of(2026, 12, 6), ApiKeys.list(f).get(0).created());
        ApiKeys.revoke(f, "laptop");
        String text = Files.readString(f);
        assertTrue(text.startsWith("# mine\n\n" + line("old", "k") + "\nphone sha256:"), text);
        assertFalse(text.contains("laptop"));
        assertEquals("there is no key of that name in " + f,
                assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "laptop")).getMessage());
        assertThrows(NoSuchFileException.class, () -> ApiKeys.revoke(dir.resolve("none"), "a"));
        assertThrows(NoSuchFileException.class, () -> ApiKeys.list(dir.resolve("none")));
        // a malformed file is never written to
        Files.writeString(f, "garbage\n");
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "c"));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "c"));
        assertEquals("garbage\n", Files.readString(f));
    }

    @Test void aNewFileIsOwnerOnlyFromItsCreationAndARewriteKeepsItsPermissions() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("keys.lock"))));
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));   // say, a server in the group
        ApiKeys.add(f, "b");
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
    }

    /** A server that reads the file through its group still can after a rewrite: the new file keeps the old one's group. */
    @Test void aRewriteKeepsTheFilesGroup() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        var groups = f.getFileSystem().getUserPrincipalLookupService();
        var primary = Files.readAttributes(f, PosixFileAttributes.class).group();
        Process id = new ProcessBuilder("id", "-Gn").start();
        String other = java.util.Arrays.stream(new String(id.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip().split("\\s+"))
                .filter(g -> !g.equals(primary.getName())).findFirst().orElse(null);
        assumeTrue(other != null, "needs a second group to be in");
        var group = groups.lookupPrincipalByGroupName(other);
        Files.getFileAttributeView(f, PosixFileAttributeView.class).setGroup(group);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));   // say, a server in that group
        ApiKeys.add(f, "b");
        assertEquals(group, Files.readAttributes(f, PosixFileAttributes.class).group());
        ApiKeys.revoke(f, "a");
        assertEquals(group, Files.readAttributes(f, PosixFileAttributes.class).group());
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
    }

    /**
     * A writer who can't give the rewrite the old file's group (not in it) gives the group no access, rather than the
     * old group's read to the writer's own group.
     */
    @Test void aGroupThatCantBeKeptGetsNoAccess() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Process id = new ProcessBuilder("id", "-Gn").start();
        List<String> mine = List.of(new String(id.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip().split("\\s+"));
        // root's group: root on Linux, wheel on macOS, which has no group named root
        var groups = dir.getFileSystem().getUserPrincipalLookupService();
        java.nio.file.attribute.GroupPrincipal other = null;
        for (String name : List.of("root", "wheel")) {
            if (mine.contains(name)) continue;
            try { other = groups.lookupPrincipalByGroupName(name); break; }
            catch (java.nio.file.attribute.UserPrincipalNotFoundException e) { /* not on this system: the next */ }
        }
        // root may give a file any group, so as root (whose root group is skipped above) wheel would be kept on Linux
        assumeTrue(other != null && !Files.getOwner(dir).getName().equals("root"), "needs a group the writer isn't in");
        Path tmp = Files.writeString(dir.resolve("tmp"), "content");
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        ApiKeys.keepAccess(tmp, old(tmp, other, "rw-r-----"));
        assertNotEquals(other, Files.readAttributes(tmp, PosixFileAttributes.class).group());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tmp)));
    }

    /**
     * Whoever may write the directory could swap the temporary file for a link before its chgrp and chmod: the link is
     * refused before either, and what it points to is left as it was.
     */
    @Test void keepingAccessNeverFollowsALink() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        Path victim = Files.writeString(dir.resolve("victim"), "x");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-------"));
        Path link = Files.createSymbolicLink(dir.resolve("tmp"), victim);
        var group = Files.readAttributes(victim, PosixFileAttributes.class).group();
        assertEquals(linkRefused(link), assertThrows(java.io.IOException.class,
                () -> ApiKeys.keepAccess(link, old(victim, group, "rw-rw-rw-"))).getMessage());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(victim)));
    }

    /**
     * By path too, as where there is no {@link java.nio.file.SecureDirectoryStream}: a view by path follows a link for
     * chmod even when told not to, so the link is refused before it, and what it points to is left as it was.
     */
    @Test void keepingAccessByPathNeverFollowsALinkEither() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        Path victim = Files.writeString(dir.resolve("victim"), "x");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-------"));
        Path link = Files.createSymbolicLink(dir.resolve("tmp"), victim);
        var group = Files.readAttributes(victim, PosixFileAttributes.class).group();
        ApiKeys.secureStreams = false;
        try {
            assertEquals(linkRefused(link), assertThrows(java.io.IOException.class,
                    () -> ApiKeys.keepAccess(link, old(victim, group, "rw-rw-rw-"))).getMessage());
        } finally {
            ApiKeys.secureStreams = true;
        }
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(victim)));
        assertTrue(Files.isSymbolicLink(link), "the link left as it was");
    }

    private static String linkRefused(Path tmp) {
        return "the temporary file " + tmp + " was replaced by a symbolic link while this was working in its directory, so "
                + "nothing was written: look at what is there before running this again";
    }

    @Test void aFileSomeoneElseOwnsIsntRewritten() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        var users = dir.getFileSystem().getUserPrincipalLookupService();
        var me = Files.getOwner(dir);
        var root = users.lookupPrincipalByName("root");
        assumeTrue(!me.equals(root), "not run as root");
        ApiKeys.sameOwner(me, me, "the keys file");
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.sameOwner(me, root, "the keys file"));
        assertEquals("the keys file belongs to root: run this as that user (sudo -u root fornax server keys ...), so that the "
                + "file stays theirs and the server can read it", e.getMessage());
        // root running it in a user's directory, which only root reaches (a user can't write a directory root owns)
        e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.sameOwner(root, me, "the keys file's directory /home/x"));
        assertTrue(e.getMessage().startsWith("the keys file's directory /home/x belongs to " + me.getName() + ": run this as that "
                + "user (sudo -u " + me.getName() + " "), e.getMessage());
    }

    /**
     * A keys file that is a link is refused, for add and revoke, before the lock is taken: what it points to is left as
     * it was, with no {@code .lock} beside it, and nothing is left beside the link either. (Before, the link was
     * followed: root's rewrite went to whatever it named, say a file of comments in /etc, and left a lock file there.)
     */
    @Test void aLinkedKeysFileIsRefusedAndItsTargetLeftAlone() throws Exception {
        Path etc = Files.createDirectories(dir.resolve("etc"));
        Path target = Files.writeString(etc.resolve("motd"), "# only comments\n");
        Path link = Files.createSymbolicLink(dir.resolve("keys"), target);
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(link, "a"));
        assertEquals("the keys file " + link + " is a symbolic link: pass the file it points to, as links to a keys file "
                + "are refused (a link could send this rewrite to any file)", e.getMessage());
        Files.writeString(target, line("a", "k") + "\n");
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(link, "a"));
        assertEquals(line("a", "k") + "\n", Files.readString(target));
        try (var left = Files.list(etc)) { assertEquals(List.of(target), left.toList()); }
        try (var left = Files.list(dir)) {
            assertEquals(List.of("etc", "keys"), left.map(p -> p.getFileName().toString()).sorted().toList());
        }
        // a dangling link too: add would otherwise make its target
        Path dangling = Files.createSymbolicLink(dir.resolve("other"), etc.resolve("new"));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(dangling, "a"));
        assertFalse(Files.exists(etc.resolve("new")));
    }

    /**
     * A {@code keys.lock} that is a link, dangling or not, is refused, and what it points to isn't made or opened:
     * planted by someone who could write the directory, it would otherwise have root make {@code /etc/nologin}.
     */
    @Test void aLinkedLockFileIsRefusedNotFollowed() throws Exception {
        Path f = dir.resolve("keys");
        Path missing = dir.resolve("nologin");
        Files.createSymbolicLink(dir.resolve("keys.lock"), missing);
        assertThrows(java.io.IOException.class, () -> ApiKeys.add(f, "a"));
        assertFalse(Files.exists(missing, java.nio.file.LinkOption.NOFOLLOW_LINKS), "the dangling link's target isn't made");
        assertFalse(Files.exists(f), "nothing written without the lock");

        Files.delete(dir.resolve("keys.lock"));
        Path victim = Files.writeString(dir.resolve("victim"), "x");
        Files.createSymbolicLink(dir.resolve("keys.lock"), victim);
        assertThrows(java.io.IOException.class, () -> ApiKeys.add(f, "a"));
        assertEquals("x", Files.readString(victim));
        assertFalse(Files.exists(f));
    }

    /**
     * A directory its group or others may write is refused, before anything is made in it: they could put a link
     * there for root to follow. Its file is refused for revoke too, and the advice names the bits to take away.
     */
    @Test void aDirectoryOthersMayWriteIsRefused() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        for (var c : List.of(List.of("rwxrwx---", "group", "chmod g-w"), List.of("rwx---rwx", "others", "chmod o-w"),
                List.of("rwxrwxrwx", "group and others", "chmod go-w"))) {
            Path shared = Files.createDirectories(dir.resolve(c.get(1).replace(' ', '-')));
            Path f = shared.resolve("keys");
            ApiKeys.add(f, "a");   // while it is still 0700
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString(c.get(0)));
            String before = Files.readString(f);
            var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "b"));
            assertEquals("the keys file's directory " + shared.toRealPath() + " can be written by " + c.get(1) + ", who could "
                    + "put a link or a file of their own in it: keep the keys file in a directory only its owner can write, "
                    + "such as ~/.config/fornax (0700), or " + c.get(2) + " " + shared.toRealPath(), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "a"));
            assertEquals(before, Files.readString(f));
            try (var left = Files.list(shared)) { assertEquals(2, left.count(), "keys and keys.lock, nothing new"); }
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** /tmp: others may write it, and it is sticky, so the advice is to move the file, never to chmod /tmp. */
    @Test void aSharedStickyDirectoryIsRefusedAndNothingIsMadeInIt() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        Path tmp = Path.of("/tmp");
        assumeTrue(Files.isDirectory(tmp) && Files.getPosixFilePermissions(tmp).contains(
                java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE), "a /tmp others may write");
        Path f = tmp.resolve("fornax-keys-test-" + java.util.UUID.randomUUID());
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "a"));
        assertTrue(e.getMessage().startsWith("the keys file's directory " + tmp.toRealPath() + " can be written by "), e.getMessage());
        assertTrue(e.getMessage().endsWith("such as ~/.config/fornax (0700)"), "no chmod of /tmp: " + e.getMessage());
        assertFalse(Files.exists(f, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(Path.of(f + ".lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS), "no lock file made in it");
    }

    /**
     * The directory add makes a missing one in may not be one its group may write either, as ~/.config is under a
     * umask of 002: a member could put a link where the directory is to be made. Refused, saying what to do, with
     * nothing made; once it is fixed, add makes the directory, 0700. (Before, a group-writable one was taken.)
     */
    @Test void aMissingDirectoryIsntMadeInAGroupWritableDirectory() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        Path config = Files.createDirectories(dir.resolve("config"));
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rwxrwxr-x"));
        Path f = config.resolve("fornax").resolve("keys");
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "laptop"));
        assertEquals("the directory " + config.toRealPath() + ", where the keys file's directory would be made, can be written "
                + "by group, who could put a link where it is to be made: chmod g-w " + config.toRealPath() + " (a umask of 002 "
                + "leaves ~/.config so), then run this again", e.getMessage());
        try (var left = Files.list(config)) { assertEquals(0, left.count(), "nothing made"); }
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rwxr-xr-x"));
        ApiKeys.add(f, "laptop");
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.getParent())));
        assertEquals(List.of("laptop"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
    }

    /**
     * A link put where add is about to make a directory, as a member of a group that could write the directory above
     * once could have: mkdir refuses it, rather than following it, and what it points to is left alone. (Before, the
     * directories were made by a path that followed it, and the keys file was written where the link pointed.)
     */
    @Test void aLinkPutWhereADirectoryIsToBeMadeIsRefusedNotFollowed() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        Path victim = Files.createDirectories(dir.resolve("victim"));
        Path config = Files.createDirectories(dir.resolve("config"));
        Path f = config.resolve("fornax").resolve("keys");
        ApiKeys.beforeMaking = p -> {
            if (!p.getFileName().toString().equals("fornax")) return;
            try { Files.createSymbolicLink(p, victim); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        };
        try {
            var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "a"));
            assertEquals("the keys file's directory " + config.toRealPath().resolve("fornax") + " appeared while it was being "
                    + "made (a link or a file put there?): look at what is there before running this again", e.getMessage());
        } finally {
            ApiKeys.beforeMaking = p -> {};
        }
        try (var left = Files.list(victim)) { assertEquals(0, left.count(), "nothing written where the link points"); }
        // a missing directory reached through .. isn't made: mkdir would make the level before it, then fail
        Path dotted = dir.resolve("new").resolve("..").resolve("keys");
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(dotted, "a"));
        assertTrue(e.getMessage().endsWith("its path has . or .. in it: make the directory first, or pass a path without them"),
                e.getMessage());
        assertFalse(Files.exists(dir.resolve("new")));
    }

    /**
     * Nor one others may write, as {@code /tmp} or a 0707 directory: anyone could put a link where the directory is
     * to be made. Refused in words, with nothing made; for {@code /tmp}, root's, never the advice to run as root.
     */
    @Test void aMissingDirectoryIsntMadeInOneOthersMayWrite() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        Path open = Files.createDirectories(dir.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwx---rwx"));
        try {
            Path f = open.resolve("fornax").resolve("keys");
            var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "a"));
            assertEquals("the keys file's directory " + open.toRealPath() + " can be written by others, who could put a link or "
                    + "a file of their own in it: keep the keys file in a directory only its owner can write, such as "
                    + "~/.config/fornax (0700), or chmod o-w " + open.toRealPath(), e.getMessage());
            try (var left = Files.list(open)) { assertEquals(0, left.count(), "nothing made"); }
        } finally {
            Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwx------"));
        }
        Path tmp = Path.of("/tmp");
        assumeTrue(Files.isDirectory(tmp) && Files.getPosixFilePermissions(tmp).contains(
                java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE), "a /tmp others may write");
        Path missing = tmp.resolve("fornax-keys-test-" + java.util.UUID.randomUUID());
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(missing.resolve("keys"), "a"));
        assertTrue(e.getMessage().startsWith("the keys file's directory " + tmp.toRealPath() + " can be written by "), e.getMessage());
        assertTrue(e.getMessage().endsWith("such as ~/.config/fornax (0700)"), "no chmod of /tmp: " + e.getMessage());
        assertFalse(Files.exists(missing, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * A directory someone else owns is refused, for an existing directory and for the one add would make a missing
     * one in: so {@code sudo fornax server keys add} can't make a root-owned file a service can't read. As a user,
     * a directory of root's stands in for that directory (as root, the other way round, a user's): /usr, or on macOS
     * /Library, as macOS's /usr is on its read-only system volume, where nothing can be made by anyone.
     */
    @Test void aDirectorySomeoneElseOwnsIsRefused() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        Path usr = Path.of(System.getProperty("os.name").startsWith("Mac") ? "/Library" : "/usr");
        assumeTrue(Files.isDirectory(usr) && !Files.isWritable(usr) && !Files.getOwner(usr).equals(Files.getOwner(dir)),
                "a directory someone else owns that this user can't write");
        String owner = Files.getOwner(usr).getName();
        Path missing = usr.resolve("fornax-keys-test-" + java.util.UUID.randomUUID());
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(missing.resolve("keys"), "a"));
        assertEquals("the keys file's directory " + usr.toRealPath() + " belongs to " + owner + ": run this as that user (sudo -u "
                + owner + " fornax server keys ...), so that the file stays theirs and the server can read it", e.getMessage());
        assertFalse(Files.exists(missing));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(usr.resolve("keys"), "a"));
        assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(usr.resolve("keys"), "a"));
    }

    /**
     * A directory of the writer's own that they can't write (0500) isn't someone else's: it is a plain permission
     * error, and names that directory, not the probe file that couldn't be made in it, for the file and for one add
     * would make a missing directory in.
     */
    @Test void aDirectoryOfTheWritersThatTheyCantWriteIsNamed() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        Path ro = Files.createDirectories(dir.resolve("ro"));
        Files.setPosixFilePermissions(ro, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeTrue(!Files.isWritable(ro), "root writes anything");
            var e = assertThrows(java.nio.file.AccessDeniedException.class, () -> ApiKeys.add(ro.resolve("keys"), "a"));
            assertEquals(ro.toRealPath().toString(), e.getFile());
            e = assertThrows(java.nio.file.AccessDeniedException.class, () -> ApiKeys.add(ro.resolve("sub").resolve("keys"), "a"));
            assertEquals(ro.toRealPath().toString(), e.getFile());
            try (var left = Files.list(ro)) { assertEquals(0, left.count()); }
        } finally {
            Files.setPosixFilePermissions(ro, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * The directory's own path may hold a link ({@code ~/.config} into a dotfiles repository): it is resolved once and
     * the real directory checked and written in, so the link stays a link and its directory's rules still hold.
     */
    @Test void aLinkedDirectoryIsResolvedAndItsRealDirectoryChecked() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        Path real = Files.createDirectories(dir.resolve("dotfiles"));
        Path link = Files.createSymbolicLink(dir.resolve("config"), real);
        ApiKeys.add(link.resolve("keys"), "a");
        assertTrue(Files.isSymbolicLink(link));
        assertEquals(List.of("a"), ApiKeys.list(real.resolve("keys")).stream().map(ApiKeys.Entry::name).toList());
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rwxrwx---"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(link.resolve("keys"), "b")).getMessage()
                .contains(real.toRealPath() + " can be written by group"));
    }

    /** A file system's root has no directory to hold a keys file: refused in words, before anything is made. */
    @Test void theRootIsRefusedAsADirectory() {
        Path root = dir.toAbsolutePath().getRoot();
        String why = "the keys file " + root + " is a directory";
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(root, "a")).getMessage());
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(root, "a")).getMessage());
    }

    /** A record's own toString would print the line and its digest: a key's hash into any log that prints one. */
    @Test void aLineShowsItsNameAndDateNeverItsHash() {
        var lines = ApiKeys.parse((line("laptop", "k") + "\n# note\n").getBytes(StandardCharsets.UTF_8));
        assertEquals("Line[laptop, created 2026-12-06]", lines.get(0).toString());
        assertEquals("Line[no key]", lines.get(1).toString());
        assertFalse(lines.toString().contains(hex("k")));
    }

    /** A file over 1 MiB isn't a keys file: refused after reading that much, so an endless one is refused too. */
    @Test void aFileOver1MiBIsRefusedWithoutBeingReadWhole() throws Exception {
        Path f = dir.resolve("keys");
        Files.write(f, ("#".repeat(ApiKeys.MAX_BYTES - 1) + "\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(), ApiKeys.list(f), "1 MiB exactly is read");
        Files.write(f, ("#".repeat(ApiKeys.MAX_BYTES) + "\n").getBytes(StandardCharsets.UTF_8));
        String why = "it is over 1 MiB, too big to be a keys file";
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.list(f)).getMessage());
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "a")).getMessage());
        Path zero = Path.of("/dev/zero");
        assumeTrue(Files.isReadable(zero), "an endless file");
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.read(zero)).getMessage());
    }

    /** The directory is flushed after the rename where it can be opened; a path that can't be opened is skipped. */
    @Test void syncingTheDirectorySkipsWhatItCantOpen() throws Exception {
        ApiKeys.syncDirectory(dir);
        ApiKeys.syncDirectory(dir.resolve("missing"));
    }

    /** A file's attributes as {@code keepAccess} reads the old file's: these group and permissions, the rest its own. */
    static PosixFileAttributes old(Path file, java.nio.file.attribute.GroupPrincipal group, String mode) throws Exception {
        PosixFileAttributes a = Files.readAttributes(file, PosixFileAttributes.class);
        return new PosixFileAttributes() {
            public java.nio.file.attribute.UserPrincipal owner() { return a.owner(); }
            public java.nio.file.attribute.GroupPrincipal group() { return group; }
            public java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions() { return PosixFilePermissions.fromString(mode); }
            public java.nio.file.attribute.FileTime lastModifiedTime() { return a.lastModifiedTime(); }
            public java.nio.file.attribute.FileTime lastAccessTime() { return a.lastAccessTime(); }
            public java.nio.file.attribute.FileTime creationTime() { return a.creationTime(); }
            public boolean isRegularFile() { return a.isRegularFile(); }
            public boolean isDirectory() { return a.isDirectory(); }
            public boolean isSymbolicLink() { return a.isSymbolicLink(); }
            public boolean isOther() { return a.isOther(); }
            public long size() { return a.size(); }
            public Object fileKey() { return a.fileKey(); }
        };
    }

    /**
     * The file is replaced by a rename, not written in place: a reader that opened the old file still reads it whole
     * (on POSIX, the old inode), and no temporary file is left behind.
     */
    @Test void aWriteReplacesTheFileAtomically() throws Exception {
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        String before = Files.readString(f);
        Object inode = ApiKeys.posix() ? Files.getAttribute(f, "unix:ino") : null;
        try (FileChannel old = FileChannel.open(f, StandardOpenOption.READ)) {
            ApiKeys.add(f, "b");
            ApiKeys.revoke(f, "a");
            if (ApiKeys.posix()) {
                assertNotEquals(inode, Files.getAttribute(f, "unix:ino"), "a new file, renamed over the old");
                ByteBuffer b = ByteBuffer.allocate(4096);
                old.read(b, 0);
                assertEquals(before, new String(b.array(), 0, b.position(), StandardCharsets.UTF_8), "the old file untouched");
            }
        }
        try (var listing = Files.list(dir)) {
            assertEquals(List.of("keys", "keys.lock"), listing.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    /** As the guide's {@code keys add laptop --file ~/.config/fornax/keys} on a machine with no such directory yet. */
    @Test void addMakesAMissingDirectoryOwnerOnly() throws Exception {
        Path f = dir.resolve("config").resolve("fornax").resolve("keys");
        ApiKeys.add(f, "laptop");
        assertEquals(List.of("laptop"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        if (ApiKeys.posix()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.getParent())));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.getParent().getParent())));
        }
        assertThrows(NoSuchFileException.class, () -> ApiKeys.revoke(dir.resolve("none").resolve("keys"), "a"), "revoke makes nothing");
        assertFalse(Files.exists(dir.resolve("none")));
    }

    @Test void concurrentAddsLoseNoLine() throws Exception {
        Path f = dir.resolve("keys");
        int n = 24;
        var pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> adds = new ArrayList<>();
            for (int i = 0; i < n; i++) { String name = "k" + i; adds.add(() -> ApiKeys.add(f, name)); }
            List<String> keys = new ArrayList<>();
            for (Future<String> k : pool.invokeAll(adds)) keys.add(k.get());
            var listed = ApiKeys.list(f);
            assertEquals(n, listed.size());
            var set = KeySet.of(null, ApiKeys.parse(Files.readAllBytes(f)));
            for (int i = 0; i < n; i++) assertEquals("k" + i, set.match(keys.get(i)));
        } finally {
            pool.shutdownNow();
        }
    }

    /** chmod by the command, for the bits Java can't set: the sticky bit. */
    static void chmod(String mode, Path p) throws Exception {
        assertEquals(0, new ProcessBuilder("chmod", mode, p.toString()).start().waitFor(), "chmod " + mode + " " + p);
    }

    /** A FIFO at {@code p}, by mkfifo; the test is skipped where there is no mkfifo. */
    static void mkfifo(Path p) throws Exception {
        int exit;
        try { exit = new ProcessBuilder("mkfifo", p.toString()).start().waitFor(); }
        catch (java.io.IOException e) { exit = -1; }
        assumeTrue(exit == 0, "needs mkfifo");
    }

    /** What the walk refuses a directory others may write for, after "the keys file F ". */
    static String sharedOnPath(Path dir, String who, String chmod) {
        return "has a directory on its path, " + dir + ", that " + who + " can write: they could put a directory or file of "
                + "their own in its place; chmod " + chmod + "-w " + dir + ", or keep the keys file elsewhere";
    }

    /**
     * A directory above the keys file's that its group or others may write is refused, for add and revoke, though the
     * keys file's own is the writer's alone: whoever may write it could rename the keys file's directory away and put
     * their own in its place, or a link, before the write. So is a link on the path that is in such a directory. A
     * sticky one (as /tmp, above every {@code @TempDir}) is passed through: others can't rename what isn't theirs in it.
     * (Before, only the keys file's own directory was checked.)
     */
    @Test void aDirectoryAboveOthersMayWriteIsRefusedUnlessSticky() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX permissions");
        Path shared = Files.createDirectories(dir.resolve("shared"));
        Path own = Files.createDirectories(shared.resolve("own"));
        Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("rwx------"));
        Path f = own.resolve("keys");
        ApiKeys.add(f, "a");
        String before = Files.readString(f);
        Path safe = Files.createDirectories(dir.resolve("safe"));
        Path linked = Files.createSymbolicLink(shared.resolve("link"), safe).resolve("keys");
        ApiKeys.add(linked, "a");
        try {
            for (var c : List.of(List.of("rwxrwx---", "group", "g"), List.of("rwx---rwx", "others", "o"))) {
                Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString(c.get(0)));
                String why = sharedOnPath(shared.toRealPath(), c.get(1), c.get(2));
                assertEquals("the keys file " + f + " " + why,
                        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "b")).getMessage());
                assertEquals("the keys file " + f + " " + why,
                        assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "a")).getMessage());
                assertEquals("the keys file " + linked + " " + why,
                        assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(linked, "b")).getMessage(),
                        "a link in it, which they could repoint");
                assertEquals(before, Files.readString(f));
            }
            chmod("1777", shared);
            ApiKeys.add(f, "b");
            ApiKeys.add(linked, "b");
            assertEquals(List.of("a", "b"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        } finally {
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * A directory on the path that someone other than root or the writer owns is refused: they could make it writable,
     * or swap what is in it. Needs such a directory on this machine (a service's, as /etc/colord); the rule itself is
     * tested without one, from attributes, below.
     */
    @Test void aDirectoryAboveSomeoneElseOwnsIsRefused() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        var me = Files.getOwner(dir);
        Path foreign = null;
        for (String top : List.of("/etc", "/var/lib", "/run", "/var/spool")) {
            Path t = Path.of(top);
            if (!Files.isDirectory(t) || !Files.getOwner(t).getName().equals("root")) continue;
            try (var children = Files.list(t)) {
                foreign = children.filter(c -> {
                    try {
                        var a = Files.readAttributes(c, PosixFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                        return a.isDirectory() && !a.owner().getName().equals("root") && !a.owner().equals(me)
                                && a.permissions().contains(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE);
                    } catch (java.io.IOException e) {
                        return false;
                    }
                }).findFirst().orElse(null);
            } catch (java.io.IOException e) {
                continue;
            }
            if (foreign != null) break;
        }
        assumeTrue(foreign != null, "a directory someone other than root or this user owns, that this user can pass through");
        String owner = Files.getOwner(foreign).getName();
        Path f = foreign.resolve("fornax-keys-test-" + java.util.UUID.randomUUID()).resolve("keys");
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "a"));
        assertEquals("the keys file " + f + " has a directory on its path, " + foreign.toRealPath() + ", that belongs to " + owner
                + ", not root or " + System.getProperty("user.name") + ": " + owner + " could put a directory or file of their "
                + "own in its place", e.getMessage());
    }

    /**
     * A FIFO put in the keys file's place after the check, before the read, is refused, never opened: with no writer
     * the open would wait for ever.
     */
    @Test void aFifoPutThereAfterTheCheckIsRefusedNotOpened() throws Exception {
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "a");
        mkfifo(dir.resolve("probe"));   // skipped here, not in the seam, where there is no mkfifo
        String why = "the keys file " + f + " isn't a regular file (a directory, a FIFO or a device, say): pass the keys file "
                + "itself";
        ApiKeys.afterCheck = () -> {
            try {
                Files.delete(f);
                mkfifo(f);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        try {
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
                assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(f, "b")).getMessage());
                Files.delete(f);
                Files.writeString(f, line("a", "k") + "\n");
                assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(f, "a")).getMessage());
            });
        } finally {
            ApiKeys.afterCheck = () -> {};
        }
    }

    /**
     * A directory on the path renamed after the check, and another put in its place, before the write: the write still
     * lands in the directory checked, held open, never in the one put there. (By path, as before, add would have made
     * a new keys file in the directory put in its place.) Without a SecureDirectoryStream, the look after the lock
     * refuses instead, and the keys go nowhere.
     */
    @Test void aRenameOnThePathAfterTheCheckCantSendTheWriteElsewhere() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX renames");
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(a.resolve("b"));
        Path f = b.resolve("keys");
        ApiKeys.add(f, "first");
        Path moved = dir.resolve("moved");
        Runnable swap = () -> {
            try {
                Files.move(a, moved);
                Files.createDirectories(b);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        ApiKeys.afterCheck = swap;
        try {
            ApiKeys.add(f, "second");
        } finally {
            ApiKeys.afterCheck = () -> {};
        }
        Path checked = moved.resolve("b").resolve("keys");
        assertEquals(List.of("first", "second"), ApiKeys.list(checked).stream().map(ApiKeys.Entry::name).toList());
        try (var left = Files.list(b)) { assertEquals(List.of(), left.toList(), "nothing in the directory put in its place"); }
        try (var left = Files.list(moved.resolve("b"))) {
            assertEquals(List.of("keys", "keys.lock"), left.map(p -> p.getFileName().toString()).sorted().toList(),
                    "no temporary file left");
        }

        Files.delete(b);
        Files.delete(a);
        Files.move(moved, a);
        ApiKeys.afterCheck = swap;
        ApiKeys.secureStreams = false;
        try {
            var e = assertThrows(java.io.IOException.class, () -> ApiKeys.revoke(f, "first"));
            assertEquals("the keys file's directory " + b.toRealPath() + " was moved or replaced while this was working in it, so "
                    + "nothing was written: look at what is there before running this again", e.getMessage());
        } finally {
            ApiKeys.afterCheck = () -> {};
            ApiKeys.secureStreams = true;
        }
        assertEquals(List.of("first", "second"), ApiKeys.list(checked).stream().map(ApiKeys.Entry::name).toList());
        assertFalse(Files.exists(f), "no keys file in the directory put in its place");
    }

    /**
     * A keys file that isn't a regular file is refused by add, revoke and list, never opened: a FIFO with no writer would
     * hold the open for ever. Under a timeout, so a regression fails rather than hangs. (Before, each waited for ever.)
     */
    @Test void aFifoIsRefusedNotOpened() throws Exception {
        Path fifo = dir.resolve("keys");
        mkfifo(fifo);
        String why = "the keys file " + fifo + " isn't a regular file (a directory, a FIFO or a device, say): pass the keys file "
                + "itself";
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.add(fifo, "a")).getMessage());
            assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.revoke(fifo, "a")).getMessage());
            assertEquals(why, assertThrows(IllegalArgumentException.class, () -> ApiKeys.list(fifo)).getMessage());
        });
    }

    // ---- a key's priority (#940) ----

    @Test void aLineMayEndWithTheKeysPriority() {
        String text = line("laptop", "a") + "\n" + line("indexer", "b") + " priority=batch\n"
                + line("voice", "c") + "\tpriority=live\n" + line("chat", "d") + " priority=interactive\n";
        var lines = ApiKeys.parse(text.getBytes(StandardCharsets.UTF_8));
        assertNull(lines.get(0).priority(), "none: its calls' own classes, as before keys had one");
        assertEquals(org.fornax4j.api.Priority.BATCH, lines.get(1).priority());
        assertEquals(org.fornax4j.api.Priority.LIVE, lines.get(2).priority());
        assertEquals(org.fornax4j.api.Priority.INTERACTIVE, lines.get(3).priority());
        assertEquals("Line[indexer, created 2026-12-06, batch]", lines.get(1).toString(), "never the hash");
        assertEquals("Line[laptop, created 2026-12-06]", lines.get(0).toString());
    }

    /** A class this version doesn't know makes the file malformed, as an unknown hash tag does: never a key read some other way. */
    @Test void anUnknownPriorityMakesTheFileMalformedWithoutQuotingIt() {
        String l = line("a", "1");
        for (String bad : List.of("priority=urgent", "priority=BATCH", "priority=Batch", "priority=background",
                "priority=", "priority=batch,live", "priority=fxk_" + "A".repeat(43))) {
            String why = reason(l + " " + bad);
            assertEquals("line 1: priority= is live, interactive or batch", why, bad);
        }
        assertEquals("line 1: expected priority=CLASS after the date", reason(l + " prio=batch"));
        assertEquals("line 2: priority= is live, interactive or batch", reason(line("b", "2") + "\n" + l + " priority=x"));
    }

    @Test void keyPriorityTakesTheThreeKeyClassesByTheirLowerCaseNames() {
        assertEquals(org.fornax4j.api.Priority.LIVE, ApiKeys.keyPriority("live"));
        assertEquals(org.fornax4j.api.Priority.INTERACTIVE, ApiKeys.keyPriority("interactive"));
        assertEquals(org.fornax4j.api.Priority.BATCH, ApiKeys.keyPriority("batch"));
        for (String bad : new String[]{"background", "Live", " live", "", null, "none"})
            assertEquals("a key's priority is live, interactive or batch",
                    assertThrows(IllegalArgumentException.class, () -> ApiKeys.keyPriority(bad)).getMessage(), bad);
        assertEquals(java.util.Set.of(org.fornax4j.api.Priority.LIVE, org.fornax4j.api.Priority.INTERACTIVE,
                org.fornax4j.api.Priority.BATCH), ApiKeys.KEY_PRIORITIES);
    }

    /** Made with a class, changed, taken away and revoked: each a rewrite that leaves every other line as it was. */
    @Test void aKeysPriorityRoundTripsThroughCreateSetAndRevoke() throws Exception {
        Path f = dir.resolve("keys");
        Files.writeString(f, "# who may call\n\n" + line("old", "k0") + "\n");
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        String key = ApiKeys.create(f, "indexer", org.fornax4j.api.Priority.BATCH).reveal();
        String today = LocalDate.now().toString();
        String made = "indexer sha256:" + hex(key) + " created=" + today;
        assertEquals("# who may call\n\n" + line("old", "k0") + "\n" + made + " priority=batch\n", Files.readString(f));
        assertEquals(List.of(new ApiKeys.Entry("old", LocalDate.of(2026, 12, 6)),
                new ApiKeys.Entry("indexer", LocalDate.now(), org.fornax4j.api.Priority.BATCH)), ApiKeys.list(f));
        ApiKeys.add(f, "plain");
        assertNull(ApiKeys.list(f).get(2).priority(), "add makes one without");

        ApiKeys.setPriority(f, "indexer", org.fornax4j.api.Priority.LIVE);
        String after = Files.readString(f);
        assertTrue(after.startsWith("# who may call\n\n" + line("old", "k0") + "\n" + made + " priority=live\n"), after);
        assertEquals(org.fornax4j.api.Priority.LIVE, ApiKeys.list(f).get(1).priority());
        ApiKeys.setPriority(f, "old", org.fornax4j.api.Priority.INTERACTIVE);
        assertTrue(Files.readString(f).contains(line("old", "k0") + " priority=interactive\n"), Files.readString(f));
        ApiKeys.setPriority(f, "indexer", null);
        assertTrue(Files.readString(f).contains(made + "\n"), "taken away: the line as add writes it");
        assertNull(ApiKeys.list(f).get(1).priority());
        assertEquals(KeySet.of(null, ApiKeys.parse(Files.readAllBytes(f))).match(key), "indexer", "the same key, still");
        if (ApiKeys.posix())
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)), "its permissions kept");

        ApiKeys.revoke(f, "old");
        assertEquals(List.of("indexer", "plain"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        try (var leftovers = Files.list(dir)) {
            assertEquals(List.of("keys", "keys.lock"), leftovers.map(p -> p.getFileName().toString()).sorted().toList(),
                    "no temporary file left");
        }
    }

    @Test void setAndCreateRefuseWhatTheFileCouldntHold() throws Exception {
        Path f = dir.resolve("keys");
        assertThrows(NoSuchFileException.class, () -> ApiKeys.setPriority(f, "a", org.fornax4j.api.Priority.BATCH));
        ApiKeys.add(f, "a");
        String before = Files.readString(f);
        assertEquals("there is no key of that name in " + f, assertThrows(IllegalArgumentException.class,
                () -> ApiKeys.setPriority(f, "b", org.fornax4j.api.Priority.BATCH)).getMessage());
        assertEquals("a key's priority is live, interactive or batch, not background", assertThrows(IllegalArgumentException.class,
                () -> ApiKeys.setPriority(f, "a", org.fornax4j.api.Priority.BACKGROUND)).getMessage());
        assertEquals("a key's priority is live, interactive or batch, not background", assertThrows(IllegalArgumentException.class,
                () -> ApiKeys.create(f, "c", org.fornax4j.api.Priority.BACKGROUND)).getMessage());
        assertEquals(before, Files.readString(f), "nothing written");
        Files.writeString(f, before + "garbage\n");
        assertEquals("line 2: expected NAME sha256:HASH created=DATE [priority=CLASS]", assertThrows(IllegalArgumentException.class,
                () -> ApiKeys.setPriority(f, "a", org.fornax4j.api.Priority.BATCH)).getMessage());
    }

    /** set works through the same checked, held directory as add and revoke: a link to a keys file is refused. */
    @Test void setRefusesALinkAsAddAndRevokeDo() throws Exception {
        Path real = dir.resolve("real");
        ApiKeys.add(real, "a");
        String before = Files.readString(real);
        Path link;
        try { link = Files.createSymbolicLink(dir.resolve("keys"), real); }
        catch (UnsupportedOperationException | java.io.IOException e) { assumeTrue(false, "no symbolic links here"); return; }
        var e = assertThrows(IllegalArgumentException.class, () -> ApiKeys.setPriority(link, "a", org.fornax4j.api.Priority.BATCH));
        assertTrue(e.getMessage().contains("is a symbolic link"), e.getMessage());
        assertEquals(before, Files.readString(real));
    }
}
