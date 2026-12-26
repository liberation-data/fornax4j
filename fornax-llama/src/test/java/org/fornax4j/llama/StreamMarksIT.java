package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Content that begins with a stream mark's byte, or holds a NUL byte, which a model can generate (a byte-level token), is
 * streamed as content whole: marked as content where pieces are marked, so it isn't read as reasoning, a tool call or
 * logprobs, and passed with its length, so a NUL doesn't end the piece (#687). Against Qwen3 0.6B, on a serial model
 * and in a slot, when it's in the Hugging Face cache and the native library is built; skipped otherwise.
 */
@Models("qwen3-0.6b")
class StreamMarksIT {
    /** Qwen3's tokens for the single bytes 0x00 to 0x04: 188 to 192. */
    private static final int BYTE_00 = 188;

    private static LlamaModel model(int slots) {
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE));
        return slots == 0 ? new LlamaModel(p.get().toString(), -1, 1024) : new LlamaModel(p.get().toString(), -1, 1024, slots);
    }

    /** A greedy request whose every token is the byte b, with these extra fields. */
    private static String ask(int b, String extra) {
        return "{\"messages\":[{\"role\":\"user\",\"content\":\"Say something.\"}],\"temperature\":0,\"top_k\":1,"
                + "\"max_tokens\":3,\"enable_thinking\":false,\"logit_bias\":{\"" + (BYTE_00 + b) + "\":100}" + extra + "}";
    }

    private static String content(String reply) {
        return Json.get(Json.parse(reply), "message", "content") instanceof String s ? s : "";
    }

    private static void bytesAreContent(LlamaModel m) {
        for (int b = 0; b <= 4; b++) {
            String expected = String.valueOf((char) b).repeat(3);

            StringBuilder plain = new StringBuilder();
            String reply = m.chatJson(ask(b, ""), plain::append);
            assertEquals(expected, content(reply), "the reply, byte " + b);
            assertEquals(expected, plain.toString(), "streamed without marks, byte " + b);

            StringBuilder answer = new StringBuilder(), reasoning = new StringBuilder(), calls = new StringBuilder();
            int[] logprobs = {0};
            reply = m.chatJson(ask(b, ",\"stream_reasoning\":true,\"stream_tool_calls\":true,\"logprobs\":true"),
                    ChatRequests.demux(answer::append, reasoning::append, calls::append, t -> logprobs[0]++));
            assertEquals(expected, content(reply), "the reply, marked, byte " + b);
            assertEquals(expected, answer.toString(), "streamed with marks, byte " + b);
            assertEquals("", reasoning.toString(), "byte " + b);
            assertEquals("", calls.toString(), "byte " + b);
            assertTrue(logprobs[0] > 0, "the logprobs still come apart, byte " + b);
        }
    }

    @Test void onASerialModel() {
        try (LlamaModel m = model(0)) { bytesAreContent(m); }
    }

    @Test void inASlot() {
        try (LlamaModel m = model(2)) { bytesAreContent(m); }
    }
}
