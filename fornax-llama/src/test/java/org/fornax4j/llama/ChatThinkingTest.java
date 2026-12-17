package org.fornax4j.llama;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatThinkingTest {
    private static Boolean of(String json) { return ChatThinking.of(Json.parse(json)); }

    @Test void theRequestsOwnEnableThinkingWinsThenChatTemplateKwargs() {
        assertEquals(false, of("{\"enable_thinking\": false}"));
        assertEquals(true, of("{\"enable_thinking\": true, \"chat_template_kwargs\": {\"enable_thinking\": false}}"));
        assertEquals(false, of("{\"chat_template_kwargs\": {\"enable_thinking\": false}}"));
        assertNull(of("{\"messages\": []}"));
        assertNull(of("[]"), "not an object");
    }

    @Test void anEffortOfNoneOrMinimalTurnsThinkingOffWhenNothingElseSays() {
        assertEquals(false, of("{\"reasoning_effort\": \"none\"}"));
        assertEquals(false, of("{\"reasoning_effort\": \"minimal\"}"));
        assertEquals(true, of("{\"reasoning_effort\": \"none\", \"enable_thinking\": true}"));
        assertEquals(true, of("{\"reasoning_effort\": \"minimal\", \"chat_template_kwargs\": {\"enable_thinking\": true}}"));
        for (String effort : List.of("low", "medium", "high", "NONE"))
            assertNull(of("{\"reasoning_effort\": \"" + effort + "\"}"), effort);
        assertNull(of("{\"reasoning_effort\": 0}"), "not an effort");
    }

    /** An enable_thinking that isn't a boolean says nothing: the next in line decides. */
    @Test void aNonBooleanEnableThinkingSaysNothing() {
        assertEquals(true, of("{\"enable_thinking\": \"no\", \"chat_template_kwargs\": {\"enable_thinking\": true}}"));
        assertEquals(false, of("{\"enable_thinking\": \"yes\", \"chat_template_kwargs\": {\"enable_thinking\": \"yes\"}, "
                + "\"reasoning_effort\": \"none\"}"));
        assertEquals(false, of("{\"chat_template_kwargs\": \"off\", \"reasoning_effort\": \"none\"}"));
        assertNull(of("{\"enable_thinking\": null}"));
    }
}
