package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.plugin.PluginContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A server given stand-in models ({@link FornaxServer.Builder#standIn}), as a plugin's integration test runs one: its
 * plugin, built and loaded as {@link PluginsTest}'s are, gets the stand-ins through {@code ctx.fornax()}; the server's
 * own routes serve none; no engine is made; and the stand-ins are left open, as the caller's.
 */
class StandInsTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    /** What the plugin tells: in the system properties under {@link #key}. */
    final List<String> events = new CopyOnWriteArrayList<>();
    final String key = "fornax.test.plugin." + UUID.randomUUID();
    final HttpClient http = HttpClient.newHttpClient();
    final Ears ears = new Ears("ears");
    final Voice voice = new Voice("voice");
    FornaxServer server;

    StandInsTest() { System.getProperties().put(key, events); }

    @AfterEach void stop() {
        if (server != null) server.close();
        System.getProperties().remove(key);
        System.getProperties().remove(key + ".context");
    }

    /** A transcriber that hears what it is told to, and says whether it was closed. */
    static final class Ears implements Transcriber, AutoCloseable {
        final String id;
        volatile boolean closed;

        Ears(String id) { this.id = id; }

        @Override public String id() { return id; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            return new Transcription("heard " + samples.length + " at " + sampleRate, language == null ? "en" : language);
        }

        @Override public void close() { closed = true; }
    }

    /** A speaker whose speech is a sample per character. */
    static final class Voice implements Speaker {
        final String id;

        Voice(String id) { this.id = id; }

        @Override public String id() { return id; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }

        @Override public Speech speak(String text, String voice, float speed) { return new Speech(new float[text.length()], 24_000); }
    }

    FornaxServer.Builder builder() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        return FornaxServer.builder().port(0).log(logged::add).plugins(PluginJars.file(dir, PluginJars.entry("echo", jar, key)));
    }

    PluginContext context() { return (PluginContext) System.getProperties().get(key + ".context"); }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test void aPluginGetsTheStandInsThroughItsFornax() throws Exception {
        server = builder().standIn(ears).standIn(voice).build().start();
        // the plugin's own start listed them through its Fornax
        assertTrue(events.contains("models [ears, voice]"), events.toString());
        Fornax fornax = context().fornax();
        assertSame(ears, fornax.transcriber("ears"));
        assertSame(voice, fornax.speaker("voice"));
        assertEquals("heard 3 at 16000", fornax.transcriber("ears").transcribe(new float[3], 16_000).text());
        assertEquals(5, fornax.speaker("voice").speak("hello").samples().length);
        assertEquals(List.of(new ModelInfo("ears", Set.of(Capability.TRANSCRIPTION), ModelInfo.State.LOADED, 0, -1, -1, false),
                new ModelInfo("voice", Set.of(Capability.SPEECH), ModelInfo.State.LOADED, 0, -1, -1, false)), fornax.models());
        assertEquals(List.of("voice"), fornax.models(Capability.SPEECH).stream().map(ModelInfo::id).toList());
        // typed by the traits each lists: the transcriber doesn't speak
        assertThrows(org.fornax4j.api.UnsupportedCapabilityException.class, () -> fornax.speaker("ears"));
        assertThrows(org.fornax4j.api.UnknownModelException.class, () -> fornax.transcriber("missing"));
        // always ready: a load or pin changes nothing, and says so
        assertEquals(ModelInfo.State.LOADED, fornax.pin("ears").state());
    }

    /** The app the server runs in gets them too, through the server's own Fornax, which its close ends. */
    @Test void theServersOwnFornaxGivesTheStandIns() throws Exception {
        server = builder().standIn(ears).build().start();
        Fornax hosted = server.fornax();
        assertSame(ears, hosted.transcriber("ears"));
        server.close();
        assertThrows(IllegalStateException.class, hosted::models);
        assertFalse(ears.closed, "the caller's");
    }

    @Test void aTraitNoStandInHasIsRefusedAsTheServerRefusesIt() throws Exception {
        server = builder().standIn(ears).build().start();
        Fornax fornax = context().fornax();
        // as on a server with every engine: the model hasn't the trait, or there is no such model; not "add a module"
        var e = assertThrows(org.fornax4j.api.UnsupportedCapabilityException.class, () -> fornax.chat("ears"));
        assertTrue(e.getMessage().contains("ears"), e.getMessage());
        assertThrows(org.fornax4j.api.UnknownModelException.class, () -> fornax.chat("missing"));
    }

    @Test void aLoadOrPinWithAContextSizeChangesNothingToo() throws Exception {
        server = builder().standIn(ears).build().start();
        Fornax fornax = context().fornax();
        assertEquals(ModelInfo.State.LOADED, fornax.load("ears", 4096).state());
        assertEquals(ModelInfo.State.LOADED, fornax.pin("ears", 4096).state());
    }

    @Test void anUnloadOrUnpinChangesNothingAndAnUnknownIdIsRefused() throws Exception {
        server = builder().standIn(ears).build().start();
        Fornax fornax = context().fornax();
        assertEquals(ModelInfo.State.LOADED, fornax.unload("ears").state());
        assertEquals(ModelInfo.State.LOADED, fornax.unpin("ears").state());
        assertSame(ears, fornax.transcriber("ears"));
        assertThrows(org.fornax4j.api.UnknownModelException.class, () -> fornax.load("missing"));
    }

    @Test void theServersOwnRoutesServeNoStandIn() throws Exception {
        server = builder().standIn(ears).build().start();
        var listed = get("/v1/models");
        assertEquals(200, listed.statusCode());
        assertEquals(List.of(), org.fornax4j.Json.get(org.fornax4j.Json.parse(listed.body()), "data"));
        assertEquals(404, get("/v1/models/ears").statusCode());
    }

    @Test void aServerWithStandInsMakesNoEngine() throws Exception {
        server = builder().standIn(ears).build().start();
        // no ProviderEngines, so no model pool and no engine library: nothing native
        assertInstanceOf(NoEngines.class, server.engines());
        var health = get("/health");
        assertEquals(200, health.statusCode());
        assertEquals(List.of(), org.fornax4j.Json.get(org.fornax4j.Json.parse(health.body()), "devices"));
    }

    @Test void itStartsAndStopsLeavingTheStandInsOpen() throws Exception {
        server = builder().standIn(ears).standIn(voice).build().start();
        Fornax fornax = context().fornax();
        server.close();
        assertTrue(events.contains("stop echo"), events.toString());
        assertFalse(ears.closed, "the stand-in is the caller's to close");
        assertThrows(IllegalStateException.class, fornax::models);   // the plugin's Fornax ends with it
        assertEquals("heard 2 at 8000", ears.transcribe(new float[2], 8_000).text());
    }

    @Test void twoStandInsWithOneIdAreRefusedAtBuild() {
        var b = FornaxServer.builder().port(0).log(logged::add).standIn(ears).standIn(new Ears("ears"));
        var e = assertThrows(IllegalArgumentException.class, b::build);
        assertTrue(e.getMessage().contains("two stand-ins have the id ears"), e.getMessage());
    }

    @Test void aNullStandInIsRefusedAtOnce() {
        var b = FornaxServer.builder().port(0).log(logged::add).standIn(ears);
        var e = assertThrows(NullPointerException.class, () -> b.standIn(null));
        assertEquals("model", e.getMessage());
    }

    @Test void aStandInWithoutCapabilitiesIsRefusedAtBuild() {
        Model traitless = new Model() {
            @Override public String id() { return "traitless"; }

            @Override public Set<Capability> capabilities() { return null; }
        };
        var e = assertThrows(IllegalArgumentException.class, FornaxServer.builder().port(0).log(logged::add).standIn(traitless)::build);
        assertTrue(e.getMessage().contains("traitless"), e.getMessage());
    }

    @Test void aStandInWithoutAnIdIsRefusedAtBuild() {
        Model nameless = new Model() {
            @Override public String id() { return null; }

            @Override public Set<Capability> capabilities() { return Set.of(); }
        };
        assertThrows(IllegalArgumentException.class, FornaxServer.builder().port(0).log(logged::add).standIn(nameless)::build);
    }

    @Test void standInsWithModelsOfTheServersOwnAreRefusedAtBuild() {
        var b = FornaxServer.builder().port(0).log(logged::add).standIn(ears).model("qwen3-4b");
        var e = assertThrows(IllegalArgumentException.class, b::build);
        assertTrue(e.getMessage().contains("[qwen3-4b]"), e.getMessage());
    }

    /** Rules need the server's own engines: the refusal says where a plugin's test finds engines that do. */
    @Test void standInsWithAnAllowedModelsFileAreRefusedNamingTestEngines() throws Exception {
        Path allowed = java.nio.file.Files.writeString(dir.resolve("allowed.txt"), "qwen3-0.6b\n");
        java.nio.file.Files.setPosixFilePermissions(allowed, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        var b = FornaxServer.builder().port(0).log(logged::add).standIn(ears).allowedModels(allowed);
        var e = assertThrows(IllegalArgumentException.class, b::build);
        assertTrue(e.getMessage().contains("needs the server's own engines"), e.getMessage());
        assertTrue(e.getMessage().contains("TestEngines"), e.getMessage());
    }

    @Test void standInsNeedNoJitLlmRuntime() throws Exception {
        String sdk = System.getProperty("fornax.tornadovm.home");
        System.setProperty("fornax.tornadovm.home", dir.resolve("no-sdk").toString());
        try {
            // nothing runs on jitllm, so its missing SDK is no matter
            server = builder().standIn(ears).languageEngine(FornaxServer.LanguageEngine.JITLLM).build().start();
            assertInstanceOf(NoEngines.class, server.engines());
        } finally {
            if (sdk == null) System.clearProperty("fornax.tornadovm.home"); else System.setProperty("fornax.tornadovm.home", sdk);
        }
    }
}
