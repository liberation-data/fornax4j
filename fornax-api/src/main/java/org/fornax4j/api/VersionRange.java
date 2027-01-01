package org.fornax4j.api;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Fornax4j versions a client takes a shared server at ({@link SharedServer.Options.Builder#versions}): as little
 * syntax as that needs, so that it can't be read two ways.
 * <ul>
 *   <li>{@code *}: any version, unchecked, a server's {@code dev} included;
 *   <li>a compatibility line, as {@link CompatibilityLine} names it: {@code 0.4} (any {@code 0.4.x}, its
 *       pre-releases such as {@code 0.4.8-SNAPSHOT} included) or {@code 1} (any {@code 1.x.y});
 *   <li>an interval, Maven's notation: {@code [} or {@code (} for a lower bound that is in it or isn't, then the
 *       bounds, a comma between, then {@code ]} or {@code )} likewise. Either bound may be left out for none:
 *       {@code [0.4.7,0.5)} is 0.4.7 or later before 0.5, {@code [0.4.7,)} 0.4.7 or later. A bound is
 *       {@code major[.minor[.patch]][-pre-release]}, a missing number 0.
 * </ul>
 * Versions are compared as SemVer has them: by their numbers, a pre-release just below its release
 * ({@code 0.4.8-SNAPSHOT} is below {@code 0.4.8}), and a build suffix ({@code +g1a2b}) ignored; two pre-releases of one
 * version, as SemVer orders them, so that {@code rc.10} is after {@code rc.9}: their dot-separated parts in turn,
 * digits alone by their value and below any other part, others in ASCII order, and one that runs out first below. An
 * upper bound left out of the interval ({@code )}) with no pre-release of its own leaves out that version's
 * pre-releases too, so {@code [0.4,0.5)} never takes a {@code 0.5.0-SNAPSHOT}, which is on the next line. A version
 * that can't be read ({@code dev}, a server built from source) is in {@code *} alone.
 */
public final class VersionRange {
    /** The range that takes any version, unchecked. */
    static final String ANY_TEXT = "*";

    public static final VersionRange ANY = new VersionRange(ANY_TEXT, null, null, false, null, false);

    /**
     * A version: major, then optional minor and patch, each without a leading zero, as {@link CompatibilityLine}
     * reads them; then an optional pre-release and build part. ASCII digits alone.
     */
    private static final Pattern VERSION = Pattern.compile("(0|[1-9]\\d{0,17})(?:\\.(0|[1-9]\\d{0,17})"
            + "(?:\\.(0|[1-9]\\d{0,17}))?)?(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?");

    /** A compatibility line, as {@link CompatibilityLine#of} gives it: {@code 0.y}, or a major version from 1. */
    private static final Pattern LINE = Pattern.compile("0\\.(0|[1-9]\\d{0,17})|[1-9]\\d{0,17}");

    private final String text;
    private final String line;   // the line form's line, else null
    private final Version low, high;   // the interval's bounds, null for none
    private final boolean lowIn, highIn;

    private VersionRange(String text, String line, Version low, boolean lowIn, Version high, boolean highIn) {
        this.text = text;
        this.line = line;
        this.low = low;
        this.lowIn = lowIn;
        this.high = high;
        this.highIn = highIn;
    }

    /**
     * The range {@code text} says, by the rules above, whitespace around it and its bounds ignored.
     *
     * @throws IllegalArgumentException for anything else, saying what it takes
     * @throws NullPointerException     for null
     */
    public static VersionRange parse(String text) {
        String t = Objects.requireNonNull(text, "versions").strip();
        if (t.equals(ANY_TEXT)) return ANY;
        if (LINE.matcher(t).matches()) return new VersionRange(t, t, null, false, null, false);
        if (t.length() >= 2 && (t.charAt(0) == '[' || t.charAt(0) == '(')) {
            char close = t.charAt(t.length() - 1);
            int comma = t.indexOf(',');
            if ((close == ']' || close == ')') && comma > 0 && comma == t.lastIndexOf(',')) {
                String lo = t.substring(1, comma).strip(), hi = t.substring(comma + 1, t.length() - 1).strip();
                Optional<Version> l = lo.isEmpty() ? Optional.empty() : Version.of(lo),
                        h = hi.isEmpty() ? Optional.empty() : Version.of(hi);
                if ((lo.isEmpty() || l.isPresent()) && (hi.isEmpty() || h.isPresent())) {
                    if (l.isPresent() && h.isPresent() && l.get().compareTo(h.get()) > 0)
                        throw new IllegalArgumentException("versions " + t + " has its lower bound above its upper "
                                + "one");
                    return new VersionRange(t, null, l.orElse(null), t.charAt(0) == '[', h.orElse(null), close == ']');
                }
            }
            throw new IllegalArgumentException("versions must be *, a compatibility line such as 0.4, or an interval "
                    + "such as [0.4.7,0.5), not " + t);
        }
        if (VERSION.matcher(t).matches()) {   // a version, which a reader could take as "exactly" or "or later"
            Version v = Version.of(t).orElseThrow();
            throw new IllegalArgumentException("versions " + t + " is a version, not a range: write "
                    + atLeast(v, t).text + " for " + t + " or later on its line, or [" + t + "," + t
                    + "] for it alone");
        }
        throw new IllegalArgumentException("versions must be *, a compatibility line such as 0.4, or an interval such "
                + "as [0.4.7,0.5), not " + t);
    }

    /**
     * The default range for a client of version {@code version}: its own compatibility line at its version or later
     * ({@code [0.4.7,0.5)} for 0.4.7, {@code [1.2.0,2)} for 1.2.0); {@link #ANY} for a version that can't be read or
     * none (a build from source, or tests), as a check against no version would refuse every server.
     */
    static VersionRange forClient(String version) {
        if (version == null) return ANY;
        String v = version.strip();
        return Version.of(v).filter(x -> CompatibilityLine.of(v).isPresent()).map(x -> atLeast(x, v)).orElse(ANY);
    }

    /** {@code v} or later on its line: {@code [v,next line)}. */
    private static VersionRange atLeast(Version v, String text) {
        String next = v.major == 0 ? "0." + (v.minor + 1) : Long.toString(v.major + 1);
        return parse("[" + text + "," + next + ")");
    }

    /** Whether the range checks versions at all: every one but {@link #ANY} does. */
    boolean checks() { return this != ANY; }

    /** Whether {@code version} is in the range; one that can't be read is in {@link #ANY} alone. */
    public boolean contains(String version) {
        if (!checks()) return true;
        if (version == null) return false;
        String v = version.strip();
        if (line != null) return CompatibilityLine.of(v).map(line::equals).orElse(false);
        Optional<Version> parsed = Version.of(v);
        if (parsed.isEmpty() || CompatibilityLine.of(v).isEmpty()) return false;
        Version x = parsed.get();
        if (low != null) {
            int c = x.compareTo(low);
            if (c < 0 || c == 0 && !lowIn) return false;
        }
        if (high != null) {
            int c = x.compareTo(high);
            if (c > 0 || c == 0 && !highIn) return false;
            // [0.4,0.5) leaves out 0.5.0-SNAPSHOT, which is below 0.5.0 but on the next line
            if (!highIn && high.pre == null && x.pre != null && x.sameNumbers(high)) return false;
        }
        return true;
    }

    /**
     * Whether {@code version} is older than every version in the range: below its lower bound, or on an earlier line
     * than its line. False for {@link #ANY}, a version in the range, one above it, one with no lower bound to be
     * below, and one that can't be read ({@code dev}), which may be anything. {@link SharedServer} asks it of an
     * installed launcher's recorded version, to pass over an install too old for the app ({@link
     * SharedServer.Options.Builder#olderInstall}) and never one that is newer.
     */
    public boolean below(String version) {
        if (!checks() || version == null || contains(version)) return false;
        Optional<Version> parsed = Version.of(version.strip());
        if (parsed.isEmpty()) return false;
        Version x = parsed.get();
        if (line != null) {   // 0.4 starts at 0.4.0, 1 at 1.0.0; a line's pre-releases are in it, so not here
            Version start = Version.of(line).orElseThrow();
            return x.compareTo(new Version(start.major(), start.minor(), 0, null)) < 0;
        }
        if (low == null) return false;
        int c = x.compareTo(low);
        return c < 0 || c == 0 && !lowIn;
    }

    /** The range as given: what a message says was wanted. */
    @Override public String toString() { return text; }

    /** A version's numbers and pre-release, as the range compares them. */
    record Version(long major, long minor, long patch, String pre) implements Comparable<Version> {
        static Optional<Version> of(String s) {
            Matcher m = VERSION.matcher(s);
            if (!m.matches()) return Optional.empty();
            return Optional.of(new Version(Long.parseLong(m.group(1)),
                    m.group(2) == null ? 0 : Long.parseLong(m.group(2)),
                    m.group(3) == null ? 0 : Long.parseLong(m.group(3)), m.group(4)));
        }

        boolean sameNumbers(Version o) { return major == o.major && minor == o.minor && patch == o.patch; }

        @Override public int compareTo(Version o) {
            int c = Long.compare(major, o.major);
            if (c == 0) c = Long.compare(minor, o.minor);
            if (c == 0) c = Long.compare(patch, o.patch);
            if (c != 0) return c;
            if (pre == null || o.pre == null) return pre == null ? (o.pre == null ? 0 : 1) : -1;
            return comparePre(pre, o.pre);
        }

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
}
