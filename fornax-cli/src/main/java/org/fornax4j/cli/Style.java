package org.fornax4j.cli;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A little colour and a few symbols, so that fornax's output is easier to scan at a terminal: {@code ✓} done (green),
 * {@code ✗} refused or failed (red), {@code ⚠} a warning (yellow), {@code →} and a command to run next (bold).
 * <p>
 * Only at a terminal: piped or logged output, {@code NO_COLOR} (no-color.org), {@code --no-color} and
 * {@code TERM=dumb} keep fornax's lines exactly as they are without it, so scripts that read them see no change. A
 * terminal whose characters aren't UTF-8 gets ASCII in place of the symbols.
 */
final class Style {

    /** Lines as they are: for anything but a terminal. */
    static final Style PLAIN = new Style(false, false);

    private static final String RESET = "\033[0m", BOLD = "\033[1m", DIM = "\033[2m", RED = "\033[31m", GREEN = "\033[32m",
            YELLOW = "\033[33m";
    /** A line of a message that names a command to run: "→ fornax pull ...", indented or not. */
    private static final Pattern NEXT = Pattern.compile("(?m)^(\\s*)→ (.*)$");

    private final boolean on;
    private final boolean unicode;

    private Style(boolean on, boolean unicode) {
        this.on = on;
        this.unicode = unicode;
    }

    /**
     * The style for a stream: {@code terminal} whether it is one, {@code env} the process's environment,
     * {@code noColor} whether {@code --no-color} was given, {@code charset} what the terminal's characters are in.
     */
    static Style of(boolean terminal, Map<String, String> env, boolean noColor, Charset charset) {
        return of(terminal, env, noColor, charset, System.getProperty("os.name", "").startsWith("Windows"));
    }

    /**
     * {@link #of(boolean, Map, boolean, Charset)}, {@code windows} whether this is Windows: there, Windows' older console
     * shows a colour's escape as text unless the program turns them on, which Java doesn't, so only Windows Terminal
     * ({@code WT_SESSION}) or a terminal that says what it is ({@code TERM}) gets them.
     */
    static Style of(boolean terminal, Map<String, String> env, boolean noColor, Charset charset, boolean windows) {
        String noColorEnv = env.get("NO_COLOR");   // set and not empty, as no-color.org has it
        if (!terminal || noColor || (noColorEnv != null && !noColorEnv.isEmpty()) || "dumb".equals(env.get("TERM")))
            return PLAIN;
        if (windows && env.get("WT_SESSION") == null && env.get("TERM") == null) return PLAIN;
        return new Style(true, charset.equals(StandardCharsets.UTF_8));
    }

    /** Whether anything is added to the lines: at a terminal, colour not turned off. */
    boolean on() { return on; }

    /** The mark of an option that fits, as a list shows it: a green ✓ (ASCII {@code +}); plain, a space. */
    String fitsMark() { return on ? paint(GREEN, unicode ? "✓" : "+") : " "; }

    /** The mark of an option that fits with little room: a yellow ⚠; plain, {@code !}. */
    String tightMark() { return on ? paint(YELLOW, unicode ? "⚠" : "!") : "!"; }

    /** The mark of an option that can't be run here: a red ✗; plain, {@code x}. */
    String noMark() { return on ? paint(RED, unicode ? "✗" : "x") : "x"; }

    /** A thing done: "✓ saved clip.mp4". */
    String done(String line) { return on ? paint(GREEN, unicode ? "✓" : "ok") + " " + line : line; }

    /** A warning: "⚠ x may not fit". */
    String warning(String line) { return on ? paint(YELLOW, unicode ? "⚠" : "!") + " " + line : line; }

    /**
     * A refusal or failure, as fornax prints one: its first line after a red {@code ✗}, its later lines as they are,
     * and each line that names a command to run ({@code → fornax ...}) bold, its arrow ASCII where symbols aren't shown.
     */
    String refusal(String message) {
        if (!on) return message;
        return paint(RED, unicode ? "✗" : "x") + " " + commands(message);
    }

    /** Each "→ command" line of a message bold, as {@link #refusal} has them, for a message that isn't a refusal. */
    String commands(String message) {
        if (!on) return message;
        Matcher m = NEXT.matcher(message);
        StringBuilder b = new StringBuilder();
        while (m.find())
            m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + next(m.group(2))));
        return m.appendTail(b).toString();
    }

    /** A command to run next: "→ fornax video ...", the command bold. Plain: "→ " and the command, as before. */
    String next(String command) { return arrow() + " " + (on ? paint(BOLD, command) : command); }

    /** The arrow before a thing to do: {@code →}, or {@code ->} at a terminal that can't show it. */
    String arrow() { return on && !unicode ? "->" : "→"; }

    /**
     * A line that opens a pull or says what it made is ready: a 🔥 before it, at a terminal that shows symbols, used
     * sparingly (a pull's first and last line). Plain: the line as it is.
     */
    String fire(String line) { return on && unicode ? "🔥 " + line : line; }

    /** A size or other figure beside a name, dimmed. */
    String dim(String s) { return on ? paint(DIM, s) : s; }

    /** A command named inside a line ("Try it: fornax chat qwen3-4b"), bold. */
    String command(String command) { return on ? paint(BOLD, command) : command; }

    private static String paint(String colour, String s) { return colour + s + RESET; }
}
