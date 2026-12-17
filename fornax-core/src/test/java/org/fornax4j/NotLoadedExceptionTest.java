package org.fornax4j;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-core's refusal of a model not loaded, as fornax-api's callers are told it (#952). */
class NotLoadedExceptionTest {

    @Test void itIsFornaxApisTypeAndAnIllegalStateException() {
        var e = new NotLoadedException("SPEECH:voxcpm2", 3_300_000_000L);
        assertInstanceOf(org.fornax4j.api.NotLoadedException.class, e);
        assertInstanceOf(IllegalStateException.class, e, "caught as before by a catch of IllegalStateException");
        assertEquals("SPEECH:voxcpm2", e.key());
        assertEquals("SPEECH:voxcpm2", e.model(), "as the pool throws it: its key");
        assertEquals(3_300_000_000L, e.sizeBytes());
    }

    @Test void toldItNamesTheModelByIdKeepsTheKeyAndHasThePoolsAsItsCause() {
        var e = new NotLoadedException("SPEECH:voxcpm2", 3_300_000_000L);
        NotLoadedException told = e.told();
        assertEquals("voxcpm2", told.model());
        assertEquals("SPEECH:voxcpm2", told.key());
        assertEquals(3_300_000_000L, told.sizeBytes());
        assertEquals("voxcpm2 is not loaded; load it first (it needs 3.1 GB)", told.getMessage());
        assertSame(e, told.getCause());
        assertSame(told, told.told(), "told once: an id may have a colon of its own");
    }

    @Test void anIdWithAColonOfItsOwnIsCutOnlyAtTheFirst() {
        var told = new NotLoadedException("CHAT:org/name:Q8_0", 1).told();
        assertEquals("org/name:Q8_0", told.model());
        assertSame(told, told.told());
    }
}
