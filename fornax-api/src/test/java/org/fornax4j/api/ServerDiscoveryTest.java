package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.internal.StrictModes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The client's side of the discovery file (#939): where it is on each platform and machine, what of it is read (format
 * 1, unknown fields ignored, anything a server doesn't write refused), and the stale check (a live process that proves
 * it holds the token at /health within the time, before the token is ever sent).
 */
class ServerDiscoveryTest {
    @TempDir Path tmp;
    HttpServer health;
    final CountDownLatch release = new CountDownLatch(1);
    /** The requests the stand-in /health has had. */
    final java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
    /** The Authorization headers the stand-in /health was sent: none, ever, if the token stays with the client. */
    final java.util.List<String> authorizations = new java.util.concurrent.CopyOnWriteArrayList<>();

    @AfterEach void stop() {
        release.countDown();
        if (health != null) health.stop(0);
    }

    static final String TOKEN = "kM3vQ7zT1pXbN4wR8sYcD2fH6jL0aE5gU9iO3kP7mVw";

    static String file(String url, int port, long pid, String extra) {
        return "{\"format\": 1, \"url\": \"" + url + "\", \"port\": " + port + ", \"pid\": " + pid
                + ", \"version\": \"0.4.5\", \"token\": \"" + TOKEN + "\", \"started\": \"2026-12-18T05:12:09Z\"" + extra + "}";
    }

    @Test void theDataDirIsThePlatformsPlaceForData() {
        Map<String, String> none = Map.of();
        assertEquals(Path.of("/Users/jb/Library/Application Support/fornax/server"),
                ServerDiscovery.defaultDataDir("Mac OS X", none::get, "/Users/jb"));
        assertEquals(Path.of("C:\\Users\\jb\\AppData\\Local", "fornax", "server"),
                ServerDiscovery.defaultDataDir("Windows 11", Map.of("LOCALAPPDATA", "C:\\Users\\jb\\AppData\\Local")::get, "C:\\Users\\jb"));
        assertEquals(Path.of("C:\\Users\\jb", "AppData", "Local", "fornax", "server"),
                ServerDiscovery.defaultDataDir("Windows 11", none::get, "C:\\Users\\jb"));
        assertEquals(Path.of("/home/jb/.local/share/fornax/server"), ServerDiscovery.defaultDataDir("Linux", none::get, "/home/jb"));
        assertEquals(Path.of("/data/fornax/server"), ServerDiscovery.defaultDataDir("Linux", Map.of("XDG_DATA_HOME", "/data")::get, "/home/jb"));
        assertEquals(Path.of("/home/jb/.local/share/fornax/server"),
                ServerDiscovery.defaultDataDir("Linux", Map.of("XDG_DATA_HOME", "relative")::get, "/home/jb"), "not a full path: ignored");
        assertEquals(Path.of("/home/jb/.local/share/fornax/server"),
                ServerDiscovery.defaultDataDir("FreeBSD", none::get, "/home/jb"), "the others as Linux");
    }

    /** FORNAX_DATA_DIR moves the whole folder, the file with it, as --data-dir does for the server; blank is unset. */
    @Test void fornaxDataDirMovesTheFile() {
        assertEquals(Path.of("/srv/fornax"), ServerDiscovery.dataDir(Map.of("FORNAX_DATA_DIR", "/srv/fornax")::get, "Linux", () -> "/home/jb"));
        assertEquals(Path.of("/srv/fornax", "hosts", ServerDiscovery.hostName(), "server.json"), ServerDiscovery.file(Path.of("/srv/fornax")));
        String home = home();
        assertEquals(Path.of(home, ".local/share/fornax/server"),
                ServerDiscovery.dataDir(Map.of("FORNAX_DATA_DIR", " ")::get, "Linux", () -> home));
        assertEquals(Path.of(home, "Library/Application Support/fornax/server"),
                ServerDiscovery.dataDir(Map.<String, String>of()::get, "Mac OS X", () -> home));
    }

    /**
     * An account's home under tmp, for a data directory found without FORNAX_DATA_DIR: the shared server's config is
     * looked for there, every directory on its way checked ({@link SharedLocations}), so a made-up home such as
     * {@code /home/jb} would be refused on macOS, whose {@code /home} links into the admin group's
     * {@code /System/Volumes/Data} (#1281).
     */
    String home() { return tmp.resolve("home").toString(); }

    /** 0.4.8's dataDir, with the home as a String, still works: it is the Supplier one's, the home given as it is. */
    @SuppressWarnings("removal")
    @Test void theDeprecatedDataDirIsTheSuppliersOne() {
        assertEquals(Path.of("/srv/fornax"), ServerDiscovery.dataDir(Map.of("FORNAX_DATA_DIR", "/srv/fornax")::get, "Linux", "/home/jb"));
        String home = home();
        for (String os : new String[] {"Linux", "Mac OS X"}) {
            Map<String, String> env = Map.of("FORNAX_DATA_DIR", " ", "XDG_DATA_HOME", "/data");
            assertEquals(ServerDiscovery.dataDir(env::get, os, () -> home), ServerDiscovery.dataDir(env::get, os, home), os);
        }
        assertEquals(Path.of(home, "Library/Application Support/fornax/server"),
                ServerDiscovery.dataDir(Map.<String, String>of()::get, "Mac OS X", home));
    }

    /**
     * Each machine has its own folder in a data directory, named so that Java, Node's os.hostname() and Python's
     * socket.gethostname() give the same: the first label, ASCII lowercased, anything but [a-z0-9-] a dash.
     */
    @Test void theHostFolderIsTheHostNamesFirstLabelNormalised() {
        assertEquals("studio-mac-mini", ServerDiscovery.normalizeHost("Studio-Mac-mini.local"));
        assertEquals("sidepiece", ServerDiscovery.normalizeHost("sidepiece.tail8c7b6f.ts.net"));
        assertEquals("build-07", ServerDiscovery.normalizeHost("BUILD-07"));
        assertEquals("my-box-1", ServerDiscovery.normalizeHost("my_box 1"));
        assertEquals("caf-", ServerDiscovery.normalizeHost("Café"), "non-ASCII is a dash, not lowercased");
        assertEquals("a-b", ServerDiscovery.normalizeHost("a\uD83D\uDE00b"), "one dash per code point");
        assertEquals("-", ServerDiscovery.normalizeHost("\u212A"), "the Kelvin sign isn't k");
        assertEquals("host", ServerDiscovery.normalizeHost("  host\n"));
        for (String empty : new String[]{"", " ", ".local", ".", null})
            assertEquals("localhost", ServerDiscovery.normalizeHost(empty), String.valueOf(empty));
        assertEquals(Path.of("/srv/fornax", "hosts", "box", "server.json"), ServerDiscovery.file(Path.of("/srv/fornax"), "Box.lan"));
        assertEquals(Path.of("/srv/fornax", "hosts", "box"), ServerDiscovery.hostDir(Path.of("/srv/fornax"), "Box.lan"));
        assertEquals(Path.of("/srv/fornax", "hosts", "videos"), ServerDiscovery.hostDir(Path.of("/srv/fornax"), "Videos"),
                "apart from the server's own folders");
        assertEquals(Path.of("/srv/fornax", "hosts", "hosts"), ServerDiscovery.hostDir(Path.of("/srv/fornax"), "Hosts"),
                "a machine named hosts has its folder in hosts/ too");
    }

    /**
     * Vectors for every language's client to copy: name as the OS gives it, then its folder. Only ASCII whitespace is
     * stripped (U+0009 to U+000D and U+0020), as Java's strip(), JavaScript's trim() and Python's str.strip() differ
     * past it; any other whitespace is a code point like the rest, so a dash.
     */
    @Test void theHostFolderMatchesTheContractsVectors() {
        String[][] vectors = {
                {" Host-A.local \n", "host-a"},
                {"\t\u000B\u000Chost\r\n", "host"},     // tab, vertical tab, form feed, CR, LF: stripped
                {"\u3000ws", "-ws"},                       // ideographic space: kept, so one dash
                {"\u00A0ws\u00A0", "-ws-"},                // no-break space: kept (JS's trim() strips it)
                {"\u0085ws", "-ws"},                       // NEL: kept (Python's strip() strips it)
                {"\u001Cws", "-ws"},                       // file separator: kept (Java's and Python's strip() strip it)
                {"Café-Box.lan", "caf--box"},
                {"\u5DE5\u4F5C\u7AD9-1", "----1"},          // 工作站-1: three code points, three dashes, then -1
                {"DESKTOP-7Q2X", "desktop-7q2x"},
                {"\uD83D\uDE42pc", "-pc"},                  // 🙂pc: one code point (a surrogate pair), one dash
                {"", "localhost"},
                {".", "localhost"},
                {" \t\n", "localhost"},
        };
        for (String[] v : vectors) assertEquals(v[1], ServerDiscovery.normalizeHost(v[0]), v[0]);
    }

    /**
     * On Windows the name is GetComputerNameExW's; when that call fails, COMPUTERNAME, then localhost, never HOSTNAME
     * (which an MSYS shell may set to something else). Only the Windows branch calls it.
     */
    @Test void windowsTakesTheWin32NameThenComputerNameThenLocalhost() {
        Map<String, String> env = Map.of("COMPUTERNAME", "BOX-15", "HOSTNAME", "msys");
        assertEquals("b-ro-pc-7", ServerDiscovery.hostName("Windows 11", env::get, () -> "Büro-PC-7"));
        assertEquals("box-15", ServerDiscovery.hostName("Windows 11", env::get, () -> null));
        assertEquals("box-15", ServerDiscovery.hostName("Windows 11", env::get, () -> " "));
        // only ASCII whitespace makes a name blank: one of only a Unicode space is the contract's "-", not a fallback
        assertEquals("-", ServerDiscovery.hostName("Windows 11", env::get, () -> "\u3000"));
        assertEquals("--", ServerDiscovery.hostName("Windows 11", env::get, () -> "\u2028\u001C"));
        assertEquals("localhost", ServerDiscovery.hostName("Windows 11", Map.of("HOSTNAME", "msys")::get, () -> null));
        String os = System.getProperty("os.name");
        if (!os.toLowerCase(java.util.Locale.ROOT).startsWith("windows"))
            assertEquals(ServerDiscovery.hostName(), ServerDiscovery.hostName(os, System::getenv,
                    () -> { throw new AssertionError("the Win32 call on " + os); }));
    }

    /** This machine's name is the system's, normalised, never looked up: on Linux, the kernel's. */
    @Test void theHostNameIsTheSystemsAndNeverEmpty() throws IOException {
        String name = ServerDiscovery.hostName();
        assertTrue(name.matches("[a-z0-9-]+"), name);
        Path kernel = Path.of("/proc/sys/kernel/hostname");
        if (System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("linux") && Files.isReadable(kernel))
            assertEquals(ServerDiscovery.normalizeHost(Files.readString(kernel).strip()), name);
    }

    @Test void aFormat1FileIsReadAndItsUnknownFieldsIgnored() {
        var s = ServerDiscovery.parse(file("http://127.0.0.1:54154", 54154, 41237,
                ", \"later\": {\"nested\": [1, 2]}, \"cluster\": null")).orElseThrow();
        assertEquals(URI.create("http://127.0.0.1:54154"), s.url());
        assertEquals(URI.create("http://127.0.0.1:54154/v1"), s.openAiBase());
        assertEquals(54154, s.port());
        assertEquals(41237, s.pid());
        assertEquals("0.4.5", s.version());
        assertEquals(TOKEN, s.token().reveal());
        assertEquals(Instant.parse("2026-12-18T05:12:09Z"), s.started());
        assertFalse(s.toString().contains(TOKEN), "the token prints hidden: " + s);
        assertNull(s.pidStarted(), "optional");
        assertEquals(Instant.parse("2026-12-18T05:12:07.412Z"), ServerDiscovery.parse(file("http://127.0.0.1:54154", 54154,
                41237, ", \"pidStarted\": \"2026-12-18T05:12:07.412Z\"")).orElseThrow().pidStarted());
        assertTrue(ServerDiscovery.parse(file("http://[::1]:8080", 8080, 7, "")).isPresent(), "IPv6 loopback");
    }

    /** No server: another format, a field missing or of another type, or a url a server never writes. */
    @Test void anythingButFormat1IsNoServer() {
        String good = file("http://127.0.0.1:54154", 54154, 41237, "");
        assertTrue(ServerDiscovery.parse(good).isPresent());
        for (String bad : new String[]{
                good.replace("\"format\": 1", "\"format\": 2"),
                good.replace("\"format\": 1", "\"format\": \"1\""),
                good.replace("\"format\": 1", "\"format\": 1.5"),
                good.replace("\"format\": 1, ", ""),
                good.replace("\"pid\": 41237, ", ""),
                good.replace("\"pid\": 41237", "\"pid\": \"41237\""),
                good.replace("\"pid\": 41237", "\"pid\": 0"),
                good.replace("\"token\": \"" + TOKEN + "\"", "\"token\": \"\""),
                good.replace(TOKEN, TOKEN + "\\r\\nX-Other: 1"),           // would add a header to the request
                good.replace(TOKEN, "two words"),
                good.replace("2026-12-18T05:12:09Z", "yesterday"),
                file("http://127.0.0.1:54155", 54154, 41237, ""),          // not its port
                file("http://192.168.1.5:54154", 54154, 41237, ""),        // not loopback: the token would go there
                file("http://example.com:54154", 54154, 41237, ""),        // a name, never looked up
                file("http://localhost:54154", 54154, 41237, ""),          // a name too: resolved again on each connection
                file("http://LOCALHOST:54154", 54154, 41237, ""),
                file("http://127.0.0.2:54154", 54154, 41237, ""),          // loopback, but not a literal a server writes
                file("http://127.1:54154", 54154, 41237, ""),              // 127.0.0.1 spelled another way
                file("http://[0:0:0:0:0:0:0:1]:54154", 54154, 41237, ""),  // ::1 spelled another way
                file("http://[::ffff:127.0.0.1]:54154", 54154, 41237, ""),
                file("https://127.0.0.1:54154", 54154, 41237, ""),
                file("http://127.0.0.1:54154/v1", 54154, 41237, ""),
                file("http://127.0.0.1:54154?v=1", 54154, 41237, ""),
                file("http://127.0.0.1:54154#v1", 54154, 41237, ""),        // url + "/health" would be the fragment
                file("http://me@127.0.0.1:54154", 54154, 41237, ""),
                file("http://127.0.0.1:70000", 70000, 41237, ""),
                file("http://127.0.0.1", 80, 41237, ""),                   // no port of its own
                good.replace("}", ", \"pidStarted\": \"soon\"}"),
                good.replace("}", ", \"pidStarted\": 1734498729}"),
                good.replace("}", ", \"pidStarted\": null}"),
                "[1]", "{", "", "null"})
            assertTrue(ServerDiscovery.parse(bad).isEmpty(), bad);
    }

    @Test void aMissingUnreadableOrHugeFileIsNoServer() throws IOException {
        assertTrue(ServerDiscovery.read(tmp.resolve("server.json")).isEmpty());
        assertTrue(ServerDiscovery.read(Files.createDirectories(tmp.resolve("dir"))).isEmpty());
        assertTrue(ServerDiscovery.read(tmp.getRoot()).isEmpty(), "a root, which has no folder");
        Path huge = ownerOnly(tmp.resolve("huge.json"), file("http://127.0.0.1:1", 1, 1,
                ", \"pad\": \"" + "x".repeat(ServerDiscovery.MAX_BYTES) + "\""));
        assertTrue(ServerDiscovery.read(huge).isEmpty());
        Path ok = ownerOnly(tmp.resolve("server.json"), file("http://127.0.0.1:1", 1, 1, ""));
        assertTrue(ServerDiscovery.read(ok).isPresent());
    }

    /**
     * sshd's StrictModes for the file's folder and the path to it: another user who could change either could swap in
     * a file of theirs between the reader's checks and its read, then put the real one back. So the folder is this
     * user's and neither its group nor others may write it, and each directory on the way to it is written by no one
     * else; a link on the way that is this user's is followed.
     */
    @Test void aFolderSomeoneElseCouldChangeIsNoServer() throws IOException {
        assumeTrue(posix(tmp) && StrictModes.processUid() >= 0);
        Path parent = Files.createDirectories(tmp.resolve("data"));
        Path host = Files.createDirectories(parent.resolve("host"));
        Path good = ownerOnly(host.resolve("server.json"), file("http://127.0.0.1:1", 1, 1, ""));
        for (String mode : new String[]{"rwx------", "rwxr-x---", "rwxr-xr-x"}) {
            Files.setPosixFilePermissions(host, PosixFilePermissions.fromString(mode));
            assertTrue(ServerDiscovery.read(good).isPresent(), mode);
        }
        for (String mode : new String[]{"rwxrwx---", "rwx---rwx", "rwxrwxrwx"}) {
            Files.setPosixFilePermissions(host, PosixFilePermissions.fromString(mode));
            assertTrue(ServerDiscovery.read(good).isEmpty(), "the folder " + mode);
        }
        Files.setPosixFilePermissions(host, PosixFilePermissions.fromString("rwxrwxrwx"));
        Files.setAttribute(host, "unix:mode", 01777);
        assertTrue(ServerDiscovery.read(good).isEmpty(), "the folder sticky, as /tmp");
        Files.setPosixFilePermissions(host, PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxrwxrwx"));
        Files.setAttribute(parent, "unix:mode", 01777);
        assertTrue(ServerDiscovery.read(good).isPresent(), "a sticky folder on the way, as /tmp, is passed through");
        for (String mode : new String[]{"rwxrwxr-x", "rwxr-xrwx"}) {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString(mode));
            assertTrue(ServerDiscovery.read(good).isEmpty(), "a folder on the way " + mode);
        }
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertTrue(ServerDiscovery.read(good).isPresent());
        UserPrincipal me = Files.getOwner(good);
        assertTrue(ServerDiscovery.read(good, me, StrictModes.processUid() + 1, ServerDiscovery.READ_TIMEOUT).isEmpty(),
                "a folder of another user's");
        assertTrue(ServerDiscovery.read(good, me, -1, ServerDiscovery.READ_TIMEOUT).isEmpty(), "this user unknown");
        assertTrue(ServerDiscovery.read(host.resolve("..").resolve("host").resolve("server.json")).isPresent(), "..");
        Path link = tmp.resolve("linked");
        try { Files.createSymbolicLink(link, parent); }
        catch (UnsupportedOperationException | IOException e) { return; }
        assertTrue(ServerDiscovery.read(link.resolve("host").resolve("server.json")).isPresent(), "through this user's link");
    }

    /** hosts/ is checked as any folder on the way to the file: one its group or others may write is no server (#1047). */
    @Test void aHostsFolderOthersMayWriteIsNoServer() throws Exception {
        assumeTrue(posix(tmp) && StrictModes.processUid() >= 0);
        Path host = Files.createDirectories(ServerDiscovery.hostDir(tmp, "box")), hosts = host.getParent();
        Path good = ownerOnly(ServerDiscovery.file(tmp, "box"), file("http://127.0.0.1:1", 1, 1, ""));
        Files.setPosixFilePermissions(host, PosixFilePermissions.fromString("rwx------"));
        for (String mode : new String[]{"rwxrwx---", "rwxr-xrwx"}) {
            Files.setPosixFilePermissions(hosts, PosixFilePermissions.fromString(mode));
            assertTrue(ServerDiscovery.read(good).isEmpty(), "hosts/ " + mode);
        }
        Files.setPosixFilePermissions(hosts, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertTrue(ServerDiscovery.read(good).isPresent());
    }

    /**
     * A read stuck for good (here a FIFO's open, which waits for a writer, as a folder on a hung mount would) is given up
     * after the limit, or at once for an interrupted thread, whose interrupt stays set. It holds the one reader thread:
     * reads that poll meanwhile give up at their own limit and leave no thread or queued task behind; once it comes
     * free, reads work again.
     */
    @Test void aReadThatHangsIsGivenUpAndHoldsOneThread() throws Exception {
        assumeTrue(posix(tmp));
        Path fifo = tmp.resolve("fifo");
        Process mk;
        try { mk = new ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start(); }
        catch (IOException e) { assumeTrue(false, "no mkfifo: " + e); return; }
        assumeTrue(mk.waitFor() == 0, "mkfifo failed");
        Path good = ownerOnly(tmp.resolve("server.json"), file("http://127.0.0.1:1", 1, 1, ""));
        UserPrincipal me = Files.getOwner(good);
        try {
            long start = System.nanoTime();
            assertThrows(IOException.class, () -> ServerDiscovery.within(Duration.ofMillis(200), () -> {
                try (var in = Files.newInputStream(fifo)) { return in.read(); }
            }));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0);
            for (int i = 0; i < 5; i++)
                assertTrue(ServerDiscovery.read(good, me, StrictModes.processUid(), Duration.ofMillis(100)).isEmpty(),
                        "waits behind the stuck read, and gives up");
            assertTrue(ServerDiscovery.READER.getQueue().isEmpty(), "no queued task left behind");
            assertEquals(1, Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals("fornax-discovery-read")).count(), "one reader thread");
            Thread.currentThread().interrupt();
            try {
                assertThrows(java.io.InterruptedIOException.class,
                        () -> ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT, () -> 1));
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt kept");
                assertTrue(ServerDiscovery.READER.getQueue().isEmpty(), "nor an interrupted caller's");
            } finally {
                Thread.interrupted();
            }
        } finally {
            try (var out = Files.newOutputStream(fifo)) { out.write(0); }   // frees the reader thread
        }
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (ServerDiscovery.read(good, me, StrictModes.processUid(), ServerDiscovery.READ_TIMEOUT).isEmpty()
                && System.nanoTime() < until)
            Thread.sleep(20);
        assertTrue(ServerDiscovery.read(good).isPresent(), "reads work again once the thread is free");
        assertTrue(ServerDiscovery.read(fifo).isEmpty(), "a FIFO is not a regular file");
    }

    /**
     * A task on the reader thread fails as it would on the caller's: an {@code IOException} as itself (a missing file,
     * a link not followed), anything else wrapped in one.
     */
    @Test void aReadOnItsThreadFailsAsAPlainReadWould() throws Exception {
        Path good = ownerOnly(tmp.resolve("server.json"), file("http://127.0.0.1:1", 1, 1, ""));
        assertTrue(ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT, () -> Files.readAllBytes(good)).length > 0);
        assertThrows(java.nio.file.NoSuchFileException.class,
                () -> ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT, () -> Files.readAllBytes(tmp.resolve("none.json"))));
        var e = assertThrows(IOException.class,
                () -> ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT, () -> { throw new IllegalStateException("x"); }));
        assertInstanceOf(IllegalStateException.class, e.getCause());
        Path link = tmp.resolve("link.json");
        boolean linked;
        try { Files.createSymbolicLink(link, good); linked = true; }
        catch (UnsupportedOperationException | IOException x) { linked = false; }
        if (linked) assertThrows(IOException.class, () -> ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT,
                () -> Files.newInputStream(link, java.nio.file.LinkOption.NOFOLLOW_LINKS).readAllBytes()));
    }

    /** An {@code Error} on the reader thread (out of memory) is thrown as itself, never taken for an unreadable file. */
    @Test void anErrorOnTheReaderThreadIsThrownAsItself() {
        var oom = new OutOfMemoryError("test");
        assertSame(oom, assertThrows(OutOfMemoryError.class,
                () -> ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT, () -> { throw oom; })));
    }

    /**
     * The reader thread outlives whoever first read, so it keeps neither that caller's context class loader nor its
     * inheritable thread-locals: either would hold an app's class loader in a container after the app is gone.
     */
    @Test void theReaderThreadTakesNothingFromTheCaller() throws Exception {
        var local = new InheritableThreadLocal<String>();
        local.set("caller's");
        var loader = new java.net.URLClassLoader(new java.net.URL[0]);
        ClassLoader was = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            var seen = new Object[2];
            Thread t = ServerDiscovery.readerThread(() -> {
                seen[0] = Thread.currentThread().getContextClassLoader();
                seen[1] = local.get();
            });
            assertTrue(t.isDaemon());
            t.start();
            t.join();
            assertNull(seen[0], "no context class loader");
            assertNull(seen[1], "no inheritable thread-locals");
            assertNull(ServerDiscovery.within(ServerDiscovery.READ_TIMEOUT,
                    () -> Thread.currentThread().getContextClassLoader()), "the reader in use, too");
        } finally {
            Thread.currentThread().setContextClassLoader(was);
            loader.close();
            local.remove();
        }
    }

    /**
     * The host name read from a file (Linux's {@code /proc/sys/kernel/hostname}) keeps the contract's vectors: only ASCII
     * whitespace is taken off its ends, so another space there (U+3000, U+001C, U+00A0, U+0085) becomes {@code -} as
     * the contract says, rather than vanishing (as U+3000 and U+001C do in Java's {@code strip()}) before
     * {@link ServerDiscovery#normalizeHost} sees it.
     */
    @Test void aHostNameReadFromAFileKeepsTheContractsVectors() throws IOException {
        for (var v : Map.of("box\u3000\n", "box-", "\u3000ws\n", "-ws", "\u00A0ws\u00A0\n", "-ws-", "\u0085ws\n", "-ws",
                "\u001Cws\n", "-ws", " Host-A.local \n", "host-a", "\t\u000B\u000Chost\r\n", "host").entrySet()) {
            Path f = tmp.resolve("hostname");
            Files.writeString(f, v.getKey(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(v.getValue(), ServerDiscovery.normalizeHost(ServerDiscovery.firstLine(f)), v.getKey());
        }
    }

    /** {@code content} written to {@code file} as a server writes it: this user's, and on POSIX 0600. */
    static Path ownerOnly(Path file, String content) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, content);
        if (posix(file)) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    static boolean posix(Path file) throws IOException {
        return Files.getFileStore(file).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class);
    }

    /**
     * A file anyone but this user could have put there is no server: one in a shared data directory might name another
     * user's server on loopback, which would be sent this user's requests. So a link to a good file is refused, as is
     * a file its group or others may read or write, and one of another owner.
     */
    @Test void aFileThatIsntThisUsersAloneIsNoServer() throws IOException {
        Path good = ownerOnly(tmp.resolve("good.json"), file("http://127.0.0.1:1", 1, 1, ""));
        assertTrue(ServerDiscovery.read(good).isPresent());
        Path link = tmp.resolve("server.json");
        try { Files.createSymbolicLink(link, good); }
        catch (UnsupportedOperationException | IOException e) { link = null; }
        if (link != null) assertTrue(ServerDiscovery.read(link).isEmpty(), "a link");
        if (posix(good)) {
            for (String mode : new String[]{"rw-r-----", "rw--w----", "rw----r--", "rw-----w-"}) {
                Files.setPosixFilePermissions(good, PosixFilePermissions.fromString(mode));
                assertTrue(ServerDiscovery.read(good).isEmpty(), mode);
            }
            Files.setPosixFilePermissions(good, PosixFilePermissions.fromString("r--------"));
            assertTrue(ServerDiscovery.read(good).isPresent(), "read-only for its owner is fine");
        }
        UserPrincipal someoneElse;
        try { someoneElse = good.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("root"); }
        catch (IOException | UnsupportedOperationException e) { someoneElse = null; }
        if (someoneElse != null && !someoneElse.equals(Files.getOwner(good))) {
            assertTrue(ServerDiscovery.read(good, someoneElse, StrictModes.processUid(), ServerDiscovery.READ_TIMEOUT).isEmpty(), "another user's");
            assertTrue(ServerDiscovery.read(good, Files.getOwner(good), StrictModes.processUid(), ServerDiscovery.READ_TIMEOUT).isPresent());
        }
    }

    /** How the stand-in /health answers. */
    enum Stub {
        /** As a server holding {@link #TOKEN} does: 200, and the challenge answered. */
        ATTESTS,
        /** As some other program on the port might: 200, and no answer to the challenge. */
        IMPOSTOR,
        /** Not until the test ends. */
        STALLS,
        /** Its headers, answered as {@link #ATTESTS}, then a body that doesn't end until the test does. */
        ENDLESS_BODY,
        /** Two answers, each right: a server sends one. */
        ANSWERS_TWICE,
        /** As a server with API keys does when no key was sent: 401, and the challenge answered. */
        REFUSES_AND_ATTESTS
    }

    /**
     * A stand-in /health: answers a well-formed challenge whose mac {@link #TOKEN}'s key made as fornax-server does,
     * computed here independently of {@link ServerDiscovery}, or doesn't, or stalls. It records every Authorization
     * header it is sent.
     */
    int serve(Stub how) throws IOException {
        health = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        health.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        health.createContext("/health", ex -> {
            hits.incrementAndGet();
            var auth = ex.getRequestHeaders().get("Authorization");
            if (auth != null) authorizations.addAll(auth);
            if (how == Stub.STALLS) { try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
            String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
            if (how != Stub.IMPOSTOR && challenge != null && challenge.matches("[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{43}")) {
                String nonce = challenge.substring(0, 22);
                if (mac(TOKEN, "fornax-challenge.v1.", nonce).equals(challenge.substring(23))) {
                    ex.getResponseHeaders().set("X-Desk-Attestation", mac(TOKEN, "fornax-attest.v1.", nonce));
                    if (how == Stub.ANSWERS_TWICE) ex.getResponseHeaders().add("X-Desk-Attestation", mac(TOKEN, "fornax-attest.v1.", nonce));
                }
            }
            if (how == Stub.ENDLESS_BODY) {
                ex.sendResponseHeaders(200, 0);
                try (var body = ex.getResponseBody()) {
                    while (release.getCount() > 0) { body.write(new byte[1024]); body.flush(); Thread.sleep(10); }
                } catch (IOException | InterruptedException e) { /* the client went */ }
                return;
            }
            ex.sendResponseHeaders(how == Stub.REFUSES_AND_ATTESTS ? 401 : 200, -1);
            ex.close();
        });
        health.start();
        return health.getAddress().getPort();
    }

    /** base64url(HMAC-SHA256(SHA-256(token), label + nonce)), unpadded: the attestation's MAC, as the server makes it. */
    static String mac(String token, String label, String nonce) {
        try {
            byte[] key = java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var hmac = javax.crypto.Mac.getInstance("HmacSHA256");
            hmac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                    hmac.doFinal((label + nonce).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }

    /** A live server that proves it holds the token is found, with a file that has no pidStarted too. */
    @Test void aLiveServerThatAttestsIsFoundWithoutPidStarted() throws IOException {
        int port = serve(Stub.ATTESTS);
        ownerOnly(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, ProcessHandle.current().pid(), ""));
        assertEquals(port, ServerDiscovery.find(tmp).orElseThrow().port());
        assertEquals(java.util.List.of(), authorizations, "the token is never sent to prove a server");
    }

    /** Stale: its process gone (and then nothing is asked), or a server that can't prove it holds this file's token. */
    @Test void aStaleFileIsPassedOverAndKept() throws IOException {
        int port = serve(Stub.ATTESTS);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        assertFalse(ServerDiscovery.answers(s, pid -> false, Duration.ofSeconds(2)), "its process is gone");
        assertEquals(0, hits.get(), "asked though its process is gone");
        assertTrue(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
        var other = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")
                .replace(TOKEN, "another-start-" + TOKEN)).orElseThrow();
        assertFalse(ServerDiscovery.answers(other, pid -> true, Duration.ofSeconds(2)), "another start's server");
        Path f = ownerOnly(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, Long.MAX_VALUE, ""));
        assertTrue(ServerDiscovery.find(tmp).isEmpty(), "no process has that pid");
        assertTrue(Files.exists(f), "left for the next server to replace");
    }

    @Test void aServerThatDoesntAnswerInTimeIsStale() throws IOException {
        int port = serve(Stub.STALLS);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        long t0 = System.nanoTime();
        assertFalse(ServerDiscovery.answers(s, pid -> true, Duration.ofMillis(300)));
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L, "within its bound");
    }

    /**
     * A file whose pidStarted is an hour off its live process's start (a wall-clock step since, which moves the start
     * time Linux reports, or a reader in another pid namespace) still names the server, which proves itself.
     */
    @Test void aPidStartedOffByAnHourIsStillFoundByAttestation() throws IOException {
        int port = serve(Stub.ATTESTS);
        var me = ProcessHandle.current();
        Instant began = me.info().startInstant().orElse(Instant.parse("2026-12-18T05:12:07.412Z"));
        ownerOnly(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, me.pid(),
                ", \"pidStarted\": \"" + began.minusSeconds(3600) + "\""));
        assertEquals(port, ServerDiscovery.find(tmp).orElseThrow().port());
        assertEquals(java.util.List.of(), authorizations);
    }

    /**
     * Another program on the port (the server crashed, and its pid and port went to others) that answers 200 but can't
     * prove it holds the token is stale, and is never sent the token.
     */
    @Test void anImpostorThatCantAttestIsStaleAndNeverSentTheToken() throws IOException {
        int port = serve(Stub.IMPOSTOR);
        ownerOnly(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, ProcessHandle.current().pid(), ""));
        assertTrue(ServerDiscovery.find(tmp).isEmpty());
        assertEquals(1, hits.get(), "asked once, to prove itself");
        assertEquals(java.util.List.of(), authorizations, "the token went to an impostor");
    }

    /** A file whose token can't go in a header is no server: find() says so rather than throwing. */
    @Test void aTokenThatIsntOneIsNoServerToFind() throws IOException {
        int port = serve(Stub.ATTESTS);
        ownerOnly(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, ProcessHandle.current().pid(), "")
                .replace(TOKEN, TOKEN + "\\r\\nX-Other: 1"));
        assertTrue(ServerDiscovery.find(tmp).isEmpty());
    }

    /**
     * The token goes to the loopback address and nowhere else, even where the JVM's default proxy selector would
     * proxy loopback (an http.nonProxyHosts set without it): a proxy is never asked.
     */
    @Test void theStaleCheckNeverGoesThroughAProxy() throws IOException {
        int port = serve(Stub.ATTESTS);
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var proxied = ProxySelector.getDefault();
        try (var proxy = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!proxy.isClosed()) {
                    try { proxy.accept().close(); asked.incrementAndGet(); } catch (IOException e) { return; }
                }
            });
            ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("127.0.0.1", proxy.getLocalPort())));
            var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
            assertTrue(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
            assertEquals(0, asked.get(), "the proxy was asked");
        } finally {
            ProxySelector.setDefault(proxied);
        }
    }

    /**
     * Another program on the port that sends its headers and then a body that never ends is stale within the bound, not
     * waited on for ever: only the headers matter, and the body is never read to its end.
     */
    @Test void aBodyThatNeverEndsIsntWaitedOn() throws Exception {
        int port = serve(Stub.ENDLESS_BODY);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        var result = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> ServerDiscovery.answers(s, pid -> true, Duration.ofMillis(500)));
        assertDoesNotThrow(() -> result.get(5, java.util.concurrent.TimeUnit.SECONDS), "still waiting on the body");
    }

    /** Exactly one answer, as a server sends: two (each might name another nonce) are no proof. */
    @Test void twoAnswersAreNoProof() throws IOException {
        int port = serve(Stub.ANSWERS_TWICE);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        assertFalse(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
    }

    /** The reply's status doesn't matter: a server with API keys refuses the token-less challenge, 401, and answers it. */
    @Test void aRefusalThatAnswersIsTheServer() throws IOException {
        int port = serve(Stub.REFUSES_AND_ATTESTS);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        assertTrue(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
        assertEquals(java.util.List.of(), authorizations);
    }

    /** Nothing listening on the port: stale, at once. */
    @Test void nothingListeningIsStale() throws IOException {
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        assertFalse(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
    }
}
