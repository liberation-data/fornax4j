package org.fornax4j.llama;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.fornax4j.Models;
import org.junit.jupiter.api.Test;

/**
 * A chat model with a learnt position table, GPT-2 (1024 positions), at the 8192-token default context: its context
 * is its own 1024, so a longer prompt is refused as too long and a reply stops where the positions end. Needs
 * QuantFactory/gpt2-GGUF's gpt2.Q8_0.gguf in the Hugging Face cache, at the commit below; skipped without it.
 */
@Models("QuantFactory/gpt2-GGUF/gpt2.Q8_0.gguf@7eae6f079f0164bff66b86eea5159f7a368f9381")
class LearntPositionsIT {
    static final Path GPT2 = org.fornax4j.HfCache.root().resolve(
            "models--QuantFactory--gpt2-GGUF/snapshots/7eae6f079f0164bff66b86eea5159f7a368f9381/gpt2.Q8_0.gguf");
    static final LlamaModel.Options FOUR = new LlamaModel.Options(4, 0f, 1f, 0f, 1);

    @Test
    void aPromptPastAChatModelsPositionsIsRefusedAndTheModelGoesOn() {
        assumeTrue(Files.exists(GPT2), "GPT-2 isn't downloaded: hf download QuantFactory/gpt2-GGUF gpt2.Q8_0.gguf");
        try (var model = new LlamaModel(GPT2.toString())) {
            assertEquals(1024, model.contextNow());
            assertThrows(RuntimeException.class, () -> model.complete("hello ".repeat(1100), FOUR, s -> {}));
            assertEquals(4, model.complete("hello ".repeat(900), FOUR, s -> {}).generatedTokens(),
                    "and the model still answers a prompt that fits");
        }
    }

    @Test
    void aReplyStopsWhereTheChatModelsPositionsEnd() {
        assumeTrue(Files.exists(GPT2), "GPT-2 isn't downloaded: hf download QuantFactory/gpt2-GGUF gpt2.Q8_0.gguf");
        try (var model = new LlamaModel(GPT2.toString())) {
            var r = model.complete("hello ".repeat(1000), FOUR.withMaxTokens(200), s -> {});
            // the last token is sampled, not decoded, so it takes no position
            assertTrue(r.generatedTokens() < 200 && r.promptTokens() + r.generatedTokens() - 1 <= 1024, r.toString());
        }
    }

    @Test
    void eachSlotOfAChatModelHasItsPositionsAtMost() {
        assumeTrue(Files.exists(GPT2), "GPT-2 isn't downloaded: hf download QuantFactory/gpt2-GGUF gpt2.Q8_0.gguf");
        try (var model = new LlamaModel(GPT2.toString(), -1, 8192, 2)) {
            assertEquals(1024, model.contextNow());
            assertThrows(RuntimeException.class, () -> model.complete("hello ".repeat(1100), FOUR, s -> {}));
            assertEquals(4, model.complete("hello ".repeat(900), FOUR, s -> {}).generatedTokens());
        }
    }

    @Test
    void anIsolatedChatModelHasItsPositionsAtMost() {
        assumeTrue(Files.exists(GPT2), "GPT-2 isn't downloaded: hf download QuantFactory/gpt2-GGUF gpt2.Q8_0.gguf");
        try (var model = LlamaModel.isolated(GPT2.toString(), null, -1, 8192)) {
            assertThrows(RuntimeException.class, () -> model.complete("hello ".repeat(1100), FOUR, s -> {}));
            assertEquals(4, model.complete("hello ".repeat(900), FOUR, s -> {}).generatedTokens());
        }
    }
}
