package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.ContextFullException;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

class EnginesTest {
    /** fornax-sd has one progress sink for the process: two runs at once each see only their own steps. */
    @Test void eachRunGetsItsOwnSteps() throws Exception {
        var barrier = new CyclicBarrier(2);
        List<String> a = new CopyOnWriteArrayList<>(), b = new CopyOnWriteArrayList<>();
        Thread ta = Thread.ofPlatform().start(() -> run(barrier, "a", a));
        Thread tb = Thread.ofPlatform().start(() -> run(barrier, "b", b));
        ta.join();
        tb.join();
        assertEquals(List.of("a1", "a2", "a3"), a);
        assertEquals(List.of("b1", "b2", "b3"), b);
        // Outside a run (a model loading, say), steps go nowhere.
        Engines.PROGRESS.progress(1, 1, 0f);
    }

    /**
     * A local llama model's prompt longer than its context (rc 2) is fornax-core's ContextFullException, without the
     * code, so the chat's error event has {@code context_length_exceeded} as with a server; its other failures as they are.
     */
    @Test void aLocalPromptLongerThanTheContextIsContextFull() {
        var full = Engines.llamaFailure(new IllegalStateException("llama chat failed (rc=2): the prompt is longer than the context"));
        assertInstanceOf(ContextFullException.class, full);
        assertEquals("the prompt is longer than the context", full.getMessage());
        assertEquals(StudioServer.CONTEXT_FULL, StudioServer.failed(full).get("code"));
        var engine = new IllegalStateException("llama chat failed (rc=1): decode failed");
        assertSame(engine, Engines.llamaFailure(engine));
        var bad = new IllegalStateException("llama chat failed (rc=7): bad input");
        assertSame(bad, Engines.llamaFailure(bad));
    }

    private static void run(CyclicBarrier barrier, String name, List<String> seen) {
        Engines.stepping((s, n, t) -> seen.add(name + s), () -> {
            for (int s = 1; s <= 3; s++) {
                try { barrier.await(); } catch (Exception e) { throw new IllegalStateException(e); }
                Engines.PROGRESS.progress(s, 3, 0f);  // as the native callback does, on the thread generating
            }
            return null;
        });
    }
}
