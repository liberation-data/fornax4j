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

    Path file() { return data.resolve("server.json"); }

    @Test void serverJsonNamesTheServerAsTheContractSays() throws Exception {
        Instant before = Instant.now().minusSeconds(1);
        var server = start(builder());
        @SuppressWarnings("unchecked")
        var doc = (Map<String, Object>) org.fornax4j.Json.parse(Files.readString(file()));
        assertEquals(List.of("format", "url", "port", "pid", "version", "token", "started"), List.copyOf(doc.keySet()));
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
        assertFalse(Files.exists(data.resolve("server.json.tmp")), "renamed over it");
        assertTrue(Files.exists(data.resolve("server.lock")));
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
        Files.writeString(file(), "{\"format\":1,\"url\":\"http://127.0.0.1:9\",\"port\":9,\"pid\":" + deadPid()
                + ",\"version\":\"0.1.0\",\"token\":\"t\",\"started\":\"2026-01-01T00:00:00Z\"}");
        try (var ch = FileChannel.open(data.resolve("server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = ch.lock()) {
            long t0 = System.nanoTime();
            var e = assertThrows(AlreadyRunningException.class, () -> builder().discoveryWait(Duration.ofMillis(300)).build());
            assertEquals("a Fornax4j server is starting", e.getMessage());
            assertTrue(e.url().isEmpty() && e.pid().isEmpty());
            assertTrue(System.nanoTime() - t0 >= 300_000_000L, "waited for the file");
        }
    }

    /** A server that lets the lock go while the second one waits: the second takes it and starts. */
    @Test void aLockLetGoWhileWaitingIsTaken() throws Exception {
        var ch = FileChannel.open(data.resolve("server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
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
        assertTrue(Files.exists(data.resolve("server.lock")), "kept, to be locked again");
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
        any.close();
        InetAddress lan = NetworkInterface.networkInterfaces().filter(i -> {
                    try { return i.isUp() && !i.isLoopback(); } catch (java.net.SocketException e) { return false; }
                }).flatMap(NetworkInterface::inetAddresses).filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress())
                .findFirst().orElse(null);
        assumeTrue(lan != null, "no address but loopback here");
        var other = start(builder().host(lan.getHostAddress()).apiKey("sk-own-key-123"));
        assertFalse(Files.exists(file()));
        assertTrue(logged.contains("not writing server.json: listening on " + lan.getHostAddress() + ", not loopback, the "
                + "server doesn't answer at a loopback URL; clients find it by its URL"), logged.toString());
        // and no lock: a server on loopback for the same directory starts
        start(builder());
        assertTrue(Files.exists(file()));
        other.close();
    }

    /**
     * The write: owner-only from the start, as server.json.tmp renamed over the file, so a reader sees the old file or
     * the new; a .tmp a crash left is replaced, and a file others could read becomes one they can't.
     */
    @Test void theFileIsWrittenOwnerOnlyAndAtOnce() throws Exception {
        Path f = file();
        Files.writeString(data.resolve("server.json.tmp"), "half a fi");
        Files.writeString(f, "{\"old\": true}");
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        DataFiles.writeOwnerOnly(f, Json.obj("format", 1));
        assertEquals("{\"format\":1}\n", Files.readString(f));
        assertFalse(Files.exists(data.resolve("server.json.tmp")));
        if (ApiKeys.posix()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
    }

    HttpResponse<String> chat(FornaxServer server, String authorization) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions")).POST(HttpRequest.BodyPublishers.ofString(CHAT));
        if (authorization != null) b.header("Authorization", authorization);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A pid no process has: a short-lived child's, once it has ended. */
    static long deadPid() throws Exception {
        var p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        p.waitFor();
        return p.pid();
    }
}
