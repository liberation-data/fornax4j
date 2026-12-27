package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A schema whose grammar accepts none of the model's tokens fails its request, and nothing else (patch 0011). Only for
 * a library with the patch: without it, these requests may end the process. Against Qwen3 0.6B, when it's in the
 * Hugging Face cache and the native library is built; skipped otherwise.
 */
@Models("qwen3-0.6b")
class GrammarRejectsIT {
    /** A range the wrong way round: a class with no characters in it. */
    private static final String NONE = "{\"type\":\"string\",\"pattern\":\"^[b-a]$\"}";
    /** What the same request answers with a class that has some: without it, an error earlier than the sampler would pass too. */
    private static final String SOME = "{\"type\":\"string\",\"pattern\":\"^[a-b]{1,4}$\"}";

    private static LlamaModel model(int slots) {
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);
        assumeTrue(p.isPresent(), "model not downloaded: hf download " + BatchedLlamaIT.REPO + " " + BatchedLlamaIT.FILE);
        return slots == 0 ? new LlamaModel(p.get().toString(), -1, 1024) : new LlamaModel(p.get().toString(), -1, 1024, slots);
    }

    private static String request(String schema, int topK) {
        return "{\"messages\":[{\"role\":\"user\",\"content\":\"Say a or b. /no_think\"}]," + (schema == null ? "" : "\"json_schema\":" + schema + ",")
                + "\"temperature\":1.0,\"top_k\":" + topK + ",\"top_p\":0.95,\"min_p\":0.05,\"seed\":1,\"max_tokens\":32,\"enable_thinking\":false}";
    }

    private static void answers(LlamaModel m) {
        String reply = (String) Json.get(Json.parse(m.chatJson(request(SOME, 3), null)), "message", "content");
        assertTrue(reply.matches("\\s*\"[ab]{1,4}\"\\s*"), reply);
    }

    /** It fails for the reason tested, and not for another on the way there. */
    private static void refused(LlamaModel m, int topK) {
        var e = assertThrows(IllegalStateException.class, () -> m.chatJson(request(NONE, topK), null));
        assertTrue(e.getMessage().contains("the grammar accepts none of the model's tokens here"), e.getMessage());
    }

    @Test void theRequestFailsAndTheModelAnswersTheNext() {
        try (LlamaModel m = model(0)) {
            answers(m);
            for (int topK : new int[] {0, 1, 3, 40}) {
                refused(m, topK);
                answers(m);
            }
        }
    }

    @Test void theRequestFailsAndTheOtherSlotsCarryOn() throws Exception {
        try (LlamaModel m = model(2)) {
            answers(m);
            CompletableFuture<String> other = m.chatJsonAsync(request(null, 40));
            refused(m, 3);
            assertFalse(((String) Json.get(Json.parse(other.get(120, TimeUnit.SECONDS)), "message", "content")).isBlank());
            answers(m);
        }
    }
}
