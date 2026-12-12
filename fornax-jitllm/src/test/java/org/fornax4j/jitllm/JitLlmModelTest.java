package org.fornax4j.jitllm;

import org.junit.jupiter.api.Test;
import org.fornax4j.Wire;
import org.fornax4j.llama.LlamaModel.Result;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JitLlmModelTest {

    /** The worker's info reply reaches the caller whole, in the same bytes it always had. */
    @Test void theWorkersInfoReplyRoundTrips() {
        JitLlmModel.Info chat = JitLlmModel.Info.decode(JitLlmService.info(0, true));
        assertEquals(0, chat.embeddingSize());
        assertTrue(chat.opensInside());

        assertEquals(new JitLlmModel.Info(1024, false), JitLlmModel.Info.decode(JitLlmService.info(1024, false)));
        assertArrayEquals(new Wire.Out().integer(1024).bool(false).toBytes(), JitLlmService.info(1024, false));
    }

    /** A model that opens inside streams exactly the answer and the reasoning chat() returns, with no <think>. */
    @Test void theStreamedAnswerAndReasoningAreTheReturnedOnes() {
        List<String> answer = new ArrayList<>();
        List<String> thought = new ArrayList<>();
        Result result = JitLlmModel.split(true, answer::add, thought::add, pieces -> {
            for (String p : List.of("<think>", "\nhmm", "\n", "</think>", "\n\n51")) pieces.accept(p);
            return new Result("<think>\nhmm\n</think>\n\n51", 3, 4);
        });
        assertEquals(new Result("51", 3, 4, "hmm"), result);
        assertEquals(result.reasoning(), String.join("", thought));
        assertEquals(result.text(), String.join("", answer));
    }

    /** With nothing to stream to, generate gets no stream and the reply is still split. */
    @Test void withoutConsumersGenerateGetsNoStreamAndTheReplyIsStillSplit() {
        AtomicBoolean called = new AtomicBoolean();
        Result result = JitLlmModel.split(true, null, null, pieces -> {
            called.set(true);
            assertNull(pieces);
            return new Result("<think>\nhmm\n</think>\n\n51", 3, 4);
        });
        assertTrue(called.get());
        assertEquals(new Result("51", 3, 4, "hmm"), result);
    }

    /** Reasoning that never closes is let out by the time split returns, not left waiting in the stream. */
    @Test void reasoningThatNeverClosesStillReachesTheStream() {
        List<String> answer = new ArrayList<>();
        List<String> thought = new ArrayList<>();
        Result result = JitLlmModel.split(false, answer::add, thought::add, pieces -> {
            pieces.accept("<think>still going");
            pieces.accept("</thi");   // could be the start of a close, so it waits
            assertEquals("still going", String.join("", thought));
            return new Result("<think>still going</thi", 2, 3);
        });
        assertEquals("still going</thi", String.join("", thought));
        assertEquals(result.reasoning(), String.join("", thought));
        assertEquals(result.text(), String.join("", answer));
    }
}
