package org.fornax4j.jitllm;

import org.junit.jupiter.api.Test;
import org.fornax4j.Audio;
import org.fornax4j.Wire;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Embeddings;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JitLlmServiceTest {

    /** A worker's embeddings reach the caller with their token count, as in-process ones do. */
    @Test void embeddingsCrossTheWorkerWithTheirTokens() {
        float[][] v = {{0.6f, 0.8f, 0f}, {0f, -1f, 0f}};
        Embeddings back = JitLlmService.decodeEmbeddings(JitLlmService.embeddings(new Embeddings(v, 7)));
        assertEquals(7, back.tokens());
        assertEquals(v.length, back.vectors().length);
        for (int i = 0; i < v.length; i++) assertArrayEquals(v[i], back.vectors()[i]);

        Embeddings none = JitLlmService.decodeEmbeddings(JitLlmService.embeddings(new Embeddings(new float[0][], 0)));
        assertEquals(0, none.vectors().length);
        assertEquals(0, none.tokens());
    }

    /** A chat's options reach the worker whole: --no-think's thinking false too. */
    @Test void chatOptionsCrossTheWorkerWithThinking() {
        Options o = Options.DEFAULT.withMaxTokens(9).withSeed(3).withThinking(false);
        Wire.In in = new Wire.In(JitLlmService.chatArgs(List.of(Message.user("hi")), o, true));
        assertEquals(List.of(Message.user("hi")), JitLlmService.messages(in));
        assertEquals(o, JitLlmService.options(in));
        assertTrue(in.bool());   // stream
    }

    /** A message's images or audio are refused, not dropped on the way to the worker (which gets only text). */
    @Test void imagesAndAudioAreRefusedNotDropped() {
        JitLlmModel.requireText(List.of(Message.system("Be brief."), Message.user("hi")));
        var image = Message.user("What colour?", new LlamaModel.Image(1, 1, new byte[3]));
        var audio = Message.user("Transcribe it", Audio.ofMono(new float[16], 16000));
        for (Message m : List.of(image, audio)) {
            var e = assertThrows(UnsupportedOperationException.class, () -> JitLlmModel.requireText(List.of(m)));
            assertTrue(e.getMessage().contains("use LlamaModel"), e.getMessage());
        }
    }

    /** A chat's Options with a frequency penalty are refused, not dropped on the way to the worker; 0 and none pass. */
    @Test void aFrequencyPenaltyIsRefusedNotDropped() {
        JitLlmModel.requireNoPenalty(Options.DEFAULT);
        JitLlmModel.requireNoPenalty(Options.DEFAULT.withFrequencyPenalty(0.0));
        var e = assertThrows(IllegalStateException.class,   // as chatJson's refusal, with the engine's rc
                () -> JitLlmModel.requireNoPenalty(Options.DEFAULT.withFrequencyPenalty(0.3)));
        assertEquals("jitllm (rc=7): frequency_penalty isn't supported by the jitllm engine", e.getMessage());
    }
}
