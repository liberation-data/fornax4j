package org.fornax4j.llama;

import org.fornax4j.HfCache;
import org.fornax4j.Models;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Mode;
import org.fornax4j.llama.LlamaModel.Options;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Options.withThinking(false) against Qwen3 0.6B, which thinks unless its template is told not to: in process, in an
 * isolated worker and batched, the reply comes without reasoning, streamed as it is returned. Skipped unless the model
 * is in the Hugging Face cache (or at -Dfornax.test.smallGguf) and the native library is built.
 */
@Models("qwen3-0.6b")
class ThinkingIT {
    static final List<Message> ASK = List.of(Message.user("Reply with exactly the word: fornax"));
    static final Options OFF = Options.DEFAULT.withTemperature(0).withMaxTokens(64).withThinking(false);

    static String gguf() {
        var p = LlamaIsolatedIT.gguf();
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(LlamaIsolatedIT.REPO, LlamaIsolatedIT.FILE));
        return p.get().toString();
    }

    @Test
    @Tag("basic")
    void inProcessTheReplyComesWithoutReasoning() {
        try (var m = new LlamaModel(gguf(), -1, 2048)) {
            assertPlainAnswer(m);
        }
    }

    @Test
    void inAWorkerTheReplyComesWithoutReasoning() {
        try (var m = LlamaModel.isolated(gguf(), -1, 2048, Mode.CHAT)) {
            assertPlainAnswer(m);
        }
    }

    @Test
    void batchedTheReplyComesWithoutReasoning() {
        try (var m = new LlamaModel(gguf(), -1, 2048, 2)) {   // two slots: the batcher
            assertPlainAnswer(m);
        }
    }

    @Test
    void withThinkingOnTheReasoningComesApartFromTheAnswer() {
        try (var m = new LlamaModel(gguf(), -1, 2048)) { assertReasoningApart(m); }
    }

    @Test
    void batchedAndInAWorkerTheReasoningComesApartToo() {
        try (var m = new LlamaModel(gguf(), -1, 2048, 2)) { assertReasoningApart(m); }
        try (var m = LlamaModel.isolated(gguf(), -1, 2048, Mode.CHAT)) { assertReasoningApart(m); }
    }

    // Qwen3 reasons by default; the answer comes without it, the reasoning in Result.reasoning(), each streamed apart
    private static void assertReasoningApart(LlamaModel m) {
        var answer = new StringBuilder();
        var reasoning = new StringBuilder();
        var r = m.chat(ASK, Options.DEFAULT.withTemperature(0).withMaxTokens(512), answer::append, reasoning::append);
        assertFalse(r.text().contains("<think>") || r.text().contains("</think>"), r.text());
        assertTrue(r.text().toLowerCase().contains("fornax"), r.text());
        assertFalse(r.reasoning().isBlank(), "no reasoning: " + r);
        // streamed as produced; the parser holds back a partial tag at the very end, which only the result has
        assertFalse(answer.isEmpty() || reasoning.isEmpty(), r.toString());
        assertTrue(r.text().startsWith(answer.toString().strip()), answer + " / " + r.text());
        assertTrue(r.reasoning().startsWith(reasoning.toString().strip()), reasoning + " / " + r.reasoning());
        assertEquals(r.text(), m.chat(ASK, Options.DEFAULT.withTemperature(0).withMaxTokens(512)).text());   // with no consumers too
    }

    @Test
    void chatTemplateKwargsReachTheTemplate() {
        try (var m = new LlamaModel(gguf(), -1, 2048)) {
            String ask = "{\"messages\": [{\"role\": \"user\", \"content\": \"Reply with exactly the word: fornax\"}], "
                    + "\"temperature\": 0, \"max_tokens\": 256";
            Object thinks = Json.parse(m.chatJson(ask + "}", null));
            assertNotNull(Json.get(thinks, "message", "reasoning_content"), thinks.toString());   // Qwen3 reasons by default
            Object off = Json.parse(m.chatJson(ask + ", \"chat_template_kwargs\": {\"enable_thinking\": false}}", null));
            Object reasoning = Json.get(off, "message", "reasoning_content");
            assertTrue(reasoning == null || reasoning.toString().isBlank(), off.toString());
            assertTrue(Json.get(off, "message", "content").toString().toLowerCase().contains("fornax"), off.toString());
            Object on = Json.parse(m.chatJson(ask + ", \"enable_thinking\": true, \"chat_template_kwargs\": {\"enable_thinking\": false}}", null));
            assertNotNull(Json.get(on, "message", "reasoning_content"), on.toString());   // the request's own key wins
        }
    }

    private static void assertPlainAnswer(LlamaModel m) {
        var streamed = new StringBuilder();
        var r = m.chat(ASK, OFF, streamed::append);
        assertFalse(r.text().contains("<think>") || r.text().contains("</think>"), r.text());
        assertTrue(r.text().toLowerCase().contains("fornax"), r.text());
        assertEquals(r.text(), streamed.toString());
        assertTrue(r.promptTokens() > 0 && r.generatedTokens() > 0);
    }
}
