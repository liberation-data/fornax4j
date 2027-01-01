package org.fornax4j.api.internal;

import org.fornax4j.api.VersionRange;

import java.util.regex.Pattern;

/**
 * The client registry's checks (F4J-001 §5, #1450), shared by the server, which registers apps
 * ({@code POST /v1/clients}), and fornax-api, which checks an app's own before it sends them
 * ({@link org.fornax4j.api.SharedServer.Options.Builder#client}): so both refuse the same things, in the same words.
 * No message quotes the value refused: what an app sends goes nowhere but the registry, once taken.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Clients {
    private Clients() {}

    /** The header a request names its registered app in: a label the app gives, not proof of which app sent it. */
    public static final String HEADER = "Fornax4j-Client";

    /** The longest id, in characters. */
    public static final int MAX_ID = 200;
    /** The longest name, in characters (code points). */
    public static final int MAX_NAME = 100;
    /** The longest app version, in characters (code points). */
    public static final int MAX_APP_VERSION = 64;
    /** The longest range of versions, in characters: far more than any range takes. */
    public static final int MAX_VERSIONS = 64;

    /**
     * Reverse-DNS: two labels or more, dot-separated, each of ASCII letters, digits, {@code -} and {@code _}, the first
     * starting with a letter. Bundle ids ({@code com.Example.App}) and Java packages ({@code org.example.my_app}) both
     * fit.
     */
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*(?:\\.[A-Za-z0-9_-]+)+");

    /** Why {@code id} isn't an app's id; null for one that is. */
    public static String idProblem(Object id) {
        if (!(id instanceof String s)) return "id must be the app's reverse-DNS id, a string such as org.example.app";
        if (s.length() > MAX_ID) return "id must be at most " + MAX_ID + " characters";
        if (!ID.matcher(s).matches())
            return "id must be reverse-DNS, such as org.example.app: dot-separated ASCII letters, digits, - and _";
        return null;
    }

    /** Why {@code name} isn't an app's name; null for one that is. */
    public static String nameProblem(Object name) {
        if (!(name instanceof String s)) return "name must be the app's name as the person sees it, a string";
        if (s.isBlank()) return "name must have something in it";
        if (s.codePointCount(0, s.length()) > MAX_NAME) return "name must be at most " + MAX_NAME + " characters";
        if (!plain(s)) return "name must have no control characters";
        return null;
    }

    /** Why {@code versions} isn't a range of versions; null for one that is. */
    public static String versionsProblem(Object versions) {
        if (!(versions instanceof String s))
            return "versions must be the Fornax4j versions the app works with, a string such as [0.4.14,0.5)";
        if (s.length() > MAX_VERSIONS) return "versions must be at most " + MAX_VERSIONS + " characters";
        try {
            VersionRange.parse(s);
            return null;
        } catch (IllegalArgumentException e) {
            return "versions must be *, a compatibility line such as 0.4, or an interval such as [0.4.14,0.5)";
        }
    }

    /** Why {@code appVersion} isn't an app's version; null for one that is, or none (null). */
    public static String appVersionProblem(Object appVersion) {
        if (appVersion == null) return null;
        if (!(appVersion instanceof String s)) return "appVersion must be the app's own version, a string";
        if (s.isBlank()) return "appVersion must have something in it, or be left out";
        if (s.codePointCount(0, s.length()) > MAX_APP_VERSION)
            return "appVersion must be at most " + MAX_APP_VERSION + " characters";
        if (!plain(s)) return "appVersion must have no control characters";
        return null;
    }

    /**
     * Whether {@code s} has nothing that could change how a prompt shows it: no control character, no format character
     * (a right-to-left override, a zero-width one), no line or paragraph separator, and no half of a surrogate pair.
     */
    static boolean plain(String s) {
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            switch (Character.getType(c)) {
                case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                     Character.SURROGATE -> { return false; }
                default -> { }
            }
            i += Character.charCount(c);
        }
        return true;
    }
}
