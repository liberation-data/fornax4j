package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.server.FornaxServer;
import org.fornax4j.server.SizedTestEngines;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio's Load makes room the same way on this computer and with a Fornax4j Server in its backend (#733): as a
 * request's load does, unloading the idle model used longest ago. Three models of 400 MiB each in a 1 GiB budget,
 * loaded in turn, leave the last two loaded here and on the server alike. Here, stubs that hold what the test says
 * ({@link Studio#stubBytes}); on the server, its own pool and engines over a provider that loads nothing
 * ({@link SizedTestEngines}). No engine, no network.
 */
class LoadAgreementTest {
    static final String KEY = "agreement-key-" + java.util.UUID.randomUUID();
    static final List<String> MODELS = List.of("qwen3-0.6b", "qwen3-4b", "hy-mt3-1.8b");
    static final long EACH = 400L << 20;

    @TempDir Path dir;
    private FornaxServer inside;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @AfterEach void stop() {
        if (server != null) server.stop();
        if (studio != null) studio.close();
        if (inside != null) inside.close();
    }

    private Studio studio() throws Exception {
        if (server != null) server.stop();
        if (studio != null) studio.close();
        return studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class),
                dir.resolve("outputs"));
    }

    private HttpResponse<String> post(String path, Object body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Studio's id of the catalogue's chat model {@code id}: a GGUF found in its cache, by repo and file. */
    static String studioId(String id) {
        var source = org.fornax4j.hub.ModelCatalog.require(id).parts().getFirst().primary();
        return "chat:" + source.repo() + "/" + source.file();
    }

    /** Loads each model in turn through Studio's Load, and gives back those its listing then says are loaded. */
    @SuppressWarnings("unchecked")
    private List<String> loadInTurn() throws Exception {
        for (String m : MODELS) {
            var r = post("/api/models/load", Json.obj("id", studioId(m)));
            assertEquals(200, r.statusCode(), m + ": " + r.body());
        }
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        List<String> loaded = new ArrayList<>();
        for (Object o : Json.list(Json.object(r.body()), "models")) {
            var m = (Map<String, Object>) o;
            String id = (String) m.get("id");
            // listed here by the GGUF found in the cache, and with a server by the catalogue set's id
            for (String n : MODELS)
                if ((id.equals(studioId(n)) || id.equals("chat:" + n)) && Boolean.TRUE.equals(m.get("loaded"))) loaded.add(n);
        }
        return loaded.stream().sorted(java.util.Comparator.comparing(MODELS::indexOf)).toList();
    }

    @Test void aLoadMakesRoomTheSameHereAndWithAServer() throws Exception {
        // the models in Studio's cache, as the server in its backend reads them too
        inside = SizedTestEngines.builder(dir.resolve("hub"), EACH, s -> {}, MODELS.toArray(String[]::new))
                .host("127.0.0.1").port(0).apiKey(KEY).build().start();

        studio().stubBytes = EACH;
        server = new StudioServer(studio, 0);
        server.start();
        List<String> here = loadInTurn();
        assertEquals(MODELS.subList(1, 3), here, "here, the first was unloaded for the third");

        studio();
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null,
                Placement.hosted(URI.create("http://127.0.0.1:" + inside.port()), KEY, inside.fornax()));
        server.start(() -> null);
        assertEquals(here, loadInTurn(), "with a server, the same");
    }
}
