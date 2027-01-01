package org.fornax4j.jitllm;

import org.fornax4j.EngineFailure;
import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

/**
 * jitllm's {@code "jitllm (rc=N): "} messages, all made by {@link ChatJson#failure}, held to {@link EngineFailure#code},
 * their reader (#1059): a bad request ({@link ChatJson#badRequest}, rc 7) and a text longer than the context (Engine's,
 * rc 2) read as the request's faults, as llama.cpp's do. The other engines' writers are held to it in fornax-core's
 * EngineCodeWritersTest and fornax-llama's LlamaEngineCodesTest.
 */
class JitLlmEngineCodesTest {

    @Test
    void aBadRequestCarriesACodeTheReaderReads() {
        var e = ChatJson.badRequest("messages is empty");
        assertEquals(OptionalInt.of(ChatJson.BAD_REQUEST), EngineFailure.code(e));
        assertEquals(OptionalInt.of(7), EngineFailure.code(e), "fornax-server's 400 for bad input");
        assertTrue(EngineFailure.byRequest(e));
        assertEquals("messages is empty", EngineFailure.withoutCode(e));
    }

    @Test
    void aTextLongerThanTheContextCarriesACodeTheReaderReads() {
        var e = ChatJson.failure(EngineFailure.CONTEXT_EXCEEDED, "the prompt is 9000 tokens, more than the context holds (8192 tokens)");
        assertEquals(OptionalInt.of(EngineFailure.CONTEXT_EXCEEDED), EngineFailure.code(e));
        assertInstanceOf(org.fornax4j.ContextFullException.class, EngineFailure.typed(e));
        assertEquals("the prompt is 9000 tokens, more than the context holds (8192 tokens)", EngineFailure.withoutCode(e));
    }
}
