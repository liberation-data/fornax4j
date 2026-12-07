package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.api.internal.Json;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A single-model engine's request JSON, read as its engine will read it, so that an engine's model class can check the
 * request before anything reaches the engine and send the engine the request it checked. The engines' own parser,
 * yyjson, takes a key's first value where the parser here takes its last, and decodes a key's escapes as this one does;
 * so the caller checks the request {@link #parse} returns and sends what {@link #write} makes of it, in which each key
 * is there once, its escapes written out, with the value checked.
 *
 * <p>Here, in fornax-core, as more than one engine module checks its requests this way (fornax-yue2's
 * {@code Yue2Model}).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class EngineRequest {
    private EngineRequest() {}

    /**
     * The request, parsed.
     *
     * @throws IllegalArgumentException for a request that isn't a JSON object, or has a number too large for a double
     *                                  (1e999), which yyjson refuses and {@link #write} would make null
     */
    @SuppressWarnings("unchecked")   // a parsed object's keys are Strings
    public static Map<String, Object> parse(String requestJson) {
        if (!(Json.parse(Objects.requireNonNull(requestJson, "requestJson")) instanceof Map<?, ?> request))
            throw new IllegalArgumentException("the request must be a JSON object");
        finite(request);
        return (Map<String, Object>) request;
    }

    /** The request as JSON again, for the engine: each key once, with the value {@link #parse} gave it. */
    public static String write(Map<String, Object> request) { return Json.write(request); }

    private static void finite(Object v) {
        switch (v) {
            case Double d when d.isInfinite() -> throw new IllegalArgumentException("a number in the request is too large: " + d);
            case Map<?, ?> m -> m.values().forEach(EngineRequest::finite);
            case List<?> l -> l.forEach(EngineRequest::finite);
            case null, default -> {}
        }
    }
}
