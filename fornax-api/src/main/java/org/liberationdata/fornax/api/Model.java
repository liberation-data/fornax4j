package org.liberationdata.fornax.api;

import java.util.Set;

/**
 * One model, in-process or on a Fornax4j Server, as {@link Fornax#open(String)} gives it: a handle that is every
 * interface its traits allow. {@link #as} gives one of them and {@link #is} checks first; nothing loads until a call.
 */
public interface Model {

    /** The name it was opened by. */
    String id();

    /** Its traits: what it can do here. */
    Set<Capability> capabilities();

    /** Whether {@link #as} would give {@code api}: false too for a class that isn't a capability interface. */
    default boolean is(Class<?> api) {
        Capability c = Capability.forApi(api);
        return c != null && capabilities().contains(c);
    }

    /**
     * This model as {@code api} ({@link Chat}, {@link Embedder}, {@link Reranker}, {@link Transcriber},
     * {@link ImageMaker}, {@link ImageEditor}, {@link Speaker}, {@link SongMaker}, {@link StemSeparator},
     * {@link VideoMaker}, {@link Detector}, {@link Decider}). By default the handle itself, so every provider refuses
     * a missing trait alike; one whose handle isn't every interface its traits allow overrides it.
     *
     * @throws UnsupportedCapabilityException if it lacks the trait {@code api} needs
     */
    default <T> T as(Class<T> api) {
        Capability c = Capability.of(api);
        if (!capabilities().contains(c)) throw new UnsupportedCapabilityException(id(), c, capabilities());
        return api.cast(this);
    }
}
