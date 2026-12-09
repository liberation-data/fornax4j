package org.liberationdata.fornax.jitllm;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.llama.LlamaModel.Options;
import org.liberationdata.fornax.llama.LlamaModel.Result;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatJsonTest {

    @Test void parsesMessagesAndSampling() {
        ChatJson.Request r = ChatJson.parse("""
                {"model": "x", "messages": [{"role": "system", "content": "Be brief."},
                 {"role": "user", "content": [{"type": "text", "text": "Hi "}, {"type": "text", "text": "there"}]}],
                 "max_completion_tokens": 20, "temperature": 0, "top_p": 0.5, "seed": 7, "stop": ["\\n\\n"]}""");
        assertEquals(2, r.messages().size());
        assertEquals("system", r.messages().get(0).role());
        assertEquals("Hi there", r.messages().get(1).content());
        assertEquals(20, r.maxTokens());
        assertEquals(0f, r.temperature());
        assertEquals(0.5f, r.topP());
        assertEquals(7, r.seed());
        assertEquals(List.of("\n\n"), r.stop());
    }

    @Test void defaultsWhatIsLeftOut() {
        ChatJson.Request r = ChatJson.parse("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"stop\": \"END\"}");
        assertEquals(Integer.MAX_VALUE, r.maxTokens(), "no limit but the context, as llama.cpp");
        assertEquals(-1, r.seed());
        assertEquals(0f, r.topP());
        assertNull(r.thinking());
        assertEquals(List.of("END"), r.stop());
    }

    @Test void readsThinkingAndClampsHugeTokenCounts() {
        assertEquals(false, ChatJson.parse("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"enable_thinking\": false}").thinking());
        assertEquals(true, ChatJson.parse("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"enable_thinking\": true}").thinking());
        assertEquals(Integer.MAX_VALUE, ChatJson.parse("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"max_tokens\": 1e12}").maxTokens());
    }

    /** max_tokens 0 or less is no limit but the context, as LlamaModel.chatJson (and Request.of for Options) has it. */
    @Test void noMaxTokensLimitAtZeroOrLess() {
        for (String max : List.of("0", "-1"))
            assertEquals(Integer.MAX_VALUE, ChatJson.parse("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"max_tokens\": "
                    + max + "}").maxTokens(), max);
    }

    /** chat_template_kwargs' enable_thinking turns thinking off too, as for LlamaModel; the request's own wins. */
    @Test void readsThinkingFromTheTemplateKwargs() {
        String hi = "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], ";
        assertEquals(false, ChatJson.parse(hi + "\"chat_template_kwargs\": {\"enable_thinking\": false}}").thinking());
        assertEquals(true, ChatJson.parse(hi + "\"enable_thinking\": true, \"chat_template_kwargs\": {\"enable_thinking\": false}}").thinking());
        assertNull(ChatJson.parse(hi + "\"chat_template_kwargs\": {\"other\": 1}, \"reasoning_effort\": \"low\"}").thinking());
    }

    /**
     * reasoning_effort "none" or "minimal" turns thinking off, for an OpenAI client that can't send enable_thinking; an
     * enable_thinking of the request's own, or in chat_template_kwargs, still wins, and other efforts leave it alone.
     */
    @Test void anEffortOfNoneOrMinimalTurnsThinkingOff() {
        String hi = "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], ";
        assertEquals(false, ChatJson.parse(hi + "\"reasoning_effort\": \"none\"}").thinking());
        assertEquals(false, ChatJson.parse(hi + "\"reasoning_effort\": \"minimal\"}").thinking());
        assertEquals(true, ChatJson.parse(hi + "\"reasoning_effort\": \"none\", \"enable_thinking\": true}").thinking());
        assertEquals(true, ChatJson.parse(hi + "\"reasoning_effort\": \"minimal\", \"chat_template_kwargs\": {\"enable_thinking\": true}}").thinking());
        for (String effort : List.of("low", "medium", "high"))
            assertNull(ChatJson.parse(hi + "\"reasoning_effort\": \"" + effort + "\"}").thinking(), effort);
        assertNull(ChatJson.parse(hi + "\"reasoning_effort\": 0}").thinking(), "not an effort");
        // an enable_thinking that isn't a boolean says nothing: chat_template_kwargs', then the effort, decide
        assertEquals(true, ChatJson.parse(hi + "\"enable_thinking\": \"yes\", \"chat_template_kwargs\": {\"enable_thinking\": true}, "
                + "\"reasoning_effort\": \"none\"}").thinking());
        assertEquals(false, ChatJson.parse(hi + "\"enable_thinking\": \"yes\", \"reasoning_effort\": \"none\"}").thinking());
        assertEquals(false, ChatJson.parse(hi + "\"chat_template_kwargs\": \"off\", \"reasoning_effort\": \"none\"}").thinking());
    }

    @Test void toolsThatMayNotBeCalledAreIgnored() {
        ChatJson.Request r = ChatJson.parse("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], "
                + "\"tools\": [{\"type\": \"function\"}], \"tool_choice\": \"none\"}");
        assertEquals(1, r.messages().size());
    }

    @Test void refusesWhatJitllmCannotDoAsABadRequest() {
        for (String req : List.of(
                "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"tools\": [{\"type\": \"function\"}]}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"json_schema\": {\"type\": \"object\"}}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"grammar\": \"root ::= x\"}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"response_format\": {\"type\": \"json_object\"}}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"stop\": 5}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], \"temperature\": \"hot\"}",
                "{\"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"image_url\"}]}]}",
                "{\"messages\": []}",
                "not json")) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> ChatJson.parse(req), req);
            assertTrue(e.getMessage().contains("(rc=7): "), e.getMessage());
        }
    }

    /**
     * jitllm samples with temperature and top-p alone: OpenAI's penalties and logit_bias are refused, naming them, rather
     * than a reply made without them passing for one made with them (#666); their values that ask for nothing pass.
     */
    @Test void refusesPenaltiesAndLogitBiasButNotTheirNothing() {
        String hi = "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], ";
        for (String[] bad : new String[][] {{"\"frequency_penalty\": 0.5}", "frequency_penalty"},
                {"\"presence_penalty\": -1}", "presence_penalty"}, {"\"logit_bias\": {\"15\": 5}}", "logit_bias"}}) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> ChatJson.parse(hi + bad[0]), bad[0]);
            assertEquals("jitllm (rc=7): " + bad[1] + " isn't supported by the jitllm engine", e.getMessage());
        }
        for (String fine : List.of("\"frequency_penalty\": 0}", "\"presence_penalty\": 0.0}", "\"logit_bias\": {}}"))
            assertEquals(1, ChatJson.parse(hi + fine).messages().size(), fine);
    }

    /** jitllm keeps no probabilities: logprobs is refused, naming it, rather than a reply passing without them (#667). */
    @Test void refusesLogprobsButNotFalse() {
        String hi = "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}], ";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ChatJson.parse(hi + "\"logprobs\": true, \"top_logprobs\": 3}"));
        assertEquals("jitllm (rc=7): logprobs isn't supported by the jitllm engine", e.getMessage());
        assertEquals(1, ChatJson.parse(hi + "\"logprobs\": false}").messages().size());
    }

    /** A request nested a million deep is a bad request like any JSON that isn't one, not a StackOverflowError. */
    @Test void aDeeplyNestedRequestIsABadRequest() {
        String deep = "{\"messages\": [{\"role\": \"user\", \"content\": " + "[".repeat(1_000_000);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ChatJson.parse(deep));
        assertTrue(e.getMessage().contains("nested more than 128 levels deep"), e.getMessage());
    }

    @Test void responseHasLlamaModelsShape() {
        Object doc = Json.parse(ChatJson.response(new ChatJson.Reply("Hello \"you\"", 5, 3, "length", false)));
        assertEquals("assistant", Json.get(doc, "message", "role"));
        assertEquals("Hello \"you\"", Json.get(doc, "message", "content"));
        assertNull(Json.get(doc, "message", "reasoning_content"));
        assertEquals("length", Json.get(doc, "finish_reason"));
        assertEquals(5L, Json.get(doc, "usage", "prompt_tokens"));
        assertEquals(3L, Json.get(doc, "usage", "completion_tokens"));
    }

    @Test void splitsALeadingThinkBlock() {
        Object doc = Json.parse(ChatJson.response(new ChatJson.Reply("<think>\nhmm\n</think>\n\nAnswer", 1, 1, "stop", false)));
        assertEquals("hmm", Json.get(doc, "message", "reasoning_content"));
        assertEquals("Answer", Json.get(doc, "message", "content"));
    }

    @Test void streamsAnOrdinaryReplyAtOnce() {
        List<String> out = new ArrayList<>();
        var c = new ChatJson.Content(out::add, false);
        c.accept(" ");
        c.accept("Let me");
        assertEquals(List.of(" Let me"), out, "nothing held back past the first characters");
        c.accept(" explain");
        c.finish();
        assertEquals(" Let me explain", String.join("", out));
        assertEquals("<b>bold</b>", streamed(false, "<", "b>bold</b>"));
    }

    @Test void streamsOnlyTheContent() {
        assertEquals("The answer", streamed(false, "<th", "ink>", "let me", " see</thi", "nk>\n\nThe", " answer"));
        assertEquals("", streamed(false, "<think>never closed"));
        assertEquals("51 ok", streamed(false, "<think>To solve it</think>", "", "\n\n", "51", " ok"));
    }

    @Test void splitsAReplyThatStartsInsideItsReasoning() {
        Object doc = Json.parse(ChatJson.response(new ChatJson.Reply("Okay, the user asks.\n</think>\n\n51", 1, 1, "stop", true)));
        assertEquals("Okay, the user asks.", Json.get(doc, "message", "reasoning_content"));
        assertEquals("51", Json.get(doc, "message", "content"));
        assertEquals("51", streamed(true, "Okay,", " the user asks.\n</th", "ink>\n\n", "51"));
    }

    @Test void aClosingTagInAnOrdinaryReplyIsText() {
        String text = "It closes the reasoning: </think> marks its end.";
        Object doc = Json.parse(ChatJson.response(new ChatJson.Reply(text, 1, 1, "stop", false)));
        assertEquals(text, Json.get(doc, "message", "content"));
        assertNull(Json.get(doc, "message", "reasoning_content"));
        assertEquals(text, streamed(false, "It closes the reasoning: </th", "ink> marks its end."));
    }

    @Test void refusesToolMessagesAndUnknownRoles() {
        for (String req : List.of(
                "{\"messages\": [{\"role\": \"tool\", \"content\": \"42\"}]}",
                "{\"messages\": [{\"role\": \"assistant\", \"content\": null, \"tool_calls\": [{\"id\": \"1\"}]}]}",
                "{\"messages\": [{\"role\": \"wizard\", \"content\": \"hi\"}]}")) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> ChatJson.parse(req), req);
            assertTrue(e.getMessage().contains("(rc=7): "), e.getMessage());
        }
        assertEquals("developer", ChatJson.parse("{\"messages\": [{\"role\": \"developer\", \"content\": \"x\"}]}").messages().get(0).role());
    }

    /**
     * jitllm cuts its reply at a stop sequence only once the reply is complete: a stream stops at the first one,
     * with none of it shown, and ends the generation there.
     */
    @Test void aStopSequenceEndsTheStreamAndTheGeneration() {
        List<String> out = new ArrayList<>();
        int[] stopped = {0};
        var s = new ChatJson.Stops(List.of("\n\n", "END"), out::add, () -> stopped[0]++);
        for (String p : List.of("Hel", "lo\n", "\nWorld", "more")) s.accept(p);
        s.finish();
        assertEquals("Hello", String.join("", out), "nothing from the stop on, nor what could have started one");
        assertEquals(1, stopped[0]);

        out.clear();
        var none = new ChatJson.Stops(List.of("END"), out::add, () -> stopped[0]++);
        for (String p : List.of("abcE", "N", "x")) none.accept(p);
        none.finish();
        assertEquals("abcENx", String.join("", out), "held back only while it could be a stop");
        assertEquals(1, stopped[0]);

        var silent = new ChatJson.Stops(List.of("END"), null, () -> stopped[0]++);   // not streamed: still stops
        silent.accept("the END");
        assertEquals(2, stopped[0]);
    }

    /** Of two stops in one piece the earlier ends it; what is held back never ends in half a surrogate pair. */
    @Test void stopsCutAtTheEarliestAndKeepSurrogatePairsWhole() {
        List<String> out = new ArrayList<>();
        var both = new ChatJson.Stops(List.of("\n\n", "END"), out::add, () -> {});
        both.accept("aEND\n\nb");
        both.finish();
        assertEquals(List.of("a"), out);

        out.clear();
        var pair = new ChatJson.Stops(List.of("END"), out::add, () -> {});
        pair.accept("😀x");   // an emoji, then x: holding 2 would let out its high surrogate alone
        assertEquals(List.of(), out, "the high surrogate waits with its low one");
        pair.accept("y");
        pair.finish();
        assertEquals(List.of("😀", "xy"), out);
    }

    private static String streamed(boolean opensInside, String... pieces) {
        List<String> out = new ArrayList<>();
        var c = new ChatJson.Content(out::add, opensInside);
        for (String p : pieces) c.accept(p);
        c.finish();
        return String.join("", out);
    }

    /** Options' thinking false turns reasoning off, as enable_thinking false does; true leaves the model's default. */
    @Test void optionsCarryThinking() {
        List<Message> hi = List.of(Message.user("hi"));
        assertEquals(Boolean.FALSE, ChatJson.Request.of(hi, Options.DEFAULT.withThinking(false)).thinking());
        assertNull(ChatJson.Request.of(hi, Options.DEFAULT).thinking());
    }

    /** chat()'s split, as LlamaModel's: the answer and the reasoning apart, streamed and complete alike. */
    @Test void streamsTheReasoningApartFromTheAnswer() {
        List<String> answer = new ArrayList<>(), thought = new ArrayList<>();
        var c = new ChatJson.Content(answer::add, thought::add, false);
        for (String p : List.of("<th", "ink>\n", "let me", " see</th", "ink>\n\n51", " ok")) c.accept(p);
        c.finish();
        assertEquals("let me see", String.join("", thought));
        assertEquals("51 ok", String.join("", answer));
        assertTrue(thought.stream().noneMatch(t -> t.contains("<")), "no part of </think> in the reasoning: " + thought);

        List<String> inside = new ArrayList<>(), after = new ArrayList<>();
        var d = new ChatJson.Content(after::add, inside::add, true);
        for (String p : List.of("Okay,", " so </", "b> is bold", "</think>", "\n\nBold")) d.accept(p);
        d.finish();
        assertEquals("Okay, so </b> is bold", String.join("", inside));
        assertEquals("Bold", String.join("", after));

        List<String> unclosed = new ArrayList<>();
        var e = new ChatJson.Content(null, unclosed::add, false);
        e.accept("<think>still going</thi");
        e.finish();
        assertEquals("still going</thi", String.join("", unclosed));

        var r = ChatJson.result(new Result("<think>\nhmm\n</think>\n\nAnswer", 3, 4), false);
        assertEquals(new Result("Answer", 3, 4, "hmm"), r);
        assertEquals(new Result("Plain", 3, 4, ""), ChatJson.result(new Result("Plain", 3, 4), false));
        assertEquals(new Result("51", 3, 4, "Okay."), ChatJson.result(new Result("Okay.\n</think>\n\n51", 3, 4), true));
    }

    /** The streamed reasoning and answer are exactly what chat() returns: no stray <think>, no trailing whitespace. */
    @Test void streamedReasoningIsTheResultsReasoning() {
        assertStreamsAsResult(true, "hmm", "51", "<think>", "\nhmm", "\n", "</think>", "\n\n51");
        assertStreamsAsResult(true, "hmm", "51", "<th", "ink>\nhmm", "\n\n</th", "ink>51");
        assertStreamsAsResult(true, "hmm", "51", "hmm \n", "</think>51");
        assertStreamsAsResult(false, "hmm", "51", "<think>\nhmm\n", "</think>\n\n51");
        assertStreamsAsResult(true, "still going", "", "<think>still going \n");
        assertStreamsAsResult(true, "", "", " <think>");
        assertStreamsAsResult(true, "<thi", "", "<thi");
    }

    /** A long run of whitespace in the reasoning is held apart, so streaming it stays linear. */
    @Test void heldBackWhitespaceStaysSmall() {
        String spaces = " ".repeat(16);
        var dropped = new ChatJson.Content(null, true);
        dropped.accept("some text");
        for (int i = 0; i < 10_000; i++) {
            dropped.accept(spaces);
            assertTrue(dropped.heldBack() <= "</think>".length(), "held back " + dropped.heldBack() + " after piece " + i);
        }

        List<String> answer = new ArrayList<>(), thought = new ArrayList<>();
        var kept = new ChatJson.Content(answer::add, thought::add, false);
        kept.accept("<think>a");
        for (int i = 0; i < 10_000; i++) kept.accept(spaces);
        kept.accept("b</think>c");
        kept.finish();
        assertEquals("a" + " ".repeat(160_000) + "b", String.join("", thought));
        assertEquals("c", String.join("", answer));

        List<String> trailing = new ArrayList<>();
        var last = new ChatJson.Content(null, trailing::add, false);
        last.accept("<think>a");
        for (int i = 0; i < 1_000; i++) last.accept("  ");
        last.accept("</think>c");
        last.finish();
        assertEquals("a", String.join("", trailing));
    }

    /**
     * A long run of whitespace at the very start of a reply is kept apart from the few characters that show whether
     * it opens with <think>, so looking for it stays cheap. heldBack() counts only those characters (and the
     * reasoning's held whitespace), not the leading whitespace kept as content.
     */
    @Test void leadingWhitespaceStaysSmall() {
        String spaces = " ".repeat(16);
        List<String> answer = new ArrayList<>();
        var inside = new ChatJson.Content(answer::add, true);
        for (int i = 0; i < 10_000; i++) {
            inside.accept(spaces);
            assertTrue(inside.heldBack() <= "<think>".length(), "held back " + inside.heldBack() + " after piece " + i);
        }
        inside.accept("hmm</think>ok");
        inside.finish();
        assertEquals("ok", String.join("", answer));

        List<String> content = new ArrayList<>();
        var plain = new ChatJson.Content(content::add, false);
        for (int i = 0; i < 10_000; i++) {
            plain.accept(spaces);
            assertTrue(plain.heldBack() <= "<think>".length(), "held back " + plain.heldBack() + " after piece " + i);
        }
        plain.accept("hello");
        plain.finish();
        assertEquals(" ".repeat(160_000) + "hello", String.join("", content));

        List<String> after = new ArrayList<>(), thought = new ArrayList<>();
        var opened = new ChatJson.Content(after::add, thought::add, false);
        opened.accept("   ");
        opened.accept("<think>x</think>y");
        opened.finish();
        assertEquals("x", String.join("", thought));
        assertEquals("y", String.join("", after));
    }

    /**
     * Every way of cutting a reply into two or three pieces streams what chat() returns for the whole reply, in both
     * prompt modes, with and without a reasoning consumer.
     */
    @Test void everySplitStreamsAsTheWholeReply() {
        List<String> replies = List.of("", "  \n ", "<think>", " <think>", "<think> \n", "<thi", "</think>",
                "<think>\nhmm\n</think>\n\n51", "  <think> a  b \n</think>  c d ", "<think>a</thinkx b</think>c",
                "hmm \n</think>51 ", "plain answer", "  plain </think> x", "<think>still going \n",
                "<think>a  </th", "a</think></think>b", "<think></think>", " \n<thinker> no");
        for (String reply : replies)
            for (boolean opensInside : new boolean[]{false, true})
                for (int i = 0; i <= reply.length(); i++)
                    for (int j = i; j <= reply.length(); j++) {
                        String[] pieces = {reply.substring(0, i), reply.substring(i, j), reply.substring(j)};
                        Result r = ChatJson.result(new Result(reply, 3, 4), opensInside);
                        List<String> answer = new ArrayList<>(), thought = new ArrayList<>(), alone = new ArrayList<>();
                        var c = new ChatJson.Content(answer::add, thought::add, opensInside);
                        var d = new ChatJson.Content(alone::add, opensInside);
                        for (String p : pieces) {
                            c.accept(p);
                            d.accept(p);
                        }
                        c.finish();
                        d.finish();
                        String at = List.of(pieces) + " opensInside=" + opensInside;
                        assertEquals(r.reasoning(), String.join("", thought), "reasoning streamed from " + at);
                        assertEquals(r.text(), String.join("", answer), "answer streamed from " + at);
                        assertEquals(r.text(), String.join("", alone), "answer alone streamed from " + at);
                    }
    }

    private static void assertStreamsAsResult(boolean opensInside, String reasoning, String text, String... pieces) {
        List<String> answer = new ArrayList<>(), thought = new ArrayList<>();
        var c = new ChatJson.Content(answer::add, thought::add, opensInside);
        for (String p : pieces) c.accept(p);
        c.finish();
        Result r = ChatJson.result(new Result(String.join("", pieces), 3, 4), opensInside);
        assertEquals(reasoning, r.reasoning());
        assertEquals(text, r.text());
        assertEquals(r.reasoning(), String.join("", thought), "reasoning streamed from " + List.of(pieces));
        assertEquals(r.text(), String.join("", answer), "answer streamed from " + List.of(pieces));
    }
}
