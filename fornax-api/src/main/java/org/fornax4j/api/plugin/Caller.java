package org.fornax4j.api.plugin;

import java.util.Map;
import java.util.Objects;

/**
 * Who a request to the server is for, as its {@link Identifier} says, or as the server names it by default: the name
 * its API key has in the keys file, {@code (open)} on a server without keys, {@code (server)} for the server's own
 * work (its saved pins restored, the models it starts with), and {@code (plugin NAME)} for the calls a plugin's
 * {@code start} makes: a name in brackets is the server's own, which an {@link Identifier} doesn't give. What an {@link AccessPolicy} decides for, and what a {@link UsageRecorder}'s records are of.
 *
 * <p>Its name and attributes are recorded and logged as given, so they hold labels (a team, a plan), never what a
 * caller sent.
 *
 * @param name       its name: 1 to {@value #MAX_NAME} characters, none a control character
 * @param attributes what else the identifier says of it (a team, a plan), for the policy and the records; none by default
 */
public record Caller(String name, Map<String, String> attributes) {
    /** The longest name a caller has. */
    public static final int MAX_NAME = 200;

    public Caller {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty() || name.length() > MAX_NAME || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("a caller's name is from 1 to " + MAX_NAME + " characters, none a control character");
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    /** A caller of this name, with no attributes. */
    public static Caller of(String name) { return new Caller(name, Map.of()); }
}
