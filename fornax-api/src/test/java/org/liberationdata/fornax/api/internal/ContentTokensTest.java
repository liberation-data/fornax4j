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

    /** A token of bytes. */
    private static String bytesToken(int... bytes) {
        StringBuilder b = new StringBuilder();
        for (int x : bytes) b.append(b.isEmpty() ? "" : ", ").append(x);
        return "{\"token\": \"\", \"logprob\": -1.0, \"bytes\": [" + b + "], \"top_logprobs\": []}";
    }

    /**
     * Bytes that aren't UTF-8 are U+FFFD in the content, 3 bytes for each step llama.cpp's parser fails (#688): a lone
     * continuation byte, or a character's start the next byte cuts short; the tokens after them line up all the same.
     */
    @Test void bytesThatArentUtf8LineUpAsTheParserReadsThem() {
        ContentTokens lp = new ContentTokens();
        lp.add("[" + bytesToken(0x80) + ", " + bytesToken(0xE4) + ", " + token("ab", -0.1) + "]");
        assertEquals(List.of(), lp.sent(""), "nothing sent");
        assertEquals(1, lp.sent("\uFFFD").size(), "0x80 is one U+FFFD");
        assertEquals(1, lp.sent("\uFFFD").size(), "0xE4, cut short by 'a', is another");
        assertEquals(List.of(), lp.sent("a"), "half of ab");
        assertEquals(List.of("ab"), lp.sent("b").stream().map(t -> Json.get(t, "token")).toList());

        Object tokens = Json.parse("[" + bytesToken(0x80) + ", " + token("ab", -0.1) + ", " + bytesToken(0xE4) + "]");
        assertEquals(2, ContentTokens.within(tokens, "\uFFFDab").size(), "the last, unfinished, isn't in the content");
        assertEquals(1, ContentTokens.within(tokens, "\uFFFDa").size(), "cut by a stop sequence");
        assertEquals(0, ContentTokens.within(tokens, "ab").size(), "content shorter than the U+FFFD");
    }

    /**
     * A character's tokens end with it however many it takes, an empty one among them, and a start cut short by a
     * non-continuation byte is one U+FFFD for the bytes taken (a 4-byte start with 2 of them: 3 bytes); a lead no
     * character starts with (0xF8) and tokens whose bytes aren't byte values take their place in the text too (#688).
     */
    @Test void aCharacterOfSeveralTokensEndsTogether() {
        ContentTokens lp = new ContentTokens();
        lp.add("[" + bytesToken(0xF0) + ", " + bytesToken() + ", " + bytesToken(0x9F, 0x98) + ", " + bytesToken(0x80) + "]");
        assertEquals(4, lp.sent("\uD83D\uDE00").size(), "a 4-byte character: its tokens end with the last");

        ContentTokens cut = new ContentTokens();
        cut.add("[" + bytesToken(0xF0, 0x9F) + ", " + bytesToken(0xF8) + ", " + token("a", -0.1) + "]");
        assertEquals(1, cut.sent("\uFFFD").size(), "F0 9F, cut short by 0xF8: one U+FFFD");
        assertEquals(1, cut.sent("\uFFFD").size(), "0xF8 can't start a character: another");
        assertEquals(1, cut.sent("a").size());

        Object odd = Json.parse("[{\"token\": \"x\", \"logprob\": -1, \"bytes\": [300], \"top_logprobs\": []}, "
                + token("ab", -0.1) + "]");
        assertEquals(2, ContentTokens.within(odd, "ab").size(), "bytes that aren't byte values are none");
    }

    /** Not streamed, the tokens whole in the content are kept: those a stop sequence cut, even in part, aren't (#667). */
    @Test void withinKeepsTheTokensTheContentHolds() {
        Object tokens = Json.parse("[" + token("ab", -0.1) + ", " + SPLIT.substring(1, SPLIT.length() - 1) + "]");
        assertEquals(3, ContentTokens.within(tokens, "abé").size());
        assertEquals(1, ContentTokens.within(tokens, "abc").size(), "a character's tokens end with it: neither is whole");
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
