package org.liberationdata.fornax.server;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.NotLoadedException;
import org.liberationdata.fornax.api.SongRequest;
import org.liberationdata.fornax.api.Track;
import org.liberationdata.fornax.api.VideoRequest;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        engines.ffmpeg(() -> "ffmpeg");   // the stand-in engine writes no mp4: an ffmpeg to say there is one
        server = FornaxServer.builder().port(0).engines(engines).apiKey(KEY).log(s -> {}).build().start();
        // the server loads the models it starts with, as fornax-api in-process doesn't: unloaded again, so that both
        // sides start alike, each such model served and not loaded, and nothing counted as loaded
        for (String m : settings.models()) engines.manage(m, LocalProvider.Action.UNLOAD);
        fake.loaded.clear();
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port()), KEY).build());
    }

    @Override LocalModels.Wording wording() { return ProviderEngines.WORDING; }

    /**
     * The server's listing says a speech model's voices as {@code "voices": [{"id", "language", "gender"}]}, leaving out
     * a language or gender the model doesn't say rather than giving it as null; and leaves out {@code voices} for a
     * model of none known.
     */
    @Test void theListingsVoicesLeaveOutWhatTheModelDoesntSay() throws Exception {
        fake.voices = f -> f.use() == org.liberationdata.fornax.api.Capability.SPEECH ? PACK : List.of();
        var http = java.net.http.HttpClient.newHttpClient();
        var reply = http.send(java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models"))
                .header("Authorization", "Bearer " + KEY).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode(), reply.body());
        java.util.Map<String, java.util.Map<String, Object>> byId = new java.util.HashMap<>();
        for (Object m : Json.list(Json.object(reply.body()).get("data"))) byId.put((String) Json.map(m).get("id"), Json.map(m));
        assertEquals(List.of(java.util.Map.of("id", "af_heart", "language", "en-US", "gender", "female"),
                java.util.Map.of("id", "bm_george", "language", "en-GB", "gender", "male"),
                java.util.Map.of("id", "Savannah"), java.util.Map.of("id", "x_only_language", "language", "en-US")),
                byId.get(SPEECH).get("voices"));
        assertFalse(byId.get(CHAT).containsKey("voices"), "none known: left out");
    }

    /**
     * On a server that loads models only when told to ({@code --load explicit}), a call of each kind on a model not
     * loaded is its 409 {@code model_not_loaded}: {@link NotLoadedException}, naming the model and what loading it takes
     * as the listing says it, and nothing is loaded for it. Chat, embeddings, transcription, images (drawn and awaited
     * alike), speech, and the kinds the server's own routes run: reranking, image edits, songs, stems and video, a
     * video's before its job is queued. (In-process, fornax-api loads a model on its first call.)
     */
    @Test void eachKindIsRefusedForAModelNotLoadedWhereModelsLoadOnlyWhenTold() throws Exception {
        onDisk(VIDEO);
        reopen(LocalRuntime.Loading.EXPLICIT);
        String reranker = reranker().toString(), separator = separator().toString(), embedder = embedder().toString();
        Image picture = Image.of(FornaxServerTest.picture("png", 64, 48));
        record Call(String model, Executable call) {}
        var calls = List.of(
                new Call(CHAT, () -> fornax.chat(CHAT).chat(List.of(Message.user("Hi")))),
                new Call(embedder, () -> fornax.embedder(embedder).embed(List.of("Hi"))),
                new Call(TRANSCRIPTION, () -> fornax.transcriber(TRANSCRIPTION).transcribe(new float[1600], 16000)),
                new Call(IMAGE, () -> fornax.imageMaker(IMAGE).generate("a kiln")),
                new Call(IMAGE, () -> {
                    try { fornax.imageMaker(IMAGE).generateAsync(ImageRequest.of("a kiln")).get(10, TimeUnit.SECONDS); }
                    catch (ExecutionException e) { throw e.getCause(); }
                }),
                new Call(SPEECH, () -> fornax.speaker(SPEECH).speak("Hi")),
                new Call(reranker, () -> fornax.reranker(reranker).rerank("q", List.of("a"))),
                new Call(EDIT, () -> fornax.imageEditor(EDIT).edit("make it blue", picture)),
                new Call(SONG, () -> fornax.songMaker(SONG).song(SongRequest.of("lo-fi").withSeconds(1))),
                new Call(separator, () -> fornax.stemSeparator(separator).separate(new Track(new float[1], new float[1], 44100))),
                new Call(ASR, () -> fornax.transcriber(ASR).transcribe(new float[16000], 16000)),
                new Call(VIDEO, () -> fornax.videoMaker(VIDEO).video(VideoRequest.of("a kiln"))));
        var listed = listed();
        for (Call c : calls) {
            var e = assertThrows(NotLoadedException.class, c.call(), c.model());
            assertEquals(c.model(), e.model(), e.getMessage());
            assertEquals(listed.get(c.model()).sizeBytes(), e.sizeBytes(), c.model() + ": the listing said the same");
            assertTrue(e.sizeBytes() > 0, c.model());
        }
        assertEquals(List.of(), fake == null ? List.of() : fake.loaded, "nothing loaded");
    }

    /**
     * A language for Qwen3-ASR is the route's 400 on {@code language}, which says why: it detects the language itself, as
     * its in-process handle refuses one (#553). Nothing is sent to the model.
     */
    @Test void aLanguageForQwen3AsrIsRefusedSayingWhy() {
        var e = assertThrows(IllegalArgumentException.class, () -> fornax.transcriber(ASR).transcribe(new float[16000], 16000, "de"));
        assertTrue(e.getMessage().contains(ASR + " detects the language itself and takes none: language is for "
                + "whisper-large-v3-turbo, whisper-base.en, lfm3-audio-asr"), e.getMessage());
        assertEquals(List.of(), fake.heard);
    }

    /**
     * A language LFM3-Audio's prompt doesn't know is the route's 400 on {@code language} (#608), naming the model and
     * those it knows, as its in-process handle refuses one. Nothing is sent to the model.
     */
    @Test void aLanguageLfm3AudioDoesNotKnowIsRefusedSayingWhy() throws Exception {
        onDisk("lfm3-audio-asr");
        var e = assertThrows(IllegalArgumentException.class,
                () -> fornax.transcriber("lfm3-audio-asr").transcribe(new float[16000], 16000, "xx"));
        assertTrue(e.getMessage().contains("lfm3-audio-asr doesn't know the language xx: it knows "), e.getMessage());
        assertEquals(List.of(), fake.heard);
    }

    @Override void closeSide() { if (server != null) server.close(); }
}
