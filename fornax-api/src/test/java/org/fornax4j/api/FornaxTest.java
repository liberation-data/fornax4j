package org.fornax4j.api;

import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.SpeechStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.spi.LocalProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-api against a stand-in Fornax4j Server (its routes' shapes), and with a stand-in local provider. */
class FornaxTest {

    HttpServer server;
    URI url;
    final Map<String, String> seen = new ConcurrentHashMap<>();   // path -> request body, and auth -> its header
    final CountDownLatch slowArrived = new CountDownLatch(1), slowAborted = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/", this::handle);
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() { server.stop(0); ((ExecutorService) server.getExecutor()).shutdownNow(); }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        byte[] in = ex.getRequestBody().readAllBytes();
        seen.put(path, new String(in, StandardCharsets.ISO_8859_1));
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null) seen.put("auth", auth);
        if ("Bearer wrong".equals(auth)) { send(ex, 401, "{\"error\":{\"message\":\"no such key\",\"type\":\"invalid_request_error\"}}"); return; }
        if ("Bearer barred".equals(auth)) { send(ex, 403, "<html>a proxy's page: no such key</html>"); return; }
        // a server that fails every call in its own words, a proxy's page for a bad gateway, and a success that isn't JSON
        if ("Bearer failing".equals(auth)) { send(ex, 500, FAILING); return; }
        if ("Bearer proxied".equals(auth)) { send(ex, 502, "<html>a proxy's page: bad gateway</html>"); return; }
        if ("Bearer garbling".equals(auth)) {
            send(ex, 200, path.equals("/v1/chat/completions") && seen.get(path).contains("\"stream\":true") ? "data: <html>\n\n" : "<html>");
            return;
        }
        // a failed model, as Fornax4j Server answers for one: a 503, code model_failed (in a JSON body or a form field)
        if (!path.startsWith("/v1/models") && seen.get(path).contains("gpu-")) {
            String message = seen.get(path).contains("gpu-lost")
                    ? ModelFailedException.DEVICE_LOST : ModelFailedException.FAILED;
            // a stream refused before it starts is refused with its status too, as an image stream's is
            if (!seen.get(path).contains("\"stream\":true") || path.startsWith("/v1/images")) {
                send(ex, 503, "{\"error\":{\"message\":\"" + message + "\",\"type\":\"server_error\",\"param\":null,"
                        + "\"code\":\"model_failed\"}}");
                return;
            }
        }
        switch (path) {
            case "/v1/models" -> send(ex, 200, "{\"object\":\"list\",\"data\":[" + CHAT + "," + EMBED + "," + WHISPER + ","
                    + "{\"id\":\"future\",\"capabilities\":[\"telepathy\"]}]}");
            case "/v1/models/qwen3-4b" -> send(ex, 200, CHAT);
            case "/v1/models/qwen3-embedding-0.6b" -> send(ex, 200, EMBED);
            case "/v1/models/whisper-base.en" -> send(ex, 200, WHISPER);
            case "/v1/models/org/name:TAG" -> send(ex, 200, "{\"id\":\"org/name:TAG\",\"capabilities\":[\"chat\"]}");
            case "/v1/models/gone" -> send(ex, 200, "{\"id\":\"gone\",\"capabilities\":[\"chat\"]}");
            case "/v1/models/gpu-failed", "/v1/models/gpu-lost" -> send(ex, 200, "{\"id\":\"" + path.substring(11)
                    + "\",\"capabilities\":[\"chat\",\"embedding\",\"transcription\",\"image\",\"speech\"]}");
            case "/v1/models/slow" -> send(ex, 200, "{\"id\":\"slow\",\"capabilities\":[\"chat\",\"image\"]}");
            case "/v1/models/midstream", "/v1/models/badmid", "/v1/models/cut" ->
                    send(ex, 200, "{\"id\":\"" + path.substring(11) + "\",\"capabilities\":[\"chat\"]}");
            case "/v1/models/flux2-klein", "/v1/models/refused", "/v1/models/garbled-image", "/v1/models/url-image",
                 "/v1/models/bad-base64", "/v1/models/no-images", "/v1/models/not-an-object", "/v1/models/images-not-a-list",
                 "/v1/models/short-images", "/v1/models/extra-images", "/v1/models/bad-revised", "/v1/models/old-server",
                 "/v1/models/image-midstream", "/v1/models/image-cut", "/v1/models/busy-image" ->
                    send(ex, 200, "{\"id\":\"" + path.substring(11) + "\",\"capabilities\":[\"image\",\"speech\"]}");
            case "/v1/models/kokoro" -> send(ex, 200, "{\"id\":\"kokoro\",\"capabilities\":[\"speech\"]}");
            case "/v1/models/editor" -> send(ex, 200, "{\"id\":\"editor\",\"capabilities\":[\"image_edit\"]}");
            case "/v1/images/edits" -> {
                String png = "{\"b64_json\":\"" + java.util.Base64.getEncoder().encodeToString(png(32, 16)) + "\""
                        + (seen.get(path).contains("name=\"upsample\"\r\n\r\ntrue\r\n") ? ",\"revised_prompt\":\"upsampled\"" : "")
                        + "}";
                if (seen.get(path).contains("name=\"stream\"\r\n\r\ntrue\r\n")) imageStream(ex, "image_edit", List.of(png), "");
                else send(ex, 200, "{\"created\":1,\"data\":[" + png + "],\"output_format\":\"png\",\"size\":\"32x16\"}");
            }
            case "/v1/models/ltx-2.5-distilled" -> send(ex, 200, "{\"id\":\"ltx-2.5-distilled\",\"capabilities\":[\"video\"]}");
            case "/v1/models/broken" -> send(ex, 500, "oops");
            case "/v1/models/garbled" -> send(ex, 200, "<html>");
            case "/v1/chat/completions" -> {
                if (seen.get(path).contains("\"model\":\"slow\"")) slow(ex);
                else if (seen.get(path).contains("\"model\":\"gone\"")) send(ex, 404, "{\"error\":{\"message\":\"no model gone here\"}}");
                else if (seen.get(path).contains("\"stream\":true")) stream(ex, seen.get(path));
                else send(ex, 200, "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Rayleigh \\u00e9\"},"
                    + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}");
            }
            case "/v1/embeddings" -> send(ex, 200, "{\"data\":[{\"index\":1,\"embedding\":[0,1]},{\"index\":0,\"embedding\":[1,0.5]}],"
                    + "\"usage\":{\"prompt_tokens\":4}}");
            case "/v1/audio/transcriptions" -> {
                String body = seen.get(path);
                if (body.contains("name=\"model\"\r\n\r\nwhisper-slow\r\n")) slow(ex);
                else if (body.contains("whisper-nodone")) {   // a stream with no transcript.text.done before [DONE]
                    byte[] b = "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, b.length);
                    try (var out = ex.getResponseBody()) { out.write(b); }
                }
                // as Fornax4j Server streams one when asked; as an older server, which ignores stream, answers otherwise
                else if (body.contains("name=\"stream\"\r\n\r\ntrue\r\n") && !body.contains("whisper-old"))
                    transcriptionStream(ex, body.contains("whisper-midstream")
                            ? "data: {\"error\":{\"message\":\"out of memory\",\"type\":\"server_error\"}}\n\n" : "");
                else send(ex, 200, "{\"task\":\"transcribe\",\"text\":\" hello \",\"language\":\"english\"}");
            }
            case "/v1/models/whisper-old", "/v1/models/whisper-slow", "/v1/models/whisper-midstream",
                 "/v1/models/whisper-nodone" ->
                    send(ex, 200, "{\"id\":\"" + path.substring(11) + "\",\"capabilities\":[\"transcription\"]}");
            case "/v1/images/generations" -> {
                String body = seen.get(path);
                if (body.contains("\"model\":\"slow\"")) slow(ex);
                else if (body.contains("\"model\":\"refused\"")) send(ex, 400, REFUSED);
                else if (body.contains("\"model\":\"busy-image\"")) {   // a server (or a proxy) with no room now
                    ex.getResponseHeaders().set("Retry-After", "7");
                    send(ex, 429, "{\"error\":{\"message\":\"busy\",\"type\":\"rate_limit_error\",\"code\":\"busy\"}}");
                }
                else if (body.contains("\"model\":\"garbled-image\"")) send(ex, 200, "{\"data\":[{\"b64_json\":\"aGVsbG8=\"}]}");
                else if (body.contains("\"model\":\"url-image\"")) send(ex, 200, "{\"data\":[{\"url\":\"https://x/1.png\"}]}");
                else if (body.contains("\"model\":\"bad-base64\"")) send(ex, 200, "{\"data\":[{\"b64_json\":\"not base64!\"}]}");
                else if (body.contains("\"model\":\"no-images\"")) send(ex, 200, "{\"created\":1}");
                else if (body.contains("\"model\":\"not-an-object\"")) send(ex, 200, "[]");
                else {   // as Fornax4j Server answers: the n images asked for, each a PNG, b64_json (short or extra: one fewer or more)
                    // an upsampled request's images say what was drawn, as revised_prompt
                    String revised = body.contains("\"model\":\"bad-revised\"") ? ",\"revised_prompt\":5"
                            : body.contains("\"upsample\":true") ? ",\"revised_prompt\":\"upsampled \\u00e9\"" : "";
                    String png = "{\"b64_json\":\"" + java.util.Base64.getEncoder().encodeToString(png(32, 16)) + "\"" + revised + "}";
                    if (body.contains("\"model\":\"images-not-a-list\"")) { send(ex, 200, "{\"data\":" + png + "}"); return; }
                    int n = ((Number) Json.map(Json.parse(body)).get("n")).intValue();
                    n += body.contains("\"model\":\"short-images\"") ? -1 : body.contains("\"model\":\"extra-images\"") ? 1 : 0;
                    // as Fornax4j Server streams them when asked; as an older server, which ignores stream, answers otherwise
                    if (body.contains("\"stream\":true") && !body.contains("\"model\":\"old-server\"")) {
                        String end = body.contains("\"model\":\"image-midstream\"")
                                ? "data: {\"error\":{\"message\":\"out of memory\",\"type\":\"server_error\"}}\n\n"
                                : body.contains("\"model\":\"image-cut\"") ? null : "";
                        imageStream(ex, "image_generation", java.util.Collections.nCopies(n, png), end);
                        return;
                    }
                    send(ex, 200, "{\"created\":1,\"data\":[" + String.join(",", java.util.Collections.nCopies(n, png)) + "],"
                            + "\"output_format\":\"png\",\"size\":\"32x16\"}");
                }
            }
            case "/v1/audio/speech" -> {
                if (seen.get(path).contains("\"model\":\"refused\"")) { send(ex, 400, REFUSED); return; }
                if (seen.get(path).contains("\"model\":\"garbled-image\"")) { send(ex, 200, "<html>"); return; }
                if (seen.get(path).contains("\"model\":\"no-images\"")) {   // a speech stream that doesn't say its rate
                    byte[] sse = "data: {\"type\":\"speech.audio.done\"}\n\n".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, sse.length);
                    try (var out = ex.getResponseBody()) { out.write(sse); }
                    return;
                }
                // as Fornax4j Server sends speech: a stereo 16-bit WAV, the same samples on both sides
                byte[] wav = org.fornax4j.api.internal.Wav.write(24000, new float[] {0, 0.5f, -1}, new float[] {0, 0.5f, -1});
                ex.getResponseHeaders().set("Content-Type", "audio/wav");
                ex.sendResponseHeaders(200, wav.length);
                try (var out = ex.getResponseBody()) { out.write(wav); }
            }
            default -> send(ex, 404, "{\"error\":{\"message\":\"no model nope here (GET /v1/models lists them)\",\"code\":\"model_not_found\"}}");
        }
    }

    /** An answer that never comes: it writes until the client hangs up, as the server's generation stops then. */
    private void slow(HttpExchange ex) throws IOException {
        slowArrived.countDown();
        ex.sendResponseHeaders(200, 0);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (var out = ex.getResponseBody()) {
            while (System.nanoTime() < until) {
                out.write(' ');
                out.flush();
                Thread.sleep(20);
            }
        } catch (IOException hungUp) {
            slowAborted.countDown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A streamed chat as Fornax4j Server sends one (FornaxServer.stream), or one that fails part-way, by model. */
    private static void stream(HttpExchange ex, String request) throws IOException {
        String chunk = "data: {\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":%s,\"finish_reason\":%s}]}\n\n";
        StringBuilder b = new StringBuilder(": keep-alive\n\n");
        b.append(chunk.formatted("{\"role\":\"assistant\",\"content\":\"\"}", "null"));
        b.append(chunk.formatted("{\"content\":\"Rayleigh \"}", "null"));
        if (request.contains("\"model\":\"midstream\""))
            b.append("data: {\"error\":{\"message\":\"out of memory\",\"type\":\"server_error\",\"param\":null,\"code\":null}}\n\n");
        else if (request.contains("\"model\":\"gpu-failed\""))
            b.append("data: {\"error\":{\"message\":\"" + ModelFailedException.FAILED
                    + "\",\"type\":\"server_error\",\"param\":null,\"code\":\"model_failed\"}}\n\n");
        else if (request.contains("\"model\":\"badmid\""))
            b.append("data: {\"error\":{\"message\":\"bad schema\",\"type\":\"invalid_request_error\"}}\n\n");
        if (!request.contains("\"model\":\"cut\"") && !request.contains("\"model\":\"gpu-failed\"")) {
            b.append(chunk.formatted("{\"content\":\"\\u00e9\"}", "null"));
            b.append(chunk.formatted("{}", "\"stop\""));
            b.append("data: {\"object\":\"chat.completion.chunk\",\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,"
                    + "\"total_tokens\":15}}\n\n");
            b.append("data: [DONE]\n\n");
        }
        byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, bytes.length);
        try (var out = ex.getResponseBody()) { out.write(bytes); }
    }

    static final String FAILING = "{\"error\":{\"message\":\"the disk is on fire\",\"type\":\"server_error\","
            + "\"code\":\"disk_fire\"}}";

    static final String REFUSED = "{\"error\":{\"message\":\"kokoro has no voice x; its voices: af_heart\","
            + "\"type\":\"invalid_request_error\",\"param\":\"voice\"}}";

    /** A PNG's signature and header (IHDR), all a client reads of one for its size. */
    static byte[] png(int width, int height) {
        return ByteBuffer.allocate(33).putLong(0x89504E470D0A1A0AL).putInt(13).putInt(0x49484452).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 6).put((byte) 0).put((byte) 0).put((byte) 0).putInt(0).array();
    }

    static final String CHAT = "{\"id\":\"qwen3-4b\",\"object\":\"model\",\"capabilities\":[\"chat\"]}";
    static final String EMBED = "{\"id\":\"qwen3-embedding-0.6b\",\"capabilities\":[\"embedding\"]}";
    static final String WHISPER = "{\"id\":\"whisper-base.en\",\"capabilities\":[\"transcription\"]}";

    /**
     * Images as Fornax4j Server streams them: a progress comment for each (and one that isn't progress, a keep-alive, and
     * one that doesn't read), an event of another type, which is passed over, each image as {@code <type>.completed},
     * then {@code end} (an error event, say) and [DONE]; or no [DONE] where {@code end} is null, a stream cut short.
     */
    private static void imageStream(HttpExchange ex, String type, List<String> pngs, String end) throws IOException {
        StringBuilder b = new StringBuilder(": keep-alive\n\n: fornax progress {not json}\n\n");
        for (int i = 1; i <= pngs.size(); i++)
            b.append(": fornax progress {\"progress\":").append(i).append(",\"total\":").append(pngs.size())
                    .append(",\"message\":\"Image ").append(i).append(" of ").append(pngs.size()).append("\"}\n\n");
        b.append("data: {\"type\":\"").append(type).append(".partial_image\",\"b64_json\":\"\"}\n\n");
        for (String png : pngs)
            b.append("data: {\"type\":\"").append(type).append(".completed\",").append(png.substring(1)).append("\n\n");
        if (end != null) b.append(end).append("data: [DONE]\n\n");
        byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, bytes.length);
        try (var out = ex.getResponseBody()) { out.write(bytes); }
    }

    /**
     * A transcription as Fornax4j Server streams one: a keep-alive, the seconds heard as progress comments, an event of
     * another type, which is passed over, then {@code end} (an error event, say), the transcript.text.done event with
     * verbose_json's fields, and [DONE].
     */
    private static void transcriptionStream(HttpExchange ex, String end) throws IOException {
        String b = ": keep-alive\n\n"
                + ": fornax progress {\"progress\":0,\"total\":2,\"message\":\"Loading the model\"}\n\n"
                + ": fornax progress {\"progress\":1,\"total\":2,\"message\":\"1 s of 2 s\",\"remaining\":1.5}\n\n"
                + "data: {\"type\":\"transcript.text.delta\",\"delta\":\"hel\"}\n\n" + end
                + "data: {\"type\":\"transcript.text.done\",\"task\":\"transcribe\",\"language\":\"english\","
                + "\"duration\":2,\"text\":\" hello \",\"words\":[{\"word\":\"hello\",\"start\":0.5,\"end\":1}]}\n\n"
                + "data: [DONE]\n\n";
        byte[] bytes = b.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, bytes.length);
        try (var out = ex.getResponseBody()) { out.write(bytes); }
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    private Fornax remote() { return Fornax.open(FornaxConfig.builder().server(url, "k1").build()); }

    @Test
    void chatsOnAServer() throws Exception {
        try (Fornax fornax = remote()) {
            Chat chat = fornax.chat("qwen3-4b");
            Reply r = chat.chat(List.of(Message.system("Be brief."), Message.user("Why is the sky blue?")));
            assertEquals(new Reply("Rayleigh \u00e9", "stop", 12, 3), r);
            assertEquals(r, chat.chatAsync(List.of(Message.user("again"))).get(10, TimeUnit.SECONDS), "streamed, and put together");
            var body = Json.map(Json.parse(seen.get("/v1/chat/completions")));
            assertEquals("qwen3-4b", body.get("model"));
            assertEquals(true, body.get("stream"));
            assertEquals(Map.of("include_usage", true), body.get("stream_options"));
            assertEquals(Map.of("role", "user", "content", "again"), Json.list(body.get("messages")).getFirst());
            assertEquals("Bearer k1", seen.get("auth"));
        }
    }

    @Test
    void cancellingAChatHangsUpOnTheServer() throws Exception {
        try (Fornax fornax = remote()) {
            var answer = fornax.chat("slow").chatAsync(List.of(Message.user("take your time")));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
            assertTrue(answer.cancel(true));
            assertTrue(answer.isCancelled());
            assertThrows(CancellationException.class, answer::join);
            assertTrue(slowAborted.await(10, TimeUnit.SECONDS), "the request went on after the future was cancelled");
        }
    }

    @Test
    void anAsyncChatsErrorsAreTheSyncOnes() {
        try (Fornax fornax = remote()) {
            var status = assertThrows(ExecutionException.class, () -> fornax.chat("gone").chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, status.getCause());
            assertEquals("no model gone here", status.getCause().getMessage());
            var server = assertThrows(ExecutionException.class,
                    () -> fornax.chat("midstream").chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            var failed = assertInstanceOf(ServerFailedException.class, server.getCause(), "an error event mid-stream");
            assertEquals(url + "/v1: out of memory", failed.getMessage());
            var request = assertThrows(ExecutionException.class,
                    () -> fornax.chat("badmid").chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, request.getCause());
            assertEquals("bad schema", request.getCause().getMessage());
        }
    }

    /**
     * A model that failed on the server is fornax-api's ModelFailedException, with the server's message as it is (the
     * in-process one: no base before it), for every call: a 503 for chat, embeddings and transcription, and an error
     * event mid-stream for an async chat.
     */
    @Test
    void aModelThatFailedOnTheServerIsAModelFailedException() {
        try (Fornax fornax = remote()) {
            Model m = fornax.open("gpu-failed");
            List<Message> hi = List.of(Message.user("hi"));
            List<Throwable> all = List.of(
                    assertThrows(ModelFailedException.class, () -> m.as(Chat.class).chat(hi)),
                    assertThrows(ExecutionException.class,
                            () -> m.as(Chat.class).chatAsync(hi).get(10, TimeUnit.SECONDS)).getCause(),
                    assertThrows(ModelFailedException.class, () -> m.as(Embedder.class).embed(List.of("a"))),
                    assertThrows(ModelFailedException.class,
                            () -> m.as(Transcriber.class).transcribe(new float[16000], 16000)));
            for (Throwable e : all) {
                assertInstanceOf(ModelFailedException.class, e);
                assertEquals(ModelFailedException.FAILED, e.getMessage());
                assertFalse(((ModelFailedException) e).deviceLost());
            }
            var lost = assertThrows(ModelFailedException.class, () -> fornax.open("gpu-lost").as(Chat.class).chat(hi));
            assertEquals(ModelFailedException.DEVICE_LOST, lost.getMessage());
            assertTrue(lost.deviceLost());
        }
    }

    /** The message a caller is told: one of two fixed ones, whatever the detail said, which stays as the cause. */
    @Test
    void aFailuresMessageIsFixedAndItsDetailIsTheCause() {
        var detail = new IllegalStateException("the model failed (rc=17): /home/someone/models/m.gguf in worker"
                + " fornax-1 (pid 4242) (the cause: vk::DeviceLostError)");
        var e = ModelFailedException.of(detail);
        assertEquals(ModelFailedException.FAILED, e.getMessage());
        assertFalse(e.getMessage().contains("/") || e.getMessage().contains("4242"), e.getMessage());
        assertSame(detail, e.getCause());
        assertFalse(e.deviceLost());
        var lost = ModelFailedException.of(new IllegalStateException("ggml_vulkan: /dev/dri/card1: the GPU device was"
                + " lost; restart the application"));
        assertEquals(ModelFailedException.DEVICE_LOST, lost.getMessage());
        assertTrue(lost.deviceLost());
        assertTrue(ModelFailedException.of(lost).deviceLost(), "one already told, told the same");
        assertEquals(ModelFailedException.FAILED, ModelFailedException.of(new IllegalStateException()).getMessage(),
                "a cause with no message");
        assertInstanceOf(IllegalStateException.class, e, "as the engines threw before 0.3.5's own");
    }

    /** Server-sent events as the spec has them: data over several lines, CRLF line ends, no space after the colon. */
    @Test
    void readsAStreamAsServerSentEventsAre() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            String sse = ": keep-alive\r\n\r\n"
                    + "data: {\"choices\":[{\"index\":0,\r\ndata: \"delta\":{\"content\":\"Ray\"}}]}\r\n\r\n"
                    + "data:{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"leigh\"},\"finish_reason\":\"stop\"}]}\r\n\r\n"
                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}\r\n\r\n"
                    + "data: [DONE]\r\n\r\n";
            assertEquals(new Reply("Rayleigh", "stop", 12, 3), server.events(stream(sse)));
            assertEquals(new Reply("", "length", 0, 0), server.events(stream(
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n")), "no content");
            var e = assertThrows(UnexpectedReplyException.class, () -> server.events(stream("data: {not json\n\ndata: [DONE]\n\n")));
            assertTrue(e.getMessage().startsWith(url + "/v1 streamed something that isn't JSON"), e.getMessage());
        } finally { server.close(); }
    }

    private static java.io.InputStream stream(String s) { return new java.io.ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)); }

    @Test
    void aStreamThatEndsBeforeDoneIsALostConnectionNotAShortAnswer() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(ExecutionException.class, () -> fornax.chat("cut").chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertEquals("lost the connection to " + url + "/v1: the reply ended before data: [DONE]", lost.getMessage());
            assertEquals(url + "/v1", lost.server());
            assertInstanceOf(IOException.class, lost.getCause());
        }
    }

    @Test
    void opensAModelWhoseNameHasSlashesAndColons() {
        try (Fornax fornax = remote()) {
            assertEquals(Set.of(Capability.CHAT), fornax.open("org/name:TAG").capabilities());
        }
    }

    @Test
    void aClosedFornaxsServerModelsRefuseCalls() {
        Fornax fornax = remote();
        Chat chat = fornax.chat("qwen3-4b");
        fornax.close();
        var e = assertThrows(IllegalStateException.class, () -> chat.chat(List.of(Message.user("hi"))));
        assertEquals("this Fornax is closed", e.getMessage());
        assertThrows(IllegalStateException.class, () -> chat.chatAsync(List.of(Message.user("hi"))));
        assertFalse(seen.containsKey("/v1/chat/completions"));
    }

    @Test
    void closingCutsOffACallUnderWay() throws Exception {
        Fornax fornax = remote();
        var answer = fornax.chat("slow").chatAsync(List.of(Message.user("take your time")));
        assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
        fornax.close();
        var e = assertThrows(ExecutionException.class, () -> answer.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, e.getCause());
        assertEquals("this Fornax is closed", e.getCause().getMessage());
        assertTrue(slowAborted.await(10, TimeUnit.SECONDS));
    }

    @Test
    void embedsOnAServerInTheTextsOrder() {
        try (Fornax fornax = remote()) {
            Embeddings e = fornax.embedder("qwen3-embedding-0.6b").embed(List.of("kilns", "glazes"));
            assertArrayEquals(new float[] {1, 0.5f}, e.vectors()[0]);
            assertArrayEquals(new float[] {0, 1}, e.vectors()[1]);
            assertEquals(4, e.tokens());
        }
    }

    @Test
    void transcribesOnAServerAsAWav() {
        try (Fornax fornax = remote()) {
            var t = fornax.transcriber("whisper-base.en").transcribe(new float[] {0, 0.5f, -1}, 16000, "en");
            assertEquals(new Transcription("hello", "en"), t);
            String body = seen.get("/v1/audio/transcriptions");
            assertTrue(body.contains("name=\"model\"\r\n\r\nwhisper-base.en\r\n"), body);
            assertTrue(body.contains("name=\"language\"\r\n\r\nen\r\n"), body);
            assertTrue(body.contains("RIFF"), body);
        }
    }

    /**
     * Async, the same request as {@link #transcribesOnAServerAsAWav} with {@code stream} true: the seconds heard told
     * from the server's progress comments, other comments and events passed over, and the transcription its
     * transcript.text.done event's, words and all; bad audio and a null listener refused here, with nothing sent. The
     * call that waits isn't streamed.
     */
    @Test
    void transcribesAsyncOnAServerStreamed() throws Exception {
        try (Fornax fornax = remote()) {
            Transcriber t = fornax.transcriber("whisper-base.en");
            List<Progress> told = new java.util.concurrent.CopyOnWriteArrayList<>();
            assertEquals(new Transcription("hello", "en", List.of(new Transcription.Word("hello", 0.5, 1))),
                    t.transcribeAsync(new float[] {0, 0.5f, -1}, 16000, "en", told::add).get(10, TimeUnit.SECONDS));
            assertEquals(List.of(new Progress(0, 2, "Loading the model"),
                    new Progress(1, 2, "1 s of 2 s", java.time.Duration.ofMillis(1500))), told);
            String body = seen.remove("/v1/audio/transcriptions");
            assertTrue(body.contains("name=\"stream\"\r\n\r\ntrue\r\n"), body);
            assertTrue(body.contains("name=\"response_format\"\r\n\r\nverbose_json\r\n"), body);
            assertTrue(body.contains("name=\"language\"\r\n\r\nen\r\n"), body);
            assertTrue(body.contains("RIFF"), body);
            t.transcribe(new float[] {0}, 16000);
            assertFalse(seen.remove("/v1/audio/transcriptions").contains("name=\"stream\""), "a call that waits isn't streamed");
            assertThrows(IllegalArgumentException.class, () -> t.transcribeAsync(new float[0], 16000, null, p -> {}));
            assertThrows(NullPointerException.class, () -> t.transcribeAsync(new float[] {0}, 16000, null, null));
            assertFalse(seen.containsKey("/v1/audio/transcriptions"), "nothing sent");
        }
    }

    /**
     * A server from before streamed transcriptions ignores stream and answers whole: the transcription is its reply,
     * and progress is told nothing. A stream that fails part-way fails with its error event's exception, and one that
     * ends with no transcript.text.done isn't a transcription.
     */
    @Test
    void anOlderServersTranscriptionIsReadWhole() throws Exception {
        try (Fornax fornax = remote()) {
            List<Progress> told = new java.util.concurrent.CopyOnWriteArrayList<>();
            assertEquals(new Transcription("hello", "en"), fornax.transcriber("whisper-old")
                    .transcribeAsync(new float[] {0}, 16000, null, told::add).get(10, TimeUnit.SECONDS));
            assertEquals(List.of(), told);
            var midstream = assertThrows(ExecutionException.class, () -> fornax.transcriber("whisper-midstream")
                    .transcribeAsync(new float[] {0}, 16000, null, p -> {}).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerFailedException.class, midstream.getCause());
            assertTrue(midstream.getCause().getMessage().contains("out of memory"), midstream.getCause().getMessage());
            var noDone = assertThrows(ExecutionException.class, () -> fornax.transcriber("whisper-nodone")
                    .transcribeAsync(new float[] {0}, 16000, null, p -> {}).get(10, TimeUnit.SECONDS));
            assertInstanceOf(UnexpectedReplyException.class, noDone.getCause());
        }
    }

    /** Cancelling a server's transcription hangs up, which stops the server's work at its next write. */
    @Test
    void cancellingATranscriptionHangsUp() throws Exception {
        try (Fornax fornax = remote()) {
            var heard = fornax.transcriber("whisper-slow").transcribeAsync(new float[] {0}, 16000, null, p -> {});
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
            assertTrue(heard.cancel(true));
            assertThrows(CancellationException.class, heard::join);
            assertTrue(slowAborted.await(10, TimeUnit.SECONDS), "the request went on after the future was cancelled");
        }
    }

    @Test
    void aModelWithoutTheTraitIsRefusedBeforeAnyCall() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(UnsupportedCapabilityException.class, () -> fornax.chat("qwen3-embedding-0.6b"));
            assertEquals("qwen3-embedding-0.6b has no CHAT; it has EMBEDDING", e.getMessage());
            assertEquals(Capability.CHAT, e.asked());
            assertEquals(Set.of(Capability.EMBEDDING), e.has());
            Model m = fornax.open("qwen3-embedding-0.6b");
            assertTrue(m.is(Embedder.class));
            assertFalse(m.is(Transcriber.class));
            assertFalse(seen.containsKey("/v1/chat/completions"));
        }
    }

    /**
     * {@code videoMaker} for a model on a server is asked of the server (#554), as any typed open is, and is a VideoMaker
     * when the server lists the set with {@code video}; a per-model setting that runs it here is asked here instead.
     */
    @Test
    void aVideoMakerOnAServerIsOpenedThere() {
        try (Fornax fornax = remote()) {
            assertNotNull(fornax.videoMaker("ltx-2.5-distilled"));
            assertTrue(seen.containsKey("/v1/models/ltx-2.5-distilled"), seen.keySet().toString());
            var e = assertThrows(UnsupportedCapabilityException.class, () -> fornax.videoMaker("qwen3-4b"));
            assertEquals(Capability.VIDEO, e.asked());
        }
        seen.clear();
        var config = FornaxConfig.builder().server(url, "k1").local("ltx-2.5-distilled").build();
        try (Fornax fornax = Fornax.open(config)) {
            var e = assertThrows(IllegalStateException.class, () -> fornax.videoMaker("ltx-2.5-distilled"));
            assertTrue(e.getMessage().startsWith("No local provider for VIDEO: add org.fornax4j:fornax-sd"), e.getMessage());
            assertEquals(Set.of(), seen.keySet());
        }
    }

    /**
     * A server serves every trait with an interface, by the one rule both a typed open and the server's listing go by
     * ({@code RemoteServer.serves}): a trait added later that this client can't call there would be refused up front.
     */
    @Test
    void aServerServesEveryTraitWithAnInterface() {
        for (Capability c : Capability.values()) {
            if (c.api() == null) continue;
            assertTrue(RemoteServer.serves(c.api()), c.toString());
        }
    }

    /** A server's video set, listed with {@code video}, is opened with the trait, as a VideoMaker (#554). */
    @Test
    void aServersVideoSetIsOpenedWithTheTrait() {
        try (Fornax fornax = remote()) {
            Model m = fornax.open("ltx-2.5-distilled");
            assertTrue(m.is(VideoMaker.class));
            assertNotNull(m.as(VideoMaker.class));
        }
    }

    @Test
    void aServerErrorIsTheLocalException() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(IllegalArgumentException.class, () -> fornax.open("nope"));
            assertEquals("no model nope here (GET /v1/models lists them)", e.getMessage());
        }
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(url, "wrong").build())) {
            var e = assertThrows(ServerRefusedException.class, () -> fornax.open("qwen3-4b"));
            assertTrue(e.getMessage().contains("fornax.api.key") && e.getMessage().contains("fornax.model.<id>.api.key"),
                    e.getMessage());
        }
    }

    /**
     * A refused key (a 401 or 403) is {@link ServerRefusedException} from every call, each route and the async ones too:
     * the server, as shown, and the status, never the key nor the server's words (its error message, or a proxy's page).
     */
    @Test
    void aRefusedKeyIsServerRefusedExceptionFromEveryCall() throws Exception {
        for (String key : List.of("wrong", "barred")) {
            int status = key.equals("wrong") ? 401 : 403;
            var refusing = new RemoteServer(URI.create(url.toString().replace("http://", "http://me:hunter2@")), Secret.of(key));
            try {
                for (Executable call : everyCall(refusing)) {
                    var e = assertThrows(ServerRefusedException.class, call);
                    assertEquals(url + "/v1", e.server());
                    assertEquals(status, e.status());
                    assertEquals(url + "/v1 refused the request (HTTP " + status + "): check its key (fornax.api.key for "
                            + "fornax.server, fornax.model.<id>.api.key for a model's own server)", e.getMessage());
                    assertNull(e.getCause());
                }
            } finally {
                refusing.close();
            }
        }
    }

    /**
     * Every call on a server, sync and async, each route's: its model routes, a download, and each capability's call,
     * a streamed chat's (sync, and async) among them. The model is opened with every trait, so nothing is refused first.
     */
    private static List<Executable> everyCall(RemoteServer server) {
        var m = server.new RemoteModel("qwen3-4b", EnumSet.allOf(Capability.class));
        List<Message> hi = List.of(Message.user("Hi"));
        return List.of(
                () -> server.open("qwen3-4b"),
                server::models,
                () -> server.manage("qwen3-4b", LocalProvider.Action.LOAD, 0),
                () -> server.download("qwen3-4b", p -> {}),
                () -> m.chat(hi),
                () -> m.chat(ChatRequest.of(hi), d -> {}),   // streamed
                () -> unwrap(m.chatAsync(hi)),
                () -> m.embed(List.of("a kiln")),
                () -> m.transcribe(new float[16000], 16000),
                () -> m.generate(ImageRequest.of("a kiln")),
                () -> unwrap(m.generateAsync(ImageRequest.of("a kiln"))),
                () -> m.speak("Hi"),
                () -> m.video(VideoRequest.of("a kiln")),
                () -> m.detect(png(32, 16), List.of("kiln")));
    }

    /** A server with a password in its URL, as {@link #aRefusedKeyIsServerRefusedExceptionFromEveryCall} has one. */
    private RemoteServer withPassword(String key) {
        return new RemoteServer(URI.create(url.toString().replace("http://", "http://me:hunter2@")), Secret.of(key));
    }

    /**
     * A server's own error (a 500 in its JSON, or a proxy's 502 page) is {@link ServerFailedException} from every call:
     * the server as shown, the status, the code and the server's words, each apart; a page that isn't its JSON error
     * gives no words, and is never repeated. Today's message is kept: the server, then the words or the status.
     */
    @Test
    void aServersOwnErrorIsServerFailedExceptionFromEveryCall() throws Exception {
        for (String key : List.of("failing", "proxied")) {
            boolean json = key.equals("failing");
            var failing = withPassword(key);
            try {
                for (Executable call : everyCall(failing)) {
                    var e = assertThrows(ServerFailedException.class, call);
                    assertEquals(url + "/v1", e.server());
                    assertEquals(json ? 500 : 502, e.status());
                    assertEquals(json ? "disk_fire" : null, e.code());
                    assertEquals(json ? "the disk is on fire" : null, e.serverMessage());
                    assertEquals(url + "/v1: " + (json ? "the disk is on fire" : "HTTP 502"), e.getMessage());
                    assertFalse(e.getMessage().contains("proxy"), "a page isn't repeated");
                    assertNoPassword(e);
                }
            } finally {
                failing.close();
            }
        }
    }

    /** An error event in a streamed chat is {@link ServerFailedException} too, sync and async, its status the stream's 200. */
    @Test
    void anErrorEventMidStreamIsServerFailedException() throws Exception {
        var server = withPassword("k1");
        try {
            var m = server.new RemoteModel("midstream", EnumSet.of(Capability.CHAT));
            List<Message> hi = List.of(Message.user("Hi"));
            for (Executable call : List.<Executable>of(() -> m.chat(ChatRequest.of(hi), d -> {}), () -> unwrap(m.chatAsync(hi)))) {
                var e = assertThrows(ServerFailedException.class, call);
                assertEquals(url + "/v1", e.server());
                assertEquals(ServerFailedException.IN_STREAM, e.status());
                assertEquals(200, e.status());
                assertNull(e.code(), "its code is null");
                assertEquals("out of memory", e.serverMessage());
                assertEquals(url + "/v1: out of memory", e.getMessage());
                assertNoPassword(e);
            }
        } finally {
            server.close();
        }
    }

    /**
     * A success that isn't what was asked for (not JSON, a stream's event that isn't, speech that isn't a WAV) is
     * {@link UnexpectedReplyException} from every call, in fornax-api's words naming the server as shown, never the
     * body's.
     */
    @Test
    void aReplyThatIsntWhatWasAskedIsUnexpectedReplyExceptionFromEveryCall() throws Exception {
        var garbling = withPassword("garbling");
        try {
            for (Executable call : everyCall(garbling)) {
                var e = assertThrows(UnexpectedReplyException.class, call);
                assertEquals(url + "/v1", e.server());
                assertTrue(e.getMessage().startsWith(url + "/v1 answered with something that isn't ")
                        || e.getMessage().startsWith(url + "/v1 streamed something that isn't JSON: "), e.getMessage());
                assertFalse(e.getMessage().contains("<html>"), e.getMessage());
                assertNoPassword(e);
            }
        } finally {
            garbling.close();
        }
    }

    /**
     * A server that can't be reached is {@link ServerUnreachableException} from every call, sync and async: the server
     * as shown, and the I/O failure as its cause; one lost part-way through a stream is too.
     */
    @Test
    void anUnreachableServerIsServerUnreachableExceptionFromEveryCall() throws Exception {
        int closed;
        try (var socket = new java.net.ServerSocket(0)) { closed = socket.getLocalPort(); }
        var unreachable = new RemoteServer(URI.create("http://me:hunter2@127.0.0.1:" + closed), Secret.of("k1"));
        try {
            for (Executable call : everyCall(unreachable)) {
                var e = assertThrows(ServerUnreachableException.class, call);
                assertEquals("http://127.0.0.1:" + closed + "/v1", e.server());
                assertTrue(e.getMessage().startsWith("can't connect to http://127.0.0.1:" + closed + "/v1"), e.getMessage());
                assertInstanceOf(java.net.ConnectException.class, e.getCause());
                assertInstanceOf(UncheckedIOException.class, e, "as before");
                assertNoPassword(e);
            }
        } finally {
            unreachable.close();
        }
        var cut = withPassword("k1");
        try {
            var m = cut.new RemoteModel("cut", EnumSet.of(Capability.CHAT));
            List<Message> hi = List.of(Message.user("Hi"));
            for (Executable call : List.<Executable>of(() -> m.chat(ChatRequest.of(hi), d -> {}), () -> unwrap(m.chatAsync(hi)))) {
                var e = assertThrows(ServerUnreachableException.class, call);
                assertEquals(url + "/v1", e.server());
                assertEquals("lost the connection to " + url + "/v1: the reply ended before data: [DONE]", e.getMessage());
                assertInstanceOf(IOException.class, e.getCause());
                assertEquals("the reply ended before data: [DONE]", e.getCause().getMessage());
                assertNoPassword(e);
            }
        } finally {
            cut.close();
        }
    }

    /** A key no header can carry is refused by every call with a message that doesn't repeat it (#886). */
    @Test
    void aKeyNoHeaderCanCarryIsRefusedWithoutRepeatingIt() throws Exception {
        var server = new RemoteServer(URI.create("http://127.0.0.1:1"), Secret.of("sk-hunter2\nhunter2"));
        try {
            for (Executable call : everyCall(server)) {
                var e = assertThrows(IllegalArgumentException.class, call);
                assertEquals("the API key for http://127.0.0.1:1/v1 can't be sent: it has a character that no HTTP header can carry",
                        e.getMessage());
                assertNoPassword(e);
            }
        } finally {
            server.close();
        }
    }

    /** What a future fails with, as it is. */
    private static void unwrap(Future<?> future) throws Throwable {
        try { future.get(10, TimeUnit.SECONDS); }
        catch (ExecutionException e) { throw e.getCause(); }
    }

    @Test
    void anUnreachableServerSaysWhichOne() {
        server.stop(0);
        try (Fornax fornax = remote()) {
            var e = assertThrows(ServerUnreachableException.class, () -> fornax.open("qwen3-4b"));
            assertTrue(e.getMessage().contains(url + "/v1"), e.getMessage());
            assertEquals(url + "/v1", e.server());
        }
    }

    @Test
    void listsByTraitAndLeavesOutTraitsItDoesntKnow() {
        try (Fornax fornax = remote()) {
            assertEquals(List.of("qwen3-4b"), fornax.models(Capability.CHAT).stream().map(ModelInfo::id).toList());
            assertEquals(4, fornax.models().size());
            assertEquals(Set.of(), fornax.models().getLast().capabilities());
        }
    }

    @Test
    void runsInProcessThroughALocalProvider() {
        int before = FakeProvider.closed.get();
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals("hi", fornax.chat("echo").chat(List.of(Message.user("hi"))).text());
            assertEquals(List.of(new ModelInfo("echo", Set.of(Capability.CHAT))), fornax.models(Capability.CHAT));
            var e = assertThrows(IllegalStateException.class, () -> fornax.embedder("echo"));
            assertEquals("No local provider for EMBEDDING: add org.fornax4j:fornax-llama (or org.fornax4j:fornax, every engine), or set "
                    + "fornax.server to use a Fornax4j Server",
                    e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> fornax.open("nope"));
            var u = assertThrows(UnsupportedCapabilityException.class, () -> fornax.open("echo").as(Embedder.class));
            assertEquals("echo has no EMBEDDING; it has CHAT", u.getMessage());
        }
        assertEquals(before + 1, FakeProvider.closed.get());
    }

    @Test
    void withNoEngineHereSaysWhatToAdd() throws Exception {
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        try (var empty = new URLClassLoader(new java.net.URL[0], null)) {
            t.setContextClassLoader(empty);
            try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
                var e = assertThrows(IllegalStateException.class, () -> fornax.open("echo"));
                assertTrue(e.getMessage().startsWith("No engine here to run a model in-process: add org.fornax4j:fornax (every engine)"),
                        e.getMessage());
                var c = assertThrows(IllegalStateException.class, () -> fornax.transcriber("whisper-base.en"));
                assertTrue(c.getMessage().startsWith("No local provider for TRANSCRIPTION: add org.fornax4j:fornax-whisper for Whisper or "
                        + "org.fornax4j:fornax-llama for Qwen3-ASR (or "), c.getMessage());
                // the idle timeout is the engines' pool's: with none here it is that, not a timeout made up
                assertTrue(fornax.reportsIdleTimeout("echo"));
                var i = assertThrows(IllegalStateException.class, () -> fornax.idleTimeout("echo"));
                assertTrue(i.getMessage().startsWith("No engine here to run a model in-process"), i.getMessage());
            }
        } finally { t.setContextClassLoader(old); }
    }

    @Test
    void aPerModelSettingOverridesTheDefault() {
        var config = FornaxConfig.builder().server(url).local("echo").build();
        try (Fornax fornax = Fornax.open(config)) {
            assertEquals("ok", fornax.chat("echo").chat(List.of(Message.user("ok"))).text());   // in-process
            assertEquals(Set.of(Capability.CHAT), fornax.open("qwen3-4b").capabilities());     // on the server
        }
    }

    @Test
    void readsSettingsByPropertyThenEnvironmentName() {
        Map<String, String> s = Map.of("FORNAX_SERVER", "https://gpu-box:8080", "FORNAX_MODEL_QWEN3_4B_SERVER", "local",
                "fornax.model.flux2-klein.server", "https://render-box", "FORNAX_MODEL_FLUX2_KLEIN_API_KEY", "render-key",
                "fornax.model.sam.server", "https://seg-box", "FORNAX_API_KEY", " secret ");
        var config = FornaxConfig.fromSettings(s::get);
        assertEquals(URI.create("https://gpu-box:8080"), config.serverFor("whisper-base.en"));
        assertEquals(Secret.of("secret"), config.target("whisper-base.en").key());
        assertNull(config.serverFor("qwen3-4b"));
        assertNull(config.target("qwen3-4b").key());
        assertEquals(URI.create("https://render-box"), config.serverFor("flux2-klein"));
        assertEquals(Secret.of("render-key"), config.target("flux2-klein").key());
        assertNull(config.target("sam").key(), "a model's own server gets its own key or none, never the default's");
        assertFalse(config.toString().contains("secret"), config.toString());
        assertFalse(config.target("flux2-klein").toString().contains("render-key"));
        assertNull(FornaxConfig.fromSettings(k -> null).server());
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxConfig.fromSettings(Map.of("fornax.server", "gpu-box:8080")::get));
        assertEquals("fornax.server must be local or an http(s) URL, not gpu-box:8080", e.getMessage());
    }

    @Test
    void theStreamsCapIsSetInMiBOrInCode() {
        assertEquals(RemoteServer.MAX_EVENT_BYTES, FornaxConfig.fromSettings(k -> null).maxStreamEvent());
        assertEquals(64L << 20, RemoteServer.MAX_EVENT_BYTES);
        assertEquals(128L << 20, FornaxConfig.fromSettings(Map.of("FORNAX_STREAM_MAX_EVENT_MB", "128")::get).maxStreamEvent());
        assertEquals(2L << 20, FornaxConfig.fromSettings(Map.of("fornax.stream.max.event.mb", " 2 ", "FORNAX_STREAM_MAX_EVENT_MB", "128")::get)
                .maxStreamEvent(), "the property first");
        for (String bad : List.of("0", "-1", "1.5", "64MB", "2048"))
            assertEquals("fornax.stream.max.event.mb must be a whole number of MiB from 1 to 2047, not " + bad,
                    assertThrows(IllegalArgumentException.class, () -> FornaxConfig.fromSettings(Map.of("fornax.stream.max.event.mb", bad)::get))
                            .getMessage());
        assertEquals(RemoteServer.MAX_EVENT_BYTES, FornaxConfig.builder().build().maxStreamEvent());
        assertEquals(1000, FornaxConfig.builder().maxStreamEvent(1000).build().maxStreamEvent());
        assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().maxStreamEvent(0));
        assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().maxStreamEvent(Integer.MAX_VALUE));
        // as the setting's: a cap of a whole 2 GiB less a few bytes left no room to read one byte past it
        assertEquals(2047L << 20, FornaxConfig.builder().maxStreamEvent(2047L << 20).build().maxStreamEvent());
        assertEquals("a stream's cap must be from 1 byte to 2047 MiB, not " + ((2047L << 20) + 1),
                assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().maxStreamEvent((2047L << 20) + 1)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> new RemoteServer(URI.create("http://127.0.0.1:1"), null, FornaxConfig.Timeouts.DEFAULT, 0));
        assertEquals("FornaxConfig[server=local, models={}]", FornaxConfig.builder().build().toString(), "the default unsaid");
        assertEquals("FornaxConfig[server=local, models={}, maxStreamEvent=1000]",
                FornaxConfig.builder().maxStreamEvent(1000).build().toString());
    }

    @Test
    void aModelListThatIsntOneIsTheServersFaultNotAnEmptyList() throws IOException {
        HttpServer b = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        b.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        var body = new AtomicReference<String>();
        b.createContext("/", ex -> send(ex, 200, body.get()));
        b.start();
        try {
            URI bUrl = URI.create("http://127.0.0.1:" + b.getAddress().getPort());
            try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(bUrl, null).build())) {
                for (String reply : List.of("{}", "[]", "null", "{\"data\": 5}", "{\"data\": [5]}",
                        "{\"data\": [{\"id\": \"a\"}, {\"name\": \"b\"}]}")) {
                    body.set(reply);
                    var e = assertThrows(UnexpectedReplyException.class, fornax::models, reply);
                    assertEquals(bUrl + "/v1 answered with something that isn't a list of models", e.getMessage());
                    assertEquals(bUrl + "/v1", e.server());
                }
                body.set("{\"data\": []}");
                assertEquals(List.of(), fornax.models());
            }
        } finally { b.stop(0); ((ExecutorService) b.getExecutor()).shutdownNow(); }
    }

    /**
     * JSON of the wrong shape from each route, sync and async, is {@link UnexpectedReplyException} saying what it isn't,
     * never a NullPointerException or ClassCastException: no choices, data that isn't a list, a text that isn't a string,
     * an embedding missing or twice. (A streamed chat passes over an event that is JSON but no chunk, as before.)
     */
    @Test
    void aReplyOfTheWrongShapeIsUnexpectedReplyExceptionFromEachRoute() throws Exception {
        HttpServer b = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        b.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        var body = new AtomicReference<String>();
        b.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            send(ex, 200, body.get());
        });
        b.start();
        URI bUrl = URI.create("http://127.0.0.1:" + b.getAddress().getPort());
        var server = new RemoteServer(bUrl, null);
        try {
            var m = server.new RemoteModel("m", EnumSet.allOf(Capability.class));
            List<Message> hi = List.of(Message.user("Hi"));
            var edit = ImageEditRequest.of("a kiln", List.of(Image.of(java.nio.ByteBuffer.allocate(33)
                    .putLong(0x89504E470D0A1A0AL).putInt(13).putInt(0x49484452).putInt(64).putInt(48).array())));
            var song = new Track(new float[1], new float[1], 44100);
            record Route(String what, List<Executable> calls, List<String> replies) {}
            for (Route r : List.of(
                    new Route("a model", List.of(() -> server.open("m")), List.of("{}", "[]", "{\"capabilities\":[\"chat\"]}")),
                    new Route("a chat completion", List.of(() -> m.chat(hi)), List.of("{}", "[]", "{\"choices\":5}",
                            "{\"choices\":[]}", "{\"choices\":[5]}", "{\"choices\":[{\"finish_reason\":\"stop\"}]}")),
                    new Route("an embedding for each text", List.of(() -> m.embed(List.of("a kiln"))), List.of("{}", "[]",
                            "{\"data\":5}", "{\"data\":[5]}", "{\"data\":[]}", "{\"data\":[{\"index\":0,\"embedding\":5}]}",
                            "{\"data\":[{\"index\":0,\"embedding\":[\"a\"]}]}", "{\"data\":[{\"index\":3,\"embedding\":[1]}]}",
                            "{\"data\":[{\"index\":-1,\"embedding\":[1]}]}",
                            "{\"data\":[{\"index\":0,\"embedding\":[1]},{\"index\":0,\"embedding\":[1]}]}")),
                    new Route("an embedding for each text", List.of(() -> m.embed(List.of("a kiln", "a glaze"))),
                            List.of("{\"data\":[{\"index\":0,\"embedding\":[1]}]}",
                                    "{\"data\":[{\"embedding\":[1]},{\"embedding\":[1]}]}")),
                    new Route("a transcription", List.of(() -> m.transcribe(new float[16000], 16000)),
                            List.of("{}", "[]", "{\"text\":5}", "{\"language\":\"english\"}",
                                    // words that aren't a list of words, each a word with a start and an end in seconds,
                                    // the end not before the start, nor more of them than the text has characters
                                    "{\"text\":\"Hi\",\"words\":5}", "{\"text\":\"Hi\",\"words\":{}}",
                                    "{\"text\":\"Hi\",\"words\":[5]}", "{\"text\":\"Hi\",\"words\":[null]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":null,\"start\":0,\"end\":1}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"start\":0,\"end\":1}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":5,\"start\":0,\"end\":1}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"end\":1}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":0}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":\"0\",\"end\":1}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":0,\"end\":null}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":1,\"end\":0.5}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":-0.1,\"end\":1}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":0,\"end\":1e400}]}",
                                    "{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":-1e400,\"end\":1}]}",
                                    "{\"text\":\" Hi \",\"words\":[{\"word\":\"H\",\"start\":0,\"end\":1},"
                                            + "{\"word\":\"i\",\"start\":1,\"end\":2},{\"word\":\"!\",\"start\":2,\"end\":3}]}")),
                    new Route(null, List.of(() -> m.generate(ImageRequest.of("a kiln")), () -> unwrap(m.generateAsync(ImageRequest.of("a kiln")))),
                            List.of("[]", "{\"data\":5}", "{\"data\":[5]}")),
                    new Route(null, List.of(() -> m.edit(edit), () -> unwrap(m.editAsync(edit))),
                            List.of("[]", "{\"data\":5}", "{\"data\":[5]}", "{\"data\":[{\"b64_json\":\"!\"}]}",
                                    "{\"data\":[{\"b64_json\":\"AAAA\"}]}")),
                    new Route("a score for each document", List.of(() -> m.rerank("a kiln", List.of("a", "b"))),
                            List.of("{}", "[]", "{\"results\":5}", "{\"results\":[]}", "{\"results\":[5]}",
                                    "{\"results\":[{\"index\":0}]}",
                                    "{\"results\":[{\"index\":0,\"relevance_score\":1},{\"index\":2,\"relevance_score\":1}]}",
                                    "{\"results\":[{\"index\":0,\"relevance_score\":1},{\"index\":0,\"relevance_score\":1}]}")),
                    new Route("a song", List.of(() -> m.song(SongRequest.of("lo-fi")), () -> unwrap(m.songAsync(SongRequest.of("lo-fi")))),
                            List.of("{}", "[]", "{\"audio\":\"\"}", "{\"seed\":1}", "{\"seed\":1,\"audio\":5}")),
                    new Route(null, List.of(() -> m.song(SongRequest.of("lo-fi"))),
                            List.of("{\"seed\":1,\"audio\":\"!\"}", "{\"seed\":1,\"audio\":\"AAAA\"}")),
                    new Route("stems", List.of(() -> m.separate(song)),
                            List.of("{}", "[]", "{\"stems\":5}", "{\"stems\":{}}", "{\"stems\":{\"a\":5}}",
                                    // a stem at another rate, or of another length, than the song's
                                    "{\"stems\":{\"a\":\"" + b64Wav(22050, 1) + "\"}}",
                                    "{\"stems\":{\"a\":\"" + b64Wav(44100, 1) + "\",\"b\":\"" + b64Wav(44100, 2) + "\"}}")),
                    new Route(null, List.of(() -> m.separate(song)), List.of("{\"stems\":{\"a\":\"AAAA\"}}")),
                    new Route("detections", List.of(() -> m.detect(png(32, 16), List.of("kiln"))),
                            List.of("{}", "[]", "{\"width\":32,\"height\":16}", "{\"width\":32,\"height\":16,\"detections\":5}",
                                    "{\"width\":32,\"height\":16,\"detections\":[{\"label\":\"cup\",\"score\":1,\"box\":[0,0,1,1]}]}")))) {
                for (String reply : r.replies()) {
                    body.set(reply);
                    for (Executable call : r.calls()) {
                        var e = assertThrows(UnexpectedReplyException.class, call, reply);
                        assertEquals(bUrl + "/v1", e.server());
                        if (r.what() != null)
                            assertEquals(bUrl + "/v1 answered with something that isn't " + r.what(), e.getMessage(), reply);
                    }
                }
            }
        } finally {
            server.close();
            b.stop(0);
            ((ExecutorService) b.getExecutor()).shutdownNow();
        }
    }

    /** A base64 stereo 16-bit WAV of silence, as a server sends a stem. */
    private static String b64Wav(int rate, int frames) {
        return java.util.Base64.getEncoder().encodeToString(
                org.fornax4j.api.internal.Wav.write(rate, new float[frames], new float[frames]));
    }

    /**
     * The calls of the server's own routes' kinds map to their traits, and are refused alike for a model that lacks the
     * trait: by {@link Fornax}'s lookups and {@code as}, a typed {@link UnsupportedCapabilityException}; on a handle
     * cast rather than given, the same; and in-process with no engine for it, naming the module to add.
     */
    @Test
    void rerankEditSongStemsAndDetectionAreRefusedForAModelWithoutTheirTrait() {
        assertEquals(Capability.RERANK, Capability.of(Reranker.class));
        assertEquals(Capability.IMAGE_EDIT, Capability.of(ImageEditor.class));
        assertEquals(Capability.SONG, Capability.of(SongMaker.class));
        assertEquals(Capability.STEMS, Capability.of(StemSeparator.class));
        assertEquals(Capability.DETECTION, Capability.of(Detector.class));
        try (Fornax fornax = remote()) {
            Map<Capability, Executable> lookups = new LinkedHashMap<>();
            lookups.put(Capability.RERANK, () -> fornax.reranker("qwen3-4b"));
            lookups.put(Capability.IMAGE_EDIT, () -> fornax.imageEditor("qwen3-4b"));
            lookups.put(Capability.SONG, () -> fornax.open("qwen3-4b").as(SongMaker.class));
            lookups.put(Capability.STEMS, () -> fornax.stemSeparator("qwen3-4b"));
            lookups.put(Capability.DETECTION, () -> fornax.detector("qwen3-4b"));
            lookups.forEach((trait, e) -> {
                var x = assertThrows(UnsupportedCapabilityException.class, e, trait.name());
                assertEquals("qwen3-4b", x.model());
                assertEquals(trait, x.asked());
            });
            assertThrows(UnsupportedCapabilityException.class, () -> fornax.songMaker("qwen3-4b"));
        }
        var server = new RemoteServer(url, Secret.of("k1"));
        try {
            var chat = server.new RemoteModel("qwen3-4b", EnumSet.of(Capability.CHAT));
            var song = new Track(new float[1], new float[1], 44100);
            for (Executable e : List.<Executable>of(() -> chat.rerank("q", List.of("a")),
                    () -> chat.edit(ImageEditRequest.of("p", List.of(Image.of(png(64, 48))))),
                    () -> chat.song(SongRequest.of("lo-fi")), () -> chat.songAsync(SongRequest.of("lo-fi")),
                    () -> chat.separate(song), () -> chat.detect(png(64, 48), List.of("cup"))))
                assertEquals("qwen3-4b", assertThrows(UnsupportedCapabilityException.class, e).model());
        } finally { server.close(); }
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Map<String, Executable> modules = new LinkedHashMap<>();
            modules.put("RERANK: add org.fornax4j:fornax-llama", () -> fornax.reranker("qwen3-reranker-0.6b"));
            modules.put("IMAGE_EDIT: add org.fornax4j:fornax-sd", () -> fornax.imageEditor("qwen-image-edit"));
            // songs and transcription are split by engine between two modules, so both are named (#580)
            modules.put("SONG: add org.fornax4j:fornax-acestep for ACE-Step or org.fornax4j:fornax-yue2 for YuE2 (or ",
                    () -> fornax.songMaker("ace-step-turbo"));
            modules.put("STEMS: add org.fornax4j:fornax-demucs", () -> fornax.stemSeparator("htdemucs"));
            // fornax-onnx alone: org.fornax4j:fornax doesn't carry it, nor ONNX Runtime's library
            modules.put("DETECTION: add org.fornax4j:fornax-onnx, or set fornax.server", () -> fornax.detector("grounding-dino-tiny"));
            modules.forEach((message, e) -> {
                String m = assertThrows(IllegalStateException.class, e).getMessage();
                assertTrue(m.startsWith("No local provider for " + message), m);
            });
        }
    }

    @Test
    void aServersKeyGoesToThatServerAlone() throws IOException {
        HttpServer b = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        b.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        Map<String, String> bSaw = new ConcurrentHashMap<>();
        b.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            bSaw.put("auth", String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            send(ex, 200, CHAT.replace("qwen3-4b", "on-b"));
        });
        b.start();
        try {
            URI bUrl = URI.create("http://127.0.0.1:" + b.getAddress().getPort());
            var config = FornaxConfig.builder().server(url, "a-key").model("on-b", bUrl).model("keyed", bUrl, "b-key").build();
            try (Fornax fornax = Fornax.open(config)) {
                fornax.open("on-b");
                assertEquals("null", bSaw.get("auth"), "B was sent A's key");
                fornax.open("keyed");
                assertEquals("Bearer b-key", bSaw.get("auth"));
                fornax.open("qwen3-4b");
                assertEquals("Bearer a-key", seen.get("auth"));
            }
        } finally { b.stop(0); ((ExecutorService) b.getExecutor()).shutdownNow(); }
    }

    @Test
    void aKeyIsNeverSentInTheClear() {
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().server(URI.create("http://gpu-box:8080"), "k"));
        assertEquals("a key would go in the clear to http://gpu-box:8080: use https, or http on this machine (localhost, 127.0.0.1, ::1)",
                e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().model("m", URI.create("http://10.0.0.2"), "k"));
        var s = assertThrows(IllegalArgumentException.class, () -> FornaxConfig.fromSettings(
                Map.of("fornax.server", "http://gpu-box", "fornax.api.key", "k")::get));
        assertTrue(s.getMessage().startsWith("fornax.api.key: a key would go in the clear"), s.getMessage());
        var m = Map.of("fornax.model.x.server", "http://gpu-box", "fornax.model.x.api.key", "k");
        var config = FornaxConfig.fromSettings(m::get);
        assertThrows(IllegalArgumentException.class, () -> config.serverFor("x"));
        for (String ok : List.of("https://gpu-box", "http://localhost:8080", "http://127.0.0.1", "http://[::1]:8080"))
            assertEquals(URI.create(ok), FornaxConfig.builder().server(URI.create(ok), "k").build().server());
        for (String bad : List.of("http://127.0.0.1.evil.com", "http://127.evil.com:8080", "http://localhost.evil.com", "http://127x"))
            assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().server(URI.create(bad), "k"), bad);
        for (String name : List.of("http://127.0.0.01", "http://127.999.0.1"))   // names to look up, not addresses
            assertThrows(IllegalArgumentException.class, () -> FornaxConfig.builder().server(URI.create(name), "k"), name);
        assertEquals(URI.create("http://LOCALHOST:8080"), FornaxConfig.builder().server(URI.create("http://LOCALHOST:8080"), "k").build().server());
        assertNull(FornaxConfig.fromSettings(Map.of("fornax.api.key", "k")::get).fallback().key(), "a key for no server goes nowhere");
    }

    @Test
    void aKeyFromTheEnvironmentIsntSentToAPropertysOtherServer() {
        // the property's server would get a key set for the environment's
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxConfig.fromSettings(Map.of("fornax.server", "https://a",
                "FORNAX_SERVER", "https://b", "FORNAX_API_KEY", "k")::get));
        assertEquals("fornax.server (https://a) and FORNAX_SERVER (https://b) name different servers, and FORNAX_API_KEY was set "
                + "beside FORNAX_SERVER: set fornax.api.key for fornax.server's server, or make the two agree", e.getMessage());
        // the same per model
        var m = FornaxConfig.fromSettings(Map.of("fornax.model.x.server", "https://a", "FORNAX_MODEL_X_SERVER", "https://b",
                "FORNAX_MODEL_X_API_KEY", "k")::get);
        var pm = assertThrows(IllegalArgumentException.class, () -> m.serverFor("x"));
        assertTrue(pm.getMessage().startsWith("fornax.model.x.server (https://a) and FORNAX_MODEL_X_SERVER (https://b)"), pm.getMessage());
        // the environment's local differs too: its key was set for no server, not for the property's
        assertThrows(IllegalArgumentException.class, () -> FornaxConfig.fromSettings(Map.of("fornax.server", "https://a",
                "FORNAX_SERVER", "local", "FORNAX_API_KEY", "k")::get));
        // a property's local runs in-process, and the environment's key goes nowhere
        var local = FornaxConfig.fromSettings(Map.of("fornax.server", "local", "FORNAX_SERVER", "https://b", "FORNAX_API_KEY", "k")::get);
        assertNull(local.server());
        assertNull(local.fallback().key());
        // allowed: a property server and an environment key with no environment server (the usual setup)
        var usual = FornaxConfig.fromSettings(Map.of("fornax.server", "https://a", "FORNAX_API_KEY", "k")::get);
        assertEquals(Secret.of("k"), usual.fallback().key());
        // allowed: both name the same server
        var same = FornaxConfig.fromSettings(Map.of("fornax.server", "https://a/", "FORNAX_SERVER", "https://a", "FORNAX_API_KEY", "k")::get);
        assertEquals(Secret.of("k"), same.fallback().key());
        var sameCase = FornaxConfig.fromSettings(Map.of("fornax.server", "https://A", "FORNAX_SERVER", "https://a/", "FORNAX_API_KEY", "k")::get);
        assertEquals(Secret.of("k"), sameCase.fallback().key());
        // allowed: the key from the same source as the server
        var both = FornaxConfig.fromSettings(Map.of("fornax.server", "https://a", "FORNAX_SERVER", "https://b", "fornax.api.key", "k")::get);
        assertEquals(URI.create("https://a"), both.server());
        assertEquals(Secret.of("k"), both.fallback().key());
        var env = FornaxConfig.fromSettings(Map.of("FORNAX_SERVER", "https://b", "FORNAX_API_KEY", "k")::get);
        assertEquals(Secret.of("k"), env.fallback().key());
    }

    @Test
    void aTraitNoPublishedModuleRunsSaysSo() {
        assertNull(Capability.SEGMENTATION.module());
        assertEquals("SEGMENTATION isn't available in-process yet: set fornax.server to use a Fornax4j Server that has it",
                Fornax.noProvider(Capability.SEGMENTATION).getMessage());
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertFalse(fornax.open("echo").is(String.class), "a check is false for a class that isn't a capability");
        }
    }

    @Test
    void readsSystemPropertiesByDefault() {
        System.setProperty("fornax.server", "http://gpu-box:8080");
        System.setProperty("fornax.model.echo.server", "local");
        try {
            var config = FornaxConfig.fromEnvironment();
            assertEquals(URI.create("http://gpu-box:8080"), config.serverFor("qwen3-4b"));
            assertNull(config.serverFor("echo"));
        } finally {
            System.clearProperty("fornax.server");
            System.clearProperty("fornax.model.echo.server");
        }
    }

    @Test
    void aBuiltConfigTakesLocalAsAServer() {
        var config = FornaxConfig.builder().server(url).model("echo", URI.create("local"))
                .model("qwen3-4b", URI.create("https://other-box"), " ").build();
        assertNull(config.serverFor("echo"));
        assertEquals(URI.create("https://other-box"), config.serverFor("qwen3-4b"));
        assertNull(config.target("qwen3-4b").key());
        assertEquals(url, config.serverFor("whisper-base.en"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> FornaxConfig.fromSettings(Map.of("fornax.server", "http://a b")::get));
        assertEquals("fornax.server must be local or an http(s) URL, not http://a b", e.getMessage());
    }

    /**
     * A server's user info, query or fragment may hold a password or a token: no message, cause or toString repeats
     * them, whether the value parses as a URI or not, as a start-up failure prints its whole cause chain.
     */
    @Test
    void noMessageRepeatsAPasswordInTheServer() {
        List<Map<String, String>> refused = List.of(
                Map.of("FORNAX_SERVER", "http://me:hunter2@gpu-box:8080", "FORNAX_API_KEY", "k"),   // in the clear
                Map.of("FORNAX_SERVER", "ftp://me:hunter2@gpu-box"),                                // not http(s)
                Map.of("FORNAX_SERVER", "http://me:hunter2@my_host"),                               // no host Java parses
                Map.of("FORNAX_SERVER", "http://me:hunter2@a b"),                                   // not a URI
                Map.of("FORNAX_SERVER", "http:me:hunter2@gpu-box"),                                 // opaque
                Map.of("FORNAX_SERVER", "ftp://gpu-box/?token=hunter2"),
                Map.of("FORNAX_SERVER", "ftp://gpu-box/#hunter2"),
                Map.of("FORNAX_SERVER", "http://me:hunter2#x@gpu-box"),                             // # in the password
                Map.of("FORNAX_SERVER", "http://me:hunter2?@gpu-box"),                              // ? in the password
                Map.of("FORNAX_SERVER", "http:/me:hunter2@gpu-box"),                                // one slash
                Map.of("FORNAX_SERVER", "http:me:hunter2@gpu-box//v1"),                             // opaque, // later
                Map.of("FORNAX_SERVER", "hunter2@gpu-box:8080"),                                    // no scheme
                Map.of("FORNAX_SERVER", "http://me:hunter2/@gpu-box"),                              // / in the password
                Map.of("FORNAX_SERVER", "1http://me:hunter2@gpu-box"),                              // not a scheme
                Map.of("fornax.server", "https://me:hunter2@a", "FORNAX_SERVER", "https://me:hunter2@b", "FORNAX_API_KEY", "k"));
        for (Map<String, String> settings : refused) {
            var e = assertThrows(IllegalArgumentException.class, () -> FornaxConfig.fromSettings(settings::get), settings.toString());
            assertNoPassword(e);
        }
        var clear = assertThrows(IllegalArgumentException.class,
                () -> FornaxConfig.builder().server(URI.create("http://me:hunter2@gpu-box:8080/?t=hunter2"), "k"));
        assertEquals("a key would go in the clear to http://gpu-box:8080/: use https, or http on this machine "
                + "(localhost, 127.0.0.1, ::1)", clear.getMessage());
        assertNoPassword(clear);
        var config = FornaxConfig.builder().server(URI.create("https://me:hunter2@gpu-box"), "k")
                .model("qwen3-4b", URI.create("https://gpu-box/?token=hunter2")).build();
        assertEquals("FornaxConfig[server=https://gpu-box (with a key), models={qwen3-4b=https://gpu-box/}]", config.toString());
        assertEquals(URI.create("https://me:hunter2@gpu-box"), config.server(), "kept for the requests, only not shown");
    }

    /** Nor does a server's failure: what the client says of one it can't reach, or that answers wrongly, names it shown. */
    @Test
    void aServersFailureDoesntRepeatAPasswordInItsUrl() throws Exception {
        int closed;
        try (var socket = new java.net.ServerSocket(0)) { closed = socket.getLocalPort(); }
        var unreachable = new RemoteServer(URI.create("http://me:hunter2@127.0.0.1:" + closed + "/?token=hunter2"), null);
        try {
            var e = assertThrows(ServerUnreachableException.class, unreachable::models);
            assertTrue(e.getMessage().startsWith("can't connect to http://127.0.0.1:" + closed + "/"), e.getMessage());
            assertTrue(e.getMessage().startsWith("can't connect to " + e.server()), e.server());
            assertFalse(e.server().contains("hunter2"), e.server());
            assertNoPassword(e);
        } finally {
            unreachable.close();
        }
        var wrong = new RemoteServer(URI.create(url.toString().replace("http://", "http://me:hunter2@") + "/nowhere"), null);
        try {
            assertNoPassword(assertThrows(RuntimeException.class, wrong::models));
        } finally {
            wrong.close();
        }
    }

    @Test
    void aServerIsShownWithoutUserInfoQueryOrFragment() {
        assertEquals("https://gpu-box:8080/v1", FornaxConfig.shown("https://me:pw@gpu-box:8080/v1?k=pw#pw"));
        assertEquals("http://host/a@b", FornaxConfig.shown("http://host/a@b"), "an @ in the path is the path's");
        assertEquals("http://host", FornaxConfig.shown("http://a@b:pw@host"), "up to the authority's last @");
        assertEquals("http:gpu-box", FornaxConfig.shown("http:me:pw@gpu-box"));
        assertEquals("gpu-box:8080", FornaxConfig.shown("gpu-box:8080"));
        assertEquals("local", FornaxConfig.shown("local"));
        assertEquals("", FornaxConfig.shown(""));
        assertEquals("http://[::1]:8080", FornaxConfig.shown("http://[::1]:8080"));
        assertEquals("http://[::1]:8080/v1", FornaxConfig.shown("http://me:pw@[::1]:8080/v1"));
        assertEquals("http://host", FornaxConfig.shown("http://host?u=a@b"), "an @ in the query is the query's");
        assertEquals("http://host", FornaxConfig.shown("http://host#a@b"), "an @ in the fragment is the fragment's");
        assertEquals("http://host", FornaxConfig.shown("http://me%40x:pw@host"));
        assertEquals("http://gpu-box", FornaxConfig.shown("http://me:pw#x@gpu-box"), "a # in a password, as no host ends there");
        assertEquals("http:/gpu-box", FornaxConfig.shown("http:/me:pw@gpu-box"));
        assertEquals("http:gpu-box//v1", FornaxConfig.shown("http:me:pw@gpu-box//v1"));
        assertEquals("gpu-box:8080", FornaxConfig.shown("token@gpu-box:8080"));
        assertEquals("http://gpu-box", FornaxConfig.shown("http://me:p/w@gpu-box"), "a / in a password, as no host ends there");
        assertEquals("http://gpu-box", FornaxConfig.shown("http://my_host/a@gpu-box"), "with no host, up to the last @");
        assertEquals("gpu-box", FornaxConfig.shown("1http://me:pw@gpu-box"), "no scheme, so no authority to start from");
    }

    private static void assertNoPassword(Throwable e) {
        var trace = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(trace));
        assertFalse(trace.toString().contains("hunter2"), trace.toString());
    }

    @Test
    void aServerUrlEndingInV1IsTakenAsIs() {
        assertEquals(URI.create(url + "/v1"), new RemoteServer(URI.create(url + "/v1/"), null).base());
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(URI.create(url + "/v1/")).build())) {
            assertEquals(Set.of(Capability.CHAT), fornax.open("qwen3-4b").capabilities());
        }
    }

    /** A body that isn't the server's JSON error is the status alone, never repeated; one that isn't JSON at all, fornax-api's words. */
    @Test
    void aServerThatFailsOrAnswersWithoutJsonIsTyped() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(ServerFailedException.class, () -> fornax.open("broken"));
            assertEquals(url + "/v1: HTTP 500", e.getMessage());
            assertEquals(500, e.status());
            assertNull(e.code());
            assertNull(e.serverMessage(), "oops isn't the server's JSON error");
            assertInstanceOf(IllegalStateException.class, e, "as before");
            var g = assertThrows(UnexpectedReplyException.class, () -> fornax.open("garbled"));
            assertTrue(g.getMessage().startsWith(url + "/v1 answered with something that isn't JSON: "), g.getMessage());
            assertFalse(g.getMessage().contains("<html>"), "not the body itself");
        }
    }

    @Test
    void aServerLostAfterOpeningFailsCallsAsUnreachable() {
        try (Fornax fornax = remote()) {
            Chat chat = fornax.chat("qwen3-4b");
            server.stop(0);
            var e = assertThrows(ServerUnreachableException.class, () -> chat.chat(List.of(Message.user("hi"))));
            assertTrue(e.getMessage().startsWith("can't connect to " + url + "/v1"), e.getMessage());
            var a = assertThrows(ExecutionException.class,
                    () -> chat.chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerUnreachableException.class, a.getCause());
        }
    }

    /** Images (sync and async) and speech take their own ways to the server: lost, they fail as a chat does. */
    @Test
    void aServerLostAfterOpeningFailsImagesAndSpeechAsUnreachable() {
        try (Fornax fornax = remote()) {
            ImageMaker maker = fornax.imageMaker("flux2-klein");
            Speaker speaker = fornax.speaker("kokoro");
            server.stop(0);
            var e = assertThrows(ServerUnreachableException.class, () -> maker.generate("a kiln"));
            assertTrue(e.getMessage().startsWith("can't connect to " + url + "/v1"), e.getMessage());
            var a = assertThrows(ExecutionException.class,
                    () -> maker.generateAsync(ImageRequest.of("a kiln")).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerUnreachableException.class, a.getCause());
            assertTrue(a.getCause().getMessage().startsWith("can't connect to " + url + "/v1"), a.getCause().getMessage());
            var s = assertThrows(ServerUnreachableException.class, () -> speaker.speak("Hi"));
            assertTrue(s.getMessage().startsWith("can't connect to " + url + "/v1"), s.getMessage());
        }
    }

    @Test
    void aServerErrorFailsAnAsyncChatWithTheLocalException() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(ExecutionException.class,
                    () -> fornax.chat("gone").chatAsync(List.of(Message.user("hi"))).get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, e.getCause());
            assertEquals("no model gone here", e.getCause().getMessage());
        }
    }

    @Test
    void anInterruptedCallIsCancelledAndKeepsTheInterrupt() {
        try (Fornax fornax = remote()) {
            Chat chat = fornax.chat("slow");
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> chat.chat(List.of(Message.user("take your time"))));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally { Thread.interrupted(); }
        }
    }

    @Test
    void emptyInputIsRefusedBeforeAnyCall() {
        try (Fornax fornax = remote()) {
            assertThrows(IllegalArgumentException.class, () -> fornax.chat("qwen3-4b").chat(List.of()));
            assertThrows(IllegalArgumentException.class, () -> fornax.embedder("qwen3-embedding-0.6b").embed(List.of()));
            assertThrows(IllegalArgumentException.class, () -> fornax.embedder("qwen3-embedding-0.6b").embed(List.of("")));
            Transcriber t = fornax.transcriber("whisper-base.en");
            assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[0], 16000));
            var e = assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[] {0}, 0));
            assertEquals("sampleRate must be from 8000 to 384000 Hz, not 0", e.getMessage());
            assertFalse(seen.keySet().stream().anyMatch(p -> !p.startsWith("/v1/models") && !p.equals("auth")),
                    seen.keySet().toString());
        }
    }

    /**
     * A transcription's words are verbose_json's {@code words}, in order, each word's times as sent: asked for with
     * nothing more than verbose_json, as a server fills them for a Whisper model (and refuses
     * {@code timestamp_granularities} for Qwen3-ASR). A reply without them, or with none, from Qwen3-ASR or a server
     * from before words, has no words.
     */
    @Test
    void aTranscriptionsWordsAreTheRepliesWithTheirTimes() throws Exception {
        HttpServer b = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        b.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        var body = new AtomicReference<String>();
        var asked = new AtomicReference<String>();
        b.createContext("/", ex -> {
            asked.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            send(ex, 200, body.get());
        });
        b.start();
        var server = new RemoteServer(URI.create("http://127.0.0.1:" + b.getAddress().getPort()), null);
        try {
            var m = server.new RemoteModel("m", EnumSet.of(Capability.TRANSCRIPTION));
            body.set("{\"text\":\" Hello, kiln. \",\"language\":\"english\",\"words\":[{\"word\":\"Hello,\",\"start\":0,"
                    + "\"end\":0.1},{\"word\":\"kiln.\",\"start\":0.30000000000000004,\"end\":12}]}");
            assertEquals(new Transcription("Hello, kiln.", "en", List.of(new Transcription.Word("Hello,", 0, 0.1),
                    new Transcription.Word("kiln.", 0.30000000000000004, 12))), m.transcribe(new float[16000], 16000));
            assertTrue(asked.get().contains("name=\"response_format\"\r\n\r\nverbose_json\r\n"), asked.get());
            assertFalse(asked.get().contains("timestamp_granularities"), asked.get());
            for (String reply : List.of("{\"text\":\"Hi.\"}", "{\"text\":\"Hi.\",\"words\":null}",
                    "{\"text\":\"Hi.\",\"words\":[]}")) {
                body.set(reply);
                assertEquals(new Transcription("Hi.", null), m.transcribe(new float[16000], 16000), reply);
            }
            // as many words as the text has characters, and times sent as whole numbers, are still words
            body.set("{\"text\":\"Hi\",\"words\":[{\"word\":\"H\",\"start\":0,\"end\":1},"
                    + "{\"word\":\"i\",\"start\":1,\"end\":12345678901234}]}");
            assertEquals(List.of(new Transcription.Word("H", 0, 1), new Transcription.Word("i", 1, 12345678901234.0)),
                    m.transcribe(new float[16000], 16000).words());
            // a word's probability where the server sends it (one from before it doesn't), and none that isn't one
            body.set("{\"text\":\"Hi there\",\"words\":[{\"word\":\"Hi\",\"start\":0,\"end\":1,\"probability\":0.25},"
                    + "{\"word\":\"there\",\"start\":1,\"end\":2,\"probability\":1}]}");
            assertEquals(List.of(new Transcription.Word("Hi", 0, 1, 0.25), new Transcription.Word("there", 1, 2, 1.0)),
                    m.transcribe(new float[16000], 16000).words());
            for (String p : List.of("1.5", "-0.1", "\"high\"")) {
                body.set("{\"text\":\"Hi\",\"words\":[{\"word\":\"Hi\",\"start\":0,\"end\":1,\"probability\":" + p + "}]}");
                assertThrows(UnexpectedReplyException.class, () -> m.transcribe(new float[16000], 16000), p);
            }
        } finally {
            server.close();
            b.stop(0);
            ((ExecutorService) b.getExecutor()).shutdownNow();
        }
    }

    /**
     * No server transcribes live audio yet: listening to one is refused before anything is sent, as a feature an older
     * server lacks is, naming the server; a model that doesn't transcribe is refused for that first.
     */
    @Test
    void listeningToAServerIsRefusedWithNothingSent() {
        try (Fornax fornax = remote()) {
            Transcriber t = fornax.transcriber("whisper-base.en");
            seen.clear();
            var e = assertThrows(UnsupportedByServerException.class, () -> t.listen(ListenOptions.of(48000), ev -> {}));
            assertEquals("listen", e.feature());
            assertTrue(e.getMessage().contains("has no live transcription"), e.getMessage());
            assertEquals(Map.of(), seen, "nothing sent");
            var chat = (Transcriber) fornax.chat("qwen3-4b");   // the handle implements every interface
            assertThrows(UnsupportedCapabilityException.class, () -> chat.listen(ListenOptions.of(48000), ev -> {}));
        }
    }

    /** A word's own checks: a time negative or not finite, or an end before its start, isn't a word's. */
    @Test
    void aWordsTimesAreFiniteFromZeroAndInOrder() {
        assertEquals(1.5, new Transcription.Word("kiln", 1.5, 1.5).end(), "a word may take no time");
        for (double[] t : new double[][] {{-0.01, 1}, {1, 0.5}, {Double.NaN, 1}, {0, Double.NaN},
                {0, Double.POSITIVE_INFINITY}, {Double.NEGATIVE_INFINITY, 0}})
            assertThrows(IllegalArgumentException.class, () -> new Transcription.Word("kiln", t[0], t[1]),
                    java.util.Arrays.toString(t));
        assertThrows(NullPointerException.class, () -> new Transcription.Word(null, 0, 1));
        var words = new java.util.ArrayList<>(List.of(new Transcription.Word("kiln", 0, 1)));
        var t = new Transcription("kiln", "en", words);
        words.clear();
        assertEquals(1, t.words().size(), "a copy, not the list given");
    }

    @Test
    void transcribingWithNoLanguageLeavesItToTheServer() {
        try (Fornax fornax = remote()) {
            var t = fornax.transcriber("whisper-base.en").transcribe(new float[] {0}, 16000);
            assertEquals(new Transcription("hello", "en"), t);
            assertFalse(seen.get("/v1/audio/transcriptions").contains("name=\"language\""));
        }
    }

    @Test
    void aModelWithNoTraitsSaysSo() {
        var e = new UnsupportedCapabilityException("m", Capability.CHAT, Set.of());
        assertEquals("m has no CHAT; it has none", e.getMessage());
    }

    @Test
    void namesTheTraitsAModelHasInTheirOrder() {
        var e = new UnsupportedCapabilityException("m", Capability.CHAT,
                new LinkedHashSet<>(List.of(Capability.EMBEDDING, Capability.VISION)));
        assertEquals("m has no CHAT; it has VISION, EMBEDDING", e.getMessage());
    }

    @Test
    void aFactoryThatFailsLeavesNoProviderOpen(@TempDir Path dir) throws Exception {
        Path services = dir.resolve("META-INF/services/" + LocalProvider.Factory.class.getName());
        Files.createDirectories(services.getParent());
        Files.writeString(services, FakeProvider.Failing.class.getName() + "\n");   // after the test's own Factory
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        int before = FakeProvider.closed.get();
        try (var loader = new URLClassLoader(new java.net.URL[] {dir.toUri().toURL()}, old)) {
            t.setContextClassLoader(loader);
            FakeProvider.events.clear();
            try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
                var e = assertThrows(IllegalStateException.class, () -> fornax.open("echo"));
                assertEquals("can't start", e.getMessage());
                assertEquals(before + 1, FakeProvider.closed.get());
                assertEquals(List.of("provider echo", "pool"), FakeProvider.events, "the shared state made already is closed too");
            }
            assertEquals(before + 1, FakeProvider.closed.get());
        } finally { t.setContextClassLoader(old); }
    }

    @Test
    void closingGoesOnPastAProviderThatFailsToClose() {
        var config = FornaxConfig.builder().server(url).local("echo").build();
        Fornax fornax = Fornax.open(config);
        fornax.chat("echo");
        Chat remoteChat = fornax.chat("qwen3-4b");
        var failure = new IllegalStateException("can't unload");
        FakeProvider.closeFails = failure;
        try {
            assertSame(failure, assertThrows(IllegalStateException.class, fornax::close));
        } finally { FakeProvider.closeFails = null; }
        var e = assertThrows(IllegalStateException.class, () -> remoteChat.chat(List.of(Message.user("hi"))));
        assertEquals("this Fornax is closed", e.getMessage());
    }

    /** Registers {@link FakeProvider.Second} after the test's own factory, for {@code body}, then puts things back. */
    static void withASecondEngine(Path dir, Runnable body) throws Exception {
        Path services = dir.resolve("META-INF/services/" + LocalProvider.Factory.class.getName());
        Files.createDirectories(services.getParent());
        Files.writeString(services, FakeProvider.Second.class.getName() + "\n");
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        try (var loader = new URLClassLoader(new java.net.URL[] {dir.toUri().toURL()}, old)) {
            t.setContextClassLoader(loader);
            body.run();
        } finally { t.setContextClassLoader(old); }
    }

    static FakeProvider.Pool poolOf(Fornax fornax, String model) { return ((FakeProvider.Echo) fornax.open(model)).pool(); }

    @Test
    void theProvidersOfOneFornaxShareItsState(@TempDir Path dir) throws Exception {
        withASecondEngine(dir, () -> {
            try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
                assertSame(poolOf(fornax, "echo"), poolOf(fornax, "echo2"));
            }
        });
    }

    @Test
    void twoFornaxOpenedWithOneConfigHaveTheirOwnState() {
        var config = FornaxConfig.local();
        Fornax a = Fornax.open(config);
        try (Fornax b = Fornax.open(config)) {
            FakeProvider.Pool pa = poolOf(a, "echo"), pb = poolOf(b, "echo");
            assertNotSame(pa, pb);
            a.close();
            assertTrue(pa.closed);
            assertFalse(pb.closed, "closing one leaves the other's models loaded");
        } finally { a.close(); }
    }

    @Test
    void sharedStateClosesAfterTheProvidersEvenWhenOneFailsToClose(@TempDir Path dir) throws Exception {
        withASecondEngine(dir, () -> {
            Fornax fornax = Fornax.open(FornaxConfig.local());
            FakeProvider.Pool pool = poolOf(fornax, "echo");
            FakeProvider.events.clear();
            var failure = new IllegalStateException("can't unload");
            FakeProvider.closeFails = failure;
            try {
                assertSame(failure, assertThrows(IllegalStateException.class, fornax::close));
            } finally { FakeProvider.closeFails = null; }
            assertEquals(List.of("provider echo", "provider echo2", "pool"), FakeProvider.events);
            assertTrue(pool.closed);
        });
    }

    @Test
    void aClosedFornaxRefusesNewModels() {
        Fornax fornax = remote();
        fornax.close();
        fornax.close();
        assertThrows(IllegalStateException.class, () -> fornax.open("qwen3-4b"));
    }

    @Test
    void capabilityInterfacesMapToTraits() {
        assertEquals(Capability.CHAT, Capability.of(Chat.class));
        assertEquals(Embedder.class, Capability.EMBEDDING.api());
        assertEquals(Capability.VIDEO, Capability.of(VideoMaker.class));
        assertEquals("fornax-sd", Capability.VIDEO.module());
        assertThrows(IllegalArgumentException.class, () -> Capability.of(String.class));
        assertNull(Capability.fromWire("telepathy"));
        assertEquals(Capability.AUDIO_INPUT, Capability.fromWire("audio_input"));
        assertEquals(Capability.OCR, Capability.fromWire("ocr"));
        assertEquals(Capability.TRANSLATION, Capability.fromWire("translation"));
        assertEquals(Capability.WORD_TIMES, Capability.fromWire("word_times"));
        assertNull(Capability.WORD_TIMES.api(), "a trait of how a model transcribes, not a way to call it");
        assertEquals(Capability.LANGUAGE, Capability.fromWire("language"));
        assertNull(Capability.LANGUAGE.api(), "what a transcription takes, not a way to call it");
    }

    @Test
    void drawsOnAServerAsPngsOfTheirOwnSize() {
        try (Fornax fornax = remote()) {
            ImageMaker maker = fornax.imageMaker("flux2-klein");
            List<Image> images = maker.generate(ImageRequest.of("a kiln").withSize(512, 256).withN(2).withSteps(4)
                    .withCfgScale(1.5).withSeed(7));
            assertEquals(2, images.size());
            assertArrayEquals(png(32, 16), images.getFirst().png());
            assertEquals(32, images.getFirst().width());
            assertEquals(16, images.getFirst().height());
            assertEquals(Map.of("model", "flux2-klein", "prompt", "a kiln", "n", 2L, "size", "512x256", "response_format", "b64_json",
                    "steps", 4L, "cfg_scale", 1.5, "seed", 7L), Json.parse(seen.get("/v1/images/generations")));
            assertEquals(32, maker.generate("a kiln").width());   // the first of what it sent
            assertEquals(Map.of("model", "flux2-klein", "prompt", "a kiln", "n", 1L, "size", "1024x1024", "response_format", "b64_json"),
                    Json.parse(seen.get("/v1/images/generations")), "what it leaves to the model isn't sent");
        }
    }

    /**
     * Another text encoder is sent as Fornax4j Server's {@code text_encoder}, in a draw's JSON and an edit's form, and
     * only when the request names one (#758).
     */
    @Test
    void aTextEncoderIsSentByBothImageRoutesOnlyWhenNamed() {
        try (Fornax fornax = remote()) {
            fornax.imageMaker("flux2-klein").generate(ImageRequest.of("a kiln").withTextEncoder("someone/enc-GGUF:Q8_0"));
            assertEquals("someone/enc-GGUF:Q8_0", Json.map(Json.parse(seen.get("/v1/images/generations"))).get("text_encoder"));
            var edit = ImageEditRequest.of("a kiln", List.of(Image.of(png(32, 16))));
            fornax.imageEditor("editor").edit(edit.withTextEncoder("/models/enc.gguf"));
            assertTrue(seen.get("/v1/images/edits").contains("name=\"text_encoder\"\r\n\r\n/models/enc.gguf\r\n"),
                    seen.get("/v1/images/edits"));
            fornax.imageEditor("editor").edit(edit);
            assertFalse(seen.get("/v1/images/edits").contains("text_encoder"), "the model's own: not sent");
            // refused before anything is sent, as a server refuses it
            seen.clear();
            assertEquals("text_encoder has a control character in it", assertThrows(IllegalArgumentException.class,
                    () -> fornax.imageEditor("editor").edit(edit.withTextEncoder("a\nb"))).getMessage());
            assertFalse(seen.containsKey("/v1/images/edits"));
        }
    }

    /**
     * Upsampling is sent as Fornax4j Server's {@code upsample}, in a draw's JSON and an edit's form, only when asked
     * for; each image of the reply carries the server's {@code revised_prompt}, and one not upsampled none. A
     * revised_prompt that isn't a string is the server's fault (#825).
     */
    @Test
    void upsampleIsSentByBothImageRoutesOnlyWhenAskedAndEachImageSaysWhatWasDrawn() {
        try (Fornax fornax = remote()) {
            var drawn = fornax.imageMaker("flux2-klein").generate(ImageRequest.of("a kiln").withN(2).withUpsample(true));
            assertEquals(Boolean.TRUE, Json.map(Json.parse(seen.get("/v1/images/generations"))).get("upsample"));
            assertEquals(List.of("upsampled \u00e9", "upsampled \u00e9"), drawn.stream().map(Image::revisedPrompt).toList());
            var plain = fornax.imageMaker("flux2-klein").generate(ImageRequest.of("a kiln").withUpsample(false));
            assertFalse(seen.get("/v1/images/generations").contains("upsample"), "not upsampled: not sent");
            assertNull(plain.getFirst().revisedPrompt());

            var edit = ImageEditRequest.of("a kiln", List.of(Image.of(png(32, 16))));
            var edited = fornax.imageEditor("editor").edit(edit.withUpsample(true));
            assertTrue(seen.get("/v1/images/edits").contains("name=\"upsample\"\r\n\r\ntrue\r\n"), seen.get("/v1/images/edits"));
            assertEquals("upsampled", edited.getFirst().revisedPrompt());
            assertNull(fornax.imageEditor("editor").edit(edit).getFirst().revisedPrompt());
            assertFalse(seen.get("/v1/images/edits").contains("upsample"), "not upsampled: not sent");

            var bad = assertThrows(UnexpectedReplyException.class,
                    () -> fornax.imageMaker("bad-revised").generate(ImageRequest.of("a kiln")));
            assertTrue(bad.getMessage().contains("revised_prompt that isn't a string"), bad.getMessage());
        }
    }

    @Test
    void anAsyncImageIsTheSyncOne() throws Exception {
        try (Fornax fornax = remote()) {
            var images = fornax.imageMaker("flux2-klein").generateAsync(ImageRequest.of("a kiln").withN(2)).get(10, TimeUnit.SECONDS);
            assertEquals(2, images.size());
            var refused = assertThrows(ExecutionException.class,
                    () -> fornax.imageMaker("refused").generateAsync(ImageRequest.of("a kiln")).get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, refused.getCause());
            var failed = assertThrows(ExecutionException.class,
                    () -> fornax.imageMaker("gpu-failed").generateAsync(ImageRequest.of("a kiln")).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ModelFailedException.class, failed.getCause());
            assertEquals(ModelFailedException.FAILED, failed.getCause().getMessage());
        }
    }

    /**
     * A server's draw or edit, async, is streamed: its progress comments are told, other comments and events passed
     * over, and its images are the completed events'. An older server answers whole: progress is told nothing. A null
     * listener is refused.
     */
    @Test
    void aServersImageTellsItsProgress() throws Exception {
        try (Fornax fornax = remote()) {
            List<Progress> heard = new java.util.concurrent.CopyOnWriteArrayList<>();
            ImageMaker maker = fornax.imageMaker("flux2-klein");
            var drawn = maker.generateAsync(ImageRequest.of("a kiln").withN(2).withUpsample(true), heard::add)
                    .get(10, TimeUnit.SECONDS);
            assertEquals(2, drawn.size());
            assertEquals("upsampled \u00e9", drawn.getFirst().revisedPrompt());
            assertEquals(Boolean.TRUE, Json.map(Json.parse(seen.get("/v1/images/generations"))).get("stream"));
            assertEquals(List.of(new Progress(1, 2, "Image 1 of 2"), new Progress(2, 2, "Image 2 of 2")), heard);
            heard.clear();
            var edit = ImageEditRequest.of("a kiln", List.of(Image.of(png(32, 16))));
            ImageEditor editor = fornax.imageEditor("editor");
            assertEquals(1, editor.editAsync(edit, heard::add).get(10, TimeUnit.SECONDS).size());
            assertEquals(List.of(new Progress(1, 1, "Image 1 of 1")), heard);
            assertFalse(editor.edit(edit).isEmpty());
            assertFalse(seen.get("/v1/images/edits").contains("name=\"stream\""), "a call that waits isn't streamed");
            heard.clear();
            assertEquals(2, fornax.imageMaker("old-server").generateAsync(ImageRequest.of("a kiln").withN(2), heard::add)
                    .get(10, TimeUnit.SECONDS).size());
            assertEquals(List.of(), heard);
            assertThrows(NullPointerException.class, () -> maker.generateAsync(ImageRequest.of("a kiln"), null));
            assertThrows(NullPointerException.class, () -> editor.editAsync(edit, null));
        }
    }

    /**
     * A streamed draw that fails part-way fails with the error event's exception; one cut short before [DONE] lost its
     * connection; one whose listener throws fails with that; and one refused with a status before the stream began
     * fails as an unstreamed one would, a 429 with its Retry-After.
     */
    @Test
    void aStreamedImageThatFailsFailsTheFuture() throws Exception {
        try (Fornax fornax = remote()) {
            var midstream = assertThrows(ExecutionException.class, () -> fornax.imageMaker("image-midstream")
                    .generateAsync(ImageRequest.of("a kiln"), p -> {}).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerFailedException.class, midstream.getCause());
            assertTrue(midstream.getCause().getMessage().contains("out of memory"), midstream.getCause().getMessage());
            var cut = assertThrows(ExecutionException.class, () -> fornax.imageMaker("image-cut")
                    .generateAsync(ImageRequest.of("a kiln"), p -> {}).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerUnreachableException.class, cut.getCause());
            var listenerFailed = new IllegalStateException("the listener failed");
            var thrown = assertThrows(ExecutionException.class, () -> fornax.imageMaker("flux2-klein")
                    .generateAsync(ImageRequest.of("a kiln"), p -> { throw listenerFailed; }).get(10, TimeUnit.SECONDS));
            assertSame(listenerFailed, thrown.getCause());
            var busy = assertThrows(ExecutionException.class, () -> fornax.imageMaker("busy-image")
                    .generateAsync(ImageRequest.of("a kiln"), p -> {}).get(10, TimeUnit.SECONDS));
            assertEquals(java.time.Duration.ofSeconds(7), assertInstanceOf(ServerBusyException.class, busy.getCause()).retryAfter(),
                    "a status before the stream is read as a whole reply's, its Retry-After too");
        }
    }

    @Test
    void cancellingAnImageHangsUp() throws Exception {
        try (Fornax fornax = remote()) {
            var images = fornax.imageMaker("slow").generateAsync(ImageRequest.of("take your time"));
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
            assertTrue(images.cancel(true));
            assertThrows(CancellationException.class, images::join);
            assertTrue(slowAborted.await(10, TimeUnit.SECONDS), "the request went on after the future was cancelled");
        }
    }

    @Test
    void closingCutsOffAnImageUnderWay() throws Exception {
        Fornax fornax = remote();
        var images = fornax.imageMaker("slow").generateAsync(ImageRequest.of("take your time"));
        assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
        fornax.close();
        var e = assertThrows(ExecutionException.class, () -> images.get(10, TimeUnit.SECONDS));
        assertEquals("this Fornax is closed", e.getCause().getMessage());
    }

    @Test
    void anImageThatIsntAPngIsTheServersFault() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(UnexpectedReplyException.class, () -> fornax.imageMaker("garbled-image").generate("a kiln"));
            assertTrue(e.getMessage().endsWith("answered with an image that isn't a PNG"), e.getMessage());
            var url = assertThrows(UnexpectedReplyException.class, () -> fornax.imageMaker("url-image").generate("a kiln"));
            assertTrue(url.getMessage().endsWith("answered with an image that isn't b64_json"), url.getMessage());
            var b64 = assertThrows(UnexpectedReplyException.class, () -> fornax.imageMaker("bad-base64").generate("a kiln"));
            assertTrue(b64.getMessage().contains("answered with an image that isn't base64: "), b64.getMessage());
        }
    }

    /** A reply without the n images asked for isn't an answer: not a short or empty list, nor a surplus to pick from. */
    @Test
    void imagesOtherThanTheNAskedForAreTheServersFault() throws Exception {
        try (Fornax fornax = remote()) {
            for (String model : List.of("no-images", "not-an-object", "images-not-a-list")) {
                var e = assertThrows(UnexpectedReplyException.class, () -> fornax.imageMaker(model).generate("a kiln"), model);
                assertTrue(e.getMessage().endsWith("answered with no images"), e.getMessage());
            }
            var shortOne = assertThrows(UnexpectedReplyException.class,
                    () -> fornax.imageMaker("short-images").generate(ImageRequest.of("a kiln").withN(3)));
            assertTrue(shortOne.getMessage().endsWith("answered with 2 of the 3 images asked for"), shortOne.getMessage());
            var extra = assertThrows(UnexpectedReplyException.class,
                    () -> fornax.imageMaker("extra-images").generate(ImageRequest.of("a kiln").withN(2)));
            assertTrue(extra.getMessage().endsWith("answered with 3 images, not the 2 asked for"), extra.getMessage());
            var async = assertThrows(ExecutionException.class, () -> fornax.imageMaker("short-images")
                    .generateAsync(ImageRequest.of("a kiln").withN(2)).get(10, TimeUnit.SECONDS));
            assertInstanceOf(UnexpectedReplyException.class, async.getCause());
            assertTrue(async.getCause().getMessage().endsWith("answered with 1 of the 2 images asked for"), async.getCause().getMessage());
            assertEquals(3, fornax.imageMaker("flux2-klein").generate(ImageRequest.of("a kiln").withN(3)).size());
        }
    }

    @Test
    void speechThatIsntAWavIsTheServersFault() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(UnexpectedReplyException.class, () -> fornax.speaker("garbled-image").speak("Hi"));
            assertTrue(e.getMessage().endsWith("answered with something that isn't speech: not a WAV file"), e.getMessage());
        }
    }

    @Test
    void speaksOnAServerAsTheSamplesOfItsWav() {
        try (Fornax fornax = remote()) {
            Speech s = fornax.speaker("kokoro").speak("Hello there.", "alloy", 1.5f);
            assertArrayEquals(new float[] {0, 16384 / 32768f, -32767 / 32768f}, s.samples());   // as 16 bits, read back
            assertEquals(24000, s.sampleRate());
            assertNull(s.timing(), "a server doesn't report where its time went");
            assertEquals(Map.of("model", "kokoro", "input", "Hello there.", "voice", "alloy", "speed", 1.5, "response_format", "wav"),
                    Json.parse(seen.get("/v1/audio/speech")));
            fornax.speaker("kokoro").speak("Hi");
            assertEquals(Map.of("model", "kokoro", "input", "Hi", "response_format", "wav"), Json.parse(seen.get("/v1/audio/speech")),
                    "no voice or speed: the model's own");
            fornax.speaker("kokoro").speak("Hi", "af_heart", -0f);
            assertEquals(Map.of("model", "kokoro", "input", "Hi", "voice", "af_heart", "response_format", "wav"),
                    Json.parse(seen.get("/v1/audio/speech")), "-0 is 0, the model's own pace, as Requests.speed has it");
        }
    }

    /**
     * A server from before streamed speech ignores stream_format and sends its WAV: the speech comes as one chunk, the
     * whole text's. The request asks for the stream, with no response_format (a stream's is PCM; the old server's WAV is
     * its default).
     */
    @Test
    void streamedSpeechFromAServerThatDoesntStreamIsOneChunk() throws Exception {
        try (Fornax fornax = remote()) {
            List<SpeechChunk> chunks = new java.util.concurrent.CopyOnWriteArrayList<>();
            fornax.speaker("kokoro").speakAsync(" Hello there. Bye. ", "alloy", 0, 16000, chunks::add).get(5, TimeUnit.SECONDS);
            assertEquals(1, chunks.size());
            assertEquals("Hello there. Bye.", chunks.getFirst().text());
            assertEquals(new Progress(1, 1, "Part 1 of 1"), chunks.getFirst().progress(), "the whole text: piece 1 of 1");
            assertArrayEquals(new float[] {0, 16384 / 32768f, -32767 / 32768f}, chunks.getFirst().samples());
            assertEquals(24000, chunks.getFirst().sampleRate(), "the WAV's own");
            assertEquals(Map.of("model", "kokoro", "input", " Hello there. Bye. ", "voice", "alloy", "sample_rate", 16000L,
                    "stream_format", "sse"), Json.parse(seen.get("/v1/audio/speech")));
        }
    }

    @Test
    void streamedSpeechTheServerRefusesFailsTheFuture() {
        try (Fornax fornax = remote()) {
            var refused = assertThrows(ExecutionException.class,
                    () -> fornax.speaker("refused").speakAsync("Hi", "x", 0, 0, c -> {}).get(5, TimeUnit.SECONDS));
            assertEquals("kokoro has no voice x; its voices: af_heart", assertInstanceOf(IllegalArgumentException.class,
                    refused.getCause()).getMessage());
            var garbled = assertThrows(ExecutionException.class,
                    () -> fornax.speaker("garbled-image").speakAsync("Hi", null, 0, 0, c -> {}).get(5, TimeUnit.SECONDS));
            assertInstanceOf(UnexpectedReplyException.class, garbled.getCause());
            seen.clear();
            assertThrows(IllegalArgumentException.class, () -> fornax.speaker("kokoro").speakAsync("Hi", null, 0, 96000, c -> {}));
            assertThrows(UnsupportedCapabilityException.class, () -> fornax.speaker("qwen3-4b").speakAsync("Hi", null, 0, 0, c -> {}));
            assertFalse(seen.containsKey("/v1/audio/speech"), "refused before it is sent");
        }
    }

    /**
     * A speech stream as it is read: data over several lines, comments and other events passed over, the error event as
     * the exception it stands for, and what isn't its events (not JSON, a delta without audio, audio that isn't 16-bit
     * PCM, a stream cut off before speech.audio.done) as the server's fault or a lost connection.
     */
    @Test
    void aSpeechStreamIsReadAsItsEventsAndAnythingElseRefused() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            String one = java.util.Base64.getEncoder().encodeToString(new byte[] {0, 0x40, 1, (byte) 0x80});
            List<SpeechChunk> chunks = new java.util.concurrent.CopyOnWriteArrayList<>();
            server.speechEvents(sse(": keep-alive\n\nevent: x\nid: 1\ndata: {\"type\":\"speech.audio.delta\",\n"
                    + "data: \"audio\":\"" + one + "\",\"text\":\"Hi.\"}\n\ndata: {\"type\":\"other\"}\n\ndata: null\n\n"
                    + "data: {\"type\":\"speech.audio.done\"}\n\ndata: {\"type\":\"speech.audio.delta\"}\n\n"),
                    16000, null, new SpeechStream(chunks::add));
            assertEquals(1, chunks.size(), "nothing after speech.audio.done is read");
            assertArrayEquals(new float[] {16384 / 32768f, -32767 / 32768f}, chunks.getFirst().samples());
            assertEquals(16000, chunks.getFirst().sampleRate());
            assertEquals("Hi.", chunks.getFirst().text());
            assertEquals(0, chunks.getFirst().piece(), "a server from before pieces were numbered: unknown");
            assertEquals(0, chunks.getFirst().pieces());

            String delta = "data: {\"type\":\"speech.audio.delta\",\"audio\":\"" + one + "\"}\n\n";
            assertEquals(ModelFailedException.FAILED, assertThrows(ModelFailedException.class, () -> server.speechEvents(sse(delta
                    + "data: {\"error\":{\"message\":\"" + ModelFailedException.FAILED + "\",\"code\":\"model_failed\"}}\n\n"),
                    16000, null, new SpeechStream(c -> {}))).getMessage());
            for (String bad : List.of("data: <html>\n\n", "data: {\"type\":\"speech.audio.delta\"}\n\n",
                    "data: {\"type\":\"speech.audio.delta\",\"audio\":\"not base64!\"}\n\n",
                    "data: {\"type\":\"speech.audio.delta\",\"audio\":\"AAAA\"}\n\n")) {   // three bytes: not 16-bit samples
                var e = assertThrows(UnexpectedReplyException.class, () -> server.speechEvents(sse(bad), 16000, null, new SpeechStream(c -> {})), bad);
                assertFalse(e.getMessage().contains("<html>"), "in this client's words, not the reply's");
            }
            assertThrows(IOException.class, () -> server.speechEvents(sse(delta), 16000, null, new SpeechStream(c -> {})),
                    "ended before speech.audio.done: a lost connection, not the whole speech");
            var stopped = new SpeechStream(c -> {});
            stopped.cancel(true);
            server.speechEvents(sse(delta), 16000, null, stopped);   // done already: it returns at the first chunk, as nothing is wanted
        } finally { server.close(); }
    }

    /**
     * Each delta's piece and count, Fornax4j's own beside OpenAI's fields, read as the chunk's; numbers that aren't a
     * progress (not whole, out of range, a count that changes, a piece that doesn't follow the one before) are the
     * server's fault, as a progress bar must never go back.
     */
    @Test
    void aSpeechStreamsPiecesAreReadAndCheckedAsAProgress() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            String one = java.util.Base64.getEncoder().encodeToString(new byte[] {0, 0x40});
            java.util.function.BiFunction<Object, Object, String> delta = (piece, pieces) ->
                    "data: {\"type\":\"speech.audio.delta\",\"audio\":\"" + one + "\",\"text\":\"Hi.\""
                    + (piece == null ? "" : ",\"piece\":" + piece) + (pieces == null ? "" : ",\"pieces\":" + pieces) + "}\n\n";
            String done = "data: {\"type\":\"speech.audio.done\"}\n\n";
            List<SpeechChunk> chunks = new java.util.concurrent.CopyOnWriteArrayList<>();
            server.speechEvents(sse(delta.apply(1, 2) + delta.apply(2.0, 2) + done), 16000, null, new SpeechStream(chunks::add));
            assertEquals(List.of(new Progress(1, 2, "Part 1 of 2"), new Progress(2, 2, "Part 2 of 2")),
                    chunks.stream().map(SpeechChunk::progress).toList());

            chunks.clear();
            server.speechEvents(sse(delta.apply(1, null) + delta.apply(2, null) + done), 16000, null, new SpeechStream(chunks::add));
            assertEquals(List.of("1/0", "2/0"), chunks.stream().map(c -> c.piece() + "/" + c.pieces()).toList(),
                    "a piece's number without their count");

            // each delta's speed_method, else the header's: one it doesn't know, or none, is the header's (#993)
            java.util.function.Function<String, String> said = m -> "data: {\"type\":\"speech.audio.delta\",\"audio\":\""
                    + one + "\",\"text\":\"Hi.\"" + (m == null ? "" : ",\"speed_method\":" + m) + "}\n\n";
            chunks.clear();
            server.speechEvents(sse(said.apply("\"stretch\"") + said.apply("\"warp\"") + said.apply(null) + said.apply("1") + done),
                    16000, SpeedMethod.NATIVE, new SpeechStream(chunks::add));
            assertEquals(java.util.Arrays.asList(SpeedMethod.STRETCH, SpeedMethod.NATIVE, SpeedMethod.NATIVE, SpeedMethod.NATIVE),
                    chunks.stream().map(SpeechChunk::speedMethod).toList());
            chunks.clear();
            server.speechEvents(sse(said.apply("\"warp\"") + done), 16000, null, new SpeechStream(chunks::add));
            assertNull(chunks.getFirst().speedMethod(), "neither says one it knows");

            for (String bad : List.of(delta.apply(1.5, 2), delta.apply(-1, 2), delta.apply("\"1\"", 2), delta.apply(1, 1e10),
                    delta.apply(1, "true"), delta.apply(0, 2), delta.apply(3, 2), delta.apply(1, 2) + delta.apply(2, 3),
                    delta.apply(2, 2) + delta.apply(1, 2), delta.apply(1, 2) + delta.apply(1, 2),
                    delta.apply(1, 2) + delta.apply(null, null), delta.apply(2, null) + delta.apply(1, null),
                    delta.apply(1, null) + delta.apply(null, null))) {
                var e = assertThrows(UnexpectedReplyException.class,
                        () -> server.speechEvents(sse(bad + done), 16000, null, new SpeechStream(c -> {})), bad);
                assertFalse(e.getMessage().contains("Hi."), "in this client's words, not the reply's");
            }
        } finally { server.close(); }
    }

    /**
     * Speech is read up to the stream's cap ({@link FornaxConfig.Builder#maxStreamEvent}): a delta past it, and an older
     * server's whole WAV past it, are the server's fault.
     */
    @Test
    void speechPastTheStreamsCapIsTheServersFault() throws Exception {
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[40]);
        var server = new RemoteServer(url, null, FornaxConfig.Timeouts.DEFAULT, 64);
        try {
            var e = assertThrows(UnexpectedReplyException.class, () -> server.speechEvents(sse("data: {\"type\":\"speech.audio.delta\","
                    + "\"audio\":\"" + audio + "\"}\n\ndata: {\"type\":\"speech.audio.done\"}\n\n"), 16000, null, new SpeechStream(c -> {})));
            assertTrue(e.getMessage().contains("more than 64 bytes"), e.getMessage());
        } finally { server.close(); }
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(url, "k1").maxStreamEvent(32).build())) {
            var whole = assertThrows(ExecutionException.class,
                    () -> fornax.speaker("kokoro").speakAsync("Hi", null, 0, 0, c -> {}).get(5, TimeUnit.SECONDS));
            assertTrue(assertInstanceOf(UnexpectedReplyException.class, whole.getCause()).getMessage().contains("speech of more than 32 bytes"),
                    whole.getCause().getMessage());
        }
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().server(url, "k1").maxStreamEvent(56).build())) {
            List<SpeechChunk> chunks = new java.util.concurrent.CopyOnWriteArrayList<>();
            fornax.speaker("kokoro").speakAsync("Hi", null, 0, 0, chunks::add).get(5, TimeUnit.SECONDS);
            assertEquals(3, chunks.getFirst().samples().length, "a WAV of 56 bytes, at the cap");
        }
    }

    private static java.io.InputStream sse(String events) {
        return new java.io.ByteArrayInputStream(events.getBytes(StandardCharsets.UTF_8));
    }

    /** A server's stream that doesn't say its rate can't be read as speech; a callback's exception fails the future with it. */
    @Test
    void streamedSpeechWithoutItsRateOrWithAFailingCallbackFails() {
        try (Fornax fornax = remote()) {
            var noRate = assertThrows(ExecutionException.class,
                    () -> fornax.speaker("no-images").speakAsync("Hi", null, 0, 0, c -> {}).get(5, TimeUnit.SECONDS));
            assertTrue(assertInstanceOf(UnexpectedReplyException.class, noRate.getCause()).getMessage().contains("X-Sample-Rate"),
                    noRate.getCause().getMessage());
            var thrown = new IllegalStateException("the player is closed");
            var failed = assertThrows(ExecutionException.class,
                    () -> fornax.speaker("kokoro").speakAsync("Hi", null, 0, 0, c -> { throw thrown; }).get(5, TimeUnit.SECONDS));
            assertSame(thrown, failed.getCause());
        }
    }

    @Test
    void asksAServerForSpeechAtARateAndChecksTheRateFirst() {
        try (Fornax fornax = remote()) {
            fornax.speaker("kokoro").speak("Hi", null, 0, 16000);
            assertEquals(Map.of("model", "kokoro", "input", "Hi", "sample_rate", 16000L, "response_format", "wav"),
                    Json.parse(seen.get("/v1/audio/speech")), "resampled by the server");
            fornax.speaker("kokoro").speak("Hi", null, 0, 0);
            assertEquals(Map.of("model", "kokoro", "input", "Hi", "response_format", "wav"), Json.parse(seen.get("/v1/audio/speech")),
                    "0: the model's own rate, left out");
            seen.clear();
            assertThrows(IllegalArgumentException.class, () -> fornax.speaker("kokoro").speak("Hi", null, 0, 96000));
            assertFalse(seen.containsKey("/v1/audio/speech"), "refused before it is sent");
        }
    }

    @Test
    void aSpeechTheServerRefusesIsTheRequestsFault() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(IllegalArgumentException.class, () -> fornax.speaker("refused").speak("Hi", "x"));
            assertEquals("kokoro has no voice x; its voices: af_heart", e.getMessage());
            var lost = assertThrows(ModelFailedException.class, () -> fornax.speaker("gpu-lost").speak("Hi"));
            assertEquals(ModelFailedException.DEVICE_LOST, lost.getMessage());
            assertEquals(ModelFailedException.FAILED,
                    assertThrows(ModelFailedException.class, () -> fornax.imageMaker("gpu-failed").generate("a kiln")).getMessage());
        }
    }

    @Test
    void imagesAndSpeechAreRefusedBeforeAnyCall() {
        try (Fornax fornax = remote()) {
            ImageMaker maker = fornax.imageMaker("flux2-klein");
            assertEquals("prompt is required", assertThrows(IllegalArgumentException.class, () -> maker.generate(" ")).getMessage());
            assertThrows(IllegalArgumentException.class, () -> maker.generate(ImageRequest.of("a").withSize(100, 100)));
            assertThrows(IllegalArgumentException.class, () -> maker.generateAsync(ImageRequest.of("a").withN(9)));
            assertThrows(IllegalArgumentException.class, () -> maker.generate(ImageRequest.of("a").withSeed(-1)));
            assertThrows(IllegalArgumentException.class, () -> maker.generate(ImageRequest.of("a").withCfgScale(Double.POSITIVE_INFINITY)));
            Speaker speaker = fornax.speaker("kokoro");
            assertThrows(IllegalArgumentException.class, () -> speaker.speak(""));
            assertThrows(IllegalArgumentException.class, () -> speaker.speak("Hi", "@/etc/passwd"));
            assertThrows(IllegalArgumentException.class, () -> speaker.speak("Hi", null, 5));
            assertFalse(seen.keySet().stream().anyMatch(p -> !p.startsWith("/v1/models") && !p.equals("auth")),
                    seen.keySet().toString());
        }
    }

    /** A server's model without the trait is refused before any call, by {@code as} and by a handle cast past it. */
    @Test
    void aServersModelWithoutImagesOrSpeechIsRefused() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(UnsupportedCapabilityException.class, () -> fornax.imageMaker("kokoro"));
            assertEquals("kokoro has no IMAGE; it has SPEECH", e.getMessage());
            assertThrows(UnsupportedCapabilityException.class, () -> fornax.speaker("slow"));
            ImageMaker maker = (ImageMaker) fornax.open("kokoro");   // a server's handle implements every interface
            assertThrows(UnsupportedCapabilityException.class, () -> maker.generate("a kiln"));
            assertThrows(UnsupportedCapabilityException.class, () -> maker.generateAsync(ImageRequest.of("a kiln")));
            assertThrows(UnsupportedCapabilityException.class, () -> ((Speaker) fornax.open("slow")).speak("Hi"));
            assertFalse(seen.containsKey("/v1/images/generations") || seen.containsKey("/v1/audio/speech"), seen.keySet().toString());
        }
    }

    @Test
    void aClosedFornaxsImagesAndSpeechRefuseCalls() {
        Fornax fornax = remote();
        ImageMaker maker = fornax.imageMaker("flux2-klein");
        Speaker speaker = fornax.speaker("kokoro");
        fornax.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> maker.generate("a")).getMessage());
        assertThrows(IllegalStateException.class, () -> maker.generateAsync(ImageRequest.of("a")));
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> speaker.speak("a")).getMessage());
    }

    @Test
    void imagesAndSpeechNameTheirModules() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertTrue(assertThrows(IllegalStateException.class, () -> fornax.imageMaker("flux2-klein")).getMessage()
                    .startsWith("No local provider for IMAGE: add org.fornax4j:fornax-sd"));
            assertTrue(assertThrows(IllegalStateException.class, () -> fornax.speaker("kokoro")).getMessage()
                    .startsWith("No local provider for SPEECH: add org.fornax4j:fornax-tts"));
            assertTrue(assertThrows(IllegalStateException.class, () -> fornax.videoMaker("ltx-2.5-distilled")).getMessage()
                    .startsWith("No local provider for VIDEO: add org.fornax4j:fornax-sd"));
        }
        assertEquals(Capability.IMAGE, Capability.of(ImageMaker.class));
        assertEquals(Speaker.class, Capability.SPEECH.api());
    }

    @Test
    void imagesAndSpeechHaveSizesThatMakeSense() {
        assertThrows(IllegalArgumentException.class, () -> new Image(new byte[0], 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Speech(new float[0], 0));
        assertEquals(0.5, new Speech(new float[12000], 24000).seconds());
        assertEquals(44 + 2 * 12000, new Speech(new float[12000], 24000).wav().length);
        var r = ImageRequest.of("p");
        assertEquals(new ImageRequest("p", 1024, 1024, 1, null, null, null), r);
        assertEquals(new ImageRequest("p", 64, 128, 3, 5, 2.0, 9L), r.withSize(64, 128).withN(3).withSteps(5).withCfgScale(2).withSeed(9));
        // the constructors of the releases before textEncoder still make a request with the model's own (#758)
        assertNull(new ImageRequest("p", 64, 128, 3, 5, 2.0, 9L).textEncoder());
        assertEquals(new ImageRequest("p", 64, 128, 3, 5, 2.0, 9L, "e.gguf"), r.withSize(64, 128).withN(3).withSteps(5)
                .withCfgScale(2).withSeed(9).withTextEncoder("e.gguf"));
        assertEquals("e.gguf", r.withTextEncoder("e.gguf").withSize(64, 64).withN(2).withSteps(1).withCfgScale(1).withSeed(1)
                .textEncoder(), "kept by every wither");
        var png = Image.of(png(32, 16));
        var e = ImageEditRequest.of("p", List.of(png));
        assertEquals(new ImageEditRequest("p", List.of(png), 0, 0, 1, null, null, null, null), e);
        assertNull(new ImageEditRequest("p", List.of(png), 64, 64, 1, 2, 1.0, 3L).textEncoder());
        assertEquals("e.gguf", e.withTextEncoder("e.gguf").withSize(64, 64).withN(2).withSteps(1).withCfgScale(1).withSeed(1)
                .textEncoder());
        // the constructors of the releases before upsample still make a request not upsampled, and every wither keeps it (#825)
        assertFalse(r.upsample());
        assertFalse(new ImageRequest("p", 64, 128, 3, 5, 2.0, 9L, "e.gguf").upsample());
        assertEquals(new ImageRequest("p", 64, 128, 3, 5, 2.0, 9L, "e.gguf", true), r.withUpsample(true).withSize(64, 128)
                .withN(3).withSteps(5).withCfgScale(2).withSeed(9).withTextEncoder("e.gguf"));
        assertFalse(e.upsample());
        assertFalse(new ImageEditRequest("p", List.of(png), 64, 64, 1, 2, 1.0, 3L, "e.gguf").upsample());
        assertEquals(new ImageEditRequest("p", List.of(png), 64, 64, 2, 1, 1.0, 1L, "e.gguf", true), e.withUpsample(true)
                .withSize(64, 64).withN(2).withSteps(1).withCfgScale(1).withSeed(1).withTextEncoder("e.gguf"));
        assertTrue(e.withUpsample(true).withUpsample(false).withUpsample(true).upsample());
        // an image drawn from the request's own prompt has no revised one: the constructor of the releases before it
        assertNull(new Image(png.png(), 32, 16).revisedPrompt());
        assertEquals("caption", png.withRevisedPrompt("caption").revisedPrompt());
        assertEquals(32, png.withRevisedPrompt("caption").width());
    }

    @Test
    void jsonRoundTrips() {
        Object v = Json.parse(" {\"a\":[1,2.5,true,null,\"x\\n\\u00e9\"],\"b\":{}} ");
        assertEquals("{\"a\":[1,2.5,true,null,\"x\\n\u00e9\"],\"b\":{}}", Json.write(v));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":1} x"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[".repeat(200)));
    }

    @Test
    void messagesTakeOnlyKnownRoles() {
        assertThrows(IllegalArgumentException.class, () -> new Message("tool", "x"));
        assertEquals("user", Message.user("x").role());
    }
}
