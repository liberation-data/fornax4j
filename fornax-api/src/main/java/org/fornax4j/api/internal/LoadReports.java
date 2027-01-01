package org.fornax4j.api.internal;

import org.fornax4j.api.LoadReport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A {@link LoadReport} as a Fornax4j Server says it, the one shape for every request, in this one place: written by the
 * server ({@link #json}), as a video job's {@code loading} and in a streamed call's comment ({@link #comment}), and read
 * by fornax-api's client ({@link #parse}, {@link #fromComment}).
 *
 * <pre>{@code
 * {"model": "ltx-2.3-distilled", "expected_seconds": 21.4,
 *  "unloaded": [{"id": "qwen3-8b", "bytes": 9126805504, "reload_seconds": 6.2, "expected": null}]}
 * }</pre>
 *
 * {@code expected_seconds} and {@code reload_seconds} are null where there is nothing to go by; {@code expected} is
 * null until a model unloaded is expected back ({@link LoadReport.Expected}), then {@code {"reason": "..."}}.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class LoadReports {
    private LoadReports() {}

    /**
     * What a streamed call's comment starts with, before the report's JSON: sent just before the load's own comment
     * ({@link ChatAssembly#LOADING_COMMENT}), which a client from before it reads as ever, skipping this one as it skips
     * any comment it doesn't know.
     */
    public static final String PREFIX = "fornax load-report ";

    /** The report as a server's JSON says it. */
    public static Map<String, Object> json(LoadReport r) {
        List<Object> unloaded = new ArrayList<>();
        for (LoadReport.Unloaded u : r.unloaded())
            unloaded.add(Json.obj("id", u.model(), "bytes", u.bytes(),
                    "reload_seconds", ProgressComments.seconds(u.reload()),
                    "expected", u.expected() == null ? null : Json.obj("reason", u.expected().reason())));
        return Json.obj("model", r.model(), "expected_seconds", ProgressComments.seconds(r.expectedLoad()),
                "unloaded", unloaded);
    }

    /** The comment's text (after the colon) for {@code r}. */
    public static String comment(LoadReport r) { return PREFIX + Json.write(json(r)); }

    /**
     * The report a server's JSON says, or null for none, or for one that can't be read (no model): a report is never
     * the request's failure, so one that doesn't read is passed over. An unloaded model without an id is left out; a
     * time that isn't a number of seconds from 0 to a year is none, and bytes that aren't a count are 0.
     */
    public static LoadReport parse(Object json) {
        Map<String, Object> o = Json.map(json);
        if (o == null || !(o.get("model") instanceof String model)) return null;
        List<LoadReport.Unloaded> unloaded = new ArrayList<>();
        List<Object> list = Json.list(o.get("unloaded"));
        if (list != null) {
            for (Object e : list) {
                Map<String, Object> u = Json.map(e);
                if (u == null || !(u.get("id") instanceof String id)) continue;
                long bytes = u.get("bytes") instanceof Number n ? Math.max(0, n.longValue()) : 0;
                Map<String, Object> expected = Json.map(u.get("expected"));
                LoadReport.Expected why = expected != null && expected.get("reason") instanceof String reason
                        ? new LoadReport.Expected(reason) : null;
                unloaded.add(new LoadReport.Unloaded(id, bytes, ProgressComments.remaining(u.get("reload_seconds")), why));
            }
        }
        return new LoadReport(model, unloaded, ProgressComments.remaining(o.get("expected_seconds")));
    }

    /** The report a comment's text says, or null if it isn't a report's comment, or one that doesn't read. */
    public static LoadReport fromComment(String comment) {
        if (!comment.startsWith(PREFIX)) return null;
        try { return parse(Json.parse(comment.substring(PREFIX.length()))); }
        catch (RuntimeException e) { return null; }
    }
}
