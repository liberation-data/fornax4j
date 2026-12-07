package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.liberationdata.fornax.Json.get;

/**
 * {@code POST /v1/rerank} with a real reranker, Qwen3-Reranker 0.6B, when it is in the Hugging Face cache; skipped
 * otherwise. The server is started with its file by path, so nothing is downloaded, and lists it as a reranker.
 */
class RerankServerIT {
    static final Weights W = Weights.QWEN3_RERANKER_0_6B;
    static final String QUERY = "How hot does a kiln get?";
    /** fornax-llama's RerankIT fixture, whose order llama.cpp's own llama-embedding gives. */
    static final List<String> DOCS = List.of(
            "A pottery kiln fires stoneware at around 1200 to 1300 degrees Celsius.",
            "Nashville is the capital of Tennessee and the home of country music.",
            "Bisque firing in an electric kiln usually peaks near 1000 C, glaze firing hotter.",
            "A kiln is a thermally insulated chamber.");
    static FornaxServer server;
    static String model;
    static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        model = W.model();
        server = FornaxServer.builder().port(0).model(model).budgetBytes(4L << 30).log(s -> {}).build().start();
    }

    @AfterAll
    static void stop() { if (server != null) server.close(); }

    static HttpResponse<String> post(String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static String request(String extra) {
        return "{\"query\": " + org.liberationdata.fornax.Json.quote(QUERY) + ", \"documents\": ["
                + String.join(", ", DOCS.stream().map(org.liberationdata.fornax.Json::quote).toList()) + "]" + extra + "}";
    }

    /** The fixture's order, best first, each score a probability; the model it was started with is the default. */
    @Test void ranksTheFixture() throws Exception {
        var r = post("/v1/rerank", request(""));
        assertEquals(200, r.statusCode(), r.body());
        Object j = org.liberationdata.fornax.Json.parse(r.body());
        assertEquals(model, get(j, "model"));
        List<?> results = (List<?>) get(j, "results");
        assertEquals(List.of(2L, 0L, 3L, 1L), results.stream().map(x -> get(x, "index")).toList(), r.body());
        for (Object x : results) {
            double score = ((Number) get(x, "relevance_score")).doubleValue();
            assertTrue(score >= 0 && score <= 1, r.body());
        }
        // the tokens llama.cpp read: four pairs, each the query and a document in the template, so well over the texts
        long prompt = ((Number) get(j, "usage", "prompt_tokens")).longValue();
        assertTrue(prompt > 4 * 10, r.body());
        assertEquals(prompt, ((Number) get(j, "usage", "total_tokens")).longValue(), r.body());
    }

    @Test void topNKeepsTheBest() throws Exception {
        var r = post("/v1/rerank", request(", \"top_n\": 2"));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(2L, 0L), ((List<?>) get(org.liberationdata.fornax.Json.parse(r.body()), "results")).stream()
                .map(x -> get(x, "index")).toList());
    }

    /**
     * A query too long for the model's context (but under the server's own cap) is a 400 on query, from the engine's
     * check of the query before any document; a document too long a 400 on documents.
     */
    @Test void aQueryTooLongForTheContextIsA400OnQuery() throws Exception {
        // a token a digit: 10000 tokens, past the default context (8192) but under the server's cap of characters
        String query = "0123456789".repeat(1000);
        assertTrue(query.length() < FornaxServer.MAX_RERANK_QUERY);
        var r = post("/v1/rerank", "{\"query\": " + org.liberationdata.fornax.Json.quote(query) + ", \"documents\": ["
                + String.join(", ", java.util.Collections.nCopies(1000, "\"\"")) + "]}");
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("query", get(org.liberationdata.fornax.Json.parse(r.body()), "error", "param"), r.body());
        var doc = post("/v1/rerank", "{\"query\": " + org.liberationdata.fornax.Json.quote(QUERY) + ", \"documents\": ["
                + org.liberationdata.fornax.Json.quote(query) + "]}");
        assertEquals(400, doc.statusCode(), doc.body());
        assertEquals("documents", get(org.liberationdata.fornax.Json.parse(doc.body()), "error", "param"), doc.body());
    }

    /** Listed as a reranker, never as a chat model; the chat route refuses it. */
    @Test void itIsAReranker() throws Exception {
        var list = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        Object listed = ((List<?>) get(org.liberationdata.fornax.Json.parse(list.body()), "data")).stream()
                .filter(m -> model.equals(get(m, "id"))).findFirst().orElseThrow();
        assertEquals(List.of("rerank"), get(listed, "capabilities"));
        assertEquals(true, get(listed, "loaded"));
        var chat = post("/v1/chat/completions", "{\"model\": " + org.liberationdata.fornax.Json.quote(model)
                + ", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(400, chat.statusCode(), chat.body());
        assertEquals("model", get(org.liberationdata.fornax.Json.parse(chat.body()), "error", "param"));
    }
}
