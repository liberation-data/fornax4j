package org.fornax4j.api;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Fornax4j version, read and ordered as {@link VersionRange} reads and orders them, for an app that compares two
 * versions itself: an install's and the running server's, say ({@link SharedServer#installed}). Immutable.
 * <p>
 * A version is {@code major[.minor[.patch]]}, a missing number 0 and none with a leading zero, then an optional
 * pre-release ({@code -SNAPSHOT}, {@code -rc.1}) and an optional build suffix ({@code +g1a2b}); ASCII digits alone.
 * Versions are ordered as SemVer 2.0.0 has them: by their numbers, a pre-release just below its release
 * ({@code 0.4.8-SNAPSHOT} is below {@code 0.4.8}), two pre-releases of one version by their dot-separated parts in turn
 * (digits alone by their value and below any other part, others in ASCII order, and one that runs out first below, so
 * {@code rc.9} is below {@code rc.10}), and the build suffix ignored. Two versions are {@link #equals equal} when
 * neither is before the other, so {@code 0.4} equals {@code 0.4.0}, and {@code 0.4.8+g1a2b} equals {@code 0.4.8}.
 */
public final class Version implements Comparable<Version> {
    /**
     * A version: major, then optional minor and patch, each without a leading zero, as {@link CompatibilityLine}
     * reads them; then an optional pre-release and build part. ASCII digits alone.
     */
    static final Pattern PATTERN = Pattern.compile("(0|[1-9]\\d{0,17})(?:\\.(0|[1-9]\\d{0,17})"
            + "(?:\\.(0|[1-9]\\d{0,17}))?)?(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?");

    private final long major, minor, patch;
    private final String pre;   // the pre-release, null for none

    Version(long major, long minor, long patch, String pre) {
        this.major = major;
        this.minor = minor;
        this.patch = patch;
        this.pre = pre;
    }

    /**
     * The version {@code text} says, whitespace around it ignored; empty for text that isn't one, such as {@code dev}
     * (a server built from source), and for null, which an unknown version ({@link SharedServer.Installed#version})
     * is.
     */
    public static Optional<Version> parse(String text) {
        if (text == null) return Optional.empty();
        Matcher m = PATTERN.matcher(text.strip());
        if (!m.matches()) return Optional.empty();
        return Optional.of(new Version(Long.parseLong(m.group(1)),
                m.group(2) == null ? 0 : Long.parseLong(m.group(2)),
                m.group(3) == null ? 0 : Long.parseLong(m.group(3)), m.group(4)));
    }

    long major() { return major; }

    long minor() { return minor; }

    /** The pre-release, such as {@code SNAPSHOT} or {@code rc.1}; null for a release. */
    String pre() { return pre; }

    /** Whether the two have the same major, minor and patch, whatever their pre-releases. */
    boolean sameNumbers(Version o) { return major == o.major && minor == o.minor && patch == o.patch; }

    /** Before, at or after {@code o}, as SemVer orders them (above). */
    @Override public int compareTo(Version o) {
        int c = Long.compare(major, o.major);
        if (c == 0) c = Long.compare(minor, o.minor);
        if (c == 0) c = Long.compare(patch, o.patch);
        if (c != 0) return c;
        if (pre == null || o.pre == null) return pre == null ? (o.pre == null ? 0 : 1) : -1;
        return comparePre(pre, o.pre);
    }

    /** Whether {@code o} is a version neither before nor after this one ({@link #compareTo}). */
    @Override public boolean equals(Object o) { return o instanceof Version v && compareTo(v) == 0; }

    /** From the numbers, and whether it has a pre-release, so that equal versions have equal hashes. */
    @Override public int hashCode() { return Objects.hash(major, minor, patch, pre == null); }

    /** {@code major.minor.patch}, then {@code -} and the pre-release if it has one; no build suffix. */
    @Override public String toString() { return major + "." + minor + "." + patch + (pre == null ? "" : "-" + pre); }

    /** Two pre-releases, as SemVer 2.0.0's rule 11 orders them. */
    static int comparePre(String a, String b) {
        String[] x = a.split("\\.", -1), y = b.split("\\.", -1);
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            boolean nx = numeric(x[i]), ny = numeric(y[i]);
            int c;
            if (nx && ny) {
                String u = x[i].replaceFirst("^0+(?=.)", ""), v = y[i].replaceFirst("^0+(?=.)", "");
                c = u.length() != v.length() ? Integer.compare(u.length(), v.length()) : u.compareTo(v);
            } else {
                c = nx ? -1 : ny ? 1 : x[i].compareTo(y[i]);
            }
            if (c != 0) return c;
        }
        return Integer.compare(x.length, y.length);
    }

    private static boolean numeric(String part) {
        return !part.isEmpty() && part.chars().allMatch(ch -> ch >= '0' && ch <= '9');
    }
}
