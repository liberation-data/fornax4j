package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;

import static org.junit.jupiter.api.Assertions.*;

/** The marks that tell a streamed piece's kind apart, and content that begins with a mark's character (#687). */
class JsonChatMarksTest {
    @Test void contentIsMarkedOnlyWhereItWouldReadAsAMark() {
        assertEquals("Hello", JsonChat.content("Hello"));
        assertEquals("", JsonChat.content(""));
        for (char c = 0; c <= JsonChat.CONTENT_MARK; c++)
            assertEquals(JsonChat.CONTENT_MARK + (c + "x"), JsonChat.content(c + "x"), "0x0" + (int) c);
        assertEquals("\u0005x", JsonChat.content("\u0005x"), "a control character no mark has");
    }

    @Test void aPieceIsReadByItsMark() {
        assertEquals(JsonChat.REASONING_MARK, JsonChat.mark(JsonChat.REASONING_MARK + "Hm"));
        assertEquals(JsonChat.TOOL_CALL_MARK, JsonChat.mark(JsonChat.TOOL_CALL_MARK + "{}"));
        assertEquals(JsonChat.LOGPROBS_MARK, JsonChat.mark(JsonChat.LOGPROBS_MARK + "[]"));
        assertEquals(0, JsonChat.mark("Hello"));
        assertEquals(0, JsonChat.mark(""));
        for (char c = 0; c <= JsonChat.CONTENT_MARK; c++) {
            String marked = JsonChat.content(c + "x");
            assertEquals(0, JsonChat.mark(marked), "content, 0x0" + (int) c);
            assertEquals(c + "x", JsonChat.unmarked(marked), "its own text, 0x0" + (int) c);
        }
        assertEquals("Hm", JsonChat.unmarked(JsonChat.REASONING_MARK + "Hm"));
        assertEquals("Hello", JsonChat.unmarked("Hello"));
    }

    @Test void aRequestAsksForMarks() {
        assertFalse(JsonChat.marked(Json.parse("{\"messages\": []}")));
        assertFalse(JsonChat.marked(Json.parse("{\"logprobs\": false}")));
        for (String flag : new String[] {"stream_reasoning", "stream_tool_calls", "logprobs"})
            assertTrue(JsonChat.marked(Json.parse("{\"" + flag + "\": true}")), flag);
    }

    /** An engine that streams only content (jitllm's) marks it as llama.cpp's does, only where marks were asked for. */
    @Test void anEngineOfContentAloneMarksItWhereAsked() {
        StringBuilder got = new StringBuilder();
        java.util.function.Consumer<String> onContent = got::append;
        assertSame(onContent, JsonChat.contentOnly(Json.parse("{\"messages\": []}"), onContent), "plain: as it was");
        assertNull(JsonChat.contentOnly(Json.parse("{\"stream_reasoning\": true}"), null));
        var marked = JsonChat.contentOnly(Json.parse("{\"stream_reasoning\": true}"), onContent);
        for (String p : new String[] {"\u0001a", "b", "\u0000c", ""}) marked.accept(p);
        assertEquals(JsonChat.CONTENT_MARK + "\u0001ab" + JsonChat.CONTENT_MARK + "\u0000c", got.toString());
    }
}
