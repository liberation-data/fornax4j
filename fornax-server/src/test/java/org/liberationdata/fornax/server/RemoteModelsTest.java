package org.liberationdata.fornax.server;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.net.URI;
import java.util.List;

/**
 * {@link ModelsContract} on a Fornax4j Server in this process, over its own engines and pool, through fornax-api's
 * client with the server's key: its model routes, and its errors as fornax-api's exceptions. The server has no data
 * directory, so it saves no pins and its {@code pinned} is the pool's alone, as in-process; a saved pin, pinned while
 * not loaded, is a server's own ({@code ModelRoutesTest}).
 */
class RemoteModelsTest extends ModelsContract {
    static final String KEY = "the-key";
    private FornaxServer server;

    @Override Fornax open(LocalRuntime.Settings settings, MemoryReader machine) throws Exception {
        LocalProvider.Factory factory = (config, shared) -> {
            var f = new ProviderEnginesTest.Fake(shared);
            made(f);
            return f;
        };
        var engines = new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory), machine);
        server = FornaxServer.builder().port(0).engines(engines).apiKey(KEY).log(s -> {}).build().start();
        // the server loads the models it starts with, as fornax-api in-process doesn't: unloaded again, so that both
        // sides start alike, each such model served and not loaded, and nothing counted as loaded
        for (String m : settings.models()) engines.manage(m, LocalProvider.Action.UNLOAD);
        fake.loaded.clear();
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port()), KEY).build());
    }

    @Override LocalModels.Wording wording() { return ProviderEngines.WORDING; }

    @Override void closeSide() { if (server != null) server.close(); }
}
