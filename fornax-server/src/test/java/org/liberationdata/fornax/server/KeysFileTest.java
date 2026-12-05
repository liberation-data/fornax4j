package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The keys file as a server reads it: at start, which fails closed, and again while it runs, at most once a second. */
class KeysFileTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final AtomicLong now = new AtomicLong(1_000_000_000_000L);

    KeysFile open(Path f) { return new KeysFile(f, null, logged::add, now::get); }

    /** Writes the file as {@code keys add} would leave it, readable by its owner alone, so there's no warning in the log. */
    static Path write(Path f, String content) throws java.io.IOException {
        Files.writeString(f, content);
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        return f;
    }

    void tick() { now.addAndGet(KeysFile.INTERVAL_NANOS); }

    String startError(Path f) { return assertThrows(IllegalArgumentException.class, () -> open(f)).getMessage(); }

    @Test void anEmptyOrCommentsOnlyFileLetsNoRequestIn() throws Exception {
        Path f = dir.resolve("keys");
        for (String content : List.of("", "\n\n", "# nobody yet\n", "  # still nobody\n\n")) {
            write(f, content);
            KeysFile k = open(f);
            assertNotNull(k.current(), "read, not unreadable: " + content);
            assertEquals(0, k.current().size());
            assertNull(k.current().match(""));
            assertNull(k.current().match("fxk_anything"));
        }
        assertEquals("API keys: 0 (none: every request is refused)", logged.get(0));
    }

    @Test void eachStartupErrorSaysWhy() throws Exception {
        Path f = dir.resolve("keys");
        assertEquals("the API keys file " + f + " doesn't exist", startError(f));
        write(f, "laptop\n");
        assertEquals("the API keys file " + f + " is malformed: line 1: expected NAME sha256:HASH created=DATE", startError(f));
        write(f, ApiKeysTest.line("a", "1") + "\n" + ApiKeysTest.line("a", "2") + "\n");
        assertTrue(startError(f).endsWith("line 2: a duplicate name: line 1 has it too"));
        write(f, ApiKeysTest.line("default", "1") + "\n");
        assertTrue(startError(f).endsWith("line 1: the name default is reserved for --api-key's key"));
        write(f, ApiKeysTest.line("a", "1").replace("sha256:", "md5:") + "\n");
        assertTrue(startError(f).endsWith("line 1: an unknown hash tag (only sha256: is known)"));
        assertEquals("the API keys file " + dir + " isn't a regular file (a directory, a FIFO or a device, say): a keys file is "
                + "a plain file", startError(dir));
        assertTrue(logged.isEmpty(), "nothing logged as if it had started");
    }

    @Test void anUnreadableFileIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "1") + "\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("-w-------"));
        assumeTrue(!Files.isReadable(f), "root reads anything");
        assertEquals("the API keys file " + f + " can't be read (permission denied)", startError(f));
    }

    @Test void aRevokedKeyIsRefusedFromTheNextLookButNotBefore() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n" + ApiKeysTest.line("b", "kb") + "\n");
        KeysFile k = open(f);
        assertEquals("API keys: 2 (a, b)", logged.get(0));
        assertEquals("a", k.current().match("ka"));
        ApiKeys.revoke(f, "a");
        now.addAndGet(KeysFile.INTERVAL_NANOS - 1);
        assertEquals("a", k.current().match("ka"), "not looked at again within the second");
        now.addAndGet(1);
        assertNull(k.current().match("ka"));
        assertEquals("b", k.current().match("kb"));
        assertEquals("API keys: 1 (b)", logged.get(1));
        tick();
        k.current();
        assertEquals(2, logged.size(), "an unchanged file isn't parsed or logged again");
    }

    /** An editor can save twice in one second at the same size: the content's hash tells them apart. */
    @Test void aSameSizeSameTimeEditIsSeen() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "k1") + "\n");
        FileTime mtime = Files.getLastModifiedTime(f);
        long size = Files.size(f);
        KeysFile k = open(f);
        assertEquals("a", k.current().match("k1"));
        write(f, ApiKeysTest.line("a", "k2") + "\n");
        Files.setLastModifiedTime(f, mtime);
        assertEquals(size, Files.size(f));
        assertEquals(mtime, Files.getLastModifiedTime(f));
        tick();
        assertNull(k.current().match("k1"));
        assertEquals("a", k.current().match("k2"));
    }

    @Test void aFileThatTurnsBadRefusesEverythingIsLoggedOnceAndRecovers() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        write(f, "a sha256:nothex created=2026-12-06\n");
        for (int i = 0; i < 5; i++) { tick(); assertNull(k.current(), "unreadable: every request a 503"); }
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " is malformed: line 1: a sha256: hash is 64 lowercase hex "
                + "digits; every request is refused (503) until it is fixed"), logged);
        write(f, "a sha256:nothex created=2026-12-07\n");   // another bad file: said again
        tick();
        assertNull(k.current());
        assertEquals(3, logged.size());
        Files.delete(f);
        for (int i = 0; i < 3; i++) { tick(); assertNull(k.current()); }
        assertEquals("the API keys file " + f + " doesn't exist; every request is refused (503) until it is fixed", logged.get(3));
        assertEquals(4, logged.size(), "once, not per request");
        write(f, ApiKeysTest.line("a", "ka") + "\n");   // as it was before: recovers
        tick();
        assertEquals("a", k.current().match("ka"));
        assertEquals("API keys: 1 (a)", logged.get(4));
    }

    /** One key under two names, which revoking one name would leave working, is a malformed file at reload too: a 503. */
    @Test void theSameKeyUnderTwoNamesAtReloadRefusesEverything() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        write(f, ApiKeysTest.line("a", "ka") + "\n" + ApiKeysTest.line("b", "ka") + "\n");
        for (int i = 0; i < 3; i++) { tick(); assertNull(k.current(), "every request a 503"); }
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " is malformed: line 2: the same key as line 1: "
                + "revoking one name would leave it working; every request is refused (503) until it is fixed"), logged);
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        tick();
        assertEquals("a", k.current().match("ka"));
    }

    /**
     * The API key may be the same key as one of the file's lines: not refused (the file alone is checked for that), and
     * matched under the file's name; revoking that line leaves the API key working, as {@code --api-key} still says it.
     */
    @Test void theApiKeyMayBeTheSameKeyAsALine() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "sk-mine") + "\n");
        KeysFile k = new KeysFile(f, ApiKeys.digest("sk-mine"), logged::add, now::get);
        assertEquals("API keys: 2 (default, a)", logged.get(0));
        assertEquals("a", k.current().match("sk-mine"), "the file's name, the more specific");
        ApiKeys.revoke(f, "a");
        tick();
        assertEquals("default", k.current().match("sk-mine"));
    }

    @Test void theApiKeyIsKeptAcrossReloads() throws Exception {
        Path f = dir.resolve("keys");
        write(f, "");
        KeysFile k = new KeysFile(f, ApiKeys.digest("sk-mine"), logged::add, now::get);
        assertEquals("API keys: 1 (default)", logged.get(0));
        assertEquals("default", k.current().match("sk-mine"));
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        tick();
        assertEquals("default", k.current().match("sk-mine"));
        assertEquals("a", k.current().match("ka"));
        assertEquals("API keys: 2 (default, a)", logged.get(1));
    }

    @Test void aFileOthersMayReadIsWarnedOfAtStart() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = dir.resolve("keys");
        write(f, "");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        open(f);
        assertEquals(1, logged.size(), "no warning for 0600: " + logged);
        // the advice takes away only what was warned of: a server reading through its group must keep reading
        for (var c : List.of(List.of("rw-r-----", "group", "chmod g-r it, unless the server reads it through its group"),
                List.of("rw----r--", "others", "chmod o-r it"),
                List.of("rw-r--r--", "group and others", "chmod go-r it (o-r if the server reads it through its group)"))) {
            logged.clear();
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(c.get(0)));
            open(f);
            assertEquals("warning: the API keys file " + f + " is readable by " + c.get(1) + "; " + c.get(2), logged.get(1));
        }
    }

    /** Requests that come while one looks at the file don't wait for it: they go on with the keys there are. */
    @Test void onlyOneRequestLooksAtATime() throws Exception {
        Path f = dir.resolve("keys");
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        var inLook = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        AtomicLong calls = new AtomicLong();
        // the clock is read inside the look: block there, on the second read of a look, to hold the lock
        KeysFile k = new KeysFile(f, null, logged::add, () -> {
            long t = now.get();
            if (Thread.currentThread().getName().equals("looker") && calls.incrementAndGet() == 2) {
                inLook.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return t;
        });
        tick();
        Thread looker = new Thread(k::current, "looker");
        looker.start();
        assertTrue(inLook.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals("a", k.current().match("ka"), "answered at once with the keys it has");
        release.countDown();
        looker.join(5000);
        assertFalse(looker.isAlive());
    }
    /** Whoever may write the file or its directory could add a key of their own: the server doesn't start. */
    @Test void aFileOrDirectoryOthersMayWriteIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        Path real = f.toRealPath();
        for (var c : List.of(List.of("rw--w----", "group", "g-w"), List.of("rw-----w-", "others", "o-w"),
                List.of("rw--w--w-", "group and others", "go-w"))) {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(c.get(0)));
            assertEquals("the API keys file " + f + " can be written by " + c.get(1) + ", who could add a key of their own: chmod "
                    + c.get(2) + " " + real, startError(f));
        }
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwx---"));
        try {
            assertEquals("the API keys file " + f + " is in a directory writable by group (" + real.getParent() + "), who could "
                    + "put a file of their own in its place: keep the keys file in a directory only its owner can write, such "
                    + "as ~/.config/fornax (0700), or chmod g-w " + real.getParent(), startError(f));
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
        assertTrue(logged.isEmpty(), "nothing logged as if it had started");
    }

    /** A relative path (--keys keys, from the server's directory) is checked as its real file and directory. */
    @Test void aRelativePathIsCheckedAsItsRealFile() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        Path relative = Path.of("").toAbsolutePath().relativize(f.toAbsolutePath());
        assertFalse(relative.isAbsolute());
        assertEquals("a", open(relative).current().match("ka"));
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw--w----"));
        assertEquals("the API keys file " + relative + " can be written by group, who could add a key of their own: chmod g-w "
                + f.toRealPath(), startError(relative));
    }

    /** A link is followed by the server, and every directory counts: the file's, and each link's, which can repoint it. */
    @Test void aLinkedFilesTwoDirectoriesAreChecked() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path shared = Files.createDirectories(dir.resolve("shared")), safe = Files.createDirectories(dir.resolve("safe"));
        Path inShared = write(shared.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        Path linkFromSafe = Files.createSymbolicLink(safe.resolve("keys"), inShared);
        Path inSafe = write(safe.resolve("real"), ApiKeysTest.line("a", "ka") + "\n");
        Path linkFromShared = Files.createSymbolicLink(shared.resolve("link"), inSafe);
        // a chain, safe/chain -> shared/link -> safe/real: whoever may write shared could repoint its middle link
        Path chain = Files.createSymbolicLink(safe.resolve("chain"), linkFromShared);
        assertEquals("a", open(linkFromSafe).current().match("ka"), "followed, and both directories are 0700");
        assertEquals("a", open(chain).current().match("ka"));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx---rwx"));
        try {
            String e = startError(linkFromSafe);
            assertTrue(e.contains("writable by others (" + shared.toRealPath() + ")"), e);
            e = startError(linkFromShared);
            assertTrue(e.contains("writable by others (" + shared.toRealPath() + ")"), e);
            e = startError(chain);
            assertTrue(e.contains("writable by others (" + shared.toRealPath() + ")"), e);
        } finally {
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** Write bits that appear while it runs fail closed, as a malformed file does: a 503, logged once, until fixed. */
    @Test void aFileThatTurnsWritableByOthersRefusesEverythingUntilFixed() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-rw----"));
        for (int i = 0; i < 3; i++) { tick(); assertNull(k.current(), "every request a 503"); }
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " can be written by group, who could add a key of "
                + "their own: chmod g-w " + f.toRealPath() + "; every request is refused (503) until it is fixed"), logged);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        tick();
        assertEquals("a", k.current().match("ka"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx---rwx"));
        try {
            tick();
            assertNull(k.current(), "its directory too");
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
        tick();
        assertEquals("a", k.current().match("ka"));
    }

    /**
     * A file gone between its read and the write-bit check isn't taken as safe: whoever may write its directory could
     * put their file there for the read and take it away before the check. What was read is refused, at reload and at
     * start.
     */
    @Test void aFileGoneBeforeItsCheckIsRefused() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        var vanish = new java.util.concurrent.atomic.AtomicBoolean();
        KeysFile.Reader reader = p -> {
            byte[] content = ApiKeys.read(p);
            if (vanish.get()) Files.delete(p);
            return content;
        };
        KeysFile k = new KeysFile(f, null, logged::add, now::get, reader);
        write(f, ApiKeysTest.line("evil", "kevil") + "\n");
        vanish.set(true);
        tick();
        assertNull(k.current(), "what was read isn't used");
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " doesn't exist; every request is refused (503) "
                + "until it is fixed"), logged);
        write(f, ApiKeysTest.line("evil", "kevil") + "\n");
        assertEquals("the API keys file " + f + " doesn't exist",
                assertThrows(IllegalArgumentException.class, () -> new KeysFile(f, null, logged::add, now::get, reader))
                        .getMessage());
    }

    /** Over 1 MiB isn't a keys file: refused at start, a 503 at reload. */
    @Test void aFileOver1MiBIsMalformed() throws Exception {
        Path f = dir.resolve("keys");
        String huge = "#".repeat(ApiKeys.MAX_BYTES) + "\n";
        write(f, huge);
        assertEquals("the API keys file " + f + " is malformed: it is over 1 MiB, too big to be a keys file", startError(f));
        write(f, ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        write(f, huge);
        tick();
        assertNull(k.current());
        assertEquals("the API keys file " + f + " is malformed: it is over 1 MiB, too big to be a keys file; every request is "
                + "refused (503) until it is fixed", logged.get(1));
    }

    /**
     * A look stuck in a read (a hung NFS or FUSE mount) holds the lock: the other requests go on with the keys there are
     * for a while, but once the look has gone {@link KeysFile#STALE_NANOS} they are refused (503), and it is logged once.
     */
    @Test void aStalledLookRefusesEveryRequestOnceItHasGone5s() throws Exception {
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        var inRead = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        KeysFile k = new KeysFile(f, null, logged::add, now::get, p -> {
            if (Thread.currentThread().getName().equals("looker")) {
                inRead.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return ApiKeys.read(p);
        });
        tick();
        Thread looker = new Thread(k::current, "looker");
        looker.start();
        assertTrue(inRead.await(5, java.util.concurrent.TimeUnit.SECONDS));
        now.addAndGet(KeysFile.STALE_NANOS - 1);
        assertEquals("a", k.current().match("ka"), "not stale yet: the keys there are");
        now.addAndGet(1);
        assertNull(k.current(), "stale: a 503");
        assertNull(k.current());
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " has been read for over 5 s without an answer (a "
                + "stalled file system?); every request is refused (503) until it answers"), logged);
        release.countDown();
        looker.join(5000);
        assertFalse(looker.isAlive());
        assertEquals("a", k.current().match("ka"), "answered: the keys again");
    }

    /**
     * Staleness is timed from when the look under way began, not from the last look: after a quiet minute, a request
     * that comes while another's look is under way, a look as fast as any, gets the keys rather than a 503.
     */
    @Test void aLookAfterAQuietSpellIsNotStale() throws Exception {
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        var inRead = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        KeysFile k = new KeysFile(f, null, logged::add, now::get, p -> {
            if (Thread.currentThread().getName().equals("looker")) {
                inRead.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return ApiKeys.read(p);
        });
        now.addAndGet(60 * KeysFile.INTERVAL_NANOS);   // no request for a minute
        Thread looker = new Thread(k::current, "looker");
        looker.start();
        assertTrue(inRead.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals("a", k.current().match("ka"), "a look just begun isn't a stalled one");
        release.countDown();
        looker.join(5000);
        assertFalse(looker.isAlive());
        assertEquals(List.of("API keys: 1 (a)"), logged, "no stall logged");
    }

    /**
     * A look that fails other than by a bad file (a RuntimeException, an Error) fails closed too, logged once, and
     * the next look still comes: before, it went up through the request, and the look time never moved on.
     */
    @Test void aLookThatThrowsFailsClosedAndTheNextOneRuns() throws Exception {
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        var failures = new java.util.concurrent.atomic.AtomicInteger();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        KeysFile k = new KeysFile(f, null, logged::add, now::get, p -> {
            reads.incrementAndGet();
            if (failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new IllegalStateException("boom");
            return ApiKeys.read(p);
        });
        failures.set(2);
        tick();
        assertNull(assertDoesNotThrow(k::current), "no keys");
        assertNull(k.current(), "within the second: the same, no new look");
        assertEquals(2, reads.get());
        tick();
        assertNull(k.current(), "the next look ran, and failed the same way");
        assertEquals(3, reads.get());
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " can't be read (IllegalStateException: boom); every "
                + "request is refused (503) until it is fixed"), logged, "logged once for the same reason");
        tick();
        assertEquals("a", k.current().match("ka"), "recovers");
        assertEquals(4, reads.get());
        var error = new java.util.concurrent.atomic.AtomicBoolean();
        k = new KeysFile(f, null, logged::add, now::get, p -> {
            if (error.get()) throw new StackOverflowError();
            return ApiKeys.read(p);
        });
        error.set(true);
        tick();
        assertNull(assertDoesNotThrow(k::current), "an Error too");
        error.set(false);
        tick();
        assertEquals("a", k.current().match("ka"));
    }

    /**
     * A FIFO is refused, never opened: with no writer, the open would wait for ever, holding the look, and every
     * request would be a 503 until a restart. A startup error at start, and a 503 logged once at reload. Under a
     * timeout, so a regression fails rather than hangs. (Before, both waited for ever.)
     */
    @Test void aFifoIsRefusedNotOpened() throws Exception {
        Path fifo = dir.resolve("fifo");
        ApiKeysTest.mkfifo(fifo);
        String why = "the API keys file " + fifo + " isn't a regular file (a directory, a FIFO or a device, say): a keys file is "
                + "a plain file";
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> assertEquals(why, startError(fifo)));
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        Files.delete(f);
        ApiKeysTest.mkfifo(f);
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            for (int i = 0; i < 3; i++) { tick(); assertNull(k.current(), "every request a 503"); }
        });
        assertEquals(List.of("API keys: 1 (a)", "the API keys file " + f + " isn't a regular file (a directory, a FIFO or a "
                + "device, say): a keys file is a plain file; every request is refused (503) until it is fixed"), logged);
    }

    /**
     * A directory above the file's that its group or others may write stops the server, though the file's own is
     * 0700: whoever may write it could rename the file's directory away and put their own, with their own keys file,
     * in its place. At reload it is a 503. A sticky one (as /tmp, above every {@code @TempDir}) is passed through.
     * (Before, only the file's own directory was checked.)
     */
    @Test void aDirectoryAboveOthersMayWriteIsAStartupErrorUnlessSticky() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path shared = Files.createDirectories(dir.resolve("shared"));
        Path own = Files.createDirectories(shared.resolve("own"));
        Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("rwx------"));
        Path f = write(own.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        KeysFile k = open(f);
        try {
            for (var c : List.of(List.of("rwxrwx---", "group", "g"), List.of("rwx---rwx", "others", "o"))) {
                Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString(c.get(0)));
                assertEquals("the API keys file " + f + " " + ApiKeysTest.sharedOnPath(shared.toRealPath(), c.get(1), c.get(2)),
                        startError(f));
                tick();
                assertNull(k.current(), "a 503 at reload");
            }
            ApiKeysTest.chmod("1777", shared);
            assertEquals("a", open(f).current().match("ka"));
            tick();
            assertEquals("a", k.current().match("ka"), "recovers");
        } finally {
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * Every directory on the path must be root's or the server's user's: one someone else owns stops it. Shown with the
     * server taken to run as another user, so that this user's own temporary directory is someone else's to it.
     */
    @Test void aDirectoryOnThePathSomeoneElseOwnsIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        int other = 4242;
        assumeTrue(ApiKeys.processUid() != other && ApiKeys.processUid() != 0, "not run as root, or as the other user");
        Path f = write(dir.resolve("keys"), ApiKeysTest.line("a", "ka") + "\n");
        String me = Files.getOwner(dir).getName();
        var e = assertThrows(IllegalArgumentException.class,
                () -> new KeysFile(f, null, logged::add, now::get, ApiKeys::read, other));
        assertTrue(e.getMessage().startsWith("the API keys file " + f + " has a directory on its path, "), e.getMessage());
        assertTrue(e.getMessage().contains(", that belongs to " + me + ", not root or "), e.getMessage());
        assertEquals("a", open(f).current().match("ka"), "this user's own, as the server's user: started");
    }

    /**
     * The file itself must be root's or the server's user's too: its owner could add a key. Root's file, group
     * {@code fornax}, 0640, read by a server running as {@code fornax}, passes; a deploy user's doesn't.
     */
    @Test void theFileIsRootsOrTheServersUsers() {
        assertNull(KeysFile.owner(0, "root", 990));
        assertNull(KeysFile.owner(990, "fornax", 990));
        assertEquals("belongs to deploy, not root or " + System.getProperty("user.name") + " (the server's user): deploy could add "
                + "a key of their own; keep it root's or the server's user's", KeysFile.owner(1234, "deploy", 990));
        assertNotNull(KeysFile.owner(990, "fornax", -1), "the server's user unknown: root alone");
    }
}
