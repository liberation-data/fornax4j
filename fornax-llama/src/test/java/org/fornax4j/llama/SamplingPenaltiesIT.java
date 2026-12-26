package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * OpenAI's {@code logit_bias}, {@code frequency_penalty} and {@code presence_penalty} reach llama.cpp's sampler, on a
 * serial model and in a slot (the two places a chat's sampling is built), and a token id the model hasn't got (or a
 * key that isn't one written plainly, or a value that isn't a float) is refused rather than read past the vocabulary
 * (#666). Greedy, so each reply is the one the logits make. Against Qwen3
 * 0.6B, when it's in the Hugging Face cache and the native library is built; skipped otherwise.
 */
@Models("qwen3-0.6b")
class SamplingPenaltiesIT {
    /** Qwen3's tokens for "Paris" and " Paris", and for "banana" (its tokenizer.ggml.tokens; the same in every Qwen3). */
    private static final int PARIS = 59604, SPACE_PARIS = 12095, BANANA = 87747;
    /** Qwen3's vocabulary: ids 0 to 151935. */
    private static final int N_VOCAB = 151936;

    private static LlamaModel model(int slots) {
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE));
        return slots == 0 ? new LlamaModel(p.get().toString(), -1, 1024) : new LlamaModel(p.get().toString(), -1, 1024, slots);
    }

    private static String ask(String question, int maxTokens, String sampling) {
        return "{\"messages\":[{\"role\":\"user\",\"content\":\"" + question + "\"}],\"temperature\":0,\"top_k\":1,"
                + "\"max_tokens\":" + maxTokens + ",\"enable_thinking\":false" + (sampling.isEmpty() ? "" : "," + sampling) + "}";
    }

    private static String reply(LlamaModel m, String request) {
        return (String) Json.get(Json.parse(m.chatJson(request, null)), "message", "content");
    }

    private static final String CAPITAL = "What is the capital of France? Answer in one word.";

    private static void biasesSteerTheReply(LlamaModel m) {
        assertTrue(reply(m, ask(CAPITAL, 8, "")).contains("Paris"), "without a bias");
        String banned = reply(m, ask(CAPITAL, 8, "\"logit_bias\":{\"" + PARIS + "\":-100,\"" + SPACE_PARIS + "\":-100}"));
        assertFalse(banned.startsWith("Paris") || banned.startsWith(" Paris"), banned);
        String forced = reply(m, ask(CAPITAL, 4, "\"logit_bias\":{\"" + BANANA + "\":100}"));
        assertTrue(forced.contains("banana"), forced);
    }

    private static void anIdPastTheVocabularyIsRefused(LlamaModel m) {
        for (String id : new String[] {String.valueOf(N_VOCAB), "2147483647", "-1", "Paris", "+5", " 5", "05", ""}) {
            var e = assertThrows(IllegalStateException.class, () -> m.chatJson(ask(CAPITAL, 4, "\"logit_bias\":{\"" + id + "\":5}"), null));
            assertTrue(e.getMessage().contains("(rc=7)") && e.getMessage().contains("logit_bias: " + id
                    + " isn't a token id of this model (0 to " + (N_VOCAB - 1) + ")"), e.getMessage());
        }
        assertTrue(reply(m, ask(CAPITAL, 8, "\"logit_bias\":{\"" + (N_VOCAB - 1) + "\":0}")).contains("Paris"), "the last id is one");
        // 1e300 is a double past a float's range: refused, as anything not a float holds, rather than made one
        for (String[] bad : new String[][] {{"\"logit_bias\":{\"5\":1e300}", "logit_bias: token 5's bias must be a number"},
                {"\"logit_bias\":{\"5\":\"5\"}", "logit_bias: token 5's bias must be a number"},
                {"\"frequency_penalty\":-1e300", "frequency_penalty must be a number"},
                {"\"presence_penalty\":\"high\"", "presence_penalty must be a number"}}) {
            var e = assertThrows(IllegalStateException.class, () -> m.chatJson(ask(CAPITAL, 4, bad[0]), null), bad[0]);
            assertTrue(e.getMessage().contains("(rc=7)") && e.getMessage().endsWith(bad[1]), e.getMessage());
        }
    }

    /** Qwen3's end-of-generation tokens, as llama.cpp marks them: <|endoftext|>, <|im_end|> and three FIM ones. */
    private static final int[] EOG = {151643, 151645, 151662, 151663, 151664};

    /**
     * Under a grammar (a JSON schema) the grammar wins: -100 on every end-of-generation token still lets the reply end
     * once the JSON is whole, rather than run to max_tokens; and llama.cpp refuses false (a ban) on one, which would
     * leave a finished grammar nothing to sample, as a failed call (7) rather than a hang or a crash.
     */
    private static void aGrammarStillEnds(LlamaModel m) {
        StringBuilder bias = new StringBuilder();
        for (int id : EOG) bias.append(bias.isEmpty() ? "" : ",").append('"').append(id).append("\":-100");
        String schema = "\"json_schema\":{\"type\":\"string\",\"enum\":[\"Paris\",\"Lyon\"]}";
        var r = Json.parse(m.chatJson(ask(CAPITAL, 64, schema + ",\"logit_bias\":{" + bias + "}"), null));
        assertEquals("stop", Json.get(r, "finish_reason"), String.valueOf(r));
        assertEquals("\"Paris\"", ((String) Json.get(r, "message", "content")).strip(), String.valueOf(r));
        var e = assertThrows(IllegalStateException.class,
                () -> m.chatJson(ask(CAPITAL, 64, schema + ",\"logit_bias\":{\"151645\":false}"), null));
        assertTrue(e.getMessage().contains("(rc=7)") && e.getMessage().contains("EOG tokens cannot be banned when a grammar is set"),
                e.getMessage());
    }

    @Test void logitBiasSteersAndRefusesOnASerialModel() {
        try (LlamaModel m = model(0)) {
            biasesSteerTheReply(m);
            anIdPastTheVocabularyIsRefused(m);
            aGrammarStillEnds(m);
        }
    }

    @Test void logitBiasSteersAndRefusesInASlot() {
        try (LlamaModel m = model(2)) {
            biasesSteerTheReply(m);
            anIdPastTheVocabularyIsRefused(m);
            aGrammarStillEnds(m);
        }
    }

    /**
     * The penalties move a greedy reply: frequency_penalty at 2 has a run of "la" give way to other tokens, and at -2
     * makes a model that stopped at six hellos write more; presence_penalty at 2 turns a description to new words. On a
     * serial model and in a slot, which each feed the sampler the tokens generated for the penalties to count.
     */
    @Test void penaltiesMoveTheReply() {
        for (int slots : new int[] {0, 2}) try (LlamaModel m = model(slots)) {
            String la = "Repeat after me: la la la la la la la la la la";
            String plainLa = reply(m, ask(la, 40, "")), lessLa = reply(m, ask(la, 40, "\"frequency_penalty\":2"));
            assertTrue(words(lessLa, "la") < words(plainLa, "la"), "with frequency_penalty 2: " + lessLa + "; without: " + plainLa);
            String hello = "Write the word hello twenty times, separated by spaces.";
            String plainHello = reply(m, ask(hello, 40, "")), moreHello = reply(m, ask(hello, 40, "\"frequency_penalty\":-2"));
            assertTrue(words(moreHello, "hello") > words(plainHello, "hello"), "with frequency_penalty -2: " + moreHello + "; without: " + plainHello);
            String cat = "Describe a cat in two sentences.";
            String plainCat = reply(m, ask(cat, 40, "")), newCat = reply(m, ask(cat, 40, "\"presence_penalty\":2"));
            assertNotEquals(plainCat, newCat, "presence_penalty 2 changes the words");
            assertEquals(plainCat, reply(m, ask(cat, 40, "\"presence_penalty\":0,\"frequency_penalty\":0")), "0 is none");
        }
    }

    /** How many of the reply's words are {@code word}, any case, punctuation aside. */
    private static int words(String reply, String word) {
        int n = 0;
        for (String w : reply.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}]+")) if (w.equals(word)) n++;
        return n;
    }
}
