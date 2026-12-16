package org.fornax4j.api.internal;

import org.fornax4j.api.Progress;

import java.util.Map;

/**
 * A call's {@link Progress} as a Fornax4j Server streams it, a comment of server-sent events
 * ({@code : fornax progress {"progress":3,"total":8,"message":"Step 3 of 8"}}), which OpenAI's clients skip: written
 * by the server ({@link #comment}) and read by fornax-api's client ({@link #parse}), in this one place.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class ProgressComments {
    private ProgressComments() {}

    /** What a progress comment starts with, before its JSON. */
    public static final String PREFIX = "fornax progress ";

    /** The comment's text (after the colon) for {@code p}. */
    public static String comment(Progress p) {
        return PREFIX + Json.write(Json.obj("progress", p.progress(), "total", p.total(), "message", p.message()));
    }

    /**
     * The progress a comment's text says, or null if it isn't a progress comment, or says one that can't be (no
     * message, a number that isn't one or is negative): a comment is never the call's failure, so one that doesn't read
     * is passed over, as other comments (keep-alives) are.
     */
    public static Progress parse(String comment) {
        if (!comment.startsWith(PREFIX)) return null;
        try {
            Map<String, Object> o = Json.map(Json.parse(comment.substring(PREFIX.length())));
            if (o == null || !(o.get("progress") instanceof Number done) || !(o.get("total") instanceof Number total)
                    || !(o.get("message") instanceof String message)) return null;
            return new Progress(done.doubleValue(), total.doubleValue(), message);
        } catch (RuntimeException e) { return null; }
    }
}
