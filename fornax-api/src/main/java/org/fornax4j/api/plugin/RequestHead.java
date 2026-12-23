package org.fornax4j.api.plugin;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What an {@link Identifier} is given of a request: its method, path, headers (by lower-case name) and client
 * address, once its {@code Host} and {@code Origin} are checked and before its body is read.
 *
 * <p>A later release may add components at the end. Read it by its accessors, and build one (in a plugin's tests) with
 * a constructor kept for older code; deconstructing it with a record pattern, or calling its canonical constructor,
 * may need changing when one is added.
 *
 * @param method  its method, as sent ({@code GET}, {@code POST}, ...)
 * @param path    its path, decoded, without its query
 * @param headers its headers, each name in lower case with its values in the order sent
 * @param client  the address it came from
 */
public record RequestHead(String method, String path, Map<String, List<String>> headers, InetSocketAddress client) {

    public RequestHead {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Map<String, List<String>> copy = new TreeMap<>();
        if (headers != null) headers.forEach((k, v) -> copy.computeIfAbsent(k.toLowerCase(Locale.ROOT),
                x -> new java.util.ArrayList<>()).addAll(v));
        copy.replaceAll((k, v) -> List.copyOf(v));
        headers = Map.copyOf(copy);
    }

    /** The header's one value; null for none, or for a header sent more than once. */
    public String header(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null || values.size() != 1 ? null : values.getFirst();
    }
}
