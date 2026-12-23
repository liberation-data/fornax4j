package org.fornax4j.api.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void withoutACallTheCallIsTheRequests() {
        assertEquals("r1", event(TWO, null).call());
        assertEquals("r1", new Event(Caller.of("alice"), TWO, Event.Outcome.COMPLETED, 200, AT, AT, "r1").call());
        assertEquals("r1", TWO.getFirst().call(), "an action's too");
        Action clip = new Action("run", "video", "v", null, "r1", "c2");
        Event e = new Event(Caller.of("alice"), List.of(clip), Event.Outcome.COMPLETED, 0, AT, AT, "r1", null, "c2");
        assertEquals("r1", e.request());
        assertEquals("c2", e.call());
        assertEquals("c2", e.actions().getFirst().call());
    }

    @Test
    void anEventBuiltWithoutGpuTimeOrABodyHashHasNeither() {
        for (Event e : List.of(event(TWO, null),
                new Event(Caller.of("alice"), TWO, Event.Outcome.COMPLETED, 200, AT, AT, "r1"),
                new Event(Caller.of("alice"), TWO, Event.Outcome.COMPLETED, 200, AT, AT, "r1", null, "c2"))) {
            assertNull(e.gpuTime());
            assertNull(e.bodySha256());
            assertFalse(e.gpuTimeComplete(), "no GPU time given: not a complete one");
        }
        Event given = new Event(Caller.of("alice"), TWO, Event.Outcome.COMPLETED, 200, AT, AT, "r1", null, "r1",
                java.time.Duration.ofSeconds(2), null);
        assertTrue(given.gpuTimeComplete(), "a GPU time given without the flag is a complete one");
    }
}
