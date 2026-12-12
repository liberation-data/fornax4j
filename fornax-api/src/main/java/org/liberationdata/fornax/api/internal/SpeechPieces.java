package org.liberationdata.fornax.api.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Text cut into the pieces streamed speech speaks one at a time ({@code Speaker.speakAsync}, a Fornax4j Server's
 * {@code stream_format}), shared so that a server and an in-process speaker cut a text the same way. A speech model
 * speaks a whole text before it gives any of it (Kokoro decodes it in one step), so the first audio can come no sooner
 * than the first piece is spoken: the pieces are sentences, which a model speaks naturally on their own, and a long
 * first sentence (over {@link #LONG_FIRST_SENTENCE} characters) is cut at its first clause too, so that a conversation's first words play while the rest is still being made.
 *
 * <p>A sentence ends at {@code .}, {@code !}, {@code ?} or {@code …} (a run of them, and the closing quotes or
 * brackets after it) followed by whitespace or the end, and at {@code 。！？}, which CJK text follows with no space. A
 * dot doesn't end one in a number ({@code 3.5}, as no space follows it), after a common abbreviation ({@code Mr.},
 * {@code Dr.}, {@code vs.}), after a word with dots in it ({@code e.g.}, {@code U.S.}), or after a single letter (an
 * initial): cheap guesses, where a wrong one costs only a piece a little longer or shorter. A blank line ends one too,
 * for a heading or a list item that has no stop. A piece with no letter or digit in it (a stray {@code ...}) goes with
 * the piece before it, so that no piece speaks only punctuation.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class SpeechPieces {
    private SpeechPieces() {}

    /**
     * A first sentence longer than this is cut at a clause: about a second of speech, which a model on a GPU speaks in
     * a few hundred milliseconds (Kokoro, about 4.5 ms a character), too long to wait for before the first audio.
     */
    public static final int LONG_FIRST_SENTENCE = 60;

    /**
     * How far into a long first sentence a clause mark ({@code ,} {@code ;} {@code :}) must come to end the first
     * piece: far enough that it sounds like speech rather than a word at a time ("Thanks for calling,"), near enough
     * that it comes quickly.
     */
    public static final int FIRST_CLAUSE_AFTER = 15;

    private static final Set<String> ABBREVIATIONS = Set.of("mr", "mrs", "ms", "dr", "prof", "st", "jr", "sr", "vs", "cf",
            "mt", "fig", "approx", "dept", "est", "gen", "gov", "inc", "ltd", "co", "corp", "no", "nos", "vol");

    /**
     * The text's pieces, in order, each stripped of the whitespace around it and none blank; every character of the
     * text but that whitespace is in exactly one, so they are the text, cut. None for blank text.
     */
    public static List<String> of(String text) {
        List<int[]> ranges = new ArrayList<>();
        int n = text.length(), start = 0;
        int clauseFrom = longSentence(text, 0) ? spoken(text, 0) : -1;
        for (int i = 0; i < n; ) {
            int end = endAt(text, start, i, clauseFrom);
            if (end < 0) {
                i++;
                continue;
            }
            if (!text.substring(start, end).isBlank()) ranges.add(new int[] {start, end});
            start = i = Math.max(end, i + 1);
            // until a piece has words: punctuation alone before it ("... ") joins it, so it is still the first sentence
            clauseFrom = ranges.stream().noneMatch(r -> words(text, r)) && longSentence(text, start) ? spoken(text, start) : -1;
        }
        if (!text.substring(start).isBlank()) ranges.add(new int[] {start, n});
        return pieces(text, merged(text, ranges));
    }

    /** Whether the sentence that begins at {@code start} is longer than {@link #LONG_FIRST_SENTENCE}, stripped. */
    private static boolean longSentence(String text, int start) {
        int n = text.length(), end = n;
        for (int i = start; i < n; i++) {
            int e = endAt(text, start, i, -1);
            if (e >= 0) {
                end = e;
                break;
            }
        }
        return text.substring(start, end).strip().length() > LONG_FIRST_SENTENCE;
    }

    /**
     * Where a piece that began at {@code start} ends if it ends at {@code i}: the index after its last character, or -1
     * if it goes on. {@code clauseFrom}, for a long first sentence, is where its text begins, from which a clause's
     * {@link #FIRST_CLAUSE_AFTER} is counted (not from {@code start}: whitespace before it isn't spoken); -1 for any
     * other piece, which no clause ends.
     */
    private static int endAt(String text, int start, int i, int clauseFrom) {
        int n = text.length();
        char c = text.charAt(i);
        if (cjkEnd(c)) return after(text, i + 1);
        if (end(c)) {
            int j = after(text, i + 1);
            if (j < n && !Character.isWhitespace(text.charAt(j))) return -1;   // 3.5, a URL, "Hm?!x"
            if (c == '.' && j == i + 1 && abbreviation(text, start, i)) return -1;
            return j;
        }
        if (c == '\n' && blankLine(text, i)) return i;
        if (clauseFrom >= 0 && i + 1 - clauseFrom > FIRST_CLAUSE_AFTER) {
            if (c == '，' || c == '；' || c == '：') return i + 1;
            if ((c == ',' || c == ';' || c == ':') && (i + 1 == n || Character.isWhitespace(text.charAt(i + 1)))) return i + 1;
        }
        return -1;
    }

    /** The index of the first character from {@code i} that isn't whitespace, or the text's length. */
    private static int spoken(String text, int i) {
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        return i;
    }

    /** The index after a run of sentence ends and closing quotes or brackets from {@code j}. */
    private static int after(String text, int j) {
        while (j < text.length() && (end(text.charAt(j)) || cjkEnd(text.charAt(j)) || closer(text.charAt(j)))) j++;
        return j;
    }

    private static boolean end(char c) { return c == '.' || c == '!' || c == '?' || c == '…'; }

    private static boolean cjkEnd(char c) { return c == '。' || c == '！' || c == '？'; }

    private static boolean closer(char c) { return "\"')]}»”’」』）".indexOf(c) >= 0; }

    /**
     * Whether the dot at {@code dot} ends an abbreviation rather than a sentence: the word before it (letters and dots,
     * back to whitespace or the piece's start) is a known one, has a dot in it, or is a single letter.
     */
    private static boolean abbreviation(String text, int start, int dot) {
        int b = dot;
        while (b > start && (Character.isLetter(text.charAt(b - 1)) || text.charAt(b - 1) == '.')) b--;
        String word = text.substring(b, dot);
        if (word.isEmpty()) return false;
        return word.length() == 1 || word.indexOf('.') >= 0 || ABBREVIATIONS.contains(word.toLowerCase(Locale.ROOT));
    }

    /** Whether the line break at {@code i} is followed, after spaces only, by another: a blank line. */
    private static boolean blankLine(String text, int i) {
        for (int j = i + 1; j < text.length() && Character.isWhitespace(text.charAt(j)); j++)
            if (text.charAt(j) == '\n') return true;
        return false;
    }

    /** The ranges, each with no letter or digit joined to the one before it (the first to the one after). */
    private static List<int[]> merged(String text, List<int[]> ranges) {
        List<int[]> out = new ArrayList<>();
        boolean carry = false;   // the last range kept has no words yet: the next joins it
        for (int[] r : ranges) {
            boolean words = words(text, r);
            if (!out.isEmpty() && (!words || carry)) {
                out.getLast()[1] = r[1];
                if (words) carry = false;
            } else {
                out.add(r);
                carry = !words;
            }
        }
        return out;
    }

    /** Whether the range has a letter or digit in it: something to speak. */
    private static boolean words(String text, int[] r) {
        return text.substring(r[0], r[1]).codePoints().anyMatch(Character::isLetterOrDigit);
    }

    private static List<String> pieces(String text, List<int[]> ranges) {
        return ranges.stream().map(r -> text.substring(r[0], r[1]).strip()).toList();
    }
}
