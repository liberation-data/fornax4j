package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.Json.get;

class LogprobsTest {
    /** "é" split across two tokens, as a byte-level vocabulary may split a character: neither token is the text alone. */
    private static final String SPLIT = "[{\"token\": \"\", \"logprob\": -1.0, \"bytes\": [195], \"top_logprobs\": []},"
            + " {\"token\": \"\uFFFD\", \"logprob\": -0.5, \"bytes\": [169], \"top_logprobs\": []}]";

    /** A token goes out with the piece that reaches its last byte, by bytes: a character's tokens with the character. */
    @Test void aTokenGoesWithThePieceThatFinishesIt() {
        Logprobs lp = new Logprobs();
        lp.add("[" + StubEngines.token("ab", -0.1) + "]");
        lp.add(SPLIT);
        lp.add("[" + StubEngines.token("cd", -0.2) + "]");
        assertEquals(List.of(), lp.sent("a"), "half a token");
        assertEquals(List.of("ab"), lp.sent("b").stream().map(t -> get(t, "token")).toList());
        assertEquals(List.of("", "\uFFFD", "cd"), lp.sent("\u00e9cd").stream().map(t -> get(t, "token")).toList());
        assertEquals(List.of(), lp.sent("more"), "nothing left");
    }

    /** Not streamed, the tokens whole in the content are kept: those a stop sequence cut, even in part, aren't (#667). */
    @Test void withinKeepsTheTokensTheContentHolds() {
        Object tokens = org.liberationdata.fornax.Json.parse("[" + StubEngines.token("ab", -0.1) + ", "
                + SPLIT.substring(1, SPLIT.length() - 1) + "]");
        assertEquals(3, Logprobs.within(tokens, "ab\u00e9").size());
        assertEquals(2, Logprobs.within(tokens, "abc").size(), "content that ends a byte into the character");
        assertEquals(1, Logprobs.within(tokens, "ab").size());
        assertEquals(0, Logprobs.within(tokens, "a").size());
        assertEquals(0, Logprobs.within(tokens, null).size(), "a reply of tool calls alone");
        assertEquals(0, Logprobs.within(null, "ab").size(), "an engine that gave none");
        assertNull(get(Logprobs.of(List.of()), "refusal"));
        assertEquals(List.of(), get(Logprobs.of(List.of()), "content"));
    }
}
