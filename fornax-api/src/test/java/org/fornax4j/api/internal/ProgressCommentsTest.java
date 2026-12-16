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

    @Test
    void anythingElseIsNoProgress() {
        for (String c : new String[] {"keep-alive", "fornax loading", "fornax progress", "fornax progress {not json}",
                "fornax progress []", "fornax progress {\"progress\":1,\"total\":2}",
                "fornax progress {\"progress\":-1,\"total\":2,\"message\":\"m\"}",
                "fornax progress {\"progress\":\"1\",\"total\":2,\"message\":\"m\"}"})
            assertNull(ProgressComments.parse(c), c);
    }
}
