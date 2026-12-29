package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Fornax#importModel} against a stand-in Fornax4j Server (#1415): the POST with the path and the pin, the
 * import's outcome and the model as listed read from its reply, and its refusals as the API's exceptions.
 */
class ImportModelsTest {
    static final String ID = "all-minilm-l6-v2", PATH = "/v1/models/" + ID + "/import";
    static final Path FILE = Path.of("/Applications/Some.app/Contents/Resources/all-MiniLM-L6-v2.Q8_0.gguf").toAbsolutePath();

    HttpServer server;
    URI url;
    final List<String> requests = new CopyOnWriteArrayList<>();
    volatile int status = 200;
    volatile String reply;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stop() { server.stop(0); }

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " " + body + " "
                + ex.getRequestHeaders().getFirst("Authorization"));
        byte[] b = reply.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    static String imported(String outcome, boolean pinned, String state) {
        return "{\"id\":\"" + ID + "\",\"object\":\"model\",\"loaded\":" + state.contains("\"loaded\"") + ",\"state\":" + state
                + ",\"resident_bytes\":0,\"pinned\":" + pinned + ",\"capabilities\":[\"embedding\"],"
                + "\"import\":{\"outcome\":\"" + outcome + "\",\"message\":\"in the cache already, whole\"}}";
    }

    private Fornax remote() { return Fornax.open(FornaxConfig.builder().server(url, "k1").build()); }

    @Test void theImportIsThePostAndItsOutcomeIsRead() {
        reply = imported("present", true, "{\"status\":\"loaded\"}");
        try (Fornax f = remote()) {
            ModelImport m = f.importModel(ID, FILE, true);
            assertEquals(ID, m.id());
            assertEquals(ModelImport.Outcome.PRESENT, m.outcome());
            assertTrue(m.inCache());
            assertEquals("in the cache already, whole", m.message());
            assertTrue(m.model().pinned());
            assertEquals(ModelInfo.State.LOADED, m.model().state());
        }
        String escaped = FILE.toString().replace("\\", "\\\\");
        assertEquals("POST " + PATH + " {\"path\":\"" + escaped + "\",\"pin\":true} Bearer k1", requests.getFirst());
        reply = imported("wrong", false, "{\"status\":\"not_loaded\"}");
        try (Fornax f = remote()) {
            ModelImport m = f.importModel(ID, FILE);
            assertEquals(ModelImport.Outcome.WRONG, m.outcome());
            assertFalse(m.inCache());
        }
        assertTrue(requests.getLast().contains("\"pin\":false"), requests.getLast());
    }

    @Test void aReplyThatIsntAnImportIsTheServersFault() {
        try (Fornax f = remote()) {
            reply = "{\"id\":\"" + ID + "\",\"object\":\"model\",\"state\":{\"status\":\"not_loaded\"},\"capabilities\":[]}";
            assertThrows(UnexpectedReplyException.class, () -> f.importModel(ID, FILE));
            reply = imported("moved", false, "{\"status\":\"not_loaded\"}");
            assertThrows(UnexpectedReplyException.class, () -> f.importModel(ID, FILE));
        }
    }

    @Test void refusalsAreTheApisExceptions() {
        try (Fornax f = remote()) {
            status = 400;
            reply = "{\"error\":{\"message\":\"its sha256 isn't the catalogue's\",\"code\":\"checksum_mismatch\",\"param\":\"path\"}}";
            var bad = assertThrows(ServerInvalidRequestException.class, () -> f.importModel(ID, FILE));
            assertEquals("checksum_mismatch", bad.code());
            status = 409;
            reply = "{\"error\":{\"message\":\"needs 9 GB more\",\"code\":\"insufficient_disk\",\"param\":\"model\"}}";
            assertThrows(NoDiskSpaceException.class, () -> f.importModel(ID, FILE));
            status = 409;   // stopped by a cancel of the model's download: as in-process, a CancellationException
            reply = "{\"error\":{\"message\":\"all-minilm-l6-v2's import was cancelled\",\"code\":\"import_cancelled\"}}";
            assertThrows(java.util.concurrent.CancellationException.class, () -> f.importModel(ID, FILE));
            status = 404;
            reply = "{\"error\":{\"message\":\"this server doesn't download models\",\"code\":\"download_route_off\"}}";
            assertEquals("download_route_off", assertThrows(ServerFailedException.class, () -> f.importModel(ID, FILE)).code());
            status = 401;
            reply = "{\"error\":{\"message\":\"no\",\"code\":\"invalid_api_key\"}}";
            assertThrows(ServerRefusedException.class, () -> f.importModel(ID, FILE));
        }
    }

    /** In-process, a provider that imports nothing (the SPI's default) leaves the name to the next, and none takes it. */
    @Test void inProcessAProviderThatImportsNothingLeavesIt() {
        try (Fornax f = Fornax.open(FornaxConfig.local())) {
            var e = assertThrows(UnknownModelException.class, () -> f.importModel("echo", FILE));
            assertEquals("no model echo here (models() lists them)", e.getMessage());
        }
    }
}
