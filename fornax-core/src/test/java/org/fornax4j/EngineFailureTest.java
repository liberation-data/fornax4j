package org.fornax4j;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

class EngineFailureTest {

    @Test
    void readsTheCodeAnEngineGives() {
        var tooLong = new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
        assertEquals(OptionalInt.of(EngineFailure.CONTEXT_EXCEEDED), EngineFailure.code(tooLong));
        assertTrue(EngineFailure.byRequest(tooLong));
        assertEquals("prompt (9000 tokens) exceeds context 8192", EngineFailure.withoutCode(tooLong));
    }

    @Test
    void onlySomeCodesAreTheRequestsFault() {
        assertTrue(EngineFailure.byRequest(new IllegalStateException("llama chat failed (rc=6): bad schema")));
        assertTrue(EngineFailure.byRequest(new IllegalStateException("jitllm (rc=7): no model for this file")));
        assertFalse(EngineFailure.byRequest(new IllegalStateException("llama chat failed (rc=1): out of memory")));
    }

    /**
     * A reply the chat parser can't read is the model's failure, not the request's (#1059): not by the request, typed
     * as it is (an IllegalStateException, never an IllegalArgumentException), and told apart by replyUnreadable.
     */
    @Test
    void aReplyTheParserCantReadIsTheModelsFailure() {
        var unread = new IllegalStateException("llama chat failed (rc=" + EngineFailure.REPLY_UNREADABLE
                + "): chat: the model's reply couldn't be read in its chat format (unparsed)");
        assertEquals(18, EngineFailure.REPLY_UNREADABLE, "fornax_llama.cpp's REPLY_UNREADABLE");
        assertFalse(EngineFailure.byRequest(unread));
        assertTrue(EngineFailure.replyUnreadable(unread));
        assertSame(unread, EngineFailure.typed(unread));
        assertFalse(EngineFailure.replyUnreadable(new IllegalStateException("llama chat failed (rc=7): bad input")));
        assertFalse(EngineFailure.replyUnreadable(new IllegalStateException("no code")));
    }

    @Test
    void aFailureWithNoCodeIsTheEnginesAndKeepsItsMessage() {
        var e = new IllegalStateException("fornax_llama_create: no such file");
        assertEquals(OptionalInt.empty(), EngineFailure.code(e));
        assertFalse(EngineFailure.byRequest(e));
        assertEquals("fornax_llama_create: no such file", EngineFailure.withoutCode(e));
        assertFalse(EngineFailure.byRequest(new IllegalStateException()));   // no message at all
    }

    /**
     * Each code as its type: a prompt longer than the context is fornax-core's ContextFullException, and so
     * fornax-api's, and the request's other faults an IllegalArgumentException of no narrower type; each with the message
     * without its code and the engine's failure as its cause.
     */
    @Test
    void typedGivesEachRequestFaultItsType() {
        var tooLong = new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
        var full = EngineFailure.typed(tooLong);
        assertInstanceOf(ContextFullException.class, full);
        assertInstanceOf(org.fornax4j.api.ContextFullException.class, full);
        assertEquals("prompt (9000 tokens) exceeds context 8192", full.getMessage());
        assertSame(tooLong, full.getCause());
        for (int rc : new int[] {6, 7}) {
            var fault = new IllegalStateException("llama chat failed (rc=" + rc + "): bad request " + rc);
            var bad = EngineFailure.typed(fault);
            assertEquals(IllegalArgumentException.class, bad.getClass(), "rc=" + rc + " isn't a context too small");
            assertEquals("bad request " + rc, bad.getMessage());
            assertSame(fault, bad.getCause());
        }
    }

    /** The engine's own failures, and ones with no code at all, are returned as they are. */
    @Test
    void typedLeavesEveryOtherFailureAsItIs() {
        var engine = new IllegalStateException("llama chat failed (rc=1): out of memory");
        assertSame(engine, EngineFailure.typed(engine));
        var failed = new ModelFailedException("the model failed (rc=17): the GPU device was lost");
        assertSame(failed, EngineFailure.typed(failed));
        var plain = new IllegalStateException("this Fornax is closed");
        assertSame(plain, EngineFailure.typed(plain));
        var none = new IllegalStateException();
        assertSame(none, EngineFailure.typed(none));
    }
}
