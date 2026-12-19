package org.fornax4j.api.plugin;

import org.fornax4j.api.Priority;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Who is asking: what a Fornax4j Server knows of the caller behind a request once it has identified it
 * ({@link Identifier}), so that an organisation's own access rules ({@link AccessPolicy}) and records
 * ({@link UsageRecorder}) can say who did what. By default the server identifies a caller by its API key: the key's
 * name in the keys file, {@code (discovery)} for the discovery file's token, and {@code (open)} on a server that takes
 * no keys. A call a plugin makes on its own, with no request behind it, is the plugin's: {@code (plugin NAME)}; the
 * server's own work, with no request behind it (its saved pins at start, an embedding app's {@code FornaxServer.fornax()}
 * outside a request), is {@code (server)}'s.
 *
 * <p>Make one with {@link #of(String)} or {@link #of(String, Priority, Map)}: a later version may add components, and
 * keeps these factories as they are.
 *
 * @param name       how the server's log and records name it: from 1 to 200 characters, none of them a control
 *                   character (the request log has it on its line)
 * @param priority   the caller's own class ({@link Priority}), which lowers the class its requests run at, as a
 *                   lower {@value Priority#HEADER} header would, never raises it; null for none of its own
 * @param attributes what else the identifier knows of it (a team, a role), for the access rules and the records:
 *                   read-only, empty for none
 */
public record Caller(String name, Priority priority, Map<String, String> attributes) {
    /** The most characters a {@link #name} has. */
    public static final int MAX_NAME = 200;

    public Caller {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty() || name.length() > MAX_NAME)
            throw new IllegalArgumentException("a caller's name is from 1 to " + MAX_NAME + " characters");
        if (name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("a caller's name has no control characters");
        Map<String, String> copy = new LinkedHashMap<>();
        if (attributes != null)
            attributes.forEach((k, v) -> copy.put(Objects.requireNonNull(k, "an attribute's name"),
                    Objects.requireNonNull(v, "an attribute's value")));
        attributes = Collections.unmodifiableMap(copy);
    }

    /** A caller of no class of its own and no attributes. */
    public static Caller of(String name) { return new Caller(name, null, Map.of()); }

    /**
     * A caller of the class {@code priority} (null for none of its own) and these {@code attributes} (null for none).
     */
    public static Caller of(String name, Priority priority, Map<String, String> attributes) {
        return new Caller(name, priority, attributes);
    }
}
