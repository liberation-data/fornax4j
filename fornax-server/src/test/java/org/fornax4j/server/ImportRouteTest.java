package org.fornax4j.server;

import org.fornax4j.api.ModelImport.Outcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.fornax4j.Json.get;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code POST /v1/models/{id}/import} with stand-in engines (#1415), as the download route's tests are: the body's path
 * and pin to the engines, the model as listed with its import's outcome back; behind the key, off with the download
 * routes, and a path that isn't an absolute one to a regular file refused.
 */
class ImportRouteTest {
    static final String KEY = "the-key";

    @TempDir Path dir;
    private final StubEngines engines = new StubEngines();
    private final HttpClient http = HttpClient.newHttpClient();
    private FornaxServer server;
    private Path file;

    @BeforeEach void start() throws Exception {
        file = Files.write(dir.resolve("all-MiniLM-L6-v2.Q8_0.gguf"), new byte[] {1, 2, 3});
        server = FornaxServer.builder().port(0).engines(engines).apiKey(KEY).log(s -> {}).build().start();
    }

    @AfterEach void stop() { server.close(); }

    private HttpResponse<String> post(FornaxServer on, String path, String body, String key) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + on.port() + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) b.header("Authorization", "Bearer " + key);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> importing(String id, String body) throws Exception {
        return post(server, "/v1/models/" + id + "/import", body, KEY);
    }

    private static String body(Object path, Object pin) {
        return "{\"path\":" + org.fornax4j.api.internal.Json.write(path) + (pin == null ? "" : ",\"pin\":" + pin) + "}";
    }

    private static Object json(HttpResponse<String> r) { return org.fornax4j.Json.parse(r.body()); }

    /** A 200 with the model as GET /v1/models lists it and the import's outcome and message; ids with slashes too. */
    @Test void theImportAnswersWithTheModelAndItsOutcome() throws Exception {
        var r = importing("all-minilm-l6-v2", body(file.toString(), null));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("all-minilm-l6-v2", get(json(r), "id"));
        assertEquals(Map.of("status", "not_loaded"), get(json(r), "state"));
        assertEquals(false, get(json(r), "pinned"));
        assertEquals(Map.of("outcome", "written", "message", "all-minilm-l6-v2: written"), get(json(r), "import"));
        assertEquals(List.of("IMPORT all-minilm-l6-v2 " + file), engines.imports);
        assertEquals(List.of(), engines.managed, "no pin asked");

        String ref = "leliuga/all-MiniLM-L6-v2-GGUF@ddf2e25d5b8530422e7b14aa39f33a657ff9aec0:all-MiniLM-L6-v2.Q8_0.gguf";
        for (Outcome o : Outcome.values()) {
            engines.importFinds = o;
            var each = importing(ref, body(file.toString(), false));
            assertEquals(200, each.statusCode(), each.body());
            assertEquals(ref, get(json(each), "id"));
            assertEquals(o.name().toLowerCase(java.util.Locale.ROOT), get(json(each), "import", "outcome"));
        }
        assertEquals("GET, HEAD, POST", FornaxServer.allowed("/v1/models/all-minilm-l6-v2/import"));
    }

    /** With "pin": true the model is pinned after, as the pin route pins it, whatever the import found. */
    @Test void aPinIsAskedAfterTheImportWhateverItFound() throws Exception {
        for (Outcome o : List.of(Outcome.PRESENT, Outcome.WRONG)) {
            engines.importFinds = o;
            var r = importing("all-minilm-l6-v2", body(file.toString(), true));
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(true, get(json(r), "pinned"));
            assertEquals("loaded", get(json(r), "state", "status"));
            assertEquals(o.name().toLowerCase(java.util.Locale.ROOT), get(json(r), "import", "outcome"));
        }
        assertEquals(List.of("PIN all-minilm-l6-v2", "PIN all-minilm-l6-v2"), engines.managed);
    }

    /**
     * A path that isn't absolute, a folder, nothing there, none, or a pin that isn't a boolean: a 400, nothing imported.
     * The folder and nothing there are the engines' to find, once their gate has decided ({@code AccessTest}).
     */
    @Test void aBadPathIsA400AndNothingIsImported() throws Exception {
        record Bad(String body, String param, String code) {}
        for (Bad bad : List.of(new Bad(body("models/x.gguf", null), "path", "invalid_path"),
                new Bad(body(dir.toString(), null), "path", "invalid_path"),
                new Bad(body(dir.resolve("missing.gguf").toString(), null), "path", "invalid_path"),
                new Bad(body("", null), "path", null),
                new Bad("{\"pin\":true}", "path", null),
                new Bad(body(file.toString(), "\"yes\""), "pin", null),
                new Bad("not json", null, null))) {
            var r = importing("all-minilm-l6-v2", bad.body());
            assertEquals(400, r.statusCode(), bad.body() + ": " + r.body());
            assertEquals(bad.param(), get(json(r), "error", "param"), bad.body());
            assertEquals(bad.code(), get(json(r), "error", "code"), bad.body());
        }
        var folder = importing("all-minilm-l6-v2", body(dir.toString(), null));
        assertTrue(((String) get(json(folder), "error", "message")).contains("folder"), folder.body());
        assertEquals(List.of(), engines.imports);
        assertEquals(List.of(), engines.managed);
    }

    /** The engines' refusals as they give them: a name not pinned, bytes that aren't the catalogue's. */
    @Test void theEnginesRefusalsAreTheirs() throws Exception {
        var missing = importing("missing", body(file.toString(), true));
        assertEquals(400, missing.statusCode());
        assertEquals(Engines.NOT_IMPORTABLE, get(json(missing), "error", "code"));
        engines.importFails = new ApiError(400, "invalid_request_error", "its sha256 isn't the catalogue's", "path", "checksum_mismatch");
        var wrong = importing("all-minilm-l6-v2", body(file.toString(), true));
        assertEquals(400, wrong.statusCode());
        assertEquals("checksum_mismatch", get(json(wrong), "error", "code"));
        assertEquals(List.of(), engines.managed, "nothing pinned for a refused import");
    }

    /**
     * An import stopped by a cancel of the model's download ({@code DELETE /v1/models/{id}/download}) answers its caller,
     * still waiting, with a 409 {@code import_cancelled}: not the silence of a client gone, and nothing pinned.
     */
    @Test void aCancelledImportIsA409() throws Exception {
        engines.importFails = new java.util.concurrent.CancellationException("cancelled");
        var r = importing("all-minilm-l6-v2", body(file.toString(), true));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals(FornaxServer.IMPORT_CANCELLED, get(json(r), "error", "code"));
        assertEquals(List.of(), engines.managed, "nothing pinned for a cancelled import");
    }

    /** Behind the key, as every route but /health is: without it a 401, and the engines unasked. */
    @Test void theImportNeedsTheKey() throws Exception {
        var none = post(server, "/v1/models/all-minilm-l6-v2/import", body(file.toString(), null), null);
        assertEquals(401, none.statusCode());
        var bad = post(server, "/v1/models/all-minilm-l6-v2/import", body(file.toString(), null), "another-key");
        assertEquals(401, bad.statusCode());
        assertEquals(List.of(), engines.imports);
    }

    /** --no-download-route turns it off as it turns the downloads off: a 404 download_route_off, the engines unasked. */
    @Test void theImportIsOffWithTheDownloadRoutes() throws Exception {
        try (var off = FornaxServer.builder().port(0).engines(engines).apiKey(KEY).log(s -> {}).downloadRoute(false).build().start()) {
            var r = post(off, "/v1/models/all-minilm-l6-v2/import", body(file.toString(), true), KEY);
            assertEquals(404, r.statusCode());
            assertEquals("download_route_off", get(json(r), "error", "code"));
        }
        assertEquals(List.of(), engines.imports);
    }
}
