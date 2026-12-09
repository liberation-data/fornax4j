package org.liberationdata.fornax.api.internal;

import java.util.regex.Pattern;

/**
 * Whether a model's name is one to show people: a GGUF's {@code general.name}, as fornax-core reads it, and a server's
 * {@code title}, as fornax-api's {@code ModelInfo} takes it. Both are anyone's (a file, a reply) and go as they are to
 * whatever shows them, so one rule decides both, and they can't drift apart.
 */
public final class Titles {
    private Titles() {}

    /** The longest name kept: a GGUF header may hold 1 MiB there, and every listing carries it. */
    public static final int MAX = 256;

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}\\u2028\\u2029]");

    /**
     * {@code name}, trimmed, if it is fit to show; else null, so the model is shown by its id: none, a blank one, one
     * with a control or format character (a terminal escape, a line break, a right-to-left override or a
     * zero-width space, which change how what is around them shows) or one longer than {@link #MAX}.
     */
    public static String fit(String name) {
        if (name == null) return null;
        String n = name.strip();
        return n.isEmpty() || n.length() > MAX || CONTROL.matcher(n).find() ? null : n;
    }
}
