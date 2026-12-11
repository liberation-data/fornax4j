package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.liberationdata.fornax.server.OwnedFile.KEYS;
import static org.liberationdata.fornax.server.OwnedFile.PLUGINS;

/**
 * The check the keys file and the plugins file share: the rule for a directory on the path, the walk that applies it,
 * and the file's owner. Each file's own tests ({@link KeysFileTest}, {@link PluginsTest}) drive it through the file.
 */
class OwnedFileTest {
    @TempDir Path dir;

    /** The walk's rule, from attributes: root's or the trusted user's, and shared with no one unless sticky. */
    @Test void aDirectoryOnThePathIsRootsOrTheTrustedUsersAndSharedOnlyIfSticky() {
        Path srv = Path.of("/srv/fornax");
        String me = System.getProperty("user.name");
        assertNull(OwnedFile.unsafeDirectory(srv, 0, "root", 040755, 1000, KEYS));
        assertNull(OwnedFile.unsafeDirectory(srv, 1000, me, 040700, 1000, KEYS));
        assertNull(OwnedFile.unsafeDirectory(srv, 0, "root", 041777, 1000, KEYS), "sticky, as /tmp");
        assertNull(OwnedFile.unsafeDirectory(srv, 0, "root", 041770, 1000, KEYS), "sticky, group-writable");
        assertEquals("has a directory on its path, /srv/fornax, that belongs to deploy, not root or " + me + ": deploy could put "
                + "a directory or file of their own in its place",
                OwnedFile.unsafeDirectory(srv, 1234, "deploy", 040755, 1000, KEYS));
        assertEquals(ApiKeysTest.sharedOnPath(srv, "group", "g"),
                OwnedFile.unsafeDirectory(srv, 0, "root", 040775, 1000, KEYS));
        assertEquals(ApiKeysTest.sharedOnPath(srv, "others", "o"),
                OwnedFile.unsafeDirectory(srv, 1000, me, 040757, 1000, KEYS));
        assertEquals(ApiKeysTest.sharedOnPath(srv, "group and others", "go"),
                OwnedFile.unsafeDirectory(srv, 0, "root", 040777, 1000, KEYS));
        // the trusted user unknown (a runtime without jdk.security.auth): root alone
        assertTrue(OwnedFile.unsafeDirectory(srv, 1000, me, 040700, -1, KEYS)
                .contains(", not root (this process's user can't be found here, so root alone is trusted)"));
        assertTrue(OwnedFile.trustedOwner(0, -1));
        assertTrue(ApiKeys.processUid() >= 0, "found on this JDK");
    }

    /**
     * The walk resolves a path as the kernel does, so it checks the directories the kernel would go through: the same
     * real path as {@code toRealPath} for a relative link, {@code ..} after a link (the link's target's parent, not the
     * link's), {@code .}, an absolute link, a chain of links and the root; a loop of links is refused, not followed for
     * ever.
     */
    @Test void theWalkResolvesAsTheKernelDoes() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX links");
        int me = ApiKeys.processUid();
        Path real = Files.createDirectories(dir.resolve("a").resolve("b").resolve("c"));
        Path links = Files.createDirectories(dir.resolve("links"));
        Files.createSymbolicLink(links.resolve("rel"), Path.of("../a/b/c"));
        Files.createSymbolicLink(links.resolve("abs"), real);
        Files.createSymbolicLink(links.resolve("chain"), Path.of("rel"));
        Files.createSymbolicLink(real.resolve("up"), Path.of(".."));
        for (Path p : List.of(links.resolve("rel"), links.resolve("abs"), links.resolve("chain"), links.resolve("rel/.."),
                links.resolve("chain/../../b"), links.resolve("./abs/."), real.resolve("up/c/up"), links.resolve("abs/up/c/up"),
                dir.getRoot()))
            assertEquals(p.toRealPath(), OwnedFile.walk(p, me, KEYS), p.toString());
        Files.createSymbolicLink(links.resolve("loop1"), Path.of("loop2"));
        Files.createSymbolicLink(links.resolve("loop2"), Path.of("loop1"));
        assertThrows(java.nio.file.FileSystemException.class, () -> OwnedFile.walk(links.resolve("loop1"), me, KEYS));
    }

    /**
     * The file itself must be root's or the server's user's too: its owner could add a key. Root's file, group
     * {@code fornax}, 0640, read by a server running as {@code fornax}, passes; a deploy user's doesn't.
     */
    @Test void theFileIsRootsOrTheServersUsers() {
        assertNull(OwnedFile.owner(0, "root", 990, KEYS));
        assertNull(OwnedFile.owner(990, "fornax", 990, KEYS));
        assertEquals("belongs to deploy, not root or " + System.getProperty("user.name") + " (the server's user): deploy could add "
                + "a key of their own; keep it root's or the server's user's", OwnedFile.owner(1234, "deploy", 990, KEYS));
        assertNotNull(OwnedFile.owner(990, "fornax", -1, KEYS), "the server's user unknown: root alone");
        }

    /** The same rule, in the plugins file's words: its own noun and what its writer could do. */
    @Test void eachFileIsNamedInItsOwnWords() {
        Path srv = Path.of("/srv/fornax");
        String me = System.getProperty("user.name");
        assertEquals("has a directory on its path, /srv/fornax, that group can write: they could put a directory or file of "
                + "their own in its place; chmod g-w /srv/fornax, or keep the plugins file elsewhere",
                OwnedFile.unsafeDirectory(srv, 0, "root", 040775, 1000, PLUGINS));
        assertEquals("belongs to deploy, not root or " + me + " (the server's user): deploy could name a plugin of their own; "
                + "keep it root's or the server's user's", OwnedFile.owner(1234, "deploy", 990, PLUGINS));
        assertNull(OwnedFile.owner(0, "root", 990, PLUGINS));
    }
}
