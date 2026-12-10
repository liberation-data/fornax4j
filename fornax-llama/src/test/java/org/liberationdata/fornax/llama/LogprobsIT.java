package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.internal.JsonChat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * OpenAI's {@code logprobs} and {@code top_logprobs} from llama.cpp, on a serial model and in a slot (the two places a
 * chat samples): each token of the content with its log-probability and its likeliest alternatives', the model's own
 * (a softmax over every logit), streamed just before the content they bring and whole in the response, alike (#667).
 * Against Qwen3 0.6B, when it's in the Hugging Face cache and the native library is built; skipped otherwise.
 */
class LogprobsIT {
    private static LlamaModel model(int slots) {
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE));
        return slots == 0 ? new LlamaModel(p.get().toString(), -1, 1024) : new LlamaModel(p.get().toString(), -1, 1024, slots);
    }

    private static final String CAPITAL = "What is the capital of France? Answer in one sentence.";

    /** A greedy request, without thinking unless {@code thinking}, with these extra fields. */
    private static String ask(String question, int maxTokens, boolean thinking, String extra) {
        return "{\"messages\":[{\"role\":\"user\",\"content\":" + org.liberationdata.fornax.Json.quote(question) + "}],"
                + "\"temperature\":0,\"top_k\":1,\"max_tokens\":" + maxTokens + ",\"enable_thinking\":" + thinking
                + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private static List<Object> logprobs(Object reply) {
        Object lp = Json.get(reply, "logprobs");
        assertInstanceOf(List.class, lp, "the response's logprobs: " + reply);
        return list(lp);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object v) {
        assertInstanceOf(List.class, v);
        return (List<Object>) v;
    }

    private static double logprob(Object token) { return ((Number) Json.get(token, "logprob")).doubleValue(); }

    /** The tokens' bytes, put together. */
    private static byte[] bytes(List<Object> tokens) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Object t : tokens) for (Object b : list(Json.get(t, "bytes"))) out.write(((Number) b).intValue());
        return out.toByteArray();
    }

    private static String content(Object reply) {
        return Json.get(reply, "message", "content") instanceof String s ? s : "";
    }

    /**
     * Each token as OpenAI lists it, under greedy sampling: a logprob at most 0, the asked number of alternatives,
     * likeliest first, the chosen token the likeliest (it was picked for that) and their probabilities adding to at most
     * 1; the tokens' bytes are the content's, and here (plain text) their text too.
     */
    private static void greedyTokensAreTheContents(Object reply, int top) {
        List<Object> tokens = logprobs(reply);
        assertFalse(tokens.isEmpty(), String.valueOf(reply));
        StringBuilder text = new StringBuilder();
        for (Object t : tokens) {
            double lp = logprob(t);
            assertTrue(lp <= 0, "logprob " + lp);
            List<Object> alts = list(Json.get(t, "top_logprobs"));
            assertEquals(top, alts.size(), String.valueOf(t));
            double sum = 0, before = 0;
            for (int i = 0; i < alts.size(); i++) {
                double a = logprob(alts.get(i));
                assertTrue(a <= 0, "an alternative's logprob " + a);
                assertTrue(lp >= a, "greedy: the chosen token is the likeliest: " + t);
                if (i > 0) assertTrue(a <= before, "likeliest first: " + t);
                before = a;
                sum += Math.exp(a);
            }
            assertTrue(sum <= 1 + 1e-5, "the alternatives' probabilities add to " + sum);
            if (top > 0) {
                assertEquals(Json.get(t, "token"), Json.get(alts.getFirst(), "token"), "the likeliest is the one chosen");
                assertEquals(lp, logprob(alts.getFirst()), 1e-6);
            }
            text.append((String) Json.get(t, "token"));
        }
        assertEquals(content(reply), text.toString());
        assertArrayEquals(content(reply).getBytes(StandardCharsets.UTF_8), bytes(tokens));
    }

    /** The tokens streamed before the content they bring, and the content, from a streamed call. */
    private record Streamed(List<Object> tokens, String content, String reply) {}

    private static Streamed streamed(LlamaModel m, String request) {
        List<Object> tokens = new ArrayList<>();
        StringBuilder content = new StringBuilder();
        boolean[] tokensFirst = {false};
        String reply = m.chatJson(request, piece -> {
            if (!piece.isEmpty() && piece.charAt(0) == JsonChat.LOGPROBS_MARK) {
                List<Object> those = list(Json.parse(piece.substring(1)));
                assertFalse(those.isEmpty(), "a piece of logprobs has tokens");
                tokens.addAll(those);
                tokensFirst[0] = true;
            } else if (!piece.isEmpty() && piece.charAt(0) != JsonChat.REASONING_MARK && piece.charAt(0) != JsonChat.TOOL_CALL_MARK) {
                content.append(piece);
                // a token goes out just before the content that finishes it: never after, never before its content
                byte[] sent = content.toString().getBytes(StandardCharsets.UTF_8), covered = bytes(tokens);
                assertTrue(covered.length <= sent.length
                        && java.util.Arrays.equals(covered, java.util.Arrays.copyOf(sent, covered.length)), "the tokens come first");
            }
        });
        assertTrue(tokensFirst[0], "logprobs were streamed");
        return new Streamed(tokens, content.toString(), reply);
    }

    private static void checks(LlamaModel m) {
        Object five = Json.parse(m.chatJson(ask(CAPITAL, 24, false, "\"logprobs\":true,\"top_logprobs\":5"), null));
        greedyTokensAreTheContents(five, 5);
        assertTrue(content(five).contains("Paris"), content(five));
        Object none = Json.parse(m.chatJson(ask(CAPITAL, 24, false, "\"logprobs\":true"), null));
        greedyTokensAreTheContents(none, 0);
        assertEquals(content(five), content(none));
        assertEquals(20, list(Json.get(logprobs(Json.parse(m.chatJson(ask(CAPITAL, 4, false,
                "\"logprobs\":true,\"top_logprobs\":20"), null))).getFirst(), "top_logprobs")).size(), "OpenAI's most");
        Object off = Json.parse(m.chatJson(ask(CAPITAL, 24, false, "\"logprobs\":false"), null));
        assertNull(Json.get(off, "logprobs"), "none unless asked");
        assertEquals(content(five), content(off), "asking changes nothing of the reply");

        // streamed: the same tokens as the response's, sampled freely. Not compared with a second call's: a seed
        // repeats a reply only where the logits do, and on a GPU they move with the batch (a slot's cached prompt)
        String sampled = "{\"messages\":[{\"role\":\"user\",\"content\":\"Write a short poem about the sea.\"}],"
                + "\"temperature\":0.9,\"seed\":42,\"max_tokens\":40,\"enable_thinking\":false,\"logprobs\":true,\"top_logprobs\":3}";
        Streamed s = streamed(m, sampled);
        Object whole = Json.parse(s.reply());
        assertEquals(logprobs(whole), s.tokens(), "streamed as in the response");
        assertEquals(content(whole), s.content());
        Object unstreamed = Json.parse(m.chatJson(sampled, null));
        assertArrayEquals(content(unstreamed).getBytes(StandardCharsets.UTF_8), bytes(logprobs(unstreamed)),
                "unstreamed, the tokens are the content too");
        for (Object t : s.tokens()) {
            assertTrue(logprob(t) <= 0);
            assertEquals(3, list(Json.get(t, "top_logprobs")).size());
        }
    }

    /**
     * The reasoning's tokens, and the template's markup around it, aren't the content's: OpenAI's logprobs.content has the
     * content alone. The tokens' bytes are the content's exactly.
     */
    private static void reasoningIsLeftOut(LlamaModel m) {
        Object r = Json.parse(m.chatJson(ask("What is 2 + 2? Answer with the number.", 600, true, "\"logprobs\":true,\"top_logprobs\":2"), null));
        assertFalse(((String) Json.get(r, "message", "reasoning_content")).isEmpty(), "it reasoned: " + r);
        assertFalse(content(r).isEmpty(), "and answered: " + r);
        assertArrayEquals(content(r).getBytes(StandardCharsets.UTF_8), bytes(logprobs(r)), String.valueOf(r));
        Streamed s = streamed(m, ask("What is 2 + 2? Answer with the number.", 600, true, "\"logprobs\":true,\"stream_reasoning\":true"));
        assertArrayEquals(s.content().getBytes(StandardCharsets.UTF_8), bytes(s.tokens()));
    }

    /**
     * A template with a tool-call format (Qwen3's): the call's tokens, and its markup's, aren't the content's, and the
     * tokens listed are the content's exactly (none before the call, here), streamed or not; it thinks first, as
     * the 0.6B calls the tool more surely so.
     */
    private static void toolCallsAreLeftOut(LlamaModel m) {
        String tools = "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"description\":"
                + "\"Current weather for a city\",\"parameters\":{\"type\":\"object\",\"properties\":{\"city\":"
                + "{\"type\":\"string\"}},\"required\":[\"city\"]}}}],\"logprobs\":true,\"top_logprobs\":1";
        for (String q : List.of("What's the weather in Nashville right now?")) {
            Object r = Json.parse(m.chatJson(ask(q, 800, true, tools), null));
            assertInstanceOf(List.class, Json.get(r, "message", "tool_calls"), "it called the tool: " + r);
            assertArrayEquals(content(r).getBytes(StandardCharsets.UTF_8), bytes(logprobs(r)), String.valueOf(r));
            List<Object> tokens = new ArrayList<>();
            StringBuilder streamed = new StringBuilder();
            String reply = m.chatJson(ask(q, 800, true, tools + ",\"stream_tool_calls\":true"), piece -> {
                if (!piece.isEmpty() && piece.charAt(0) == JsonChat.LOGPROBS_MARK) tokens.addAll(list(Json.parse(piece.substring(1))));
                else if (!piece.isEmpty() && piece.charAt(0) != JsonChat.TOOL_CALL_MARK) streamed.append(piece);
            });
            assertArrayEquals(content(Json.parse(reply)).getBytes(StandardCharsets.UTF_8), bytes(logprobs(Json.parse(reply))), reply);
            assertArrayEquals(streamed.toString().getBytes(StandardCharsets.UTF_8), bytes(tokens), "streamed: " + reply);
        }
    }

    /**
     * A character the vocabulary splits over several tokens (an emoji often is): each token's bytes are its own, its text
     * valid UTF-8 (U+FFFD for a byte that can't start a character, nothing for one it doesn't finish, as llama-server),
     * and the bytes put together are the content's.
     */
    private static void splitCharactersKeepTheirBytes(LlamaModel m) {
        Object r = Json.parse(m.chatJson(ask("Reply with only these three emoji and nothing else: 🦊🎉🧩",
                16, false, "\"logprobs\":true,\"top_logprobs\":1"), null));
        assertArrayEquals(content(r).getBytes(StandardCharsets.UTF_8), bytes(logprobs(r)), String.valueOf(r));
        boolean split = false;
        for (Object t : logprobs(r)) {
            String text = (String) Json.get(t, "token");
            byte[] own = bytes(List.of(t));
            if (!java.util.Arrays.equals(text.getBytes(StandardCharsets.UTF_8), own)) split = true;
        }
        assertTrue(split, "some token holds part of a character: " + r);
        // streamed, each piece of content is whole characters, and the tokens before it its bytes exactly
        Streamed s = streamed(m, ask("Reply with only these three emoji and nothing else: 🦊🎉🧩", 16, false,
                "\"logprobs\":true,\"top_logprobs\":1"));
        assertEquals(content(r), s.content());
        assertArrayEquals(s.content().getBytes(StandardCharsets.UTF_8), bytes(s.tokens()), s.reply());

        // a token with text and then a character's start (" " and an emoji's first bytes) goes out with that
        // character's content, not before it (streamed checks), and is listed once
        String spaced = ask("Reply with only this and nothing else: Hi 🦊 and 🎉", 16, false,
                "\"logprobs\":true,\"top_logprobs\":1");
        Object sr = Json.parse(m.chatJson(spaced, null));
        assertArrayEquals(content(sr).getBytes(StandardCharsets.UTF_8), bytes(logprobs(sr)), String.valueOf(sr));
        assertTrue(logprobs(sr).stream().anyMatch(t -> {
            byte[] text = ((String) Json.get(t, "token")).getBytes(StandardCharsets.UTF_8), own = bytes(List.of(t));
            return text.length > 0 && text.length < own.length
                    && java.util.Arrays.equals(text, java.util.Arrays.copyOf(own, text.length));
        }), "some token has text and then part of a character: " + sr);
        Streamed ss = streamed(m, spaced);
        assertEquals(content(sr), ss.content());
        assertArrayEquals(ss.content().getBytes(StandardCharsets.UTF_8), bytes(ss.tokens()), ss.reply());
    }

    /**
     * Network input: logprobs that isn't a boolean, or top_logprobs outside 0 to 20 or above 0 without logprobs, fails
     * with 7; top_logprobs 0 without logprobs asks for nothing, and passes with none (#393).
     */
    private static void badValuesAreRefused(LlamaModel m) {
        for (String[] bad : new String[][] {{"\"logprobs\":1", "logprobs must be true or false"},
                {"\"logprobs\":\"true\"", "logprobs must be true or false"},
                {"\"logprobs\":true,\"top_logprobs\":21", "top_logprobs must be a whole number from 0 to 20"},
                {"\"logprobs\":true,\"top_logprobs\":-1", "top_logprobs must be a whole number from 0 to 20"},
                {"\"logprobs\":true,\"top_logprobs\":18446744073709551615", "top_logprobs must be a whole number from 0 to 20"},
                {"\"logprobs\":true,\"top_logprobs\":2.5", "top_logprobs must be a whole number from 0 to 20"},
                {"\"logprobs\":true,\"top_logprobs\":\"3\"", "top_logprobs must be a whole number from 0 to 20"},
                {"\"top_logprobs\":3", "top_logprobs needs logprobs: true"},
                {"\"logprobs\":false,\"top_logprobs\":1", "top_logprobs needs logprobs: true"},
                {"\"top_logprobs\":21", "top_logprobs must be a whole number from 0 to 20"}}) {
            var e = assertThrows(IllegalStateException.class, () -> m.chatJson(ask(CAPITAL, 4, false, bad[0]), null), bad[0]);
            assertTrue(e.getMessage().contains("(rc=7)") && e.getMessage().endsWith(bad[1]), e.getMessage());
        }
        for (String nothing : List.of("\"top_logprobs\":0", "\"logprobs\":false,\"top_logprobs\":0", "\"logprobs\":null,\"top_logprobs\":null"))
            assertNull(Json.get(Json.parse(m.chatJson(ask(CAPITAL, 2, false, nothing), null)), "logprobs"), nothing);
    }

    /** Qwen3's tokens for single bytes: 0x80, which only continues a character, and 0xE4, which starts a 3-byte one. */
    private static final int BYTE_80 = 222, BYTE_E4 = 160;

    /**
     * A token whose bytes aren't UTF-8 becomes U+FFFD in the content, as llama.cpp's parser makes it, and it and the
     * tokens after it are still listed (#688): every token here comes after one that isn't. Lone continuation bytes are
     * one U+FFFD each; a 3-byte character's first byte cut short by the next is one too, and one the reply ends on is
     * left out of the content (the parser's), and so its token isn't listed.
     */
    private static void tokensThatArentUtf8AreListed(LlamaModel m) {
        for (int[] forced : new int[][] {{BYTE_80, 0x80, 4}, {BYTE_E4, 0xE4, 3}}) {
            String request = ask(CAPITAL, 4, false, "\"logprobs\":true,\"top_logprobs\":1,\"logit_bias\":{\"" + forced[0] + "\":100}");
            Object r = Json.parse(m.chatJson(request, null));
            assertEquals("\uFFFD".repeat(forced[2]), content(r), String.valueOf(r));
            List<Object> tokens = logprobs(r);
            assertEquals(forced[2], tokens.size(), "each token the content has, the ones after the first included: " + r);
            for (Object t : tokens) assertEquals(List.of(forced[1]), list(Json.get(t, "bytes")).stream()
                    .map(b -> ((Number) b).intValue()).toList(), String.valueOf(t));

            List<Object> streamedTokens = new ArrayList<>();
            StringBuilder streamedContent = new StringBuilder();
            String whole = m.chatJson(request, piece -> {
                if (!piece.isEmpty() && piece.charAt(0) == JsonChat.LOGPROBS_MARK) streamedTokens.addAll(list(Json.parse(piece.substring(1))));
                else if (!piece.isEmpty() && piece.charAt(0) != JsonChat.REASONING_MARK && piece.charAt(0) != JsonChat.TOOL_CALL_MARK)
                    streamedContent.append(piece);
            });
            assertEquals(content(r), streamedContent.toString());
            assertEquals(logprobs(Json.parse(whole)), streamedTokens, "streamed as in the response");
        }
    }

    @Test void logprobsOnASerialModel() {
        try (LlamaModel m = model(0)) {
            checks(m);
            reasoningIsLeftOut(m);
            toolCallsAreLeftOut(m);
            splitCharactersKeepTheirBytes(m);
            tokensThatArentUtf8AreListed(m);
            badValuesAreRefused(m);
        }
    }

    @Test void logprobsInASlot() {
        try (LlamaModel m = model(2)) {
            checks(m);
            reasoningIsLeftOut(m);
            toolCallsAreLeftOut(m);
            splitCharactersKeepTheirBytes(m);
            tokensThatArentUtf8AreListed(m);
            badValuesAreRefused(m);
        }
    }
}
