package org.fornax4j.api.internal;

import org.fornax4j.api.Progress;

import java.time.Duration;
import java.util.Map;

/**
 * A call's {@link Progress} as a Fornax4j Server streams it, a comment of server-sent events
 * ({@code : fornax progress {"progress":3,"total":8,"message":"Step 3 of 8","remaining":12.5}}, the time left in
 * seconds where there is an estimate), which OpenAI's clients skip: written
 * by the server ({@link #comment}) and read by fornax-api's client ({@link #parse}), in this one place.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class ProgressComments {
    private ProgressComments() {}

    /** What a progress comment starts with, before its JSON. */
    public static final String PREFIX = "fornax progress ";

    /**
     * The comment's text (after the colon) for {@code p}, leaving out a time left past a year, which {@link #parse}
     * would pass over as no estimate anyway, and which at its longest ({@code ChronoUnit.FOREVER}) overflows
     * milliseconds.
     */
    public static String comment(Progress p) {
        Map<String, Object> o = Json.obj("progress", p.progress(), "total", p.total(), "message", p.message());
        Double left = seconds(p.remaining());
        if (left != null) o.put("remaining", left);
        return PREFIX + Json.write(o);
    }

    /**
     * The progress a comment's text says, or null if it isn't a progress comment, or says one that can't be (no
     * message, a number that isn't one or is negative): a comment is never the call's failure, so one that doesn't read
     * is passed over, as other comments (keep-alives) are. A {@code remaining} that isn't a number of seconds from 0 to
     * a year is no estimate: the progress reads without one.
     */
    public static Progress parse(String comment) {
        if (!comment.startsWith(PREFIX)) return null;
        try {
            Map<String, Object> o = Json.map(Json.parse(comment.substring(PREFIX.length())));
            if (o == null || !(o.get("progress") instanceof Number done) || !(o.get("total") instanceof Number total)
                    || !(o.get("message") instanceof String message)) return null;
            return new Progress(done.doubleValue(), total.doubleValue(), message, remaining(o.get("remaining")));
        } catch (RuntimeException e) { return null; }
    }

    /** The most time left a comment may say: a year, past which it is no estimate. */
    private static final double MAX_REMAINING_SECONDS = 365 * 24 * 3600.0;

    /**
     * A time left as the seconds a progress comment or a video job says: null for none, or for one past a year, which
     * {@link #remaining(Object)} would read as no estimate (and whose milliseconds can overflow a long).
     */
    public static Double seconds(Duration remaining) {
        return remaining != null && remaining.getSeconds() <= MAX_REMAINING_SECONDS ? remaining.toMillis() / 1000.0 : null;
    }

    /**
     * A number of seconds left, as a progress comment or a video job says it, as a time: null for one that isn't a
     * number from 0 to a year, which is no estimate.
     */
    public static Duration remaining(Object seconds) {
        if (!(seconds instanceof Number n)) return null;
        double s = n.doubleValue();
        return s >= 0 && s <= MAX_REMAINING_SECONDS ? Duration.ofMillis(Math.round(s * 1000)) : null;
    }
}
