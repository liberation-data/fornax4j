package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.TokenLogprob;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContentTokensTest {
    /** "é" split across two tokens, as a byte-level vocabulary may split a character: neither token is the text alone. */
    private static final String SPLIT = "[{\"token\": \"\", \"logprob\": -1.0, \"bytes\": [195], \"top_logprobs\": []},"
            + " {\"token\": \"�\", \"logprob\": -0.5, \"bytes\": [169], \"top_logprobs\": []}]";

    /** A token as the engine lists one: its text, logprob and UTF-8 bytes, with one alternative, "?". */
    static String token(String text, double logprob) {
        StringBuilder bytes = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) bytes.append(bytes.isEmpty() ? "" : ", ").append(b & 0xff);
        return "{\"token\": " + Json.quote(text) + ", \"logprob\": " + logprob + ", \"bytes\": [" + bytes
                + "], \"top_logprobs\": [{\"token\": \"?\", \"logprob\": " + (logprob - 1) + ", \"bytes\": [63]}]}";
    }

    /** A token goes out with the piece that reaches its last byte, by bytes: a character's tokens with the character. */
    @Test void aTokenGoesWithThePieceThatFinishesIt() {
        ContentTokens lp = new ContentTokens();
        lp.add("[" + token("ab", -0.1) + "]");
        lp.add(SPLIT);
        lp.add("[" + token("cd", -0.2) + "]");
        assertEquals(4, lp.added());
        assertEquals(List.of(), lp.sent("a"), "half a token");
        assertEquals(List.of("ab"), lp.sent("b").stream().map(t -> Json.get(t, "token")).toList());
        assertEquals(List.of("", "�", "cd"), lp.sent("écd").stream().map(t -> Json.get(t, "token")).toList());
        assertEquals(List.of(), lp.sent("more"), "nothing left");
    }

    /** Not streamed, the tokens whole in the content are kept: those a stop sequence cut, even in part, aren't (#667). */
    @Test void withinKeepsTheTokensTheContentHolds() {
        Object tokens = Json.parse("[" + token("ab", -0.1) + ", " + SPLIT.substring(1, SPLIT.length() - 1) + "]");
        assertEquals(3, ContentTokens.within(tokens, "abé").size());
        assertEquals(2, ContentTokens.within(tokens, "abc").size(), "content that ends a byte into the character");
        assertEquals(1, ContentTokens.within(tokens, "ab").size());
        assertEquals(0, ContentTokens.within(tokens, "a").size());
        assertEquals(0, ContentTokens.within(tokens, null).size(), "a reply of tool calls alone");
        assertEquals(0, ContentTokens.within(null, "ab").size(), "an engine that gave none");
    }

    /** OpenAI's tokens as TokenLogprobs, their alternatives likeliest first, with nothing of their own (#683). */
    @Test void ofReadsOpenAisTokens() {
        List<TokenLogprob> tokens = ContentTokens.of(Json.parse("[" + token("hé", -0.25) + ", " + SPLIT.substring(1)));
        assertEquals(3, tokens.size());
        TokenLogprob first = tokens.getFirst();
        assertEquals("hé", first.token());
        assertEquals(-0.25, first.logprob());
        assertArrayEquals("hé".getBytes(StandardCharsets.UTF_8), first.bytes());
        assertEquals(List.of(new TokenLogprob("?", -1.25, new byte[] {63})), first.top());
        assertArrayEquals(new byte[] {(byte) 195}, tokens.get(1).bytes());
        assertEquals(List.of(), tokens.get(1).top());
        assertEquals(List.of(), ContentTokens.of(null));
    }

    /**
     * A server's reply is anyone's: an entry with no token or logprob is left out, bytes that aren't byte values are
     * none, rather than the reply failing for them.
     */
    @Test void ofLeavesOutWhatIsntAToken() {
        List<TokenLogprob> tokens = ContentTokens.of(Json.parse("[1, {\"token\": \"a\"}, {\"logprob\": -1},"
                + " {\"token\": \"b\", \"logprob\": -1, \"bytes\": [98, 300], \"top_logprobs\": [{\"token\": 5}]},"
                + " {\"token\": \"c\", \"logprob\": -2, \"bytes\": null}]"));
        assertEquals(List.of(new TokenLogprob("b", -1, new byte[0]), new TokenLogprob("c", -2, new byte[0])), tokens);
    }
}
