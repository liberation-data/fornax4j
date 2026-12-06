package org.liberationdata.fornax.api;

import java.util.Objects;
import java.util.Set;

/**
 * A model {@link Fornax#models} lists, and {@link Fornax#load}, {@link Fornax#unload}, {@link Fornax#pin} and
 * {@link Fornax#unpin} give after: its name and its traits where it would run, whether it is loaded, the bytes it holds
 * of the memory budget, and whether it is pinned. The same in-process and from a Fornax4j Server, whose
 * {@code GET /v1/models} says them as {@code state}, {@code resident_bytes} and {@code pinned}.
 *
 * @param residentBytes what it holds of the memory budget while loading or loaded (its files, and a language model's
 *                      KV cache), else 0
 * @param pinned        whether it is kept loaded until it is unpinned or unloaded: never unloaded to make room or for
 *                      being idle
 */
public record ModelInfo(String id, Set<Capability> capabilities, State state, long residentBytes, boolean pinned) {

    /** Whether a model is loaded now, being loaded (by a call, or by {@link Fornax#load}), or neither. */
    public enum State { NOT_LOADED, LOADING, LOADED }

    public ModelInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(state, "state");
        capabilities = Set.copyOf(capabilities);
    }

    /** A model not loaded: holding nothing, and not pinned. */
    public ModelInfo(String id, Set<Capability> capabilities) {
        this(id, capabilities, State.NOT_LOADED, 0, false);
    }
}
