package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.llama.LlamaModel;

import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    // ---- where it runs ----

    @Test void theEnvironmentsServerIsProvidedAndAPropertysIsStudiosOwnChoice() {
        Map<String, String> env = Map.of("FORNAX_SERVER", server.url() + "/", "FORNAX_API_KEY", "fxk_secret");
        try (var p = Placement.of(n -> null, env::get)) {
            assertEquals(Map.of("placement", "server", "server", server.url(), "provided", true, "local", "on"), p.status());
        }
        try (var p = Placement.of(Map.of("fornax.server", server.url())::get, Map.of("FORNAX_API_KEY", "fxk_secret")::get)) {
            assertEquals(false, p.status().get("provided"));
            assertEquals(server.url(), p.server());
        }
        try (var p = Placement.of(Map.of("fornax.server", "https://elsewhere")::get, env::get)) {
            assertEquals(server.url(), p.server(), "the app that started the backend decides over Studio's settings");
        }
        try (var p = Placement.of(n -> null, Map.of("FORNAX_SERVER", "local", "FORNAX_LOCAL", "on")::get)) {
            assertEquals(Map.of("placement", "local", "provided", true, "local", "on"),
                    Map.of("placement", p.status().get("placement"), "provided", p.status().get("provided"), "local", p.status().get("local")));
            assertNull(p.status().get("server"));
        }
        try (var p = Placement.of(n -> null, n -> null)) {
            assertEquals("local", p.status().get("placement"));
            assertEquals(false, p.status().get("provided"));
        }
    }

    /** The status never says the key, nor a URL's user info, query or fragment. */
    @Test void theStatusHasNoKey() {
        String withUser = server.url().replace("http://", "http://someone:pw@") + "/base/?token=t#f";
        try (var p = new Placement(withUser, "fxk_secret", true, false)) {
            String status = Json.write(p.status());
            assertFalse(status.contains("fxk_secret"), status);
            assertFalse(status.contains("pw") || status.contains("token") || status.contains("#f"), status);
            assertEquals(server.url() + "/base", p.server());
            assertEquals("off", p.status().get("local"));
        }
    }

    @Test void refusesWhatFornaxConfigRefusesAndAnUnknownLocalSetting() {
        var e = assertThrows(IllegalArgumentException.class, () -> new Placement("http://gpu-box:8080", "fxk_secret", true, true));
        assertTrue(e.getMessage().contains("in the clear") && !e.getMessage().contains("fxk_secret"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new Placement("ftp://x", null, true, true));
        assertEquals("FORNAX_LOCAL is on or off",
                assertThrows(IllegalArgumentException.class, () -> Placement.of(n -> null, Map.of("FORNAX_LOCAL", "no")::get)).getMessage());
        try (var p = Placement.of(n -> null, Map.of("FORNAX_LOCAL", "OFF")::get)) { assertEquals("off", p.status().get("local")); }
    }

    @Test void aModelTheServerServesRunsThereAndAnotherHere() {
        try (var p = new Placement(server.url(), null, true, true)) {
            var there = p.place(QWEN, Set.of(Capability.CHAT));
            assertEquals(new Placement.Where("qwen3-0.6b", server.url()), there);
            assertTrue(there.remote());
            assertSame(Placement.HERE, p.place(chat("someone/Other-GGUF", "other.gguf"), Set.of(Capability.CHAT)));
            assertSame(Placement.HERE, p.place(QWEN, Set.of(Capability.CHAT, Capability.VISION)), "served, but not with the trait asked for");
        }
    }

    @Test void withoutAServerEverythingRunsHereAndNothingIsAsked() {
        try (var p = Placement.here()) {
            assertSame(Placement.HERE, p.place(QWEN, Set.of(Capability.CHAT)));
        }
        assertEquals(0, server.requests.get());
    }

    @Test void localOffRefusesWhatWouldRunHereNamingTheServer() {
        try (var p = new Placement(server.url(), null, true, false)) {
            assertEquals("qwen3-0.6b", p.place(QWEN, Set.of(Capability.CHAT)).serverName(), "what the server serves still runs");
            var e = assertThrows(IllegalArgumentException.class, () -> p.place(chat("someone/Other-GGUF", "other.gguf"), Set.of(Capability.CHAT)));
            assertEquals("other.gguf is not served by " + server.url() + ", and models here are off (FORNAX_LOCAL=off)", e.getMessage());
        }
        try (var p = new Placement(null, null, false, false)) {
            var e = assertThrows(IllegalArgumentException.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertTrue(e.getMessage().contains("FORNAX_LOCAL=off") && e.getMessage().contains("no server"), e.getMessage());
        }
    }

    @Test void anUnreachableServerIsAnErrorNamingIt() throws Exception {
        String gone;
        try (var s = new ServerSocket(0)) { gone = "http://127.0.0.1:" + s.getLocalPort(); }
        try (var p = new Placement(gone, null, true, true)) {
            var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertEquals("can't reach the server (" + gone + "); nothing ran on this computer instead", e.getMessage());
        }
    }

    /** fornax-api's client's words for a 401 are what {@link Placement#REFUSED} looks for: pinned here, against it. */
    @Test void aKeyRefusedIsSaidSoInFixedWordsAndNotTriedAgain() {
        server.key = "fxk_right";
        try (var p = new Placement(server.url(), "fxk_wrong", true, true)) {
            var e = assertThrows(Placement.ServerFailure.class, () -> p.place(QWEN, Set.of(Capability.CHAT)));
            assertEquals("the server refused the key (" + server.url() + ")", e.getMessage());
            assertFalse(e.getMessage().contains("SERVER-SAID"));
            assertEquals(1, server.requests.get(), "asked once");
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
        for (String body : List.of("{}", "[]", "{\"data\": 5}")) {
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
