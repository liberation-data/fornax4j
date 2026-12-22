package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A refusal carries its status and code, and is undecided for a 503 alone; its message is the reason it was given. */
class RefusedExceptionTest {
    @Test void aRefusalIsDecided() {
        var e = new RefusedException(RefusedException.REFUSED, "forbidden", "not yours");
        assertEquals(403, e.status());
        assertEquals("forbidden", e.code());
        assertFalse(e.isUndecided());
        assertEquals("not yours", e.getMessage());
        assertNull(e.getCause());
        assertInstanceOf(IllegalStateException.class, e, "caught where an IllegalStateException is");
    }

    @Test void aGateThatCouldNotDecideIsUndecided() {
        var cause = new IllegalStateException("down");
        var e = new RefusedException(RefusedException.UNDECIDED, "server_error", "the server couldn't decide", cause);
        assertEquals(503, e.status());
        assertEquals("server_error", e.code());
        assertTrue(e.isUndecided());
        assertEquals("the server couldn't decide", e.getMessage());
        assertSame(cause, e.getCause());
    }
}
