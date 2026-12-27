package org.fornax4j.server;

import org.fornax4j.api.ServerDiscovery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The server's side of the discovery file (#939): the lock that keeps a second server for a data directory from
 * starting, server.json as the contract has it, written owner-only and at once, the token taken as a key and never
 * logged, and the file deleted on close only while it still names this process.
 */
class DiscoveryTest {
    static final String CHAT = GuardTest.CHAT;
    @TempDir Path data;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();
    final List<FornaxServer> servers = new ArrayList<>();

    FornaxServer.Builder builder() {
        return FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add).dataDir(data).discovery(true);
    }

    FornaxServer start(FornaxServer.Builder b) throws Exception {
        var s = b.build().start();
        servers.add(s);
        return s;
    }

    @AfterEach void stop() { servers.forEach(FornaxServer::close); }

    /** This machine's folder in the data directory, where the lock and the file are; made, for a test's own files. */
    Path dir() {
        try { return Files.createDirectories(ServerDiscovery.hostDir(data)); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    Path file() { return dir().resolve("server.json"); }

    @Test void serverJsonNamesTheServerAsTheContractSays() throws Exception {
        Instant before = Instant.now().minusSeconds(1);
        var server = start(builder());
        @SuppressWarnings("unchecked")
        var doc = (Map<String, Object>) org.fornax4j.Json.parse(Files.readString(file()));
        var began = ProcessHandle.current().info().startInstant();
        assertEquals(began.isPresent() ? List.of("format", "url", "port", "pid", "version", "token", "started", "pidStarted")
                : List.of("format", "url", "port", "pid", "version", "token", "started"), List.copyOf(doc.keySet()),
                "pidStarted after started, when the system says when this process started");
        began.ifPresent(at -> assertEquals(Discovery.millis(at), doc.get("pidStarted")));
        assertEquals(1L, doc.get("format"));
        assertEquals("http://127.0.0.1:" + server.port(), doc.get("url"));
        assertEquals(server.url(), doc.get("url") + "/v1");
        assertEquals((long) server.port(), doc.get("port"));
        assertEquals(ProcessHandle.current().pid(), doc.get("pid"));
        String version = FornaxServer.class.getPackage().getImplementationVersion();
        assertEquals(version == null ? "dev" : version, doc.get("version"), "the jar's version; dev outside one");
        String token = (String) doc.get("token");
        assertEquals(32, Base64.getUrlDecoder().decode(token).length);
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"), "base64url without padding: " + token);
        String started = (String) doc.get("started");
        assertTrue(started.matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"), started);
        assertFalse(Instant.parse(started).isBefore(before.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)), started);
        assertFalse(Files.exists(dir().resolve("server.json.tmp")), "renamed over it");
        assertTrue(Files.exists(dir().resolve("server.lock")));
        if (ApiKeys.posix())
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        // as a client reads it, and checks it: alive and answering its token
        var found = ServerDiscovery.find(data).orElseThrow();
        assertEquals(URI.create("http://127.0.0.1:" + server.port()), found.url());
        assertEquals(token, found.token().reveal());
    }

    /** A fresh token each start: one that leaked from a server before is worth nothing to the next. */
    @Test void eachStartHasItsOwnToken() throws Exception {
        var first = start(builder());
        String one = ServerDiscovery.read(file()).orElseThrow().token().reveal();
        first.close();
        start(builder());
        assertNotEquals(one, ServerDiscovery.read(file()).orElseThrow().token().reveal());
    }

    @Test void aSecondServerForTheDataDirIsRefusedNamingTheFirst() throws Exception {
        var first = start(builder());
        var e = assertThrows(AlreadyRunningException.class, () -> builder().build());
        String url = "http://127.0.0.1:" + first.port();
        assertEquals("a Fornax4j server is already running at " + url + " (pid " + ProcessHandle.current().pid() + ")",
                e.getMessage());
        assertEquals(URI.create(url), e.url().orElseThrow());
        assertEquals(ProcessHandle.current().pid(), e.pid().orElseThrow());
        // without discovery, a second server runs privately, and leaves the first one's file alone
        var other = start(FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add).dataDir(data));
        assertNotEquals(first.port(), other.port());
        assertEquals(first.port(), ServerDiscovery.read(file()).orElseThrow().port());
    }

    /** The lock held but no file in time: the holder is starting, and the message says so; a stale file doesn't count. */
    @Test void aLockHeldWithoutAFileIsAServerStarting() throws Exception {
        ownerOnly(file(), "{\"format\":1,\"url\":\"http://127.0.0.1:9\",\"port\":9,\"pid\":" + deadPid()
                + ",\"version\":\"0.1.0\",\"token\":\"t\",\"started\":\"2026-01-01T00:00:00Z\"}");
        try (var ch = FileChannel.open(dir().resolve("server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = ch.lock()) {
            long t0 = System.nanoTime();
            var e = assertThrows(AlreadyRunningException.class, () -> builder().discoveryWait(Duration.ofMillis(300)).build());
            assertStarting(e);
            assertTrue(e.url().isEmpty() && e.pid().isEmpty());
            assertTrue(System.nanoTime() - t0 >= 300_000_000L, "waited for the file");
        }
    }

    /**
     * The lock held, and a file a crash left that names a live process (a pid used again, here this one) at a port
     * that doesn't answer: not the holder's file, so it waits for that one, and then says it is starting.
     */
    @Test void aStaleFileNamingALiveProcessIsntTheHoldersFile() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        ownerOnly(file(), "{\"format\":1,\"url\":\"http://127.0.0.1:" + port + "\",\"port\":" + port + ",\"pid\":"
                + ProcessHandle.current().pid() + ",\"version\":\"0.1.0\",\"token\":\"t\",\"started\":\"2026-01-01T00:00:00Z\"}");
        try (var ch = FileChannel.open(dir().resolve("server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = ch.lock()) {
            var e = assertThrows(AlreadyRunningException.class, () -> builder().discoveryWait(Duration.ofMillis(300)).build());
            assertStarting(e);
        }
    }

    /** A start that fails (a plugin's, here) closes the server: no file is left, and the lock is free. */
    @Test void aStartThatFailsLeavesNoFileAndLetsTheLockGo() throws Exception {
        var failing = new org.fornax4j.api.plugin.ServerPlugin() {
            @Override public String name() { return "bad"; }
            @Override public void start(org.fornax4j.api.plugin.PluginContext context) { throw new IllegalStateException("no"); }
            @Override public void stop() {}
        };
        var server = builder().plugin(failing, null, Map.of()).build();
        assertThrows(IllegalStateException.class, server::start);
        assertFalse(Files.exists(file()));
        start(builder());
        assertTrue(Files.exists(file()));
    }

    /**
     * A close on another thread while the file is being written (as a shutdown hook's might be) still deletes it:
     * a file left would name a server gone, written after its lock was let go, over the next server's own.
     */
    @Test void aCloseWhileTheFileIsWrittenStillDeletesIt() throws Exception {
        var server = new FornaxServer[1];
        var closer = new Thread[1];
        server[0] = builder().clock(() -> {   // read as the file is written: the close comes then
            closer[0] = Thread.ofVirtual().start(() -> server[0].close());
            try { closer[0].join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return Instant.now();
        }).build();
        server[0].start();
        closer[0].join();
        assertFalse(Files.exists(file()), "written after the close");
        start(builder());
        assertTrue(Files.exists(file()));
    }

    /**
     * A file that can't be written (here a server.json.tmp that is a folder with something in it) is logged without the
     * token, and the server serves on, holding the lock: a second one is told it is starting.
     */
    @Test void aFileThatCantBeWrittenIsLoggedAndTheServerServesOn() throws Exception {
        Files.writeString(Files.createDirectories(dir().resolve("server.json.tmp")).resolve("x"), "x");
        var server = start(builder());
        assertFalse(Files.exists(file()));
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("warning: couldn't write " + file() + " (")
                && l.endsWith("): clients can't find this server by it")), logged.toString());
        assertEquals(200, chat(server, null).statusCode());
        var e = assertThrows(AlreadyRunningException.class, () -> builder().discoveryWait(Duration.ofMillis(200)).build());
        assertStarting(e);
    }

    /**
     * With requireDiscovery, the same file that can't be written stops the start instead: the server is closed, saying
     * why, its lock let go, and nothing answers at its port.
     */
    @Test void aFileThatCantBeWrittenStopsAServerThatMustBeFound() throws Exception {
        Files.writeString(Files.createDirectories(dir().resolve("server.json.tmp")).resolve("x"), "x");
        var server = builder().requireDiscovery(true).build();
        int port = server.port();
        var e = assertThrows(IllegalStateException.class, server::start);
        assertTrue(e.getMessage().startsWith("couldn't write " + file() + " ("), e.getMessage());
        assertTrue(e.getMessage().endsWith("(requireDiscovery): stopped rather than serve where no client looks"),
                e.getMessage());
        assertFalse(logged.stream().anyMatch(l -> l.startsWith("warning: couldn't write")), logged.toString());
        assertFalse(Files.exists(file()));
        assertThrows(java.io.IOException.class, () -> new java.net.Socket("127.0.0.1", port).close());
        Files.delete(dir().resolve("server.json.tmp").resolve("x"));
        Files.delete(dir().resolve("server.json.tmp"));
        start(builder().requireDiscovery(true));   // the lock is free, and a file that can be written is
        assertTrue(Files.exists(file()));
    }

    /**
     * With requireDiscovery, a host it would write no file for is refused at build, before the lock or the port is
     * taken; without it, the same host serves, saying in the log that it writes no file (as below).
     */
    @Test void aServerThatMustBeFoundRefusesAHostItWritesNoFileFor() throws Exception {
        var e = assertThrows(IllegalArgumentException.class,
                () -> builder().host("127.0.0.2").apiKey("sk-own-key-123").requireDiscovery(true).build());
        assertEquals("a server that clients must find by its server.json can't listen on 127.0.0.2, where it writes "
                + "none: clients look for it at 127.0.0.1 or ::1, so listen there or on every interface (0.0.0.0)",
                e.getMessage());
        assertFalse(Files.exists(dir().resolve("server.lock")), "refused before the lock is taken");
        var off = assertThrows(IllegalArgumentException.class,
                () -> builder().discovery(false).requireDiscovery(true).build());
        assertTrue(off.getMessage().startsWith("requireDiscovery needs discovery on"), off.getMessage());
        // and every host it writes a file for starts as before
        start(builder().host("0.0.0.0").apiKey("sk-own-key-123").requireDiscovery(true)).close();
        start(builder().requireDiscovery(true));
        assertTrue(ServerDiscovery.find(data).isPresent());
    }

    /** Links planted at server.json.tmp or server.json are replaced, never written through. */
    @Test void linksInTheDataDirAreNeverWrittenThrough(@TempDir Path elsewhere) throws Exception {
        Path victim = Files.writeString(elsewhere.resolve("victim"), "mine");
        try {
            Files.createSymbolicLink(dir().resolve("server.json.tmp"), victim);
            Files.createSymbolicLink(file(), victim);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            assumeTrue(false, "no symbolic links here: " + e);
        }
        DataFiles.writeOwnerOnly(file(), Json.obj("format", 1));
        assertEquals("mine", Files.readString(victim));
        assertFalse(Files.isSymbolicLink(file()));
        assertEquals("{\"format\":1}\n", Files.readString(file()));
        assertFalse(Files.exists(dir().resolve("server.json.tmp"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * A second server of this JVM, refused, leaves the first one's lock held against other processes: closing any
     * channel to a file can let go of every lock the process holds on it, so the second never opens one.
     */
    @Test void aSecondServerOfThisJvmLeavesTheFirstsLockHeld(@TempDir Path scratch) throws Exception {
        start(builder());
        assertThrows(AlreadyRunningException.class, () -> builder().build());
        assertThrows(AlreadyRunningException.class, () -> builder().discoveryWait(Duration.ofMillis(200)).build());
        assertTrue(VideoJobsTest.lockedElsewhere(dir().resolve("server.lock"), scratch), "another process could take it");
    }

    /** pidStarted always has its milliseconds, .000 too, as the contract says: a strict reader elsewhere expects them. */
    @Test void pidStartedAlwaysHasItsMilliseconds() {
        assertEquals("2026-12-18T05:12:07.000Z", Discovery.millis(Instant.parse("2026-12-18T05:12:07Z")));
        assertEquals("2026-12-18T05:12:07.340Z", Discovery.millis(Instant.parse("2026-12-18T05:12:07.340999Z")));
    }

    /** A server that lets the lock go while the second one waits: the second takes it and starts. */
    @Test void aLockLetGoWhileWaitingIsTaken() throws Exception {
        var ch = FileChannel.open(dir().resolve("server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = ch.lock();
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(300); lock.release(); ch.close(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        var server = start(builder().discoveryWait(Duration.ofSeconds(10)));
        assertEquals(server.port(), ServerDiscovery.read(file()).orElseThrow().port());
    }

    @Test void closeDeletesTheFileAndLetsTheLockGo() throws Exception {
        var server = start(builder());
        assertTrue(Files.exists(file()));
        server.close();
        assertFalse(Files.exists(file()));
        assertTrue(Files.exists(dir().resolve("server.lock")), "kept, to be locked again");
        start(builder());   // the lock is free
        assertTrue(Files.exists(file()));
    }

    /** A file another server wrote (one that took the directory over) isn't this one's to delete. */
    @Test void closeLeavesAFileThatNamesAnotherProcess() throws Exception {
        var server = start(builder());
        String other = Files.readString(file()).replace("\"pid\":" + ProcessHandle.current().pid(), "\"pid\":" + deadPid());
        Files.writeString(file(), other);
        server.close();
        assertEquals(other, Files.readString(file()));
    }

    /** A build refused after the lock is taken (a keys file that isn't there) lets it go. */
    @Test void aRefusedBuildLetsTheLockGo() throws Exception {
        var b = builder().keysFile(data.resolve("no-such-keys"));
        assertThrows(IllegalArgumentException.class, b::build);
        assertFalse(Files.exists(file()));
        start(builder());
    }

    /** The file has to go somewhere: discovery without a data directory is refused at build. */
    @Test void discoveryNeedsADataDir() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add).discovery(true).build());
        assertTrue(e.getMessage().startsWith("discovery needs a data directory"), e.getMessage());
    }

    /**
     * With keys, the token is one more: it opens the routes, beside the API key, under a name no keys file's key can
     * have; with a wrong token, 401. It is never logged, whatever happens to the request.
     */
    @Test void theTokenIsTakenAsABearerKeyAndNeverLogged() throws Exception {
        var server = start(builder().apiKey("sk-own-key-123"));
        String token = ServerDiscovery.read(file()).orElseThrow().token().reveal();
        assertEquals(200, chat(server, "Bearer " + token).statusCode());
        assertEquals(200, chat(server, "Bearer sk-own-key-123").statusCode());
        assertEquals(401, chat(server, "Bearer " + token + "x").statusCode());
        assertEquals(401, chat(server, null).statusCode());
        assertEquals(200, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health"))
                .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        long deadline = System.nanoTime() + 5_000_000_000L;   // a request's line is logged after its response
        while (logged.stream().noneMatch(l -> l.contains("key=(discovery)")) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("POST /v1/chat/completions 200 ") && l.endsWith(" key=(discovery)")),
                logged.toString());
        server.close();
        for (String l : logged) assertFalse(l.contains(token) || l.contains(token.substring(0, 12)), l);
    }

    /**
     * {@code GET /v1/info} (#1187) is behind the keys as every route is: a 401 without one, a 200 with the server's key
     * or the discovery file's token. It says the version {@code server.json} says, and nothing secret: neither the key
     * nor the token, nor the data directory or the home folder, which would name the user.
     */
    @Test void infoNeedsAKeyAndSaysNothingSecret() throws Exception {
        var server = start(builder().apiKey("sk-own-key-123"));
        var doc = ServerDiscovery.read(file()).orElseThrow();
        String token = doc.token().reveal();
        java.util.function.Function<String, HttpResponse<String>> info = auth -> {
            var b = HttpRequest.newBuilder(URI.create(server.url() + "/info"));
            if (auth != null) b.header("Authorization", auth);
            try { return http.send(b.build(), HttpResponse.BodyHandlers.ofString()); }
            catch (Exception e) { throw new AssertionError(e); }
        };
        var refused = info.apply(null);
        assertEquals(401, refused.statusCode(), refused.body());
        assertTrue(refused.body().contains("\"invalid_api_key\""), refused.body());
        assertEquals(401, info.apply("Bearer " + token + "x").statusCode());
        assertEquals(200, info.apply("Bearer sk-own-key-123").statusCode());
        var r = info.apply("Bearer " + token);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(doc.version(), org.fornax4j.Json.get(org.fornax4j.Json.parse(r.body()), "version"));
        for (String secret : List.of(token, token.substring(0, 12), "sk-own-key-123", data.toString(),
                data.toRealPath().toString(), System.getProperty("user.home")))
            assertFalse(r.body().contains(secret), secret + " in " + r.body());
        // a web page holding the token is still refused, before the route: the Origin check is every route's
        var page = http.send(HttpRequest.newBuilder(URI.create(server.url() + "/info"))
                .header("Authorization", "Bearer " + token).header("Origin", "https://page.example").build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, page.statusCode(), page.body());
        assertFalse(page.body().contains("\"installed\""), "the refusal, not the answer: " + page.body());
        assertTrue(page.headers().firstValue("Access-Control-Allow-Origin").isEmpty(), page.headers().toString());
    }

    /**
     * With a keys file, the token stays a key across the file's reloads: a key added is taken beside it, one revoked
     * isn't, and the token is still let in.
     */
    @Test void theTokenOutlastsAKeysFilesReload() throws Exception {
        Path f = data.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop");
        var now = new java.util.concurrent.atomic.AtomicLong(1_000_000_000_000L);
        var server = start(builder().keysFile(f).nanos(now::get));
        String token = ServerDiscovery.read(file()).orElseThrow().token().reveal();
        assertEquals(200, chat(server, "Bearer " + token).statusCode());
        assertEquals(200, chat(server, "Bearer " + laptop).statusCode());
        String phone = ApiKeys.add(f, "phone");
        ApiKeys.revoke(f, "laptop");
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        assertEquals(200, chat(server, "Bearer " + phone).statusCode());
        assertEquals(401, chat(server, "Bearer " + laptop).statusCode());
        assertEquals(200, chat(server, "Bearer " + token).statusCode());
    }

    /**
     * While its keys file can't be read, a keyed server that wrote a discovery file refuses every request (503), and
     * still proves it holds the file's token on the refusal: a client of the shared server, which checks the token on
     * each follow-up of its work here (#1214), sees its own server refusing for a moment, not another server, and
     * keeps the work. The proof lets no one in: the token is refused with the rest.
     */
    @Test void anUnreadableKeysFilesRefusalStillProvesTheToken() throws Exception {
        Path f = data.resolve("keys");
        ApiKeys.add(f, "laptop");
        var now = new java.util.concurrent.atomic.AtomicLong(1_000_000_000_000L);
        var server = start(builder().keysFile(f).nanos(now::get));
        String token = ServerDiscovery.read(file()).orElseThrow().token().reveal();
        Files.writeString(f, "laptop sha3:00 created=2026-12-06\n");   // a line it can't read
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        assertEquals(503, chat(server, "Bearer " + token).statusCode(), "refused, the token too");
        var found = ServerDiscovery.find(data);   // its /health challenged, refused 503, and answered
        assertTrue(found.isPresent(), "the 503 proves the token");
        assertEquals(token, found.get().token().reveal());
    }

    /**
     * A thread waiting on another's lock that is interrupted stops waiting (an IOException, its interrupt kept: as it
     * sleeps between looks, an InterruptedIOException naming the lock), and leaves the lock free to take.
     */
    @Test void anInterruptedWaitForTheLockStops() throws Exception {
        var thrown = new java.util.concurrent.CompletableFuture<Throwable>();
        try (var ch = FileChannel.open(dir().resolve("server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = ch.lock()) {
            var waiter = Thread.ofVirtual().start(() -> {
                try { builder().discoveryWait(Duration.ofSeconds(30)).build().close(); thrown.complete(null); }
                catch (Throwable t) { thrown.complete(Thread.currentThread().isInterrupted() ? t : new AssertionError("interrupt lost", t)); }
            });
            Thread.sleep(300);
            waiter.interrupt();
            Throwable t = thrown.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertInstanceOf(java.io.IOException.class, t);
            if (t instanceof java.io.InterruptedIOException)
                assertEquals("interrupted waiting for the server holding " + dir().resolve("server.lock"), t.getMessage());
        }
        start(builder());
        assertTrue(Files.exists(file()));
    }

    /** A file that can't be deleted as the server stops is logged, and the stop goes on: the lock is let go. */
    @Test void aFileThatCantBeDeletedIsLoggedAndTheLockLetGo() throws Exception {
        assumeTrue(ApiKeys.posix());
        var server = start(builder());
        Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("r-x------"));
        try {
            assumeTrue(!Files.isWritable(dir()), "this user writes to any folder (root)");
            server.close();
        } finally {
            Files.setPosixFilePermissions(dir(), PosixFilePermissions.fromString("rwx------"));
        }
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("warning: couldn't delete " + file() + " (")), logged.toString());
        start(builder());   // the lock is free
    }

    /** Without keys, the server takes every request, as before: the token adds none, which would lock out the rest. */
    @Test void withoutKeysTheServerStaysOpen() throws Exception {
        var server = start(builder());
        assertEquals(200, chat(server, null).statusCode());
        String token = ServerDiscovery.read(file()).orElseThrow().token().reveal();
        assertEquals(200, chat(server, "Bearer " + token).statusCode());
    }

    /**
     * Listening on every interface, it answers on 127.0.0.1 too, which the file names; on another address only, no
     * file and no lock, and the log says why.
     */
    @Test void onlyALoopbackUrlIsEverWritten() throws Exception {
        var any = start(builder().host("0.0.0.0").apiKey("sk-own-key-123"));
        assertEquals("http://127.0.0.1:" + any.port(), ServerDiscovery.read(file()).orElseThrow().url().toString());
        assertTrue(ServerDiscovery.find(data).isPresent(), "a file that exists names a server that answers, on 127.0.0.1 too");
        any.close();
        InetAddress lan = NetworkInterface.networkInterfaces().filter(i -> {
                    try { return i.isUp() && !i.isLoopback(); } catch (java.net.SocketException e) { return false; }
                }).flatMap(NetworkInterface::inetAddresses).filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress())
                .findFirst().orElse(null);
        assumeTrue(lan != null, "no address but loopback here");
        var other = start(builder().host(lan.getHostAddress()).apiKey("sk-own-key-123"));
        assertFalse(Files.exists(file()));
        assertTrue(logged.contains("not writing server.json: listening on " + lan.getHostAddress() + ", not 127.0.0.1 or "
                + "::1, the server doesn't answer where clients look; clients find it by its URL"), logged.toString());
        // and no lock: a server on loopback for the same directory starts
        start(builder());
        assertTrue(Files.exists(file()));
        other.close();
    }

    /**
     * Every spelling of a loopback or wildcard host writes a file the reader takes (127.0.0.1 or [::1], literally) and
     * whose server answers there: never one the reader would refuse.
     */
    @Test void everyLoopbackSpellingWritesAUrlTheReaderTakes() throws Exception {
        boolean v6;
        try (var probe = new java.net.ServerSocket(0, 1, InetAddress.getByName("::1"))) { v6 = true; }
        catch (java.io.IOException e) { v6 = false; }
        var hosts = new ArrayList<>(List.of("127.0.0.1", "localhost", "0.0.0.0"));
        if (v6) hosts.addAll(List.of("::1", "[::1]", "0:0:0:0:0:0:0:1", "::"));
        for (String host : hosts) {
            var server = start(builder().host(host).apiKey("sk-own-key-123"));
            var found = ServerDiscovery.read(file());
            assertTrue(found.isPresent(), host + ": " + Files.readString(file()));
            String h = found.get().url().getHost();
            assertTrue(h.equals("127.0.0.1") || h.equals("[::1]"), host + ": " + h);
            assertTrue(ServerDiscovery.find(data).isPresent(), host + ": answers where the file says");
            server.close();
            servers.remove(server);
        }
    }

    /**
     * Another 127.x.y.z is loopback but not a URL a reader takes (127.0.0.1 or [::1] only), so no file for it either.
     * Linux answers on all of 127/8; other systems need the address configured.
     */
    @Test void anotherLoopbackAddressWritesNoFile() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("linux"), "127/8 is Linux's");
        start(builder().host("127.0.0.2").apiKey("sk-own-key-123"));
        assertFalse(Files.exists(file()));
        assertTrue(logged.contains("not writing server.json: listening on 127.0.0.2, not 127.0.0.1 or ::1, the server "
                + "doesn't answer where clients look; clients find it by its URL"), logged.toString());
    }

    /**
     * The write: owner-only from the start, as server.json.tmp renamed over the file, so a reader sees the old file or
     * the new; a .tmp a crash left is replaced, and a file others could read becomes one they can't.
     */
    @Test void theFileIsWrittenOwnerOnlyAndAtOnce() throws Exception {
        Path f = file();
        Files.writeString(dir().resolve("server.json.tmp"), "half a fi");
        Files.writeString(f, "{\"old\": true}");
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        DataFiles.writeOwnerOnly(f, Json.obj("format", 1));
        assertEquals("{\"format\":1}\n", Files.readString(f));
        assertFalse(Files.exists(dir().resolve("server.json.tmp")));
        if (ApiKeys.posix()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
    }

    HttpResponse<String> chat(FornaxServer server, String authorization) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions")).POST(HttpRequest.BodyPublishers.ofString(CHAT));
        if (authorization != null) b.header("Authorization", authorization);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** {@code content} written as a server writes its file: this user's, and on POSIX 0600, so a client reads it. */
    static void ownerOnly(Path file, String content) throws Exception {
        Files.writeString(file, content);
        if (ApiKeys.posix()) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    /**
     * The server makes this machine's folder, levels and all, 0700, and never changes a folder that is there already,
     * which may be shared on purpose: the data directory or this machine's folder that others may write refuses the
     * start, leaving every mode as it was, with the chmod for each folder of this user's that others may write, and
     * --no-discovery.
     */
    @Test void missingFoldersAreMadeOwnerOnlyAndAnExistingOneIsNeverChanged(@TempDir Path scratch) throws Exception {
        assumeTrue(ApiKeys.posix() && ApiKeys.processUid() >= 0);
        Path data = scratch.resolve("data"), made = ServerDiscovery.hostDir(data, "host");
        assertEquals(data.resolve("hosts").resolve("host"), made);
        Discovery.ownFolder(made);
        for (Path p : List.of(made, made.getParent(), data)) assertEquals(0700, mode(p), p.toString());
        Files.setAttribute(made, "unix:mode", 02750);
        Discovery.ownFolder(made);
        assertEquals(02750, mode(made), "readable by its group, setgid or not, is safe, and not changed");
        Files.setAttribute(made, "unix:mode", 0770);
        Files.setAttribute(data, "unix:mode", 0777);
        var e = assertThrows(java.io.IOException.class, () -> Discovery.ownFolder(made));
        assertTrue(e.getMessage().startsWith("the discovery folder " + made + " has a directory on its path, "
                + data.toRealPath() + ", that group and others can write"), e.getMessage());
        assertTrue(e.getMessage().endsWith("; to fix every folder on the path: chmod go-w " + data.toRealPath()
                + " && chmod g-w " + made.toRealPath() + "; or start the server with --no-discovery"), e.getMessage());
        assertEquals(0777, mode(data), "never changed");
        assertEquals(0770, mode(made), "never changed");
        Files.setAttribute(data, "unix:mode", 0700);
        e = assertThrows(java.io.IOException.class, () -> Discovery.ownFolder(made));
        assertTrue(e.getMessage().contains("can be written by group"), e.getMessage());
        assertTrue(e.getMessage().contains("; to fix every folder on the path: chmod g-w " + made.toRealPath() + "; "),
                e.getMessage());
    }

    /**
     * hosts/ is a folder on the path like any other: one made by hand that its group may write refuses the start, with
     * the chmod for it, and is never changed (#1047).
     */
    @Test void aHostsFolderItsGroupMayWriteRefusesTheStart(@TempDir Path scratch) throws Exception {
        assumeTrue(ApiKeys.posix() && ApiKeys.processUid() >= 0);
        Path data = Files.createDirectories(scratch.resolve("data")), made = ServerDiscovery.hostDir(data, "host");
        Path hosts = Files.createDirectories(made.getParent());
        Files.setAttribute(hosts, "unix:mode", 0775);
        var e = assertThrows(java.io.IOException.class, () -> Discovery.ownFolder(made));
        assertTrue(e.getMessage().startsWith("the discovery folder " + made + " has a directory on its path, "
                + hosts.toRealPath() + ", that group can write"), e.getMessage());
        assertTrue(e.getMessage().endsWith("; to fix every folder on the path: chmod g-w " + hosts.toRealPath()
                + "; or start the server with --no-discovery"), e.getMessage());
        assertEquals(0775, mode(hosts), "never changed");
        Files.setAttribute(hosts, "unix:mode", 0755);
        Discovery.ownFolder(made);
        assertEquals(0700, mode(made));
    }

    /**
     * A sticky folder others may write (as /tmp) is safe to pass through, so no chmod is offered for it; this machine's
     * folder must be this user's alone, sticky or not. A link on the way is followed, and the chmod names the real
     * folder; a link's target is never changed.
     */
    @Test void theFixesNameRealFoldersAndPassStickyOnes(@TempDir Path scratch) throws Exception {
        assumeTrue(ApiKeys.posix() && ApiKeys.processUid() >= 0);
        Path shared = Files.createDirectories(scratch.resolve("shared")), target = Files.createDirectories(shared.resolve("host"));
        Path data = Files.createDirectories(scratch.resolve("data")), made = data.resolve("host");
        Files.createSymbolicLink(made, target);
        Files.setAttribute(shared, "unix:mode", 01777);
        Files.setAttribute(target, "unix:mode", 01777);
        try {
            var e = assertThrows(java.io.IOException.class, () -> Discovery.ownFolder(made));
            assertTrue(e.getMessage().contains("; to fix every folder on the path: chmod go-w " + target.toRealPath() + "; "),
                    e.getMessage());
            assertEquals(01777, mode(target), "a link's target is never changed");
            Files.setAttribute(target, "unix:mode", 0700);
            Discovery.ownFolder(made);
        } finally {
            Files.setAttribute(shared, "unix:mode", 0700);
        }
    }

    /**
     * The fixes name every folder the client's walk looks a name up in, a link's own folder too, not only the folders
     * on the real path: running them all lets the server start.
     */
    @Test void theFixesNameTheFolderOfALinkOnTheWay(@TempDir Path scratch) throws Exception {
        assumeTrue(ApiKeys.posix() && ApiKeys.processUid() >= 0);
        Path links = Files.createDirectories(scratch.resolve("links")), real = Files.createDirectories(scratch.resolve("real"));
        Files.createSymbolicLink(links.resolve("data"), real);
        Path made = links.resolve("data").resolve("host"), host = Files.createDirectories(real.resolve("host"));
        Files.setAttribute(links, "unix:mode", 0770);
        Files.setAttribute(host, "unix:mode", 0770);
        var e = assertThrows(java.io.IOException.class, () -> Discovery.ownFolder(made));
        assertTrue(e.getMessage().contains("; to fix every folder on the path: chmod g-w " + links.toRealPath()
                + " && chmod g-w " + host.toRealPath() + "; "), e.getMessage());
        Files.setAttribute(links, "unix:mode", 0750);
        Files.setAttribute(host, "unix:mode", 0750);
        Discovery.ownFolder(made);
    }

    /** A folder of another owner's (root's {@code /}) is refused with no chmod: none of this user's would fix it. */
    @Test void aFolderOfAnotherOwnersGetsNoFixes() {
        assumeTrue(ApiKeys.posix() && ApiKeys.processUid() > 0);
        Path root = Path.of("/");
        assertEquals(List.of(), Discovery.fixes(root, ApiKeys.processUid()));
        var e = assertThrows(java.io.IOException.class, () -> Discovery.ownFolder(root));
        assertTrue(e.getMessage().startsWith("the discovery folder / belongs to "), e.getMessage());
        assertFalse(e.getMessage().contains("chmod"), e.getMessage());
        assertTrue(e.getMessage().endsWith("; or start the server with --no-discovery"), e.getMessage());
    }

    /** {@code p}'s permission, setgid and sticky bits. */
    private static int mode(Path p) throws java.io.IOException { return (Integer) Files.getAttribute(p, "unix:mode") & 07777; }

    /**
     * The lock held, and a file others could have planted (one its group may read, here) naming a server that answers:
     * not the holder's, as a client wouldn't take it either, so it waits, and says the holder is starting.
     */
    @Test void aFileOthersCouldHavePlantedIsntTheHolders() throws Exception {
        assumeTrue(ApiKeys.posix());
        var first = start(builder());
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-r-----"));
        var e = assertThrows(AlreadyRunningException.class, () -> builder().discoveryWait(Duration.ofMillis(300)).build());
        assertStarting(e);
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-------"));
        assertEquals(first.port(), assertThrows(AlreadyRunningException.class, () -> builder().build()).url().orElseThrow().getPort());
    }

    /**
     * The message for a server holding the lock but with no file: it is starting, and if it isn't, what to do (a data
     * directory shared with a machine of the same name, a server hung starting), as nothing else will say.
     */
    void assertStarting(AlreadyRunningException e) {
        assertTrue(e.getMessage().startsWith("a Fornax4j server is starting: one holds " + dir().resolve("server.lock")
                + " but hasn't written a server.json that answers in "), e.getMessage());
        assertTrue(e.getMessage().endsWith("start this one with --no-discovery, or keep its data in another folder "
                + "(FORNAX_DATA_DIR or --data-dir)"), e.getMessage());
        assertTrue(e.getMessage().contains("shared with another machine of the same host name"), e.getMessage());
    }

    /**
     * A data directory two machines share (a home folder on NFS) gives each its own server: the lock and the file are
     * in a folder named for the machine, in hosts/, and pins stay in the data directory.
     */
    @Test void eachHostSharingADataDirHasItsOwnServer() throws Exception {
        var alpha = start(builder().discoveryHost("Alpha.local"));
        var beta = start(builder().discoveryHost("beta"));
        Path hosts = data.resolve("hosts");
        assertTrue(Files.exists(hosts.resolve("alpha").resolve("server.json")));
        assertTrue(Files.exists(hosts.resolve("alpha").resolve("server.lock")));
        assertTrue(Files.exists(hosts.resolve("beta").resolve("server.json")));
        assertFalse(Files.exists(data.resolve("server.json")), "not in the data directory itself");
        assertFalse(Files.exists(data.resolve("alpha")), "nor in a folder of the data directory's own");
        if (ApiKeys.posix())
            for (Path p : List.of(hosts, hosts.resolve("alpha"), hosts.resolve("beta")))
                assertEquals(0700, mode(p), p.toString());
        assertEquals(alpha.port(), ServerDiscovery.find(data, "alpha").orElseThrow().port());
        assertEquals(beta.port(), ServerDiscovery.find(data, "beta").orElseThrow().port());
        var e = assertThrows(AlreadyRunningException.class, () -> builder().discoveryHost("alpha.lan").build());
        assertEquals(alpha.port(), e.url().orElseThrow().getPort(), "one server per machine still");
    }

    /**
     * A machine named for a folder the server keeps in its data directory (videos/, plugins/) has its folder in hosts/,
     * never that one: a group-writable videos/ an older version made under umask 002, which discovery would refuse as
     * a machine's folder, is left alone, and the server starts and is found (#1047).
     */
    @Test void aMachineNamedForAServerFolderKeepsToHosts() throws Exception {
        for (String name : List.of("videos", "plugins")) {
            Path own = Files.createDirectories(data.resolve(name));
            if (ApiKeys.posix()) Files.setAttribute(own, "unix:mode", 0775);
            var server = start(builder().discoveryHost(name));
            assertEquals(data.resolve("hosts").resolve(name), ServerDiscovery.hostDir(data, name));
            assertTrue(Files.exists(data.resolve("hosts").resolve(name).resolve("server.json")), name);
            assertFalse(Files.exists(own.resolve("server.json")), name + "/ is the server's own");
            assertFalse(Files.exists(own.resolve("server.lock")), name + "/ is the server's own");
            if (ApiKeys.posix()) assertEquals(0775, mode(own), "never changed");
            assertEquals(server.port(), ServerDiscovery.find(data, name).orElseThrow().port(), name);
        }
    }

    /**
     * A server without keys proves it holds the file's token, answering a challenge as a keyed server does, and still
     * lets every request in: the token isn't required. Without discovery it answers nothing, having no key.
     */
    @Test void aKeylessDiscoveryServerAttestsAndStaysOpen() throws Exception {
        var server = start(builder());
        String token = ServerDiscovery.read(file()).orElseThrow().token().reveal();
        String nonce = "AAAAAAAAAAAAAAAAAAAAAA";
        byte[] k = ApiKeys.digest(token);
        var hmac = Attestation.hmac();
        String challenge = nonce + "." + new String(Attestation.mac(hmac, k, Attestation.CHALLENGE_LABEL, nonce),
                java.nio.charset.StandardCharsets.US_ASCII);
        var reply = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health"))
                .header(Attestation.CHALLENGE, challenge).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode(), "no token needed");
        assertEquals(new String(Attestation.mac(hmac, k, Attestation.ANSWER_LABEL, nonce), java.nio.charset.StandardCharsets.US_ASCII),
                reply.headers().firstValue(Attestation.ANSWER).orElseThrow());
        assertEquals("no-store", reply.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(200, chat(server, null).statusCode());
        assertTrue(ServerDiscovery.find(data).isPresent(), "as a client checks it");
        server.close();
        var plain = start(FornaxServer.builder().port(0).engines(new StubEngines()).log(logged::add));
        var none = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + plain.port() + "/health"))
                .header(Attestation.CHALLENGE, challenge).build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(none.headers().firstValue(Attestation.ANSWER).isEmpty(), "no discovery, no keys: nothing to answer with");
    }

    /** A file system that refuses locks (ENOLCK) fails the start with a message that says so, and what to do. */
    @Test void aFileSystemWithoutLocksSaysSo() {
        var e = Discovery.noLocks(Path.of("/nfs/home/fornax/server/box/server.lock"), new java.io.IOException("No locks available"));
        assertEquals("can't lock /nfs/home/fornax/server/box/server.lock (IOException: No locks available): its file "
                + "system may not support file locks; start the server with --no-discovery, or keep its data in another "
                + "folder (FORNAX_DATA_DIR or --data-dir) on a local disk", e.getMessage().replace('\\', '/'));
        assertInstanceOf(java.io.IOException.class, e.getCause());
    }

    /**
     * A rename refused for a moment (on Windows, a reader holding the file open without FILE_SHARE_DELETE: a sharing
     * violation, or access denied) is tried again after 20 ms, then 40, ..., up to 5 tries; the last failure is
     * thrown. One that waiting won't fix (no such file, a folder in the way) fails at once.
     */
    @Test void aRenameRefusedForAMomentIsTriedAgain() throws Exception {
        Path from = data.resolve("a"), to = data.resolve("b");
        List<Duration> paused = new ArrayList<>();
        int[] tries = {0};
        DataFiles.moveRetrying(from, to, (f, t) -> {
            if (++tries[0] < 3) throw new java.nio.file.AccessDeniedException(t.toString());
        }, paused::add);
        assertEquals(3, tries[0]);
        assertEquals(List.of(Duration.ofMillis(20), Duration.ofMillis(40)), paused);

        tries[0] = 0;
        paused.clear();
        var sharing = new java.nio.file.FileSystemException(to.toString(), null,
                "The process cannot access the file because it is being used by another process");
        var thrown = assertThrows(java.nio.file.FileSystemException.class, () -> DataFiles.moveRetrying(from, to, (f, t) -> {
            tries[0]++;
            throw sharing;
        }, paused::add));
        assertSame(sharing, thrown);
        assertEquals(DataFiles.MOVE_TRIES, tries[0]);
        assertEquals(List.of(Duration.ofMillis(20), Duration.ofMillis(40), Duration.ofMillis(80), Duration.ofMillis(160)), paused);

        for (var once : List.<java.io.IOException>of(new java.nio.file.NoSuchFileException("a"),
                new java.nio.file.DirectoryNotEmptyException("b"), new java.io.IOException("disk"))) {
            tries[0] = 0;
            assertSame(once, assertThrows(java.io.IOException.class, () -> DataFiles.moveRetrying(from, to, (f, t) -> {
                tries[0]++;
                throw once;
            }, d -> fail("paused for " + once))));
            assertEquals(1, tries[0], once.toString());
        }
    }

    /** Interrupted between tries, the rename stops, its interrupt kept. */
    @Test void anInterruptedRenameStops() {
        try {
            var e = assertThrows(java.io.InterruptedIOException.class, () -> DataFiles.moveRetrying(data.resolve("a"),
                    data.resolve("b"), (f, t) -> { throw new java.nio.file.AccessDeniedException("b"); },
                    d -> { throw new InterruptedException(); }));
            assertTrue(e.getMessage().startsWith("interrupted renaming "), e.getMessage());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    /** A pid no process has: a short-lived child's, once it has ended. */
    static long deadPid() throws Exception {
        var p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        p.waitFor();
        return p.pid();
    }
}
