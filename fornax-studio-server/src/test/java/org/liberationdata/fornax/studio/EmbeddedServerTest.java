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

    Pulls pulls;

    void serve(Ears ears, String key) throws Exception {
        inside = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(key).standIn(ears).log(s -> {}).build().start();
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        pulls = Pulls.standard(studio.catalog());
        server = new StudioServer(studio, 0, null, pulls, null,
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
        // what the server's /health says, asked over HTTP with the key: it refuses a request without one
        assertEquals(15.0, ((Number) p.get("idleMinutes")).doubleValue(), p.toString());
    }

    /**
     * The Hugging Face token is Studio's to set with the server in this backend: the route takes it, the page is told
     * so, and the server's hub reads it at its next request ({@link StudioServer#serverHubToken}).
     */
    @Test void theAppSetsTheHubTokenTheServerInsideUses() throws Exception {
        serve(new Ears(), KEY);
        Map<String, Object> p = Json.object(call("GET", "/api/placement", null).body());
        assertEquals("local", ((Map<?, ?>) p.get("features")).get("hubToken"), p.toString());
        assertEquals("unsupported", ((Map<?, ?>) p.get("features")).get("video"), p.toString());   // only the token
        var set = call("POST", "/api/hub/token", Json.write(Json.obj("token", "hf_fromTheApp")));
        assertEquals(200, set.statusCode(), set.body());
        assertEquals(true, Json.object(set.body()).get("tokenSet"));
        assertEquals("hf_fromTheApp", StudioServer.serverHubToken(pulls, "hf_found").get());
        call("POST", "/api/hub/token", Json.write(Json.obj("token", "")));   // cleared: the Hub's own again
        assertEquals("hf_found", StudioServer.serverHubToken(pulls, "hf_found").get());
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
     * computer; its keys file read when there.
     */
    @Test void theEmbeddedServerKeepsItsStateInStudiosHomeAndAsksForTheKey() throws Exception {
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        Path home = dir.resolve("home");
        inside = StudioServer.embeddedServer(home, Budget.set(1L << 30), Duration.ZERO, "the-key", Pulls.standard(studio.catalog()),
                dir.resolve("hub"), new StudioServer.ServerPort(0, false), s -> {});
        assertTrue(Files.isDirectory(home.resolve("server")));
        assertTrue(inside.url().startsWith("http://127.0.0.1:"), inside.url());
        var bare = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + inside.port() + "/v1/models")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, bare.statusCode(), bare.body());
        var keyed = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + inside.port() + "/v1/models"))
                .header("Authorization", "Bearer the-key").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, keyed.statusCode(), keyed.body());
    }

    /**
     * Studio's port taken: the server in the backend, started before, is closed, or its listener would keep the process
     * running with no line for the app to wait on.
     */
    @Test void aStudioThatCantStartClosesTheServerInIt() throws Exception {
        inside = FornaxServer.builder().host("127.0.0.1").port(0).apiKey("k").standIn(new Ears()).log(s -> {}).build().start();
        int insidePort = inside.port();
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        try (var taken = new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
            assertThrows(java.io.IOException.class, () -> StudioServer.studioServer(studio, taken.getLocalPort(), null,
                    Pulls.standard(studio.catalog()), null,
                    Placement.hosted(URI.create("http://127.0.0.1:" + insidePort), "k", inside.fornax()), inside, Duration.ofSeconds(1)));
        }
        assertThrows(java.net.ConnectException.class, () -> client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + insidePort + "/health")).build(), HttpResponse.BodyHandlers.ofString()));
    }

    /** The server's Hub token: the app's while it has given one, as it changes; else the one found at start. */
    @Test void theServersHubTokenIsTheAppsElseTheOneFoundAtStart() {
        var pulls = Pulls.standard(new Catalog(dir.resolve("hub")));
        var token = StudioServer.serverHubToken(pulls, "hf_found");
        assertEquals("hf_found", token.get());
        pulls.token("hf_app");
        assertEquals("hf_app", token.get());
        pulls.token("hf_changed");
        assertEquals("hf_changed", token.get());
        pulls.token(null);
        assertEquals("hf_found", token.get());
        assertNull(StudioServer.serverHubToken(pulls, null).get());
    }

    /**
     * A keys file others may write refuses the start, in one line naming it, never the key: main prints it and exits.
     */
    @Test void anUnsafeKeysFileRefusesTheStartInOneLine() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path home = dir.resolve("home");
        Path keys = Files.createDirectories(home.resolve("server")).resolve("keys");
        Files.writeString(keys, "laptop sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08 created=2026-12-06\n");
        Files.setPosixFilePermissions(keys, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-"));
        var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.embeddedServer(home, Budget.set(1L << 30),
                Duration.ZERO, "the-key", Pulls.standard(new Catalog(dir.resolve("hub"))), dir.resolve("hub"),
                new StudioServer.ServerPort(0, false), s -> {}));
        assertTrue(e.getMessage().contains(keys.toString()) && e.getMessage().contains("written by"), e.getMessage());
        assertFalse(e.getMessage().contains("\n") || e.getMessage().contains("the-key"), e.getMessage());
    }

    /** The server {@code main} starts in {@code home}, on {@code port}, with the key "the-key", its log in {@code logged}. */
    FornaxServer embedded(Path home, StudioServer.ServerPort port, java.util.List<String> logged) throws Exception {
        if (studio == null)
            studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        return StudioServer.embeddedServer(home, Budget.set(1L << 30), Duration.ZERO, "the-key", Pulls.standard(studio.catalog()),
                dir.resolve("hub"), port, logged::add);
    }

    /**
     * A port no one holds now. The tests are given one, as {@code main} is given the server's default port: none
     * depends on 54154 being free on the machine it runs on.
     */
    static int freePort() throws Exception {
        try (var s = new java.net.ServerSocket(0, 0, java.net.InetAddress.getByName("127.0.0.1"))) { return s.getLocalPort(); }
    }

    /** A port held on 127.0.0.1 until closed, as another server's would be. */
    static java.net.ServerSocket held() throws Exception {
        return new java.net.ServerSocket(0, 0, java.net.InetAddress.getByName("127.0.0.1"));
    }

    /** The status of {@code GET /v1/models} sent to the server with {@code host} as its Host, and the key. */
    int statusWithHost(String host) throws Exception {
        try (var s = new java.net.Socket("127.0.0.1", inside.port())) {
            s.getOutputStream().write(("GET /v1/models HTTP/1.1\r\nHost: " + host
                    + "\r\nAuthorization: Bearer the-key\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    /**
     * Unset, the server listens on the default port while it is free (the test's own, as main's is the server's),
     * says so in its log, and its placement gives that address and no {@code portTaken}. Its Host check and the keys
     * file work there as on any port.
     */
    @Test void theServerListensOnTheDefaultPortWhenItIsFree() throws Exception {
        Path home = dir.resolve("home");
        String laptop = org.liberationdata.fornax.server.ApiKeys.add(Files.createDirectories(home.resolve("server")).resolve("keys"), "laptop");
        int port = freePort();
        var logged = new CopyOnWriteArrayList<String>();
        var wanted = new StudioServer.ServerPort(port, true);
        inside = embedded(home, wanted, logged);
        assertEquals(port, inside.port());
        assertTrue(logged.contains("listening on http://127.0.0.1:" + port), logged.toString());
        Map<String, Object> p = StudioServer.hostedPlacement(inside, "the-key", wanted).status();
        assertEquals("http://127.0.0.1:" + port, p.get("server"));
        assertFalse(p.containsKey("portTaken"), p.toString());
        assertEquals(200, statusWithHost("127.0.0.1:" + port));
        assertEquals(200, statusWithHost("localhost:" + port));
        assertEquals(403, statusWithHost("127.0.0.1:" + (port == 65535 ? 65534 : port + 1)), "another port's Host is refused");
        var fromFile = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models"))
                .header("Authorization", "Bearer " + laptop).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, fromFile.statusCode(), "the keys file's key: " + fromFile.body());
    }

    /**
     * The default port held by another program (a second Studio, or a {@code fornax server}): the server takes a free
     * port on 127.0.0.1, the log names both, and the placement gives the address it listens on and the port taken.
     * The Host check goes by the port it listens on.
     */
    @Test void aDefaultPortInUseFallsBackToAFreePortAndSaysSo() throws Exception {
        try (var other = held()) {
            int taken = other.getLocalPort();
            var logged = new CopyOnWriteArrayList<String>();
            var wanted = new StudioServer.ServerPort(taken, true);
            inside = embedded(dir.resolve("home"), wanted, logged);
            int port = inside.port();
            assertNotEquals(taken, port);
            assertTrue(inside.url().startsWith("http://127.0.0.1:" + port + "/"), "still on loopback: " + inside.url());
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("listening on http://127.0.0.1:" + port + ", not on " + taken
                    + ", which is in use")), logged.toString());
            Map<String, Object> p = StudioServer.hostedPlacement(inside, "the-key", wanted).status();
            assertEquals("http://127.0.0.1:" + port, p.get("server"), "the address it listens on, for the app");
            assertEquals(taken, ((Number) p.get("portTaken")).intValue(), p.toString());
            assertEquals(200, statusWithHost("127.0.0.1:" + port));
            assertEquals(403, statusWithHost("127.0.0.1:" + taken), "the port it wanted isn't its own");
        }
    }

    /** A port set ({@code FORNAX_STUDIO_SERVER_PORT}) is the one it listens on, and no port is said taken. */
    @Test void aPortSetIsTheOneItListensOn() throws Exception {
        int port = freePort();
        var set = new StudioServer.ServerPort(port, false);
        inside = embedded(dir.resolve("home"), set, new CopyOnWriteArrayList<>());
        assertEquals(port, inside.port());
        assertNull(set.taken(inside.port()));
        assertFalse(StudioServer.hostedPlacement(inside, "the-key", set).status().containsKey("portTaken"));
    }

    /**
     * A port set that is in use fails the start, naming the port and the setting, as {@code fornax server --port}
     * does: other apps were told to find the server there, and would call whatever holds it.
     */
    @Test void aPortSetThatIsInUseFailsTheStart() throws Exception {
        try (var other = held()) {
            int taken = other.getLocalPort();
            var e = assertThrows(java.net.BindException.class,
                    () -> embedded(dir.resolve("home"), new StudioServer.ServerPort(taken, false), new CopyOnWriteArrayList<>()));
            assertTrue(e.getMessage().startsWith("can't listen on 127.0.0.1:" + taken + " ("), e.getMessage());
            assertTrue(e.getMessage().contains("FORNAX_STUDIO_SERVER_PORT"), e.getMessage());
        }
    }

    /** The setting: unset or blank, the default given, falling back; a port, taken as it is; else refused, naming it. */
    @Test void theServerPortSetting() {
        String property = StudioServer.ServerPort.PROPERTY;
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv(StudioServer.ServerPort.ENV) == null, "the variable set here");
        try {
            assertEquals(new StudioServer.ServerPort(4242, true), StudioServer.ServerPort.setting(4242));
            System.setProperty(property, " ");
            assertEquals(new StudioServer.ServerPort(4242, true), StudioServer.ServerPort.setting(4242));
            System.setProperty(property, " 8123 ");
            assertEquals(new StudioServer.ServerPort(8123, false), StudioServer.ServerPort.setting(4242));
            System.setProperty(property, "0");
            assertEquals(new StudioServer.ServerPort(0, false), StudioServer.ServerPort.setting(4242), "0: any free port, as before");
            System.setProperty(property, "65536");
            var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.ServerPort.setting(4242));
            assertEquals(property + " is \"65536\", not a port, from 0 to 65535 (0 for any free one)", e.getMessage());
        } finally { System.clearProperty(property); }
        assertNull(new StudioServer.ServerPort(4242, true).taken(4242));
        assertEquals(Integer.valueOf(4242), new StudioServer.ServerPort(4242, true).taken(5000));
        assertNull(new StudioServer.ServerPort(4242, false).taken(5000), "a port set never falls back");
        assertNull(new StudioServer.ServerPort(0, true).taken(5000), "any free port is the one wanted");
    }
}
