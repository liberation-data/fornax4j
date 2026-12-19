package org.fornax4j.api.plugin;

import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * What a Fornax4j Server has of a request when it identifies its caller ({@link Identifier}): its method, path,
 * headers and client address, and nothing of its body. The server identifies a caller after its Host and Origin
 * checks and before it reads the body, so that a request no one may make costs it no body, and the caller's class
 * ({@link Caller#priority}) is known before the request waits for a model.
 *
 * @param method     {@code GET}, {@code POST}, ...
 * @param path       the request's path, without its query: {@code /v1/chat/completions}
 * @param headers    every header the request has, each name in lower case, its values in the order sent:
 *                   read-only
 * @param client     the address the request came from; null where it isn't known
 * @param bodySha256 the SHA-256 of the request's body, in lower-case hex as {@link Action#sha256} is, asked for when
 *                   it is needed; or null where the server can't give it (as now: the body isn't read yet). It is here so that a request signed over its body can be
 *                   checked by a later server without a change to this type
 */
public record RequestHead(String method, String path, Map<String, List<String>> headers, InetSocketAddress client,
                          Supplier<String> bodySha256) {

    public RequestHead {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Map<String, List<String>> copy = new TreeMap<>();
        if (headers != null)
            headers.forEach((k, v) -> copy.merge(Objects.requireNonNull(k, "a header's name").toLowerCase(Locale.ROOT),
                    List.copyOf(v), (a, b) -> java.util.stream.Stream.concat(a.stream(), b.stream()).toList()));
        headers = Collections.unmodifiableMap(copy);
    }

    /**
     * The value of the header by this name, in any case, when the request has it once; null when it hasn't it, or has
     * it more than once, as a credential sent twice is no credential.
     */
    public String header(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null || values.size() != 1 ? null : values.getFirst();
    }
}
