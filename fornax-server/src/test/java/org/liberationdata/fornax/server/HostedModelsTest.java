package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ModelsContract} through a Fornax4j Server's own {@link FornaxServer#fornax()}, as an app that runs the server
 * inside itself uses it: the server's engines and pool, in-process, no HTTP. Its refusals read as the server's, whose
 * providers they are. The server is started as {@link RemoteModelsTest}'s is, its models unloaded again so that every
 * side starts alike.
 */
class HostedModelsTest extends ModelsContract {
    private FornaxServer server;
    private ProviderEngines engines;
    private LocalRuntime.Settings settings;
    private MemoryReader machine;

    @Override Fornax open(LocalRuntime.Settings settings, MemoryReader machine) throws Exception {
        this.settings = settings;
        this.machine = machine;
        engines = engines();
        engines.ffmpeg(() -> "ffmpeg");   // the stand-in engine writes no mp4: an ffmpeg to say there is one
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).build().start();
        for (String m : settings.models()) engines.manage(m, LocalProvider.Action.UNLOAD);
        fake.loaded.clear();
        return server.fornax();
    }

    /** Its own engines over the stand-in provider, made with the side's settings, as {@link #fake}. */
    private ProviderEngines engines() {
        LocalProvider.Factory factory = (config, shared) -> {
            var f = new ProviderEnginesTest.Fake(shared);
            made(f);
            return f;
        };
        return new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory), machine);
    }

    @Override LocalModels.Wording wording() { return ProviderEngines.WORDING; }

    @Override void closeSide() {
        if (server != null) server.close();
        server = null;
    }

    /** The same one each time; what it loads, the server's routes and its pool see, as one pool. */
    @Test void itIsTheServersPool() throws Exception {
        assertSame(server.fornax(), server.fornax());
        fornax.load(CHAT);
        assertEquals(List.of("CHAT:" + CHAT), fake.loaded);   // through the server's own provider
        var reply = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + server.port() + "/v1/models")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode(), reply.body());
        for (Object m : Json.list(Json.object(reply.body()).get("data")))
            if (CHAT.equals(Json.map(m).get("id"))) assertEquals(true, Json.map(m).get("loaded"), reply.body());
    }

    /** Its close does nothing, the server's ends it: a call throws then. */
    @Test void theServersCloseEndsIt() {
        Fornax hosted = server.fornax();
        hosted.load(CHAT);
        hosted.close();
        assertEquals(List.of(CHAT), hosted.models().stream().filter(m -> m.state() == ModelInfo.State.LOADED).map(ModelInfo::id).toList());
        server.close();
        var e = assertThrows(IllegalStateException.class, hosted::models);
        assertTrue(e.getMessage().contains("closed"), e.getMessage());
    }

    /** There from the build: a server never started loads through it, and its close (which starts it to stop it) ends it. */
    @Test void aServerNeverStartedEndsItAsItCloses() throws Exception {
        closeSide();
        FornaxServer built = FornaxServer.builder().port(0).engines(engines()).log(s -> {}).build();
        try {
            Fornax hosted = built.fornax();
            hosted.load(CHAT);
            assertEquals(List.of("CHAT:" + CHAT), fake.loaded);
        } finally {
            built.close();
        }
        assertThrows(IllegalStateException.class, () -> built.fornax().models());
    }
}
