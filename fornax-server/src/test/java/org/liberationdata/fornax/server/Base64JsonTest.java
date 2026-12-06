package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The streamed JSON is the document Json.write would write with each binary value as its base64 string. */
class Base64JsonTest {

    static String written(Object v) throws Exception {
        var out = new ByteArrayOutputStream();
        Base64Json.write(out, v);
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void writesWhatJsonWouldWithBase64Strings() throws Exception {
        byte[] a = {1, 2, 3, 4, 5}, b = new byte[100_000];
        for (int i = 0; i < b.length; i++) b[i] = (byte) (i * 31);
        Object streamed = Json.obj("model", "m\"x", "n", 2, "ok", true, "none", null, "rate", 0.5,
                "stems", Json.obj("drums", Base64Json.Binary.of(a), "bass", Base64Json.Binary.of(b), "empty", Base64Json.Binary.of(new byte[0])),
                "data", List.of(Json.obj("b64_json", Base64Json.Binary.of(a))));
        Object whole = Json.obj("model", "m\"x", "n", 2, "ok", true, "none", null, "rate", 0.5,
                "stems", Json.obj("drums", Base64.getEncoder().encodeToString(a), "bass", Base64.getEncoder().encodeToString(b), "empty", ""),
                "data", List.of(Json.obj("b64_json", Base64.getEncoder().encodeToString(a))));
        assertEquals(Json.write(whole), written(streamed));
        Object stems = org.liberationdata.fornax.Json.get(org.liberationdata.fornax.Json.parse(written(streamed)), "stems");
        assertEquals(List.of("drums", "bass", "empty"), List.copyOf(((Map<?, ?>) stems).keySet()), "in the order given");
    }

    /** Each value's bytes are made as it is written, in order, once: a reply holds one at a time. */
    @Test void makesEachValuesBytesOnlyAsItIsWritten() throws Exception {
        List<String> made = new ArrayList<>();
        var out = new ByteArrayOutputStream();
        Object v = Json.obj("x", new Base64Json.Binary(() -> { made.add("x at " + out.size()); return new byte[] {9}; }),
                "y", new Base64Json.Binary(() -> { made.add("y at " + out.size()); return new byte[] {8}; }));
        Base64Json.write(out, v);
        assertEquals(List.of("x at 6", "y at 17"), made, "{\"x\":\" is 6 bytes; \"CQ==\",\"y\":\" 11 more");
        assertEquals("{\"x\":\"CQ==\",\"y\":\"CA==\"}", out.toString(StandardCharsets.UTF_8));
    }

    /** What a client has from a server whose one handler sends this body through Base64Json.send. */
    static HttpResponse<String> sent(Object body) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try { Base64Json.send(ex, body); }
            catch (Base64Json.Cut cut) { throw cut; }   // as FornaxServer.handle: out, the exchange not closed
            ex.close();
        });
        server.start();
        try (var http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/")).build(),
                    HttpResponse.BodyHandlers.ofString());
        } finally { server.stop(0); }
    }

    /** A whole reply is a chunked 200 with no Content-Length, its JSON whole. */
    @Test void sendsAWholeReplyChunked() throws Exception {
        var r = sent(Json.obj("model", "m", "stems", Json.obj("a", Base64Json.Binary.of(new byte[300_000]))));
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Length").isEmpty(), r.headers().map().toString());
        assertEquals(400_000 + "{\"model\":\"m\",\"stems\":{\"a\":\"\"}}".length(), r.body().length());
    }

    /**
     * A value that fails once the reply has begun (here after 400 KB of base64 went out) leaves the reply unended: the
     * client has an error, never a 200 whose truncated JSON ends as if whole.
     */
    @Test void aReplyCutOffMidwayIsAnErrorToTheClient() {
        Object body = Json.obj("model", "m", "stems", Json.obj("a", Base64Json.Binary.of(new byte[300_000]),
                "b", new Base64Json.Binary(() -> { throw new OutOfMemoryError("no room for this stem's WAV"); })));
        assertThrows(IOException.class, () -> sent(body));
    }
}
