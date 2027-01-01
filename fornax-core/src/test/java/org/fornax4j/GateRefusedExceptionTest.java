package org.fornax4j;

import org.fornax4j.api.RefusedException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A gate's refusal is fornax-api's {@link RefusedException}: a 403 by default, or with the status and code its cause
 * carries; and no engine's failure, whatever its reason says.
 */
class GateRefusedExceptionTest {
    @Test void aRefusalIsA403ByDefault() {
        var e = new GateRefusedException(null, Gate.Kind.RUN, "no");
        assertInstanceOf(RefusedException.class, e);
        assertEquals(403, e.status());
        assertEquals(GateRefusedException.FORBIDDEN, e.code());
        assertFalse(e.isUndecided());
        assertEquals("no", e.getMessage());
    }

    @Test void aGatesOwnFailureIsA403ByDefault() {
        var cause = new IllegalArgumentException("broken");
        var e = new GateRefusedException(null, Gate.Kind.INFO, cause);
        assertEquals(403, e.status());
        assertEquals(GateRefusedException.FORBIDDEN, e.code());
        assertEquals("broken", e.getMessage());
        assertSame(cause, e.getCause());
        assertEquals(Gate.Kind.INFO, e.kind());
    }

    @Test void aCauseThatIsARefusalGivesItsStatusAndCode() {
        var cause = new RefusedException(503, "server_error", "couldn't decide");
        var e = new GateRefusedException(null, Gate.Kind.INFO, cause);
        assertEquals(503, e.status());
        assertEquals("server_error", e.code());
        assertTrue(e.isUndecided());
        assertEquals("couldn't decide", e.getMessage());
        assertSame(cause, e.getCause());
    }

    @Test void aHostsOwnErrorGivesTheStatusAndCodeItCarries() {
        var cause = new RuntimeException("down");
        var e = new GateRefusedException(null, Gate.Kind.LOAD, cause, 503, "server_error");
        assertEquals(503, e.status());
        assertEquals("server_error", e.code());
        assertTrue(e.isUndecided());
        assertEquals("down", e.getMessage());
        assertSame(cause, e.getCause());
    }

    /** A reason that reads as an engine's code ("(rc=2)") is still the gate's refusal: never a request's fault. */
    @Test void aRefusalIsNoEnginesFailure() {
        var e = new GateRefusedException(null, Gate.Kind.RUN, "llama chat failed (rc=2): no");
        assertSame(e, EngineFailure.typed(e));
        // nor a model's reply that couldn't be read (#1059), which a server would answer with a 500, not the 403
        assertFalse(EngineFailure.replyUnreadable(new GateRefusedException(null, Gate.Kind.RUN, "llama chat failed (rc=18): no")));
    }
}
