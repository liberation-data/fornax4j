package org.liberationdata.fornax.server;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.NotLoadedException;
import org.liberationdata.fornax.api.SongRequest;
import org.liberationdata.fornax.api.Track;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /**
     * On a server that loads models only when told to ({@code --load explicit}), a call of each kind the server's own
     * routes run on a model not loaded is its 409 {@code model_not_loaded}: {@link NotLoadedException}, naming the
     * model, and nothing is loaded for it. (In-process, fornax-api loads a model on its first call.)
     */
    @Test void eachKindIsRefusedForAModelNotLoadedWhereModelsLoadOnlyWhenTold() throws Exception {
        reopen(LocalRuntime.Loading.EXPLICIT);
        String reranker = reranker().toString(), separator = separator().toString();
        Image picture = Image.of(FornaxServerTest.picture("png", 64, 48));
        Map<String, Executable> calls = new LinkedHashMap<>();
        calls.put(reranker, () -> fornax.reranker(reranker).rerank("q", List.of("a")));
        calls.put(EDIT, () -> fornax.imageEditor(EDIT).edit("make it blue", picture));
        calls.put(SONG, () -> fornax.songMaker(SONG).song(SongRequest.of("lo-fi").withSeconds(1)));
        calls.put(separator, () -> fornax.stemSeparator(separator).separate(new Track(new float[1], new float[1], 44100)));
        calls.put(ASR, () -> fornax.transcriber(ASR).transcribe(new float[16000], 16000));
        calls.forEach((id, call) -> {
            var e = assertThrows(NotLoadedException.class, call, id);
            assertEquals(id, e.model(), e.getMessage());
        });
        assertEquals(List.of(), fake == null ? List.of() : fake.loaded, "nothing loaded");
    }

    /**
     * A language for Qwen3-ASR is the route's 400 on {@code language}, which says why: it detects the language itself, as
     * its in-process handle refuses one (#553). Nothing is sent to the model.
     */
    @Test void aLanguageForQwen3AsrIsRefusedSayingWhy() {
        var e = assertThrows(IllegalArgumentException.class, () -> fornax.transcriber(ASR).transcribe(new float[16000], 16000, "de"));
        assertTrue(e.getMessage().contains(ASR + " detects the language itself and takes none: language is for a Whisper model"),
                e.getMessage());
        assertEquals(List.of(), fake.heard);
    }

    @Override void closeSide() { if (server != null) server.close(); }
}
