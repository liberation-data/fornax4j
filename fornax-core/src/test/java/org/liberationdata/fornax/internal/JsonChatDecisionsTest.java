package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.DecideRequest;
import org.liberationdata.fornax.api.Decision;
import org.liberationdata.fornax.api.Embeddings;
import org.liberationdata.fornax.api.internal.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** In-process decisions (#769): each run of one question is one engine call, and the decisions come back in order. */
class JsonChatDecisionsTest {
    @Test void eachRunIsOneEngineCallAndTheDecisionsComeBackInTheRequestsOrder() {
        List<String> sent = new ArrayList<>();
        JsonChat engine = new JsonChat() {
            @Override public void check(Found model, boolean images) {}
            @Override public String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop,
                                             LoadListener loads) { throw new AssertionError(); }
            @Override public Embeddings embed(String model, List<String> texts) { throw new AssertionError(); }
            @Override public String decideJson(String model, String requestJson) {
                sent.add(requestJson);
                // each request's first label likelier the later it comes, so the order shows
                int n = Json.list(Json.get(Json.parse(requestJson), "requests")).size();
                StringBuilder ds = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    if (i > 0) ds.append(',');
                    ds.append("{\"labels\":[{\"logprob\":-").append(sent.size() * 10 + i)
                            .append("},{\"logprob\":-0.5}],\"prompt_tokens\":").append(sent.size() * 10 + i).append('}');
                }
                return "{\"decisions\":[" + ds + "],\"usage\":{\"prompt_tokens\":1,\"label_tokens\":1}}";
            }
        };
        List<String> yesNo = List.of("yes", "no"), ab = List.of("a", "b");
        List<Decision> got = engine.decisions("m", List.of(
                DecideRequest.of("Is it?", "one", yesNo), DecideRequest.of("Is it?", "two", yesNo),
                DecideRequest.of("Which?", "three", ab)));
        assertEquals(2, sent.size(), "a call for each run");
        assertEquals(1L, Json.get(Json.parse(sent.get(0)), "shared_messages"));
        assertEquals(2, Json.list(Json.get(Json.parse(sent.get(0)), "requests")).size());
        assertEquals(List.of(10, 11, 20), got.stream().map(Decision::promptTokens).toList());
        assertEquals("yes", got.get(1).labels().getFirst().label());
        assertEquals("a", got.get(2).labels().getFirst().label());
    }
}
