package org.fornax4j.cli;

import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.Secret;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax models import} (#1415), as the pull tests run a command: in-process into a cache in a temporary folder
 * when no server runs, with a catalogue of the test's own pinning a made-up file; through a stand-in server when one
 * does. No network, no models, never the shared server.
 */
class ModelsImportTest {
    static final String REPO = "test-org/Embed-GGUF", FILE = "embed.Q8_0.gguf", COMMIT = "0123456789abcdef0123456789abcdef01234567";

    @TempDir Path root;
    FornaxHub hub;
    byte[] bytes = "a model's bytes".getBytes(StandardCharsets.UTF_8);
    Path file;
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    @BeforeEach void cache() throws Exception {
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        ModelSet set = ModelSet.of("test-embed", Kind.EMBEDDING, "Test embedding", "llama.cpp",
                new Part("gguf", List.of(new Source(REPO, FILE, COMMIT, sha))));
        hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).modelFolders(ModelFolders.none()).offline(true)
                .reserveBytes(0).catalogue(List.of(set)).build();
        file = Files.write(root.resolve(FILE), bytes);
    }

    int run(Optional<RunningServer> server, String... argv) throws Exception {
        Args a = Args.parse(List.of(argv), Set.of(), ModelsImport.FLAGS);
        return ModelsImport.run(a, hub, () -> server, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    String said() { return out.toString(StandardCharsets.UTF_8); }

    /** No server running: into the command's cache, written then present, each said; a file by a relative path too. */
    @Test void withNoServerItImportsInProcessAndSaysWhatItFound() throws Exception {
        assertEquals(0, run(Optional.empty(), "import", "test-embed", file.toString()));
        assertTrue(said().startsWith("test-embed: written: "), said());
        assertTrue(Files.isSymbolicLink(root.resolve("hub/models--test-org--Embed-GGUF/snapshots/" + COMMIT + "/" + FILE)));
        out.reset();
        assertEquals(0, run(Optional.empty(), "import", REPO + "@" + COMMIT + ":" + FILE, file.toString()));
        assertTrue(said().contains(": present: "), said());
    }

    /** A file whose bytes aren't the catalogue's: refused, nothing left; something else in its place: said, exit 1. */
    @Test void aMismatchIsRefusedAndSomethingElseInItsPlaceIsExitOne() throws Exception {
        Path other = Files.writeString(root.resolve("other.gguf"), "not the model");
        var e = assertThrows(org.fornax4j.hub.HubException.class, () -> run(Optional.empty(), "import", "test-embed", other.toString()));
        assertTrue(e.getMessage().contains("Nothing was placed"), e.getMessage());
        Path entry = root.resolve("hub/models--test-org--Embed-GGUF/snapshots/" + COMMIT + "/" + FILE);
        Files.createDirectories(entry);
        assertEquals(1, run(Optional.empty(), "import", "test-embed", file.toString()));
        assertTrue(said().startsWith("test-embed: other: "), said());
    }

    /** --pin without a running server is refused before anything is written: there is no server to pin it in. */
    @Test void pinWithoutAServerIsRefusedFirst() {
        var e = assertThrows(Main.Failure.class, () -> run(Optional.empty(), "import", "test-embed", file.toString(), "--pin"));
        assertTrue(e.getMessage().contains("none is running"), e.getMessage());
        assertFalse(Files.exists(root.resolve("hub")), "nothing written");
    }

    /** A server running: the import is its route's, the path absolute, with the pin and the server's token. */
    @Test void withAServerRunningItGoesThroughItsRoute() throws Exception {
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer stand = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stand.createContext("/", ex -> {
            asked.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " "
                    + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) + " " + ex.getRequestHeaders().getFirst("Authorization"));
            byte[] b = ("{\"id\":\"test-embed\",\"object\":\"model\",\"state\":{\"status\":\"loaded\"},\"pinned\":true,"
                    + "\"capabilities\":[\"embedding\"],\"import\":{\"outcome\":\"present\",\"message\":\"in the cache already, whole\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (var o = ex.getResponseBody()) { o.write(b); }
        });
        stand.start();
        try {
            int port = stand.getAddress().getPort();
            var server = new RunningServer(URI.create("http://127.0.0.1:" + port), port, ProcessHandle.current().pid(), "dev",
                    Secret.of("the-token"), Instant.now(), null);
            Path relative = Path.of("").toAbsolutePath().relativize(file);
            assertEquals(0, run(Optional.of(server), "import", "test-embed", relative.toString(), "--pin"));
            assertTrue(said().startsWith("test-embed: present: in the cache already, whole (through the server at"), said());
            assertTrue(said().contains("pinned"), said());
            String path = org.fornax4j.api.internal.Json.write(file.toString());
            assertEquals(List.of("POST /v1/models/test-embed/import {\"path\":" + path + ",\"pin\":true} Bearer the-token"), asked);
            assertFalse(Files.exists(root.resolve("hub")), "nothing written here: the server's cache is its own");
        } finally {
            stand.stop(0);
        }
    }

    @Test void itTakesImportAModelAndAFile() {
        for (var argv : List.of(new String[] {"import", "test-embed"}, new String[] {"export", "test-embed", "x"},
                new String[] {"import", "a", "b", "c"}))
            assertThrows(Args.UsageException.class, () -> run(Optional.empty(), argv));
    }
}
