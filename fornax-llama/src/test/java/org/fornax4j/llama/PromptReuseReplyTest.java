package org.fornax4j.llama;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/** What PromptReuseIT compares of a reply: everything but its timings and what it kept (#1152). */
class PromptReuseReplyTest {
    private static String reply(String content, String reasoning, String finish, int completion, int cached, String timings) {
        return "{\"message\":{\"role\":\"assistant\",\"content\":\"" + content + "\",\"reasoning_content\":\"" + reasoning
                + "\"},\"finish_reason\":\"" + finish + "\",\"usage\":{\"prompt_tokens\":2350,\"completion_tokens\":"
                + completion + ",\"prompt_tokens_details\":{\"cached_tokens\":" + cached + "}}"
                + (timings == null ? "" : ",\"timings\":" + timings) + "}";
    }

    private static final String T1 = "{\"cache_n\":2048,\"prompt_n\":302,\"prompt_ms\":120.5,\"predicted_n\":14,\"predicted_ms\":300.1}";
    private static final String T2 = "{\"cache_n\":0,\"prompt_n\":2350,\"prompt_ms\":1049.9,\"predicted_n\":14,\"predicted_ms\":310.7}";

    @Test void aReplyWithTimingsAndOneWithoutCompareEqualOtherwise() {
        var kept = PromptReuseIT.Reply.of(reply("Osaka.", "think", "stop", 14, 2048, T1));
        var cold = PromptReuseIT.Reply.of(reply("Osaka.", "think", "stop", 14, 0, T2));
        var none = PromptReuseIT.Reply.of(reply("Osaka.", "think", "stop", 14, 0, null));
        assertEquals(cold.answer(), kept.answer());
        assertEquals(none.answer(), kept.answer());
        assertEquals(2048, kept.cached());
        assertEquals(2350, kept.prompt());
    }

    @Test void everythingButTheTimingsIsStillCompared() {
        var base = PromptReuseIT.Reply.of(reply("Osaka.", "think", "stop", 14, 0, T1));
        assertNotEquals(base.answer(), PromptReuseIT.Reply.of(reply("Lisbon.", "think", "stop", 14, 0, T1)).answer());
        assertNotEquals(base.answer(), PromptReuseIT.Reply.of(reply("Osaka.", "other", "stop", 14, 0, T1)).answer());
        assertNotEquals(base.answer(), PromptReuseIT.Reply.of(reply("Osaka.", "think", "length", 14, 0, T1)).answer());
        assertNotEquals(base.answer(), PromptReuseIT.Reply.of(reply("Osaka.", "think", "stop", 15, 0, T1)).answer());
    }
}
