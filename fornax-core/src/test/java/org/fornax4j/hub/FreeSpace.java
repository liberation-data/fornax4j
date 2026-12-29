package org.fornax4j.hub;

/** A hub whose disk has a fixed number of bytes free ({@link FornaxHub.Builder#freeSpace}), for tests in any package. */
public final class FreeSpace {
    private FreeSpace() {}

    /** {@code b}, its disk {@code bytes} free wherever it is asked. */
    public static FornaxHub.Builder of(FornaxHub.Builder b, long bytes) { return b.freeSpace(p -> bytes); }
}
