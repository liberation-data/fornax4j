package org.fornax4j;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every engine-code writer core can reach, held to {@link EngineFailure#code}, its one reader (#1059): the reader takes
 * only a code at a message's start, after words of letters, digits, {@code _} and spaces, so a writer whose words took a
 * {@code -}, {@code .} or {@code /} would drop its code without a word. fornax-llama's and fornax-jitllm's writers have
 * the same test in their modules ({@code LlamaEngineCodesTest}, {@code JitLlmEngineCodesTest}).
 */
class EngineCodeWritersTest {

    /**
     * The prefixes the engines open with ({@code SingleModelEngine.open} in AceStepModel, DemucsModel and Yue2Model).
     * A prefix names the library's C functions ({@code <prefix>_run}), so a new one is a C identifier too, which the
     * reader takes; listed here so that one that isn't fails this test.
     */
    private static final List<String> PREFIXES = List.of("fornax_acestep", "fornax_demucs", "fornax_yue2");

    @Test
    void aSingleModelEnginesRunFailureCarriesACodeTheReaderReads() {
        for (String prefix : PREFIXES) {
            for (int rc : new int[] {1, EngineFailure.CONTEXT_EXCEEDED, 7}) {
                var e = SingleModelEngine.failure(prefix, rc, "what the engine said");
                assertEquals(OptionalInt.of(rc), EngineFailure.code(e), e.getMessage());
                assertEquals("what the engine said", EngineFailure.withoutCode(e), e.getMessage());
            }
        }
    }

    /** The DEAD form, "the model failed (rc=N): ...", from either factory: read, and the engine's (never the request's). */
    @Test
    void theDeadFormCarriesACodeTheReaderReads() {
        for (String prefix : PREFIXES) {
            var e = SingleModelEngine.failure(prefix, SingleModelEngine.DEAD, "the GPU device was lost");
            assertInstanceOf(ModelFailedException.class, e);
            assertEquals(OptionalInt.of(SingleModelEngine.DEAD), EngineFailure.code(e), e.getMessage());
            assertFalse(EngineFailure.byRequest(e));
        }
        var llama = new ModelFailedException("the model failed (rc=17): the GPU device was lost");
        assertEquals(OptionalInt.of(17), EngineFailure.code(llama));
        assertEquals("the GPU device was lost", EngineFailure.withoutCode(llama));
    }

    /** Why the list matters: a prefix the reader can't take drops its code, and a request's fault reads as the engine's. */
    @Test
    void aPrefixWithOtherCharactersWouldDropItsCode() {
        for (String prefix : List.of("fornax-x", "fornax.x", "fornax/x")) {
            var e = SingleModelEngine.failure(prefix, 7, "bad input");
            assertEquals(OptionalInt.empty(), EngineFailure.code(e), e.getMessage());
        }
    }
}
