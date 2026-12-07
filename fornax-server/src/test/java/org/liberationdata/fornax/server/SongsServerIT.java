package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.liberationdata.fornax.Json.get;

/**
 * {@code POST /v1/audio/songs} with the real song engines: ACE-Step 1.5 turbo (acestep.cpp) and YuE2 (yue2.cpp), each
 * when its set is in the Hugging Face cache, skipped otherwise. The server's hub is offline, so nothing is downloaded;
 * it is started with ACE-Step, which loads at start, and YuE2 loads on its request. Songs are a few seconds, so each
 * takes seconds on a GPU (minutes on the CPU).
 */
class SongsServerIT {
    static final String ACE = "ace-step-turbo", YUE = "yue2";
    static final FornaxHub HUB = FornaxHub.builder().offline(true).build();
    static FornaxServer server;
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static boolean downloaded(String id) { return HUB.status(ModelCatalog.require(id)).available(); }

    /** The budget holds both song sets as the pool sizes them (#487), so loading YuE2 doesn't evict the turbo set. */
    @BeforeAll
    static void start() throws Exception {
        assumeTrue(downloaded(ACE), "ACE-Step turbo not downloaded: fornax pull " + ACE);
        server = FornaxServer.builder().port(0).hub(HUB).model(ACE).budgetBytes(32L << 30).log(s -> {}).build().start();
    }

    @AfterAll
    static void stop() { if (server != null) server.close(); }

    private static HttpResponse<String> song(String json) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/songs"))
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The song in a reply: a 48 kHz stereo WAV of the reply's duration, with sound in it, and the seed asked for. */
    private static Audio heard(HttpResponse<String> r, String model, long seed, int seconds) throws Exception {
        assertEquals(200, r.statusCode(), r.body());
        Object j = org.liberationdata.fornax.Json.parse(r.body());
        assertEquals(model, get(j, "model"));
        assertEquals("wav", get(j, "response_format"));
        assertEquals(48000L, get(j, "sample_rate"));
        assertEquals(2L, get(j, "channels"));
        assertEquals(seed, get(j, "seed"));
        Audio song = Audio.readWav(Base64.getDecoder().decode((String) get(j, "audio")));
        assertEquals(48000, song.sampleRate());
        assertEquals(song.seconds(), ((Number) get(j, "duration")).doubleValue(), 1e-6);
        assertEquals(seconds, song.seconds(), 1.0, "about the length asked for");
        double sum = 0;
        for (float s : song.left()) sum += s * (double) s;
        assertTrue(Math.sqrt(sum / song.left().length) > 1e-3, "not silence");
        return song;
    }

    /** ACE-Step turbo without lyrics makes an instrumental of the length asked, with the seed given back. */
    @Test void aceStepMakesASong() throws Exception {
        heard(song("{\"model\": \"" + ACE + "\", \"prompt\": \"upbeat acoustic folk, guitar and fiddle\", \"duration\": 10,"
                + " \"seed\": 42}"), ACE, 42, 10);
    }

    /** YuE2, loaded on its request beside ACE-Step, sings the lyrics it is given. */
    @Test void yue2MakesASong() throws Exception {
        assumeTrue(downloaded(YUE), "YuE2 not downloaded: fornax pull " + YUE);
        heard(song("{\"model\": \"" + YUE + "\", \"prompt\": \"pop, female vocal, piano\", \"lyrics\": \"[verse]\\nHello there\\n\","
                + " \"duration\": 6, \"seed\": 7}"), YUE, 7, 6);
    }

    /** Listed as a song model, loaded at start; the chat route refuses it, and the songs route a chat model. */
    @Test void itIsASongModel() throws Exception {
        var list = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        Object listed = ((List<?>) get(org.liberationdata.fornax.Json.parse(list.body()), "data")).stream()
                .filter(m -> ACE.equals(get(m, "id"))).findFirst().orElseThrow();
        assertEquals(List.of("song"), get(listed, "capabilities"));
        assertEquals("song", get(listed, "kind"));
        assertEquals(true, get(listed, "loaded"));
        var chat = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"" + ACE + "\", \"messages\": [{\"role\": \"user\", "
                        + "\"content\": \"Hi\"}]}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, chat.statusCode(), chat.body());
        assertEquals("model", get(org.liberationdata.fornax.Json.parse(chat.body()), "error", "param"));
        var notASong = song("{\"model\": \"qwen3-4b\", \"prompt\": \"folk\"}");
        assertEquals(400, notASong.statusCode(), notASong.body());
        assertEquals("model", get(org.liberationdata.fornax.Json.parse(notASong.body()), "error", "param"));
    }
}
