package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.EngineFailure;
import org.fornax4j.api.internal.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

/** The generic tool format's request and reply, without a model. */
class GenericToolsTest {
    static final String TOOLS = """
        [{"type":"function","function":{"name":"get_weather","description":"Weather now",
          "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}},
         {"type":"function","function":{"name":"get_time"}}]""";

    static Object request(String json) { return Json.parse(GenericTools.request("gemma-2-2b", json)); }

    @Test void aRequestCallsToolsWhenItHasSomeAndTheChoiceIsntNone() {
        assertTrue(GenericTools.callsTools("{\"messages\":[],\"tools\":" + TOOLS + "}"));
        assertTrue(GenericTools.callsTools("{\"messages\":[],\"tools\":" + TOOLS + ",\"tool_choice\":\"required\"}"));
        assertFalse(GenericTools.callsTools("{\"messages\":[],\"tools\":" + TOOLS + ",\"tool_choice\":\"none\"}"));
        assertFalse(GenericTools.callsTools("{\"messages\":[],\"tools\":[]}"));
        assertFalse(GenericTools.callsTools("{\"messages\":[]}"));
    }

    @Test void toolsBecomeASchemaOfACallOrAnAnswerWithANote() {
        Object req = request("""
            {"messages":[{"role":"user","content":"Weather in Paris?"}],"tools":%s,"tool_choice":"auto",
             "parallel_tool_calls":true,"temperature":0}""".formatted(TOOLS));
        assertNull(Json.get(req, "tools"));
        assertNull(Json.get(req, "tool_choice"));
        assertNull(Json.get(req, "parallel_tool_calls"), "one call a turn");
        assertEquals(0L, ((Number) Json.get(req, "temperature")).longValue(), "the rest kept");
        Object call = Json.get(req, "json_schema", "oneOf", 0, "properties", "tool_call");
        assertEquals("get_weather", Json.get(call, "properties", "name", "const"));
        assertEquals(List.of("city"), Json.get(call, "properties", "arguments", "required"), "its own parameters");
        assertEquals("object", Json.get(req, "json_schema", "oneOf", 1, "properties", "tool_call", "properties", "arguments", "type"),
                "a tool without parameters takes any object");
        assertEquals("string", Json.get(req, "json_schema", "oneOf", 2, "properties", "answer", "type"));
        assertEquals("system", Json.get(req, "messages", 0, "role"));
        String note = (String) Json.get(req, "messages", 0, "content");
        assertTrue(note.contains("- get_weather: Weather now\n  arguments: {"), note);
        assertTrue(note.contains("- get_time\n"), note);
        assertTrue(note.contains("{\"answer\": "), note);
        assertEquals("Weather in Paris?", Json.get(req, "messages", 1, "content"));
    }

    /** What a {@code $ref} in the request's schema points at, from the schema's root, as llama.cpp resolves it. */
    static Object resolve(Object schema, String ref) {
        Object[] path = Arrays.stream(ref.substring(1).split("/")).filter(s -> !s.isEmpty())
                .map(s -> s.chars().allMatch(Character::isDigit) ? (Object) Integer.valueOf(s) : s).toArray();
        return Json.get(schema, path);
    }

    @Test void aToolsReferencesStillReachItsDefinitionsInsideTheSchema() {
        String tool = """
            {"type":"function","function":{"name":"convert",
              "parameters":{"type":"object","properties":{"unit":{"$ref":"#/$defs/Unit"},"self":{"$ref":"#"},
                "tag":{"const":{"$ref":"#/data"}},"other":{"$ref":"other.json#/a"}},
                "$defs":{"Unit":{"enum":["c","f"]}}}}}""";
        Object req = request("""
            {"messages":[{"role":"user","content":"x"}],"tools":[%s,%s]}"""
                .formatted(Json.write(Json.get(Json.parse(TOOLS), 0)), tool));
        Object schema = Json.get(req, "json_schema");
        Object args = Json.get(schema, "oneOf", 1, "properties", "tool_call", "properties", "arguments");
        String ref = (String) Json.get(args, "properties", "unit", "$ref");
        assertEquals(List.of("c", "f"), Json.get(resolve(schema, ref), "enum"), ref);
        assertSame(args, resolve(schema, (String) Json.get(args, "properties", "self", "$ref")), "a reference to its root");
        assertEquals("#/data", Json.get(args, "properties", "tag", "const", "$ref"), "a value, not a reference");
        assertEquals("other.json#/a", Json.get(args, "properties", "other", "$ref"), "not into this schema: left as it is");
        Object one = Json.get(request("""
            {"messages":[{"role":"user","content":"x"}],"tools":[%s],"tool_choice":"required"}""".formatted(tool)),
                "json_schema");
        String single = (String) Json.get(one, "properties", "tool_call", "properties", "arguments", "properties", "unit", "$ref");
        assertEquals(List.of("c", "f"), Json.get(resolve(one, single), "enum"), single);
    }

    /** A parameter or definition named as a value keyword ({@code default}, {@code enum}) is still a schema. */
    @Test void aParameterNamedAsAValueKeywordStillHasItsReferencesRebased() {
        String tool = """
            {"type":"function","function":{"name":"set",
              "parameters":{"type":"object","properties":{"default":{"$ref":"#/$defs/enum"}},
                "$defs":{"enum":{"type":"object","properties":{"unit":{"$ref":"#/$defs/Unit"}}},"Unit":{"enum":["c","f"]}}}}}""";
        Object schema = Json.get(request("""
            {"messages":[{"role":"user","content":"x"}],"tools":[%s]}""".formatted(tool)), "json_schema");
        Object args = Json.get(schema, "oneOf", 0, "properties", "tool_call", "properties", "arguments");
        String ref = (String) Json.get(args, "properties", "default", "$ref");
        assertSame(Json.get(args, "$defs", "enum"), resolve(schema, ref), ref);
        String unit = (String) Json.get(args, "$defs", "enum", "properties", "unit", "$ref");
        assertEquals(List.of("c", "f"), Json.get(resolve(schema, unit), "enum"), unit);
    }

    @Test void requiredLeavesOnlyTheCalls() {
        Object req = request("""
            {"messages":[{"role":"user","content":"x"}],"tools":%s,"tool_choice":"required"}""".formatted(TOOLS));
        assertEquals(2, ((List<?>) Json.get(req, "json_schema", "oneOf")).size(), "no answer");
        assertFalse(((String) Json.get(req, "messages", 0, "content")).contains("answer"));
        Object one = request("""
            {"messages":[{"role":"user","content":"x"}],"tools":[%s],"tool_choice":"required"}"""
                .formatted(Json.write(Json.get(Json.parse(TOOLS), 0))));
        assertNull(Json.get(one, "json_schema", "oneOf"), "one tool, required: its branch alone");
        assertEquals("get_weather", Json.get(one, "json_schema", "properties", "tool_call", "properties", "name", "const"));
    }

    @Test void theNoteGoesInTheFirstSystemMessage() {
        Object req = request("""
            {"messages":[{"role":"developer","content":"Be brief."},{"role":"user","content":"x"}],"tools":%s}""".formatted(TOOLS));
        assertEquals("system", Json.get(req, "messages", 0, "role"));
        assertTrue(((String) Json.get(req, "messages", 0, "content")).startsWith("Be brief.\n\nYou have these tools:"));
        assertEquals("user", Json.get(req, "messages", 1, "role"));
        Object parts = request("""
            {"messages":[{"role":"system","content":[{"type":"text","text":"Be brief."}]},{"role":"user","content":"x"}],
             "tools":%s}""".formatted(TOOLS));
        assertEquals("Be brief.", Json.get(parts, "messages", 0, "content", 0, "text"), "parts kept");
        assertTrue(((String) Json.get(parts, "messages", 0, "content", 1, "text")).startsWith("You have these tools:"));
        Object none = request("""
            {"messages":[{"role":"system"},{"role":"user","content":"x"}],"tools":%s}""".formatted(TOOLS));
        assertTrue(((String) Json.get(none, "messages", 0, "content")).startsWith("You have these tools:"),
                "no content: the note alone");
        assertEquals(2, ((List<?>) Json.get(none, "messages")).size());
    }

    @Test void earlierCallsAndResultsBecomeTextTheTemplateCanHold() {
        Object req = request("""
            {"messages":[{"role":"user","content":"Weather in Paris and the time?"},
              {"role":"assistant","content":null,"tool_calls":[
                {"id":"a","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"Paris\\"}"}},
                {"id":"b","type":"function","function":{"name":"get_time","arguments":""}}]},
              {"role":"tool","tool_call_id":"a","content":"18C, cloudy"},
              {"role":"tool","tool_call_id":"b","content":[{"type":"text","text":"09:00"}]}],"tools":%s}""".formatted(TOOLS));
        assertEquals("""
            {"tool_call":{"name":"get_weather","arguments":{"city":"Paris"}}}
            {"tool_call":{"name":"get_time","arguments":{}}}""", Json.get(req, "messages", 2, "content"));
        assertNull(Json.get(req, "messages", 2, "tool_calls"));
        assertEquals("user", Json.get(req, "messages", 3, "role"), "results as the user's turn");
        assertEquals("Tool result: 18C, cloudy\n\nTool result: 09:00", Json.get(req, "messages", 3, "content"),
                "a run of them as one message: user and assistant still take turns");
        assertEquals(4, ((List<?>) Json.get(req, "messages")).size());
    }

    /**
     * Arguments that aren't JSON stay the string they were, and ones already an object are kept; a result with no text
     * parts, or no content, is still written; a run of results ends at the next message, the user's here, which they
     * start; and an empty system message becomes the note alone.
     */
    @Test void oddCallsAndResultsStillBecomeText() {
        Object req = request("""
            {"messages":[{"role":"system","content":""},{"role":"user","content":"x"},
              {"role":"assistant","tool_calls":[
                {"id":"a","type":"function","function":{"name":"get_weather","arguments":"Paris"}}]},
              {"role":"tool","tool_call_id":"a","content":[{"type":"image_url","image_url":{"url":"u"}}]},
              {"role":"user","content":"And the time?"},
              {"role":"assistant","tool_calls":[
                {"id":"b","type":"function","function":{"name":"get_time","arguments":{"zone":"UTC"}}}]},
              {"role":"tool","tool_call_id":"b"},{"role":"tool","tool_call_id":"b","content":{"zone":"UTC"}}],
             "tools":%s}""".formatted(TOOLS));
        assertTrue(((String) Json.get(req, "messages", 0, "content")).startsWith("You have these tools:"));
        assertEquals("{\"tool_call\":{\"name\":\"get_weather\",\"arguments\":\"Paris\"}}", Json.get(req, "messages", 2, "content"));
        assertEquals("Tool result: {\"type\":\"image_url\",\"image_url\":{\"url\":\"u\"}}\n\nAnd the time?",
                Json.get(req, "messages", 3, "content"), "the run ends at the next message");
        assertEquals("{\"tool_call\":{\"name\":\"get_time\",\"arguments\":{\"zone\":\"UTC\"}}}", Json.get(req, "messages", 4, "content"));
        assertEquals("Tool result: \n\nTool result: {\"zone\":\"UTC\"}", Json.get(req, "messages", 5, "content"),
                "content that is neither text nor parts: as JSON");
        assertEquals(6, ((List<?>) Json.get(req, "messages")).size());
    }

    /**
     * Results followed by the user's own message start it rather than make a user message of their own: a template that
     * insists on turns (Gemma's) refuses two user messages in a row. Content given as parts gets a text part first.
     */
    @Test void resultsBeforeAUserMessageStartIt() {
        String called = """
            {"role":"user","content":"Weather in Paris?"},
            {"role":"assistant","tool_calls":[{"id":"a","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"a","content":"18C"}""";
        Object req = request("""
            {"messages":[%s,{"role":"user","content":"And tomorrow?"}],"tools":%s}""".formatted(called, TOOLS));
        List<?> messages = (List<?>) Json.get(req, "messages");
        assertEquals(List.of("system", "user", "assistant", "user"), messages.stream().map(m -> Json.get(m, "role")).toList(),
                "user and assistant take turns");
        assertEquals("Tool result: 18C\n\nAnd tomorrow?", Json.get(req, "messages", 3, "content"));
        Object parts = request("""
            {"messages":[%s,{"role":"user","content":[{"type":"text","text":"And tomorrow?"}]}],"tools":%s}"""
                .formatted(called, TOOLS));
        assertEquals("Tool result: 18C", Json.get(parts, "messages", 3, "content", 0, "text"));
        assertEquals("And tomorrow?", Json.get(parts, "messages", 3, "content", 1, "text"));
        assertEquals("Tool result: 18C", Json.get(request("""
            {"messages":[%s,{"role":"user","content":""}],"tools":%s}""".formatted(called, TOOLS)), "messages", 3, "content"),
                "an empty message: the results alone");
        assertEquals("Tool result: 18C", Json.get(request("""
            {"messages":[%s,{"role":"user"}],"tools":%s}""".formatted(called, TOOLS)), "messages", 3, "content"),
                "no content: the results alone");
    }

    /**
     * A request that calls no tools ({@code tool_choice} none, or none given) after earlier rounds of them still has
     * those calls and results written as text, with no note or schema: the template has no roles for them.
     */
    @Test void earlierCallsAndResultsBecomeTextInARequestThatCallsNoTools() {
        String history = """
            [{"role":"user","content":"Weather in Paris?"},
             {"role":"assistant","tool_calls":[
               {"id":"a","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"Paris\\"}"}}]},
             {"role":"tool","tool_call_id":"a","content":"18C"}]""";
        String none = "{\"messages\":" + history + ",\"tools\":" + TOOLS + ",\"tool_choice\":\"none\"}";
        assertTrue(GenericTools.hasToolTurns(none));
        assertFalse(GenericTools.hasToolTurns("{\"messages\":[{\"role\":\"user\",\"content\":\"x\"},"
                + "{\"role\":\"assistant\",\"content\":\"y\",\"tool_calls\":[]}]}"));
        for (String json : List.of(none, "{\"messages\":" + history + ",\"temperature\":0}")) {
            Object req = Json.parse(GenericTools.history(json));
            assertNull(Json.get(req, "tools"));
            assertNull(Json.get(req, "tool_choice"));
            assertNull(Json.get(req, "json_schema"), "no schema: it calls no tools");
            assertEquals("user", Json.get(req, "messages", 0, "role"), "no note");
            assertEquals("{\"tool_call\":{\"name\":\"get_weather\",\"arguments\":{\"city\":\"Paris\"}}}",
                    Json.get(req, "messages", 1, "content"));
            assertEquals("user", Json.get(req, "messages", 2, "role"));
            assertEquals("Tool result: 18C", Json.get(req, "messages", 2, "content"));
            assertEquals(3, ((List<?>) Json.get(req, "messages")).size());
        }
        assertEquals(0L, ((Number) Json.get(Json.parse(GenericTools.history("""
            {"messages":[{"role":"user","content":"x"}],"temperature":0,"json_schema":{"type":"object"}}""")),
                "temperature")).longValue(), "the rest kept, a response schema too");
    }

    @Test void toolsAndAResponseSchemaTogetherAreRefused() {
        var x = assertThrows(IllegalArgumentException.class, () -> GenericTools.request("gemma-2-2b", """
            {"messages":[{"role":"user","content":"x"}],"tools":%s,"json_schema":{"type":"object"}}""".formatted(TOOLS)));
        assertEquals("gemma-2-2b can't take tools and a response schema together: its chat template has no tool-call "
                + "format, so its tools are called through a response schema of their own", x.getMessage());
    }

    /** The format's tokens are its JSON, not the answer alone: logprobs for them would be for text never shown (#667). */
    @Test void toolsAndLogprobsTogetherAreRefused() {
        var x = assertThrows(IllegalArgumentException.class, () -> GenericTools.request("gemma-2-2b", """
            {"messages":[{"role":"user","content":"x"}],"tools":%s,"logprobs":true,"top_logprobs":2}""".formatted(TOOLS)));
        assertEquals("gemma-2-2b can't return logprobs with tools: its chat template has no tool-call format, so its "
                + "answer is written inside JSON of Fornax4j's own", x.getMessage());
        assertDoesNotThrow(() -> GenericTools.request("gemma-2-2b", """
            {"messages":[{"role":"user","content":"x"}],"tools":%s,"logprobs":false}""".formatted(TOOLS)));
    }

    @Test void aToolCallReplyBecomesToolCalls() {
        List<String> streamed = new ArrayList<>();
        Object call = Json.parse(GenericTools.reply("""
            {"message":{"role":"assistant","content":"{\\"tool_call\\": {\\"name\\": \\"get_weather\\", \\"arguments\\": {\\"city\\": \\"Paris\\"}}}"},
             "finish_reason":"stop","usage":{"prompt_tokens":40,"completion_tokens":12}}""", streamed::add, false));
        assertEquals("tool_calls", Json.get(call, "finish_reason"));
        assertEquals("", Json.get(call, "message", "content"));
        assertEquals("get_weather", Json.get(call, "message", "tool_calls", 0, "function", "name"));
        assertEquals("{\"city\":\"Paris\"}", Json.get(call, "message", "tool_calls", 0, "function", "arguments"));
        assertEquals(12L, ((Number) Json.get(call, "usage", "completion_tokens")).longValue());
        assertEquals(List.of(), streamed, "nothing to stream for a call");
    }

    @Test void anAnswerReplyBecomesTheContentStreamedWhole() {
        List<String> streamed = new ArrayList<>();
        Object answer = Json.parse(GenericTools.reply("""
            {"message":{"role":"assistant","content":"{\\"answer\\": \\"Paris.\\"}"},"finish_reason":"stop"}""", streamed::add, false));
        assertEquals("Paris.", Json.get(answer, "message", "content"));
        assertEquals("stop", Json.get(answer, "finish_reason"));
        assertNull(Json.get(answer, "message", "tool_calls"));
        assertEquals(List.of("Paris."), streamed);
        assertEquals("Paris.", Json.get(Json.parse(GenericTools.reply("""
            {"message":{"role":"assistant","content":"{\\"answer\\": \\"Paris.\\"}"},"finish_reason":"stop"}""", null, false)),
                "message", "content"), "with no stream");
    }

    /**
     * A reply cut off before its call or answer is complete is a failure the request caused, saying so, rather than the
     * JSON written so far passed off as an answer: nothing is streamed.
     */
    @Test void aReplyCutOffIsAFailureThatSaysSo() {
        List<String> streamed = new ArrayList<>();
        String cut = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"answer\\\": \\\"Par\"},\"finish_reason\":\"length\"}";
        var x = assertThrows(IllegalStateException.class, () -> GenericTools.reply(cut, streamed::add, false));
        assertTrue(EngineFailure.byRequest(x), "the request's fault: a server's 400, in-process an IllegalArgumentException");
        assertEquals("the reply was cut off at max_tokens (finish_reason \"length\") before its tool call or answer was "
                + "complete: raise max_tokens", EngineFailure.withoutCode(x));
        assertEquals(List.of(), streamed);
        String call = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"tool_call\\\": {\\\"name\"},\"finish_reason\":\"length\"}";
        assertThrows(IllegalStateException.class, () -> GenericTools.reply(call, null, false), "a call cut off too");
    }

    /**
     * A reply that ended for any reason but max_tokens before its call or answer was complete is the model's failure, not
     * the request's (#1059): a server's 500 with model_reply_unreadable, in-process the engine's IllegalStateException.
     */
    @Test void aReplyThatEndsIncompleteOtherwiseIsTheModelsFailure() {
        String stopped = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"answ\"},\"finish_reason\":\"stop\"}";
        var x = assertThrows(IllegalStateException.class, () -> GenericTools.reply(stopped, null, false));
        assertFalse(EngineFailure.byRequest(x), x.getMessage());
        assertTrue(EngineFailure.replyUnreadable(x), x.getMessage());
        assertEquals("the model's reply ended (finish_reason \"stop\") before its tool call or answer was complete; "
                + "the request may succeed if sent again", EngineFailure.withoutCode(x));
        String prose = "{\"message\":{\"role\":\"assistant\",\"content\":\"Paris.\"},\"finish_reason\":\"stop\"}";
        assertTrue(EngineFailure.replyUnreadable(assertThrows(IllegalStateException.class, () -> GenericTools.reply(prose, null, false))),
                "not the JSON asked for");
    }

    /**
     * A reply that isn't complete because the call was stopped (cancelled, a client that has gone) is a cancellation,
     * not the request's fault; one that was complete before the stop is given as it is.
     */
    @Test void aReplyStoppedBeforeItIsCompleteIsACancellation() {
        List<String> streamed = new ArrayList<>();
        String cut = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"answ\"},\"finish_reason\":\"stop\"}";
        assertThrows(CancellationException.class, () -> GenericTools.reply(cut, streamed::add, true));
        assertEquals(List.of(), streamed);
        String whole = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"answer\\\": \\\"Paris.\\\"}\"},\"finish_reason\":\"stop\"}";
        assertEquals("Paris.", Json.get(Json.parse(GenericTools.reply(whole, streamed::add, true)), "message", "content"));
    }

    /**
     * Which requests a model sends through the generic format, by what its template is: tools, or only earlier calls,
     * to one with no tool-call format; none to one with a format of its own; tools to one that can't be read refused.
     */
    @Test void aModelsTemplateSaysWhetherItsRequestGoesThroughTheGenericFormat() throws Exception {
        Path gguf = Files.write(dir.resolve("gemma-2.gguf"), new byte[] {1});
        List<Path> read = new ArrayList<>();
        var none = templates(ChatTemplates.NO_TOOL_FORMAT, read);
        String tools = "{\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"tools\":" + TOOLS + "}";
        String plain = "{\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}";
        String history = """
            {"messages":[{"role":"user","content":"x"},
              {"role":"assistant","tool_calls":[{"id":"a","type":"function","function":{"name":"get_time","arguments":"{}"}}]},
              {"role":"tool","tool_call_id":"a","content":"09:00"}]}""";
        assertNull(GenericTools.forModel("gemma", gguf, none, plain));
        assertEquals(List.of(), read, "nothing to read for a request with neither");
        assertNotNull(Json.get(Json.parse(GenericTools.forModel("gemma", gguf, none, tools)), "json_schema"));
        Object h = Json.parse(GenericTools.forModel("gemma", gguf, none, history));
        assertNull(Json.get(h, "json_schema"), "earlier calls alone: no schema");
        assertEquals("Tool result: 09:00", Json.get(h, "messages", 2, "content"));
        var native_ = templates(ChatTemplates.TOOLS_NATIVE, read);
        assertNull(GenericTools.forModel("qwen3", gguf, native_, tools));
        assertNull(GenericTools.forModel("qwen3", gguf, native_, history));
        var broken = templates(ChatTemplates.UNREADABLE, read);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> GenericTools.forModel("broken", gguf, broken, tools))
                .getMessage().startsWith("broken can't call tools: its chat template can't be read"), "never dropped");
        assertNull(GenericTools.forModel("broken", gguf, broken, history), "no tools asked for: nothing refused");
    }

    @Test void aRequestThatIsntJsonGoesOnToTheEngineUntouched() throws Exception {
        // the engine refuses it, as it did before this format: the format doesn't refuse it first, with another failure
        Path gguf = Files.write(dir.resolve("gemma-2.gguf"), new byte[] {1});
        List<Path> read = new ArrayList<>();
        for (String bad : List.of("{\"messages\": [", "", "not json", "{\"tools\":" + TOOLS)) {
            assertFalse(GenericTools.callsTools(bad), bad);
            assertFalse(GenericTools.hasToolTurns(bad), bad);
            for (int bits : new int[] {ChatTemplates.NO_TOOL_FORMAT, ChatTemplates.UNREADABLE})
                assertNull(GenericTools.forModel("gemma", gguf, templates(bits, read), bad), bad);
        }
        assertEquals(List.of(), read, "no template read for it");
    }

    @TempDir Path dir;

    static ChatTemplates templates(int bits, List<Path> read) {
        return new ChatTemplates(g -> {
            read.add(g);
            return new ChatTemplates.Read(bits, bits == ChatTemplates.UNREADABLE ? "it doesn't parse" : null, true);
        });
    }
}
