package org.liberationdata.fornax.api;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * A model was asked for a capability it doesn't have, in-process or on a server alike, before anything loaded. Apart
 * from {@link IllegalArgumentException} (bad input), so callers can catch it on its own.
 */
public class UnsupportedCapabilityException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String model;
    private final Capability asked;
    private final EnumSet<Capability> has;   // serializable, as Set isn't declared to be

    /** For {@code model}, asked for {@code asked}, which has only {@code has}: providers throw it from {@link Model#as}. */
    public UnsupportedCapabilityException(String model, Capability asked, Set<Capability> has) {
        this(model + " has no " + asked + "; it has " + names(has), model, asked, has);
    }

    /**
     * In its own words, for a way of using a capability the model has that its engine doesn't offer: live
     * transcription ({@link Transcriber#listen}) from a model that transcribes whole audio alone, say.
     */
    public UnsupportedCapabilityException(String message, String model, Capability asked, Set<Capability> has) {
        super(message);
        this.model = model;
        this.asked = asked;
        this.has = EnumSet.noneOf(Capability.class);
        this.has.addAll(has);
    }

    /** In the enum's order, so the message is the same from run to run (a {@code Set.of}'s order isn't). */
    private static String names(Set<Capability> has) {
        return has.isEmpty() ? "none" : EnumSet.copyOf(has).toString().replaceAll("[\\[\\]]", "");
    }

    /** The model's name, as it was opened. */
    public String model() { return model; }

    /** The trait it was asked for. */
    public Capability asked() { return asked; }

    /** The traits it has: what to use it as instead. */
    public Set<Capability> has() { return Collections.unmodifiableSet(has); }
}
