package org.liberationdata.fornax.sd;

import java.util.regex.Pattern;

/**
 * Where stable-diffusion.cpp's log goes unless a sink is set (Sd.setLogSink): stderr, made printable. A line may name a
 * file or carry text from a model file that a stranger made, so it isn't let move, recolour or clear the terminal. The
 * same rule as the native shims' (native/fornax_log.h) and the CLI's.
 */
final class EngineLog {
    private EngineLog() {}

    /**
     * Control characters (C0 and C1), bidi controls and the line and paragraph separators; and U+FFFD, which is what a
     * byte that isn't part of valid UTF-8 was decoded to.
     */
    private static final Pattern UNPRINTED =
            Pattern.compile("[\\x00-\\x1f\\x7f-\\x9f\\u061c\\u200e\\u200f\\u2028-\\u202e\\u2066-\\u2069\\ufffd]");

    /** A line at one of sd's levels ({@link Sd#SD_LOG_DEBUG} to {@link Sd#SD_LOG_ERROR}). Errors only unless FORNAX_VERBOSE is set. */
    static void print(int level, String text) { if (level >= threshold(System.getenv("FORNAX_VERBOSE"))) System.err.print(printable(text)); }

    /**
     * text with {@code ?} for each character that isn't printed, but a tab and a line break stay; and a message of several
     * lines with each later line indented, unless it is already (two spaces or a tab) or is empty, so that none passes
     * for a line of its own. As the CLI's Fmt.message.
     */
    static String printable(String text) {
        return UNPRINTED.matcher(text).replaceAll(m -> m.group().equals("\n") || m.group().equals("\t") ? m.group() : "?")
                .replaceAll("\n(?!  |\t|\n|\\z)", "\n  ");
    }

    /** The lowest level printed for FORNAX_VERBOSE: unset, errors only; set, info and up; "debug", everything, including the compiled DGL program. */
    static int threshold(String verbose) {
        return verbose == null ? Sd.SD_LOG_ERROR : "debug".equalsIgnoreCase(verbose) ? Sd.SD_LOG_DEBUG : Sd.SD_LOG_INFO;
    }
}
