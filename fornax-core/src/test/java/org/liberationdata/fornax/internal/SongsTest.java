package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The bounds every song path checks a request against, the server's and the providers' alike. */
class SongsTest {
    static Songs.Request request(String prompt, String lyrics, int seconds) {
        return new Songs.Request(prompt, lyrics, seconds, 7, null);
    }

    static String refusal(Songs.Request r) {
        return assertThrows(IllegalArgumentException.class, () -> Songs.check(r)).getMessage();
    }

    /** Each bound itself is taken, as are the smallest values: a one-character prompt, no lyrics, one second. */
    @Test
    void takesEachBound() {
        assertDoesNotThrow(() -> Songs.check(request("p".repeat(Songs.MAX_PROMPT), "l".repeat(Songs.MAX_LYRICS), Songs.MAX_SECONDS)));
        assertDoesNotThrow(() -> Songs.check(request("p", null, 1)));
        assertDoesNotThrow(() -> Songs.check(request("rock", "", 1)));
    }

    /** One past each bound is refused, in the server's words. */
    @Test
    void refusesOnePastEachBound() {
        assertEquals("prompt can be at most 2048 characters", refusal(request("p".repeat(Songs.MAX_PROMPT + 1), null, 1)));
        assertEquals("prompt is required", refusal(request(null, null, 1)));
        assertEquals("prompt is required", refusal(request(" ", null, 1)), "blank, as the server refuses it");
        assertEquals("prompt has a NUL character in it", refusal(request("a\0b", null, 1)));
        assertEquals("lyrics can be at most 8192 characters", refusal(request("rock", "l".repeat(Songs.MAX_LYRICS + 1), 1)));
        assertEquals("lyrics has a NUL character in it", refusal(request("rock", "a\0b", 1)));
        assertEquals("duration must be a whole number (1 or more)", refusal(request("rock", null, 0)));
        assertEquals("duration must be a whole number (1 or more)", refusal(request("rock", null, Integer.MIN_VALUE)));
        assertEquals("duration can be at most 600", refusal(request("rock", null, Songs.MAX_SECONDS + 1)));
    }

    /** The field checks the server makes on their own, with the same messages. */
    @Test
    void fieldChecksMatchTheWholeCheck() {
        assertDoesNotThrow(() -> Songs.checkPrompt("p".repeat(Songs.MAX_PROMPT)));
        assertThrows(IllegalArgumentException.class, () -> Songs.checkPrompt("p".repeat(Songs.MAX_PROMPT + 1)));
        assertDoesNotThrow(() -> Songs.checkLyrics(null));
        assertDoesNotThrow(() -> Songs.checkLyrics("l".repeat(Songs.MAX_LYRICS)));
        assertThrows(IllegalArgumentException.class, () -> Songs.checkLyrics("l".repeat(Songs.MAX_LYRICS + 1)));
    }
}
