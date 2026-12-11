package org.liberationdata.fornax;

import org.liberationdata.fornax.api.Transcription;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Which words of a live transcription are settled, by local agreement (Macháček et al., 2023): a word is committed once
 * two guesses in a row, each read from the start of the same window, agree on it and on every word before it, and it
 * ends clear of the latest reading's end, by the margin its caller gives ({@link #hypothesis(List, double)}): a word
 * near that end may be cut off there, alike in both readings. A model reading speech still going on changes its last
 * words as it hears more; the words two readings share rarely change again. Committed words are never taken back:
 * what a later guess says over their time is ignored, and agreement goes on from the end of the last of them.
 *
 * <p>Words are compared as a listener would hear them: lower-cased, without punctuation, so {@code Hello,} agrees with
 * {@code hello}; the word committed is the latest guess's, as written and timed, as it heard more of the audio after it.
 */
final class LocalAgreement {
    private final List<Transcription.Word> committed = new ArrayList<>();
    private List<Transcription.Word> previous;

    /**
     * Takes the latest guess, committing the words it and the one before agree on after those committed: each guess's
     * words after the last committed one ({@link #after}), compared from the first.
     */
    void hypothesis(List<Transcription.Word> words) { hypothesis(words, Double.POSITIVE_INFINITY); }

    /**
     * As {@link #hypothesis(List)}, committing no word of the latest guess that ends after {@code clearBy}: one near
     * the end of a reading may be cut off there, its end clipped or its text another word's, as alike in two readings
     * in a row as the word heard whole.
     */
    void hypothesis(List<Transcription.Word> words, double clearBy) {
        if (previous != null) {
            List<Transcription.Word> before = after(previous), latest = after(words);
            for (int i = 0; i < before.size() && i < latest.size() && same(before.get(i), latest.get(i))
                    && latest.get(i).end() <= clearBy; i++)
                committed.add(latest.get(i));
        }
        previous = List.copyOf(words);
    }

    /**
     * A guess's words after the committed ones: those whose middle comes after the last of them ends (by the middle, as
     * a word's edges move a little from one reading to the next).
     */
    private List<Transcription.Word> after(List<Transcription.Word> words) {
        double end = committed.isEmpty() ? Double.NEGATIVE_INFINITY : committed.getLast().end();
        List<Transcription.Word> out = new ArrayList<>();
        for (Transcription.Word w : words) if ((w.start() + w.end()) / 2 > end) out.add(w);
        return out;
    }

    /** The words settled so far, in order. */
    List<Transcription.Word> committed() { return List.copyOf(committed); }

    /** The best guess at the whole: the committed words, then those of {@code latest} after them. */
    List<Transcription.Word> guess(List<Transcription.Word> latest) {
        List<Transcription.Word> out = new ArrayList<>(committed);
        out.addAll(after(latest));
        return out;
    }

    /** Starts again, for the next window. */
    void reset() {
        committed.clear();
        previous = null;
    }

    private static boolean same(Transcription.Word a, Transcription.Word b) { return heard(a.text()).equals(heard(b.text())); }

    /** A word as it sounds: lower-case, no punctuation. */
    static String heard(String word) { return word.replaceAll("\\p{P}", "").toLowerCase(Locale.ROOT); }
}
