package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A JSON schema request answers on a model whose generation prompt starts with plain text that its SentencePiece
 * tokenizer prefixes with a space (patch 0028, #403). TinyLlama's {@code <|assistant|>\n} tokenizes as {@code ▁<},
 * {@code |}, ...: llama.cpp's grammar prefill dropped that first token, the grammar saw {@code |} first, and every
 * grammar-constrained request failed. Qwen3 0.6B, whose generation prompt starts with a special token, is the control.
 * Each test runs when its model is in the Hugging Face cache and the native library is built, and is skipped otherwise.
 */
class GrammarPrefillIT {
    static final String TINYLLAMA = "TheBloke/TinyLlama-1.1B-Chat-v1.0-GGUF", TINYLLAMA_FILE = "tinyllama-1.1b-chat-v1.0.Q4_K_M.gguf";
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"colour\":{\"type\":\"string\"}},\"required\":[\"colour\"]}";

    private static LlamaModel model(String repo, String file) {
        var p = HfCache.find(repo, file);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(repo, file));
        return new LlamaModel(p.get().toString(), -1, 1024);
    }

    /** The reply is the object the schema asks for. */
    private static void answersInSchema(LlamaModel m) {
        String request = "{\"messages\":[{\"role\":\"user\",\"content\":\"Name a colour. /no_think\"}],\"json_schema\":" + SCHEMA
                + ",\"temperature\":0,\"max_tokens\":256,\"enable_thinking\":false}";
        String reply = (String) Json.get(Json.parse(m.chatJson(request, null)), "message", "content");
        Object colour = Json.get(assertDoesNotThrow(() -> Json.parse(reply), reply), "colour");
        assertInstanceOf(String.class, colour, reply);
        assertFalse(((String) colour).isBlank(), reply);
    }

    @Models("TheBloke/TinyLlama-1.1B-Chat-v1.0-GGUF/tinyllama-1.1b-chat-v1.0.Q4_K_M.gguf")
    @Test void tinyLlamaAnswersInTheSchema() {
        try (LlamaModel m = model(TINYLLAMA, TINYLLAMA_FILE)) {
            answersInSchema(m);
        }
    }

    @Models("qwen3-0.6b")
    @Test void qwen3StillAnswersInTheSchema() {
        try (LlamaModel m = model(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE)) {
            answersInSchema(m);
        }
    }
}
