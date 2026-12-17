package org.fornax4j.cli;

import java.util.Locale;
import java.util.regex.Pattern;

/** Human-readable sizes and durations. */
final class Fmt {
    private Fmt() {}

    /** What moves a terminal's cursor, colours or clears it, or turns the order of what follows: control and bidi characters, line separators. */
    private static final Pattern UNPRINTED = Pattern.compile("[\\x00-\\x1f\\x7f-\\x9f\\u061c\\u200e\\u200f\\u2028-\\u202e\\u2066-\\u2069]");
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._/@+-]*");

    /** A name that someone else chose (a file's in a repo, or in the cache), for a terminal: on one line, {@code ?} for what isn't printed. */
    static String name(String s) { return UNPRINTED.matcher(s).replaceAll("?"); }

    /** As {@link #name}, for a message, which may be of several lines: the later ones indented, so none passes for a line of fornax's. */
    static String message(String s) {
        return s == null ? "null" : UNPRINTED.matcher(s).replaceAll(m -> m.group().equals("\n") || m.group().equals("\t") ? m.group() : "?")
                .replaceAll("\n(?!  |\t|\n|\\z)", "\n  ");
    }

    /**
     * Whether a name may be part of a command that is shown to be copied: letters, digits and punctuation that no shell
     * has a meaning for, and not a dash first, which would make it an option. Quoting it instead depends on the shell.
     */
    static boolean plain(String s) { return PLAIN.matcher(s).matches(); }

    /** Decimal units, as Hugging Face shows them: 639446688 -> "639 MB". */
    static String bytes(long n) {
        if (n < 1000) return n + " B";
        String[] units = {"kB", "MB", "GB", "TB"};
        double v = n;
        int u = -1;
        while (v >= 1000 && u < units.length - 1) { v /= 1000; u++; }
        return String.format(Locale.ROOT, v >= 100 || u < 1 ? "%.0f %s" : "%.1f %s", v, units[u]);
    }

    static String seconds(double s) {
        if (s < 60) return String.format(Locale.ROOT, "%.1fs", s);
        long t = Math.round(s);
        return t >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
                : String.format(Locale.ROOT, "%d:%02d", t / 60, t % 60);
    }
}
