package org.fornax4j.api.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventTest {

    private static final Instant AT = Instant.EPOCH;
    private static final List<Action> TWO = List.of(new Action("run", "chat", "a", null, "r1"),
            new Action("info", "chat", "b", null, "r1"));

    private static Event event(List<Action> actions, List<Boolean> asked) {
        return new Event(Caller.of("alice"), actions, Event.Outcome.COMPLETED, 200, AT, AT, "r1", asked);
    }

    @Test
    void eachActionIsMarkedInOrder() {
        Event e = event(TWO, List.of(true, false));
        assertTrue(e.asked(0));
        assertFalse(e.asked(1));
        assertThrows(IndexOutOfBoundsException.class, () -> e.asked(2));
    }

    @Test
    void withoutAskedNoneIsMarked() {
        assertEquals(List.of(false, false), event(TWO, null).asked());
        assertEquals(List.of(false, false),
                new Event(Caller.of("alice"), TWO, Event.Outcome.COMPLETED, 200, AT, AT, "r1").asked());
        assertEquals(List.of(), event(null, null).asked(), "no actions, none asked");
    }

    @Test
    void askedMustBeAsLongAsActionsAndHoldNoNull() {
        assertThrows(IllegalArgumentException.class, () -> event(TWO, List.of(true)));
        assertThrows(IllegalArgumentException.class, () -> event(null, List.of(true)));
        assertThrows(NullPointerException.class, () -> event(TWO, Arrays.asList(true, null)));
    }

    @Test
    void askedIsACopy() {
        List<Boolean> given = new ArrayList<>(List.of(true, true));
        Event e = event(TWO, given);
        given.set(0, false);
        assertTrue(e.asked(0));
        assertThrows(UnsupportedOperationException.class, () -> e.asked().set(0, false));
    }
}
