package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Transcription.Word;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LocalAgreementTest {

    /** Words a third of a second each, from the start. */
    static List<Word> words(String text) {
        List<Word> out = new ArrayList<>();
        String[] w = text.split(" ");
        for (int i = 0; i < w.length; i++) out.add(new Word(w[i], i / 3.0, (i + 1) / 3.0));
        return out;
    }

    static String text(List<Word> words) { return String.join(" ", words.stream().map(Word::text).toList()); }

    @Test
    void wordsTwoGuessesInARowAgreeOnAreCommitted() {
        var a = new LocalAgreement();
        a.hypothesis(words("the cat"));
        assertEquals(List.of(), a.committed(), "one guess alone settles nothing");
        a.hypothesis(words("the cat sat"));
        assertEquals("the cat", text(a.committed()));
        a.hypothesis(words("the cat sat on"));
        assertEquals("the cat sat", text(a.committed()));
    }

    /** Only a common prefix: a word that differs stops it, even where later words agree again. */
    @Test
    void agreementStopsAtTheFirstWordThatDiffers() {
        var a = new LocalAgreement();
        a.hypothesis(words("a big dog ran"));
        a.hypothesis(words("a pig dog ran"));
        assertEquals("a", text(a.committed()));
    }

    /**
     * Committed words stay, even if a later guess says something else over their time; agreement goes on from their
     * end.
     */
    @Test
    void committedWordsAreNeverTakenBack() {
        var a = new LocalAgreement();
        a.hypothesis(words("I scream"));
        a.hypothesis(words("I scream you"));
        assertEquals("I scream", text(a.committed()));
        a.hypothesis(words("ice cream we scream"));
        assertEquals("I scream", text(a.committed()), "\"you\" then \"we\": no agreement after them");
        a.hypothesis(words("ice cream we scream too"));
        assertEquals("I scream we scream", text(a.committed()), "kept, and the guesses' agreement after them added");
    }

    /** Case and punctuation don't stop agreement; the word committed is the latest guess's, as written. */
    @Test
    void caseAndPunctuationAgree() {
        var a = new LocalAgreement();
        a.hypothesis(words("hello world"));
        a.hypothesis(words("Hello, world. Again"));
        assertEquals("Hello, world.", text(a.committed()));
    }

    /** A word ending past {@code clearBy} may be cut off at the reading's end: it, and those after, wait. */
    @Test
    void aWordThatMayBeCutOffIsntCommitted() {
        var a = new LocalAgreement();
        a.hypothesis(words("the cat sa"), 2 / 3.0);
        a.hypothesis(words("the cat sa"), 2 / 3.0);
        assertEquals("the cat", text(a.committed()), "sa ends at 1 s, past 2/3");
        a.hypothesis(words("the cat sat on"), 2 / 3.0 + 1);
        assertEquals("the cat", text(a.committed()), "sat isn't sa");
    }

    /** The guess: committed words, then the latest's after them. */
    @Test
    void theGuessIsTheCommittedWordsThenTheLatestsAfterThem() {
        var a = new LocalAgreement();
        a.hypothesis(words("one two three"));
        a.hypothesis(words("one two tree four"));
        assertEquals("one two tree four", text(a.guess(words("one two tree four"))));
        assertEquals("one two three five", text(a.guess(words("won too three five"))),
                "the committed words, as committed, then the latest's after them by time");
        a.reset();
        assertEquals(List.of(), a.committed());
        a.hypothesis(words("x"));
        assertEquals(List.of(), a.committed(), "started again: one guess");
    }
}
