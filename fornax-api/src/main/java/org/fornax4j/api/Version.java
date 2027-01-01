package org.fornax4j.api;

import java.util.Optional;

/** Stub for #1452's red tests. */
public final class Version implements Comparable<Version> {
    private Version() {}

    public static Optional<Version> parse(String text) { throw new UnsupportedOperationException("#1452"); }

    @Override public int compareTo(Version o) { throw new UnsupportedOperationException("#1452"); }
}
