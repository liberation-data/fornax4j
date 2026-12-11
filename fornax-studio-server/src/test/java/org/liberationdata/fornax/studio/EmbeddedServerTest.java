package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.Budget;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.server.FornaxServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Studio with a Fornax4j Server in its backend ({@code FORNAX_STUDIO_ENGINE=server}, #728): its requests are placed as
 * on a server and run on the server's own models, in-process, through {@code FornaxServer.fornax()}; its placement says
 * so. A real {@link FornaxServer}, given a stand-in transcriber, so that no engine loads.
 */
class EmbeddedServerTest {
    static final String KEY = "embedded-key-" + java.util.UUID.randomUUID();
    @TempDir Path dir;
    private FornaxServer inside;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    /** Hears what it is given, and counts the calls. */
    static final class Ears implements Transcriber {
        final CopyOnWriteArrayList<Integer> heard = new CopyOnWriteArrayList<>();

        @Override public String id() { return "whisper-base.en"; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            heard.add(samples.length);
            return new Transcription("heard in-process", "en");
        }
    }

    @AfterEach void stop() {
        if (server != null) server.stop();
        if (studio != null) studio.close();
        if (inside != null) inside.close();
    }

    void serve(Ears ears, String key) throws Exception {
        inside = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(key).standIn(ears).log(s -> {}).build().start();
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null,
                Placement.hosted(URI.create("http://127.0.0.1:" + inside.port()), key, inside.fornax()));
        server.start(() -> null);
    }

    HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void aTranscriptionRunsOnTheServersOwnModelInProcess() throws Exception {
        var ears = new Ears();
        serve(ears, StudioServer.madeKey());
        String wav = "data:audio/wav;base64," + java.util.Base64.getEncoder().encodeToString(Audio.ofMono(new float[16000], 16000).wav());
        String stream = call("POST", "/api/transcribe", Json.write(Json.obj("model", "transcription:whisper-base.en", "audio", wav))).body();
        assertTrue(stream.contains("heard in-process"), stream);
        // on the server's stand-in, once: every kind is stubbed here, so a run on Studio's own pool would have answered
        assertEquals(1, ears.heard.size(), stream);
    }

    @Test void thePlacementSaysTheServerIsInThisBackend() throws Exception {
        serve(new Ears(), KEY);
        Map<String, Object> p = Json.object(call("GET", "/api/placement", null).body());
        assertEquals("server", p.get("placement"));
        assertEquals(true, p.get("inProcess"));
        assertEquals(true, p.get("provided"));
        assertEquals("http://127.0.0.1:" + inside.port(), p.get("server"));
        assertFalse(p.containsKey("key") || p.toString().contains(KEY), "never the key");
    }

    @Test void aHostedPlacementIsOnThisComputerOnly() throws Exception {
        serve(new Ears(), "k");
        var e = assertThrows(IllegalArgumentException.class,
                () -> Placement.hosted(URI.create("http://192.0.2.1:8080"), "k", inside.fornax()));
        assertTrue(e.getMessage().contains("this computer"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Placement.hosted(URI.create("https://127.0.0.1:8080"), "k", inside.fornax()));
    }

    @Test void theEngineSettingIsStudioOrServerAndNotBesideAServerElsewhere() {
        assertFalse(StudioServer.embedsServer(null, null));
        assertFalse(StudioServer.embedsServer(" ", null));
        assertFalse(StudioServer.embedsServer("studio", "http://example.org"));
        assertTrue(StudioServer.embedsServer(" Server ", ""));
        var odd = assertThrows(IllegalArgumentException.class, () -> StudioServer.embedsServer("gpu", null));
        assertTrue(odd.getMessage().contains("studio or server"), odd.getMessage());
        var both = assertThrows(IllegalArgumentException.class, () -> StudioServer.embedsServer("server", "http://example.org"));
        assertFalse(both.getMessage().contains("example.org"), "the URL may hold a password: " + both.getMessage());
    }

    @Test void theKeyIsTheAppsSecretElseOneMadeHere() {
        assertEquals("s3cret", StudioServer.serverKey(" s3cret "));
        String made = StudioServer.serverKey(null), again = StudioServer.serverKey("  ");
        assertTrue(made.length() >= 43, made);
        assertNotEquals(made, again);
    }

    /**
     * The server {@code main} starts: its saved state in {@code home/server}, never without a key, listening on this
     * computer; its plugins file and keys file read when there.
     */
    @Test void theEmbeddedServerKeepsItsStateInStudiosHomeAndAsksForTheKey() throws Exception {
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        Path home = dir.resolve("home");
        inside = StudioServer.embeddedServer(home, Budget.set(1L << 30), Duration.ZERO, "the-key", Pulls.standard(studio.catalog()),
                dir.resolve("hub"), s -> {});
        assertTrue(Files.isDirectory(home.resolve("server")));
        assertTrue(inside.url().startsWith("http://127.0.0.1:"), inside.url());
        var bare = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + inside.port() + "/v1/models")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, bare.statusCode(), bare.body());
        var keyed = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + inside.port() + "/v1/models"))
                .header("Authorization", "Bearer the-key").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, keyed.statusCode(), keyed.body());
    }
}
