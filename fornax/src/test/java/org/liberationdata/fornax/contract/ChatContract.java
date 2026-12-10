package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingConsumer;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.ChatDelta;
import org.liberationdata.fornax.api.ChatRequest;
import org.liberationdata.fornax.api.ContextFullException;
import org.liberationdata.fornax.api.Embedder;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelFailedException;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.TokenLogprob;
import org.liberationdata.fornax.api.Tool;
import org.liberationdata.fornax.api.ToolCall;
import org.liberationdata.fornax.api.ToolChoice;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a {@link Chat} does wherever its model runs: one suite, run in-process ({@link InProcessChatIT}) and on a
 * Fornax4j Server ({@link RemoteChatIT}), so the two can't come to answer, cancel or fail differently.
 */
abstract class ChatContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    Chat chat() { return fornax().chat(Sides.CHAT); }

    /** Runs {@code work} on a Fornax of its own whose chat model isn't loaded yet, closed after it. */
    abstract void withAColdModel(ThrowingConsumer<Fornax> work) throws Throwable;

    static final List<Message> SUM = List.of(Message.user("What is 2+2? Answer with the number only."));

    @Test
    void answers() {
        Reply r = chat().chat(SUM);
        assertTrue(r.text().contains("4"), r.text());
        assertEquals("stop", r.finishReason());
        assertTrue(r.promptTokens() > 0 && r.completionTokens() > 0, r.toString());
    }

    @Test
    void answersOffTheCallingThread() throws Exception {
        Reply r = chat().chatAsync(SUM).get(5, TimeUnit.MINUTES);
        assertTrue(r.text().contains("4"), r.text());
        assertEquals("stop", r.finishReason());
    }

    @Test
    void cancellingTheFutureStopsTheAnswerAndFreesTheModel() throws Exception {
        var counting = chat().chatAsync(List.of(Message.user("Count from 1 to 2000, one number per line.")));
        Thread.sleep(500);   // under way, or about to be
        assertTrue(counting.cancel(true));
        assertTrue(counting.isCancelled());
        // the model takes one request at a time: this answers soon only if the count stopped
        Reply next = chat().chatAsync(SUM).get(60, TimeUnit.SECONDS);
        assertTrue(next.text().contains("4"), next.text());
    }

    /**
     * A bad request, and of its own type, {@link ContextFullException}, in-process as from a server's
     * {@code context_length_exceeded}: what a caller catches to offer a shorter conversation or a larger context.
     */
    @Test
    void aPromptLongerThanTheContextIsABadRequest() {
        String tooLong = "kiln ".repeat(20_000);   // past the 8192 tokens both load a model with
        assertThrows(ContextFullException.class, () -> chat().chat(List.of(Message.user(tooLong))));
        var async = assertThrows(ExecutionException.class,
                () -> chat().chatAsync(List.of(Message.user(tooLong))).get(5, TimeUnit.MINUTES));
        assertInstanceOf(ContextFullException.class, async.getCause(), "off the calling thread too");
    }

    /**
     * A model whose computation fails part-way (the test build's throw, as a GPU failing) is fornax-api's
     * {@link ModelFailedException}, with the one fixed message on both sides and no device lost, sync and async; the
     * next call, on a fresh open, loads it again and answers. Skipped unless the library is a test build.
     */
    @Test
    void aModelThatFailsPartWayIsToldTheSameWayAndLoadedAgain() throws Exception {
        LlamaTestBuild.assumeTestBuild();
        chat().chat(SUM);   // loaded, so that the throw is the call's, not the load's
        LlamaTestBuild.throwAt(1);
        try {
            var e = assertThrows(ModelFailedException.class, () -> chat().chat(SUM));
            assertEquals(ModelFailedException.FAILED, e.getMessage());
            assertFalse(e.deviceLost());
        } finally { LlamaTestBuild.throwAt(0); }
        assertTrue(chat().chat(SUM).text().contains("4"), "loaded again");

        LlamaTestBuild.throwAt(1);
        try {
            var async = assertThrows(ExecutionException.class, () -> chat().chatAsync(SUM).get(5, TimeUnit.MINUTES));
            assertInstanceOf(ModelFailedException.class, async.getCause(), "off the calling thread too");
            assertEquals(ModelFailedException.FAILED, async.getCause().getMessage());
        } finally { LlamaTestBuild.throwAt(0); }
        assertTrue(chat().chatAsync(SUM).get(5, TimeUnit.MINUTES).text().contains("4"), "loaded again");
    }

    // ---- the streamed, tools-capable chat ----

    @Test
    void streamedPiecesJoinToTheReply() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = chat().chat(ChatRequest.of(SUM).withTemperature(0), deltas::add);
        assertTrue(r.text().contains("4"), r.text());
        assertEquals("stop", r.finishReason());
        StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
        for (ChatDelta d : deltas) (d.reasoning() ? reasoning : text).append(d.text());
        assertEquals(r.text(), text.toString());
        assertEquals(r.reasoning(), reasoning.toString());
        assertTrue(r.promptTokens() > 0 && r.completionTokens() > 0, r.toString());
        assertTrue(r.firstToken().compareTo(r.elapsed()) <= 0 && r.elapsed().isPositive(), r.toString());
    }

    /**
     * A call that loads its model says so, LOADING then LOADED, before any piece, and times the generation from the
     * load's end; a call on the model loaded already gives neither, and no load time. As Fornax4j Studio shows it.
     */
    @Test
    void aColdModelSaysItIsLoadingThenLoadedAndAWarmOneNeither() throws Throwable {
        withAColdModel(cold -> {
            Chat chat = cold.chat(Sides.CHAT);
            var request = ChatRequest.of(SUM).withThinking(false).withTemperature(0);
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply first = chat.chat(request, deltas::add);
            assertEquals(List.of(ChatDelta.Kind.LOADING, ChatDelta.Kind.LOADED),
                    deltas.subList(0, 2).stream().map(ChatDelta::kind).toList(), deltas.toString());
            assertTrue(deltas.subList(2, deltas.size()).stream().allMatch(d -> d.kind() == ChatDelta.Kind.TEXT), deltas.toString());
            Duration load = deltas.get(1).load();
            assertTrue(load.isPositive(), deltas.toString());
            assertTrue(first.load().plusMillis(1).compareTo(load) >= 0, "the wait, the load in it: " + first + " " + load);
            assertTrue(first.load().plus(first.firstToken()).compareTo(first.elapsed()) <= 0, first.toString());
            assertTrue(first.text().contains("4"), first.text());

            deltas.clear();
            Reply warm = chat.chat(request, deltas::add);
            assertTrue(deltas.stream().allMatch(d -> d.kind() == ChatDelta.Kind.TEXT), deltas.toString());
            assertEquals(Duration.ZERO, warm.load());
        });
    }

    @Test
    void thinkingOffGivesNoReasoning() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = chat().chat(ChatRequest.of(SUM).withThinking(false).withTemperature(0), deltas::add);
        assertEquals("", r.reasoning());
        assertTrue(deltas.stream().noneMatch(ChatDelta::reasoning), deltas.toString());
        assertTrue(r.text().contains("4"), r.text());
    }

    /**
     * Logprobs come with the answer alike in-process and from a server (#683): the reply's tokens are its text's, byte
     * for byte, and the pieces' joined; each with the alternatives asked for, likeliest first; the reasoning's pieces
     * have none, and nothing has any unless asked.
     */
    @Test
    void logprobsComeWithTheAnswer() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = chat().chat(ChatRequest.of(SUM).withTemperature(0).withLogprobs(3), deltas::add);
        assertTrue(r.text().contains("4"), r.text());
        var bytes = new java.io.ByteArrayOutputStream();
        for (TokenLogprob t : r.logprobs()) {
            bytes.writeBytes(t.bytes());
            assertTrue(t.logprob() <= 0, t.toString());
            assertEquals(3, t.top().size(), t.toString());
            for (int i = 1; i < t.top().size(); i++)
                assertTrue(t.top().get(i).logprob() <= t.top().get(i - 1).logprob(), "likeliest first: " + t);
        }
        assertArrayEquals(r.text().getBytes(java.nio.charset.StandardCharsets.UTF_8), bytes.toByteArray());
        assertEquals(r.logprobs(), deltas.stream().flatMap(d -> d.logprobs().stream()).toList());
        assertTrue(deltas.stream().filter(ChatDelta::reasoning).allMatch(d -> d.logprobs().isEmpty()));

        deltas.clear();
        Reply none = chat().chat(ChatRequest.of(SUM).withThinking(false).withTemperature(0), deltas::add);
        assertEquals(List.of(), none.logprobs());
        assertTrue(deltas.stream().allMatch(d -> d.logprobs().isEmpty()));
    }

    static final Tool WEATHER = new Tool("get_weather", "The weather in a city now",
            "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}");

    /** The model calls the tool; its answer goes back as a tool message; the model answers with it, in words. */
    @Test
    void aToolCallRoundTrip() {
        List<Message> conversation = new ArrayList<>(List.of(
                Message.system("Use the tools for anything they can tell you."), Message.user("What is the weather in Oslo now?")));
        var request = ChatRequest.of(conversation).withTools(List.of(WEATHER)).withTemperature(0);
        Reply first = chat().chat(request, d -> {});
        assertEquals("tool_calls", first.finishReason(), first.toString());
        ToolCall call = first.toolCalls().getFirst();
        assertEquals("get_weather", call.name());
        assertTrue(call.arguments().contains("Oslo"), call.arguments());
        assertFalse(call.id().isBlank());

        conversation.add(first.message());
        conversation.add(Message.tool(call.id(), "{\"city\":\"Oslo\",\"sky\":\"sunny\",\"celsius\":21}"));
        Reply second = chat().chat(request.withMessages(conversation), d -> {});
        assertEquals("stop", second.finishReason(), second.toString());
        assertTrue(second.toolCalls().isEmpty(), second.toString());
        assertTrue(second.text().contains("21") || second.text().toLowerCase(java.util.Locale.ROOT).contains("sunny"), second.text());
    }

    static final Tool TIME = new Tool("get_time", "The local time in a city now",
            "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}");

    static final List<Message> THREE_CITIES = List.of(Message.system("Use the tools for anything they can tell you."),
            Message.user("What is the weather in Oslo, Paris and Tokyo now? Call the tool once for each city, all at once."));

    /** Several calls the model makes in one turn all come back, each with an id of its own (#391). */
    @Test
    void severalToolCallsInOneTurnComeBackWithTheirOwnIds() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = chat().chat(ChatRequest.of(THREE_CITIES).withTools(List.of(WEATHER)).withTemperature(0).withSeed(1), deltas::add);
        assertEquals("tool_calls", r.finishReason(), r.toString());
        assertTrue(r.toolCalls().size() >= 2, r.toString());
        assertEquals(r.toolCalls().size(), r.toolCalls().stream().map(ToolCall::id).distinct().count(), r.toString());
        String args = r.toolCalls().stream().map(ToolCall::arguments).reduce("", String::concat);
        assertTrue(args.contains("Oslo") && args.contains("Paris"), args);

        // streamed as they were written (#392): each call in pieces, its deltas before the next call's, the last its whole
        List<ToolCall> streamed = deltas.stream().filter(d -> d.kind() == ChatDelta.Kind.TOOL_CALL).map(ChatDelta::call).toList();
        assertTrue(streamed.size() > r.toolCalls().size(), "in pieces: " + streamed);
        List<String> runs = new ArrayList<>();
        for (ToolCall c : streamed) if (runs.isEmpty() || !runs.getLast().equals(c.id())) runs.add(c.id());
        assertEquals(r.toolCalls().stream().map(ToolCall::id).toList(), runs, "one call's pieces together, in the reply's order");
        for (ToolCall c : r.toolCalls())
            assertEquals(c, streamed.stream().filter(s -> s.id().equals(c.id())).reduce((x, y) -> y).orElseThrow());
    }

    /** parallel_tool_calls false: the same question gets one call a turn (#391). */
    @Test
    void noParallelToolCallsIsOneCallATurn() {
        Reply r = chat().chat(ChatRequest.of(THREE_CITIES).withTools(List.of(WEATHER)).withParallelToolCalls(false)
                .withTemperature(0).withSeed(1), d -> {});
        assertEquals("tool_calls", r.finishReason(), r.toString());
        assertEquals(1, r.toolCalls().size(), r.toString());
    }

    /**
     * tool_choice, kept to by the grammar (#390): none answers in words though the question wants a tool; required calls
     * one where words would do; a named tool is the one called, though the question wants the other.
     */
    @Test
    void theToolChoiceIsKeptTo() {
        var weather = ChatRequest.of(List.of(Message.user("What is the weather in Oslo now?"))).withTools(List.of(WEATHER, TIME))
                .withTemperature(0).withSeed(1).withMaxTokens(200);
        Reply none = chat().chat(weather.withToolChoice(ToolChoice.NONE), d -> {});
        assertTrue(none.toolCalls().isEmpty(), none.toString());
        assertFalse(none.text().isBlank(), none.toString());

        Reply named = chat().chat(weather.withToolChoice(ToolChoice.of("get_time")), d -> {});
        assertEquals(List.of("get_time"), named.toolCalls().stream().map(ToolCall::name).toList(), named.toString());

        Reply required = chat().chat(weather.withMessages(List.of(Message.user("Say hello.")))
                .withToolChoice(ToolChoice.REQUIRED), d -> {});
        assertFalse(required.toolCalls().isEmpty(), required.toString());

        var e = assertThrows(IllegalArgumentException.class, () -> chat().chat(weather.withToolChoice(ToolChoice.of("get_news")), d -> {}));
        assertTrue(e.getMessage().contains("get_news"), e.getMessage());
    }

    @Test
    void aReplyToASchemaParses() {
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"integer\"}},\"required\":[\"answer\"]}";
        Reply r = chat().chat(ChatRequest.of(SUM).withResponseSchema(schema).withTemperature(0), d -> {});
        Object parsed = org.liberationdata.fornax.Json.parse(r.text());
        assertEquals(4L, org.liberationdata.fornax.Json.get(parsed, "answer"), r.text());
    }

    /**
     * Tools with a response schema, as an agent asking for structured output uses them (#603): a required call comes
     * first, auto's reply is a call or the schema's answer, and the answer after the call's result follows the schema;
     * with tool_choice none, the schema alone (#618: not an unclosed thinking block in a model that never thinks).
     */
    @Test
    void toolsWithAResponseSchemaCallThenAnswerToTheSchema() {
        String schema = "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"},\"celsius\":{\"type\":\"integer\"}},"
                + "\"required\":[\"city\",\"celsius\"]}";
        List<Message> conversation = new ArrayList<>(List.of(
                Message.system("Use the tools for anything they can tell you."), Message.user("What is the weather in Oslo now?")));
        var request = ChatRequest.of(conversation).withTools(List.of(WEATHER)).withResponseSchema(schema)
                .withTemperature(0).withSeed(1).withMaxTokens(300);
        // required must call; auto may call or answer to the schema, as a small model chooses
        Reply first = chat().chat(request.withToolChoice(ToolChoice.REQUIRED), d -> {});
        assertEquals("tool_calls", first.finishReason(), first.toString());
        assertEquals("get_weather", first.toolCalls().getFirst().name(), first.toString());

        Reply auto = chat().chat(request, d -> {});
        if (auto.toolCalls().isEmpty()) {
            assertTrue(org.liberationdata.fornax.Json.get(json(auto), "city") instanceof String, auto.toString());
        } else {
            assertEquals("get_weather", auto.toolCalls().getFirst().name(), auto.toString());
        }

        conversation.add(first.message());
        conversation.add(Message.tool(first.toolCalls().getFirst().id(), "{\"city\":\"Oslo\",\"sky\":\"sunny\",\"celsius\":21}"));
        Reply answer = chat().chat(request.withMessages(conversation), d -> {});
        assertTrue(answer.toolCalls().isEmpty(), answer.toString());
        Object parsed = json(answer);
        assertEquals(21L, org.liberationdata.fornax.Json.get(parsed, "celsius"), answer.text());

        Reply none = chat().chat(request.withToolChoice(ToolChoice.NONE), d -> {});
        assertTrue(none.toolCalls().isEmpty(), none.toString());
        assertTrue(org.liberationdata.fornax.Json.get(json(none), "city") instanceof String, none.toString());
    }

    /** A reply's text as JSON, failing with the whole reply (its finish reason, reasoning, calls) when it isn't. */
    private static Object json(Reply r) {
        try { return org.liberationdata.fornax.Json.parse(r.text().strip()); }
        catch (IllegalArgumentException e) { throw new AssertionError("not JSON: " + r, e); }
    }

    /** Cancelling stops the reply, no piece comes after it, and the model is free for the next request soon. */
    @Test
    void cancellingAStreamedChatStopsIt() throws Exception {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var counting = chat().chatAsync(ChatRequest.of(List.of(Message.user("Count from 1 to 2000, one number per line."))), deltas::add);
        for (int i = 0; i < 6000 && deltas.isEmpty(); i++) Thread.sleep(10);
        assertFalse(deltas.isEmpty(), "under way");
        assertTrue(counting.cancel(true));
        int after = deltas.size();
        Reply next = chat().chatAsync(ChatRequest.of(SUM), d -> {}).get(60, TimeUnit.SECONDS);
        assertTrue(next.text().contains("4"), next.text());
        assertTrue(deltas.size() <= after + 1, "at most the piece under way: " + (deltas.size() - after));
    }

    /** An image shown to a vision model: the PNG goes in-process as to a server, and the model sees it. */
    @Test
    void aVisionModelSeesAnImage() throws Exception {
        Sides.assumeDownloaded(Sides.VISION);
        var red = new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = red.createGraphics();
        g.setColor(java.awt.Color.RED);
        g.fillRect(0, 0, 64, 64);
        g.dispose();
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(red, "png", png);
        var look = ChatRequest.of(List.of(Message.user("What colour is this image? One word.", List.of(Image.of(png.toByteArray())))))
                .withTemperature(0);
        Reply r = fornax().chat(Sides.VISION).chat(look, d -> {});
        assertTrue(r.text().toLowerCase(java.util.Locale.ROOT).contains("red"), r.text());
        assertThrows(UnsupportedCapabilityException.class, () -> chat().chat(look, d -> {}), "not to a model without vision");
    }

    @Test
    void refusesNoMessages() {
        assertEquals("messages can't be empty", assertThrows(IllegalArgumentException.class, () -> chat().chat(List.of())).getMessage());
    }

    /**
     * Listed by the name it was opened with, and with the traits it opens with, wherever it runs: a chat model, and
     * whatever its template adds ({@code tools}, read from the GGUF).
     */
    @Test
    void isListedAsItOpens() {
        Set<Capability> opened = fornax().open(Sides.CHAT).capabilities();
        assertTrue(opened.contains(Capability.CHAT), opened::toString);
        // by id and traits alone: a ModelInfo says its state too, which a call before may have changed
        assertTrue(fornax().models(Capability.CHAT).stream().anyMatch(m -> m.id().equals(Sides.CHAT)
                && m.capabilities().equals(opened)), fornax().models().toString());
    }

    @Test
    void isAChatModelAndNoMore() {
        Model m = fornax().open(Sides.CHAT);
        assertTrue(m.is(Chat.class));
        assertFalse(m.is(Embedder.class));
        assertThrows(UnsupportedCapabilityException.class, () -> m.as(Embedder.class));
    }
}
