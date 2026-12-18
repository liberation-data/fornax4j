package org.fornax4j.api;

/** {@link UsageMeter}'s thread's meter: a class of its own, as an interface's fields are public. */
final class Meters {
    private Meters() {}

    /** As {@link Priority}'s class asked for: a {@code ThreadLocal} set and restored around the work. */
    static final ThreadLocal<UsageMeter> CURRENT = new ThreadLocal<>();
}
