package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ModelFailedException;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.llama.LlamaModel;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Where models run, how the studio's models are found by a server's names, and the check of a server. */
class PlacementTest {
    private StubFornaxServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception { server = new StubFornaxServer(); }

    @AfterEach void stop() { server.close(); }

    private static Catalog.Model chat(String repo, String file) {
        return new Catalog.Model("chat:" + repo + "/" + file, Catalog.Kind.chat, file, "llama.cpp",
                List.of(new Catalog.Part("gguf", repo, file, Path.of(file))), Map.of(), null);
    }

    static final Catalog.Model QWEN = chat("Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");

    /**
     * The features in server placement (fornax4j#417): what has a remote path goes there (loading models too, through
     * the server's model routes; images, songs and transcription since fornax-studio#143), and the rest (video, the hub
     * token) isn't supported.
     */
    static final Map<String, Object> SERVER_FEATURES = Json.obj("chat", "server", "tools", "server", "inspect", "server",
            "image", "server", "song", "server", "video", "server", "transcription", "server", "stems", "server",
            "load", "server", "pull", "server", "hubToken", "unsupported");

    /**
     * With no server, every feature runs here, and the table names each; but splitting a track into stems, which
     * Studio's own pool has no engine for yet (fornax4j#1031), needs a server.
     */
    @Test void withNoServerEveryFeatureRunsHere() {
        try (var p = Placement.here()) {
            var features = Features.of(p, p.health());
            assertEquals(Features.Feature.values().length, features.size());
            features.forEach((k, v) -> assertEquals(k.equals("stems") ? "needsServer" : "local", v, k));
            assertEquals(features, p.status().get("features"));
            assertFalse(p.status().containsKey("idleMinutes"), "no server, no idle timeout to say");
        }
    }

    /** A server set in Settings that can't be used is still the placement: what it would serve mustn't run here. */
    @Test void anUnusableSettingsServerIsStillServerPlacement() {
        try (var p = of("FORNAX_SERVER", "not a url", Placement.MARKER, "settings")) {
            assertTrue(p.onServer());
            assertEquals(SERVER_FEATURES, Features.of(p, p.health()));
            var e = assertThrows(Features.NotSupported.class, () -> Features.require(p, Features.Feature.HUB_TOKEN));
            assertEquals(Features.NOT_SUPPORTED, e.getMessage());
            Features.require(p, Features.Feature.CHAT);   // chat goes to the placement, which says why it can't
            Features.require(p, Features.Feature.IMAGE);   // and so does an image (fornax-studio#143)
            Features.require(p, Features.Feature.VIDEO);   // and a video (fornax4j#1206)
        }
    }

    /**
     * Video is off on a server whose health says it makes none (no ffmpeg there, fornax4j#1206), and only then: one that
     * says it does, or doesn't say, is sent the clip. With no server, video runs here whatever a health said.
     */
    @Test void videoIsOffWhereTheServersHealthSaysItMakesNone() {
        var none = new Placement.Health(true, true, true, Placement.Idle.UNSAID, List.of(), false);
        try (var p = of("FORNAX_SERVER", "not a url", Placement.MARKER, "settings")) {
            assertEquals("off", Features.of(p, none).get("video"));
            var off = new HashMap<>(SERVER_FEATURES);
            off.put("video", "off");
            assertEquals(off, Features.of(p, none), "the rest as before");
            for (Boolean said : Arrays.asList(true, null))
                assertEquals("server", Features.of(p, new Placement.Health(true, true, true, Placement.Idle.UNSAID,
                        List.of(), said)).get("video"), String.valueOf(said));
        }
        try (var p = Placement.here()) { assertEquals("local", Features.of(p, none).get("video")); }
    }

    // ---- where it runs ----

    private static Placement of(String... kv) {
        Map<String, String> env = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) env.put(kv[i], kv[i + 1]);
        return Placement.of(env::get);
    }

    /** {@code status}'s placement, server and provided, and that it is valid. */
    private static List<Object> said(Placement p) {
        assertEquals(List.of(true, "on"), Arrays.asList(p.status().get("valid"), p.status().get("local")));
        assertNull(p.status().get("problem"));
        return Arrays.asList(p.status().get("placement"), p.status().get("server"), p.status().get("provided"));
    }

    /** FORNAX_SERVER alone is provided: the safe default for an app that embeds Studio, and for a headless run. */
    @Test void aServerWithNoMarkerIsProvided() {
        try (var p = of("FORNAX_SERVER", server.url() + "/", "FORNAX_API_KEY", "fxk_secret")) {
            assertEquals(Json.obj("placement", "server", "server", server.url(), "provided", true, "valid", true,
                    "problem", null, "local", "on", "features", SERVER_FEATURES, "devices", List.of()), p.status());
        }
        try (var p = of("FORNAX_SERVER", "local")) { assertEquals(Arrays.asList("local", null, true), said(p)); }
    }

    @Test void eachMarkerSaysWhoChoseTheServer() {
        try (var p = of("FORNAX_SERVER", server.url(), Placement.MARKER, "provided")) {
            assertEquals(Arrays.asList("server", server.url(), true), said(p));
        }
        try (var p = of("FORNAX_SERVER", server.url(), Placement.MARKER, "settings", "FORNAX_API_KEY", "fxk_secret")) {
            assertEquals(Arrays.asList("server", server.url(), false), said(p), "chosen in Studio's settings");
        }
        try (var p = of("FORNAX_SERVER", server.url(), Placement.MARKER, " Settings ")) {
            assertEquals(Arrays.asList("server", server.url(), false), said(p), "case and spaces aside, as FORNAX_LOCAL's");
        }
    }

    /** A marker with no server: every model here, the marker still saying whose choice that is. */
    @Test void aMarkerWithNoServerIsLocalAndSaysWhoseChoiceItIs() {
        try (var p = of(Placement.MARKER, "provided", "FORNAX_API_KEY", "fxk_secret")) {
            assertEquals(Arrays.asList("local", null, true), said(p), "the app chose this computer");
        }
        try (var p = of(Placement.MARKER, "settings", "FORNAX_SERVER", " ")) {
            assertEquals(Arrays.asList("local", null, false), said(p));
        }
        try (var p = of(Placement.MARKER, "settings", "FORNAX_SERVER", "local")) {
            assertEquals(Arrays.asList("local", null, false), said(p));
        }
        try (var p = of()) { assertEquals(Arrays.asList("local", null, false), said(p), "nothing set: Studio's to change"); }
    }

    @Test void anyOtherMarkerStopsTheBackend() {
        for (String marker : List.of("worlds", "true", "provided,settings")) {
            var e = assertThrows(IllegalArgumentException.class, () -> of(Placement.MARKER, marker, "FORNAX_SERVER", server.url()));
            assertEquals("FORNAX_STUDIO_PLACEMENT is provided or settings", e.getMessage());
        }
    }

    /** Provided, with or without the marker: a server that can't be used stops the backend, never saying the key. */
    @Test void aProvidedServerThatCantBeUsedStopsTheBackend() {
        for (String marker : Arrays.asList(null, "provided")) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> of("FORNAX_SERVER", "http://gpu-box:8080", "FORNAX_API_KEY", "fxk_secret", Placement.MARKER, marker));
            assertEquals(Placement.KEY_IN_CLEAR, e.getMessage(), "fixed words: never the key, nor the URL");
            for (String url : List.of("ftp://x", "not a url", "gpu-box:8080"))
                assertThrows(IllegalArgumentException.class, () -> of("FORNAX_SERVER", url, Placement.MARKER, marker), url);
        }
    }

    /** Set in Settings, a URL that isn't one starts the backend invalid: shown as far as it is a URL, and never asked. */
    @Test void aSettingsServerThatIsntAUrlStartsInvalid() {
        Map<String, Object> notShown = Json.obj("placement", "server", "server", null, "provided", false, "valid", false,
                "problem", Placement.NOT_A_URL, "local", "on", "features", SERVER_FEATURES, "devices", List.of());
        for (String url : List.of("not a url", "gpu-box:8080", "http://"))
            try (var p = of("FORNAX_SERVER", url, Placement.MARKER, "settings", "FORNAX_API_KEY", "fxk_secret")) {
                assertEquals(notShown, p.status(), url);
                assertFalse(p.valid());
            }
        try (var p = of("FORNAX_SERVER", "ftp://someone:pw@files/x?token=t", Placement.MARKER, "settings")) {
            assertEquals("ftp://files/x", p.status().get("server"), "no user info or query");
            assertEquals(Placement.NOT_A_URL, p.problem());
        }
        assertEquals(0, server.requests.get());
    }

    /** Set in Settings, a key that would go over plain http to another computer starts the backend invalid. */
    @Test void aSettingsKeyForPlainHttpToAnotherComputerStartsInvalid() {
        try (var p = of("FORNAX_SERVER", "http://gpu-box:8080/v1/", Placement.MARKER, "settings",
                "FORNAX_API_KEY", "fxk_secret")) {
            assertEquals(Json.obj("placement", "server", "server", "http://gpu-box:8080/v1", "provided", false, "valid", false,
                    "problem", Placement.KEY_IN_CLEAR, "local", "on", "features", SERVER_FEATURES, "devices", List.of()), p.status());
            assertFalse(Json.write(p.status()).contains("fxk_secret"));
        }
        try (var p = of("FORNAX_SERVER", "http://gpu-box:8080", Placement.MARKER, "settings")) {
            assertTrue(p.valid(), "no key, nothing to keep from the network");
        }
        try (var p = of("FORNAX_SERVER", server.url(), Placement.MARKER, "settings", "FORNAX_API_KEY", "fxk_secret")) {
            assertTrue(p.valid(), "plain http on this computer");
        }
    }

    /**
     * While invalid, nothing is placed, and nothing runs here either, whatever FORNAX_LOCAL says: the server set in
     * Settings is still the placement (fornax4j#417), so each refusal is {@link Placement#SERVER_UNUSABLE}, naming the
     * problem and never the key.
     */
    @Test void whileInvalidNoModelIsPlaced() {
        for (String local : List.of("on", "off")) {
            try (var p = of("FORNAX_SERVER", "http://gpu-box:8080", Placement.MARKER, "settings", "FORNAX_API_KEY", "fxk_secret",
                    "FORNAX_LOCAL", local)) {
                var e = assertThrows(Placement.InvalidServer.class, () -> p.place(QWEN, Set.of(Capability.CHAT)), local);
                assertEquals(Placement.KEY_IN_CLEAR + "; nothing ran on this computer instead (change the server in Settings)",
                        e.getMessage());
                assertEquals(Placement.SERVER_UNUSABLE, e.code);
                assertFalse(e.getMessage().contains("fxk_secret"));
                e = assertThrows(Placement.InvalidServer.class, () -> p.requireLocal(QWEN), local);
                assertEquals("Qwen3-0.6B-Q8_0.gguf would run on this computer, and nothing does with a server; "
                        + Placement.KEY_IN_CLEAR, e.getMessage());
                assertEquals(Placement.SERVER_UNUSABLE, e.code);
            }
        }
        assertEquals(0, server.requests.get());
    }

    /** The status never says the key, nor a URL's user info, query or fragment. */
    @Test void theStatusHasNoKey() {
        try (var p = new Placement(server.url() + "/base/", "fxk_secret", true, false)) {
            String status = Json.write(p.status());
            assertFalse(status.contains("fxk_secret"), status);
            assertEquals(server.url() + "/base", p.server());
            assertEquals("off", p.status().get("local"));
        }
        String withUser = server.url().replace("http://", "http://someone:pw@") + "/base/?token=t#f";
        try (var p = of("FORNAX_SERVER", withUser, Placement.MARKER, "settings", "FORNAX_API_KEY", "fxk_secret")) {
            String status = Json.write(p.status());
            assertFalse(status.contains("fxk_secret"), status);
            assertFalse(status.contains("pw") || status.contains("token") || status.contains("#f"), status);
            assertEquals(server.url() + "/base", p.server());
        }
    }

    /**
     * A server's URL with user info, a query or a fragment is refused as the check refuses it, in its words: set in
     * Settings it starts the backend invalid, never asked; provided, it stops the backend, before FornaxConfig, whose
     * words would repeat it.
     */
    @Test void aServerUrlWithAUserAQueryOrAFragmentIsRefusedAsTheCheckRefusesIt() {
        String host = server.url().substring("http://".length());
        for (String url : List.of("http://someone:pw@" + host, "http://someone@" + host, server.url() + "/?k=fxk_secret",
                server.url() + "/v1?x=1", server.url() + "#models", "http://me:pw@gpu-box:8080/v1?k=fxk_secret")) {
            try (var p = of("FORNAX_SERVER", url, Placement.MARKER, "settings", "FORNAX_API_KEY", "fxk_secret")) {
                assertFalse(p.valid(), url);
                assertEquals(Placement.CHECK_URL_PARTS, p.problem(), url);
                assertEquals(Placement.CHECK_URL_PARTS, Placement.problem(url, null), "with no key too: " + url);
                String status = Json.write(p.status());
                assertFalse(status.contains("pw") || status.contains("fxk_") || status.contains("#models"), status);
                var e = assertThrows(Placement.InvalidServer.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
                assertEquals(Placement.CHECK_URL_PARTS
                        + "; nothing ran on this computer instead (change the server in Settings)", e.getMessage());
            }
            for (String marker : Arrays.asList(null, "provided")) {
                var e = assertThrows(IllegalArgumentException.class,
                        () -> of("FORNAX_SERVER", url, "FORNAX_API_KEY", "fxk_secret", Placement.MARKER, marker), url);
                assertEquals(Placement.CHECK_URL_PARTS, e.getMessage(), url);
            }
            var e = assertThrows(IllegalArgumentException.class, () -> Placement.check(http, url, null), url);
            assertEquals(Placement.CHECK_URL_PARTS, e.getMessage(), "the check agrees: " + url);
        }
        // A host URI can't parse leaves the user info in the authority: provided, it is refused before FornaxConfig.
        var e = assertThrows(IllegalArgumentException.class,
                () -> of("FORNAX_SERVER", "http://me:pw@gpu_box:8080", "FORNAX_API_KEY", "fxk_secret"));
        assertEquals(Placement.CHECK_URL_PARTS, e.getMessage());
        // Without the slashes URI has no authority at all (opaque), though a browser reads user info or a query there.
        for (String opaque : List.of("http:me:pw@gpu-box:8080", "http:gpu-box:8080?k=fxk_secret")) {
            e = assertThrows(IllegalArgumentException.class, () -> of("FORNAX_SERVER", opaque), opaque);
            assertEquals(Placement.CHECK_URL_PARTS, e.getMessage(), opaque);
        }
        assertEquals(0, server.requests.get());
    }

    /**
     * A provided URL that passes {@code hasUrlParts} but that FornaxConfig refuses stops the backend in fixed words,
     * with no cause: FornaxConfig's words repeat the URL, and a start-up failure prints the whole cause chain.
     */
    @Test void aProvidedUrlFornaxConfigRefusesStopsTheBackendWithoutRepeatingIt() {
        for (String url : List.of("ftp://gpu-box/hunter2-pw", "http://me:hunter2-pw/", "https://me:hunter2-pw",
                "gpu-box:hunter2-pw")) {
            for (String marker : Arrays.asList(null, "provided")) {
                var e = assertThrows(IllegalArgumentException.class,
                        () -> of("FORNAX_SERVER", url, "FORNAX_API_KEY", "fxk_secret", Placement.MARKER, marker), url);
                assertEquals(Placement.SERVER_NOT_A_URL, e.getMessage(), url);
                assertNull(e.getCause(), url);
                var printed = new StringWriter();
                e.printStackTrace(new PrintWriter(printed));
                assertFalse(printed.toString().contains("hunter2") || printed.toString().contains("fxk_"), url);
            }
        }
        var e = assertThrows(IllegalArgumentException.class,
                () -> of("FORNAX_SERVER", "http://gpu-box:8080/hunter2-pw", "FORNAX_API_KEY", "fxk_secret"));
        assertEquals(Placement.KEY_IN_CLEAR, e.getMessage());
        assertNull(e.getCause());
        assertEquals(0, server.requests.get());
    }

    @Test void refusesWhatFornaxConfigRefusesAndAnUnknownLocalSetting() {
        var e = assertThrows(IllegalArgumentException.class, () -> new Placement("http://gpu-box:8080", "fxk_secret", true, true));
        assertEquals(Placement.KEY_IN_CLEAR, e.getMessage(), "fixed words: never the key, nor the URL");
        assertThrows(IllegalArgumentException.class, () -> new Placement("ftp://x", null, true, true));
        assertEquals("FORNAX_LOCAL is on or off", assertThrows(IllegalArgumentException.class, () -> of("FORNAX_LOCAL", "no")).getMessage());
        try (var p = of("FORNAX_LOCAL", "OFF")) { assertEquals("off", p.status().get("local")); }
    }

    /** A model the server serves runs there; another, or one served without the trait asked for, is refused (#417). */
    @Test void aModelTheServerServesRunsThereAndAnotherIsRefused() {
        try (var p = new Placement(server.url(), null, true, true)) {
            var there = p.place(QWEN, Set.of(Capability.CHAT));
            assertEquals(new Placement.Where("qwen3-0.6b", server.url()), there);
            assertTrue(there.remote());
            var e = assertThrows(Placement.InvalidServer.class,
                    () -> p.place(chat("someone/Other-GGUF", "other.gguf"), Set.of(Capability.CHAT)));
            assertEquals("other.gguf is not served by " + server.url() + "; nothing ran on this computer instead", e.getMessage());
            assertEquals(Placement.MODEL_NOT_SERVED, e.code);
            e = assertThrows(Placement.InvalidServer.class, () -> p.place(QWEN, Set.of(Capability.CHAT, Capability.VISION)),
                    "served, but not with the trait asked for");
            assertEquals("Qwen3-0.6B-Q8_0.gguf is not served by " + server.url() + "; nothing ran on this computer instead",
                    e.getMessage());
            assertEquals(Placement.MODEL_NOT_SERVED, e.code);
        }
    }

    @Test void withoutAServerEverythingRunsHereAndNothingIsAsked() {
        try (var p = Placement.here()) {
            assertSame(Placement.HERE, p.place(QWEN, Set.of(Capability.CHAT)));
        }
        assertEquals(0, server.requests.get());
    }

    /**
     * With a server, models here off changes nothing: what it serves runs, and another is the same refusal as with
     * models here on, naming the server. With no server, models here off refuses every model, as the request's fault.
     */
    @Test void localOffRefusesWhatWouldRunHereNamingTheServer() {
        try (var p = new Placement(server.url(), null, true, false)) {
            assertEquals("qwen3-0.6b", p.place(QWEN, Set.of(Capability.CHAT)).serverName(), "what the server serves still runs");
            var e = assertThrows(Placement.InvalidServer.class,
                    () -> p.place(chat("someone/Other-GGUF", "other.gguf"), Set.of(Capability.CHAT)));
            assertEquals("other.gguf is not served by " + server.url() + "; nothing ran on this computer instead", e.getMessage());
            assertEquals(Placement.MODEL_NOT_SERVED, e.code);
        }
        try (var p = new Placement(null, null, false, false)) {
            var e = assertThrows(IllegalArgumentException.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertEquals("Qwen3-0.6B-Q8_0.gguf would run on this computer, and models here are off (FORNAX_LOCAL=off) with no server set",
                    e.getMessage());
            assertEquals(e.getMessage(), assertThrows(IllegalArgumentException.class, () -> p.requireLocal(QWEN)).getMessage(),
                    "with no server, a 400, not a 409");
        }
    }

    /**
     * With a server nothing runs here, whatever FORNAX_LOCAL says (fornax4j#417): {@code requireLocal}, the last word
     * for any path that would run a model here, refuses every one, naming the server; with none and models here on, it
     * lets it run.
     */
    @Test void requireLocalRefusesEveryRunHereWithAServerWhateverLocalSays() {
        for (boolean local : new boolean[] {true, false}) {
            try (var p = new Placement(server.url(), null, true, local)) {
                var e = assertThrows(Placement.InvalidServer.class, () -> p.requireLocal(QWEN), "local " + local);
                assertEquals("Qwen3-0.6B-Q8_0.gguf would run on this computer, and nothing does with a server ("
                        + server.url() + ")", e.getMessage());
                assertEquals(Placement.MODEL_NOT_SERVED, e.code);
            }
        }
        try (var p = Placement.here()) { p.requireLocal(QWEN); }
        assertEquals(0, server.requests.get(), "the server isn't asked to refuse a run here");
    }

    @Test void anUnreachableServerIsAnErrorNamingIt() throws Exception {
        String gone;
        try (var s = new ServerSocket(0)) { gone = "http://127.0.0.1:" + s.getLocalPort(); }
        try (var p = new Placement(gone, null, true, true)) {
            var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertEquals("can't reach the server (" + gone + "); nothing ran on this computer instead", e.getMessage());
        }
    }

    /** fornax-api's client's {@code ServerRefusedException} for a 401 is said in fixed words, without the server's. */
    @Test void aKeyRefusedIsSaidSoInFixedWordsAndNotTriedAgain() {
        server.key = "fxk_right";
        try (var p = new Placement(server.url(), "fxk_wrong", true, true)) {
            var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertEquals("the server refused the key (" + server.url() + ")", e.getMessage());
            assertFalse(e.getMessage().contains("SERVER-SAID"));
            assertEquals(1, server.requests.get(), "asked once");
        }
    }

    /**
     * The server's health is asked directly when the server is on this machine: the JVM's proxy selector, which a
     * debugging proxy may be set in, is never asked, as fornax-api's client never asks it of such a server. The
     * selector is set before the placement is made, as a client made then would otherwise take it as its own.
     */
    @Test void theHealthOfAServerOnThisMachineNeverAsksTheProxySelector() throws Exception {
        var said = new Placement.Health[1];
        var selector = RecordingProxySelector.during(() -> {
            try (var p = new Placement(server.url(), null, true, true)) { return said[0] = p.health(); }
        });
        assertNotEquals(Placement.Health.UNKNOWN, said[0], "the stub answered");
        assertFalse(selector.askedAbout(URI.create(server.url()).getPort()), selector.asked.toString());
    }

    /**
     * The health of a server elsewhere goes through the JVM's proxy selector, as it may need one: the selector as it is
     * when asked, not when the placement was made.
     */
    @Test void theHealthOfAServerElsewhereAsksTheProxySelector() throws Exception {
        Duration before = Placement.askTimeout;
        Placement.askTimeout = Duration.ofMillis(300);
        try (var p = new Placement("http://192.0.2.1:9", null, true, true)) {   // TEST-NET: nothing answers
            var selector = RecordingProxySelector.during(p::health);
            assertTrue(selector.askedAbout(9), selector.asked.toString());
        } finally {
            Placement.askTimeout = before;
        }
    }

    /** A server that took the connection and answers nothing is the request's error in good time, not an hour's wait. */
    @Test void aServerThatHangsIsAnErrorNamingItInTime() {
        server.hangList = true;
        Duration before = Placement.askTimeout;
        Placement.askTimeout = Duration.ofMillis(300);
        try (var p = new Placement(server.url(), null, true, true)) {
            long t0 = System.nanoTime();
            var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(10).toNanos(), "not fornax-api's hour");
            assertTrue(e.getMessage().startsWith("the server (" + server.url() + ") didn't answer in ")
                    && e.getMessage().endsWith("; nothing ran on this computer instead"), e.getMessage());
        } finally {
            Placement.askTimeout = before;
        }
    }

    /** A list that isn't one, or a 404 from a URL that isn't a Fornax4j Server's, is the server's error: never "none here". */
    @Test void aModelListThatIsntOneIsTheServersErrorNotAListOfNone() {
        for (String body : List.of("{}", "[]", "{\"data\": 5}", "{\"data\": [{\"name\": \"qwen3-0.6b\"}]}")) {
            server.listBody = body;
            try (var p = new Placement(server.url(), null, true, true)) {
                var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)), body);
                assertTrue(e.getMessage().contains(server.url()), e.getMessage());
            }
        }
        server.listBody = null;
        try (var p = new Placement(server.url() + "/elsewhere", null, true, true)) {
            var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertEquals("the server (" + server.url() + "/elsewhere) didn't list its models; nothing ran on this computer instead",
                    e.getMessage());
        }
    }

    // ---- the studio's models by the server's names ----

    @Test void aStudioModelIsFoundByTheCataloguesNamesThenByTheReferenceTheServerWasStartedWith() {
        Set<Capability> chat = Set.of(Capability.CHAT);
        assertEquals(List.of("qwen3-0.6b"), Placement.names(QWEN));
        var vision = new Catalog.Model(Catalog.visionId(LlamaModel.Weights.QWEN3_VL_4B), Catalog.Kind.vision, "Qwen3-VL 4B", "llama.cpp",
                List.of(), Map.of(), null);
        assertEquals(List.of("qwen3-vl-4b", "vision:qwen3-vl-4b"), Placement.names(vision));
        assertEquals("Qwen3-VL-4B", Placement.serverName(vision, List.of(new ModelInfo("Qwen3-VL-4B", Set.of(Capability.CHAT, Capability.VISION))),
                Set.of(Capability.CHAT, Capability.VISION)), "case aside, as the server's lookup has it");

        var q4 = chat("unsloth/Qwen3-4B-Instruct-2507-GGUF", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf");
        assertEquals("qwen3-4b", Placement.serverName(q4, List.of(new ModelInfo("qwen3-4b", chat)), chat), "the catalogue's set for its GGUF");
        var other = chat("someone/Thing-GGUF", "sub/Thing-Q8_0.gguf");
        assertEquals("someone/Thing-GGUF:Q8_0", Placement.serverName(other, List.of(new ModelInfo("someone/Thing-GGUF:Q4_K_M", chat),
                new ModelInfo("someone/Thing-GGUF:Q8_0", chat)), chat), "a quant picks the file");
        assertEquals("someone/Thing-GGUF:sub/Thing-Q8_0.gguf", Placement.serverName(other,
                List.of(new ModelInfo("someone/Thing-GGUF:sub/Thing-Q8_0.gguf", chat)), chat), "a file by its path");
        assertEquals("someone/Thing-GGUF", Placement.serverName(other, List.of(new ModelInfo("someone/Thing-GGUF", chat)), chat), "its only GGUF");
        var inFolder = chat("someone/Big-GGUF", "Q4_K_M/Big-00001-of-00002.gguf");
        assertEquals("someone/Big-GGUF:Q4_K_M", Placement.serverName(inFolder, List.of(new ModelInfo("someone/Big-GGUF:Q8_0", chat),
                new ModelInfo("someone/Big-GGUF:Q4_K_M", chat)), chat), "a quant in the file's path, as the server matches it");
        assertNull(Placement.serverName(other, List.of(new ModelInfo("someone/Other-GGUF", chat), new ModelInfo("thing", chat)), chat));
        assertNull(Placement.serverName(new Catalog.Model("image:x", Catalog.Kind.image, "x", "sd", List.of(), Map.of(), null),
                List.of(new ModelInfo("someone/Thing-GGUF", chat)), Set.of()), "no GGUF, no reference to match");
    }

    /** A model the server has ready is placed before a copy of it downloading or failed there, which is said only alone. */
    @Test void aReadyCopyIsPlacedBeforeOneDownloadingOrFailedAndThoseAreRefusedAlone() {
        Set<Capability> chat = Set.of(Capability.CHAT);
        var failed = new ModelInfo("qwen3-0.6b", chat, ModelInfo.State.NOT_LOADED, 0, -1, -1, false,
                new ModelInfo.DownloadError("hub_access_denied", "the server's token can't read it"));
        var downloading = new ModelInfo("qwen3-0.6b", chat, ModelInfo.State.DOWNLOADING, 0, -1, -1, false);
        var ready = new ModelInfo("Qwen/Qwen3-0.6B-GGUF:Q8_0", chat);
        try (var p = new Placement(server.url(), null, true, true)) {
            assertEquals(new Placement.Where("Qwen/Qwen3-0.6B-GGUF:Q8_0", server.url()), p.place(QWEN, chat, List.of(failed, ready)));
            assertEquals(new Placement.Where("Qwen/Qwen3-0.6B-GGUF:Q8_0", server.url()), p.place(QWEN, chat, List.of(downloading, ready)));
            var e = assertThrows(Placement.InvalidServer.class, () -> p.place(QWEN, chat, List.of(failed)));
            assertEquals("Qwen3-0.6B-Q8_0.gguf's download failed, the server (" + server.url() + "): the server's token can't read it;"
                    + " nothing ran on this computer instead", e.getMessage());
            assertEquals(Placement.MODEL_NOT_SERVED, e.code);
            e = assertThrows(Placement.InvalidServer.class, () -> p.place(QWEN, chat, List.of(downloading)));
            assertEquals("Qwen3-0.6B-Q8_0.gguf is still downloading on " + server.url() + "; nothing ran on this computer instead",
                    e.getMessage());
        }
    }

    /** A failure is a model not loaded with its download's error, as the server lists one: an error beside a loaded model isn't. */
    @Test void aDownloadFailedIsAnErrorOnAModelNotLoaded() {
        Set<Capability> chat = Set.of(Capability.CHAT);
        var error = new ModelInfo.DownloadError("download_failed", "x");
        assertTrue(Placement.failed(new ModelInfo("m", chat, ModelInfo.State.NOT_LOADED, 0, -1, -1, false, error)));
        assertFalse(Placement.failed(new ModelInfo("m", chat, ModelInfo.State.LOADED, 1, 1, 1, false, error)));
        assertTrue(Placement.ready(new ModelInfo("m", chat, ModelInfo.State.LOADED, 1, 1, 1, false, error)));
        assertFalse(Placement.failed(new ModelInfo("m", chat)));
    }

    /** What fills Inspect's schema on a server is the first of the candidates it has ready, not one downloading or failed. */
    @Test void theFirstServedSkipsAModelDownloadingOrFailed() {
        Set<Capability> chat = Set.of(Capability.CHAT);
        var other = chat("someone/Thing-GGUF", "Thing-Q8_0.gguf");
        var thing = new ModelInfo("someone/Thing-GGUF", chat);
        try (var p = new Placement(server.url(), null, true, true)) {
            for (var unready : List.of(new ModelInfo("qwen3-0.6b", chat, ModelInfo.State.DOWNLOADING, 0, -1, -1, false),
                    new ModelInfo("qwen3-0.6b", chat, ModelInfo.State.NOT_LOADED, 0, -1, -1, false, new ModelInfo.DownloadError("download_failed", "x")))) {
                var placed = p.firstServed(List.of(QWEN, other), chat, List.of(unready, thing));
                assertEquals(other, placed.model(), unready.toString());
                assertNull(p.firstServed(List.of(QWEN), chat, List.of(unready)), unready.toString());
            }
            assertEquals(QWEN, p.firstServed(List.of(QWEN, other), chat, List.of(new ModelInfo("qwen3-0.6b", chat), thing)).model());
        }
    }

    // ---- the check ----

    @Test void theCheckCountsTheModelsAndNeverSaysTheKeyNorWhatTheServerSaid() {
        server.key = "fxk_right";
        server.served = Map.of("a", List.of("chat"), "b", List.of("image"));
        var ok = Placement.check(http, server.url() + "/v1/", "fxk_right");
        assertEquals(Json.obj("status", "ok", "reachable", true, "ok", true, "models", 2L, "message", "the server answered", "warning", null), ok);

        var refused = Placement.check(http, server.url(), "fxk_wrong");
        assertEquals("key-refused", refused.get("status"));
        assertEquals("the server refused the key", refused.get("message"));
        assertEquals("the server needs a key", Placement.check(http, server.url(), null).get("message"));
        String written = Json.write(refused);
        assertFalse(written.contains("fxk_wrong") || written.contains("SERVER-SAID"), written);
    }

    @Test void theCheckSaysWhatItCantReachAndWhatIsntAFornaxServer() throws Exception {
        String gone;
        try (var s = new ServerSocket(0)) { gone = "http://127.0.0.1:" + s.getLocalPort(); }
        var r = Placement.check(http, gone, null);
        assertEquals(List.of("unreachable", false, false), List.of(r.get("status"), r.get("reachable"), r.get("ok")));
        var f = Placement.check(http, server.url() + "/other", null);   // its routes are under /v1/ only: a 404
        assertEquals(List.of("failed", "the server answered with HTTP 404"), List.of(f.get("status"), f.get("message")));
        for (String body : List.of("{}", "not json SERVER-SAID", "{\"data\": 5}")) {
            server.listBody = body;
            var notAList = Placement.check(http, server.url(), null);
            assertEquals(Json.obj("status", "failed", "reachable", true, "ok", false, "models", null,
                    "message", "the server answered, but not with a list of models", "warning", null), notAList, body);
        }
    }

    /**
     * What isn't the server's failure stays as it is: a model that failed there, as one here would, or a request it
     * found wrong (a 400); a connection lost is the server's, in fixed words.
     */
    @Test void aFailureIsTheServersOnlyWhenTheServerFailed() {
        try (var p = new Placement(server.url(), null, true, true)) {
            var failed = new ModelFailedException("the model ran out of memory");
            assertSame(failed, p.failure(failed));
            var wrong = new IllegalArgumentException("a conversation longer than the model's context");
            assertSame(wrong, p.failure(wrong));
            var lost = p.failure(new UncheckedIOException(new IOException("lost the connection to SERVER-SAID")));
            assertEquals(Placement.ServerFailure.class, lost.getClass());
            assertEquals("can't reach the server (" + server.url() + "); nothing ran on this computer instead", lost.getMessage());
            var left = new java.util.concurrent.CancellationException("the page has gone");
            assertSame(left, p.failure(left));
            // A server's own refusal, whatever fornax-api's type for it, is the server's, naming it: by where it came from.
            var notLoaded = p.failure(new org.fornax4j.api.NotLoadedException("qwen3-0.6b isn't loaded", "qwen3-0.6b", 1));
            assertEquals(Placement.ServerFailure.class, notLoaded.getClass());
            assertTrue(notLoaded.getMessage().contains(server.url()) && notLoaded.getMessage().contains("isn't loaded"),
                    notLoaded.getMessage());
        }
    }

    /**
     * fornax-api's failures from the server are said by their type, never by their words: one that can't be reached in
     * fixed words; the server's own error in its words, as they are (even when they start with its name), or its status
     * where it gave none; anything else as it is; each under the server's name. A reply that isn't what was asked for,
     * and a request not sent to a server too old for it, are fornax-api's words, under fornax-api's naming the server.
     */
    @Test void aServersFailureIsSaidByItsType() {
        try (var p = new Placement(server.url(), null, true, true)) {
            String base = server.url() + "/v1", named = "the server (" + server.url() + "): ";
            var unreachable = p.failure(new org.fornax4j.api.ServerUnreachableException(base,
                    new java.net.ConnectException("SERVER-SAID")));
            assertEquals(Placement.ServerFailure.class, unreachable.getClass());
            assertEquals("can't reach the server (" + server.url() + "); nothing ran on this computer instead", unreachable.getMessage());

            var failed = new org.fornax4j.api.ServerFailedException(base, 502, "upstream_down", "the upstream is down");
            var said = p.failure(failed);
            assertEquals(Placement.ServerFailure.class, said.getClass());
            assertEquals(named + "the upstream is down", said.getMessage());
            assertSame(failed, said.getCause());
            assertEquals(named + base + ": its own words", p.failure(new org.fornax4j.api.ServerFailedException(
                    base, 500, null, base + ": its own words")).getMessage(), "the server's words as they are, its name in them too");
            assertEquals(named + "HTTP 502", p.failure(new org.fornax4j.api.ServerFailedException(base, 502, null, null))
                    .getMessage(), "no words of its own: the status");
            assertEquals(named + "an error mid-stream", p.failure(new org.fornax4j.api.ServerFailedException(base,
                    org.fornax4j.api.ServerFailedException.IN_STREAM, null, null)).getMessage());

            var odd = p.failure(new org.fornax4j.api.UnexpectedReplyException(base,
                    "answered with something that isn't JSON: bad JSON at 0: <"));
            assertEquals(Placement.ServerFailure.class, odd.getClass());
            assertEquals(named.replace("the server (", "fornax-api, with the server (") + base
                    + " answered with something that isn't JSON: bad JSON at 0: <", odd.getMessage(), "fornax-api's words, not the server's");
            assertEquals(named.replace("the server (", "fornax-api, with the server (") + "too old for a context size",
                    p.failure(new org.fornax4j.api.UnsupportedByServerException("too old for a context size", base,
                            "context_sizes")).getMessage(), "a request fornax-api didn't send: its words, not the server's");

            assertEquals(named + "the Hub refused", p.failure(new org.fornax4j.api.HubAccessDeniedException(
                    base + ": the Hub refused", "m")).getMessage(), "fornax-api's naming of the server left off: named once");
            assertEquals(named + "something else", p.failure(new IllegalStateException("something else")).getMessage(),
                    "any other failure as it is");
            assertEquals(named + "java.lang.IllegalStateException", p.failure(new IllegalStateException()).getMessage());
        }
    }

    /** Plain http to another computer is warned of; with a key, which fornax-api wouldn't send there, it isn't tried. */
    @Test void theCheckWarnsOfPlainHttpToAnotherComputerAndSendsNoKeyThere() throws Exception {
        assertNull(Placement.check(http, server.url(), null).get("warning"), "loopback");
        var insecure = Placement.check(http, "http://192.0.2.1:9", "fxk_secret");   // TEST-NET: nothing is sent
        assertEquals("insecure", insecure.get("status"));
        assertNotNull(insecure.get("warning"));
        assertFalse(Json.write(insecure).contains("fxk_secret"));
        assertTrue(Placement.loopback("localhost") && Placement.loopback("127.1.2.3") && Placement.loopback("[::1]"));
        assertFalse(Placement.loopback("127.0.0.1.evil.com"));
    }

    /**
     * The check asks the URL as written, the one fornax-api's client will ask, not {@code shown}'s, which decodes the
     * path: {@code /a%2Fb} there is {@code /a/b}, another path. An upper-case scheme is still http.
     */
    @Test void theCheckAsksTheUrlTheBackendWillUse() {
        String url = server.url() + "/a%2Fb/";
        assertEquals("failed", Placement.check(http, url, null).get("status"), "the stub's 404");
        try (var p = new Placement(url, null, true, true)) {
            assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
        }
        assertEquals(List.of("/a%2Fb/v1/models", "/a%2Fb/v1/models"), server.paths, "the check's, then the backend's");
        var upper = Placement.check(http, server.url().replace("http://", "HTTP://") + "/v1/", null);
        assertEquals("ok", upper.get("status"), upper.toString());
    }

    /**
     * A server that hangs, or begins its answer and then trickles it, is hung up on within the check's time: the
     * answer's start within {@link Placement#checkTimeout}, the whole check within twice that, and its connection is
     * closed, so nothing is left reading it.
     */
    @Test void theCheckHangsUpOnAServerThatHangsOrTrickles() throws Exception {
        Duration before = Placement.checkTimeout;
        Placement.checkTimeout = Duration.ofMillis(300);
        try {
            server.trickleList = true;
            long t0 = System.nanoTime();
            var slow = Placement.check(http, server.url(), null);
            assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos(), "within the check's time");
            assertEquals(Json.obj("status", "unreachable", "reachable", false, "ok", false, "models", null,
                    "message", "the server didn't answer in time", "warning", null), slow);
            assertTrue(server.hungUpOn.await(10, TimeUnit.SECONDS), "the trickling answer was hung up on");

            server.trickleList = false;
            server.hangList = true;
            t0 = System.nanoTime();
            var hung = Placement.check(http, server.url(), null);
            assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos(), "within the check's time");
            assertEquals(List.of("unreachable", "can't reach the server"), List.of(hung.get("status"), hung.get("message")));
        } finally {
            Placement.checkTimeout = before;
        }
    }

    /**
     * Only a 2xx's body is read: another answer is said by its status at once, and its body, which may never end, is
     * left unread.
     */
    @Test void theCheckReadsNoBodyButA2xxs() {
        Duration before = Placement.checkTimeout;
        Placement.checkTimeout = Duration.ofMillis(300);
        try {
            server.trickleList = true;
            server.listStatus = 500;
            var r = Placement.check(http, server.url(), null);
            assertEquals(List.of("failed", "the server answered with HTTP 500"), List.of(r.get("status"), r.get("message")),
                    "its status, not a wait for a body that never ends");
        } finally {
            Placement.checkTimeout = before;
        }
    }

    /** A check whose caller is interrupted stops waiting at once, says so, and leaves the caller interrupted. */
    @Test void anInterruptedCheckSaysSoAndKeepsTheInterrupt() {
        server.hangList = true;
        Thread.currentThread().interrupt();
        long t0 = System.nanoTime();
        var r = Placement.check(http, server.url(), null);
        assertTrue(Thread.interrupted(), "still interrupted");
        assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos(), "at once, not after the check's time");
        assertEquals(Json.obj("status", "unreachable", "reachable", false, "ok", false, "models", null,
                "message", "the check was interrupted", "warning", null), r);
    }

    @Test void theCheckRefusesWhatIsntAUrlOrAKeyInFixedWords() {
        for (String url : new String[] {null, "", "ftp://x", "not a url", "/v1"}) {
            var e = assertThrows(IllegalArgumentException.class, () -> Placement.check(http, url, null), url);
            assertEquals("the server must be an http(s) URL", e.getMessage());
        }
        var e = assertThrows(IllegalArgumentException.class, () -> Placement.check(http, server.url(), "fxk_a\r\nX-Evil: 1"));
        assertEquals("the key isn't a key", e.getMessage());
        assertEquals(0, server.requests.get());
    }
}
