package org.fornax4j.api;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The compatibility line of a Fornax4j version: the versions a client and a server, or a server and its plugins, can
 * be mixed within. Before 1.0 a minor release may break what the one before it did, so the line is {@code 0.y}
 * ({@code 0.4.7} is on {@code 0.4}, and {@code 0.10.0} on {@code 0.10}); from 1.0 on only a major release may, so it is
 * the major version alone ({@code 1.2.3} is on {@code 1}). A pre-release or build suffix doesn't change it:
 * {@code 0.4.8-SNAPSHOT} is on {@code 0.4}.
 *
 * <p>The one place the rule is written: Fornax4j Server says its line in {@code GET /v1/info} by it, a client that
 * finds a running server (#939) checks the line against its own by it, and the per-line packages
 * ({@code fornax4j-0.4}) are named by it.
 */
public final class CompatibilityLine {
    /** Major, minor, an optional patch, then an optional pre-release ({@code -SNAPSHOT}) or build ({@code +g1a2b}) part. */
    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.\\d+)?(?:[-+][0-9A-Za-z.+-]*)?");

    private CompatibilityLine() {}

    /**
     * The line {@code version} is on; empty for a version it can't read, such as {@code dev}, the version of a server
     * built from source without one in its manifest, or null: a line guessed for those would claim a compatibility
     * nothing checked.
     */
    public static Optional<String> of(String version) {
        if (version == null) return Optional.empty();
        Matcher m = VERSION.matcher(version.strip());
        if (!m.matches()) return Optional.empty();
        long major, minor;
        try {
            major = Long.parseLong(m.group(1));
            minor = Long.parseLong(m.group(2));
        } catch (NumberFormatException e) { return Optional.empty(); }   // more digits than a long holds
        return Optional.of(major == 0 ? "0." + minor : Long.toString(major));
    }
}
