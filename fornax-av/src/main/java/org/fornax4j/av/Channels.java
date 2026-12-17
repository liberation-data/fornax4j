package org.fornax4j.av;

/** The channels a decode gives, in fornax-core's {@link org.fornax4j.Audio} (which always has a left and a right). */
public enum Channels {
    /** One channel, on both sides of the Audio: two are averaged, more are mixed down by libswresample's standard matrix and then averaged. */
    MONO,
    /** Two: a mono input on both sides as it is, more than two mixed down by libswresample's standard matrix. */
    STEREO,
    /** As the input has them: mono stays mono (on both sides), two stay two, more are mixed down to two. */
    ORIGINAL;

    /** The shim's count: 1, 2, or 0 for the input's own. */
    int count() { return this == MONO ? 1 : this == STEREO ? 2 : 0; }
}
