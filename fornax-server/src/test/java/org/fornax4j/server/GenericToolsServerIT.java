package org.fornax4j.server;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.fornax4j.Json.get;

/**
 * Gemma 2 2B through Fornax4j Server, whose chat template has no tool-call format: /v1/models lists
 * {@code generic_tools}, a streamed request gets its tool call in the stream's last delta, and a response format with
 * tools is a 400 on {@code tools}, as is a reply cut off by max_tokens. Skipped when the model isn't in the Hugging
 * Face cache.
 */
@Models("bartowski/gemma-2-2b-it-GGUF/gemma-2-2b-it-Q4_K_M.gguf")
class GenericToolsServerIT {
    static final String REPO = "bartowski/gemma-2-2b-it-GGUF", FILE = "gemma-2-2b-it-Q4_K_M.gguf";
    static final String TOOLS = """
            "tools": [{"type": "function", "function": {"name": "get_weather", "description": "The current weather in a city",
              "parameters": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}}}]""";
    static FornaxServer server;
    static String model;
    static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        var p = HfCache.find(REPO, FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(REPO, FILE));
        model = p.get().toString();
        server = FornaxServer.builder().port(0).model(model).budgetBytes(6L << 30).log(s -> {}).build().start();
    }

    @AfterAll
    static void stop() { if (server != null) server.close(); }

    static HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> post(String body) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    @Test void itListsGenericTools() throws Exception {
        var r = send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models")));
        for (Object m : (List<?>) get(org.fornax4j.Json.parse(r.body()), "data"))
            if (model.equals(get(m, "id"))) {
                assertEquals(List.of("chat", "tools", "generic_tools", "decide"), get(m, "capabilities"), r.body());
                return;
            }
        fail("not listed: " + r.body());
    }

    @Test void aStreamedToolCall() throws Exception {
        var r = post("""
                {"stream": true, "temperature": 0, "seed": 1, "max_tokens": 256,
                 "messages": [{"role": "user", "content": "What's the weather like in Paris right now?"}], %s}""".formatted(TOOLS));
        assertEquals(200, r.statusCode(), r.body());
        List<Object> ev = FornaxServerTest.events(r.body());
        Object call = null, finish = null;
        for (Object e : ev) {
            Object c = get(e, "choices", 0, "delta", "tool_calls", 0);
            if (c != null) call = c;
            if (get(e, "choices", 0, "finish_reason") instanceof String f) finish = f;
        }
        assertNotNull(call, r.body());
        assertEquals("get_weather", get(call, "function", "name"));
        assertEquals("Paris", get(org.fornax4j.Json.parse((String) get(call, "function", "arguments")), "city"));
        assertEquals("tool_calls", finish);
    }

    @Test void toolsWithAResponseFormatAreABadRequest() throws Exception {
        for (boolean stream : new boolean[] {false, true}) {
            var r = post("""
                    {"stream": %s, "messages": [{"role": "user", "content": "Weather in Paris?"}], %s,
                     "response_format": {"type": "json_object"}}""".formatted(stream, TOOLS));
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("tools", get(org.fornax4j.Json.parse(r.body()), "error", "param"), r.body());
        }
    }

    /** A reply cut off by max_tokens before its call is complete is a 400 that says so, not raw JSON as the answer. */
    @Test void aReplyCutOffByMaxTokensIsABadRequestThatSaysSo() throws Exception {
        var r = post("""
                {"temperature": 0, "seed": 1, "max_tokens": 3,
                 "messages": [{"role": "user", "content": "What's the weather like in Paris right now?"}], %s}""".formatted(TOOLS));
        assertEquals(400, r.statusCode(), r.body());
        assertTrue(((String) get(org.fornax4j.Json.parse(r.body()), "error", "message"))
                .startsWith("the reply was cut off at max_tokens (finish_reason \"length\")"), r.body());
    }
}
