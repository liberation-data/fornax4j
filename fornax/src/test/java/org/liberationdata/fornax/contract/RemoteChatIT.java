package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingConsumer;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.ServerRefusedException;
import org.liberationdata.fornax.server.FornaxServer;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@link ChatContract} on a Fornax4j Server in this process, through fornax-api's client. */
class RemoteChatIT extends ChatContract {
    static FornaxServer server;
    static Fornax fornax;

    @BeforeAll
    static void start() throws Exception {
        Sides.assumeDownloaded(Sides.CHAT);
        server = Sides.server(Sides.CHAT);
        fornax = Sides.client(server);
    }

    @AfterAll
    static void stop() {
        if (fornax != null) fornax.close();
        if (server != null) server.close();
    }

    @Override Fornax fornax() { return fornax; }

    /** A server started without the model, which loads it on its first request. */
    @Override void withAColdModel(ThrowingConsumer<Fornax> work) throws Throwable {
        try (var cold = FornaxServer.builder().port(0).budgetBytes(8L << 30).log(s -> {}).build().start();
             Fornax client = Sides.client(cold)) {
            work.accept(client);
        }
    }

    /**
     * The server's own reply, unstreamed, as an OpenAI client that doesn't stream reads it: every call the model makes in
     * the turn, each with an id of its own, and one with parallel_tool_calls false, as Spring AI sends it (#391).
     */
    @Test
    void anUnstreamedReplyHasEveryCallWithItsOwnId() throws Exception {
        String body = "{\"model\":\"" + Sides.CHAT + "\",\"temperature\":0,\"seed\":1,\"messages\":["
                + "{\"role\":\"system\",\"content\":\"Use the tools for anything they can tell you.\"},"
                + "{\"role\":\"user\",\"content\":\"What is the weather in Oslo, Paris and Tokyo now? Call the tool once for each city, all at once.\"}],"
                + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"parameters\":" + WEATHER.parameters() + "}}]";
        for (boolean parallel : new boolean[] {true, false}) {
            var res = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body + ",\"parallel_tool_calls\":" + parallel + "}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, res.statusCode(), res.body());
            Object reply = org.liberationdata.fornax.Json.parse(res.body());
            assertEquals("tool_calls", org.liberationdata.fornax.Json.get(reply, "choices", 0, "finish_reason"), res.body());
            List<?> calls = (List<?>) org.liberationdata.fornax.Json.get(reply, "choices", 0, "message", "tool_calls");
            if (parallel) assertTrue(calls.size() >= 2, res.body());
            else assertEquals(1, calls.size(), res.body());
            assertEquals(calls.size(), calls.stream().map(c -> org.liberationdata.fornax.Json.get(c, "id")).distinct().count(), res.body());
        }
    }

    /**
     * A server with a key refuses a client with another, saying so without either key: {@link ServerRefusedException},
     * from the model routes too.
     */
    @Test
    void aServerWithAKeyRefusesAnother() throws Exception {
        try (var locked = FornaxServer.builder().port(0).apiKey("the-key").budgetBytes(8L << 30).log(s -> {}).build().start();
             var wrong = Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + locked.port()), "not-the-key").build())) {
            var e = assertThrows(ServerRefusedException.class, () -> wrong.chat(Sides.CHAT));
            assertEquals(401, e.status());
            assertTrue(e.getMessage().contains("check its key"), e.getMessage());
            assertFalse(e.getMessage().contains("the-key"), e.getMessage());
            assertEquals("http://127.0.0.1:" + locked.port() + "/v1", e.server());
            for (var call : List.<Executable>of(wrong::models, () -> wrong.load(Sides.CHAT), () -> wrong.download(Sides.CHAT)))
                assertEquals(401, assertThrows(ServerRefusedException.class, call).status());
        }
    }
}
