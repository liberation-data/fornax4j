package org.fornax4j.studio;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/** The upsampler's turn on its own ({@link UpsampleTurns}): what giving it back does when it is done twice. */
class UpsampleTurnsTest {
    @Test void aTurnGivenBackTwiceFreesItOnceSoAnotherRequestKeepsItsTurn() throws Exception {
        var turns = new UpsampleTurns();
        Runnable first = turns.take(() -> true);
        var second = CompletableFuture.supplyAsync(() -> turns.take(() -> true));
        waitsAlone(turns);
        first.run();
        Runnable secondsTurn = second.get(10, TimeUnit.SECONDS);
        first.run();   // again, after the second request took the turn: it must not free the second's
        var third = CompletableFuture.supplyAsync(() -> turns.take(() -> true));
        waitsAlone(turns);
        assertThrows(TimeoutException.class, () -> third.get(300, TimeUnit.MILLISECONDS), "the second still has the turn");
        secondsTurn.run();
        third.get(10, TimeUnit.SECONDS).run();
        assertEquals(0, turns.waiting());
    }

    /** Until one request waits for the turn; a request that took it at once instead (the turn freed) fails, never hangs. */
    private static void waitsAlone(UpsampleTurns turns) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (turns.waiting() != 1) {
            if (System.nanoTime() > until) fail("no request waits for the turn: it was free, so another took it at once");
            Thread.sleep(1);
        }
    }
}
