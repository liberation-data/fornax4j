package org.liberationdata.fornax.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The stems a {@link StemSeparator} split a song into, by the model's name for each, in its order: {@code drums},
 * {@code bass}, {@code other}, {@code vocals} for HTDemucs ({@code guitar}, {@code piano} too for its 6-stem model).
 * Each is stereo at the song's rate and length.
 */
public record Stems(Map<String, Track> stems) {
    public Stems {
        if (stems.isEmpty()) throw new IllegalArgumentException("no stems");
        stems = Collections.unmodifiableMap(new LinkedHashMap<>(stems));
    }

    /** The stems' names, in the model's order. */
    public List<String> names() { return List.copyOf(stems.keySet()); }

    /**
     * One stem by name.
     *
     * @throws IllegalArgumentException for a name the model has no stem by, naming those it has
     */
    public Track get(String name) {
        Track t = stems.get(name);
        if (t == null)
            throw new IllegalArgumentException("no stem \"" + name + "\"; this model makes "
                    + String.join(", ", stems.keySet()));
        return t;
    }
}
