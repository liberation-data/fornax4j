package org.fornax4j.api.internal;

import org.fornax4j.api.Progress;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** A progress comment reads back as the progress written; a comment that isn't one, or doesn't read, is none. */
class ProgressCommentsTest {

    @Test
    void aCommentReadsBackAsItsProgress() {
        var p = new Progress(5, 16, "Image 2 of 4, step 1 of 4 \"é\"");
        String c = ProgressComments.comment(p);
        assertTrue(c.startsWith("fornax progress {"), c);
        assertEquals(p, ProgressComments.parse(c));
    }

    /** The time left goes as seconds, to the millisecond, and reads back; one that can't be is no estimate. */
    @Test
    void theTimeLeftGoesAsSeconds() {
        var p = new Progress(1, 4, "Step 1 of 4", java.time.Duration.ofMillis(12_345));
        String c = ProgressComments.comment(p);
        assertTrue(c.endsWith(",\"remaining\":12.345}"), c);
        assertEquals(p, ProgressComments.parse(c));
        for (String bad : new String[] {"-1", "\"12\"", "1e12", "null"})
            assertNull(ProgressComments.parse("fornax progress {\"progress\":1,\"total\":4,\"message\":\"m\",\"remaining\":" + bad + "}")
                    .remaining(), bad);
        var forever = new Progress(1, 4, "m", java.time.temporal.ChronoUnit.FOREVER.getDuration());
        assertNull(ProgressComments.parse(ProgressComments.comment(forever)).remaining(), "past a year: no estimate");
    }

    /** None left, a long wait written in exponent form, and the year itself read back; a moment past the year doesn't. */
    @Test
    void theEdgesOfTheTimeLeft() {
        for (var left : new java.time.Duration[] {java.time.Duration.ZERO, java.time.Duration.ofDays(200),
                java.time.Duration.ofDays(365)}) {
            var p = new Progress(1, 4, "m", left);
            assertEquals(p, ProgressComments.parse(ProgressComments.comment(p)), left.toString());
        }
        var past = new Progress(1, 4, "m", java.time.Duration.ofDays(365).plusSeconds(1));
        assertFalse(ProgressComments.comment(past).contains("remaining"), "past a year: left out");
    }

    @Test
    void anythingElseIsNoProgress() {
        for (String c : new String[] {"keep-alive", "fornax loading", "fornax progress", "fornax progress {not json}",
                "fornax progress []", "fornax progress {\"progress\":1,\"total\":2}",
                "fornax progress {\"progress\":-1,\"total\":2,\"message\":\"m\"}",
                "fornax progress {\"progress\":\"1\",\"total\":2,\"message\":\"m\"}"})
            assertNull(ProgressComments.parse(c), c);
    }
}
