package org.fornax4j.api;

import java.util.Locale;
import java.util.Optional;

/**
 * How speech was made at the speed asked for: the model's own pace, the model pacing itself, or the audio stretched.
 * A speed is never ignored: a model that can't pace itself is stretched, keeping its pitch. Fornax4j Server says it in
 * {@link #HEADER} and, streamed, as each {@code speech.audio.delta}'s {@code speed_method} ({@link #wire()}).
 */
public enum SpeedMethod {
    /** No speed was asked for (0, or 1): the model's own pace. */
    OWN,
    /** The model paced itself: its phonemes' durations scaled, with nothing done to the audio after (Kokoro). */
    NATIVE,
    /** The model spoke at its own pace, then the audio was stretched to the speed, keeping its pitch (WSOLA). */
    STRETCH;

    /** The response header a Fornax4j Server says it in, on {@code /v1/audio/speech}. */
    public static final String HEADER = "X-Fornax-Speed-Method";

    /** As it is sent: {@code own}, {@code native} or {@code stretch}. */
    public String wire() { return name().toLowerCase(Locale.ROOT); }

    /**
     * The method a server named ({@link #wire()}, exactly): empty for anything else, or nothing, as from a server from
     * before it said one.
     */
    public static Optional<SpeedMethod> fromWire(String s) {
        if (s == null) return Optional.empty();
        for (SpeedMethod m : values()) if (m.wire().equals(s)) return Optional.of(m);
        return Optional.empty();
    }
}
