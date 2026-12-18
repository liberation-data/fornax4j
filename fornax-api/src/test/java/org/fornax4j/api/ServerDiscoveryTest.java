package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The client's side of the discovery file (#939): where it is on each platform, what of it is read (format 1, unknown
 * fields ignored, anything a server doesn't write refused), and the stale check (a live process that answers its
 * token at /health within the time).
 */
class ServerDiscoveryTest {
    @TempDir Path tmp;
    HttpServer health;
    final CountDownLatch release = new CountDownLatch(1);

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
        assertEquals(Path.of("/srv/fornax"), ServerDiscovery.dataDir(Map.of("FORNAX_DATA_DIR", "/srv/fornax")::get, "Linux", "/home/jb"));
        assertEquals(Path.of("/srv/fornax", "server.json"), ServerDiscovery.file(Path.of("/srv/fornax")));
        assertEquals(Path.of("/home/jb/.local/share/fornax/server"),
                ServerDiscovery.dataDir(Map.of("FORNAX_DATA_DIR", " ")::get, "Linux", "/home/jb"));
        assertEquals(Path.of("/Users/jb/Library/Application Support/fornax/server"),
                ServerDiscovery.dataDir(Map.<String, String>of()::get, "Mac OS X", "/Users/jb"));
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
        assertTrue(ServerDiscovery.parse(file("http://[::1]:8080", 8080, 7, "")).isPresent(), "IPv6 loopback");
        assertTrue(ServerDiscovery.parse(file("http://localhost:8080", 8080, 7, "")).isPresent());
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
                good.replace("2026-12-18T05:12:09Z", "yesterday"),
                file("http://127.0.0.1:54155", 54154, 41237, ""),          // not its port
                file("http://192.168.1.5:54154", 54154, 41237, ""),        // not loopback: the token would go there
                file("http://example.com:54154", 54154, 41237, ""),        // a name, never looked up
                file("https://127.0.0.1:54154", 54154, 41237, ""),
                file("http://127.0.0.1:54154/v1", 54154, 41237, ""),
                file("http://127.0.0.1:70000", 70000, 41237, ""),
                "[1]", "{", "", "null"})
            assertTrue(ServerDiscovery.parse(bad).isEmpty(), bad);
    }

    @Test void aMissingUnreadableOrHugeFileIsNoServer() throws IOException {
        assertTrue(ServerDiscovery.read(tmp.resolve("server.json")).isEmpty());
        assertTrue(ServerDiscovery.read(Files.createDirectories(tmp.resolve("dir"))).isEmpty());
        Path huge = Files.writeString(tmp.resolve("huge.json"), file("http://127.0.0.1:1", 1, 1,
                ", \"pad\": \"" + "x".repeat(ServerDiscovery.MAX_BYTES) + "\""));
        assertTrue(ServerDiscovery.read(huge).isEmpty());
        Path ok = Files.writeString(tmp.resolve("server.json"), file("http://127.0.0.1:1", 1, 1, ""));
        assertTrue(ServerDiscovery.read(ok).isPresent());
    }

    /** A stand-in /health: 200 for the token, 401 for anything else; stalls when told to. */
    int serve(boolean stall) throws IOException {
        health = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        health.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        health.createContext("/health", ex -> {
            if (stall) { try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
            int status = ("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization")) ? 200 : 401;
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        health.start();
        return health.getAddress().getPort();
    }

    @Test void aLiveServerThatAnswersItsTokenIsFound() throws IOException {
        int port = serve(false);
        Files.writeString(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, ProcessHandle.current().pid(), ""));
        assertEquals(port, ServerDiscovery.find(tmp).orElseThrow().port());
    }

    /** Stale: its process gone, a 401 (another server, or another start's token on the port), or no answer in time. */
    @Test void aStaleFileIsPassedOverAndKept() throws IOException {
        int port = serve(false);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        assertFalse(ServerDiscovery.answers(s, pid -> false, Duration.ofSeconds(2)), "its process is gone");
        assertTrue(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
        var other = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")
                .replace(TOKEN, "another-start-" + TOKEN)).orElseThrow();
        assertFalse(ServerDiscovery.answers(other, pid -> true, Duration.ofSeconds(2)), "401");
        Path f = Files.writeString(ServerDiscovery.file(tmp), file("http://127.0.0.1:" + port, port, Long.MAX_VALUE, ""));
        assertTrue(ServerDiscovery.find(tmp).isEmpty(), "no process has that pid");
        assertTrue(Files.exists(f), "left for the next server to replace");
    }

    @Test void aServerThatDoesntAnswerInTimeIsStale() throws IOException {
        int port = serve(true);
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        long t0 = System.nanoTime();
        assertFalse(ServerDiscovery.answers(s, pid -> true, Duration.ofMillis(300)));
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L, "within its bound");
    }

    /** Nothing listening on the port: stale, at once. */
    @Test void nothingListeningIsStale() throws IOException {
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        var s = ServerDiscovery.parse(file("http://127.0.0.1:" + port, port, 41237, "")).orElseThrow();
        assertFalse(ServerDiscovery.answers(s, pid -> true, Duration.ofSeconds(2)));
    }
}
