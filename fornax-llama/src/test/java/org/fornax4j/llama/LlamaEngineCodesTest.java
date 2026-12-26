package org.fornax4j.llama;

import org.fornax4j.EngineFailure;
import org.fornax4j.ModelFailedException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LlamaModel#failure}'s messages held to {@link EngineFailure#code}, their reader (#1059), for every call it names
 * ({@code LlamaModel}'s callFailed and pooledResult, Batcher and GenericTools): a name with a {@code -}, {@code .} or
 * {@code /} in it would drop the code, and a prompt too long or a bad request would read as the engine's failure. The
 * other engines' writers are held to it in fornax-core's EngineCodeWritersTest.
 */
class LlamaEngineCodesTest {

    /** What each failing call is named in its message: chat (and chatJson), decide, generation, embed and rerank. */
    private static final List<String> WHATS = List.of("chat", "decide", "generation", "embed", "rerank");

    @Test
    void eachCallsFailureCarriesACodeTheReaderReads() {
        for (String what : WHATS) {
            for (int rc : new int[] {1, EngineFailure.CONTEXT_EXCEEDED, 6, 7, EngineFailure.REPLY_UNREADABLE}) {
                var e = LlamaModel.failure(what, rc, "what the shim said");
                assertEquals(IllegalStateException.class, e.getClass(), e.getMessage());
                assertEquals(OptionalInt.of(rc), EngineFailure.code(e), e.getMessage());
                assertEquals("what the shim said", EngineFailure.withoutCode(e), e.getMessage());
            }
        }
    }

    /** DEAD's form, "the model failed (rc=17): ...": read, and the engine's failure, never the request's. */
    @Test
    void theDeadFormCarriesACodeTheReaderReads() {
        for (String what : WHATS) {
            var e = LlamaModel.failure(what, LlamaModel.DEAD, "the GPU device was lost");
            assertInstanceOf(ModelFailedException.class, e);
            assertEquals(OptionalInt.of(LlamaModel.DEAD), EngineFailure.code(e), e.getMessage());
            assertEquals("the GPU device was lost", EngineFailure.withoutCode(e));
            assertFalse(EngineFailure.byRequest(e));
        }
    }
}
